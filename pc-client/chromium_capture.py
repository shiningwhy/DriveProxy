import base64
import json
import shutil
import subprocess
import tempfile
import time
from pathlib import Path

import requests
import websocket


class ChromiumSession:
    """A reusable mobile Chromium instance controlled through DevTools Protocol."""

    def __init__(self, browser, user_agent):
        self.browser = browser
        self.user_agent = user_agent
        self.profile = tempfile.mkdtemp(prefix="driveproxy-cdp-")
        self.process = None
        self.ws = None
        self.command_id = 0
        self.events = []
        try:
            self._start()
        except Exception:
            self.close()
            raise

    def _start(self):
        command = [
            self.browser, "--headless=new", "--disable-gpu", "--no-first-run",
            "--no-default-browser-check", "--disable-extensions",
            "--disable-blink-features=AutomationControlled", "--disable-dev-shm-usage",
            "--hide-scrollbars", "--touch-events=enabled", "--force-device-scale-factor=2",
            "--window-size=412,915", f"--user-agent={self.user_agent}",
            f"--user-data-dir={self.profile}", "--remote-debugging-port=0",
            "--remote-allow-origins=*",
        ]
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        self.process = subprocess.Popen(
            command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            creationflags=flags
        )
        active = Path(self.profile) / "DevToolsActivePort"
        deadline = time.time() + 20
        port = None
        while time.time() < deadline and self.process.poll() is None:
            if active.exists():
                lines = active.read_text(encoding="utf-8", errors="ignore").splitlines()
                if lines:
                    port = int(lines[0])
                    break
            time.sleep(0.1)
        if not port:
            raise RuntimeError("Chromium не открыл порт DevTools.")
        targets = requests.get(f"http://127.0.0.1:{port}/json/list", timeout=5).json()
        target = next((x for x in targets if x.get("type") == "page"), None)
        if not target:
            raise RuntimeError("Chromium не создал вкладку для захвата.")
        self.ws = websocket.create_connection(
            target["webSocketDebuggerUrl"], timeout=0.25,
            suppress_origin=True, enable_multithread=True
        )
        self.cdp("Page.enable")
        self.cdp("Network.enable", {
            "maxTotalBufferSize": 100000000, "maxResourceBufferSize": 20000000
        })
        self.cdp("Emulation.setDeviceMetricsOverride", {
            "width": 412, "height": 915, "deviceScaleFactor": 2, "mobile": True
        })
        self.cdp("Network.setUserAgentOverride", {
            "userAgent": self.user_agent, "platform": "Android", "mobile": True
        })

    def cdp(self, method, params=None, wait=10):
        self.command_id += 1
        current = self.command_id
        self.ws.send(json.dumps({
            "id": current, "method": method, "params": params or {}
        }))
        end = time.time() + wait
        while time.time() < end:
            try:
                message = json.loads(self.ws.recv())
            except websocket.WebSocketTimeoutException:
                continue
            if "method" in message:
                self.events.append(message)
            if message.get("id") == current:
                if "error" in message:
                    raise RuntimeError(message["error"].get("message", method))
                return message.get("result", {})
        raise TimeoutError(f"Тайм-аут CDP: {method}")

    def reload(self):
        """Reload the currently open remote page without creating a new URL navigation request."""
        self.cdp("Page.reload", {"ignoreCache": False})
        self._wait_for_network_quiet(timeout=12.0, quiet=1.0)

    def tap(self, x, y, scroll_x=0, scroll_y=0, viewport_width=0):
        """Replay a tap after converting Android WebView CSS pixels to Chromium CSS pixels."""
        metrics = self.cdp("Runtime.evaluate", {
            "expression": "({width: window.innerWidth, height: window.innerHeight})",
            "returnByValue": True
        }).get("result", {}).get("value", {})
        width = max(1.0, float(metrics.get("width", 412)))
        height = max(1.0, float(metrics.get("height", 915)))

        # New clients send CSS-pixel coordinates and the actual WebView CSS width.
        # Older clients send normalized coordinates (or 412x915 physical pixels).
        if viewport_width and float(viewport_width) > 1:
            factor = width / float(viewport_width)
            px = float(x) * factor
            py = float(y) * factor
            sx = float(scroll_x) * factor
            sy = float(scroll_y) * factor
        else:
            px = float(x) * width
            py = float(y) * height
            sx = 0.0
            sy = float(scroll_y) * height

        sx = max(0.0, sx)
        sy = max(0.0, sy)
        self.cdp("Runtime.evaluate", {
            "expression": f"window.scrollTo({sx:.4f}, {sy:.4f})"
        })
        px = min(width - 1, max(0, px))
        py = min(height - 1, max(0, py))
        self.cdp("Input.dispatchMouseEvent", {
            "type": "mouseMoved", "x": px, "y": py, "button": "none"
        })
        self.cdp("Input.dispatchMouseEvent", {
            "type": "mousePressed", "x": px, "y": py,
            "button": "left", "clickCount": 1
        })
        self.cdp("Input.dispatchMouseEvent", {
            "type": "mouseReleased", "x": px, "y": py,
            "button": "left", "clickCount": 1
        })

    def _load_lazy_content(self):
        expression = """(async () => {
          const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
          let previousHeight = 0;
          for (let i = 0; i < 12; i++) {
            const height = Math.max(document.body.scrollHeight, document.documentElement.scrollHeight);
            if (i > 1 && height <= previousHeight && window.scrollY + window.innerHeight >= height) break;
            previousHeight = height;
            window.scrollTo(0, Math.min(window.scrollY + Math.max(window.innerHeight * 0.82, 500), height));
            await wait(160);
          }
          window.scrollTo(0, 0);
          await wait(250);
          return true;
        })()"""
        try:
            self.cdp("Runtime.evaluate", {
                "expression": expression, "awaitPromise": True,
                "returnByValue": True, "userGesture": True
            }, wait=15)
        except Exception:
            pass

    def _wait_for_network_quiet(self, timeout=3.0, quiet=0.5):
        deadline = time.monotonic() + timeout
        last_activity = time.monotonic()
        while time.monotonic() < deadline:
            try:
                message = json.loads(self.ws.recv())
            except websocket.WebSocketTimeoutException:
                if time.monotonic() - last_activity >= quiet:
                    break
                continue
            if message.get("method", "").startswith("Network."):
                last_activity = time.monotonic()
                self.events.append(message)

    def capture(self, url=None, load_lazy=False):
        self.events = []
        started = time.monotonic()
        if url:
            self.cdp("Page.navigate", {"url": url})
        # Wait for load and a short network-idle window instead of a fixed 18 seconds.
        # A hard limit prevents analytics or long polling from holding the request forever.
        deadline = time.monotonic() + 9
        # The load event may have arrived while waiting for Page.navigate's response.
        loaded = (not url) or any(event.get("method") == "Page.loadEventFired" for event in self.events)
        last_network_activity = time.monotonic()
        while time.monotonic() < deadline:
            try:
                message = json.loads(self.ws.recv())
            except websocket.WebSocketTimeoutException:
                if loaded and time.monotonic() - last_network_activity >= 0.75:
                    break
                continue
            if "method" not in message:
                continue
            method = message["method"]
            if method.startswith("Network."):
                last_network_activity = time.monotonic()
            if method == "Page.loadEventFired":
                loaded = True
                last_network_activity = time.monotonic()
            self.events.append(message)
            if loaded and time.monotonic() - last_network_activity >= 1.25:
                break

        if url and load_lazy:
            self._load_lazy_content()
            self._wait_for_network_quiet()

        frame_tree = self.cdp("Page.getFrameTree")
        main_frame = frame_tree.get("frameTree", {}).get("frame", {})
        final_url = main_frame.get("url") or url
        main_frame_id = main_frame.get("id")
        main_document = next((
            event for event in reversed(self.events)
            if event.get("method") == "Network.responseReceived"
            and event.get("params", {}).get("type") == "Document"
            and event.get("params", {}).get("frameId") == main_frame_id
        ), None)
        title = ""
        try:
            title = self.cdp(
                "Runtime.evaluate",
                {"expression": "document.title", "returnByValue": True}
            ).get("result", {}).get("value", "")
        except Exception:
            pass

        if main_document:
            response_info = main_document.get("params", {}).get("response", {})
            mime = (response_info.get("mimeType") or "").lower()
            if mime.startswith((
                "text/plain", "application/json", "application/xml", "text/xml",
                "application/javascript", "text/csv"
            )):
                body_result = self.cdp("Network.getResponseBody", {
                    "requestId": main_document["params"]["requestId"]
                }, wait=20)
                body = body_result.get("body", "")
                raw = base64.b64decode(body) if body_result.get("base64Encoded") else body.encode("utf-8")
                return {
                    "kind": "text", "text": raw.decode("utf-8", errors="replace"),
                    "content_type": response_info.get("mimeType", "text/plain"),
                    "status_code": response_info.get("status", 200),
                    "url": final_url, "title": title,
                    "elapsed": round(time.monotonic() - started, 2),
                }

        snapshot = self.cdp("Page.captureSnapshot", {"format": "mhtml"}, wait=35)
        archive = snapshot.get("data", "")
        if not isinstance(archive, str):
            raise RuntimeError(
                f"DevTools вернул неожиданный тип MHTML: {type(archive).__name__}."
            )
        archive = archive.lstrip("\\ufeff")
        header_probe = archive[:8192].lower()
        has_mime_header = (
            "mime-version:" in header_probe
            or "content-type: multipart/related" in header_probe
            or "snapshot-content-location:" in header_probe
            or "from: <saved by blink>" in header_probe
        )
        has_multipart = "boundary=" in header_probe or "content-location:" in header_probe
        archive_bytes = archive.encode("utf-8")
        if len(archive_bytes) < 256 or not (has_mime_header and has_multipart):
            preview = repr(archive[:350])
            raise RuntimeError(
                "Chromium вернул ответ, который не похож на MHTML "
                f"(размер: {len(archive_bytes)} байт; начало: {preview})."
            )
        return {
            "kind": "archive", "archive": archive_bytes,
            "url": final_url, "title": title,
            "elapsed": round(time.monotonic() - started, 2),
        }

    def close(self):
        if self.ws:
            try:
                self.ws.close()
            except Exception:
                pass
            self.ws = None
        if self.process and self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.process.kill()
        self.process = None
        shutil.rmtree(self.profile, ignore_errors=True)


def capture_page(browser, url, user_agent):
    """Compatibility helper for one-off captures."""
    session = ChromiumSession(browser, user_agent)
    try:
        return session.capture(url)
    finally:
        session.close()
