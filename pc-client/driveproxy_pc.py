import base64
import hashlib
import json
import os
import secrets
import subprocess
import threading
import time
import tkinter as tk
import urllib.parse
import webbrowser
from pathlib import Path
from tkinter import messagebox, ttk
from tkinter import simpledialog

import requests

API = "https://cloud-api.yandex.net/v1/disk"
REDIRECT = "https://oauth.yandex.ru/verification_code"
POLL_SECONDS = 5
MAX_HTML_BYTES = 2 * 1024 * 1024


def b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


class DriveProxyApp:
    def __init__(self, root):
        self.root = root
        self.root.title("Drive Proxy — ПК-клиент")
        self.root.geometry("680x520")
        self.root.minsize(580, 420)
        self.token = ""
        self.running = False
        self.worker = None
        self.seen = set()
        self.session = requests.Session()
        self.profile = Path(os.getenv("LOCALAPPDATA", str(Path.home()))) / "DriveProxy" / "ChromiumProfile"
        self.profile.mkdir(parents=True, exist_ok=True)

        frame = ttk.Frame(root, padding=16)
        frame.pack(fill="both", expand=True)
        ttk.Label(frame, text="Drive Proxy", font=("Segoe UI", 18, "bold")).pack(anchor="w")
        ttk.Label(frame, text="Получение запросов и возврат HTML-ответов на телефон").pack(anchor="w", pady=(0, 14))

        ttk.Label(frame, text="Client ID Яндекс OAuth:").pack(anchor="w")
        self.client_id = tk.StringVar()
        ttk.Entry(frame, textvariable=self.client_id).pack(fill="x", pady=(4, 8))
        ttk.Button(frame, text="Авторизовать Яндекс Диск", command=self.authorize).pack(anchor="w")

        ttk.Separator(frame).pack(fill="x", pady=14)
        self.status = tk.StringVar(value="Не подключено")
        ttk.Label(frame, textvariable=self.status, font=("Segoe UI", 10, "bold")).pack(anchor="w")
        self.toggle = ttk.Button(frame, text="Запустить получение запросов", command=self.toggle_worker, state="disabled")
        self.toggle.pack(anchor="w", pady=10)

        ttk.Label(frame, text="Журнал").pack(anchor="w")
        self.log_box = tk.Text(frame, height=14, wrap="word", state="disabled", font=("Consolas", 9))
        self.log_box.pack(fill="both", expand=True, pady=(4, 0))
        self.log("Клиент готов. Укажи Client ID, затем авторизуй Яндекс Диск.")
        self.root.protocol("WM_DELETE_WINDOW", self.close)

    def log(self, text):
        stamp = time.strftime("%H:%M:%S")
        def add():
            self.log_box.configure(state="normal")
            self.log_box.insert("end", f"[{stamp}] {text}\n")
            self.log_box.see("end")
            self.log_box.configure(state="disabled")
        self.root.after(0, add)

    def set_status(self, text):
        self.root.after(0, lambda: self.status.set(text))

    def authorize(self):
        cid = self.client_id.get().strip()
        if not cid:
            messagebox.showwarning("Drive Proxy", "Сначала укажи Client ID.")
            return
        verifier = b64url(secrets.token_bytes(32))
        challenge = b64url(hashlib.sha256(verifier.encode("ascii")).digest())
        params = {
            "response_type": "code", "client_id": cid, "redirect_uri": REDIRECT,
            "scope": "cloud_api:disk.app_folder", "code_challenge": challenge,
            "code_challenge_method": "S256", "force_confirm": "yes",
        }
        webbrowser.open("https://oauth.yandex.ru/authorize?" + urllib.parse.urlencode(params))
        code = simpledialog.askstring("Код Яндекса", "Подтверди доступ в браузере и вставь код со страницы Яндекса:")
        if not code:
            self.log("Авторизация отменена.")
            return
        try:
            response = self.session.post("https://oauth.yandex.ru/token", data={
                "grant_type": "authorization_code", "code": code.strip(), "client_id": cid,
                "redirect_uri": REDIRECT, "code_verifier": verifier,
            }, timeout=25)
            data = response.json()
            if not response.ok or not data.get("access_token"):
                raise RuntimeError(data.get("error_description") or data.get("error") or response.text)
            self.token = data["access_token"]
            self.toggle.configure(state="normal")
            self.set_status("Яндекс Диск подключён · папка: driveproxy")
            self.log("Авторизация успешна. Токен хранится только в памяти программы.")
        except Exception as exc:
            messagebox.showerror("Ошибка авторизации", str(exc))
            self.log(f"Ошибка авторизации: {exc}")

    def api(self, method, path, **kwargs):
        headers = kwargs.pop("headers", {})
        headers["Authorization"] = "OAuth " + self.token
        return self.session.request(method, API + path, headers=headers, timeout=30, **kwargs)

    def upload_json(self, path, payload):
        response = self.api("GET", "/resources/upload", params={"path": path, "overwrite": "true"})
        response.raise_for_status()
        href = response.json()["href"]
        uploaded = self.session.put(href, data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                                    headers={"Content-Type": "application/json; charset=utf-8"}, timeout=60)
        uploaded.raise_for_status()

    def move_to_processed(self, path, filename):
        destination = f"app:/DriveProxy/driveproxy/processed/{filename}"
        folder_response = self.api("PUT", "/resources", params={"path": "app:/DriveProxy/driveproxy/processed"})
        if folder_response.status_code not in (201, 202, 409):
            folder_response.raise_for_status()
        response = self.api("POST", "/resources/move", params={"from": path, "path": destination, "overwrite": "true"})
        response.raise_for_status()

    def toggle_worker(self):
        if self.running:
            self.running = False
            self.toggle.configure(text="Запустить получение запросов")
            self.set_status("Остановлено")
            self.log("Получение запросов остановлено.")
        else:
            self.running = True
            self.toggle.configure(text="Остановить")
            self.set_status("Ожидание запросов…")
            self.log("Опрос папки запросов запущен (каждые 5 секунд).")
            self.worker = threading.Thread(target=self.poll_loop, daemon=True)
            self.worker.start()

    def poll_loop(self):
        folder = "app:/DriveProxy/driveproxy/requests"
        while self.running:
            try:
                response = self.api("GET", "/resources", params={"path": folder, "limit": 100, "sort": "name"})
                if response.status_code == 404:
                    self.log("Папка запросов пока не найдена.")
                else:
                    response.raise_for_status()
                    items = response.json().get("_embedded", {}).get("items", [])
                    for item in items:
                        if not self.running:
                            break
                        if item.get("type") != "file" or not item.get("name", "").lower().endswith(".json"):
                            continue
                        path = item.get("path")
                        if not path or path in self.seen:
                            continue
                        self.seen.add(path)
                        self.process_request(path, item.get("name", "request.json"))
            except Exception as exc:
                self.log(f"Ошибка проверки Диска: {exc}")
                self.set_status("Ошибка связи — повтор через несколько секунд")
            time.sleep(POLL_SECONDS)

    def process_request(self, path, filename):
        try:
            response = self.api("GET", "/resources/download", params={"path": path})
            response.raise_for_status()
            href = response.json()["href"]
            downloaded = self.session.get(href, timeout=30)
            downloaded.raise_for_status()
            payload = downloaded.json()
            url = payload.get("url", "")
            request_id = payload.get("id") or Path(filename).stem
            parsed = urllib.parse.urlparse(url)
            if parsed.scheme not in ("http", "https") or not parsed.netloc:
                raise ValueError("В JSON нет корректного HTTP(S)-адреса.")

            self.log(f"Получен запрос: {url}")
            self.open_chromium(url)

            # Fetch a static HTML snapshot for the first return-path prototype.
            page = self.session.get(url, timeout=25, headers={"User-Agent": "Mozilla/5.0 DriveProxy/0.2"})
            page.raise_for_status()
            html = page.content[:MAX_HTML_BYTES].decode(page.encoding or "utf-8", errors="replace")
            result = {
                "id": request_id, "url": url, "status": page.status_code,
                "content_type": page.headers.get("Content-Type", ""),
                "title": self.extract_title(html) or url,
                "html": html, "created_at": int(time.time()),
                "note": "Static HTML snapshot; JavaScript is not executed on the PC client."
            }
            self.upload_json(f"app:/DriveProxy/driveproxy/responses/{request_id}.json", result)
            self.move_to_processed(path, filename)
            self.log(f"Ответ отправлен на телефон: {request_id}")
            self.set_status("Ответ готов — проверь телефон")
        except Exception as exc:
            self.log(f"Не удалось обработать {filename}: {exc}")

    @staticmethod
    def extract_title(html):
        import re
        match = re.search(r"<title[^>]*>(.*?)</title>", html, re.I | re.S)
        return re.sub(r"\s+", " ", match.group(1)).strip() if match else ""

    def open_chromium(self, url):
        candidates = [
            os.path.join(os.getenv("PROGRAMFILES", r"C:\Program Files"), "Google", "Chrome", "Application", "chrome.exe"),
            os.path.join(os.getenv("PROGRAMFILES(X86)", r"C:\Program Files (x86)"), "Google", "Chrome", "Application", "chrome.exe"),
            os.path.join(os.getenv("LOCALAPPDATA", ""), "Google", "Chrome", "Application", "chrome.exe"),
            os.path.join(os.getenv("PROGRAMFILES", r"C:\Program Files"), "Microsoft", "Edge", "Application", "msedge.exe"),
            os.path.join(os.getenv("PROGRAMFILES(X86)", r"C:\Program Files (x86)"), "Microsoft", "Edge", "Application", "msedge.exe"),
        ]
        browser = next((p for p in candidates if p and os.path.isfile(p)), None)
        if browser:
            subprocess.Popen([browser, f"--user-data-dir={self.profile}", "--new-window", url])
        else:
            self.log("Chrome/Edge не найден. Открываю URL в браузере Windows по умолчанию.")
            webbrowser.open(url)

    def close(self):
        self.running = False
        self.root.destroy()


if __name__ == "__main__":
    root = tk.Tk()
    try:
        ttk.Style().theme_use("vista")
    except tk.TclError:
        pass
    app = DriveProxyApp(root)
    root.mainloop()
