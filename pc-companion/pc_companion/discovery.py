"""Public web fetch with SSRF/Fake-IP checks, Legado 3.0 parser/rules, and comic downloader."""

import atexit
import base64
import codecs
import copy
import ctypes
import errno
import html
import hmac
import io
import ipaddress
import json
import math
import mmap
import os
import posixpath
import re
import secrets
import shutil
import socket
import ssl
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unicodedata
import uuid
import warnings
import xml.etree.ElementTree as ET
import zlib
from collections import OrderedDict, defaultdict
from concurrent.futures import Future, ThreadPoolExecutor, wait
from contextlib import ExitStack, contextmanager, suppress
from datetime import datetime, timedelta
from decimal import Decimal
from functools import lru_cache
from hashlib import sha1
from html.parser import HTMLParser
from http.client import HTTPConnection, HTTPException, HTTPSConnection
from pathlib import Path
from queue import Empty, Queue
from urllib.error import HTTPError, URLError
from urllib.parse import quote, quote_plus, unquote, urljoin, urlsplit, urlunsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener, getproxies, proxy_bypass
from xml.dom import Node, minidom
from zipfile import ZIP_DEFLATED, ZIP_STORED, BadZipFile, ZipFile, is_zipfile
from pc_legado_runtime import run_script
from pc_companion.common import CHUNK_SIZE, PeerAddressForbidden, _IMAGE_TYPES, _image_type, facade_attr
from pc_companion.readers import TextBookParser, _ReadableHtml, _readable_html

def _http_url(url):
    if not isinstance(url, str) or len(url) > 8192 or re.search(r"[\x00-\x20\\]", url):
        raise ValueError("Invalid HTTP URL")
    parsed = urlsplit(url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username or parsed.password:
        raise ValueError("An HTTP or HTTPS URL without credentials is required")
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    return parsed, (parsed.scheme, parsed.hostname.lower(), port)


class _RedirectPolicy(HTTPRedirectHandler):
    def __init__(self, origin=None):
        self.origin = origin

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if self.origin is None or _http_url(newurl)[1] != self.origin:
            raise ValueError("Redirect is outside the configured host")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def _network_get(url, timeout, origin=None, body=None):
    request = Request(url, data=body, headers={
        "User-Agent": "MyReader-PC/2.0", "Accept-Encoding": "identity",
        **({"Content-Type": "application/json"} if body is not None else {}),
    })
    return build_opener(ProxyHandler({}), _RedirectPolicy(origin)).open(request, timeout=timeout)


LEGADO_DOWNLOAD_LIMIT = 15 * 1024 * 1024
_WEB_PAGE_LIMIT = 4 * 1024 * 1024
_WEB_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) MyReader-PC/2.0"
_MANGADEX_USER_AGENT = "MyReader/2.7 (desktop reader)"
_CHROME_USER_AGENT = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                      "(KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36")
_TLS_CONTEXT = None
_HTTP_REDIRECTS = {301, 302, 303, 307, 308}
_TUN_FAKE_IP = ipaddress.ip_network("198.18.0.0/15")
_PUBLIC_DNS_NAME = re.compile(r"(?=.{1,253}\Z)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+"
                              r"[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?")
_NONPUBLIC_DNS_SUFFIXES = (".local", ".lan", ".localhost", ".home.arpa", ".test", ".example", ".invalid", ".onion")
_HEADER_NAME = re.compile(r"[!#$%&'*+.^_`|~0-9A-Za-z-]+")
_RESERVED_HEADERS = {"host", "connection", "transfer-encoding", "content-length", "accept-encoding",
                     "proxy-authorization", "proxy-connection", "upgrade", "expect", "te", "trailer"}


class WebDownloadTooLarge(ValueError):
    pass


class WebRateLimited(ValueError):
    pass


class _WikiThrottle:
    """Space requests across reading, health checks and subscription workers."""
    def __init__(self):
        self.lock = threading.Lock()
        self.next_request = self.cooldown = 0

    def wait(self, deadline):
        while True:
            with self.lock:
                now = time.monotonic()
                if now < self.cooldown:
                    raise WebRateLimited(f"维基文库请求过于频繁，请在 {math.ceil(self.cooldown - now)} 秒后重试。")
                if now >= self.next_request:
                    self.next_request = now + 1.5
                    return
                if self.next_request >= deadline:
                    raise WebRateLimited("维基文库请求较多，请稍后重试。")
                delay = self.next_request - now
            time.sleep(delay)

    def pause(self, retry_after):
        seconds = min(int(retry_after), 3600) if re.fullmatch(r"[0-9]{1,8}", retry_after or "") else 60
        with self.lock:
            self.cooldown = max(self.cooldown, time.monotonic() + max(1, seconds))
        raise WebRateLimited(f"维基文库限制了访问频率（HTTP 429），请在 {max(1, seconds)} 秒后重试。")


_WIKI_THROTTLE = _WikiThrottle()


class _WebConnectTimeout(TimeoutError):
    pass


def _public_addresses(host, port):
    name = host.lower().removesuffix(".")
    if name == "localhost" or name.endswith(".localhost"):
        raise PeerAddressForbidden("Only public HTTP addresses are allowed")
    allow_fake_ip = (_PUBLIC_DNS_NAME.fullmatch(name)
                     and not name.endswith(_NONPUBLIC_DNS_SUFFIXES))
    addresses = list(dict.fromkeys(socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)))
    if not addresses:
        raise URLError("Host has no addresses")
    for family, _, _, _, endpoint in addresses:
        if family not in (socket.AF_INET, socket.AF_INET6):
            raise PeerAddressForbidden("Only public HTTP addresses are allowed")
        address = ipaddress.ip_address(endpoint[0])
        # A TUN resolver can assign public hostnames a benchmark-range IPv4 address.
        if family == socket.AF_INET and allow_fake_ip and address in _TUN_FAKE_IP:
            continue
        # Exclude transition mechanisms as well as non-unicast and non-public space.
        if address.version == 6:
            address = address.ipv4_mapped or address
        if (address in _TUN_FAKE_IP or not address.is_global or address.is_multicast
                or (address.version == 6 and (address.sixtofour or address.teredo
                                              or address in ipaddress.ip_network("64:ff9b::/96")))):
            raise PeerAddressForbidden("Only public HTTP addresses are allowed")
    return addresses


def _web_headers(headers):
    if not isinstance(headers, dict):
        return {}
    return {key.lower(): value for key, value in headers.items()
            if isinstance(key, str) and _HEADER_NAME.fullmatch(key) and key.lower() not in _RESERVED_HEADERS
            and isinstance(value, str) and value
            and all(32 <= ord(char) <= 255 and ord(char) != 127 for char in value)}


_BUILTIN_TLS_HOSTS = frozenset({
    "zh.wikisource.org", "www.peppercarrot.com", "api.mangadex.org", "uploads.mangadex.org",
    "book.zongheng.com", "search.zongheng.com", "book.sfacg.com", "s.sfacg.com", "www.jjwxc.net"
})


def _builtin_proxy(origin):
    # Only the local user's configured loopback proxy, never a proxy supplied in a book rule.
    scheme, host, port = origin
    if scheme != "https" or port != 443 or host not in _BUILTIN_TLS_HOSTS:
        return None
    try:
        proxy = urlsplit(getproxies().get("https", ""))
        if (proxy.scheme == "http" and proxy.hostname in {"localhost", "127.0.0.1", "::1"}
                and proxy.port and proxy.username is None and not proxy_bypass(host)):
            return ("127.0.0.1" if proxy.hostname == "localhost" else proxy.hostname, proxy.port)
    except (OSError, ValueError):
        pass
    return None


def _public_fetch(url, deadline, limit, *, method="GET", body=None, headers=None, reporter=None, connect_timeout=None, cookies=None):
    """Resolve and validate each hop, then connect to the checked socket address."""
    global _TLS_CONTEXT
    headers = {"user-agent": _WEB_USER_AGENT, "accept-encoding": "identity", **_web_headers(headers)}
    for _ in range(6):
        _remaining_web_time(deadline)
        if reporter:
            reporter.check_cancelled()
        parsed, origin = _http_url(url)
        scheme, host, port = origin
        if host == "zh.wikisource.org":
            _WIKI_THROTTLE.wait(deadline)
        try:
            addresses = facade_attr("pc_engines", "_public_addresses", _public_addresses)(host, port)
        except OSError as exc:
            if isinstance(exc, (PeerAddressForbidden, URLError)):
                raise
            raise URLError(exc) from exc

        connect_deadline = deadline if connect_timeout is None else min(deadline, time.monotonic() + connect_timeout)

        def connect_checked(_address, _timeout, _source_address):
            last_error = None
            for family, kind, protocol, _, endpoint in addresses:
                sock = socket.socket(family, kind, protocol)
                try:
                    sock.settimeout(_remaining_web_time(connect_deadline))
                    sock.connect(endpoint)
                    return sock
                except OSError as exc:
                    sock.close()
                    last_error = exc
            raise last_error

        if scheme == "https":
            if _TLS_CONTEXT is None:
                _TLS_CONTEXT = ssl.create_default_context()
            proxy = _builtin_proxy(origin)
            connection = facade_attr("pc_engines", "HTTPSConnection", HTTPSConnection)(
                *(proxy or (host, port)), timeout=_remaining_web_time(connect_deadline), context=_TLS_CONTEXT)
            if proxy:
                connection.set_tunnel(host, port)
            else:
                connection._create_connection = connect_checked
        else:
            connection = HTTPConnection(host, port, timeout=_remaining_web_time(deadline))
            connection._create_connection = connect_checked
        target = urlunsplit(("", "", quote(parsed.path or "/", safe="/%:@!$&'()*+,;=~"),
                             quote(parsed.query, safe="/%?:@!$&'()*+,;=~[]"), ""))
        try:
            try:
                connection.connect()
            except TimeoutError as exc:
                raise _WebConnectTimeout(str(exc)) from exc
            sock = connection.sock
            sock.settimeout(_remaining_web_time(deadline))
            hop_headers = headers
            if cookies is not None and (cookie := cookies.header(url, origin)):
                hop_headers = {**headers, "cookie": cookie}
            connection.request(method, target, body=body, headers=hop_headers)
            sock.settimeout(_remaining_web_time(deadline))
            with connection.getresponse() as response:
                if cookies is not None:
                    cookies.receive(url, origin, response, response.headers)
                location = response.headers.get("Location")
                if response.status in _HTTP_REDIRECTS and location:
                    next_url = urljoin(url, location)
                    next_origin = _http_url(next_url)[1]
                    if response.status == 303 or (response.status in (301, 302) and method == "POST"):
                        method, body = "GET", None
                        headers.pop("content-type", None)
                    if next_origin != origin:
                        if body is not None:
                            raise ValueError("A POST body cannot be redirected to another origin")
                        headers = {key: value for key, value in headers.items()
                                   if key in {"user-agent", "accept-encoding", "accept", "referer"}}
                    url = next_url
                    continue
                if response.status == 429 and host == "zh.wikisource.org":
                    _WIKI_THROTTLE.pause(response.headers.get("Retry-After"))
                if response.status == 405 and host == "book.zongheng.com":
                    raise ValueError("纵横中文网拒绝了本次访问（HTTP 405），请稍后重试或在官网阅读。")
                if not 200 <= response.status < 300:
                    raise URLError(f"Remote HTTP status {response.status}")
                encoding = response.headers.get("Content-Encoding", "identity").strip().lower()
                if encoding not in ("identity", "gzip"):
                    raise ValueError("Unsupported remote content encoding")
                decoder = zlib.decompressobj(16 + zlib.MAX_WBITS) if encoding == "gzip" else None
                size = response.headers.get("Content-Length")
                if size and size.isdigit() and int(size) > limit:
                    raise WebDownloadTooLarge("Remote file exceeds the size limit")
                data = bytearray()
                received = 0
                while not response.isclosed():
                    if reporter:
                        reporter.check_cancelled()
                    sock.settimeout(_remaining_web_time(deadline))
                    chunk = response.read1(min(CHUNK_SIZE, limit + 1 - received))
                    if not chunk:
                        break
                    received += len(chunk)
                    try:
                        data.extend(decoder.decompress(chunk, limit + 1 - len(data)) if decoder else chunk)
                    except zlib.error as exc:
                        raise ValueError("Invalid gzip response") from exc
                    if received > limit or len(data) > limit:
                        raise WebDownloadTooLarge("Remote file exceeds the size limit")
                if size and size.isdigit() and received != int(size):
                    raise URLError("Incomplete remote response")
                if decoder and (not decoder.eof or decoder.unused_data):
                    raise ValueError("Invalid gzip response")
                return url, bytes(data), response.headers
        except (OSError, HTTPException) as exc:
            if isinstance(exc, URLError):
                raise
            raise URLError(exc) from exc
        finally:
            connection.close()
    raise ValueError("Too many HTTP redirects")


def _remaining_web_time(deadline):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("Source timed out")
    return remaining


def _retry_public_get(url, deadline, limit, **kwargs):
    try:
        return facade_attr("pc_engines", "_public_fetch", _public_fetch)(url, deadline, limit, connect_timeout=min(4, _remaining_web_time(deadline) / 2), **kwargs)
    except OSError as exc:
        cause = exc.reason if isinstance(exc, URLError) else exc
        if (not isinstance(cause, (ssl.SSLError, ConnectionResetError, _WebConnectTimeout))
                or isinstance(cause, ssl.SSLCertVerificationError)):
            raise
    return facade_attr("pc_engines", "_public_fetch", _public_fetch)(url, deadline, limit, **kwargs)


def _decode_web_page(data, headers, request_charset=None):
    # HTML treats legacy mainland Chinese charset labels as GBK. GB18030 also
    # preserves characters represented by four-byte sequences on these sites.
    match = re.search(br'<meta\b[^>]*charset\s*=\s*["\x27]?\s*([-\w]+)', data[:4096], re.I)
    fallback = None
    for charset in (headers.get_content_charset(), match[1].decode("ascii") if match else None, request_charset):
        if not charset:
            continue
        try:
            codec = codecs.lookup(charset).name
            codec = "gb18030" if codec in ("gb2312", "gbk") else codec
            fallback = fallback or codec
            return data.decode(codec).lstrip("\ufeff")
        except (LookupError, UnicodeError):
            continue
    return TextBookParser.detect_and_decode(data, fallback or "auto")[0]


def fetch_legado_json(url, timeout=12):
    _, payload, _ = facade_attr("pc_engines", "_public_fetch", _public_fetch)(url, time.monotonic() + timeout, LEGADO_DOWNLOAD_LIMIT)
    return payload


def fetch_online_image(url, referer="", *, user_agent=None, timeout=12, reporter=None, cookies=None):
    if referer:
        _http_url(referer)
    host = _http_url(url)[1][1]
    if user_agent is None and (host == "uploads.mangadex.org" or host.endswith(".mangadex.network")):
        user_agent = _MANGADEX_USER_AGENT
    headers = {"accept": "image/*", "referer": referer, "user-agent": user_agent}
    _, payload, response_headers = _retry_public_get(
        url, time.monotonic() + timeout, LEGADO_DOWNLOAD_LIMIT, headers=headers, reporter=reporter,
        **({"cookies": cookies} if cookies is not None else {}))
    mime = _image_type(payload)
    if not mime or mime not in _IMAGE_TYPES.values():
        raise ValueError("The remote resource is not a supported raster image")
    declared = response_headers.get_content_type()
    if not declared.startswith("image/") and declared not in ("application/octet-stream", "binary/octet-stream", "text/plain"):
        # Some image servers omit Content-Type entirely.
        if response_headers.get("Content-Type"):
            raise ValueError("The remote resource does not declare an image")
    return payload, mime


_LEGADO_RULE_FIELDS = {
    "ruleSearch": ("bookList", "name", "author", "bookUrl", "coverUrl", "intro"),
    "ruleBookInfo": ("tocUrl", "coverUrl", "intro"),
    "ruleToc": ("chapterList", "chapterName", "chapterUrl", "nextTocUrl"),
    "ruleContent": ("content", "replaceRegex", "nextContentUrl"),
}
_LEGADO_JS = re.compile(r"@js\s*:|<js\s*>|\{\{(?!\s*(?:key|page)\s*\}\})", re.I)
_LEGADO_SEARCH_TOKEN = re.compile(r"\{\{\s*(key|page)\s*\}\}|\{(?:key|query)\}")
_NOVEL_NOISE_CLASSES = ("mw-editsection", "navbox", "toc", "noprint")


def source_type(source):
    return source.get("bookSourceType", source.get("sourceType", 0))


def source_identity(source):
    return source.get("bookSourceUrl", source["baseUrl"]), source.get("bookSourceName", source["name"])


def parse_legado_sources(raw_json_text):
    """Normalize supported Legado entries, with the last copy of each identity winning."""
    if isinstance(raw_json_text, str):
        raw_json_text = raw_json_text.removeprefix("\ufeff")
    data = json.loads(raw_json_text)
    return _normalize_legado_sources(data if isinstance(data, list) else [data])


def _normalize_legado_sources(entries):
    sources = {}
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        name, url = entry.get("bookSourceName"), entry.get("bookSourceUrl")
        kind = entry.get("bookSourceType", 0)
        if not isinstance(name, str) or not name.strip() or not isinstance(url, str):
            continue
        if type(kind) is not int or kind not in (0, 2):
            continue
        name, url = name.strip(), url.strip()
        try:
            _http_url(url)
        except ValueError:
            continue
        rules = {}
        for field, keys in _LEGADO_RULE_FIELDS.items():
            raw_rule = entry.get(field)
            rules[field] = {key: raw_rule[key] for key in keys
                            if isinstance(raw_rule, dict) and isinstance(raw_rule.get(key), str)}
        header = entry.get("header")
        if isinstance(header, dict):
            header = {key: value for key, value in header.items() if isinstance(value, str)}
        elif not isinstance(header, str):
            header = ""
        search = entry.get("searchUrl")
        search = search.strip() if isinstance(search, str) else ""
        group = entry.get("bookSourceGroup")
        scripted = any(_LEGADO_JS.search(value) for value in (
            search, json.dumps(header, ensure_ascii=False), str(entry.get("jsLib") or ""),
            *(value for rule in rules.values() for value in rule.values()),
        )) or bool(entry.get("jsLib"))
        identity = (url, name)
        key = sha1(json.dumps(identity, ensure_ascii=False).encode("utf-8")).hexdigest()
        sources[identity] = {
            "id": "legado-" + key, "name": name, "baseUrl": url, "format": "legado",
            "bookSourceName": name, "bookSourceUrl": url,
            "bookSourceGroup": group.strip() if isinstance(group, str) else "",
            "bookSourceType": kind, "sourceType": kind, "enabled": entry.get("enabled") is not False,
            "header": header, "searchUrl": search, "usesJs": scripted, **rules,
        }
    return list(sources.values())


_SCRIPT_START = re.compile(r"@js\s*:|<js\s*>", re.I)
_SCRIPT_END = re.compile(r"</js\s*>", re.I)


def _script_parts(rule):
    match = _SCRIPT_START.search(rule)
    if not match:
        return rule.strip(), None
    if match[0].startswith("<"):
        end = _SCRIPT_END.search(rule, match.end())
        if not end or rule[end.end():].strip():
            raise ValueError("Expected one trailing Legado JS block")
        return rule[:match.start()].strip(), rule[match.end():end.start()]
    return rule[:match.start()].strip(), rule[match.end():]


def _without_scripts(value):
    value = re.sub(r"<js\s*>.*?(?:</js\s*>|\Z)", "", value, flags=re.I | re.S)
    return re.split(r"@js\s*:", value, maxsplit=1, flags=re.I)[0].strip()


def _legado_headers(value, *, deadline=None, base=""):
    if isinstance(value, str):
        value, script = _script_parts(value)
        if script is not None and deadline is not None:
            value = run_script(script, value, deadline=deadline, baseUrl=base)
        if not isinstance(value, str):
            return _web_headers(value)
        try:
            value = json.loads(value)
        except ValueError:
            return {}
    return _web_headers(value)


def online_image_user_agent(source):
    return _legado_headers(source.get("header")).get("user-agent")


def _split_legado_url(raw):
    return re.split(r',\s*(?=\{\s*["}])', raw, maxsplit=1)


def _legado_request(template, base, query=None, page=1, *, deadline=None):
    raw, script = _script_parts(template)
    if script is not None:
        raw = run_script(script, raw, deadline=deadline or time.monotonic() + 0.2,
                         baseUrl=base, key=query or "", page=page)
        if not isinstance(raw, str):
            raise ValueError("Legado URL script must return a string")
    if _LEGADO_JS.search(raw) or not raw:
        raise ValueError("This URL rule requires JavaScript")
    parts = _split_legado_url(raw)
    url = parts[0]
    options = json.loads(parts[1]) if len(parts) == 2 else {}
    if not isinstance(options, dict):
        raise ValueError("Legado request options must be an object")
    method = str(options.get("method", "GET")).upper()
    if method not in ("GET", "POST"):
        raise ValueError("Legado request method must be GET or POST")
    charset = str(options.get("charset") or "utf-8")
    try:
        charset = codecs.lookup(charset).name
    except LookupError as exc:
        raise ValueError("Unsupported Legado charset") from exc
    keyword = query or ""
    encoded = quote_plus(keyword, encoding=charset, errors="replace")

    def render(value, word):
        return _LEGADO_SEARCH_TOKEN.sub(lambda match: str(page) if match[1] == "page" else word, value)

    headers = _legado_headers(options.get("headers"), deadline=deadline, base=base)
    body = None
    if method == "POST":
        raw_body = options.get("body", "")
        if not isinstance(raw_body, (str, dict, list)):
            raise ValueError("Unsupported Legado POST body")
        if isinstance(raw_body, str) and not raw_body.lstrip().startswith(("{", "[")):
            body_text = render(raw_body, encoded)
            headers.setdefault("content-type", "application/x-www-form-urlencoded")
        else:
            body_text = raw_body if isinstance(raw_body, str) else json.dumps(raw_body, ensure_ascii=False)
            escaped = json.dumps(keyword, ensure_ascii=False)[1:-1]
            body_text = render(body_text, escaped)
            headers.setdefault("content-type", "application/json")
        body = body_text.encode(charset, errors="replace")
    resolved = urljoin(base, render(url.strip(), encoded))
    _http_url(resolved)
    return resolved, method, body, headers, charset if options.get("charset") else None


_VOID_TAGS = set("area base br col embed hr img input link meta param source track wbr".split())
_AUTO_CLOSE = {"li": {"li"}, "p": {"p"}, "tr": {"tr", "th", "td"}, "dt": {"dt", "dd"},
               "dd": {"dt", "dd"}, "td": {"td", "th"}, "th": {"td", "th"}, "option": {"option"}}


class _RuleNode:
    def __init__(self, tag="", attrs=(), parent=None):
        self.tag = tag
        self.attrs = dict(attrs)
        self.parent = parent
        self.parts = []
        self.position = 0
        self.child_count = 0
        self.order = 0

    def descendants(self):
        stack = [iter(self.parts)]
        while stack:
            part = next(stack[-1], None)
            if part is None:
                stack.pop()
            elif isinstance(part, _RuleNode):
                yield part
                stack.append(iter(part.parts))

    def markup(self, outer=False):
        stack = [self] if outer else list(reversed(self.parts))
        output = []
        while stack:
            part = stack.pop()
            if not isinstance(part, _RuleNode):
                output.append(part)
                continue
            attrs = "".join(f' {key}="{html.escape(value or "", quote=True)}"' for key, value in part.attrs.items())
            output.append(f"<{part.tag}{attrs}>")
            if part.tag not in _VOID_TAGS:
                stack.append(f"</{part.tag}>")
                stack.extend(reversed(part.parts))
        return "".join(output)


class _RuleHtml(HTMLParser):
    def __init__(self, page):
        super().__init__(convert_charrefs=True)
        self.root = _RuleNode()
        self.stack = [self.root]
        self.order = 0
        self.feed(page)
        self.close()

    def handle_starttag(self, tag, attrs):
        implied = _AUTO_CLOSE.get(tag, ())
        while self.stack[-1].tag in implied:
            self.stack.pop()
        parent = self.stack[-1]
        node = _RuleNode(tag, attrs, parent)
        parent.parts.append(node)
        parent.child_count += 1
        node.position = parent.child_count
        self.order += 1
        node.order = self.order
        if tag not in _VOID_TAGS and len(self.stack) < 128:
            self.stack.append(node)

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)
        self.handle_endtag(tag)

    def handle_endtag(self, tag):
        for index in range(len(self.stack) - 1, 0, -1):
            if self.stack[index].tag == tag:
                del self.stack[index:]
                break

    def handle_data(self, data):
        self.stack[-1].parts.append(html.escape(data, quote=False))


_CSS_ATOM = re.compile(
    r"""(?P<name>[.#][\w-]+)|\[(?P<attr>[\w:-]+)(?:(?P<op>[~^$*|]?=)\s*["']?(?P<value>[^\]"']*)["']?)?\]"""
    r"""|:(?P<pseudo>first-child|last-child|nth-child\(\d+\))""")


def _css_atom(selector):
    tag = re.match(r"(?:[a-zA-Z][\w-]*|\*)", selector)
    pos = tag.end() if tag else 0
    name = tag[0].lower() if tag else ""
    predicates = []
    while pos < len(selector):
        token = _CSS_ATOM.match(selector, pos)
        if not token:
            raise ValueError("Unsupported CSS selector")
        predicates.append(token.groupdict())
        pos = token.end()
    if not name and not predicates:
        raise ValueError("Empty CSS selector")

    def matches(node):
        if name not in ("", "*", node.tag):
            return False
        for term in predicates:
            if term["name"]:
                kind, value = term["name"][0], term["name"][1:]
                if kind == "#" and node.attrs.get("id") != value:
                    return False
                if kind == "." and value not in (node.attrs.get("class") or "").split():
                    return False
            elif term["pseudo"]:
                pseudo = term["pseudo"]
                position = 1 if pseudo == "first-child" else node.parent.child_count if pseudo == "last-child" else int(pseudo[10:-1])
                if node.position != position:
                    return False
            else:
                attr, op, value = term["attr"].lower(), term["op"], (term["value"] or "").strip()
                if attr not in node.attrs:
                    return False
                actual = node.attrs[attr] or ""
                if op and not {
                    "=": actual == value, "~=": value in actual.split(), "^=": actual.startswith(value),
                    "$=": actual.endswith(value), "*=": value in actual,
                    "|=": actual == value or actual.startswith(value + "-"),
                }[op]:
                    return False
        return True
    return matches


def _css_steps(selector):
    # Preserve whitespace and combinators inside attribute selectors and pseudo arguments.
    tokens = re.findall(r"""(?:\[[^\]]*\]|\([^)]*\)|[^\s>\[\(])+|>""", selector)
    steps = []
    direct = False
    for token in tokens:
        if token == ">":
            direct = True
        else:
            steps.append((_css_atom(token), direct))
            direct = False
    if direct or not steps:
        raise ValueError("Invalid CSS selector")
    return steps


def _select_nodes(nodes, selector, include_self):
    indexed = re.fullmatch(r"(.+?)([.!])(-?\d+(?::-?\d+)*)", selector)
    if indexed:
        selector = indexed[1]
    kind, separator, key = selector.partition(".")
    if separator and kind in ("class", "id", "tag"):
        key = key.strip()
        if kind == "class":
            selector = "".join("." + name for name in key.split())
        elif kind == "id":
            selector = f'[id="{key}"]'
        else:
            selector = key
    selected = []
    for group in re.split(r",(?=(?:[^\[\]]|\[[^\]]*\])*\Z)", selector):
        current = nodes
        for index, (matches, direct) in enumerate(_css_steps(group.strip())):
            found = {}
            for node in current:
                if index == 0 and include_self and node.tag and matches(node):
                    found[node] = None
                candidates = (part for part in node.parts if isinstance(part, _RuleNode)) if direct else node.descendants()
                for candidate in candidates:
                    if matches(candidate):
                        found[candidate] = None
            current = list(found)
        selected.extend(current)
    selected = sorted(set(selected), key=lambda node: node.order)
    if indexed:
        positions = [int(number) for number in indexed[3].split(":")]
        positions = [position % len(selected) for position in positions if -len(selected) <= position < len(selected)]
        if indexed[2] == "!":
            excluded = set(positions)
            return [node for i, node in enumerate(selected) if i not in excluded]
        return [selected[i] for i in positions]
    return selected


_JSON_PATH_TOKEN = re.compile(r"""(\.\.)?\[\s*(\*|-?\d+|"[^"]*"|'[^']*')\s*\]|(\.\.|\.)?([^.[\]\s]+)""")


def _json_path(value, path):
    path = path.removeprefix("@json:").removeprefix("$")
    values = [value]
    pos = 0
    while pos < len(path):
        token = _JSON_PATH_TOKEN.match(path, pos)
        if not token:
            return []
        bracket = token[2]
        key = bracket if bracket is not None else token[4]
        recursive = (token[1] or token[3]) == ".."
        found = []
        stack = list(reversed(values))
        while stack:
            item = stack.pop()
            if isinstance(item, dict):
                field = key[1:-1] if bracket and key.startswith(('"', "'")) else key
                if key == "*":
                    found.extend(item.values())
                elif field in item:
                    found.append(item[field])
                if recursive:
                    stack.extend(reversed(list(item.values())))
            elif isinstance(item, list):
                if key == "*":
                    found.extend(item)
                elif bracket and re.fullmatch(r"-?\d+", key) and -len(item) <= int(key) < len(item):
                    found.append(item[int(key)])
                if recursive:
                    stack.extend(reversed(item))
        values = found
        pos = token.end()
    return [member for item in values for member in (item if isinstance(item, list) else [item]) if member is not None]


def _rule_document(page):
    try:
        return json.loads(page)
    except (ValueError, RecursionError):
        return _RuleHtml(page).root


def _literal_rule(value):
    if value.startswith(("https://", "http://")) or re.match(r"//[\w-]+(?:\.[\w-]+)+(?:[/:?#]|$)", value) or (
        value.startswith("/") and not value.startswith("//")
    ):
        return [value]
    return []


def _xpath_rule(context, expression, *, nodes, default):
    from lxml import etree

    if len(expression) > 2048:
        raise ValueError("Legado XPath exceeds 2048 characters")
    root = context
    while root.parent is not None:
        root = root.parent
    if not hasattr(root, "_xpath_elements"):
        document = etree.Element("document")
        elements, lookup = {root: document}, {document: root}
        stack = [root]
        while stack:
            parent = stack.pop()
            target = elements[parent]
            child = None
            for value in parent.parts:
                if isinstance(value, _RuleNode):
                    try:
                        child = etree.SubElement(target, value.tag, {
                            key: val or "" for key, val in value.attrs.items()
                            if re.fullmatch(r"[a-z_][\w.-]*", key, re.I)
                        })
                    except ValueError:
                        child = None
                        continue
                    elements[value] = child
                    lookup[child] = value
                    stack.append(value)
                elif child is None:
                    target.text = (target.text or "") + html.unescape(value)
                else:
                    child.tail = (child.tail or "") + html.unescape(value)
        root._xpath_elements = elements, lookup
    elements, lookup = root._xpath_elements
    # The synthetic document element wraps fragments that have no outer HTML tag.
    if expression.startswith("/") and not expression.startswith("//"):
        expression = "/document" + expression
    try:
        result = etree.XPath(expression, regexp=False, smart_strings=False)(elements.get(context, elements[root]))
    except etree.XPathError as exc:
        raise ValueError("Invalid Legado XPath") from exc
    values = result if isinstance(result, list) else [result]
    if nodes:
        return [lookup[value] for value in values if isinstance(value, etree._Element) and value in lookup]
    return [
        (_select_rule(lookup[value], default, default=default) or [""])[0]
        if isinstance(value, etree._Element) and value in lookup
        else str(value).lower() if isinstance(value, bool) else value
        for value in values if not isinstance(value, etree._Element) or value in lookup
    ]


def _select_rule(context, value, *, nodes=False, default="text"):
    value = value.strip()
    if not value:
        return [context] if nodes else []
    if not isinstance(context, _RuleNode):
        return _json_path(context, value)
    xpath = re.match(r"^@xpath:\s*", value, re.I)
    if xpath or (value.startswith(("//", ".//", "./")) and not _literal_rule(value)):
        return _xpath_rule(context, value[xpath.end():] if xpath else value, nodes=nodes, default=default)
    if not nodes and (literal := _literal_rule(value)):
        return literal
    value = re.sub(r"^@(?:css|html):\s*", "", value, flags=re.I)
    parts = re.split(r"(?<!^)@(?=(?:[^\[\]]|\[[^\]]*\])*\Z)", value.lstrip("@"))
    attribute = default
    if not nodes and (len(parts) > 1 or parts[0] in {
        "text", "textNodes", "ownText", "html", "outerHtml", "href", "src", "data-src", "data-original", "content",
    }):
        attribute = parts.pop()
    selected = [context]
    for index, part in enumerate(parts):
        selected = _select_nodes(selected, part.strip(), index == 0 and not nodes)
    if nodes:
        return selected
    if attribute == "html":
        return [node.markup() for node in selected]
    if attribute == "outerHtml":
        return [node.markup(outer=True) for node in selected]
    if attribute in ("textNodes", "ownText"):
        separator = "\n" if attribute == "textNodes" else " "
        return [separator.join(html.unescape(part).strip() for part in node.parts
                               if isinstance(part, str) and part.strip()) for node in selected]
    if attribute == "text":
        return [_readable_html(node.markup()).text for node in selected]
    return [node.attrs.get(attribute.lower(), "") for node in selected]


def _rule_string(value):
    if isinstance(value, _RuleNode):
        return _readable_html(value.markup()).text
    if isinstance(value, (str, int, float)):
        return str(value).strip()
    return ""


def _rule_replace(text, pattern, replacement, deadline, first=False):
    if not text or not pattern:
        return text
    if not re.search(r"[.\[\]{}()\\*+?|^$]", pattern) and not re.search(r"\\|\$\d", replacement):
        return text.replace(pattern, replacement, 1 if first else -1)
    if re.search(r"\\[1-9]|\(\?\([1-9]", pattern):
        raise ValueError("Numeric backreferences inside Legado replacement patterns are unsupported")
    leading = re.match(r"\(\?([aimsx]+)\)", pattern)
    flags = leading[1] if leading else ""
    if leading:
        pattern = pattern[leading.end():]
    scoped_flags = flags + ("-" + "".join(flag for flag in "is" if flag not in flags) if not {"i", "s"} <= set(flags) else "")
    # Capture the gaps so the existing isolated regex worker can return match positions.
    compiled = r"(?P<_myreader_gap>[\s\S]*?)(?:" + f"(?{scoped_flags}:{pattern})" + r"|(?P<_myreader_end>\Z))"
    matches = PcWebNovelScraper._matches(compiled, text, deadline, 1 if first else 20_001)
    if len(matches) > 20_000:
        raise ValueError("Too many Legado replacement matches")
    output, offset = [], 0
    for whole, groups, named in matches:
        if named["_myreader_end"] is not None:
            break

        def expand(match):
            number = int(match[1] or match[2])
            if number == 0:
                return whole[len(named["_myreader_gap"]):]
            return (groups[number] or "") if number < len(groups) - 1 else ""

        output.append(named["_myreader_gap"])
        output.append(re.sub(r"\$(\d+)|\\(\d+)", expand, replacement))
        offset += len(whole)
    output.append(text[offset:])
    return "".join(output)


def _script_input(context):
    if isinstance(context, _RuleNode):
        return context.markup(outer=bool(context.tag))
    return context


def _legado_rule(context, rule, deadline, *, nodes=False, default="text"):
    selector, script = _script_parts(rule)
    if script is not None:
        values = _legado_rule(context, selector, deadline, nodes=False, default=default) if selector else []
        result = (values[0] if len(values) == 1 else values) if selector else _script_input(context)
        output = run_script(script, result, deadline=deadline)
        items = output if isinstance(output, list) else [output]
        if nodes:
            return [(_rule_document(value) if isinstance(value, str) else value)
                    for value in items if isinstance(value, (str, dict, list))]
        return [text for value in items if (text := _rule_string(value))]
    parts = selector.split("##", 3)
    rule, pattern, replacement, first = (parts + ["", "", ""])[:4]
    if not rule and not nodes:
        return []
    for fallback in rule.split("||"):
        results = []
        for part in fallback.split("&&"):
            _remaining_web_time(deadline)
            try:
                values = _select_rule(context, part, nodes=nodes, default=default)
            except ValueError:
                continue
            if not nodes:
                values = [value for value in map(_rule_string, values) if value]
                if pattern:
                    values = [_rule_replace(value, pattern, replacement, deadline, first=bool(first)) for value in values]
                    values = [value for value in values if value]
            results.extend(values)
        if results:
            return results
    return []


_BUILTIN_HEADER = '{"User-Agent":"MyReader/4.1 (https://github.com/PushTracer/MyReader; Windows reader)"}'
_CHROME_HEADER = json.dumps({"User-Agent": _CHROME_USER_AGENT})
_ZONGHENG_BOOK = "https://book.zongheng.com"
_MANGADEX_API = "https://api.mangadex.org"
_MANGADEX_SITE = "https://mangadex.org/"
_MANGADEX_LANGUAGES = {"zh": "简中", "zh-hk": "繁中", "en": "EN", "ja": "日文"}
_MANGADEX_ID = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
_ZONGHENG_VIP = "该章节为官网 VIP 付费章节，请前往官网订阅或选择免费试读章节。"
_ZONGHENG_APP = "该章节需在纵横中文网官方客户端阅读，请前往官网查看。"
_WIKI_CLASSICS = {
    "西游记": "西遊記", "三国演义": "三國演義", "红楼梦": "紅樓夢",
    "水浒传": "水滸傳_(120回本)",
}
_PEPPER_CATALOG = "https://www.peppercarrot.com/cn/webcomics/peppercarrot.html"
_PEPPER_TITLE = "小辣椒与胡萝卜"


def downloadable_text(content):
    text = content.strip()
    if not text:
        raise ValueError("未获取到正文，请检查章节是否可公开阅读。")
    if text in (_ZONGHENG_VIP, _ZONGHENG_APP):
        raise ValueError(text)
    return text


_JJWXC_NOISE = re.compile(r"\[\s*(?:添加书签|推荐给朋友|投诉)\s*\]|displayyrt\([^)\n]*\)\s*;?")
_WIKI_SEARCH_URL = "/w/index.php?search={{key}}&title=Special:%E6%90%9C%E7%B4%A2&fulltext=1"
_WIKI_SEARCH_RULE = {
    "bookList": "li.mw-search-result",
    "name": "div.mw-search-result-heading a@text",
    "bookUrl": "div.mw-search-result-heading a@href",
    "intro": "div.searchresult@text",
}
_PEPPERCARROT_SEARCH_RULE = {
    "bookList": "figure.thumbnail",
    "name": "figcaption a@text||figcaption@text||img@alt",
    "bookUrl": "a@href",
    "coverUrl": "img@src",
    "intro": "figcaption@text",
}
BUILTIN_LEGADO_SOURCES = (
    {
        "id": "builtin_novel_zongheng",
        "bookSourceName": "纵横中文网（正版玄幻/仙侠/都市网文）",
        "bookSourceUrl": _ZONGHENG_BOOK,
        "bookSourceGroup": "内置推荐 · 中文网文",
        "bookSourceType": 0,
        "header": _CHROME_HEADER,
    },
    {
        "id": "builtin_novel_sfacg",
        "bookSourceName": "SF轻小说（正版中文轻小说 / 异世界网文）",
        "bookSourceUrl": "https://book.sfacg.com",
        "bookSourceGroup": "内置推荐 · 轻小说网文",
        "bookSourceType": 0,
        "header": _CHROME_HEADER,
        "searchUrl": "https://s.sfacg.com/?Key={{key}}&S=1&SS=0",
        "ruleSearch": {
            "bookList": "ul[style*=100%]", "name": "a.orange_link2@text",
            "bookUrl": "a.orange_link2@href", "coverUrl": "img@src",
        },
        "ruleBookInfo": {"tocUrl": "a[href*=MainIndex]@href"},
        "ruleToc": {"chapterList": "div.catalog-list li a", "chapterName": "text", "chapterUrl": "href"},
        "ruleContent": {"content": "div#ChapterBody@html"},
    },
    {
        "id": "builtin_novel_jjwxc",
        "bookSourceName": "晋江文学城（正版中文原创网文 · 免费章节）",
        "bookSourceUrl": "https://www.jjwxc.net",
        "bookSourceGroup": "内置推荐 · 原创网文",
        "bookSourceType": 0,
        "header": _CHROME_HEADER,
        "searchUrl": '/search.php?kw={{key}}&t=1,{"charset":"gbk"}',
        "ruleSearch": {"bookList": "h3.title", "name": "a.track@text||a@text", "bookUrl": "a.track@href||a@href"},
        "ruleToc": {"chapterList": "a[itemprop=url]", "chapterName": "text", "chapterUrl": "href"},
        "ruleContent": {"content": "div.novelbody@html"},
    },
    {
        "id": "builtin_novel_wikisource_zh",
        "bookSourceName": "维基文库（中文古典名著）",
        "bookSourceUrl": "https://zh.wikisource.org",
        "bookSourceGroup": "内置推荐 · 中文名著",
        "bookSourceType": 0,
        "header": _BUILTIN_HEADER,
        "searchUrl": _WIKI_SEARCH_URL,
        "ruleSearch": dict(_WIKI_SEARCH_RULE),
        "ruleToc": {
            "chapterList": "div.mw-parser-output li a||div.mw-parser-output dd a||div.mw-parser-output p a",
            "chapterName": "text", "chapterUrl": "href",
        },
        "ruleContent": {"content": "div.mw-parser-output@html"},
    },
    {
        "id": "builtin_comic_mangadex",
        "bookSourceName": "MangaDex 日漫官方源（简繁中/日/英连载日漫）",
        "bookSourceUrl": _MANGADEX_API,
        "bookSourceGroup": "内置推荐 · 正版日漫 API",
        "bookSourceType": 2,
        "header": json.dumps({"User-Agent": _MANGADEX_USER_AGENT}),
    },
    {
        "id": "builtin_comic_peppercarrot_cn",
        "bookSourceName": "小辣椒与胡萝卜（Pepper&Carrot 全彩中文漫画）",
        "bookSourceUrl": "https://www.peppercarrot.com",
        "bookSourceGroup": "内置推荐 · 全彩中文漫画",
        "bookSourceType": 2,
        "header": _BUILTIN_HEADER,
        "searchUrl": "/cn/webcomics/peppercarrot.html",
        "ruleSearch": dict(_PEPPERCARROT_SEARCH_RULE),
        "ruleToc": {"chapterList": "self", "chapterName": "本话全彩漫画", "chapterUrl": ""},
        "ruleContent": {"content": "div.webcomic-page img@src"},
    },
)


class _RegexWorker:
    def __init__(self):
        self._lock = threading.Lock()
        self.process = None

    def _start(self):
        # Keep editable regexes in a killable subprocess in both launch modes.
        command = ([sys.executable, "--internal-regex-worker-loop"] if getattr(sys, "frozen", False)
                   else [sys.executable, "-I", str(Path(__file__).resolve().parent.parent / "pc_regex_worker.py"), "--loop"])
        process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                   stderr=subprocess.DEVNULL,
                                   creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        requests, responses = Queue(), Queue()

        def exchange():
            try:
                with process.stdin, process.stdout:
                    while (data := requests.get()) is not None:
                        process.stdin.write(data)
                        process.stdin.flush()
                        line = process.stdout.readline(64 * 1024 * 1024)
                        if not line.endswith(b"\n"):
                            break
                        responses.put(json.loads(line))
            except (OSError, ValueError, RecursionError):
                pass
            finally:
                responses.put(None)

        thread = threading.Thread(target=exchange, daemon=True, name="MyReader regex I/O")
        self.process, self._requests, self._responses, self._thread = process, requests, responses, thread
        thread.start()

    def _stop(self):
        if self.process is not None:
            self._requests.put(None)
            self.process.kill()
            self.process.wait()
            self._thread.join()
            self.process = None

    def close(self):
        with self._lock:
            self._stop()

    def matches(self, pattern, page, deadline, limit):
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not self._lock.acquire(timeout=remaining):
            raise TimeoutError("Source pattern timed out")
        try:
            request_id = uuid.uuid4().hex
            data = json.dumps({"id": request_id, "pattern": pattern, "text": page, "limit": limit}).encode("utf-8")
            if self.process is None:
                self._start()
            self._requests.put(data + b"\n")
            response = self._responses.get(timeout=max(0, deadline - time.monotonic()))
            if not isinstance(response, dict) or response.get("id") != request_id:
                self._stop()
                raise ValueError("Source regex could not be applied")
            if "error" in response:
                raise ValueError("Source regex could not be applied")
            return response["matches"]
        except Empty as exc:
            self._stop()
            raise TimeoutError("Source pattern timed out") from exc
        except OSError as exc:
            self._stop()
            raise ValueError("Source regex could not be applied") from exc
        finally:
            self._lock.release()


_REGEX_WORKER = _RegexWorker()
atexit.register(_REGEX_WORKER.close)


class PcWebNovelScraper:
    TIMEOUT = 15
    LINK_PATTERN = r'<a[^>]+href=["\x27](?P<url>[^"\x27]+)["\x27][^>]*>(?P<title>.*?)</a>'
    SOURCE_FIELDS = ("name", "baseUrl", "searchUrlTemplate", "resultPattern", "chapterPattern", "contentPattern")

    @classmethod
    def default_sources(cls):
        sources = _normalize_legado_sources(BUILTIN_LEGADO_SOURCES)
        return [dict(source, id=builtin["id"]) for source, builtin in zip(sources, BUILTIN_LEGADO_SOURCES, strict=True)]

    @classmethod
    def validate_source(cls, source):
        if not isinstance(source, dict):
            raise ValueError("Source must be an object")
        clean = {}
        for key in cls.SOURCE_FIELDS:
            field = source.get(key, "")
            if not isinstance(field, str) or len(field) > 3000:
                raise ValueError(f"Invalid source {key}")
            clean[key] = field.strip()
        if not clean["baseUrl"] and clean["searchUrlTemplate"]:
            _, origin = _http_url(cls._search_url(clean["searchUrlTemplate"], "test"))
            parsed = urlsplit(cls._search_url(clean["searchUrlTemplate"], "test"))
            clean["baseUrl"] = f"{origin[0]}://{parsed.netloc}"
        if not clean["name"] or not clean["baseUrl"]:
            raise ValueError("Source name and base URL are required")
        _http_url(clean["baseUrl"])
        if clean["searchUrlTemplate"]:
            template = cls._search_url(clean["searchUrlTemplate"], "test")
            cls._resolve(clean["baseUrl"], template, clean)
        for field in ("resultPattern", "chapterPattern", "contentPattern"):
            if clean[field]:
                re.compile(clean[field], re.I | re.S)
        key = source.get("id") or uuid.uuid4().hex
        if not isinstance(key, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{1,80}", key):
            raise ValueError("Invalid source ID")
        clean.update(id=key, enabled=bool(source.get("enabled", True)))
        return clean

    @staticmethod
    def _resolve(base, href, source):
        url = urljoin(base, html.unescape(href.strip()))
        if _http_url(url)[1] != _http_url(source["baseUrl"])[1]:
            raise ValueError("URL is outside the configured source")
        return url

    @staticmethod
    def _search_url(template, query):
        encoded = quote_plus(query)
        return template.replace("{query}", encoded).replace("{keyword}", encoded).replace("%s", encoded)

    @staticmethod
    def _native_source(source):
        host = urlsplit(source.get("bookSourceUrl") or source.get("baseUrl") or "").hostname
        if source.get("id") == "builtin_novel_zongheng" or host in ("book.zongheng.com", "search.zongheng.com"):
            return "zongheng"
        if source.get("id") == "builtin_comic_mangadex" or host == "api.mangadex.org":
            return "mangadex"
        return ""

    @classmethod
    def _zongheng_search(cls, query, source, deadline):
        url = f"https://search.zongheng.com/search/book?keyword={quote_plus(query)}&pageNo=1&pageNum=20"
        base, data, _ = facade_attr("pc_engines", "_public_fetch", _public_fetch)(url, deadline, _WEB_PAGE_LIMIT,
                                      headers={"User-Agent": _CHROME_USER_AGENT, "Accept": "application/json"})
        results = []
        data = json.loads(data).get("data") or {}
        for item in (data.get("datas") or {}).get("list") or []:
            book_id = item.get("bookId")
            title = _readable_html(item.get("name") or "").text
            if not re.fullmatch(r"[0-9]+", str(book_id)) or not title:
                continue
            cover = item.get("coverUrl") or ""
            if cover.startswith("/") and not cover.startswith("//"):
                cover = f"https://static.zongheng.com/upload{cover}"
            results.append(cls._search_result({
                "title": title, "url": f"{_ZONGHENG_BOOK}/showchapter/{book_id}.html",
                "coverUrl": cls._rule_url(base, cover), "author": item.get("authorName") or "",
                "summary": _readable_html(item.get("description") or "").text,
            }, source, base))
        return results

    @staticmethod
    def _zongheng_html(url, deadline, referer=_ZONGHENG_BOOK + "/"):
        base, data, headers = facade_attr("pc_engines", "_public_fetch", _public_fetch)(url, deadline, _WEB_PAGE_LIMIT,
                                           headers={"User-Agent": _CHROME_USER_AGENT, "Referer": referer})
        return base, _RuleHtml(_decode_web_page(data, headers)).root

    @classmethod
    def _zongheng_details(cls, url, deadline):
        parsed, origin = _http_url(url)
        match = re.fullmatch(r"/showchapter/([0-9]+)\.html", parsed.path)
        if origin != ("https", "book.zongheng.com", 443) or not match:
            raise ValueError("Invalid Zongheng catalog URL")
        base, doc = cls._zongheng_html(url, deadline)
        chapters = {}
        for node in _select_nodes([doc], 'a[href*="/chapter/"]', False):
            chapter_url = cls._rule_url(base, node.attrs.get("href"))
            title = _readable_html(node.markup()).text
            if chapter_url and title:
                parsed, origin = _http_url(chapter_url)
                if origin == ("https", "book.zongheng.com", 443) and re.fullmatch(
                        rf"/chapter/{match[1]}/[0-9]+\.html", parsed.path):
                    chapters.setdefault(chapter_url, {"title": title, "url": chapter_url})
        return {"coverUrl": "", "intro": "", "referer": base, "chapters": list(chapters.values())[:2000]}

    @classmethod
    def _zongheng_payload(cls, url, deadline):
        parsed, origin = _http_url(url)
        chapter = re.fullmatch(r"/chapter/([0-9]+)/[0-9]+\.html", parsed.path)
        if origin != ("https", "book.zongheng.com", 443) or not chapter:
            raise ValueError("Invalid Zongheng chapter URL")
        referer = f"{_ZONGHENG_BOOK}/showchapter/{chapter[1]}.html"
        base, doc = cls._zongheng_html(url, deadline, referer)
        content = cls._field(doc, "div.content@html", deadline)
        content = _readable_html(content, skip_classes=_NOVEL_NOISE_CLASSES).text
        if _select_nodes([doc], ".reader-end.reader-order", False) or not content or re.search(
                r"(?:本章(?:节)?|该章(?:节)?|此章(?:节)?)(?:为|是)?\s*VIP|订阅本章|购买本章|请(?:先)?订阅|付费章节",
                content, re.I):
            content = _ZONGHENG_VIP
        elif _select_nodes([doc], ".reader-end.reader-app-download", False):
            content = _ZONGHENG_APP
        return {"content": content, "images": [], "referer": base, "sourceType": 0}

    @staticmethod
    def _mangadex_json(path, deadline):
        _, data, _ = _retry_public_get(_MANGADEX_API + path, deadline, _WEB_PAGE_LIMIT, headers={
            "User-Agent": _MANGADEX_USER_AGENT, "Accept": "application/json",
        })
        return json.loads(data)

    @staticmethod
    def _mangadex_text(translations, languages, fallback=False):
        for language in languages:
            for values in translations:
                if value := values.get(language):
                    return value
        if fallback:
            return next((value for values in translations for value in values.values() if value), "")
        return ""

    @classmethod
    def _mangadex_search(cls, query, source, deadline):
        path = (f"/manga?title={quote_plus(query)}&limit=20&includes[]=cover_art"
                "&hasAvailableChapters=true&order[followedCount]=desc&contentRating[]=safe&contentRating[]=suggestive")
        results = []
        for item in cls._mangadex_json(path, deadline).get("data") or []:
            manga_id = item.get("id") or ""
            attrs = item.get("attributes") or {}
            titles = [attrs.get("title") or {}, *(attrs.get("altTitles") or [])]
            title = cls._mangadex_text(titles, ("zh", "zh-hk", "en", "ja-ro", "ja"), fallback=True)
            if not re.fullmatch(_MANGADEX_ID, manga_id) or not title:
                continue
            cover = next((rel["attributes"]["fileName"] for rel in item.get("relationships", [])
                          if rel.get("type") == "cover_art" and (rel.get("attributes") or {}).get("fileName")), "")
            description = cls._mangadex_text([attrs.get("description") or {}], ("zh", "zh-hk", "en"))
            results.append(cls._search_result({
                "title": title, "url": f"{_MANGADEX_API}/manga/{manga_id}", "intro": description,
                "coverUrl": f"https://uploads.mangadex.org/covers/{manga_id}/{quote(cover, safe='')}.256.jpg" if cover else "",
            }, source, _MANGADEX_SITE))
        return results

    @staticmethod
    def _mangadex_path(url, endpoint):
        parsed, origin = _http_url(url)
        match = re.fullmatch(rf"/{endpoint}/({_MANGADEX_ID})/?", parsed.path)
        if origin != ("https", "api.mangadex.org", 443) or not match:
            raise ValueError("Invalid MangaDex URL")
        return match[0].rstrip("/")

    @classmethod
    def _mangadex_chapters(cls, book_url, source, lang="auto", *, deadline=None):
        if lang != "auto" and lang not in _MANGADEX_LANGUAGES:
            raise ValueError("Unsupported MangaDex language")
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        path = cls._mangadex_path(book_url, "manga")
        languages = _MANGADEX_LANGUAGES if lang == "auto" else (lang,)
        feed = path + "/feed?limit=100&order[chapter]=asc&includeExternalUrl=0"
        feed += "".join(f"&translatedLanguage[]={language}" for language in languages)
        priority = {language: i for i, language in enumerate(languages)}
        entries = []
        for offset in range(0, 500, 100):
            response = cls._mangadex_json(f"{feed}&offset={offset}", deadline)
            page = response.get("data") or []
            entries.extend(page[:100])
            total = response.get("total")
            if not page or (type(total) is int and offset + 100 >= total) or (total is None and len(page) < 100):
                break
        chapters = {}
        for item in entries:
            chapter_id = item.get("id") or ""
            attrs = item.get("attributes") or {}
            language = attrs.get("translatedLanguage")
            if (not re.fullmatch(_MANGADEX_ID, chapter_id) or language not in priority
                    or (attrs.get("pages") or 0) <= 0 or attrs.get("externalUrl")):
                continue
            number = str(attrs["chapter"]).strip() if attrs.get("chapter") is not None else ""
            numeric = Decimal(number) if re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", number) else None
            subtitle = (attrs.get("title") or "").strip()
            # Unnumbered extras can be distinct even within the same language.
            key = numeric if lang == "auto" and numeric is not None else chapter_id
            if key in chapters and chapters[key][0] <= priority[language]:
                continue
            title = f"[{_MANGADEX_LANGUAGES[language]}] " + (f"第 {number} 话" if number else "番外")
            if subtitle:
                title += f" · {subtitle}"
            chapters[key] = (priority[language], {"title": title, "url": f"{_MANGADEX_API}/at-home/server/{chapter_id}"}, numeric)
        order = sorted(chapters.values(), key=lambda entry: (entry[2] is None, entry[2] or 0))
        return [entry[1] for entry in order]

    @classmethod
    def _mangadex_payload(cls, url, deadline, quality="data-saver"):
        if quality not in ("data-saver", "data"):
            raise ValueError("Unsupported MangaDex image quality")
        data = cls._mangadex_json(cls._mangadex_path(url, "at-home/server"), deadline)
        base = data.get("baseUrl") or ""
        chapter = data.get("chapter") or {}
        digest = chapter.get("hash")
        saved = chapter.get("dataSaver") if quality == "data-saver" else None
        images = []
        if base and digest:
            _http_url(base)
            folder = "data-saver" if saved else "data"
            images = [f"{base.rstrip('/')}/{folder}/{quote(digest, safe='')}/{quote(name, safe='')}"
                      for name in (saved or chapter.get("data") or [])]
        return {"content": "", "images": images, "referer": _MANGADEX_SITE, "sourceType": 2}

    @classmethod
    def _fetch(cls, url, source, deadline):
        url = cls._resolve(source["baseUrl"], url, source)
        origin = _http_url(url)[1]
        scheme, host, port = origin
        referer = f"{scheme}://{host}" if port in (80, 443) else f"{scheme}://{host}:{port}"
        final_url, data, headers = facade_attr("pc_engines", "_public_fetch", _public_fetch)(url, deadline, 4 * 1024 * 1024, headers={"Referer": referer})
        return final_url, _decode_web_page(data, headers)

    @staticmethod
    def _matches(pattern, page, deadline, limit):
        return _REGEX_WORKER.matches(pattern, page, deadline, limit)

    @classmethod
    def _links(cls, base, source, matches):
        links = []
        seen = set()
        for whole, groups, named in matches:
            url = named.get("url") or named.get("href") or named.get("bookUrl")
            title = named.get("title") or named.get("name")
            if not url and len(groups) >= 2:
                url, title = groups[:2]
                if title and re.match(r"(?:https?://|[/.#])", title) and not re.match(r"(?:https?://|[/.#])", url or ""):
                    url, title = title, url
            if not url or not title:
                continue
            try:
                url = cls._resolve(base, url, source)
            except ValueError:
                continue
            title = " ".join(_readable_html(title).text.split())
            if title and url not in seen:
                seen.add(url)
                links.append({"title": title, "url": url,
                              **{key: _readable_html(named[key]).text for key in ("author", "summary") if named.get(key)}})
        return links

    @classmethod
    def _search_source(cls, query, source, deadline):
        native = cls._native_source(source)
        if source.get("id") == "builtin_novel_wikisource_zh":
            keyword = query.strip("《》 ")
            for title, page in _WIKI_CLASSICS.items():
                if keyword in (title, page.split("_")[0], page):
                    url = "https://zh.wikisource.org/wiki/" + quote(page)
                    return [cls._search_result({"title": title, "url": url}, source, url)]
        if source.get("id") == "builtin_comic_peppercarrot_cn":
            return cls._pepper_search(query, source, deadline)
        if native == "zongheng":
            return cls._zongheng_search(query, source, deadline)
        if native == "mangadex":
            return cls._mangadex_search(query, source, deadline)
        if source.get("format") == "legado":
            return cls._search_legado(query, source, deadline)
        template, pattern = source.get("searchUrlTemplate"), source.get("resultPattern")
        if not template:
            return []
        url, page = cls._fetch(cls._search_url(template, query), source, deadline)
        links = cls._links(url, source, cls._matches(pattern or cls.LINK_PATTERN, page, deadline, 100))
        return [cls._search_result(link, source, url) for link in links]

    @staticmethod
    def _search_result(link, source, referer):
        return dict(link, bookUrl=link["url"], sourceId=source["id"], sourceName=source["name"],
                    sourceType=source_type(source), author=link.get("author", ""), coverUrl=link.get("coverUrl", ""),
                    intro=link.get("intro", link.get("summary", "")), referer=referer)

    @classmethod
    def _pepper_episodes(cls, source, deadline):
        # Search and opening the result share one public index. Keep it local to this server.
        cache = source.get("_catalog_cache", {})
        expires, cached = cache.get(_PEPPER_CATALOG, (0, None))
        if cached and time.monotonic() < expires:
            return cached
        base, doc = cls._fetch_legado(_PEPPER_CATALOG, source, deadline)
        if not isinstance(doc, _RuleNode):
            raise ValueError("漫画目录格式异常，请稍后重试。")
        episodes = {}
        for figure in _select_nodes([doc], "figure.thumbnail", False):
            url = cls._rule_url(base, cls._field(figure, "a@href", deadline))
            match = re.fullmatch(r"https://www\.peppercarrot\.com/cn/webcomic/ep(\d{1,4})_[^/?#]+\.html", url)
            title = cls._field(figure, _PEPPERCARROT_SEARCH_RULE["name"], deadline)
            if match and title:
                cover = cls._field(figure, "img@data-src||img@src", deadline)
                episodes[int(match[1])] = {"title": title, "url": url, "coverUrl": cls._rule_url(base, cover)}
        ordered = [episodes[number] for number in sorted(episodes)]
        if ordered:
            cache[_PEPPER_CATALOG] = (time.monotonic() + 180, ordered)
        return ordered

    @classmethod
    def _pepper_search(cls, query, source, deadline):
        keyword = re.sub(r"[\s&《》]+", "", query.casefold()).replace("and", "")
        series = keyword and any(keyword in alias for alias in (
            _PEPPER_TITLE, "小辣椒與胡蘿蔔", "小辣椒与萝卜头", "peppercarrot"))
        episodes = cls._pepper_episodes(source, deadline)
        if series and episodes:
            book = {"title": _PEPPER_TITLE, "url": _PEPPER_CATALOG, "author": "David Revoy",
                    "coverUrl": episodes[0]["coverUrl"], "intro": f"中文全彩漫画 · 共 {len(episodes)} 话"}
            return [cls._search_result(book, source, _PEPPER_CATALOG)]
        return [cls._search_result(episode, source, _PEPPER_CATALOG) for episode in episodes
                if query.casefold() in episode["title"].casefold()]

    @classmethod
    def _fetch_legado(cls, template, source, deadline, query=None):
        if not isinstance(template, str):
            raise ValueError("An HTTP URL is required")
        base = source["baseUrl"]
        url, method, body, request_headers, charset = _legado_request(template, base, query, deadline=deadline)
        if source.get("id") == "builtin_novel_jjwxc":
            url = cls._jjwxc_https(url)
        headers = _legado_headers(source.get("header"), deadline=deadline, base=base)
        origins = {_http_url(base)[1]}
        search_template = source.get("searchUrl", "")
        if template == search_template and not _SCRIPT_START.search(search_template):
            origins.add(_http_url(url)[1])
        elif search_template and not _SCRIPT_START.search(search_template):
            try:
                search_url = _legado_request(search_template, base, "")[0]
                origins.add(_http_url(search_url)[1])
            except ValueError:
                pass
        if _http_url(url)[1] not in origins:
            headers = {key: value for key, value in headers.items() if key == "user-agent"}
            request_headers = {key: value for key, value in request_headers.items()
                               if key not in {"cookie", "authorization", "proxy-authorization"}}
        fetch = facade_attr("pc_engines", "_public_fetch", _public_fetch)
        if method == "GET" and source["id"] in {"builtin_comic_peppercarrot_cn", "builtin_novel_wikisource_zh"}:
            fetch = _retry_public_get
        final, data, response_headers = fetch(
            url, deadline, _WEB_PAGE_LIMIT, method=method, body=body, headers={**headers, **request_headers},
            **({"cookies": source["_cookies"]} if "_cookies" in source else {}))
        return final, _rule_document(_decode_web_page(data, response_headers, charset))

    @staticmethod
    def _rule_url(base, value, *, allow_options=False):
        if not isinstance(value, str) or not value.strip():
            return ""
        try:
            parts = _split_legado_url(value.strip()) if allow_options else [value.strip()]
            url = urljoin(base, html.unescape(parts[0]).replace(" ", "%20"))
            _http_url(url)
            return ",".join((url, *parts[1:]))
        except ValueError:
            return ""

    @staticmethod
    def _field(context, rule, deadline, default="text"):
        values = _legado_rule(context, rule or "", deadline, default=default)
        if default == "text" and rule and "&&" in _without_scripts(rule).split("##", 1)[0]:
            return "\n".join(values)
        return values[0] if values else ""

    @staticmethod
    def _heuristic_field(node, keys):
        if isinstance(node, dict):
            return next((node[key] for key in keys if isinstance(node.get(key), str) and node[key].strip()), "")
        return ""

    @staticmethod
    def _jjwxc_https(url):
        if url.startswith("http://www.jjwxc.net/"):
            return "https://" + url.removeprefix("http://")
        return url

    @classmethod
    def _search_legado(cls, query, source, deadline):
        template = source.get("searchUrl")
        if not template:
            return []
        static_catalog = not _SCRIPT_START.search(template) and not any(
            match[1] != "page" for match in _LEGADO_SEARCH_TOKEN.finditer(template))
        keyword = query.casefold()
        base, doc = cls._fetch_legado(template, source, deadline, query)
        rules = source["ruleSearch"]
        list_rule = rules.get("bookList", "")
        nodes = _legado_rule(doc, list_rule, deadline, nodes=True) if list_rule.strip() else []
        heuristic = not nodes
        if heuristic:
            if isinstance(doc, _RuleNode):
                nodes = _select_nodes([doc], ".bookbox,.book-item,.search-result,.item", False)
                nodes = nodes or _select_nodes([doc], "a[href]", False)
            else:
                for path in ("$.data.list[*]", "$.data.books[*]", "$.data[*]", "$.list[*]", "$.books[*]", "$"):
                    nodes = [node for node in _json_path(doc, path) if isinstance(node, dict)]
                    if nodes:
                        break
        links, fallback = [], []
        seen = set()
        for node in (nodes if static_catalog else nodes[:200]):
            title = cls._field(node, rules.get("name"), deadline)
            href = cls._field(node, rules.get("bookUrl"), deadline, "href")
            author = cls._field(node, rules.get("author"), deadline)
            cover = cls._field(node, rules.get("coverUrl"), deadline, "src")
            intro = cls._field(node, rules.get("intro"), deadline)
            if isinstance(node, _RuleNode):
                title = title or cls._field(node, "h2@text||h3@text||a@text", deadline)
                href = href or cls._field(node, "a@href", deadline)
                cover = cover or cls._field(node, "img@data-src||img@data-original||img@src", deadline)
            else:
                title = title or cls._heuristic_field(node, ("title", "name", "bookName", "novelName"))
                href = href or cls._heuristic_field(node, ("bookUrl", "url", "href", "link"))
                author = author or cls._heuristic_field(node, ("author", "writer"))
                cover = cover or cls._heuristic_field(node, ("coverUrl", "cover", "image", "pic"))
                intro = intro or cls._heuristic_field(node, ("intro", "summary", "description"))
            if not static_catalog and heuristic and isinstance(node, _RuleNode) and not rules.get("name"):
                if not any(word in f"{title} {author}".casefold() for word in keyword.split()):
                    continue
            url = cls._rule_url(base, href, allow_options=True)
            if source["id"] == "builtin_novel_jjwxc":
                url = cls._jjwxc_https(url)
            if title and url and url not in seen:
                seen.add(url)
                intro = _readable_html(intro).text
                results = links
                if static_catalog and keyword not in title.casefold() and keyword not in intro.casefold():
                    if len(fallback) == 30:
                        continue
                    results = fallback
                results.append(cls._search_result({
                    "title": title, "url": url, "author": author,
                    "coverUrl": cls._rule_url(base, cover), "intro": intro,
                }, source, base))
                if len(links) == (40 if static_catalog else 100):
                    break
        return links or fallback

    @classmethod
    def search(cls, query, sources):
        if not isinstance(query, str) or not query.strip():
            raise ValueError("A search query is required")
        enabled = [source for source in sources if source.get("enabled", True)]
        if not enabled:
            return []
        deadline = time.monotonic() + cls.TIMEOUT
        pool = ThreadPoolExecutor(max_workers=min(8, len(enabled)), thread_name_prefix="Novel search")
        try:
            futures = [pool.submit(cls._search_source, query.strip(), source, deadline) for source in enabled]
            completed, _ = wait(futures, timeout=max(0, deadline - time.monotonic()))
            hits = []
            throttled = None
            for future in futures:
                if future in completed:
                    try:
                        hits.extend(future.result())
                    except WebRateLimited as exc:
                        throttled = exc
                    except (OSError, ValueError, TypeError, AttributeError, KeyError, RecursionError, re.error):
                        continue
            if not hits and throttled:
                raise throttled
            return hits
        finally:
            pool.shutdown(wait=False, cancel_futures=True)

    @classmethod
    def health_check(cls, keyword, sources):
        results = []
        for offset in range(0, len(sources), 8):
            batch = sources[offset:offset + 8]
            started = time.monotonic()
            deadline = started + 8
            checks = [{"id": source["id"], "name": source["name"], "stage": "search"} for source in batch]
            pool = ThreadPoolExecutor(max_workers=len(batch), thread_name_prefix="Source health")
            try:
                futures = [pool.submit(cls._check_source, keyword, source, check, deadline)
                           for source, check in zip(batch, checks)]
                done, _ = wait(futures, timeout=max(0, deadline - time.monotonic()))
                for check, future in zip(checks, futures):
                    status, detail = future.result() if future in done else ("timeout", "Source timed out")
                    elapsed = check.get("elapsed", 8)
                    results.append({"id": check["id"], "name": check["name"], "stage": check["stage"],
                                    "status": status, "detail": detail, "latencyMs": round(elapsed * 1000)})
            finally:
                pool.shutdown(wait=False, cancel_futures=True)
        return results

    @classmethod
    def _check_source(cls, keyword, source, check, deadline):
        started = time.monotonic()
        try:
            books = cls._search_source(keyword, source, deadline)
            _remaining_web_time(deadline)
            if not books:
                return "empty", "No matching titles"
            check["stage"] = "toc"
            chapters = cls.fetch_book_details(books[0]["bookUrl"], source, deadline=deadline,
                                              direct_fallback=False)["chapters"]
            _remaining_web_time(deadline)
            if not chapters:
                return "empty", "No chapters"
            check["stage"] = "content"
            payload = cls.chapter_payload(chapters[0]["url"], source, deadline=deadline)
            _remaining_web_time(deadline)
            if payload.get("content") in (_ZONGHENG_VIP, _ZONGHENG_APP):
                return "empty", payload["content"]
            if not (payload.get("images") if source_type(source) == 2 else payload.get("content", "").strip()):
                return "empty", "No chapter content"
            return "ok", "First chapter available"
        except (OSError, HTTPException, ValueError, TypeError, KeyError, AttributeError, RecursionError, re.error) as exc:
            reason = getattr(exc, "reason", exc)
            if time.monotonic() >= deadline or isinstance(reason, TimeoutError):
                return "timeout", "Source timed out"
            return "error", str(exc)[:200] or type(exc).__name__
        finally:
            check["elapsed"] = min(8, time.monotonic() - started)

    @classmethod
    def fetch_chapters(cls, url, source, lang="auto", *, deadline=None):
        if source.get("format") == "legado" or cls._native_source(source):
            return cls.fetch_book_details(url, source, lang, deadline=deadline)["chapters"]
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        base, page = cls._fetch(url, source, deadline)
        pattern = source.get("chapterPattern")
        links = cls._links(base, source, cls._matches(pattern or cls.LINK_PATTERN, page, deadline, 2000))
        return links if links or pattern else [{"title": "正文 / 本话直读", "url": url}]

    chapters = fetch_chapters

    @classmethod
    def fetch_chapter_content(cls, url, source, *, deadline=None):
        if source.get("format") == "legado" or cls._native_source(source):
            return cls.chapter_payload(url, source, deadline=deadline)["content"]
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        _, page = cls._fetch(url, source, deadline)
        if pattern := source.get("contentPattern"):
            matches = cls._matches(pattern, page, deadline, 1)
            if not matches:
                raise ValueError("Chapter content pattern did not match")
            whole, groups, named = matches[0]
            page = named.get("content") or named.get("text") or next((part for part in groups if part is not None), whole)
        return _readable_html(page, skip_classes=_NOVEL_NOISE_CLASSES).text

    @classmethod
    def fetch_book_details(cls, url, source, lang="auto", *, deadline=None, direct_fallback=True):
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        native = cls._native_source(source)
        if native == "zongheng":
            return cls._zongheng_details(url, deadline)
        if native == "mangadex":
            return {"coverUrl": "", "intro": "", "referer": _MANGADEX_SITE,
                    "chapters": cls._mangadex_chapters(url, source, lang, deadline=deadline)}
        if source.get("format") != "legado":
            return {"chapters": cls.fetch_chapters(url, source, deadline=deadline)}
        if not isinstance(url, str) or not url.strip():
            raise ValueError("An HTTP URL is required")
        if source["id"] == "builtin_comic_peppercarrot_cn" and url in (
                _PEPPER_CATALOG, "https://www.peppercarrot.com/cn/webcomics/index.html"):
            episodes = cls._pepper_episodes(source, deadline)
            if not episodes:
                raise ValueError("未找到小辣椒与胡萝卜的中文分话目录，请稍后重试。")
            return {"coverUrl": episodes[0]["coverUrl"], "intro": "", "referer": _PEPPER_CATALOG,
                    "chapters": [{"title": ep["title"], "url": ep["url"]} for ep in episodes]}
        rules = source["ruleToc"]
        list_rule = rules.get("chapterList", "").strip()
        if list_rule.casefold() == "self":
            _legado_request(url, source["baseUrl"])
            title = rules.get("chapterName", "").strip() or ("本话全彩漫画" if source_type(source) == 2 else "全文直读")
            return {"coverUrl": "", "intro": "", "referer": url, "chapters": [{"title": title, "url": url}]}
        base, doc = cls._fetch_legado(url, source, deadline)
        if (source["id"] == "builtin_novel_wikisource_zh"
                and unquote(urlsplit(url).path).rstrip("/").split("/")[-1] in _WIKI_CLASSICS.values()):
            return cls._wiki_catalog(base, doc, deadline)
        jjwxc = source["id"] == "builtin_novel_jjwxc"
        info = source["ruleBookInfo"]
        result = {"coverUrl": cls._rule_url(base, cls._field(doc, info.get("coverUrl"), deadline, "src")),
                  "intro": _readable_html(cls._field(doc, info.get("intro"), deadline)).text,
                  "referer": base}
        toc = cls._rule_url(base, cls._field(doc, info.get("tocUrl"), deadline, "href"), allow_options=True)
        if toc and toc != base:
            base, doc = cls._fetch_legado(toc, source, deadline)
        chapters, seen = [], set()
        for page_url, page_doc in cls._legado_pages(toc or url, base, doc, rules.get("nextTocUrl"), source, deadline, 8):
            chapters.extend(cls._legado_chapters(page_url, page_doc, rules, source, deadline, seen, 2000 - len(chapters)))
            if len(chapters) >= 2000:
                break
        if list_rule.startswith("-"):
            chapters.reverse()
        if source["id"] in ("builtin_novel_wikisource_zh", "builtin_novel_wikibooks_zh"):
            site = _http_url(base)[1]
            subpage = unquote(urlsplit(base).path).rstrip("/") + "/"
            chapters = [chapter for chapter in chapters if _http_url(chapter["url"])[1] == site
                        and unquote(urlsplit(chapter["url"]).path).startswith(subpage)]
        if not chapters and not jjwxc and (direct_fallback or not list_rule):
            chapters = [{"title": "正文 / 本话直读", "url": url}]
        return dict(result, chapters=chapters)

    @classmethod
    def _wiki_catalog(cls, base, doc, deadline):
        if not isinstance(doc, _RuleNode):
            raise ValueError("维基文库未返回有效目录，请稍后重试。")
        prefix = unquote(urlsplit(base).path).rstrip("/") + "/"
        chapters = {}
        for node in _select_nodes([doc], ".mw-parser-output a[href]", False):
            url = cls._rule_url(base, node.attrs["href"])
            parsed = urlsplit(url)
            if parsed.netloc != "zh.wikisource.org" or parsed.scheme != "https" or parsed.query:
                continue
            match = re.fullmatch(re.escape(prefix) + r"第([0-9]{1,4})回", unquote(parsed.path))
            if not match:
                continue
            # Some editions put the subtitle outside the anchor, in the same list item.
            parent = node.parent
            title = cls._field(node, "text", deadline)
            if parent.tag == "li" and sum(isinstance(p, _RuleNode) and p.tag == "a" for p in parent.parts) == 1:
                title = cls._field(parent, "text", deadline) or title
            if title:
                chapters.setdefault(int(match[1]), {"title": " ".join(title.split()),
                                                     "url": parsed._replace(fragment="").geturl()})
        if not chapters:
            raise ValueError("维基文库未返回有效回目，请稍后重试。")
        return {"coverUrl": "", "intro": "", "referer": base,
                "chapters": [chapters[number] for number in sorted(chapters)]}

    @classmethod
    def _legado_pages(cls, url, base, doc, next_rule, source, deadline, limit):
        def request_key(value):
            target, method, body, _, _ = _legado_request(value, source["baseUrl"])
            return urlsplit(target)._replace(fragment="").geturl(), method, body

        if not next_rule:
            yield base, doc
            return
        _, method, body = initial = request_key(url)
        seen = {initial}
        pending = []
        for count in range(limit):
            final = urlsplit(base)._replace(fragment="").geturl(), method, body
            seen.add(final)
            if doc is not None:
                yield base, doc
                if count + 1 == limit:
                    return
                for value in _legado_rule(doc, next_rule, deadline, default="href"):
                    next_url = cls._rule_url(base, value, allow_options=True)
                    if next_url:
                        pending.append((next_url, request_key(next_url)))
            pending = [(next_url, key) for next_url, key in pending if key not in seen]
            if not pending or count + 1 == limit:
                return
            _remaining_web_time(deadline)
            next_url, key = pending.pop(0)
            _, method, body = key
            base, doc = cls._fetch_legado(next_url, source, deadline)
            final = urlsplit(base)._replace(fragment="").geturl(), method, body
            if final in seen:
                doc = None
            seen.add(key)

    @classmethod
    def _legado_chapters(cls, base, doc, rules, source, deadline, seen, limit):
        jjwxc = source["id"] == "builtin_novel_jjwxc"
        list_rule = rules.get("chapterList", "").strip()
        list_rule = list_rule.removeprefix("-").removeprefix("+")
        nodes = _legado_rule(doc, list_rule, deadline, nodes=True) if list_rule.strip() else []
        if not nodes and not jjwxc:
            if isinstance(doc, _RuleNode):
                nodes = _select_nodes([doc], "#list a,#chapters a,.chapters a,.chapter-list a,.catalog a,dl dd a", False)
                if not nodes:
                    nodes = [node for node in _select_nodes([doc], "a[href]", False)
                             if TextBookParser.CHAPTER.fullmatch(cls._field(node, "text", deadline))
                             or re.search(r"(?i)(?:chapter|chapt|/chap/|/read/)", node.attrs.get("href") or "")]
            else:
                for path in ("$.data.chapters[*]", "$.data.list[*]", "$.chapters[*]", "$.list[*]", "$.data[*]", "$"):
                    nodes = [node for node in _json_path(doc, path) if isinstance(node, dict)]
                    if nodes:
                        break
        chapters = []
        for node in nodes:
            title = cls._field(node, rules.get("chapterName"), deadline)
            href = cls._field(node, rules.get("chapterUrl"), deadline, "href")
            if isinstance(node, _RuleNode):
                title = title or cls._field(node, "a@text||text", deadline)
                href = href or cls._field(node, "a@href||href", deadline)
                if source["id"] == "builtin_novel_sfacg":
                    title = node.attrs.get("title") or title
                    # Image-only front matter has no text and blocks sequential TXT downloads.
                    if re.fullmatch(r"封面\s*&\s*彩插\s*&\s*版权信息", title.strip()):
                        continue
            else:
                title = title or cls._heuristic_field(node, ("title", "name", "chapterName"))
                href = href or cls._heuristic_field(node, ("chapterUrl", "url", "href", "link"))
            chapter_url = cls._rule_url(base, href, allow_options=True)
            if jjwxc:
                chapter_url = cls._jjwxc_https(chapter_url)
                if not chapter_url.startswith("https://www.jjwxc.net/onebook.php?") or "chapterid=" not in chapter_url:
                    continue
            if title and chapter_url and chapter_url not in seen:
                seen.add(chapter_url)
                chapters.append({"title": title, "url": chapter_url})
                if len(chapters) == limit:
                    break
        return chapters

    @classmethod
    def chapter_payload(cls, url, source, quality="data-saver", *, deadline=None):
        if deadline is None:
            deadline = time.monotonic() + cls.TIMEOUT
        native = cls._native_source(source)
        if native == "zongheng":
            return cls._zongheng_payload(url, deadline)
        if native == "mangadex":
            return cls._mangadex_payload(url, deadline, quality)
        kind = source_type(source)
        if source.get("format") != "legado":
            return {"content": cls.fetch_chapter_content(url, source, deadline=deadline),
                    "images": [], "referer": url, "sourceType": kind}
        base, doc = cls._fetch_legado(url, source, deadline)
        rules = source["ruleContent"]
        if source["id"] == "builtin_comic_peppercarrot_cn":
            # Never fall back to page decorations or the episode index thumbnails.
            if not isinstance(doc, _RuleNode):
                raise ValueError("漫画分话格式异常，请稍后重试。")
            images = list(dict.fromkeys(
                image for node in _select_nodes([doc], ".webcomic-page img", False)
                if (image := cls._rule_url(base, node.attrs.get("data-src") or node.attrs.get("src")))))
            if not images:
                raise ValueError("未找到本话漫画图片，请稍后重试。")
            return {"content": "\n".join(images), "images": images, "referer": base, "sourceType": 2}
        pages = cls._legado_pages(url, base, doc, rules.get("nextContentUrl"), source, deadline, 6)
        if kind == 2:
            images = list(dict.fromkeys(image for page_url, page_doc in pages
                                       for image in cls._comic_images(page_doc, rules.get("content", ""), page_url, deadline)))
            return {"content": "\n".join(images), "images": images, "referer": base, "sourceType": kind}
        parts = (cls._legado_text(page_doc, rules, source, deadline) for _, page_doc in pages)
        return {"content": "\n\n".join(part for part in parts if part), "images": [], "referer": base, "sourceType": kind}

    @staticmethod
    def _legado_text(doc, rules, source, deadline):
        rule = rules.get("content", "")
        if source["id"] == "builtin_novel_wikisource_zh" and isinstance(doc, _RuleNode):
            for node in _select_nodes([doc], "#headerContainer,#footerContainer,.ws-noexport", False):
                node.parts.clear()
        jjwxc = source["id"] == "builtin_novel_jjwxc"
        values = _legado_rule(doc, "div.novelbody #paragraph_comment_content@html", deadline) if jjwxc else []
        if not values:
            values = _legado_rule(doc, rule, deadline)
            if jjwxc:
                values = values[:1]
        if not values and source["id"] in ("builtin_novel_wikisource_zh", "builtin_novel_sfacg"):
            raise ValueError("书源未返回章节正文，请稍后重试或在官网查看。")
        if not values and not jjwxc:
            fallback = ("#content@html||#booktxt@html||.chapter-content@html||article@html||main@html||body@html"
                        if isinstance(doc, _RuleNode) else "$.data.content||$.content||$.text")
            values = _legado_rule(doc, fallback, deadline)
        content = _readable_html("\n\n".join(values), skip_classes=_NOVEL_NOISE_CLASSES).text
        if jjwxc:
            content = re.sub(r"\n{3,}", "\n\n", _JJWXC_NOISE.sub("", content))
        if not content and isinstance(doc, _RuleNode) and not rule:
            content = _readable_html(doc.markup(), skip_classes=_NOVEL_NOISE_CLASSES).text
        if replace := _without_scripts(rules.get("replaceRegex", "")):
            parts = replace.removeprefix("##").split("##", 2)
            pattern, replacement, first = (parts + ["", ""])[:3]
            content = _rule_replace(content, pattern, replacement, deadline, first=bool(first))
        return content.strip()

    @classmethod
    def _comic_images(cls, doc, rule, base, deadline):
        def image_nodes(context):
            return ([context] if context.tag == "img" else []) + [node for node in context.descendants() if node.tag == "img"]

        def image_values(nodes, attrs=("data-src", "data-original", "src")):
            return [next((node.attrs[attr] for attr in attrs if node.attrs.get(attr)
                          and not node.attrs[attr].startswith("data:")), "") for node in nodes]

        if isinstance(doc, _RuleNode):
            alternatives = rule.split("||") if not _SCRIPT_START.search(rule) else []
            attrs = ("src", "data-src", "data-original")
            chains = [part.rsplit("@", 1) for part in alternatives]
            if len(chains) > 1 and all(len(chain) == 2 and chain[0] == chains[0][0] and chain[1] in attrs for chain in chains):
                selected = _legado_rule(doc, chains[0][0], deadline, nodes=True)
                values = image_values([node for root in selected for node in image_nodes(root)],
                                      [chain[1] for chain in chains])
            else:
                values = _legado_rule(doc, rule, deadline, default="outerHtml")
            links = []
            for value in values:
                if value.lstrip().startswith("<"):
                    links.extend(image_values(image_nodes(_RuleHtml(value).root)))
                else:
                    links.extend(value.splitlines())
            if not any(cls._rule_url(base, value) for value in links):
                scopes = _select_nodes([doc], "#chapter-content,#content,.chapter-content,.comic-content,.reading-content,article,main", False)
                links = image_values([node for root in (scopes or [doc]) for node in image_nodes(root)])
        else:
            links = _legado_rule(doc, rule, deadline)
            if not links:
                for path in (rule, "$.data.images[*]", "$.images[*]", "$.data.pages[*]", "$.pages[*]", "$"):
                    links = [value if isinstance(value, str) else cls._heuristic_field(value, ("url", "src", "image", "img"))
                             for value in _json_path(doc, path)] if path else []
                    if any(links):
                        break
            links = [url for value in links for url in value.splitlines()]
        return list(dict.fromkeys(url for value in links if (url := cls._rule_url(base, value))))[:2000]


def download_comic_to_cbz(source, chapters, output, reporter, *, progress_range=(0, 1)):
    """Write a staged CBZ in the supplied catalog order and return its page count."""
    extensions = {mime: extension for extension, mime in reversed(_IMAGE_TYPES.items())}
    user_agent = online_image_user_agent(source)
    page_count = 0
    with ZipFile(output, "w", compression=ZIP_STORED) as archive:
        for chapter_index, chapter in enumerate(chapters, 1):
            reporter.check_cancelled()
            result = PcWebNovelScraper.chapter_payload(chapter["url"], source)
            images = result["images"]
            if not images:
                raise ValueError(f"No comic images found for {chapter['title']}")
            if page_count + len(images) > 20_000:
                raise ValueError("Comic archive exceeds 20,000 pages")
            for page_index, url in enumerate(images, 1):
                completed = (chapter_index - 1 + (page_index - 1) / len(images)) / len(chapters)
                start, end = progress_range
                reporter.update(start + (end - start) * completed,
                                f"{chapter['title']} · {page_index}/{len(images)}")
                data, mime = fetch_online_image(url, result["referer"], user_agent=user_agent, reporter=reporter,
                                                **({"cookies": source["_cookies"]} if "_cookies" in source else {}))
                archive.writestr(f"{chapter_index:04d}/{page_index:04d}{extensions[mime]}", data)
                page_count += 1
    return page_count

