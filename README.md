# AeroLoc

<p align="center">
  <b>基于 libxposed API 102 的系统级虚拟定位模块</b><br/>
  零注入目标应用 · 原子热重载 · SELinux Enforcing 安全 · COUI 原生界面
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-12%20--%2017%20(API%2031--37)-3DDC84?logo=android&logoColor=white" alt="Android"/>
  <img src="https://img.shields.io/badge/libxposed-API%20102-007AFF" alt="libxposed API 102"/>
  <img src="https://img.shields.io/badge/SELinux-Enforcing-007AFF" alt="SELinux Enforcing"/>
  <img src="https://img.shields.io/badge/Kotlin-2.4.20-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin"/>
  <img src="https://img.shields.io/badge/UI-COUI--Kit%2017-007AFF" alt="COUI-Kit"/>
</p>

**AeroLoc** 是一款专为现代 **libxposed API 102** 打造的 Android 框架层虚拟定位模块。完全免费且开源，与传统直接向目标 App 注入代码的方案不同，AeroLoc 仅在 `system_server` 与 `com.android.phone` 中完成定位拦截与反纠偏，**不对目标应用进行Hook，保证应用安全性**，在保持 `SELinux Enforcing` 的同时支持按应用分流、独立坐标覆盖、悬浮摇杆、轨迹模拟与免重启原子热重载。在 Android 17 上测试通过。

---
> **免责声明**：本项目仅供学习研究 Android 系统定位架构、LSPosed/libxposed API 102 开发与地理信息应用测试使用，请遵守当地法律法规及服务条款，切勿用于任何违规用途。本项目不赞同，不允许，也不主动提供针对公司打卡，校园跑等场景，也不接受类似场景的反馈。产生的一切法律后果由使用者自行承担。本项目仅用于合法测试、应用调试以及设备所有者明确授权的场景。

## 开发初衷
- **有时候开代理时总是会忘记关闭位置信息/使用透明代理，本意是为了防止Google Play 服务在后台读取位置信息后，将位置信息上报后导致IP“送中”，以及账号地区被送至“中国”而开发。而直接Hook GMS服务时，会导致无法通过Play服务机制认证。为此需要一个不直接hook软件本体，只hook系统，且不干扰其他不需要伪装的应用的软件**。
  
---

## 核心特性

- **零注入第三方应用（Framework-Only）**
  - 仅挂载于 `system`（系统框架 `system_server`）与 `com.android.phone`（电话服务），不在 LSPosed 中勾选目标 App，规避应用内 Xposed 检测。
  - 基于 `CallerIdentity` 与 `Binder.getCallingUid()` 在系统服务侧实现精细的 **Per-App 分应用伪装** 与 **单应用独立坐标覆盖**。
- **全链路系统级定位拦截**
  - 覆盖 `LocationProviderManager` / `LocationManagerService` 的 `getLastLocation`、`getCurrentLocation`、`onReportLocation`、`acceptLocationChange` 以及最终出站总闸 `LocationTransport.deliverOnLocationChanged`。
  - 主动调用 libxposed API 102 `deoptimize()` 防止 Android 15–17 ART 内联跳过 Hook。
  - 内置 `FixPusher` 主动推帧机制，支持注册后首帧秒推与持续 1 Hz 补偿推送，解决室内无真实 GPS 信号或原地静止被系统过滤器丢弃的问题。
- **多维度反纠偏与融合定位穿透**
  - **基站反纠偏**：拦截 `PhoneInterfaceManager`（`getAllCellInfo` / `getCellLocation` / `requestCellInfoUpdate`）与 `TelephonyRegistry` 位置权限校验。
  - **Wi-Fi 防定位**：动态追踪 Android 11+ APEX 独立 ClassLoader 下的 `WifiServiceImpl`，拦截 `getScanResults` 并抹除 `getConnectionInfo` 中的真实 BSSID/SSID。
  - **GNSS 原始数据过滤**：过滤目标应用的 `GnssNmeaProvider`、`GnssStatusProvider`、`GnssMeasurementsProvider` 回调，避免真实星历与伪造坐标冲突。
  - **融合定位穿透（GMS / 系统 NLP）**：可选同步伪装 GMS 与 OEM 系统网络定位服务（如 `com.google.android.gms`、`com.oplus.location`、`com.amap.android.location` 等），在不 Hook 目标应用的前提下阻断融合定位旁路。
- **实时移动模拟与自由选点**
  - **免费交互式地图**：内置 Leaflet 离线网格兜底、多图源切换（高德 GCJ-02 / Carto / OpenStreetMap）、WGS-84 与 GCJ-02 自动纠偏转换及 Nominatim 地点搜索（客户端自动限速 ≤1 req/s）。
  - **悬浮摇杆**：支持透明度与尺寸调节、折叠胶囊态，实时调节移动方向、速度与朝向。
  - **轨迹模拟**：支持多航点规划、步行/跑步/骑行/驾车速度预设，以及单次、循环、往返三种模式，与摇杆共享移动仲裁器避免并发写冲突。
- **SELinux Enforcing 安全与 API 102 原子热重载**
  - 依托 `libxposed` `RemotePreferences` 以单键原子 JSON 快照（`config_snapshot_v1` / `live_packet_v1`）与单调递增 `revision` 同步配置，不修改全局文件权限，不关闭 SELinux。
  - 完整实现 `onHotReloading` / `onHotReloaded`、`getRunningTargets()` 与 `HookHandle.replaceHook()`，更新模块或调整引擎后可一键热重载，自动重建存量定位注册表。

---

## 环境要求

- **系统版本**：Android 12 – Android 17（`minSdk 31`, `targetSdk 37`）
- **框架要求**：支持 **libxposed API 102** 的现代 Xposed 框架（如支持 API 102 的 LSPosed / Vector 等）
- **SELinux**：保持默认 `Enforcing` 即可

---

## 安装与使用

1. 下载并安装最新 Release APK。
2. 打开 Xposed 管理器，启用 **AeroLoc**。
3. **配置作用域（非常重要）**：
   - ✅ 勾选 **系统框架 (`system`)** —— 必选（注意：libxposed API 101/102 中 `system_server` 对应 `system`，而非 `android`）
   - ✅ 勾选 **电话服务 (`com.android.phone`)** —— 推荐（用于基站反纠偏）
   - ❌ **不要勾选**任何第三方目标应用
4. 首次启用后**重启设备**（后续升级支持在「引擎」页一键热重载，无需重启）。
5. 打开 AeroLoc：
   - 在 **定位** 页点选或输入目标坐标并开启总开关；
   - 在 **应用** 页勾选需要伪装的目标应用（可点击设置独立坐标），按需开关基站、Wi-Fi、GNSS 与融合定位穿透；
   - 在 **轨迹** 页规划路线，或在 **引擎** 页查看实时进程状态与执行热重载。

---

## 架构说明与已知限制

- **共享 UID / 批量融合请求**：在零注入第三方应用的前提下，`system_server` 侧以 `CallerIdentity` 与 `PackageManager.getPackagesForUid(uid)` 识别调用方。若多个应用共享同一 `sharedUserId` 且未携带明确 `callingPackage`，或 GMS 将多个客户端合并为同一批量定位请求，系统框架侧无法在不 Hook 客户端进程的情况下逐一拆分。
- **基站反纠偏副作用**：开启「基站反纠偏」时，目标应用依赖位置权限的 `TelephonyCallback` 基站/服务状态回调会被一并抑制。

---

## 从源码构建

项目内置 Gradle Wrapper，仓库中不包含任何签名密钥。

### 调试版与单元测试

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

### 正式版签名构建

通过环境变量传入签名信息（推荐用于本地与 CI）：

```bash
export AEROLOC_KEYSTORE_PATH=/path/to/release.jks
export AEROLOC_KEYSTORE_PASSWORD='your-store-password'
export AEROLOC_KEY_ALIAS='your-key-alias'
export AEROLOC_KEY_PASSWORD='your-key-password'

./gradlew :app:assembleRelease
```

或在项目根目录创建本地 `keystore.properties`（已被 `.gitignore` 忽略）：

```properties
storeFile=/path/to/release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

---

## 权限说明

- `QUERY_ALL_PACKAGES`：仅在本地「应用」页列出已安装应用以便选择目标包名与独立坐标，不会上传任何应用列表或位置数据。
- `SYSTEM_ALERT_WINDOW` / `FOREGROUND_SERVICE_SPECIAL_USE` / `POST_NOTIFICATIONS`：仅在手动开启悬浮摇杆时使用。
- `INTERNET` / `ACCESS_NETWORK_STATE`：仅用于地图选点器加载瓦片与可选的 Nominatim 地点搜索。

---

## 致谢

- [libxposed/api](https://github.com/libxposed/api) & [libxposed/service](https://github.com/libxposed/service) — 现代 Xposed API 102 与热重载基础设施
- [COUI-Kit](https://github.com/ItosEO/COUI-Kit) — 原生 ColorOS 风格 Compose 组件库
- [Leaflet](https://leafletjs.com/) / OpenStreetMap / CARTO / 高德地图瓦片 / Nominatim


---

## 许可证 / License

AeroLoc 以 **GNU General Public License v3.0（GPL-3.0）** 发布，完整文本见 [LICENSE](LICENSE)。

Copyright (C) 2026 Tomorisuki2333

AeroLoc is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License v3.0. It is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY.

使用的第三方库及其许可证（详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)）：

| 库 | 许可证 |
|---|---|
| [libxposed/api](https://github.com/libxposed/api) | Apache-2.0 |
| [libxposed/service](https://github.com/libxposed/service) | Apache-2.0 |
| [COUI-Kit](https://github.com/ItosEO/COUI-Kit)（coui / coui-material3 / coui-icons） | MPL-2.0（部分内置资源另有第三方许可，见其 NOTICE） |
| [Leaflet](https://leafletjs.com/) 1.9.4（内置于 assets） | BSD-2-Clause |
| AndroidX（Compose、Core、Lifecycle、Activity、WebKit、DynamicAnimation 等） | Apache-2.0 |
| Kotlin 标准库 / kotlinx.coroutines | Apache-2.0 |

地图瓦片与搜索服务（OpenStreetMap、CARTO、高德地图、Nominatim）仅在运行时通过网络访问，不随应用分发，请遵守各自的使用条款。
