"""距离与方位计算工具。"""

from math import radians, sin, cos, asin, sqrt, atan2, degrees, pi

EARTH_R = 6371008.8  # 平均地球半径（米）


def haversine(lat1, lon1, lat2, lon2):
    """两点球面距离，单位米。"""
    p1, p2 = radians(lat1), radians(lat2)
    dphi = p2 - p1
    dlmb = radians(lon2 - lon1)
    a = sin(dphi / 2) ** 2 + cos(p1) * cos(p2) * sin(dlmb / 2) ** 2
    return 2 * EARTH_R * asin(min(1.0, sqrt(a)))


def bearing(lat1, lon1, lat2, lon2):
    """从点1看点2的方位角（度，正北为0，顺时针）。"""
    p1, p2 = radians(lat1), radians(lat2)
    dl = radians(lon2 - lon1)
    y = sin(dl) * cos(p2)
    x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
    return (degrees(atan2(y, x)) + 360) % 360


def compass(deg):
    """方位角转中文方位。"""
    names = ["北", "东北", "东", "东南", "南", "西南", "西", "西北"]
    return names[int((deg + 22.5) % 360 // 45)]


def fmt_distance(m):
    """人类可读距离。"""
    if m is None:
        return "未知"
    if m < 1000:
        return f"{m:.0f} 米"
    if m < 10000:
        return f"{m / 1000:.2f} 公里"
    return f"{m / 1000:.1f} 公里"


def fmt_age(ms_ts, now_ms):
    """时间戳到现在多久。"""
    if not ms_ts:
        return "未知"
    d = max(0, (now_ms - ms_ts) / 1000)
    if d < 60:
        return f"{d:.0f} 秒前"
    if d < 3600:
        return f"{d / 60:.0f} 分钟前"
    if d < 86400:
        return f"{d / 3600:.1f} 小时前"
    return f"{d / 86400:.1f} 天前"


def parse_coord_link(text):
    """从地图分享链接/文本里解析经纬度。

    支持：
      - https://uri.amap.com/marker?position=114.9,25.8
      - https://www.amap.com/regeo?lng=114.9&lat=25.8
      - https://api.map.baidu.com/marker?location=25.8,114.9
      - https://maps.google.com/?q=25.8,114.9  / @25.8,114.9
      - 纯文本 "25.817883,114.925521"
      - 纯文本 "114.925521 25.817883"
    返回 (lat, lon) 或 None。
    """
    import re
    if not text:
        return None

    def ok(lat, lon):
        try:
            lat, lon = float(lat), float(lon)
        except (TypeError, ValueError):
            return None
        if -90 <= lat <= 90 and -180 <= lon <= 180:
            return (lat, lon)
        return None

    # amap uri.marker: position=lon,lat
    m = re.search(r"position=([0-9.]+),([0-9.]+)", text)
    if m:
        return ok(m.group(2), m.group(1))

    # amap lng=&lat=
    ml = re.search(r"[?&]lng=([0-9.]+)", text)
    mt = re.search(r"[?&]lat=([0-9.]+)", text)
    if ml and mt:
        return ok(mt.group(1), ml.group(1))

    # baidu location 或 google q= / @ : 都是 lat,lng
    m = re.search(r"(?:location|q|query)=([0-9.]+),([0-9.]+)", text)
    if m:
        a, b = float(m.group(1)), float(m.group(2))
        if 15 <= a <= 55 and 70 <= b <= 140:      # lat,lng
            return ok(a, b)
        if 70 <= a <= 140 and 15 <= b <= 55:      # lng,lat
            return ok(b, a)

    m = re.search(r"@(-?[0-9.]+),(-?[0-9.]+)", text)
    if m:
        return ok(m.group(1), m.group(2))

    # 中文标注：经度xxx 纬度yyy
    mj = re.search(r"经度\s*[:：=]?\s*(-?[0-9.]+)", text)
    mw = re.search(r"纬度\s*[:：=]?\s*(-?[0-9.]+)", text)
    if mj and mw:
        c = ok(float(mw.group(1)), float(mj.group(1)))
        if c:
            return c

    # 裸坐标：判断哪一个是纬度
    m = re.search(r"(-?[0-9]{1,3}(?:\.[0-9]{2,})?)\s*[,， ]\s*(-?[0-9]{1,3}(?:\.[0-9]{2,})?)", text)
    if m:
        a, b = float(m.group(1)), float(m.group(2))
        if 15 <= a <= 55 and 70 <= b <= 140:
            return ok(a, b)
        if 70 <= a <= 140 and 15 <= b <= 55:
            return ok(b, a)
    return None
