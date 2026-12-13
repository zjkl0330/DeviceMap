#!/usr/bin/env python3
"""vivo 距离 — 命令行界面。

用法：
  python3 -m vivo_distance              # 单次查询（默认）
  python3 -m vivo_distance watch        # 持续刷新
  python3 -m vivo_distance here <链接/经纬度>   # 设定我的位置
  python3 -m vivo_distance where        # 查看我的位置与来源
  python3 -m vivo_distance login        # 从 Edge 重新抓取登录态
  python3 -m vivo_distance doctor       # 诊断各数据来源
  python3 -m vivo_distance json         # 机器可读输出
"""

import json
import os
import sys
import time

from . import __version__, mylocation, vivosession
from .geo import bearing, compass, fmt_age, fmt_distance
from .vivoapi import VivoClient, VivoError

C = {
    "r": "\033[0m", "b": "\033[1m", "dim": "\033[2m",
    "g": "\033[32m", "y": "\033[33m", "c": "\033[36m", "red": "\033[31m",
    "m": "\033[35m",
}


def color_on():
    return sys.stdout.isatty() and os.environ.get("NO_COLOR") is None


def c_(txt, *keys):
    if not color_on():
        return txt
    return "".join(C[k] for k in keys) + txt + C["r"]


# --------------------------------------------------------------- 数据聚合

def collect(prefer="auto", device_index=None):
    cli = VivoClient()
    devs = cli.devices()
    if not devs:
        raise VivoError("账号下没有设备")

    if device_index is not None:
        if not (0 <= device_index < len(devs)):
            raise VivoError(f"设备编号超出范围（共 {len(devs)} 台）")
        devs = [devs[device_index]]

    me = mylocation.locate(prefer)

    results = []
    for d in devs:
        st = cli.status(d)
        item = {
            "name": d["alias"],
            "model": d["model"],
            "online": st["online"],
            "address": st["address"],
            "lat": st["lat"],
            "lon": st["lon"],
            "radius": st["radius"],
            "located_at": st["located_at"],
            "battery": st["battery"],
            "server_time": st["server_time"],
        }
        if me and st["lat"] is not None and st["lon"] is not None:
            item["distance"] = _hav(me["lat"], me["lon"], st["lat"], st["lon"])
            item["bearing"] = bearing(me["lat"], me["lon"], st["lat"], st["lon"])
            item["direction"] = compass(item["bearing"])
        results.append(item)

    return {"me": me, "devices": results, "fetched_at": time.time() * 1000}


def _hav(a, b, c, d):
    from .geo import haversine
    return haversine(a, b, c, d)


# ------------------------------------------------------------------ 渲染

def render(data, compact=False):
    me = data["me"]
    now = data["fetched_at"]
    out = []
    out.append(c_(f"vivo 查找设备 · 距离  v{__version__}", "b", "c"))
    out.append("")

    if me:
        stale = me.get("stale")
        coarse = me.get("precision") == "coarse"
        tag = c_("（数据较旧）", "y") if stale else ""
        out.append(
            f"  我的位置  {me['lat']:.6f}, {me['lon']:.6f}  "
            f"±{me['accuracy']:.0f}m  {c_(me['source'], 'm')}{tag}"
        )
        out.append(c_(f"            {me['detail']}", "dim"))
        if coarse:
            out.append(c_("            ⚠ 这是粗略位置，距离仅供参考", "y"))
            out.append(c_("            要准确距离：python3 -m vivo_distance here <你当前的地图链接>", "dim"))
    else:
        out.append(c_("  我的位置：拿不到，无法计算距离", "red"))
        out.append(c_("            用 here 命令设一次即可：python3 -m vivo_distance here 25.8,114.9", "dim"))
    out.append("")

    for it in data["devices"]:
        online = it.get("online")
        if online == 1:
            st = c_("● 在线", "g")
        else:
            st = c_("○ 离线", "y")
        out.append(f"  {c_(it['name'], 'b')}  {st}")

        if it.get("distance") is not None:
            dist = fmt_distance(it["distance"])
            arrow = _arrow(it["bearing"])
            approx = c_("  ≈", "dim") if (me and me.get("precision") == "coarse") else ""
            out.append(
                f"    距离  {c_(dist + approx, 'b', 'c')}   "
                f"{arrow} {it['direction']}（{it['bearing']:.0f}°）"
            )
        elif it.get("lat") is None:
            out.append(c_("    距离  设备当前没有定位数据", "y"))
        else:
            out.append(c_("    距离  缺少我的位置", "y"))

        if it.get("address"):
            out.append(f"    地点  {it['address']}")
        if it.get("lat") is not None:
            acc = f"  ±{it['radius']:.0f}m" if it.get("radius") else ""
            out.append(c_(f"    坐标  {it['lat']:.6f}, {it['lon']:.6f}{acc}", "dim"))
        if it.get("located_at"):
            out.append(c_(f"    更新  {fmt_age(it['located_at'], now)}", "dim"))
        out.append("")
    return "\n".join(out)


def _arrow(deg):
    """方位角转箭头。"""
    if deg is None:
        return ""
    arrows = ["↑", "↗", "→", "↘", "↓", "↙", "←", "↖"]
    return arrows[int((deg + 22.5) % 360 // 45)]


# ------------------------------------------------------------------ 命令

def cmd_once(args):
    prefer = "auto"
    idx = None
    for a in args:
        if a in ("manual", "adb", "ip"):
            prefer = a
        elif a.isdigit():
            idx = int(a)
    data = collect(prefer, idx)
    print(render(data))


def cmd_watch(args):
    interval = 60
    for a in args:
        if a.startswith("-i"):
            interval = int(a[2:] or 60)
        elif a.isdigit():
            interval = int(a)
    print(c_("持续刷新（Ctrl+C 退出）", "dim"))
    try:
        while True:
            os.system("clear" if os.name == "posix" else "cls")
            try:
                data = collect()
                print(render(data))
            except VivoError as e:
                print(c_(f"  出错：{e}", "red"))
            print(c_(f"  下次刷新 {interval} 秒后 · Ctrl+C 退出", "dim"))
            time.sleep(interval)
    except KeyboardInterrupt:
        print("\n已退出")


def cmd_here(args):
    if not args:
        print("用法：here <地图链接 或 纬度,经度>")
        print("示例：here https://uri.amap.com/marker?position=114.9255,25.8179")
        print("      here 25.8179,114.9255")
        return 1
    r = mylocation.save_manual(" ".join(args))
    if not r:
        print(c_("没解析出经纬度，请检查格式", "red"))
        return 1
    print(c_("已设定我的位置", "g"))
    print(f"  {r['lat']:.6f}, {r['lon']:.6f}")
    return 0


def cmd_where(args):
    d = mylocation.diagnose()
    me = mylocation.locate()
    if me:
        print(f"当前位置：{me['lat']:.6f}, {me['lon']:.6f}  ±{me['accuracy']:.0f}m")
        print(f"来源：{me['source']} — {me['detail']}")
    else:
        print(c_("拿不到当前位置", "red"))
    print("\n各来源：")
    for k, v in d.items():
        mark = c_("✓", "g") if v["ok"] else c_("✗", "y")
        print(f"  {mark} {k:7s} {v['detail']}")
    h = vivosession.age_hours()
    if h is not None:
        left = 14 * 24 - h
        print(f"\n登录态：已缓存 {h:.1f} 小时，约剩 {max(0, left):.0f} 小时")
    else:
        print(c_("\n登录态：未缓存，运行 login", "y"))
    return 0


def cmd_login(args):
    try:
        d = vivosession.grab_cookies()
    except Exception as e:
        print(c_(f"抓取失败：{e}", "red"))
        print(c_("请确认 Edge 已打开 find.vivo.com.cn 且处于登录状态", "dim"))
        return 1
    n = len([c for c in d["cookies"] if c["name"] == "vivo_account_cookie_iqoo_authtoken"])
    print(c_("登录态已保存", "g") + f"（{len(d['cookies'])} 条 Cookie，有效期按 14 天）")
    return 0


def cmd_doctor(args):
    print(c_(f"vivo 距离 诊断 v{__version__}", "b"))
    print("\n[登录态]")
    if vivosession.load_cookies() is None:
        print(c_("  ✗ 没有可用登录态", "y"))
    else:
        h = vivosession.age_hours()
        print(c_(f"  ✓ Cookie 缓存 {h:.1f} 小时", "g"))
        try:
            cli = VivoClient(auto_grab=False)
            devs = cli.devices()
            print(c_(f"  ✓ 接口可用，{len(devs)} 台设备", "g"))
            for d in devs:
                print(f"      {d['alias']}  在线={d['online']}")
        except VivoError as e:
            print(c_(f"  ✗ 接口不可用：{e}", "red"))

    print("\n[我的位置]")
    for k, v in mylocation.diagnose().items():
        mark = c_("✓", "g") if v["ok"] else c_("✗", "y")
        print(f"  {mark} {k:7s} {v['detail']}")

    print("\n[设备定位]")
    try:
        cli = VivoClient(auto_grab=False)
        for d in cli.devices():
            st = cli.status(d)
            if st["lat"] is not None:
                age = fmt_age(st["located_at"], time.time() * 1000)
                print(c_(f"  ✓ {d['alias']}：{st['lat']:.6f},{st['lon']:.6f}（{age}）", "g"))
            else:
                print(c_(f"  ✗ {d['alias']}：无定位数据", "y"))
    except VivoError as e:
        print(c_(f"  ✗ {e}", "red"))
    return 0


def cmd_json(args):
    data = collect()
    print(json.dumps(data, ensure_ascii=False, indent=2))
    return 0


def cmd_serve(args):
    port = 8787
    for a in args:
        if a.isdigit():
            port = int(a)
    from .server import serve
    serve(port=port)
    return 0


COMMANDS = {
    "once": cmd_once, "watch": cmd_watch, "here": cmd_here,
    "where": cmd_where, "login": cmd_login, "doctor": cmd_doctor,
    "json": cmd_json, "serve": cmd_serve,
}


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    if not argv:
        return COMMANDS["once"]([]) or 0
    cmd = argv[0]
    if cmd in ("-h", "--help", "help"):
        print(__doc__)
        return 0
    if cmd in ("-v", "--version"):
        print(__version__)
        return 0
    fn = COMMANDS.get(cmd)
    if not fn:
        print(c_(f"未知命令：{cmd}", "red"))
        print(__doc__)
        return 2
    try:
        return fn(argv[1:]) or 0
    except VivoError as e:
        print(c_(f"出错：{e}", "red"))
        return 1
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
