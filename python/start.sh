#!/bin/sh
# 启动 vivo 设备地图 App
cd /root/workspace || exit 1
PORT="${1:-8787}"

pkill -f "vivo_distance serve" 2>/dev/null
sleep 1

setsid python3 -m vivo_distance serve "$PORT" > /tmp/vivo-map.log 2>&1 < /dev/null &
sleep 3

IP=$(hostname -I 2>/dev/null | awk '{print $1}')
echo "设备地图已启动"
echo "  本机     http://127.0.0.1:$PORT"
[ -n "$IP" ] && echo "  局域网   http://$IP:$PORT"
echo "  把上面地址在手机浏览器打开，或添加到主屏幕当成 App"
echo "  日志     /tmp/vivo-map.log"
