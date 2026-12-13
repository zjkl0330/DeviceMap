"""OPPO / HeyTap 查找设备接口。

加密方式（从前端 JS 逆向得到）：
  1. 随机生成 128 位 AES key 与 iv（各 16 字节，base64 编码）
  2. 用 AES-CBC + PKCS7 加密明文 JSON → base64
  3. 用 RSA(公钥) 分别加密 key、iv → base64
  4. 三者用 "." 拼成   base64(RSA(key)).base64(RSA(iv)).base64(AES(text))

公钥为前端硬编码，属于客户端公开信息。

接口基址：https://find.heytap.com/console/web/
"""

import base64
import json
import os
import random
import string
import urllib.request

from cryptography.hazmat.primitives import padding as sym_padding
from cryptography.hazmat.primitives.asymmetric import padding as asym_padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.serialization import load_der_public_key

API_HOST = "https://find.heytap.com"
UA = ("Mozilla/5.0 (Linux; Android 12; K1) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36 EdgA/158.0.0.0")

# 前端 JS 里的固定公钥（DER, base64）
PUBKEY_B64 = ("MFwwDQYJKoZIhvcNAQEBBQADSwAwSAJBAKMjoNhKnpqt47eBRdaccgOlCYqkBIvqBzLk"
              "RTakY8/3Bz79EYcmpd3LJ61KoougpkYEGTNZ/pfEisXNKoG+uC8CAwEAAQ==")

# ── 接口路径（v4 为当前在用的版本）
EP = {
    "login": "/console/web/v1/login",
    "logout": "/console/web/v1/logout",
    "userinfo": "/console/web/v1/getUserBaseInfo",
    "exist": "/console/web/v2/existUserDevices",
    "devices": "/console/web/v4/getUserDevices",
    "postDevices": "/console/web/v4/postUserDevices",
    "single": "/console/web/v2/getSingleUserDevice",
    "history": "/console/web/v2/listHistoryLocation",
    "historyPaged": "/console/web/v3/listPagedHistoryLocation",
    "clearHistory": "/console/web/v1/clearHistoryLocation",
    "notice": "/console/web/v2/getNotice",
    "ticket": "/console/web/v1/ticket/grant",
    "ring": "/console/web/v1/postNotification",
    "lockStatus": "/console/web/v3/getLockScreenStatus",
    "sendMsg": "/console/web/v3/sendMsg",
    "contact": "/console/web/v3/queryEmergencyContact",
}


class OppoError(Exception):
    pass


class OppoAuthError(OppoError):
    pass


# ------------------------------------------------------------------ 加密

def _rsa_pub():
    der = base64.b64decode(PUBKEY_B64)
    return load_der_public_key(der)


def _rsa_encrypt(pubkey, data: bytes) -> str:
    ct = pubkey.encrypt(data, asym_padding.PKCS1v15())
    return base64.b64encode(ct).decode()


def _rand_key(bits=128) -> bytes:
    """前端的 genKeyIv：从字母数字里随机取，base64 后作为 AES key/iv。"""
    alphabet = string.ascii_letters + string.digits
    raw = "".join(random.choice(alphabet) for _ in range(bits // 8))
    return base64.b64encode(raw.encode())


def encrypt_payload(obj, return_keys=False):
    """把 dict/list/str 加密成三段点分格式。

    return_keys=True 时返回 (密文, key_b64, iv_b64)，用于解密响应。
    """
    pub = _rsa_pub()
    key_b64 = _rand_key(128)
    iv_b64 = _rand_key(128)
    key = base64.b64decode(key_b64)
    iv = base64.b64decode(iv_b64)

    text = obj if isinstance(obj, str) else json.dumps(obj, ensure_ascii=False, separators=(",", ":"))
    data = text.encode("utf-8")

    padder = sym_padding.PKCS7(128).padder()
    padded = padder.update(data) + padder.finalize()

    cipher = Cipher(algorithms.AES(key), modes.CBC(iv))
    enc = cipher.encryptor()
    ct = enc.update(padded) + enc.finalize()
    aes_b64 = base64.b64encode(ct).decode()

    out = ".".join([_rsa_encrypt(pub, key_b64), _rsa_encrypt(pub, iv_b64), aes_b64])
    return (out, key_b64, iv_b64) if return_keys else out


def decrypt_response(raw: bytes, key_b64: bytes, iv_b64: bytes) -> str:
    """响应用请求时那对 AES key/iv 解密（AES-CBC/PKCS7）。"""
    try:
        key = base64.b64decode(key_b64)
        iv = base64.b64decode(iv_b64)
        ct = base64.b64decode(raw if isinstance(raw, bytes) else raw.encode())
        cipher = Cipher(algorithms.AES(key), modes.CBC(iv))
        dec = cipher.decryptor()
        padded = dec.update(ct) + dec.finalize()
        unpadder = sym_padding.PKCS7(128).unpadder()
        data = unpadder.update(padded) + unpadder.finalize()
        return data.decode("utf-8", "replace")
    except Exception as e:
        raise OppoError(f"解密失败：{e}") from e


# ------------------------------------------------------------------ 客户端

class OppoClient:
    """OPPO 查找设备。Cookie 由登录页获取后交给这里。"""

    def __init__(self, cookie="", token_key="", ctoken=""):
        self.cookie = cookie
        self.token_key = token_key
        self.ctoken = ctoken

    def _headers(self):
        h = {
            "User-Agent": UA,
            "Content-Type": "application/json",
            "Accept": "application/json, text/plain, */*",
            "Origin": "https://cloud.heytap.com",
            "Referer": "https://cloud.heytap.com/pagemodule.html",
        }
        if self.cookie:
            h["Cookie"] = self.cookie
        if self.token_key:
            h["TOKENKEY"] = self.token_key
        if self.ctoken:
            h["ctoken"] = str(self.ctoken)
        return h

    def _post(self, path, payload):
        cipher_text, key_b64, iv_b64 = encrypt_payload(payload, return_keys=True)
        body = cipher_text.encode()
        req = urllib.request.Request(API_HOST + path, data=body, method="POST",
                                     headers=self._headers())
        try:
            with urllib.request.urlopen(req, timeout=25) as r:
                raw = r.read()
        except urllib.error.HTTPError as e:
            raise OppoError(f"HTTP {e.code}") from e
        except Exception as e:
            raise OppoError(f"网络错误：{e}") from e

        text = raw.decode("utf-8", "replace").strip()
        if not text.startswith("{"):
            # 密文响应，用请求时的 key/iv 解
            text = decrypt_response(raw, key_b64, iv_b64).strip()
        try:
            j = json.loads(text)
        except json.JSONDecodeError:
            raise OppoError(f"返回不是 JSON：{text[:80]}")

        code = j.get("code")
        if code == 233:
            raise OppoError("加密未被接受（233）")
        if code in (401, 403, 1001, 1002):
            raise OppoAuthError(f"登录态失效（{code}）：{j.get('errmsg')}")
        if code not in (0, 200, "0", "200"):
            raise OppoError(f"接口错误 {code}：{j.get('errmsg')}")
        return j.get("data")

    # -------------------------------------------------------------- 业务

    def devices(self):
        """设备列表。"""
        return self._post(EP["devices"], {})

    def exist(self):
        """是否已有绑定设备。"""
        return self._post(EP["exist"], {})

    def userinfo(self):
        return self._post(EP["userinfo"], {})

    def single(self, device_id):
        return self._post(EP["single"], {"deviceId": device_id})

    def normalized_devices(self):
        """规整成统一结构，供上层直接用。"""
        raw = self.devices() or []
        out = []
        for d in raw:
            if not isinstance(d, dict):
                continue
            coord = (d.get("coordinate") or "").replace(" ", "")
            lat = lon = None
            if "," in coord:
                try:
                    a, b = coord.split(",")[:2]
                    lat, lon = float(a), float(b)
                except ValueError:
                    pass
            if lat is not None and lon is not None:
                try:
                    from .coordconv import bd09_to_gcj
                    lat, lon = bd09_to_gcj(lat, lon)
                except Exception:
                    pass
            out.append({
                "platform": "oppo",
                "id": d.get("deviceId"),
                "name": d.get("deviceName") or "OPPO 设备",
                "model": d.get("deviceName"),
                "online": 1 if d.get("onlineStatus") == 1 else 0,
                "lat": lat,
                "lon": lon,
                "address": d.get("poi") or "",
                "poi_time": d.get("poiTime") or "",
                "sim1": d.get("phoneNumber1"),
                "sim2": d.get("phoneNumber2"),
                "radius": None,
                "raw": d,
            })
        return out

    def history(self, device_id, size=20):
        return self._post(EP["history"], {"deviceId": device_id,
                                          "pageNum": 1, "pageSize": size})
