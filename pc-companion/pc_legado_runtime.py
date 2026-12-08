"""Bounded JavaScript transforms and origin-scoped Legado cookies."""

import json
import time
from http.cookiejar import Cookie, CookieJar
from urllib.request import Request


def run_script(script, result, *, deadline, **bindings):
    import quickjs

    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("Source timed out")
    if len(script) > 32_768:
        raise ValueError("Legado script exceeds 32 KiB")
    variables = {"result": result, **bindings}
    packed = json.dumps(variables, ensure_ascii=True, allow_nan=False)
    if len(packed) > 8 * 1024 * 1024:
        raise ValueError("Legado script input exceeds 8 MiB")
    vm = quickjs.Context()
    vm.set_memory_limit(32 * 1024 * 1024)
    vm.set_max_stack_size(256 * 1024)
    vm.set_time_limit(min(remaining, 0.1))
    assignments = "\n".join(f"var {key} = values[{json.dumps(key)}];" for key in variables)
    # Only structured input crosses into or out of a fresh VM. There are no host callables.
    try:
        output = vm.eval(
            "(function(stringify, parse) { var values = parse(" + json.dumps(packed) + ");\n"
            + assignments + "\nvar output = eval(" + json.dumps(script)
            + "); return stringify(typeof output === 'undefined' ? result : output); })(JSON.stringify, JSON.parse)"
        )
    except (quickjs.JSException, ValueError) as exc:
        raise ValueError("Legado script failed or exceeded its resource limits") from exc
    if not isinstance(output, str) or len(output) > 1024 * 1024:
        raise ValueError("Legado script output exceeds 1 MiB or is not JSON")
    return json.loads(output)


class ScopedCookies:
    def __init__(self, load, save, lock, source):
        self.load = load
        self.save = save
        self.lock = lock
        self.source = source

    def _key(self, origin):
        return json.dumps([self.source, *origin], separators=(",", ":"))

    def _jar(self, key):
        jar = CookieJar()
        for record in self.load(key):
            try:
                fields = dict(record)
                fields["rest"] = fields.pop("_rest", {})
                jar.set_cookie(Cookie(**fields))
            except (TypeError, ValueError, KeyError):
                continue
        jar.clear_expired_cookies()
        return jar

    def header(self, url, origin):
        with self.lock:
            request = Request(url)
            self._jar(self._key(origin)).add_cookie_header(request)
            return request.get_header("Cookie")

    def receive(self, url, origin, response, headers):
        if not headers.get_all("Set-Cookie"):
            return
        with self.lock:
            key = self._key(origin)
            jar = self._jar(key)
            jar.extract_cookies(response, Request(url))
            records = [vars(cookie) for cookie in jar if len(cookie.name) + len(cookie.value or "") <= 4096]
            self.save(key, records[-64:])
