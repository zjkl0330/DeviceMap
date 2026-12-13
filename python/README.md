# 设备地图 · vivo 查找定位

一个在地图上**同时显示我和 vivo 设备坐标**的 App，带实时距离与方位。

```
http://192.168.10.169:8787      ← 手机浏览器直接打开
```

## 两种打开方式

**A. 装成 App（推荐）**

`DeviceMap.apk` 已打好包，在手机文件管理器里点开安装即可：

```
/sdcard/Download/DSH-Go/DeviceMap.apk
```

装好后桌面出现「设备地图」图标，点开就是全屏地图，没有地址栏。

**B. 网页版**

```sh
sh /root/workspace/vivo_distance/start.sh
```

启动后输出本机与局域网地址。手机浏览器打开 →「添加到主屏幕」，就变成一个独立 App
（全屏、独立图标、无地址栏，已带 PWA 清单和 Service Worker）。

也可以在对话里点插件胶囊 **查看设备距离 → 打开地图** 拿地址。

## 亮色 / 暗色 / 卫星

右上角两个按钮：

- **🌙 / ☀️** 主题：点一下在「跟随系统 → 亮色 → 暗色」之间循环，选择会记住
- **🛰** 卫星：在标准地图和卫星影像之间切换，会记住

也可以在 **⋯ → 设置与诊断 → 外观** 里直接选。

亮色模式是整套重新配色的（背景 `#f4f6f9`、文字 `#1b2430`），不是简单反色；
文字对比度 14.46、次要文字 4.64，都过 WCAG。卫星图会自动叠一层透明路网标注，
路名看得见；图上的标签也换成深底白字，不会被卫星影像吃掉。

## 界面

- **地图**：高德瓦片，蓝色 📍 是我，粉色 📱 是设备，两点之间虚线连接
- **底部卡片**：大号距离数字 + 方位箭头 + 设备最后定位时间
- **气泡**：设备当前在「城央一品，江西省赣州市章贡区水南街道长冈路」
- **按钮**：居中、我在这、跟随
- **⋯ 诊断**：四个位置来源的实时状态 + 登录态剩余时间

点标记看详情（坐标、精度、地址、距离、方位）；点「我在这」可换位置。

## 账号与换设备

点右上角 👤 打开账号面板：

- **切换账号**：点「切换」，立刻换成那个账号下的设备
- **添加账号**：App 内打开 vivo 官方登录页，登录完自动保存
- **从 Edge 导入**：把 Edge 里已登录的会话搬进来
- **删除**：清掉该账号的登录信息

每个账号的 Cookie 单独存一份（`~/.vivo_distance/accounts/<openid>.json`，
权限 600），互不干扰。换账号就是换设备列表。

同一账号下有多个设备时，地图上会同时显示所有设备，底部卡片按第一台算距离。

## 设我的位置（关键）

距离准不准全看这一头。三种方式，任选：

1. **手机定位**：弹层里「📍 用这台手机的定位」——部分机型可用
2. **地图链接**：在高德/百度/Google 长按你的位置 → 分享 → 复制链接，粘贴进来
3. **直接填坐标**：`25.8330,114.9280`

支持高德 `position=lng,lat`、`lng=&lat=`、百度 `location=lat,lng`、
Google `?q=` / `@lat,lng`、Apple `?ll=`、「经度…纬度…」以及裸坐标。

## 这台华为手机的限制（实测）

`dumpsys location` 能读到新鲜定位，但经纬度被打码成 `26******,115******`；
浏览器 `getCurrentPosition` 被 Chromium 直接拒绝（错误码 2 `Cannot generate
approximate location`），请求根本没到系统。授权限、关随机偏移、注入 mock
provider 均无效。所以换一次位置请用**地图链接**或**手机定位**按钮。

界面会诚实标注：来源是 IP 时提示「只能看大概」，不会假装精确。

## 命令

```sh
python3 -m vivo_distance          # 终端查一次
python3 -m vivo_distance watch    # 每 60 秒刷新
python3 -m vivo_distance here <链接>
python3 -m vivo_distance where
python3 -m vivo_distance doctor
python3 -m vivo_distance serve 8787
python3 -m vivo_distance login
```

## 结构

```
vivo_distance/
  server.py      HTTP + API + 静态资源
  vivoapi.py     vivo 接口（v3/devices、devicestatus）
  vivosession.py 登录态（从 Edge 抓 Cookie，缓存 14 天）
  mylocation.py  我的位置：manual / page / adb / ip
  pageloc.py     页面定位与地图中心
  coordconv.py   WGS-84 ↔ GCJ-02
  geo.py         距离、方位、坐标解析
  web/           前端（index.html / app.js / app.css / vendor / icons / sw.js）
  start.sh       启动脚本
```

## 说明

- 设备坐标由 vivo 服务端回传，精度看「±N 米」（常见 45–80 m），不是实时 GPS。
- 离线设备显示最后上报位置，注意看时间。
- 只读取你自己账号下的设备。
