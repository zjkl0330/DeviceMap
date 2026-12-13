"""确定"我"当前的位置。

按优先级尝试多个来源，任一可用即返回，并标注来源与精度：

1. manual   —— 用户手动保存的坐标（最准，跨会话保留）
2. adb      —— 通过 ADB 读系统定位（华为等系统会打码，能读到即用）
3. ip       —— 公网 IP 归属地（粗，仅兜底）

每个来源返回:
    {"lat":..,"lon":..,"accuracy":米,"source":"manual|adb|ip","detail":"说明","ts":秒}
"""

import json
import os
import re
import subprocess
import time
import urllib.request

from .geo import parse_coord_link

HOME = os.path.expanduser("~/.vivo_distance")
MANUAL = os.path.join(HOME, "my_location.json")

ADB_SERIAL_FILE = os.path.join(HOME, "adb_serial")


# ----------------------------------------------------------------- 手动坐标

def save_manual(text):
    """从链接或经纬度文本保存我的位置。返回 dict 或 None。"""
    c = parse_coord_link(text)
    if not c:
        return None
    lat, lon = c
    os.makedirs(HOME, exist_ok=True)
    data = {"lat": lat, "lon": lon, "ts": time.time(), "raw": text[:200]}
    with open(MANUAL, "w") as f:
        json.dump(data, f)
    os.chmod(MANUAL, 0o600)
    return {**data, "accuracy": 20, "source": "manual", "detail": "手动设定"}


def get_manual():
    if not os.path.exists(MANUAL):
        return None
    try:
        with open(MANUAL) as f:
            d = json.load(f)
    except Exception:
        return None
    if "lat" not in d or "lon" not in d:
        return None
    return {
        "lat": d["lat"], "lon": d["lon"], "ts": d.get("ts", 0),
        "accuracy": 20, "source": "manual",
        "detail": f"手动设定（{time.strftime('%m-%d %H:%M', time.localtime(d.get('ts', 0)))}）",
    }


def clear_manual():
    if os.path.exists(MANUAL):
        os.remove(MANUAL)


# --------------------------------------------------------------------- ADB

def _adb(args, serial=None, timeout=15):
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += args
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except Exception:
        return None
    if r.returncode != 0:
        return None
    return r.stdout


def adb_serial():
    if os.path.exists(ADB_SERIAL_FILE):
        try:
            with open(ADB_SERIAL_FILE) as f:
                s = f.read().strip()
            if s:
                return s
        except Exception:
            pass
    out = _adb(["devices"])
    if not out:
        return None
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            return parts[0]
    return None


def _parse_dumpsys_location(text):
    """从 dumpsys location 里抽最近一次坐标。打码的（含 *）视为不可用。"""
    best = None
    # Location[network 25.817883,114.925521 time=... hAcc=15.0 ...]
    for m in re.finditer(
            r"Location\[(?P<prov>\w+)\s+(?P<lat>-?\d+\.\d+),(?P<lon>-?\d+\.\d+)"
            r"\s+time=(?P<ts>\d+)[^\]]*?(?:hAcc=(?P<acc>[\d.]+))?", text):
        lat = float(m.group("lat"))
        lon = float(m.group("lon"))
        ts = int(m.group("ts")) / 1000.0
        acc = float(m.group("acc")) if m.group("acc") else 50.0
        if best is None or ts > best["ts"]:
            best = {"lat": lat, "lon": lon, "ts": ts, "accuracy": acc,
                    "provider": m.group("prov")}
    if best:
        return best
    # 打码形式：25******,115****** —— 不可用，但可用于判断"系统有定位"
    if re.search(r"Location\[\w+\s+\d+\*+,\d+\*+", text):
        return {"redacted": True}
    return None


def get_adb():
    serial = adb_serial()
    out = _adb(["shell", "dumpsys", "location"], serial=serial, timeout=20)
    if not out:
        return None
    r = _parse_dumpsys_location(out)
    if not r or r.get("redacted"):
        detail = ("系统定位坐标被打码（华为/荣耀近似定位保护）" if r else "没有可用的系统定位")
        return {"unavailable": True, "detail": detail}
    # 太旧（>10 分钟）当作过期
    age = time.time() - r["ts"]
    r.update({
        "source": "adb",
        "detail": f"手机 {r['provider']} 定位，{int(age)} 秒前",
        "stale": age > 600,
    })
    return r


# ---------------------------------------------------------------------- IP

IP_PROVIDERS = [
    # (name, url, 解析函数)
    ("ipinfo.io", "https://ipinfo.io/json",
     lambda j: _ip_split(j.get("loc"))),
    ("ip-api.com", "http://ip-api.com/json/?fields=status,lat,lon,city,regionName",
     lambda j: (j.get("lat"), j.get("lon")) if j.get("status") == "success" else None),
]


def _ip_split(loc):
    if not loc or "," not in loc:
        return None
    a, b = loc.split(",")[:2]
    try:
        return float(a), float(b)
    except ValueError:
        return None


def get_ip():
    for name, url, parse in IP_PROVIDERS:
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "curl/8"})
            with urllib.request.urlopen(req, timeout=8) as r:
                j = json.loads(r.read().decode())
            c = parse(j)
            if c:
                return {
                    "lat": c[0], "lon": c[1], "accuracy": 5000,
                    "source": "ip", "ts": time.time(),
                    "detail": f"公网 IP 归属地（{name}），误差可能数公里",
                }
        except Exception:
            continue
    return None


# ------------------------------------------------------------------- 汇总

def get_page():
    """尝试浏览器页面定位（部分机型可用）。"""
    try:
        from . import pageloc
        v = pageloc.page_geolocation()
        if v:
            return {**v, "source": "page", "ts": time.time(),
                    "detail": "浏览器页面定位"}
    except Exception:
        pass
    return None


def locate(prefer="auto"):
    """返回我当前位置。prefer: auto|manual|page|adb|ip

    auto 的取舍：能用精确来源就用；只有 IP 时也返回，但标记 precision="coarse"，
    让上层界面明确提示"这个结果只能看大概，不能当真距离"。
    """
    if prefer in ("auto", "manual"):
        m = get_manual()
        if m:
            return {**m, "stale": False, "precision": "fine"}
    if prefer in ("auto", "page"):
        p = get_page()
        if p:
            return {**p, "stale": False, "precision": "fine"}
    if prefer in ("auto", "adb"):
        a = get_adb()
        if a and not a.get("unavailable") and not a.get("stale"):
            return {**a, "precision": "fine"}
    if prefer in ("auto", "adb"):
        a = get_adb()
        if a and not a.get("unavailable"):
            return {**a, "precision": "coarse"}
    if prefer in ("auto", "ip"):
        i = get_ip()
        if i:
            return {**i, "stale": False, "precision": "coarse"}
    return None


def diagnose():
    """各来源可用性诊断，供界面提示。"""
    out = {}
    m = get_manual()
    out["manual"] = {"ok": bool(m), "detail": m["detail"] if m else "未设定"}
    p = get_page()
    out["page"] = {"ok": bool(p),
                   "detail": "浏览器定位可用" if p else "被系统拦截（华为近似定位）"}
    a = get_adb()
    if a is None:
        out["adb"] = {"ok": False, "detail": "ADB 不可用"}
    elif a.get("unavailable"):
        out["adb"] = {"ok": False, "detail": a["detail"]}
    else:
        out["adb"] = {"ok": not a.get("stale"),
                      "detail": a.get("detail") or "可用"}
    i = get_ip()
    out["ip"] = {"ok": bool(i), "detail": i["detail"] if i else "IP 定位失败"}
    return out
