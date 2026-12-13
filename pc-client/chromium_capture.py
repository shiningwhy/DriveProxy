import base64
import json
import os
import shutil
import subprocess
import tempfile
import time
from pathlib import Path

import requests
import websocket


def capture_page(browser, url, user_agent):
    """Capture a rendered Chromium page as a self-contained MHTML archive using CDP."""
    profile = tempfile.mkdtemp(prefix="driveproxy-cdp-")
    process = None
    ws = None
    try:
        command = [
            browser, "--headless=new", "--disable-gpu", "--no-first-run",
            "--no-default-browser-check", "--disable-extensions",
            "--disable-blink-features=AutomationControlled", "--disable-dev-shm-usage",
            "--hide-scrollbars", "--touch-events=enabled", "--force-device-scale-factor=2",
            "--window-size=412,915", f"--user-agent={user_agent}",
            f"--user-data-dir={profile}", "--remote-debugging-port=0",
            "--remote-allow-origins=*",
        ]
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        process = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                   creationflags=flags)
        active = Path(profile) / "DevToolsActivePort"
        deadline = time.time() + 20
        port = None
        while time.time() < deadline and process.poll() is None:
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
        ws = websocket.create_connection(target["webSocketDebuggerUrl"], timeout=2,
                                         suppress_origin=True, enable_multithread=True)
        command_id = 0
        events = []

        def cdp(method, params=None, wait=10):
            nonlocal command_id
            command_id += 1
            current = command_id
            ws.send(json.dumps({"id": current, "method": method, "params": params or {}}))
            end = time.time() + wait
            while time.time() < end:
                try:
                    message = json.loads(ws.recv())
                except websocket.WebSocketTimeoutException:
                    continue
                if "method" in message:
                    events.append(message)
                if message.get("id") == current:
                    if "error" in message:
                        raise RuntimeError(message["error"].get("message", method))
                    return message.get("result", {})
            raise TimeoutError(f"Тайм-аут CDP: {method}")

        cdp("Page.enable")
        cdp("Network.enable", {"maxTotalBufferSize": 100000000, "maxResourceBufferSize": 20000000})
        cdp("Emulation.setDeviceMetricsOverride", {
            "width": 412, "height": 915, "deviceScaleFactor": 2, "mobile": True
        })
        cdp("Network.setUserAgentOverride", {
            "userAgent": user_agent, "platform": "Android", "mobile": True
        })
        cdp("Page.navigate", {"url": url})
        # Let the document and late-loading resources settle; this is a snapshot, not a live proxy.
        end = time.time() + 18
        while time.time() < end:
            try:
                message = json.loads(ws.recv())
                if "method" in message:
                    events.append(message)
            except websocket.WebSocketTimeoutException:
                pass
            except websocket.WebSocketConnectionClosedException:
                raise RuntimeError("Соединение с Chromium завершилось до снимка.")
        frame_tree = cdp("Page.getFrameTree")
        main_frame = frame_tree.get("frameTree", {}).get("frame", {})
        final_url = main_frame.get("url") or url
        main_frame_id = main_frame.get("id")
        main_document = next((
            event for event in reversed(events)
            if event.get("method") == "Network.responseReceived"
            and event.get("params", {}).get("type") == "Document"
            and event.get("params", {}).get("frameId") == main_frame_id
        ), None)
        title = ""
        try:
            title = cdp("Runtime.evaluate", {"expression": "document.title", "returnByValue": True}) \
                .get("result", {}).get("value", "")
        except Exception:
            pass
        if main_document:
            response_info = main_document.get("params", {}).get("response", {})
            mime = (response_info.get("mimeType") or "").lower()
            if mime.startswith(("text/plain", "application/json", "application/xml", "text/xml",
                                "application/javascript", "text/csv")):
                body_result = cdp("Network.getResponseBody", {
                    "requestId": main_document["params"]["requestId"]
                }, wait=20)
                body = body_result.get("body", "")
                raw = base64.b64decode(body) if body_result.get("base64Encoded") else body.encode("utf-8")
                return {
                    "kind": "text", "text": raw.decode("utf-8", errors="replace"),
                    "content_type": response_info.get("mimeType", "text/plain"),
                    "status_code": response_info.get("status", 200),
                    "url": final_url, "title": title,
                }
        snapshot = cdp("Page.captureSnapshot", {"format": "mhtml"}, wait=35)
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
        if len(archive.encode("utf-8")) < 256 or not (has_mime_header and has_multipart):
            preview = repr(archive[:350])
            raise RuntimeError(
                "Chromium вернул ответ, который не похож на MHTML "
                f"(размер: {len(archive.encode('utf-8'))} байт; начало: {preview})."
            )
        return {"kind": "archive", "archive": archive.encode("utf-8"),
                "url": final_url, "title": title}
    finally:
        if ws:
            try:
                ws.close()
            except Exception:
                pass
        if process and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
        shutil.rmtree(profile, ignore_errors=True)
