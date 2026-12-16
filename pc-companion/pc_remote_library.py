"""User-configured WebDAV and OPDS libraries."""

import base64
import ctypes
import json
import mimetypes
import re
import sys
import uuid
import xml.etree.ElementTree as ET
from http.client import HTTPException
from pathlib import PurePosixPath
from urllib.error import URLError
from urllib.parse import unquote, urljoin, urlsplit, urlunsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


CATALOG_LIMIT = 8 * 1024 * 1024
CACHE_LIMIT = 512 * 1024 * 1024
DAV_BODY = b"""<?xml version="1.0" encoding="utf-8"?>
<propfind xmlns="DAV:"><prop><displayname/><resourcetype/><getcontenttype/>
<getcontentlength/></prop></propfind>"""


def checked_url(value):
    if not isinstance(value, str) or len(value) > 4096 or re.search(r"[\x00-\x20\x7f\\]", value):
        raise ValueError("Invalid remote library URL")
    url = urlsplit(value)
    if url.scheme not in ("http", "https") or not url.hostname or url.username is not None or url.fragment:
        raise ValueError("Enter an HTTP or HTTPS URL without embedded credentials")
    if url.port == 0:
        raise ValueError("Invalid remote library port")
    return url


def origin(url):
    return url.scheme, url.hostname, url.port or (443 if url.scheme == "https" else 80)


def linked_url(root, base, href, *, webdav=False):
    target = checked_url(urljoin(base, href))
    if origin(target) != origin(checked_url(root)):
        raise ValueError("Link points to a different origin")
    if webdav:
        root_path = unquote(urlsplit(root).path).rstrip("/")
        path = unquote(target.path).rstrip("/")
        if (re.search(r"\\|[\x00-\x1f]", path) or any(part in (".", "..") for part in path.split("/"))
                or (path != root_path and not path.startswith(root_path + "/"))):
            raise ValueError("WebDAV link points outside the configured library")
    return target.geturl()


class SameOriginRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if req.get_method() == "PROPFIND":
            raise ValueError("Configure the final WebDAV URL")
        root = getattr(req, "myreader_root", req.full_url)
        webdav = getattr(req, "myreader_webdav", False)
        linked_url(root, req.full_url, newurl, webdav=webdav)
        redirect = super().redirect_request(req, fp, code, msg, headers, newurl)
        if redirect:
            redirect.myreader_root, redirect.myreader_webdav = root, webdav
        return redirect


def dpapi(value, *, decrypt=False):
    class Blob(ctypes.Structure):
        _fields_ = [("size", ctypes.c_uint32), ("data", ctypes.c_void_p)]

    buf = ctypes.create_string_buffer(value)
    source, dest = Blob(len(value), ctypes.addressof(buf)), Blob()
    crypt = ctypes.windll.crypt32
    operation = crypt.CryptUnprotectData if decrypt else crypt.CryptProtectData
    if not operation(ctypes.byref(source), None, None, None, None, 1, ctypes.byref(dest)):
        raise OSError("Windows could not access the saved remote library password")
    try:
        return ctypes.string_at(dest.data, dest.size)
    finally:
        ctypes.windll.kernel32.LocalFree(ctypes.c_void_p(dest.data))


class RemoteLibraries:
    def __init__(self, supported_extensions):
        self.extensions = supported_extensions
        self.passwords = {}
        self.opener = build_opener(SameOriginRedirect())

    @staticmethod
    def public(record):
        return {key: record[key] for key in ("id", "type", "name", "url", "username")}

    def configure(self, data, previous=None):
        kind = data.get("type")
        if kind not in ("webdav", "opds"):
            raise ValueError("Select WebDAV or OPDS")
        url = checked_url(data.get("url"))
        if kind == "webdav":
            url = url._replace(path=url.path.rstrip("/") + "/")
        name, username, password = (data.get(key, "") for key in ("name", "username", "password"))
        if any(not isinstance(value, str) or len(value) > 1024 for value in (name, username, password)):
            raise ValueError("Invalid remote library settings")
        if ":" in username:
            raise ValueError("Username cannot contain a colon")
        source_id = previous["id"] if previous else uuid.uuid4().hex
        record = {"id": source_id, "type": kind, "url": urlunsplit(url),
                  "name": name.strip() or url.hostname, "username": username}
        same_login = previous and previous["username"] == username and origin(checked_url(previous["url"])) == origin(url)
        if password and not username:
            raise ValueError("A username is required with a password")
        if password:
            if sys.platform == "win32":
                record["protectedPassword"] = base64.b64encode(dpapi(password.encode())).decode()
            else:
                self.passwords[source_id] = password
        elif same_login and previous.get("protectedPassword"):
            record["protectedPassword"] = previous["protectedPassword"]
        elif not same_login:
            self.passwords.pop(source_id, None)
        return record

    def open(self, record, location, *, method="GET", headers=None, data=None):
        url = linked_url(record["url"], record["url"], location, webdav=record["type"] == "webdav")
        headers = {"Accept-Encoding": "identity", **(headers or {})}
        if record["username"]:
            credential = record.get("protectedPassword")
            password = (dpapi(base64.b64decode(credential), decrypt=True).decode() if credential
                        else self.passwords.get(record["id"], ""))
            headers["Authorization"] = "Basic " + base64.b64encode(f"{record['username']}:{password}".encode()).decode()
        request = Request(url, data=data, headers=headers, method=method)
        request.myreader_root = record["url"]
        request.myreader_webdav = record["type"] == "webdav"
        try:
            return self.opener.open(request, timeout=15)
        except (ConnectionError, TimeoutError, HTTPException) as exc:
            # An upstream disconnect is not a broken connection to our own browser.
            raise URLError("The remote library did not complete the request") from exc

    def media(self, url, content_type):
        mime = content_type.split(";", 1)[0].strip().lower() if isinstance(content_type, str) else ""
        extension = PurePosixPath(unquote(urlsplit(url).path)).suffix.lower()
        if extension not in self.extensions:
            extension = {"application/epub+zip": ".epub", "application/vnd.comicbook+zip": ".cbz"}.get(
                mime, mimetypes.guess_extension(mime))
        return extension if extension in self.extensions else None

    def browse(self, record, location):
        if record["type"] == "webdav":
            options = {"method": "PROPFIND", "headers": {"Depth": "1", "Content-Type": "application/xml"}, "data": DAV_BODY}
        else:
            options = {"headers": {"Accept": "application/opds+json, application/atom+xml, application/xml"}}
        try:
            with self.open(record, location, **options) as response:
                data = response.read(CATALOG_LIMIT + 1)
                location = response.geturl()
                mime = response.headers.get_content_type()
        except (ConnectionError, TimeoutError, HTTPException) as exc:
            raise URLError("The remote library did not complete its response") from exc
        if len(data) > CATALOG_LIMIT:
            raise ValueError("Remote catalog is too large")
        is_json = record["type"] == "opds" and ("json" in mime or data.lstrip().startswith(b"{"))
        if not is_json and re.search(rb"<!\s*(?:DOCTYPE|ENTITY)", data.replace(b"\0", b""), re.I):
            raise ValueError("Catalog XML declarations are unsupported")
        result = []

        def add(title, href, kind, mime=""):
            if not isinstance(href, str) or not href:
                return False
            try:
                url = linked_url(record["url"], location, href, webdav=record["type"] == "webdav")
            except ValueError:
                return False
            extension = self.media(url, mime) if kind == "book" else None
            if (kind == "book" and not extension or
                    kind == "folder" and url.rstrip("/") == location.rstrip("/")):
                return False
            title = title if isinstance(title, str) else ""
            result.append({"title": title or PurePosixPath(unquote(urlsplit(url).path)).name or url,
                           "url": url, "kind": kind, "extension": extension})
            return True

        if record["type"] == "webdav":
            for entry in ET.fromstring(data).findall("{DAV:}response"):
                href = entry.findtext("{DAV:}href")
                for propstat in entry.findall("{DAV:}propstat"):
                    prop = propstat.find("{DAV:}prop")
                    if prop is None or " 200 " not in (propstat.findtext("{DAV:}status") or " 200 "):
                        continue
                    kind = "folder" if prop.find("{DAV:}resourcetype/{DAV:}collection") is not None else "book"
                    add(prop.findtext("{DAV:}displayname"), href, kind, prop.findtext("{DAV:}getcontenttype") or "")
                    break
        elif is_json:
            feed = json.loads(data)
            if not isinstance(feed, dict):
                raise ValueError("Invalid OPDS 2 catalog")
            for entry in self._records(feed.get("navigation")):
                add(entry.get("title"), entry.get("href"), "folder")
            for entry in self._records(feed.get("publications")):
                metadata = entry.get("metadata")
                if not isinstance(metadata, dict):
                    metadata = {}
                for link in self._records(entry.get("links")):
                    rel = link.get("rel", [])
                    if any("acquisition" in value for value in self._rels(rel)):
                        if add(metadata.get("title"), link.get("href"), "book", link.get("type", "")):
                            break
            for link in self._records(feed.get("links")):
                if "next" in self._rels(link.get("rel")):
                    add("下一页", link.get("href"), "folder")
        else:
            atom = {"a": "http://www.w3.org/2005/Atom"}
            feed = ET.fromstring(data)
            for entry in feed.findall("a:entry", atom):
                for link in entry.findall("a:link", atom):
                    if self._opds_link(link, entry.findtext("a:title", namespaces=atom), add):
                        break
            for link in feed.findall("a:link", atom):
                if link.get("rel") == "next":
                    add("下一页", link.get("href"), "folder")
        return {"location": location, "items": result}

    @staticmethod
    def _records(value):
        return [record for record in value if isinstance(record, dict)] if isinstance(value, list) else []

    @staticmethod
    def _rels(value):
        if isinstance(value, str):
            return [value]
        return [rel for rel in value if isinstance(rel, str)] if isinstance(value, list) else []

    @staticmethod
    def _opds_link(link, title, add):
        mime = link.get("type", "")
        if "acquisition" in link.get("rel", ""):
            return add(title, link.get("href"), "book", mime)
        if mime.startswith("application/atom+xml"):
            return add(title, link.get("href"), "folder")
        return False
