# AeroLoc

<p align="center">
<b>基于 libxposed API 102 的系统级虚拟定位模块</b><br/>
零注入目标应用 · 不修改SELinux · COUI 原生界面
</p>

<p align="center">
<img src="https://img.shields.io/badge/Android-12%20--%2017%20(API%2031--37)-3DDC84?logo=android&logoColor=white" alt="Android"/>
<img src="https://img.shields.io/badge/libxposed-API%20102-007AFF" alt="libxposed API 102"/>
<img src="https://img.shields.io/badge/SELinux-Enforcing-007AFF" alt="SELinux Enforcing"/>
<img src="https://img.shields.io/badge/Kotlin-2.4.20-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin"/>
<img src="https://img.shields.io/badge/UI-COUI--Kit%2017-007AFF" alt="COUI-Kit"/>
</p>

**AeroLoc** 是一款专为现代 **libxposed API 102** 打造的 Android 框架层虚拟定位模块。与传统直接向目标 App 注入代码的方案不同，AeroLoc 仅在 `system_server` 与 `com.android.phone` 中完成定位拦截与反纠偏，**不向任何第三方目标应用注入代码**，在不宽容SEliunx的同时，支持按应用分流、独立坐标覆盖、悬浮摇杆、轨迹模拟并支持热重载。最重要的是承诺免费，无任何付费选项😋😋
我们可能会删库跑路，但是绝对不会变质😋
高德 / 腾讯 / 百度地点搜索支持在「引擎」页填写自己的 WebService Key，OSM 底图继续使用 OpenStreetMap Nominatim 搜索。
## 核心特性

* **零注入第三方应用（Framework-Only）**

  * 仅挂载于 `system`（系统框架 `system_server`）与 `com.android.phone`（电话服务），不在 LSPosed 中勾选目标 App，规避应用内 Xposed 检测。

  * 基于 `CallerIdentity` 与 `Binder.getCallingUid()` 在系统服务侧实现精细的 **Per-App 分应用伪装** 与 **单应用独立坐标覆盖**。

* **全链路系统级定位拦截**

  * 覆盖 `LocationProviderManager` / `LocationManagerService` 的 `getLastLocation`、`getCurrentLocation`、`onReportLocation`、`acceptLocationChange` 以及最终出站总闸 `LocationTransport.deliverOnLocationChanged`。

  * 主动调用 libxposed API 102 `deoptimize()` 防止 Android 15–17 ART 内联跳过 Hook。

  * 内置 `FixPusher` 主动推帧机制，支持注册后首帧秒推与持续 1 Hz 补偿推送，解决室内无真实 GPS 信号或原地静止被系统过滤器丢弃的问题。

* **多维度反纠偏与融合定位穿透**

  * **基站反纠偏**：拦截 `PhoneInterfaceManager`（`getAllCellInfo` / `getCellLocation` / `requestCellInfoUpdate`）与 `TelephonyRegistry` 位置权限校验。

  * **Wi-Fi 防定位**：动态追踪 Android 11+ APEX 独立 ClassLoader 下的 `WifiServiceImpl`，拦截 `getScanResults` 并抹除 `getConnectionInfo` 中的真实 BSSID/SSID。

  * **GNSS 原始数据过滤**：过滤目标应用的 `GnssNmeaProvider`、`GnssStatusProvider`、`GnssMeasurementsProvider` 回调，避免真实星历与伪造坐标冲突。

  * **融合定位穿透（GMS / 系统 NLP）**：可选同步伪装 GMS 与 OEM 系统网络定位服务（如 `com.google.android.gms`、`com.oplus.location`、`com.amap.android.location` 等），在不 Hook 目标应用的前提下阻断融合定位旁路。

* **实时移动模拟与自由选点**

  * **免费交互式地图**：内置 Leaflet 离线网格兜底、1:1 地图与下拉图源切换（高德 GCJ-02 / 腾讯 GCJ-02 / 百度 BD-09 / OpenStreetMap）、WGS-84 与 GCJ-02 / BD-09 自动纠偏转换；搜索支持高德、腾讯、百度 WebService（需在「引擎」页填写自定义 Key，缺省回退已配置搜索源）及 Nominatim（客户端自动限速 ≤1 req/s）。

  * **悬浮摇杆**：支持透明度与尺寸调节、折叠胶囊态，实时调节移动方向、速度与朝向。

  * **轨迹模拟**：支持多航点规划、步行/跑步/骑行/驾车速度预设，以及单次、循环、往返三种模式，与摇杆共享移动仲裁器避免并发写冲突。

* **SELinux Enforcing 安全与 API 102 原子热重载**

  * 依托 `libxposed` `RemotePreferences` 以单键原子 JSON 快照（`config_snapshot_v1` / `live_packet_v1`）与单调递增 `revision` 同步配置，不修改全局文件权限，不关闭 SELinux。

  * 完整实现 `onHotReloading` / `onHotReloaded`、`getRunningTargets()` 与 `HookHandle.replaceHook()`，更新模块或调整引擎后可一键热重载，自动重建存量定位注册表。

## 环境要求

* **系统版本**：Android 12 – Android 17（`minSdk 31`, `targetSdk 37`）

* **框架要求**：支持 **libxposed API 102** 的现代 Xposed 框架（如支持 API 102 的 LSPosed / Vector 等）

* **SELinux**：保持默认 `Enforcing` 即可

## 安装与使用

1. 下载并安装最新 Release APK。

2. 打开 Xposed 管理器，启用 **AeroLoc**。

3. **配置作用域（非常重要）**：

   * ✅ 勾选 **系统框架 (`system`)** —— 必选（注意：libxposed API 101/102 中 `system_server` 对应 `system`，而非 `android`）

   * ✅ 勾选 **电话服务 (`com.android.phone`)** —— 推荐（用于基站反纠偏）

   * ❌ **不要勾选**任何第三方目标应用

4. 首次启用后**重启设备**（后续升级支持在「引擎」页一键热重载，无需重启）。

5. 打开 AeroLoc：

   * 在 **定位** 页点选或输入目标坐标并开启总开关；

   * 在 **应用** 页勾选需要伪装的目标应用（可点击设置独立坐标）；

   * 在 **轨迹** 页规划路线，在 **引擎** 页查看实时进程状态、执行热重载、开关基站 / Wi-Fi / GNSS / 融合定位穿透等系统级反纠偏开关，并设置默认搜索源与高德 / 腾讯 / 百度地图 Key（Key 仅保存在本机）。

## 架构说明与已知限制

* **共享 UID / 批量融合请求**：在零注入第三方应用的前提下，`system_server` 侧以 `CallerIdentity` 与 `PackageManager.getPackagesForUid(uid)` 识别调用方。若多个应用共享同一 `sharedUserId` 且未携带明确 `callingPackage`，或 GMS 将多个客户端合并为同一批量定位请求，系统框架侧无法在不 Hook 客户端进程的情况下逐一拆分。

* **基站反纠偏副作用**：开启「基站反纠偏」时，目标应用依赖位置权限的 `TelephonyCallback` 基站/服务状态回调会被一并抑制。

* **`system_server` 软重启自动熔断保护**：自 `v1.0.3` 起，若模块在系统开机 90 秒后于新启动的 `system_server` 进程中加载（疑似 `system_server` 崩溃触发了软重启），AeroLoc 会自动触发保险丝将定位注入临时挂起，防止陷入无限软重启循环；在 AeroLoc App 内切换一次总开关、修改任意配置或执行一次热重载即可自动解除并恢复。

* **Vector 框架版本建议**：若使用 Vector（`libxposed` API 102），建议升级至 `canary-3120+`（包含上游 LSPlant `#1111` 修复及 Android 17 兼容修复）。对于 `< 3120` 的旧版 Vector，AeroLoc 会自动跳过 `deoptimize()` 并内置冷启动延迟自愈挂载以保障稳定性。

## 从源码构建

项目内置 Gradle Wrapper，仓库中不包含任何签名密钥。

### 调试版与单元测试

```
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

### 正式版签名构建

通过环境变量传入签名信息（推荐用于本地与 CI）：

```
export AEROLOC_KEYSTORE_PATH=/path/to/release.jks
export AEROLOC_KEYSTORE_PASSWORD='your-store-password'
export AEROLOC_KEY_ALIAS='your-key-alias'
export AEROLOC_KEY_PASSWORD='your-key-password'

./gradlew :app:assembleRelease
```

或在项目根目录创建本地 `keystore.properties`（已被 `.gitignore` 忽略）：

```
storeFile=/path/to/release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

### GitHub Actions

* **Build: Debug**（`.github/workflows/build-debug.yml`）：push / PR / 手动触发，运行单元测试并构建 Debug APK 上传为 Artifact。

* **Build: Release**（`.github/workflows/build-release.yml`）：推送 `v*` tag 或手动触发，使用仓库 Secrets `KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD` 签名构建 Release APK；tag 触发时自动创建 GitHub Release 并附加 APK。

## 权限说明

* `QUERY_ALL_PACKAGES`：仅在本地「应用」页列出已安装应用以便选择目标包名与独立坐标，不会上传任何应用列表或位置数据。

* `SYSTEM_ALERT_WINDOW` / `FOREGROUND_SERVICE_SPECIAL_USE` / `POST_NOTIFICATIONS`：仅在手动开启悬浮摇杆时使用。

* `INTERNET` / `ACCESS_NETWORK_STATE`：仅用于地图选点器加载高德 / 腾讯 / 百度 / OpenStreetMap 瓦片及高德 / 腾讯 / 百度 / Nominatim 地点搜索。

* `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`：仅在手动点击地图下方「真实位置」按钮时单次读取本机真实位置，不上传、不持续追踪。

## 致谢与合规声明

* [libxposed/api](https://github.com/libxposed/api) & [libxposed/service](https://github.com/libxposed/service) — 现代 Xposed API 102 与热重载基础设施

* [COUI-Kit](https://github.com/ItosEO/COUI-Kit) — 原生 ColorOS 风格 Compose 组件库

* [Leaflet](https://leafletjs.com/) / OpenStreetMap / 高德地图瓦片 / 腾讯地图瓦片 / 百度地图瓦片 / Nominatim / 高德、腾讯与百度 WebService 搜索

> **免责声明**：本项目仅供学习研究 Android 系统定位架构、LSPosed/libxposed API 102 开发与地理信息应用测试使用，请遵守当地法律法规及服务条款，切勿用于任何违规用途。
