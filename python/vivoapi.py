"""vivo 查找设备接口客户端（支持多账号）。

接口来自 find.vivo.com.cn H5 前端（已用真实请求抓包确认）：
  GET  https://webcloud.vivo.com.cn/queryaccount           账号资料
  POST https://webcloud.vivo.com.cn/findphone/v3/devices   设备列表
  POST https://webcloud.vivo.com.cn/findphone/devicestatus 单设备实时状态

鉴权：账号 Cookie + vivo_yun_csrftoken 头。
"""

import gzip
import json
import urllib.error
import urllib.parse
import urllib.request

from . import coordconv, vivosession

API_HOST = "webcloud.vivo.com.cn"
ORIGIN = "https://find.vivo.com.cn"
UA = ("Mozilla/5.0 (Linux; Android 12; K1) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36 EdgA/158.0.0.0")

TIMEOUT = 25


class VivoError(Exception):
    pass


class AuthError(VivoError):
    """登录态问题，需要重新登录。"""


class VivoClient:
    def __init__(self, auto_grab=True, account_id=None):
        self.account_id = account_id
        if vivosession.current_account() is None and auto_grab:
            try:
                vivosession.grab()
            except Exception:
                pass

    # --------------------------------------------------------------- 底层请求

    def _headers(self):
        return {
            "Cookie": vivosession.cookie_header(API_HOST, self.account_id),
            "x-yun-csrftoken": vivosession.csrf_token(self.account_id),
            "Origin": ORIGIN,
            "Referer": ORIGIN + "/",
            "User-Agent": UA,
            "Accept": "application/json, text/plain, */*",
            "Accept-Language": "zh-CN,zh;q=0.9",
        }

    def _request(self, path, data=None, method="POST"):
        if not vivosession.cookie_header(API_HOST, self.account_id):
            raise AuthError("没有登录态，请先登录 vivo 账号")

        body = urllib.parse.urlencode(data).encode() if data else None
        headers = self._headers()
        if body is not None:
            headers["Content-Type"] = "application/x-www-form-urlencoded"

        req = urllib.request.Request(f"https://{API_HOST}{path}", data=body,
                                     method=method, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
                raw = r.read()
                if r.headers.get("Content-Encoding") == "gzip":
                    raw = gzip.decompress(raw)
                text = raw.decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            raise VivoError(f"HTTP {e.code}：{path}") from e
        except Exception as e:
            raise VivoError(f"网络错误：{e}") from e

        if not text.strip().startswith("{"):
            raise AuthError("登录态失效，请重新登录 vivo 账号")

        try:
            j = json.loads(text)
        except json.JSONDecodeError as e:
            raise VivoError("接口返回不是 JSON") from e

        code = j.get("code")
        if code in (21005, 21006, 21007, 21008):
            raise AuthError(f"登录态失效（{code}）：{j.get('msg') or ''}")
        if code not in (0, "0"):
            raise VivoError(f"接口错误 code={code} msg={j.get('msg')}")
        return j.get("data")

    def _post(self, path, data):
        return self._request(path, data, "POST")

    # ------------------------------------------------------------------ 业务

    def account(self):
        """账号资料：昵称、手机号（已脱敏）、头像。"""
        d = self._request("/queryaccount", None, "GET") or {}
        return {
            "name": d.get("name") or "",
            "email": d.get("email") or "",
            "phone": d.get("phonenum") or "",
            "uuid": d.get("uuid") or "",
            "avatar": d.get("avatar") or "",
            "stat": d.get("stat"),
        }

    def devices(self):
        data = self._post("/findphone/v3/devices", {"round": "0"})
        out = []
        for d in (data or {}).get("myDevices") or []:
            out.append({
                "id": d.get("id"),
                "model": d.get("model"),
                "alias": d.get("alias") or d.get("model"),
                "imei": d.get("imei"),
                "emmcId": d.get("emmcId"),
                "version": d.get("version"),
                "online": d.get("online"),
                "lost": d.get("lost"),
                "utime": d.get("utime"),
                "raw": d,
            })
        return out

    def status(self, dev):
        data = self._post("/findphone/devicestatus", {
            "version": str(dev.get("version") or ""),
            "model": dev.get("model") or "",
            "imei": dev.get("imei") or "",
            "round": "0",
            "source": "devicepage",
            "emmcId": dev.get("emmcId") or "",
        })
        vo = (data or {}).get("deviceVO") or {}
        loc = vo.get("location") or {}
        lat = _num(loc.get("latitude"))
        lon = _num(loc.get("longitude"))
        # vivo 前端用百度地图，回传 BD-09；转成 GCJ-02 才能对高德瓦片
        if lat is not None and lon is not None:
            lat, lon = coordconv.bd09_to_gcj(lat, lon)
        return {
            "device": vo,
            "lat": lat,
            "lon": lon,
            "radius": _num(loc.get("radius")),
            "address": loc.get("locationDesc") or "",
            "located_at": loc.get("time"),
            "server_time": (data or {}).get("serverTime"),
            "online": vo.get("online"),
            "battery": (data or {}).get("batteryInfo") or vo.get("battery"),
            "raw": data,
        }


def _num(v):
    try:
        return float(v)
    except (TypeError, ValueError):
        return None
