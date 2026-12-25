package io.github.aeroloc.xposed.model

import io.github.aeroloc.xposed.data.ConfigKeys

enum class CoordSystem(val label: String) {
    WGS84("WGS-84"),
    GCJ02("GCJ-02 (火星)")
}

enum class TileProvider(
    val id: String,
    val label: String,
    val usesGcj02: Boolean,
    val usesBd09: Boolean = false
) {
    AMAP_STANDARD("amap", "高德地图 (GCJ-02)", true),
    TENCENT_STANDARD("tencent", "腾讯地图 (GCJ-02)", true),
    BAIDU_STANDARD("baidu", "百度地图 (BD-09)", false, true),
    OSM_STANDARD("osm", "OpenStreetMap", false)
}

enum class SearchProvider(val id: String, val label: String, val gcj02: Boolean) {
    TENCENT("tencent", "腾讯地图", true),
    AMAP("amap", "高德地图", true),
    BAIDU("baidu", "百度地图", false)
}

enum class SpeedPreset(val label: String, val speedMps: Float) {
    WALK("步行", 1.4f),
    RUN("跑步", 3.5f),
    BIKE("骑行", 6.0f),
    DRIVE("驾车", 15.0f)
}

enum class LoopMode(val label: String) {
    ONCE("单次"),
    LOOP("循环"),
    PING_PONG("往返")
}

data class AppOverride(
    val packageName: String,
    val latitude: Double,
    val longitude: Double,
    val altitude: Double = ConfigKeys.DEFAULT_ALT
) {
    fun serialize(): String = "$latitude,$longitude,$altitude"

    companion object {
        fun parse(packageName: String, raw: String?): AppOverride? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split(",")
            if (parts.size < 2) return null
            val lat = CoordValidator.parseFiniteDouble(parts[0]) ?: return null
            val lng = CoordValidator.parseFiniteDouble(parts[1]) ?: return null
            if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) return null
            val altRaw = parts.getOrNull(2)
            val alt = if (altRaw.isNullOrBlank()) {
                ConfigKeys.DEFAULT_ALT
            } else {
                val parsed = CoordValidator.parseFiniteDouble(altRaw) ?: return null
                if (!CoordValidator.isValidAlt(parsed)) return null
                parsed
            }
            return AppOverride(packageName, lat, lng, alt)
        }
    }
}

data class MockConfig(
    val revision: Long = 0L,
    val updatedAt: Long = 0L,
    val enabled: Boolean = false,
    val latitude: Double = ConfigKeys.DEFAULT_LAT,
    val longitude: Double = ConfigKeys.DEFAULT_LNG,
    val altitude: Double = ConfigKeys.DEFAULT_ALT,
    val accuracy: Float = ConfigKeys.DEFAULT_ACCURACY,
    val speed: Float = 0f,
    val bearing: Float = 0f,
    val jitterEnabled: Boolean = true,
    val targetPackages: Set<String> = emptySet(),
    val blockCellInfo: Boolean = true,
    val blockWifiScan: Boolean = true,
    val blockNmea: Boolean = true,
    val spoofSystemNlp: Boolean = true,
    val nlpBypassUntilMs: Long = 0L,
    val appOverrides: Map<String, AppOverride> = emptyMap()
)

data class FavoriteLocation(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val altitude: Double = ConfigKeys.DEFAULT_ALT
)

data class RouteWaypoint(
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val label: String = ""
)

data class InstalledAppInfo(
    val packageName: String,
    val appName: String,
    val isSystem: Boolean
)

data class RouteState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val currentSegmentIndex: Int = 0,
    val progress: Float = 0f,
    val totalDistanceMeters: Double = 0.0,
    val traveledDistanceMeters: Double = 0.0
)

data class HookedTargetSnapshot(
    val processName: String,
    val uid: Int,
    val pid: Int,
    val stateName: String,
    val loadedVersionCode: Long,
    val rawTarget: Any? = null
) {
    // LSPosed can label the framework process "system" instead of "system_server".
    val isSystemServer: Boolean
        get() = uid == 1000 && (processName == "system_server" || processName == "system" || processName == "android")
}

data class XposedEngineStatus(
    val connected: Boolean = false,
    val apiVersion: Int = 0,
    val frameworkName: String = "未连接",
    val frameworkVersion: String = "-",
    val frameworkVersionCode: Long = 0L,
    val hasSystemCap: Boolean = false,
    val hasRemoteCap: Boolean = false,
    val scope: List<String> = emptyList(),
    val runningTargets: List<HookedTargetSnapshot> = emptyList(),
    val selinuxStatus: String = "未知",
    val lastHotReloadMessage: String? = null,
    val lastSyncError: String? = null,
    val syncHealthy: Boolean = true
) {
    val systemTarget: HookedTargetSnapshot? get() = runningTargets.firstOrNull { it.isSystemServer }

    val systemWarning: String?
        get() = when {
            !connected -> null
            apiVersion < 102 -> "当前框架不支持 API 102，无法查询系统框架进程。"
            systemTarget?.stateName == "FAILED" -> "系统框架上次热重载失败，请查看模块日志。"
            systemTarget?.stateName == "STALE" -> "系统框架仍在使用旧版模块，请执行热重载。"
            systemTarget != null -> null
            !hasSystemCap -> "框架未报告系统进程支持，定位模块可能无法加载。"
            "system" !in scope && "android" !in scope -> "请在 LSPosed 中勾选「系统框架」并重新加载系统框架。"
            else -> "未检测到 system_server。请等待系统启动完成后刷新，热重载只能更新已加载模块的进程。"
        }
}
