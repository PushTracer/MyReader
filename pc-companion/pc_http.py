"""Bounded desktop HTTP connections and coalesced server-sent events."""

import errno
import select
import socket
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import suppress
from http.server import HTTPServer


_EVENT_TOPICS = ("library", "progress", "tasks", "peers", "handoff", "subscriptions")
_DISCONNECT_ERRORS = {
    errno.EPIPE, errno.ECONNRESET, errno.ECONNABORTED, errno.ETIMEDOUT, errno.ESHUTDOWN, errno.ENOTCONN,
}
_BUSY_RESPONSE = b"HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"


def drain_small_rejected_body(connection, body, *, max_bytes=16 * 1024, seconds=0.05):
    """Discard only a small framed body before closing a rejected Windows request.

    Receiving raw bytes is not authorization. Do not parse them or wait for a
    large upload. Winsock may reset a connection and drop its status response
    when the server closes with request bytes still unread.
    """
    if body is None or not 0 < body.remaining <= max_bytes:
        return
    read = getattr(body.stream, "read1", None)
    if read is None:
        return
    original = connection.gettimeout()
    deadline = time.monotonic() + seconds
    try:
        while body.remaining:
            time_left = deadline - time.monotonic()
            if time_left <= 0:
                break
            connection.settimeout(time_left)
            chunk = read(min(body.remaining, 4096))
            if not chunk:
                break
            body.remaining -= len(chunk)
    except OSError:
        pass  # The rejected response may still be delivered before teardown.
    finally:
        with suppress(OSError):
            connection.settimeout(original)


class EventHub:
    """Keep one revision per topic, so slow clients cannot accumulate an event queue."""

    def __init__(self):
        self._condition = threading.Condition()
        self._versions = dict.fromkeys(_EVENT_TOPICS, 0)
        self._subscribers = 0
        self._closed = False

    @property
    def has_subscribers(self):
        with self._condition:
            return not self._closed and self._subscribers > 0

    def publish(self, topic):
        with self._condition:
            if not self._closed:
                self._versions[topic] += 1
                self._condition.notify_all()

    def subscribe(self):
        with self._condition:
            if self._closed:
                return None
            self._subscribers += 1
            return _EventSubscription(self)

    def close(self):
        with self._condition:
            self._closed = True
            self._condition.notify_all()


class _EventSubscription:
    def __init__(self, hub):
        self._hub = hub
        self._seen = hub._versions.copy()
        self._closed = False

    def _ready(self):
        return self._closed or self._hub._closed or self._seen != self._hub._versions

    def wait(self, timeout):
        with self._hub._condition:
            self._hub._condition.wait_for(self._ready, timeout)
            if self._closed or self._hub._closed:
                return None
            versions = self._hub._versions
            changes = [(topic, version) for topic, version in versions.items() if self._seen[topic] != version]
            self._seen.update(changes)
            return changes

    def close(self):
        with self._hub._condition:
            if not self._closed:
                self._closed = True
                self._hub._subscribers -= 1
                self._hub._condition.notify_all()


class ThreadingHTTPServer(HTTPServer):
    allow_reuse_address = True
    MAX_WORKERS = 64
    MAX_QUEUED_REQUESTS = 32
    MAX_EVENT_STREAMS = 8
    REQUEST_TIMEOUT_SECONDS = 30.0
    SSE_HEARTBEAT_SECONDS = 15.0

    def __init__(self, *args, **kwargs):
        self._connections = set()
        self._event_streams = {}
        self._connections_lock = threading.Lock()
        self._closing = threading.Event()
        self._request_slots = threading.BoundedSemaphore(self.MAX_WORKERS + self.MAX_QUEUED_REQUESTS)
        self._event_slots = threading.BoundedSemaphore(self.MAX_EVENT_STREAMS)
        self._request_pool = ThreadPoolExecutor(self.MAX_WORKERS, thread_name_prefix="MyReader HTTP")
        self._event_pool = ThreadPoolExecutor(self.MAX_EVENT_STREAMS, thread_name_prefix="MyReader SSE")
        super().__init__(*args, **kwargs)

    def get_request(self):
        request, address = super().get_request()
        with self._connections_lock:
            if self._closing.is_set():
                request.close()
                raise OSError("HTTP server is closing")
            request.settimeout(self.REQUEST_TIMEOUT_SECONDS)
            self._connections.add(request)
        return request, address

    def process_request(self, request, client_address):
        if self._request_slots.acquire(blocking=False):
            with self._connections_lock:
                if not self._closing.is_set():
                    self._request_pool.submit(self._run_request, request, client_address)
                    return
            self._request_slots.release()
        else:
            # Drain one bounded read so Winsock can deliver the overload response
            # before closing a socket with unread request bytes.
            with suppress(OSError):
                request.settimeout(0.02)
                with suppress(OSError):
                    request.recv(64 * 1024)
                request.sendall(_BUSY_RESPONSE)
        self.shutdown_request(request)

    def _run_request(self, request, client_address):
        try:
            if not self._closing.is_set():
                self.finish_request(request, client_address)
        except (ConnectionError, TimeoutError):
            pass
        except OSError as exc:
            if (not self._closing.is_set() and exc.errno not in _DISCONNECT_ERRORS
                    and getattr(exc, "winerror", None) not in (64, 995, 10038, 10053, 10054, 10058)):
                self.handle_error(request, client_address)
        except Exception:
            self.handle_error(request, client_address)
        finally:
            with self._connections_lock:
                handed_off = request in self._event_streams
            try:
                if not handed_off:
                    self.shutdown_request(request)
            finally:
                self._request_slots.release()

    def start_event_stream(self, request, hub, send_headers):
        """Reserve a long-lived slot, send headers, then transfer the socket to it."""
        if not self._event_slots.acquire(blocking=False):
            return False
        subscription = hub.subscribe()
        if subscription is None:
            self._event_slots.release()
            return False
        with self._connections_lock:
            accepted = (not self._closing.is_set() and request in self._connections
                        and request not in self._event_streams)
            if accepted:
                self._event_streams[request] = subscription
        if not accepted:
            subscription.close()
            self._event_slots.release()
            return False

        handed_off = False
        try:
            send_headers()
            with self._connections_lock:
                if not self._closing.is_set():
                    self._event_pool.submit(self._run_event_stream, request, subscription)
                    handed_off = True
            return True
        finally:
            if not handed_off:
                self._release_event_stream(request, subscription)

    def _run_event_stream(self, request, subscription):
        try:
            request.sendall(b": connected\n\n")
            heartbeat = time.monotonic() + self.SSE_HEARTBEAT_SECONDS
            while not self._closing.is_set():
                updates = subscription.wait(max(0, min(1.0, heartbeat - time.monotonic())))
                if updates is None or select.select([request], [], [], 0)[0]:
                    # A stream expects no input and a readable socket also signals peer EOF.
                    return
                if updates:
                    data = "".join(f'event: {topic}\ndata: {{"version":{version}}}\n\n' for topic, version in updates)
                    request.sendall(data.encode("ascii"))
                elif time.monotonic() >= heartbeat:
                    request.sendall(b": heartbeat\n\n")
                else:
                    continue
                heartbeat = time.monotonic() + self.SSE_HEARTBEAT_SECONDS
        except (OSError, ValueError):
            pass
        finally:
            try:
                self.shutdown_request(request)
            finally:
                self._release_event_stream(request, subscription)

    def _release_event_stream(self, request, subscription):
        subscription.close()
        with self._connections_lock:
            self._event_streams.pop(request, None)
        self._event_slots.release()

    def shutdown_request(self, request):
        with self._connections_lock:
            try:
                super().shutdown_request(request)
            finally:
                self._connections.discard(request)

    def server_close(self):
        with self._connections_lock:
            if self._closing.is_set():
                return
            self._closing.set()
            for subscription in self._event_streams.values():
                subscription.close()
            for request in self._connections:
                with suppress(OSError):
                    request.shutdown(socket.SHUT_RDWR)
                # Socket.makefile() can otherwise defer socket.close() on a blocked read.
                with suppress(OSError):
                    socket.close(request.detach())
        super().server_close()
        self._event_pool.shutdown(wait=True)
        self._request_pool.shutdown(wait=True)


class EmbeddedHTTPServer(ThreadingHTTPServer):
    def server_bind(self):
        if sys.platform == "win32":
            # Winsock address reuse can let two servers bind the same port.
            self.allow_reuse_address = False
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()
