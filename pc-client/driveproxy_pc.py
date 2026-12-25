import base64
import hashlib
import json
import os
import secrets
import subprocess
import tempfile
import shutil
import threading
import time
import tkinter as tk
import urllib.parse
import webbrowser
from concurrent.futures import ThreadPoolExecutor, as_completed

from chromium_capture import ChromiumSession
from pathlib import Path
from tkinter import messagebox, ttk

import requests

API = "https://cloud-api.yandex.net/v1/disk"
REDIRECT = "https://oauth.yandex.ru/verification_code"
POLL_SECONDS = 0.75
MAX_RESPONSE_BYTES = 20 * 1024 * 1024


def b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


class DriveProxyApp:
    def __init__(self, root):
        self.root = root
        self.root.title("Drive Proxy — ПК-клиент")
        self.root.geometry("700x540")
        self.root.minsize(600, 440)
        self.root.configure(bg="#17191f")
        style = ttk.Style(self.root)
        try:
            style.theme_use("clam")
        except tk.TclError:
            pass
        style.configure(".", background="#17191f", foreground="#e7e9ef", fieldbackground="#252832")
        style.configure("TFrame", background="#17191f")
        style.configure("TLabel", background="#17191f", foreground="#e7e9ef", font=("Segoe UI", 10))
        style.configure("TButton", background="#303541", foreground="#f2f3f7", borderwidth=0, padding=(14, 9), focusthickness=0)
        style.map("TButton", background=[("active", "#41495a"), ("disabled", "#252832")], foreground=[("disabled", "#777d8a")])
        style.configure("TEntry", fieldbackground="#252832", foreground="#f2f3f7", insertcolor="#f2f3f7", borderwidth=0, padding=(10, 9), relief="flat")
        style.configure("TSeparator", background="#343945")
        style.configure("TButton", font=("Segoe UI", 10), padding=(16, 9), relief="flat")
        style.map("TButton", relief=[("pressed", "flat"), ("active", "flat")])
        self._round_window_corners()

        self.token = ""
        self.running = False
        self.worker = None
        self.seen = set()
        self.started_at = int(time.time())
        self.session = requests.Session()
        self.capture_session = None
        self.capture_browser = None
        self.capture_last_url = ""
        self.mobile_ua = (
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) "
            "AppleWebKit/537.36 (KHTML, like Gecko) "
            "Chrome/131.0.0.0 Mobile Safari/537.36"
        )
        self.root.bind_all("<Control-KeyPress>", self._layout_independent_shortcuts, add="+")

        frame = ttk.Frame(root, padding=16)
        frame.pack(fill="both", expand=True)
        ttk.Label(frame, text="Drive Proxy", font=("Segoe UI", 18, "bold")).pack(anchor="w")
        ttk.Label(frame, text="Обмен запросами и HTML-ответами через Яндекс Диск").pack(anchor="w", pady=(0, 14))

        ttk.Label(frame, text="Client ID Яндекс OAuth:").pack(anchor="w")
        self.client_id = tk.StringVar()
        self.client_entry = ttk.Entry(frame, textvariable=self.client_id)
        self.client_entry.pack(fill="x", pady=(4, 8))
        ttk.Button(frame, text="Авторизовать Яндекс Диск", command=self.authorize).pack(anchor="w")

        ttk.Separator(frame).pack(fill="x", pady=14)
        self.status = tk.StringVar(value="Не подключено")
        ttk.Label(frame, textvariable=self.status, font=("Segoe UI", 10, "bold")).pack(anchor="w")
        self.toggle = ttk.Button(frame, text="Запустить получение запросов", command=self.toggle_worker, state="disabled")
        self.toggle.pack(anchor="w", pady=10)

        ttk.Label(frame, text="Журнал").pack(anchor="w")
        self.log_box = tk.Text(frame, height=14, wrap="word", state="disabled", font=("Consolas", 9), bg="#20232b", fg="#d9dde7", insertbackground="#ffffff", relief="flat", borderwidth=0, padx=10, pady=9, highlightthickness=1, highlightbackground="#343945", highlightcolor="#59657a")
        self.log_box.pack(fill="both", expand=True, pady=(4, 0))
        self.log("Клиент готов. Укажи Client ID, затем авторизуй Яндекс Диск.")
        self.root.protocol("WM_DELETE_WINDOW", self.close)

    def _layout_independent_shortcuts(self, event):
        """Handle Ctrl shortcuts by physical Windows key code, not layout-dependent symbols."""
        widget = event.widget
        widget_class = widget.winfo_class()
        if widget_class not in ("Entry", "TEntry", "Text"):
            return

        # Windows virtual-key codes remain the same when the keyboard switches to Russian.
        key = {65: "a", 67: "c", 86: "v", 88: "x"}.get(event.keycode)
        if key is None:
            # Fallback for Tk builds that expose a layout-specific keysym.
            key = str(event.keysym).lower()
            key = {
                "ф": "a", "с": "c", "м": "v", "ч": "x",
                "a": "a", "c": "c", "v": "v", "x": "x",
            }.get(key)
        if key is None:
            return

        try:
            if key == "a":
                if widget_class in ("Entry", "TEntry"):
                    widget.selection_range(0, "end")
                    widget.icursor("end")
                else:
                    widget.tag_add("sel", "1.0", "end-1c")
                return "break"

            if key == "c":
                selected = widget.selection_get()
                self.root.clipboard_clear()
                self.root.clipboard_append(selected)
                return "break"

            if key == "x":
                if str(widget.cget("state")) == "disabled":
                    return "break"
                selected = widget.selection_get()
                self.root.clipboard_clear()
                self.root.clipboard_append(selected)
                if widget_class in ("Entry", "TEntry"):
                    widget.delete("sel.first", "sel.last")
                else:
                    widget.delete("sel.first", "sel.last")
                return "break"

            if key == "v":
                if str(widget.cget("state")) in ("disabled", "readonly"):
                    return "break"
                pasted = self.root.clipboard_get()
                if widget_class in ("Entry", "TEntry"):
                    if widget.selection_present():
                        widget.delete("sel.first", "sel.last")
                    widget.insert("insert", pasted)
                else:
                    if widget.tag_ranges("sel"):
                        widget.delete("sel.first", "sel.last")
                    widget.insert("insert", pasted)
                return "break"
        except tk.TclError:
            # No selection, empty clipboard, or a read-only widget.
            return "break"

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
        self._verifier = verifier
        params = {
            "response_type": "code",
            "client_id": cid,
            "redirect_uri": REDIRECT,
            "scope": "cloud_api:disk.app_folder",
            "code_challenge": challenge,
            "code_challenge_method": "S256",
            "force_confirm": "yes",
        }
        webbrowser.open("https://oauth.yandex.ru/authorize?" + urllib.parse.urlencode(params))
        code = self.ask_authorization_code()
        if not code:
            self.log("Авторизация отменена.")
            return
        try:
            response = self.session.post(
                "https://oauth.yandex.ru/token",
                data={
                    "grant_type": "authorization_code",
                    "code": code.strip(),
                    "client_id": cid,
                    "redirect_uri": REDIRECT,
                    "code_verifier": verifier,
                },
                timeout=25,
            )
            data = response.json()
            if not response.ok or not data.get("access_token"):
                raise RuntimeError(data.get("error_description") or data.get("error") or response.text)
            self.token = data["access_token"]
            self.toggle.configure(state="normal")
            self.set_status("Яндекс Диск подключён · ник: driveproxy")
            self.log("Авторизация успешна. Токен хранится только в памяти этой программы.")
        except Exception as exc:
            messagebox.showerror("Ошибка авторизации", str(exc))
            self.log(f"Ошибка авторизации: {exc}")


    def _round_window_corners(self):
        """Apply rounded top-level corners on Windows using the native window region."""
        if os.name != "nt":
            return
        try:
            import ctypes
            def apply(_event=None):
                self.root.update_idletasks()
                width, height = self.root.winfo_width(), self.root.winfo_height()
                if width < 40 or height < 40:
                    return
                region = ctypes.windll.gdi32.CreateRoundRectRgn(0, 0, width + 1, height + 1, 26, 26)
                ctypes.windll.user32.SetWindowRgn(self.root.winfo_id(), region, True)
            self.root.after(150, apply)
            self.root.bind("<Configure>", lambda event: self.root.after_idle(apply), add="+")
        except Exception:
            pass

    def ask_authorization_code(self):
        """Dark modal dialog replacing Tk's default white askstring window."""
        dialog = tk.Toplevel(self.root)
        dialog.title("Код Яндекса")
        dialog.configure(bg="#17191f")
        dialog.transient(self.root)
        dialog.resizable(False, False)
        dialog.geometry("440x230")
        dialog.grab_set()
        dialog.update_idletasks()
        x = self.root.winfo_rootx() + (self.root.winfo_width() - 440) // 2
        y = self.root.winfo_rooty() + (self.root.winfo_height() - 230) // 2
        dialog.geometry(f"+{max(0, x)}+{max(0, y)}")
        result = {"value": None}
        panel = tk.Frame(dialog, bg="#20232b", padx=22, pady=20,
                         highlightthickness=1, highlightbackground="#343945")
        panel.pack(fill="both", expand=True, padx=10, pady=10)
        tk.Label(panel, text="Введи код авторизации", bg="#20232b", fg="#f2f3f7",
                 font=("Segoe UI", 14, "bold")).pack(anchor="w")
        tk.Label(panel, text="Скопируй код со страницы Яндекса и вставь его сюда.",
                 bg="#20232b", fg="#b8bdc9", font=("Segoe UI", 9),
                 wraplength=370, justify="left").pack(anchor="w", pady=(8, 14))
        value = tk.StringVar()
        shell = tk.Frame(panel, bg="#343945", padx=1, pady=1)
        shell.pack(fill="x")
        entry = tk.Entry(shell, textvariable=value, bg="#252832", fg="#f2f3f7",
                         insertbackground="#f2f3f7", relief="flat", bd=0,
                         font=("Segoe UI", 11))
        entry.pack(fill="x", ipady=8, padx=7)
        entry.focus_set()
        buttons = tk.Frame(panel, bg="#20232b")
        buttons.pack(fill="x", pady=(16, 0))
        def finish(accepted):
            result["value"] = value.get().strip() if accepted else None
            dialog.destroy()
        tk.Button(buttons, text="Отмена", command=lambda: finish(False),
                  bg="#303541", fg="#e7e9ef", activebackground="#41495a",
                  relief="flat", bd=0, padx=16, pady=8,
                  font=("Segoe UI", 9), cursor="hand2").pack(side="right", padx=(8, 0))
        tk.Button(buttons, text="Продолжить", command=lambda: finish(True),
                  bg="#315b91", fg="#ffffff", activebackground="#3d6eaa",
                  relief="flat", bd=0, padx=16, pady=8,
                  font=("Segoe UI", 9, "bold"), cursor="hand2").pack(side="right")
        dialog.bind("<Return>", lambda _e: finish(True))
        dialog.bind("<Escape>", lambda _e: finish(False))
        dialog.wait_window()
        return result["value"]

    def api(self, method, path, **kwargs):
        headers = kwargs.pop("headers", {})
        headers["Authorization"] = "OAuth " + self.token
        return self.session.request(method, API + path, headers=headers, timeout=30, **kwargs)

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
            self.log("Запущен частый опрос папки — примерно 0,75 секунды.")
            self.worker = threading.Thread(target=self.poll_loop, daemon=True)
            self.worker.start()

    def poll_loop(self):
        folder = "app:/DriveProxy/driveproxy/requests"
        while self.running:
            try:
                response = self.api("GET", "/resources", params={"path": folder, "limit": 100, "sort": "name"})
                if response.status_code == 404:
                    self.log("Папка запросов пока не найдена. Отправь URL из Android-приложения.")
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
            data_response = self.session.get(href, timeout=30)
            data_response.raise_for_status()
            payload = data_response.json()
            request_id = str(payload.get("id") or Path(filename).stem)
            created_at = int(payload.get("created_at") or 0)
            if created_at and created_at < self.started_at:
                self.log(f"Пропускаю старый запрос {filename}, созданный до запуска клиента.")
                self.delete_request(path)
                return
            if payload.get("action") == "reload":
                url = payload.get("url", "")
                parsed = urllib.parse.urlparse(url)
                if parsed.scheme not in ("http", "https") or not parsed.netloc:
                    raise ValueError("Для обновления нет корректного адреса страницы.")
                self.log(f"Обновление открытой страницы: {url}")
                self.set_status("Обновляю текущую страницу в Chromium…")
                self.capture_and_upload_response(request_id, url, action={"type": "reload"})
            elif payload.get("action") == "tap":
                x = float(payload.get("x", -1))
                y = float(payload.get("y", -1))
                scroll_x = float(payload.get("scroll_x", 0))
                scroll_y = float(payload.get("scroll_y", 0))
                viewport_width = float(payload.get("viewport_width", 0))
                if payload.get("coordinate_space") == "css" and viewport_width > 1:
                    if not (0 <= x <= viewport_width and 0 <= y <= 100000
                            and 0 <= scroll_x <= 10000000 and 0 <= scroll_y <= 10000000
                            and 100 <= viewport_width <= 2000):
                        raise ValueError("CSS-координаты нажатия выходят за допустимые пределы.")
                else:
                    # Compatibility with older Android builds.
                    if x > 1 or y > 1:
                        if not (0 <= x <= 412 and 0 <= y <= 915):
                            raise ValueError("Координаты старого клиента выходят за пределы экрана 412×915.")
                        x /= 412.0
                        y /= 915.0
                        scroll_y /= 915.0
                    if not (0 <= x <= 1 and 0 <= y <= 1 and 0 <= scroll_y <= 1000000):
                        raise ValueError(
                            f"Некорректные координаты нажатия (x={x:.3f}, y={y:.3f}, scroll={scroll_y:.2f})."
                        )
                payload["x"] = x
                payload["y"] = y
                payload["scroll_x"] = scroll_x
                payload["scroll_y"] = scroll_y
                payload["viewport_width"] = viewport_width
                url = payload.get("url", "")
                self.log(f"Удалённое нажатие: x={x:.1f}, y={y:.1f}, viewport={viewport_width:.1f}")
                self.set_status("Выполняю действие на удалённой странице…")
                self.capture_and_upload_response(request_id, url, action=payload)
            else:
                url = payload.get("url", "")
                parsed = urllib.parse.urlparse(url)
                if parsed.scheme not in ("http", "https") or not parsed.netloc:
                    raise ValueError("В JSON нет корректного HTTP(S)-адреса.")
                self.log(f"Получен запрос: {url}")
                self.set_status("Загружаю мобильную версию сайта в фоновом Chromium…")
                self.capture_and_upload_response(request_id, url, load_lazy=True)
            self.delete_request(path)
        except Exception as exc:
            self.log(f"Не удалось обработать {filename}: {exc}")

    def delete_request(self, path):
        """Remove a request after its response has been published."""
        try:
            response = self.api("DELETE", "/resources", params={"path": path})
            if response.status_code not in (202, 204, 404):
                response.raise_for_status()
            else:
                self.log(f"Удалён обработанный запрос: {os.path.basename(path)}")
        except Exception as exc:
            self.log(f"Не удалось удалить запрос {os.path.basename(path)}: {exc}")

    def capture_and_upload_response(self, request_id, url, action=None, load_lazy=False):
        # The browser performs the navigation and creates a self-contained MHTML snapshot.
        # No Python HTTP request is made to the destination website.
        try:
            browser = self.find_browser()
            if not browser:
                raise RuntimeError("Chrome/Edge не найден для фоновой загрузки страницы.")
            if (self.capture_session is None or self.capture_browser != browser
                    or self.capture_session.process is None
                    or self.capture_session.process.poll() is not None):
                if self.capture_session is not None:
                    self.capture_session.close()
                self.log("Запускаю постоянную мобильную сессию Chromium…")
                self.capture_session = ChromiumSession(browser, self.mobile_ua)
                self.capture_browser = browser
            if action is not None and action.get("type") == "reload":
                if self.capture_last_url == url:
                    self.log("Перезагружаю текущую вкладку Chromium…")
                    self.capture_session.reload()
                    captured = self.capture_session.capture()
                else:
                    self.log("Восстанавливаю страницу в Chromium и загружаю её заново…")
                    captured = self.capture_session.capture(url, load_lazy=True)
            elif action is not None:
                if self.capture_last_url != url:
                    self.log("Адрес страницы изменился — синхронизирую вкладку Chromium…")
                    self.capture_session.capture(url, load_lazy=True)
                self.log("Передаю нажатие по относительным координатам мобильного viewport…")
                self.capture_session.tap(
                    action["x"], action["y"], action.get("scroll_x", 0),
                    action.get("scroll_y", 0), action.get("viewport_width", 0)
                )
                captured = self.capture_session.capture()
            else:
                self.log("Загружаю страницу в уже запущенном Chromium…")
                captured = self.capture_session.capture(url, load_lazy=load_lazy)
            title = captured.get("title") or "Сохранённая страница"
            final_url = captured.get("url") or url
            self.capture_last_url = final_url
            if captured.get("kind") == "text":
                raw = captured.get("text", "").encode("utf-8")
                if len(raw) > MAX_RESPONSE_BYTES:
                    raise ValueError("Текстовый ответ превышает лимит 20 МБ.")
                mime = captured.get("content_type") or "text/plain"
                extension = ".json" if "json" in mime else ".txt"
                filename = os.path.basename(urllib.parse.urlparse(final_url).path) or ("response" + extension)
                if not os.path.splitext(filename)[1]:
                    filename += extension
                result = {
                    "id": request_id, "url": final_url, "filename": filename,
                    "title": title, "status_code": int(captured.get("status_code", 200)),
                    "content_type": mime + "; charset=utf-8",
                    "created_at": int(time.time() * 1000),
                    "size": len(raw), "text": captured.get("text", ""),
                }
                self.upload_response(request_id, result)
                self.cleanup_old_responses(keep=2)
                self.log(f"Текстовый ответ Chromium отправлен на телефон: {len(raw)} байт ({mime}).")
                self.set_status("Текстовый ответ отправлен на Яндекс Диск")
            else:
                archive = captured["archive"]
                if not archive or len(archive) > MAX_RESPONSE_BYTES:
                    raise ValueError("Архив страницы пуст или превышает лимит 20 МБ.")
                archive_name = f"{request_id}.mhtml"
                result = {
                    "id": request_id, "url": final_url, "filename": archive_name,
                    "title": title, "status_code": 200,
                    "content_type": "application/x-mimearchive",
                    "archive_size": len(archive),
                    "created_at": int(time.time() * 1000), "text": "",
                }
                upload_started = time.perf_counter()
                chunks = self.upload_response(request_id, result, archive_bytes=archive)
                upload_ms = int((time.perf_counter() - upload_started) * 1000)
                self.cleanup_old_responses(keep=2)
                self.log(f"Архив отправлен: {len(archive)} байт, {chunks} частей по 512 КБ, передача {upload_ms} мс.")
                self.set_status("Архив страницы отправлен на Яндекс Диск")
        except Exception as exc:
            error_text = f"Drive Proxy: Chromium не смог сохранить страницу.\\n\\n{exc}"
            self.log(f"Не удалось сохранить страницу в Chromium: {exc}")
            try:
                error_payload = {
                    "id": request_id, "url": url, "filename": "driveproxy-error.txt",
                    "status_code": 0, "content_type": "text/plain; charset=utf-8",
                    "created_at": int(time.time() * 1000),
                    "size": len(error_text.encode("utf-8")), "text": error_text,
                }
                self.upload_response(request_id, error_payload)
                self.log("Диагностика ошибки отправлена на телефон.")
                self.set_status("Chromium не смог получить страницу")
            except Exception as upload_exc:
                self.log(f"Не удалось отправить диагностику на телефон: {upload_exc}")
                self.set_status("Ошибка Chromium и отправки ответа")

    def find_browser(self):
        candidates = [
            os.path.join(os.getenv("PROGRAMFILES", r"C:\Program Files"), "Google", "Chrome", "Application", "chrome.exe"),
            os.path.join(os.getenv("PROGRAMFILES(X86)", r"C:\Program Files (x86)"), "Google", "Chrome", "Application", "chrome.exe"),
            os.path.join(os.getenv("LOCALAPPDATA", ""), "Google", "Chrome", "Application", "chrome.exe"),
            os.path.join(os.getenv("PROGRAMFILES", r"C:\Program Files"), "Microsoft", "Edge", "Application", "msedge.exe"),
            os.path.join(os.getenv("PROGRAMFILES(X86)", r"C:\Program Files (x86)"), "Microsoft", "Edge", "Application", "msedge.exe"),
        ]
        return next((path for path in candidates if path and os.path.isfile(path)), None)

    def capture_rendered_html(self, browser, url):
        # Headless Chromium: no visible windows are created. Use a phone-sized viewport,
        # Android user-agent and touch input so responsive sites serve their mobile layout.
        profile = tempfile.mkdtemp(prefix="driveproxy-mobile-")
        mobile_ua = (
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) "
            "AppleWebKit/537.36 (KHTML, like Gecko) "
            "Chrome/131.0.0.0 Mobile Safari/537.36"
        )
        try:
            command = [
                browser,
                "--headless=new",
                "--disable-gpu",
                "--no-first-run",
                "--no-default-browser-check",
                "--disable-extensions",
                "--disable-blink-features=AutomationControlled",
                "--disable-dev-shm-usage",
                "--hide-scrollbars",
                "--touch-events=enabled",
                "--force-device-scale-factor=2",
                "--window-size=412,915",
                f"--user-agent={mobile_ua}",
                f"--user-data-dir={profile}",
                "--virtual-time-budget=30000",
                "--dump-dom",
                url,
            ]
            flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            result = subprocess.run(
                command,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=60,
                creationflags=flags,
            )
            html = result.stdout.strip()
            if result.returncode != 0 or not html or "<html" not in html.lower():
                detail = result.stderr.strip()[-500:]
                self.log(f"Не удалось получить DOM мобильного Chromium (код {result.returncode}): {detail}")
                return None
            return html
        except subprocess.TimeoutExpired:
            self.log("Мобильный Chromium не успел загрузить страницу за 60 секунд.")
            return None
        except Exception as exc:
            self.log(f"Ошибка фонового мобильного Chromium: {exc}")
            return None
        finally:
            shutil.rmtree(profile, ignore_errors=True)

    def upload_response(self, request_id, payload, archive_bytes=None):
        folder = "app:/DriveProxy/driveproxy/responses"
        uploaded_chunks = 0
        if archive_bytes is not None:
            chunk_size = 512 * 1024
            chunk_folder = f"{folder}/{request_id}"
            created = self.api("PUT", "/resources", params={"path": chunk_folder})
            if created.status_code not in (201, 202, 409):
                created.raise_for_status()

            chunks = []
            for index, offset in enumerate(range(0, len(archive_bytes), chunk_size)):
                data = archive_bytes[offset:offset + chunk_size]
                chunks.append({
                    "index": index,
                    "path": f"{chunk_folder}/chunk-{index:04d}.bin",
                    "size": len(data),
                    "sha256": hashlib.sha256(data).hexdigest(),
                    "data": data,
                })

            def upload_chunk(chunk):
                upload = self.api("GET", "/resources/upload",
                                  params={"path": chunk["path"], "overwrite": "true"})
                upload.raise_for_status()
                put = self.session.put(
                    upload.json()["href"], data=chunk["data"],
                    headers={"Content-Type": "application/octet-stream"}, timeout=120
                )
                put.raise_for_status()
                return {key: chunk[key] for key in ("index", "path", "size", "sha256")}

            completed = [None] * len(chunks)
            with ThreadPoolExecutor(max_workers=3) as pool:
                futures = [pool.submit(upload_chunk, chunk) for chunk in chunks]
                for future in as_completed(futures):
                    item = future.result()
                    completed[item["index"]] = item
            payload["archive_chunks"] = completed
            payload["archive_chunk_size"] = chunk_size
            uploaded_chunks = len(completed)

        # Publish the manifest only after every chunk has been uploaded.
        path = f"{folder}/{request_id}.json"
        content = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        upload = self.api("GET", "/resources/upload", params={"path": path, "overwrite": "true"})
        upload.raise_for_status()
        put = self.session.put(upload.json()["href"], data=content,
                               headers={"Content-Type": "application/json; charset=utf-8"}, timeout=60)
        put.raise_for_status()
        return uploaded_chunks

    def cleanup_old_responses(self, keep=2):
        """Keep only the two most recently modified response files on Yandex Disk."""
        folder = "app:/DriveProxy/driveproxy/responses"
        response = self.api("GET", "/resources", params={"path": folder, "limit": 100})
        if response.status_code == 404:
            return
        response.raise_for_status()
        items = response.json().get("_embedded", {}).get("items", [])
        response_files = [item for item in items if item.get("type") == "file" and item.get("name", "").lower().endswith((".json", ".mhtml"))]
        response_files.sort(key=lambda item: item.get("modified", ""), reverse=True)
        keep_ids = {os.path.splitext(item.get("name", ""))[0] for item in response_files[:keep]}
        for item in items:
            name = item.get("name", "")
            request_id = name if item.get("type") == "dir" else os.path.splitext(name)[0]
            is_response = item.get("type") == "dir" or (
                item.get("type") == "file" and name.lower().endswith((".json", ".mhtml"))
            )
            if not is_response or request_id in keep_ids:
                continue
            path = item.get("path")
            if not path:
                continue
            deleted = self.api("DELETE", "/resources", params={"path": path, "permanently": "true"})
            if deleted.status_code not in (202, 204, 404):
                deleted.raise_for_status()
            self.log(f"Удалён старый ответ: {name or path}")

    def close(self):
        self.running = False
        if self.capture_session is not None:
            self.capture_session.close()
            self.capture_session = None
        self.root.destroy()


if __name__ == "__main__":
    root = tk.Tk()
    app = DriveProxyApp(root)
    root.mainloop()
