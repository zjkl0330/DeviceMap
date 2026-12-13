"""通过 Edge DevTools 读取页面地图中心 / 页面内定位（补充来源）。

这台华为设备对浏览器 geolocation 做了强制拦截（错误码 2），
因此这里主要用于两种情况：
  1. 读取 vivo 页面地图中心，用于把"设备位置"用作参照点
  2. 在允许定位的机型上，直接取页面定位作为精确来源
"""

import json
import time

from . import vivosession


def _call(ws, i, method, params=None, timeout=15):
    ws.send(json.dumps({"id": i, "method": method, "params": params or {}}))
    end = time.time() + timeout
    while time.time() < end:
        ws.settimeout(max(0.5, end - time.time()))
        try:
            msg = json.loads(ws.recv())
        except Exception as e:
            return {"__error__": str(e)}
        if msg.get("id") == i:
            return msg
    return {"__error__": "timeout"}


def _page(match="vivo.com"):
    for t in vivosession.cdp_targets():
        if t.get("type") == "page" and match in t.get("url", ""):
            return t
    return None


def map_center():
    """返回 vivo 页面地图中心 {"lat","lon"} 或 None。"""
    page = _page()
    if not page:
        return None
    import websocket
    ws = websocket.create_connection(page["webSocketDebuggerUrl"], timeout=12,
                                     suppress_origin=True)
    try:
        expr = """
        (()=>{
          for (const k of Object.keys(window)) {
            if (!k.startsWith('__global_map_instance')) continue;
            try { const c = window[k].getCenter(); return {lat:c.lat, lng:c.lng}; } catch(e){}
          }
          return null;
        })()
        """
        r = _call(ws, 1, "Runtime.evaluate",
                  {"expression": expr, "returnByValue": True, "awaitPromise": True})
        v = (r.get("result") or {}).get("result", {}).get("value")
        if v and "lat" in v:
            return {"lat": float(v["lat"]), "lon": float(v["lng"])}
    finally:
        try:
            ws.close()
        except Exception:
            pass
    return None


def page_geolocation(timeout_s=18):
    """尝试页面内 geolocation。成功返回 {"lat","lon","accuracy"}，失败返回 None。"""
    page = _page()
    if not page:
        return None
    import websocket
    ws = websocket.create_connection(page["webSocketDebuggerUrl"], timeout=12,
                                     suppress_origin=True)
    try:
        expr = """(async()=>await new Promise(r=>{
          const tm=setTimeout(()=>r(null),%d);
          navigator.geolocation.getCurrentPosition(
            p=>{clearTimeout(tm);r({lat:p.coords.latitude,lon:p.coords.longitude,accuracy:p.coords.accuracy})},
            e=>{clearTimeout(tm);r(null)},
            {enableHighAccuracy:true,timeout:%d,maximumAge:0});
        }))()""" % (timeout_s * 1000, (timeout_s - 2) * 1000)
        r = _call(ws, 1, "Runtime.evaluate",
                  {"expression": expr, "returnByValue": True, "awaitPromise": True,
                   "userGesture": True}, timeout=timeout_s + 10)
        v = (r.get("result") or {}).get("result", {}).get("value")
        if v and "lat" in v:
            return {"lat": float(v["lat"]), "lon": float(v["lon"]),
                    "accuracy": float(v.get("accuracy") or 50)}
    finally:
        try:
            ws.close()
        except Exception:
            pass
    return None
