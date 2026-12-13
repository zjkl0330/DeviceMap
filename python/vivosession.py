"""vivo 登录态管理（多账号）。

一个账号=一份 Cookie jar，存放在 ~/.vivo_distance/accounts/<id>.json。
当前使用哪个账号记在 ~/.vivo_distance/current.json。

登录态来源：
  1. grab()    —— 从 Edge 的 DevTools 通道读取已登录会话（最快）
  2. login_web() —— 打开内置登录页，由用户在 vivo 官方页面完成登录

有效期按 14 天计算，过期后重新获取。
Cookie 只落本地（权限 600），不打印、不外发。
"""

import json
import os
import re
import time
import uuid
import urllib.request

HOME = os.path.expanduser("~/.vivo_distance")
ACCOUNTS = os.path.join(HOME, "accounts")
CURRENT = os.path.join(HOME, "current.json")
MAX_AGE = 14 * 86400  # 14 天

CDP_HOST = "127.0.0.1"
CDP_PORT = 9222

AUTH_COOKIE = "vivo_account_cookie_iqoo_authtoken"


# ------------------------------------------------------------------ 基础 IO

def _ensure():
    os.makedirs(ACCOUNTS, exist_ok=True)


def _write_json(path, obj):
    _ensure()
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(obj, f, ensure_ascii=False)
    os.chmod(tmp, 0o600)
    os.replace(tmp, path)
    os.chmod(path, 0o600)


def _read_json(path):
    try:
        with open(path) as f:
            return json.load(f)
    except Exception:
        return None


# ------------------------------------------------------------------ CDP

def _ws_connect(url, timeout=15):
    import websocket
    return websocket.create_connection(url, timeout=timeout, suppress_origin=True)


def cdp_targets(port=CDP_PORT):
    url = f"http://{CDP_HOST}:{port}/json/list"
    with urllib.request.urlopen(url, timeout=8) as r:
        return json.load(r)


def list_cdp_ports():
    """返回常见的 devtools 端口里能连上的那些。"""
    ok = []
    for p in (9222, 9223, 9224, 9225, 9333):
        try:
            cdp_targets(port=p)
            ok.append(p)
        except Exception:
            continue
    return ok


def grab_any(save=True):
    """依次尝试各 devtools 端口，找第一个有 vivo 登录态的。"""
    last = None
    for port in list_cdp_ports() or [CDP_PORT]:
        try:
            return grab(port=port, save=save)
        except Exception as e:
            last = e
            continue
    raise RuntimeError(str(last) if last else "没有可用的浏览器调试通道")


def _cdp_call(ws, msg_id, method, params=None, timeout=20):
    ws.send(json.dumps({"id": msg_id, "method": method, "params": params or {}}))
    end = time.time() + timeout
    while time.time() < end:
        ws.settimeout(max(0.5, end - time.time()))
        try:
            msg = json.loads(ws.recv())
        except Exception as e:
            return {"__error__": str(e)}
        if msg.get("id") == msg_id:
            return msg
    return {"__error__": "timeout"}


# ------------------------------------------------------------------ Cookie 工具

def _norm(cookies):
    """统一成 {name,value,domain,path,secure}。"""
    out = []
    for c in cookies:
        if "vivo.com" not in c.get("domain", ""):
            continue
        out.append({
            "name": c["name"],
            "value": c["value"],
            "domain": c["domain"],
            "path": c.get("path", "/"),
            "secure": bool(c.get("secure")),
        })
    return out


def _has_auth(cookies):
    return any(c["name"] == AUTH_COOKIE for c in cookies)


def account_key(cookies):
    """用 openid 当账号键；没有就用 uuid。"""
    for c in cookies:
        if c["name"] == "vivo_account_cookie_iqoo_openid":
            return c["value"]
    return uuid.uuid4().hex[:12]


# ------------------------------------------------------------------ 账号读写

def list_accounts():
    _ensure()
    out = []
    for fn in sorted(os.listdir(ACCOUNTS)):
        if not fn.endswith(".json"):
            continue
        d = _read_json(os.path.join(ACCOUNTS, fn))
        if not d:
            continue
        cookies = d.get("cookies") or []
        out.append({
            "id": d.get("id") or fn[:-5],
            "name": d.get("name") or "vivo 账号",
            "phone": d.get("phone") or "",
            "ts": d.get("ts") or 0,
            "age_h": max(0, (time.time() - (d.get("ts") or 0)) / 3600),
            "has_auth": _has_auth(cookies),
            "cookie_count": len(cookies),
        })
    return out


def save_account(cookies, name=None, phone=None, source="edge"):
    """保存（或更新）一个账号，并设为当前。返回账号信息。"""
    _ensure()
    cookies = _norm(cookies)
    if not _has_auth(cookies):
        raise RuntimeError("没有 vivo 登录 Cookie，请先完成登录")

    aid = account_key(cookies)
    path = os.path.join(ACCOUNTS, f"{aid}.json")
    old = _read_json(path) or {}

    data = {
        "id": aid,
        "name": name or old.get("name") or "vivo 账号",
        "phone": phone or old.get("phone") or "",
        "ts": time.time(),
        "source": source,
        "cookies": cookies,
    }
    _write_json(path, data)
    set_current(aid)
    return data


def get_account(aid):
    d = _read_json(os.path.join(ACCOUNTS, f"{aid}.json"))
    if not d:
        return None
    if time.time() - (d.get("ts") or 0) > MAX_AGE:
        d["expired"] = True
    return d


def delete_account(aid):
    p = os.path.join(ACCOUNTS, f"{aid}.json")
    if os.path.exists(p):
        os.remove(p)
    if get_current_id() == aid:
        rest = list_accounts()
        if rest:
            set_current(rest[0]["id"])
        elif os.path.exists(CURRENT):
            os.remove(CURRENT)


def get_current_id():
    d = _read_json(CURRENT)
    return (d or {}).get("id")


def set_current(aid):
    _ensure()
    _write_json(CURRENT, {"id": aid, "ts": time.time()})


def current_account():
    aid = get_current_id()
    if aid:
        d = get_account(aid)
        if d:
            return d
    accs = list_accounts()
    if accs:
        d = get_account(accs[0]["id"])
        if d:
            set_current(accs[0]["id"])
            return d
    return None


# ------------------------------------------------------------------ 登录

def grab(port=CDP_PORT, save=True):
    """从 Edge（或任意 Chromium）DevTools 读取 vivo 登录 Cookie。"""
    targets = cdp_targets(port)
    page = None
    for t in targets:
        if t.get("type") == "page" and "vivo.com" in t.get("url", ""):
            page = t
            break
    if page is None:
        for t in targets:
            if t.get("type") == "page":
                page = t
                break
    if page is None:
        raise RuntimeError("Edge 没有可用页面，请先打开 find.vivo.com.cn 并登录")

    ws = _ws_connect(page["webSocketDebuggerUrl"])
    try:
        r = _cdp_call(ws, 1, "Network.getAllCookies", timeout=15)
    finally:
        try:
            ws.close()
        except Exception:
            pass

    cookies = (r.get("result") or {}).get("cookies", [])
    keep = _norm(cookies)
    if not _has_auth(keep):
        raise RuntimeError("没找到 vivo 登录 Cookie，请确认 Edge 里已登录 find.vivo.com.cn")

    if not save:
        return keep
    return save_account(keep, source="edge")


def account_profile(aid=None):
    """读账号资料（昵称/手机），失败返回 None。"""
    from .vivoapi import VivoClient, VivoError
    try:
        cli = VivoClient(account_id=aid)
        return cli.account()
    except Exception:
        return None


# ------------------------------------------------------------------ Cookie 取用

def cookies_for(host, aid=None):
    """返回该账号适用于 host 的 Cookie 列表。"""
    acc = get_account(aid) if aid else current_account()
    if not acc:
        return []
    out = []
    for c in acc.get("cookies") or []:
        dom = c["domain"].lstrip(".")
        if host == dom or host.endswith("." + dom):
            out.append(c)
    return out


def cookie_header(host, aid=None):
    return "; ".join(f'{c["name"]}={c["value"]}' for c in cookies_for(host, aid))


def csrf_token(aid=None):
    for c in cookies_for("vivo.com.cn", aid):
        if c["name"] == "vivo_yun_csrftoken":
            return c["value"]
    return ""


def age_hours(aid=None):
    acc = get_account(aid) if aid else current_account()
    if not acc:
        return None
    return max(0, (time.time() - (acc.get("ts") or 0)) / 3600)


# ------------------------------------------------------------------ 兼容旧接口

def grab_cookies(port=CDP_PORT):
    acc = grab(port=port)
    return {"cookies": acc["cookies"], "ts": acc["ts"]}


def load_cookies(max_age=MAX_AGE):
    acc = current_account()
    if not acc:
        return None
    return {"cookies": acc.get("cookies") or [], "ts": acc.get("ts") or 0}
