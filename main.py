"""
PR.SOCIAL Worker for Android (Kivy, single file, stdlib networking only).

- Links accounts, polls Instagram follow/like orders, reports them
- Handles the "confirm by a like" exam
- AUTO mode: claims -> (optionally opens Instagram) -> waits -> reports
- MANUAL mode (default): claims -> shows task -> you do it in Instagram -> tap Done
"""

import json
import random
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from kivy.app import App
from kivy.clock import Clock
from kivy.storage.jsonstore import JsonStore
from kivy.uix.boxlayout import BoxLayout
from kivy.uix.button import Button
from kivy.uix.label import Label
from kivy.uix.scrollview import ScrollView
from kivy.uix.spinner import Spinner
from kivy.uix.textinput import TextInput

BASE = "https://api.pr.social/api/v1"
ERRORS_BACKOFF = 120          # default backoff for unexpected errors, seconds


def open_url_android(url):
    try:
        from kivy.utils import platform
        if platform == "android":
            from jnius import autoclass
            Intent = autoclass("android.content.Intent")
            Uri = autoclass("android.net.Uri")
            PythonActivity = autoclass("org.kivy.android.PythonActivity")
            PythonActivity.mActivity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            return True
    except Exception:
        pass
    return False


class Task:
    """A single manual action waiting for the user."""
    def __init__(self, kind, url, title=""):
        self.kind = kind          # 'follow' | 'like'
        self.url = url
        self.title = title
        self.event = threading.Event()
        self.result = None        # 'done' | 'skip'


class AccountWorker(threading.Thread):
    def __init__(self, app, username, services):
        super().__init__(daemon=True)
        self.app = app
        self.u = username.lower().lstrip("@")
        self.services = services
        self.stop = threading.Event()

    # ---- helpers -----------------------------------------------------------
    def log(self, msg):
        self.app.log(f"[{self.u}] {msg}")

    # ---- instagram "confirm by a like" exam --------------------------------
    def confirm_exam(self):
        while not self.stop.is_set():
            r = self.app.api_get("accounts/confirm", {"post": 1})
            if r.get("error"):
                time.sleep(self.app.retry_after(r, 60))
                continue
            state = r.get("state") or (r.get("confirm") or {}).get("state", "none")

            if state == "confirmed":
                self.log("confirmed, all services available")
                return
            if state in ("checking", "failed"):
                w = self.app.retry_after(r, 60)
                self.log(f"exam {state}, retry in {w}s")
                time.sleep(w)
                continue
            if state == "waiting":
                url, until = r.get("post_url"), r.get("until")
                self.log(f"exam: like {url} before {until}")
                t = Task("like", url, "CONFIRMATION EXAM — like this post")
                res = self.app.do_task(t)
                if res == "skip":
                    time.sleep(60)          # skip exam not allowed, just retry
                time.sleep(self.app.retry_after(r, 60))
                continue
            # state == "none": a first like order will act as the exam
            return

    # ---- main loop ----------------------------------------------------------
    def run(self):
        self.log("worker started")
        if self.app.check_mode_needed():
            self.confirm_exam()
        while not self.stop.is_set():
            svc = random.choice(self.services)
            r = self.app.api_get("getOrder", {
                "service_id": svc["id"], "account_identity": self.u})

            if r.get("error"):
                err = r.get("error")
                wait = self.app.retry_after(r, 60 if err == "empty" else ERRORS_BACKOFF)
                if err != "empty":
                    self.log(f"{err} — wait {wait}s")
                time.sleep(wait)
                continue

            order = r.get("response", r)
            oid = order.get("id") or order.get("order_id")
            url = order.get("url")
            action = (order.get("action") or svc.get("action") or "like").lower()
            action = "follow" if "follow" in action else "like"
            self.log(f"claimed order {oid} ({action}) {url}")

            t = Task(action, url, f"{action.upper()} {url}")
            res = self.app.do_task(t)

            if res == "skip":
                self.app.api_get("ignore", {"order_id": oid, "account_identity": self.u})
                self.log(f"order {oid} skipped (freed, no penalty)")
            else:
                c = self.app.api_get("check", {"order_id": oid, "account_identity": self.u})
                status = c.get("status") or (c.get("response") or {}).get("status", "")
                if status == "on_check":
                    self.log(f"order {oid} on_check — paid once the checker sees it")
                elif c.get("error"):
                    self.log(f"check error: {c.get('error')}")
                else:
                    self.log(f"order {oid} settled: {status or 'ok'}")

            time.sleep(svc.get("delay", 15))   # recommended per-account pace
        self.log("worker stopped")


class PRSocialApp(App):
    def build(self):
        self.store = JsonStore(self.user_data_dir + "/settings.json")
        self.token = self.store.get("cfg")["token"] if self.store.exists("cfg") else ""
        self.accounts = self.store.get("cfg")["accounts"] if self.store.exists("cfg") else ""
        self.workers = []
        self.services = []
        self.task_lock = threading.Lock()      # one manual task on screen at a time
        self._pending_lines = []
        self._lines_lock = threading.Lock()
        self.running = False

        root = BoxLayout(orientation="vertical", padding=8, spacing=6)

        root.add_widget(Label(text="PR.SOCIAL Worker", font_size=22, size_hint_y=None, height=30))
        self.ti_token = TextInput(text=self.token, multiline=False,
                                 hint_text="api_token (prsa_...)", size_hint_y=None, height=40)
        root.add_widget(self.ti_token)

        self.ti_accounts = TextInput(text=self.accounts, multiline=True,
                                    hint_text="One Instagram username per line "
                                              "(accounts you'll do actions with)",
                                    size_hint_y=None, height=90)
        root.add_widget(self.ti_accounts)

        row = BoxLayout(size_hint_y=None, height=40, spacing=6)
        self.sp_mode = Spinner(text="MANUAL", values=("MANUAL", "AUTO"), size_hint_x=0.3)
        row.add_widget(self.sp_mode)
        self.ti_wait = TextInput(text="30", multiline=False, size_hint_x=0.25,
                                 hint_text="wait s")
        row.add_widget(self.ti_wait)
        self.btn_run = Button(text="START")
        self.btn_run.bind(on_press=self.on_toggle)
        row.add_widget(self.btn_run)
        root.add_widget(row)

        # --- task panel (manual mode) ---------------------------------------
        self.panel = Label(text="No task yet.", size_hint_y=None, height=90,
                           halign="left", valign="middle", text_size=(None, None))
        root.add_widget(self.panel)
        brow = BoxLayout(size_hint_y=None, height=44, spacing=6)
        self.btn_done = Button(text="DONE (I did it)")
        self.btn_skip = Button(text="SKIP (release order)")
        self.btn_done.bind(on_press=lambda *_: self.resolve_task("done"))
        self.btn_skip.bind(on_press=lambda *_: self.resolve_task("skip"))
        brow.add_widget(self.btn_done)
        brow.add_widget(self.btn_skip)
        root.add_widget(brow)

        # --- log --------------------------------------------------------------
        scroll = ScrollView()
        self.lbl_log = Label(text="[b]Log[/b]", markup=True, size_hint_y=None,
                             halign="left", valign="top",
                             text_size=(900, None))
        self.lbl_log.bind(texture_size=lambda inst, val: setattr(inst, 'height', val[1]))
        scroll.add_widget(self.lbl_log)
        root.add_widget(scroll)

        Clock.schedule_interval(self._flush_log, 0.3)
        Clock.schedule_once(lambda *_: self.panel.bind(size=lambda i, v: setattr(
            self.panel, "text_size", (v[0] - 10, v[1] - 10))))
        return root

    # ---- log ------------------------------------------------------------------
    def log(self, line):
        with self._lines_lock:
            self._pending_lines.append(f"{time.strftime('%H:%M:%S')} {line}")

    def _flush_log(self, *_):
        with self._lines_lock:
            pending, self._pending_lines = self._pending_lines, []
        if pending:
            new = "\n".join(pending)
            self.lbl_log.text = (self.lbl_log.text + "\n" + new)[-6000:]

    # ---- API ------------------------------------------------------------------
    def api_get(self, path, params):
        qs = urllib.parse.urlencode({**params, "api_token": self.ti_token.text.strip()})
        req = urllib.request.Request(f"{BASE}/{path}?{qs}")
        return self._send(req)

    def api_post_json(self, path, payload):
        qs = urllib.parse.urlencode({"api_token": self.ti_token.text.strip()})
        req = urllib.request.Request(
            f"{BASE}/{path}?{qs}", data=json.dumps(payload).encode(),
            headers={"Content-Type": "application/json"})
        return self._send(req)

    @staticmethod
    def _send(req):
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                return json.loads(r.read().decode() or "{}")
        except urllib.error.HTTPError as e:
            try:
                return json.loads(e.read().decode() or "{}")
            except Exception:
                return {"error": f"http_{e.code}"}
        except Exception as e:
            return {"error": f"network: {e}"}

    @staticmethod
    def retry_after(resp, default=60):
        try:
            return int(resp.get("retry_after", default))
        except (TypeError, ValueError):
            return default

    def check_mode_needed(self):
        return True     # harmless if already confirmed: the exam exits instantly

    # ---- task presentation -------------------------------------------------
    current_task = None

    def do_task(self, task):
        """Show the task; in AUTO mode wait the configured seconds, in MANUAL wait for a tap."""
        if self.sp_mode.text == "AUTO":
            try:
                wait = max(5, int(self.ti_wait.text))
            except ValueError:
                wait = 30
            Clock.schedule_once(lambda *_: self._set_panel(task))
            open_url_android(task.url)                 # open IG on top of us
            time.sleep(wait)
            self.log(f"auto-reported task ({task.kind}) after {wait}s")
            Clock.schedule_once(lambda *_: self._clear_panel())
            return "done"
        # MANUAL: only one manual task on screen at a time
        with self.task_lock:
            Clock.schedule_once(lambda *_: self._set_panel(task))
            open_url_android(task.url)                 # jump to Instagram
            task.event.wait()                         # block until DONE/SKIP
            result = task.result
            Clock.schedule_once(lambda *_: self._clear_panel())
            return result

    def _set_panel(self, t):
        self.current_task = t
        self.panel.text = (f"[b]TASK[/b] {t.title}\n{t.url}\n\n"
                            f"Do it in Instagram, then press DONE.\n"
                            f"SKIP releases the order (no penalty).")
        self.panel.text_size = (self.panel.width - 10, self.panel.height - 10)

    def _clear_panel(self):
        self.current_task = None
        self.panel.text = "No task yet."

    def resolve_task(self, result):
        t = self.current_task
        if t is not None:
            self.log(f"manual task resolved: {result}")
            t.result = result
            t.event.set()

    # ---- start / stop --------------------------------------------------------
    def on_toggle(self, *_):
        if self.running:
            self.stop_workers()
            return
        token = self.ti_token.text.strip()
        if not token.startswith("prsa_"):
            self.log("api_token looks invalid (must start with prsa_)")
            return
        self.store.put("cfg", token=token, accounts=self.ti_accounts.text)
        self.log("checking token via /services ...")
        threading.Thread(target=self._start, daemon=True).start()

    def _start(self):
        r = self.api_get("services", {})
        if r.get("error"):
            self.log(f"services error: {r.get('error')}")
            return
        services = r if isinstance(r, list) else r.get("services", [])
        picked = []
        for s in services:
            sid = s.get("service_id")
            if not isinstance(sid, int):
                continue
            if s.get("available", 1) is not None and s.get("available", 0) <= 0:
                continue
            name = (s.get("name") or "").lower()
            if "instagram" in name and ("follow" in name or "like" in name):
                picked.append({"id": sid, "name": s.get("name"),
                               "delay": s.get("delay", 15), "action": "follow" if "follow" in name else "like"})
        if not picked:
            self.log("no Instagram follow/like services found with available>0")
            return
        self.services = picked
        for s in picked:
            self.log(f"service {s['id']}: {s['name']} (delay {s['delay']}s)")

        accounts = [a.strip().lstrip("@").lower()
                    for a in self.ti_accounts.text.splitlines() if a.strip()]
        if not accounts:
            self.log("no accounts entered")
            return
        if len(accounts) > 500:
            accounts = accounts[:500]     # per-key active-account limit
        self.log(f"linking/checking {len(accounts)} account(s) ...")
        add = self.api_post_json("accounts/add", {"usernames": accounts})
        self.log(f"accounts/add: {json.dumps(add)[:400]}")

        for i, u in enumerate(accounts):
            w = AccountWorker(self, u, self.services)
            w.start()
            self.workers.append(w)
        self.running = True
        Clock.schedule_once(lambda *_: setattr(self.btn_run, "text", "STOP"))
        for w in self.workers:
            w.join(timeout=0)
        self.log(f"started {len(self.workers)} worker(s)")

    def stop_workers(self):
        for w in self.workers:
            w.stop.set()
        self.workers = []
        self.running = False
        self.btn_run.text = "START"
        self.log("stopping (workers exit after their current step)")


if __name__ == "__main__":
    PRSocialApp().run()
