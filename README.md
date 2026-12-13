# 设备地图 · DeviceMap

在一张地图上同时显示**我这台手机**和**云服务里的其它设备**（vivo 查找设备 / OPPO 云服务查找设备）的位置，实时算距离与方位。

支持 vivo（find.vivo.com.cn）和 OPPO / HeyTap（find.heytap.com）两家云服务的会话复用，
不依赖浏览器插件，装好 APK 之后登录一次即可长期使用。

## 文档

- [开发手册](docs/DEVELOPMENT.md) — 架构、接口协议、坐标系、调试、扩展点

## 目录

```
app/      Android 应用（手写 aapt2 + javac + dx 构建，不需要 Gradle）
python/   同功能的命令行 / 网页版（CLI + 本地 HTTP 服务 + PWA）
```

## 功能

- 地图上双标记：本机位置 + 云端设备位置，标出直线距离
- 多设备列表：设备名、在线状态、电量、SIM 卡 1/2、运营商网络
- 四种底图：街道 / 卫星 / 暗色 / 灰度（高德瓦片）
- 亮色 / 暗色主题切换，全屏无地址栏
- 坐标系自动换算：云端返回 BD-09，GPS 是 WGS-84，底图是 GCJ-02
- 每台设备的坐标系可单独校准（不同厂商 ROM 上报的坐标系不一致）
- 账号管理：多账号切换、导入导出、Cookie 粘贴登录
- 两家平台登录按钮分开，App 内完成，不需要外部浏览器

## Android 构建

需要 `aapt2`、`javac`(JDK 8 目标)、`dx`、`zipalign`、`apksigner`。

```sh
cd app
sh build.sh 3.1.0 33      # 版本号 版本代码
# 产物：DeviceMap.apk / DeviceMap-v3.1.0-<时间>.apk
```

未签名的构建请自带 keystore，仓库不包含任何签名文件。

## Python 版

```sh
cd python
python3 cli.py login      # 从浏览器抓取 vivo 登录态
python3 cli.py once       # 打印一次距离
python3 cli.py serve      # 启动本地网页版，默认 8787
```

## 登录态从哪来

两家的"查找设备"都是网页端接口，鉴权靠 Cookie：

| 平台 | 关键 Cookie | 额外请求头 |
|---|---|---|
| vivo | `vivo_account_cookie_iqoo_authtoken` | `x-yun-csrftoken` |
| OPPO | `OCLOUD_ACCESS_TOKEN` | `TOKENKEY` |

App 内的做法是在 WebView 里打开官方登录页，登录成功后读取 Cookie 存进本地，
之后所有请求都由 App 自己带 Cookie 发起，不再经过浏览器。

**仓库里不含任何真实账号、Cookie 或令牌。** 首次使用请在 App 里点「登录 vivo」/「登录 OPPO」
自己登录一次。代码也支持 `assets/seed_account.json` / `assets/seed_oppo.json`
作为首次启动的预置账号，这两个文件被 `.gitignore` 排除。

## 坐标系说明

| 来源 | 坐标系 | 处理 |
|---|---|---|
| 云端返回的设备位置 | BD-09（百度） | → GCJ-02 |
| 本机 GPS | 视机型而定 | 按 `CoordPref` 判断，默认多数国产 ROM 已偏移 |
| 高德瓦片 | GCJ-02 | 直接使用 |

如果显示有固定偏移，用界面里的「校准」把该设备切到另一种坐标系，或做几十米微调。

## 免责

本项目仅用于查看**自己账号下**的设备位置。请使用你自己的账号，不要用于他人设备。

## 自动构建（GitHub Actions）

`.github/workflows/build.yml` 会在每次 push 到 `main`、提 PR、或手动触发时构建 APK。

- **普通推送**：版本号自动递增补丁位（`3.1.0` → `3.1.1`），APK 作为 artifact 保留 30 天
- **打 tag**（如 `git tag v3.2.0 && git push origin v3.2.0`）：按 tag 版本号构建，并自动附加到对应的 Release
- **手动触发**：在 Actions 页面点 `Run workflow`，可指定版本号和版本代码

构建在 `build-tools;30.0.3` 上执行——这是最后一个自带 `dx` 的版本，与本地验证过的工具链一致。
`build.sh` 也会在只有 `d8`、没有 `dx` 的环境下自动回退。

CI 里有一道强制检查：如果 APK 内出现 `assets/seed_*` 文件，构建直接失败，防止账号误打包。

## 版本归档

历史版本（v1.4.0 – v3.1.0，共 25 个 APK）在 [archive 预发布](https://github.com/zjkl0330/DeviceMap/releases/tag/archive-v1-v3)。
其中 v2.3.0 及之后的包里原本内嵌了真实登录 Cookie，归档版本已剥离种子文件并重新签名。
