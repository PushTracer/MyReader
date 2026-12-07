"""DNS-SD discovery shares the LAN peer registry with the UDP beacon."""

import socket
import threading
import time

SERVICE_TYPE = "_myreader._tcp.local."


class PcDnssd:
    def __init__(self, peer_manager, device_info, local_ips, port):
        self.peers = peer_manager
        self.device_info = device_info
        self.local_ips = local_ips
        self.port = port
        self.stop = threading.Event()
        self.thread = threading.Thread(target=self._run, daemon=True, name="MyReader DNS-SD")
        self.thread.start()

    def _run(self):
        try:
            from zeroconf import IPVersion, ServiceBrowser, ServiceInfo, ServiceStateChange, Zeroconf
        except ImportError:
            return

        def discovered(zeroconf, service_type, name, state_change):
            with lock:
                if len(pending) < 256:
                    pending[name] = state_change
            wake.set()

        def resolve(zc, name, local):
            info = zc.get_service_info(SERVICE_TYPE, name, timeout=900)
            if info is None:
                return
            props = {key.decode("utf-8"): (value or b"").decode("utf-8")
                     for key, value in info.properties.items()}
            device_id = props.get("deviceId", "")
            for address in info.parsed_addresses(IPVersion.V4Only):
                if address not in local and self.peers._is_discovery_address(address):
                    self.peers._remember(address, info.port, {
                        "deviceId": device_id,
                        "deviceName": props.get("deviceName") or name.split(".", 1)[0],
                        "isPcHost": props.get("isPcHost", "").lower() in ("1", "true"),
                        "itemCount": int(props.get("itemCount", 0)),
                    })
                    return True

        pending, lock = {}, threading.Lock()
        wake = threading.Event()
        current = None
        known = set()
        next_refresh = 0
        self.wake = wake
        try:
            with Zeroconf(ip_version=IPVersion.V4Only) as zc:
                browser = ServiceBrowser(zc, SERVICE_TYPE, handlers=[discovered])
                try:
                    while not self.stop.is_set():
                        refresh = time.monotonic() >= next_refresh
                        ips = tuple(self.local_ips()) if refresh else current
                        if ips != current:
                            if current:
                                zc.unregister_service(advertisement)
                            if ips:
                                data = self.device_info()
                                device_id = data["deviceId"]
                                advertisement = ServiceInfo(
                                    SERVICE_TYPE, f"MyReader-{device_id}.{SERVICE_TYPE}",
                                    addresses=[socket.inet_aton(ip) for ip in ips], port=self.port,
                                    properties={"deviceId": device_id, "deviceName": data["deviceName"][:60],
                                                "isPcHost": "true", "itemCount": str(data["itemCount"])},
                                    server=f"myreader-{device_id}.local.",
                                )
                                zc.register_service(advertisement)
                            current = ips
                        if refresh:
                            next_refresh = time.monotonic() + 7
                        with lock:
                            names = pending.copy()
                            pending.clear()
                        for name, change in names.items():
                            if change == ServiceStateChange.Removed:
                                known.discard(name)
                        requested = {name for name, change in names.items() if change != ServiceStateChange.Removed}
                        if refresh:
                            requested |= known
                        for name in requested:
                            if self.stop.is_set():
                                break
                            try:
                                if resolve(zc, name, current):
                                    known.add(name)
                                else:
                                    known.discard(name)
                            except (OSError, ValueError, TypeError):
                                known.discard(name)
                        wake.wait(2)
                        wake.clear()
                finally:
                    browser.cancel()
        except (OSError, ValueError):
            # The legacy UDP transport is still available if multicast is unavailable.
            return

    def close(self):
        self.stop.set()
        if hasattr(self, "wake"):
            self.wake.set()
        self.thread.join()
