# 开发手册 · DeviceMap

面向要改这个项目的人（包括三个月后的我自己）。
协议细节、数据结构、坐标系、调试方法、扩展点，都写在这。

---

## 1. 项目定位

把 vivo / OPPO 两家「查找设备」网页服务的能力，做成一个能在地图上同时看到
**本机位置**和**账号下其它设备位置**的工具，并算出实时距离与方位。

两套实现共用同一份前端：

```
app/      Android 原生壳（WebView + 本地 HTTP 服务）
python/   纯 Python 实现（CLI + 本地 HTTP 服务 + PWA）
```

前端资源只有一份真源：`python/web/`。`app/build.sh` 在构建时把它复制进 `app/assets/`。
**改界面只改 `python/web/`，别直接改 `app/assets/`**，否则下次构建会被覆盖。

---

## 2. 整体架构

### 2.1 Android 端

```
MainActivity (WebView)
   │  加载 http://127.0.0.1:8787   ← 不是 file://，为了同源请求和 Cookie
   ▼
LocalServer  (127.0.0.1:8787 上的迷你 HTTP 服务)
   │  /api/*  业务接口
   │  /       静态资源（从 APK assets 读）
   ▼
VivoApi / OppoApi  ──HTTPS──▶  webcloud.vivo.com.cn
   │                          find.heytap.com
   ▼
Store (SharedPreferences)  账号 Cookie、我的位置、偏移量
```

为什么用本地 HTTP 服务而不是 `file://`：

- `file://` 下 WebView 的 `fetch` 受 CORS 限制，不能带自定义头
- 本地服务的端口是固定的，前端可以无脑请求 `/api/state`
- 静态资源从 APK assets 流式读出，不占额外空间

### 2.2 Python 端

```
cli.py  ── 命令行入口，子命令 once/watch/here/where/login/doctor/json/serve
server.py ── 同样跑在 8787 的本地服务，前端与 Android 端完全相同
vivoapi.py / oppoapi.py ── 两家接口客户端
vivosession.py ── Cookie 抓取与持久化（从浏览器 / 手动粘贴）
mylocation.py ── 本机定位（manual / page / adb / ip 四种来源，按精度排优先级）
```

---

## 3. 文件职责

### Android (`app/src/com/zjkl/devicemap/`)

| 文件 | 行数 | 职责 |
|---|---:|---|
| `MainActivity.java` | 729 | WebView 宿主、JS 桥接、原生悬浮按钮、全屏与安全区 |
| `LocalServer.java` | 637 | 本地 HTTP 服务，全部 `/api/*` 路由，设备快照合并 |
| `VivoApi.java` | 318 | vivo 接口，Cookie + csrftoken 鉴权 |
| `NativeLocation.java` | 272 | `LocationManager` 封装，`request()` / `watch()` |
| `Store.java` | 263 | SharedPreferences 存储：多账号、我的位置、偏移量、OPPO 凭证 |
| `OppoApi.java` | 237 | OPPO 接口，RSA+AES 混合加密 |
| `Geo.java` | 87 | 距离（haversine）、方位角、罗盘方位、格式化 |
| `CoordConv.java` | 83 | WGS-84 / GCJ-02 / BD-09 互转 |
| `Seed.java` | 73 | 首次启动从 assets 导入预置账号（可选） |
| `CoordPref.java` | 66 | 按机型判断 GPS 是否需要坐标转换 |
| `CookieUtil.java` | 55 | `document.cookie` 字符串解析成结构化 Cookie 数组 |

### Python (`python/`)

| 文件 | 行数 | 职责 |
|---|---:|---|
| `server.py` | 364 | 与 Android 端等价的本地 HTTP 服务 |
| `vivosession.py` | 322 | Cookie 抓取（浏览器 DB / 手动）、有效期管理 |
| `cli.py` | 320 | 命令行，8 个子命令 |
| `mylocation.py` | 243 | 本机定位，四来源 + 诊断 |
| `oppoapi.py` | 237 | OPPO 接口与加解密 |
| `vivoapi.py` | 163 | vivo 接口 |
| `geo.py` | 122 | 距离方位计算 |
| `pageloc.py` | 95 | 从浏览器页面 / 剪贴板提取坐标 |
| `coordconv.py` | 83 | 坐标换算 |

---

## 4. 接口协议

### 4.1 vivo

前端来源：`find.vivo.com.cn` H5 页面，抓包确认。

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/queryaccount` | 账号资料（昵称、脱敏手机号、头像） |
| POST | `/findphone/v3/devices` | 设备列表 |
| POST | `/findphone/devicestatus` | 单设备实时状态（位置、电量） |
| POST | `/findphone/locationHistory` | 历史轨迹 |
| POST | `/findphone/commands` | 下发指令（响铃等） |

- Host: `webcloud.vivo.com.cn`
- Origin/Referer: `https://find.vivo.com.cn`

**鉴权**

```
Cookie: vivo_account_cookie_iqoo_authtoken=...; JSESSIONID=...; ...
x-yun-csrftoken: <取 Cookie 里的 vivo_yun_csrftoken 值>
```

注意请求头名是 `x-yun-csrftoken`（yun 不是 vivo），容易写错。

**设备列表请求体**

```json
{"round": "0"}
```

**单设备状态请求体**

```json
{
  "version": "13.0.1.0",
  "model": "vivo Y35+",
  "imei": "86...",
  "round": "0",
  "source": "devicepage",
  "emmcId": "..."
}
```

`version` / `imei` / `emmcId` 全部来自列表返回，不要自己编，服务端会校验。

**响应关键字段**

```json
{
  "deviceVO": {
    "online": true,
    "location": {
      "latitude": "26.46...",
      "longitude": "114.75...",
      "radius": 30,
      "locationDesc": "江西省吉安市...",
      "time": 1796...
    },
    "battery": 76
  },
  "batteryInfo": {...},
  "serverTime": 1796...
}
```

⚠️ 经纬度是**字符串**，且是 **BD-09**。必须 `float()` 后转 GCJ-02。

### 4.2 OPPO / HeyTap

基址 `https://find.heytap.com/console/web/`

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/v1/login` | 登录 |
| POST | `/v1/logout` | 登出 |
| POST | `/v1/getUserBaseInfo` | 账号资料 |
| POST | `/v2/existUserDevices` | 设备是否存在 |
| POST | `/v4/getUserDevices` | 设备列表（当前用这个） |
| POST | `/v2/getSingleUserDevice` | 单设备 |
| POST | `/v2/listHistoryLocation` | 历史轨迹 |
| POST | `/v1/postNotification` | 响铃 |

**加密（从前端 JS 逆向）**

```
1. 随机 16 字节 AES key、16 字节 iv（各自 base64）
2. AES-CBC + PKCS7 加密明文 JSON → base64
3. RSA(PKCS1v15, 公钥) 分别加密 key 和 iv → base64
4. 三段用 "." 拼：  b64(RSA(key)) . b64(RSA(iv)) . b64(AES(text))
```

公钥是前端硬编码的客户端公开信息，写在 `oppoapi.py` 的 `_RSA_PUB`。

**注意：响应也是加密的**，要用同一组 key/iv 解密。顺序是**先取 key/iv 再解 body**，
早期实现漏了这步，报 `{"code":233,"errmsg":"非加密信息流，无法解密"}`。

**鉴权头**

```
Cookie: OCLOUD_ACCESS_TOKEN=...; ...
TOKENKEY: <登录返回的 tokenKey>
Origin:  https://cloud.heytap.com
Referer: https://cloud.heytap.com/pagemodule.html
```

**单会话限制**：OPPO 是单点登录。在别处（比如浏览器）打开 OPPO 云服务会
把 App 里的 token 顶掉，表现为 `code:8010 "Logout by new Token"` 或 `code:8002`。
只能重新登录。这不是 bug。

**设备字段**

```json
{
  "deviceId": "...",
  "deviceName": "OPPO K9 Pro 5G",
  "onlineStatus": 1,
  "coordinate": "26.46...,114.75...",   // 字符串，"lat,lon"
  "poi": "江西省吉安市...",
  "poiTime": "2026-12-13 11:20:00",
  "phoneNumber1": "...",
  "phoneNumber2": "..."
}
```

`onlineStatus` 是数字（1 在线），`coordinate` 是逗号分隔字符串，同样 **BD-09**。

---

## 5. 坐标系（最容易出错的地方）

三种坐标系并存：

| 坐标系 | 谁在用 |
|---|---|
| **WGS-84** | 标准 GPS 原始输出 |
| **GCJ-02** | 高德、腾讯地图（中国境内法定偏移） |
| **BD-09** | 百度地图 |

数据流：

```
云端返回（BD-09）──bd09_to_gcj──▶ GCJ-02 ──▶ 高德瓦片 ✅
本机 GPS（WGS-84 或已偏移）──?──▶ GCJ-02 ──▶ 高德瓦片
```

**云端数据必须转**，因为 vivo 和 OPPO 都返回 BD-09。这一条无例外。

**本机 GPS 不能盲目转**。国产 ROM（小米、vivo、OPPO、realme、一加）的
`LocationManager` 往往已经返回 GCJ-02，再转一次就会偏出去 600 米左右。

`CoordPref` 的策略：

```java
默认 false（不转）：xiaomi / redmi / oppo / vivo / realme / oneplus
默认 true （要转）：其它，包括 Huawei / Honor
```

判断结果会持久化，用户可在界面「校准」里手动改。改完立即生效并记住。

参考量级：BD-09 ↔ GCJ-02 在华东约 500–900 米，GCJ-02 ↔ WGS-84 约 50–700 米。
如果你看到偏移正好是这个量级，先怀疑坐标系；如果是几十米，怀疑 GPS 精度。

---

## 6. 本地 HTTP 接口

Android 端与 Python 端接口保持一致。

### 读接口

| 路径 | 说明 |
|---|---|
| `GET /api/ping` | 存活探测 |
| `GET /api/state[?force=1]` | 完整快照：我的位置 + 全部设备（带距离/方位） |
| `GET /api/accounts` | 账号列表（id、name、age_h、has_auth、current） |
| `GET /api/account` | 当前账号资料 + 设备数 |
| `GET /api/history?...` | 历史轨迹 |
| `GET /api/diagnose` | 各数据源可用性诊断 |

### 写接口

| 路径 | 说明 |
|---|---|
| `POST /api/here` | 保存我的位置 `{lat, lon, accuracy, source}` |
| `POST /api/offset` | 位置微调 `{north, east}`（米） |
| `POST /api/clear-here` | 清除我的位置 |
| `POST /api/locate-save` | 保存定位结果 |
| `POST /api/account/switch` | 切换账号 `{id}` |
| `POST /api/account/delete` | 删除账号 `{id}` |
| `POST /api/account/rename` | 重命名 `{id, name}` |
| `POST /api/account/import` | 导入账号 |
| `POST /api/account/export` | 导出账号 |
| `POST /api/oppo/login` | 保存 OPPO 凭证 `{cookies, tokenkey}` |
| `POST /api/oppo/clear` | 清除 OPPO 凭证 |

### `/api/state` 返回结构

```json
{
  "ok": true,
  "data": {
    "me": {"lat": 26.46, "lon": 114.75, "accuracy": 15, "source": "gps"},
    "devices": [
      {
        "platform": "vivo",
        "name": "vivo Y35+",
        "online": true,
        "lat": 26.463,
        "lon": 114.751,
        "distance": 28.4,
        "bearing": 41.2,
        "direction": "东北",
        "battery": 76,
        "sim1": "...",
        "address": "江西省吉安市万安县..."
      }
    ],
    "has_oppo": true,
    "vivo_error": null,
    "oppo_error": "OPPO 接口错误 8002"
  }
}
```

`snapshot()` 的合并逻辑在 `LocalServer.java`：
先取 vivo 设备，逐个查 `status()` 再算距离；然后（如果 `hasOppo()`）合并 OPPO 设备。
**两家的错误互相独立**，一家挂了另一家照常返回，错误写在 `vivo_error` / `oppo_error` 里。
前端要读这两个字段，别假设 `devices` 一定完整。

---

## 7. WebView JS 桥

`MainActivity` 注册了 7 个桥：

| 桥名 | 方法 | 说明 |
|---|---|---|
| `NativeLoc` | `get()` / `status()` | 请求定位，结果通过 `window.__onLiveLocation` 回调 |
| `AppBuild` | `version()` / `buildTime()` / `platform()` | 版本信息，界面上显示 `v2.x.x` 标签 |
| `AppLogin` | `submit(cookieString, name)` | 登录完成后交回 Cookie |
| `AppUi` | `themeLight(bool)` | 通知原生层切换状态栏图标颜色 |
| `AppCookie` | `all()` / `vivo()` / `oppo()` | 读取已保存的 Cookie |
| `AppNav` | `open(url)` / `home()` | 导航控制 |
| `AppCoord` | `needsConvert()` / `setNeedsConvert(v)` / `calibrated()` / `brand()` | 坐标系校准 |

异步结果通过 `evaluateJavascript` 注入全局函数回传，例如：

```js
window.__onLiveLocation = function (json) {
  var r = JSON.parse(json);
  if (!r.ok) { /* r.reason */ return; }
  // r.lat, r.lon, r.accuracy, r.provider
};
```

`NativeLoc.get()` 是**异步**的，不要写成同步取值。

---

## 8. 构建

### 8.1 Android

```sh
cd app
sh build.sh <版本号> <版本代码>
# 例：sh build.sh 3.2.0 35
```

工具链要求（不需要 Gradle）：

| 工具 | 用途 |
|---|---|
| `aapt2` | 编译资源、链接清单 |
| `javac` | 编译 Java，`-source 8 -target 8` |
| `dx` 或 `d8` | Java 字节码转 dex |
| `zipalign` | 4 字节对齐 |
| `apksigner` | 签名 |

`build.sh` 自动做的事：

1. 版本号写进 `AndroidManifest.xml` 和 `MainActivity.java` 的 `BuildInfo`
2. 从 `../python/web/` 同步前端资源到 `assets/`
3. 可选：`../secrets/` 下有种子文件就复制进 assets
4. 编译、打包、签名
5. 缺 `debug.keystore` 时用 `keytool` 自动生成
6. 产物输出到 `$OUTDIR`（默认当前目录）

SDK 定位顺序：`ANDROID_SDK_ROOT` → `ANDROID_HOME` → `/usr/lib/android-sdk` → `~/Android/Sdk`。
build-tools 取目录里**版本号最大**的那个；`dx` 找不到就回退 `d8 --min-api 26`。

> build-tools 34 起 `dx` 已被移除。CI 固定在 `30.0.3`（最后一个带 dx 的版本），
> 与本地验证过的路径一致。

### 8.2 改版本号

```sh
sh build.sh 3.2.0 35
```

界面上的 `v3.2.0` 标签来自 `AppBuild.version()`，读的是编译时写进去的值。
如果版本号没变，检查 `build.sh` 里的 `sed` 是否还能匹配到源码（改过代码格式的话会失效）。

### 8.3 签名

默认用自动生成的 `debug.keystore`（密码 `android`，别名 `devicemap`）。
正式发布请换成自己的 keystore，并**不要提交到仓库**（`.gitignore` 已排除 `*.keystore`）。

### 8.4 CI

`.github/workflows/build.yml`

- push / PR → 补丁位自动 +1，APK 存 artifact 30 天
- 打 tag `v*` → 按 tag 版本构建，自动建 Release 并附 APK
- 手动触发 → 可指定版本号和 code

⚠️ 不要用 `android-actions/setup-android@v3`：它内部去装 `tools` 包，
Google 已从 SDK repo 下架，会报 `Failed to find package 'tools'` 然后失败。
现在直接用 runner 预装 SDK，找不到才下载 commandline-tools。

CI 有一道强制检查：APK 内出现 `assets/seed_*` 就让构建失败。

---

## 9. 前端

`python/web/` 下：`index.html` + `app.js`(~50KB) + `app.css` + 本地打包的 Leaflet。

### 关键约定

- 底图只有高德可用。OSM / Nominatim / Google / 腾讯 / 天地图在这个网络下都不通，
  所以 4 种底图是高德的 4 种样式

| 键 | 瓦片 | 实现 |
|---|---|---|
| `street` | `webrd0{s}...appmaptile?lang=zh_cn&size=1&scale=1&style=8` | 原图 |
| `satellite` | `webst0{s}...appmaptile?style=6` + `style=8` 注记层 | 原图 + 叠标注 |
| `dark` | 同 `street` 的 `wprd0{s}...style=7` | **CSS 滤镜** `invert(1) hue-rotate(180deg)` |
| `gray` | 同 `street` 的 `wprd0{s}...style=7` | **CSS 滤镜** `grayscale(1)` |

⚠️ 高德没有单独的暗色/灰度瓦片服务，`wprd0` 的 `style=7` 就是普通彩色图。
暗色和灰度靠 `data-layer` 属性 + `.leaflet-tile-pane` 的 CSS `filter` 调出来，
写法见 `app.css` 的「暗色 / 灰度底图」段。**别指望换 style 参数得到暗色图**，
试过所有 style 值，返回都是同一张彩色图。

- 主题通过 CSS 变量切换，`document.documentElement.dataset.theme = 'light'|'dark'`，
  Java 侧同步调 `AppUi.themeLight()`
- 安全区：Java 注入 `--safe-t` / `--safe-b`，CSS 必须写
  `calc(var(--safe-t, 24px) + 10px)` 这种带兜底的形式。
  **不要直接用 `env(safe-area-inset-top)`**，WebView 里它是 0，会导致标题栏被状态栏盖住
- 拖拽：`initSheetDrag()` 处理底部面板上滑，手势区域要避开可滚动子元素

### 自动定位

`maybeAutoLocate()` 最多重试 `AUTO_LOCATE_MAX = 4` 次，带退避。
某些 ROM 首次会拒绝定位，重试是必要的。失败后要给出明确提示，不要静默。

---

## 10. 调试

### 看接口原始返回

```sh
cd python
python3 cli.py json        # 打印完整快照 JSON
python3 cli.py doctor      # 各数据源诊断
```

### Android 端

```sh
adb logcat -s DeviceMap LocalServer
adb shell am start -n com.zjkl.devicemap/.MainActivity
```

WebView 调试：`MainActivity` 里已 `setWebContentsDebuggingEnabled(true)`，
Chrome 打开 `chrome://inspect` 可以直接调试前端。

### 定位问题时先分清这几层

```
地图上的点位置不对
├── 是"我"的点不对     → 本机定位有问题（NativeLoc / 权限 / 坐标系）
├── 是设备的点不对     → 云端数据或坐标换算（bd09_to_gcj）
├── 两个点都偏同一方向 → 底图或整体偏移（offset）
└── 距离数字不对但点对 → 距离计算（Geo.distance）
```

### 常见错误码

| 现象 | 原因 |
|---|---|
| `OPPO 接口错误 8002` | token 过期 |
| `code:8010 "Logout by new Token"` | 别处登录把 token 顶掉了 |
| `code:233 "非加密信息流"` | 请求没加密，或漏了解密响应 |
| vivo 返回 401 / 空设备 | Cookie 过期（约 14 天） |
| 距离偏差 600 m 左右 | 坐标系没转或转重了 |

---

## 11. 安全与隐私约定

**绝对不能进仓库的东西**（`.gitignore` 已覆盖，但提交前自己再看一眼）：

- `seed_account.json` / `seed_oppo.json` / `acc_seed.json` / `oppo_seed.json`
- 任何 keystore
- 抓包得到的 Cookie

真实账号只能放在 `app/assets/seed_*.json`（本地，不入库）或 `secrets/` 目录。

历史教训：v2.3.0 – v3.1.0 的 17 个构建包内嵌了真实登录 Cookie 并被打进 APK。
现在归档版本已剥离种子重新签名，CI 也加了强制检查。

Cookie 有效期约 14 天，过期后接口报错。App 里重新登录即可，
不要把 Cookie 写进代码或文档。

---

## 12. 扩展点

### 加第三家云服务（比如小米）

1. 新建 `XiaomiApi.java` / `xiaomiapi.py`，按第 4 节的模式实现
   `devices()` 和 `status()`，**输出统一结构**（见下）
2. `LocalServer.snapshot()` 里在 OPPO 合并块后面再加一段，错误写进
   `xiaomi_error`，别让一家失败影响其它家
3. 前端 `renderDeviceList()` 里按 `platform` 字段加图标/颜色
4. 登录入口在 `openPlatformLogin()` 加一个分支，`AppLogin.submit()` 复用

统一设备结构：

```json
{
  "platform": "vivo|oppo|xiaomi",
  "name": "设备名",
  "online": true,
  "lat": 26.46, "lon": 114.75,
  "distance": 28.4, "bearing": 41.2, "direction": "东北",
  "battery": 76,
  "sim1": "...", "sim2": "...",
  "address": "...",
  "raw": {}
}
```

坐标进来后**先转成 GCJ-02 再往外传**，不要把这个责任推给前端。

### 换地图

改 `app.js` 里的 `LAYER_ORDER` 和瓦片 URL 配置。当前 4 种都是高德。
换别家要注意：瓦片必须是 GCJ-02，否则整图偏移。

---

## 13. 已知问题

- 部分华为/Honor 机型完全禁用浏览器 geolocation（Chromium err 2），
  只能靠原生 `LocationManager`，所以 App 端有独立定位桥
- 国产 ROM 坐标系不统一，靠 `CoordPref` 白名单 + 手动校准兜底，
  新机型可能需要补进白名单
- 逆地理编码（地址文字）需要各家的 API key，目前地址直接取云端返回的 `locationDesc` / `poi`
- vivo 的 Cookie 抓取依赖浏览器数据库，Python 端在非桌面环境可能要手动粘贴
