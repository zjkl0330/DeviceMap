"""vivo 设备距离 —— 手机 App 后端（HTTP + PWA）。

启动后手机浏览器打开 http://127.0.0.1:8787 即可当地图 App 用，
也可「添加到主屏幕」变成一个独立 App。
"""

import json
import os
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

from . import coordconv, mylocation, vivosession
from .geo import bearing, compass, haversine, fmt_distance
from .vivoapi import VivoClient, VivoError

HERE = os.path.dirname(os.path.abspath(__file__))
WEB = os.path.join(HERE, "web")

# 最近一次查询缓存，避免面板/接口重复打接口
_cache = {"ts": 0, "data": None, "lock": threading.Lock()}
CACHE_TTL = 8  # 秒


# ------------------------------------------------------------------ 数据装配

def _device_payload(it):
    """把一条设备结果转成前端要的形状（坐标统一 GCJ-02）。"""
    return {
        "name": it.get("name") or it.get("model") or "设备",
        "model": it.get("model"),
        "online": it.get("online"),
        "address": it.get("address") or "",
        "lat": it.get("lat"),
        "lon": it.get("lon"),
        "radius": it.get("radius"),
        "located_at": it.get("located_at"),
        "distance": it.get("distance"),
        "bearing": it.get("bearing"),
        "direction": it.get("direction"),
    }


def snapshot(force=False):
    """取一次完整快照：我的位置 + 全部设备。"""
    with _cache["lock"]:
        if not force and _cache["data"] and time.time() - _cache["ts"] < CACHE_TTL:
            return _cache["data"]

    cli = VivoClient()
    devs = cli.devices()
    me = mylocation.locate()

    out_devs = []
    for d in devs:
        st = cli.status(d)
        item = {
            "name": d.get("alias") or d.get("model"),
            "model": d.get("model"),
            "online": st.get("online"),
            "address": st.get("address"),
            "lat": st.get("lat"),
            "lon": st.get("lon"),
            "radius": st.get("radius"),
            "located_at": st.get("located_at"),
        }
        if me and item["lat"] is not None and item["lon"] is not None:
            item["distance"] = haversine(me["lat"], me["lon"], item["lat"], item["lon"])
            item["bearing"] = bearing(me["lat"], me["lon"], item["lat"], item["lon"])
            item["direction"] = compass(item["bearing"])
        out_devs.append(item)

    data = {
        "me": me,
        "devices": out_devs,
        "fetched_at": time.time() * 1000,
        "account_age_h": vivosession.age_hours(),
    }
    with _cache["lock"]:
        _cache["data"] = data
        _cache["ts"] = time.time()
    return data


class ApiError(Exception):
    def __init__(self, msg, code=400):
        super().__init__(msg)
        self.code = code


def _acc_brief():
    acc = vivosession.current_account()
    if not acc:
        return None
    return {
        "id": acc.get("id"),
        "name": acc.get("name"),
        "phone": acc.get("phone"),
        "age_h": vivosession.age_hours(acc.get("id")),
    }


# ------------------------------------------------------------------ HTTP

class Handler(BaseHTTPRequestHandler):
    server_version = "vivo-distance/1.0"

    def log_message(self, fmt, *args):
        pass  # 静音

    # ---- 基础

    def _send(self, code, body, ctype="application/json; charset=utf-8", extra=None):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _json(self, obj, code=200):
        self._send(code, json.dumps(obj, ensure_ascii=False), "application/json; charset=utf-8")

    def _file(self, path, ctype):
        try:
            with open(path, "rb") as f:
                self._send(200, f.read(), ctype)
        except FileNotFoundError:
            self._send(404, "not found", "text/plain; charset=utf-8")

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.end_headers()

    def do_GET(self):
        u = urlparse(self.path)
        p = u.path

        # ---- 静态资源
        if p in ("/", "/index.html"):
            return self._file(os.path.join(WEB, "index.html"), "text/html; charset=utf-8")
        if p == "/app.js":
            return self._file(os.path.join(WEB, "app.js"), "application/javascript; charset=utf-8")
        if p == "/app.css":
            return self._file(os.path.join(WEB, "app.css"), "text/css; charset=utf-8")
        if p == "/leaflet.js":
            return self._file(os.path.join(WEB, "vendor", "leaflet.js"),
                              "application/javascript; charset=utf-8")
        if p == "/leaflet.css":
            return self._file(os.path.join(WEB, "vendor", "leaflet.css"),
                              "text/css; charset=utf-8")
        if p == "/manifest.webmanifest":
            return self._file(os.path.join(WEB, "manifest.webmanifest"),
                              "application/manifest+json; charset=utf-8")
        if p == "/sw.js":
            return self._file(os.path.join(WEB, "sw.js"),
                              "application/javascript; charset=utf-8")
        if p in ("/icon-192.png", "/icon-512.png"):
            return self._file(os.path.join(WEB, "icons", os.path.basename(p)), "image/png")

        # ---- API
        if p == "/api/ping":
            return self._json({"ok": True, "version": "1.0.0"})

        if p == "/api/state":
            q = parse_qs(u.query)
            force = q.get("force", ["0"])[0] == "1"
            try:
                d = snapshot(force=force)
            except VivoError as e:
                return self._json({"ok": False, "error": str(e)}, 200)
            except Exception as e:
                traceback.print_exc()
                return self._json({"ok": False, "error": f"内部错误：{e}"}, 200)
            return self._json({"ok": True, "data": d})

        if p == "/api/diagnose":
            try:
                diag = mylocation.diagnose()
            except Exception as e:
                diag = {"error": str(e)}
            return self._json({"ok": True, "sources": diag,
                               "cookie_age_h": vivosession.age_hours()})

        # ---- 账号
        if p == "/api/accounts":
            accs = vivosession.list_accounts()
            cur = vivosession.get_current_id()
            for a in accs:
                a["current"] = (a["id"] == cur)
            return self._json({"ok": True, "accounts": accs, "current": cur})

        if p == "/api/account":
            # 当前账号资料 + 设备数量
            try:
                cli = VivoClient(auto_grab=False)
                prof = cli.account()
                devs = cli.devices()
                return self._json({"ok": True, "profile": prof,
                                   "device_count": len(devs),
                                   "account": _acc_brief()})
            except VivoError as e:
                return self._json({"ok": False, "error": str(e),
                                   "account": _acc_brief()}, 200)
            except Exception as e:
                return self._json({"ok": False, "error": f"内部错误：{e}"}, 200)

        if p == "/api/history":
            # 轨迹：接口支持时返回历史点，否则返回空
            q = parse_qs(u.query)
            return self._json({"ok": True, "points": []})

        return self._send(404, "not found", "text/plain; charset=utf-8")

    def do_POST(self):
        u = urlparse(self.path)
        p = u.path
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n else b"{}"
        try:
            body = json.loads(raw.decode("utf-8") or "{}")
        except json.JSONDecodeError:
            body = {}

        if p == "/api/here":
            text = (body.get("text") or "").strip()
            if not text:
                return self._json({"ok": False, "error": "没有内容"}, 200)
            r = mylocation.save_manual(text)
            if not r:
                return self._json({"ok": False, "error": "没解析出经纬度"}, 200)
            _cache["ts"] = 0
            return self._json({"ok": True, "me": r})

        if p == "/api/clear-here":
            mylocation.clear_manual()
            _cache["ts"] = 0
            return self._json({"ok": True})

        if p == "/api/login":
            try:
                acc = vivosession.grab_any()
                d = {"cookies": acc["cookies"]}
                return self._json({"ok": True, "cookies": len(d["cookies"])})
            except Exception as e:
                return self._json({"ok": False, "error": str(e)}, 200)

        # ---- 账号切换 / 保存 / 删除
        if p == "/api/account/switch":
            aid = (body.get("id") or "").strip()
            if not aid:
                return self._json({"ok": False, "error": "缺少账号 id"}, 200)
            if not vivosession.get_account(aid):
                return self._json({"ok": False, "error": "账号不存在"}, 200)
            vivosession.set_current(aid)
            _cache["ts"] = 0
            return self._json({"ok": True, "current": aid})

        if p == "/api/account/save":
            # 从 Edge / App WebView 抓一个新账号并存下来（可多账号共存）
            try:
                acc = vivosession.grab_any()
                _cache["ts"] = 0
                return self._json({"ok": True, "account": {
                    "id": acc["id"], "name": acc["name"],
                    "cookie_count": len(acc["cookies"]),
                }})
            except Exception as e:
                return self._json({"ok": False, "error": str(e)}, 200)

        if p == "/api/account/cookie-jar":
            # App/WebView 侧登录完成后回传 document.cookie 解析出的键值对
            pairs = body.get("pairs")
            if not isinstance(pairs, list) or not pairs:
                return self._json({"ok": False, "error": "没有 Cookie"}, 200)
            cookies = []
            for it in pairs:
                if not isinstance(it, dict) or not it.get("name"):
                    continue
                cookies.append({
                    "name": it["name"],
                    "value": it.get("value", ""),
                    "domain": it.get("domain") or ".vivo.com.cn",
                    "path": it.get("path") or "/",
                    "secure": True,
                })
            try:
                acc = vivosession.save_account(cookies, name=body.get("name"),
                                               source="app")
                _cache["ts"] = 0
                return self._json({"ok": True, "account": {
                    "id": acc["id"], "name": acc["name"]}})
            except Exception as e:
                return self._json({"ok": False, "error": str(e)}, 200)

        if p == "/api/account/import":
            # 直接导入 Cookie（内置登录页拿到后回传）
            cookies = body.get("cookies")
            if not isinstance(cookies, list) or not cookies:
                return self._json({"ok": False, "error": "没有 Cookie"}, 200)
            try:
                acc = vivosession.save_account(cookies, name=body.get("name"),
                                               source="web")
                _cache["ts"] = 0
                return self._json({"ok": True, "account": {
                    "id": acc["id"], "name": acc["name"],
                }})
            except Exception as e:
                return self._json({"ok": False, "error": str(e)}, 200)

        if p == "/api/account/delete":
            aid = (body.get("id") or "").strip()
            if aid:
                vivosession.delete_account(aid)
                _cache["ts"] = 0
            return self._json({"ok": True})

        if p == "/api/account/rename":
            aid = (body.get("id") or "").strip()
            name = (body.get("name") or "").strip()
            acc = vivosession.get_account(aid) if aid else None
            if not acc:
                return self._json({"ok": False, "error": "账号不存在"}, 200)
            acc["name"] = name or acc.get("name")
            vivosession._write_json(
                os.path.join(vivosession.ACCOUNTS, f"{aid}.json"), acc)
            return self._json({"ok": True})

        return self._send(404, "not found", "text/plain; charset=utf-8")


def serve(port=8787, host="0.0.0.0"):
    httpd = ThreadingHTTPServer((host, port), Handler)
    print(f"vivo 设备地图 已启动")
    print(f"  本机:   http://127.0.0.1:{port}")
    try:
        import socket
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        print(f"  局域网: http://{ip}:{port}")
    except Exception:
        pass
    print("  Ctrl+C 退出")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\n已停止")
    finally:
        httpd.server_close()
