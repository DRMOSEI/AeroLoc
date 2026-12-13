package io.github.aeroloc.xposed.hook

import android.content.SharedPreferences
import io.github.aeroloc.xposed.data.ConfigKeys
import io.github.aeroloc.xposed.data.ConfigPacketCodec
import io.github.aeroloc.xposed.model.CoordValidator

data class OverrideCoord(
    val latitude: Double,
    val longitude: Double,
    val altitude: Double
)

data class HookConfigSnapshot(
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
    val appOverrides: Map<String, OverrideCoord> = emptyMap()
) {
    companion object {
        val SYSTEM_NLP_PACKAGES: Set<String> = setOf(
            "com.google.android.gms",
            "com.oplus.location",
            "com.coloros.location",
            "com.heytap.location",
            "com.amap.android.location",
            "com.baidu.map.location",
            "com.tencent.android.location",
            "com.qualcomm.location",
            "com.xiaomi.metoknlp",
            "com.huawei.lbs"
        )
    }

    fun isTarget(packageName: String?): Boolean {
        if (!enabled || packageName.isNullOrEmpty()) return false
        if (targetPackages.contains(packageName)) return true
        return spoofSystemNlp && targetPackages.isNotEmpty() && SYSTEM_NLP_PACKAGES.contains(packageName)
    }

    fun resolveCoord(packageName: String?): OverrideCoord {
        if (packageName != null) {
            appOverrides[packageName]?.let { return it }
        }
        return OverrideCoord(latitude, longitude, altitude)
    }
}

class HookConfigState {
    private val updateLock = Any()

    @Volatile
    var snapshot: HookConfigSnapshot = HookConfigSnapshot()
        private set

    fun updateFromPreferences(prefs: SharedPreferences) {
        synchronized(updateLock) {
            val rawSnapshot = runCatching { prefs.getString(ConfigKeys.KEY_CONFIG_SNAPSHOT, null) }.getOrNull()
            val rawLive = runCatching { prefs.getString(ConfigKeys.KEY_LIVE_PACKET, null) }.getOrNull()

            if (!rawSnapshot.isNullOrBlank()) {
                applyConfigSnapshotJsonLocked(rawSnapshot)
                if (!rawLive.isNullOrBlank()) {
                    applyLivePacketJsonLocked(rawLive)
                }
                return
            }

            if (!rawLive.isNullOrBlank()) {
                applyLivePacketJsonLocked(rawLive)
            }

            // Backward-compatible fallback for legacy individual keys when v1 snapshot is absent
            val overrides = HashMap<String, OverrideCoord>()
            runCatching {
                prefs.all.forEach { (key, value) ->
                    if (key.startsWith(ConfigKeys.KEY_APP_OVERRIDE_PREFIX) && value is String) {
                        val pkg = key.removePrefix(ConfigKeys.KEY_APP_OVERRIDE_PREFIX)
                        parseOverrideCoord(value)?.let { overrides[pkg] = it }
                    }
                }
            }
            val lat = CoordValidator.parseFiniteDouble(prefs.getString(ConfigKeys.KEY_LAT, null))
                ?.let { CoordValidator.sanitizeLat(it) } ?: snapshot.latitude
            val lng = CoordValidator.parseFiniteDouble(prefs.getString(ConfigKeys.KEY_LNG, null))
                ?.let { CoordValidator.sanitizeLng(it) } ?: snapshot.longitude
            val alt = CoordValidator.parseFiniteDouble(prefs.getString(ConfigKeys.KEY_ALT, null))
                ?.let { CoordValidator.sanitizeAlt(it) } ?: snapshot.altitude
            snapshot = HookConfigSnapshot(
                revision = snapshot.revision,
                updatedAt = snapshot.updatedAt,
                enabled = prefs.getBoolean(ConfigKeys.KEY_ENABLED, false),
                latitude = lat,
                longitude = lng,
                altitude = alt,
                accuracy = CoordValidator.sanitizeAccuracy(prefs.getFloat(ConfigKeys.KEY_ACCURACY, ConfigKeys.DEFAULT_ACCURACY)),
                speed = CoordValidator.sanitizeSpeed(prefs.getFloat(ConfigKeys.KEY_SPEED, 0f)),
                bearing = CoordValidator.sanitizeBearing(prefs.getFloat(ConfigKeys.KEY_BEARING, 0f)),
                jitterEnabled = prefs.getBoolean(ConfigKeys.KEY_JITTER_ENABLED, true),
                targetPackages = prefs.getStringSet(ConfigKeys.KEY_TARGET_PACKAGES, emptySet())?.toSet() ?: emptySet(),
                blockCellInfo = prefs.getBoolean(ConfigKeys.KEY_BLOCK_CELL_INFO, true),
                blockWifiScan = prefs.getBoolean(ConfigKeys.KEY_BLOCK_WIFI_SCAN, true),
                blockNmea = prefs.getBoolean(ConfigKeys.KEY_BLOCK_NMEA, true),
                spoofSystemNlp = prefs.getBoolean(ConfigKeys.KEY_SPOOF_SYSTEM_NLP, true),
                appOverrides = overrides
            )
        }
    }

    /**
     * Atomically applies a changed preference key.
     * For [ConfigKeys.KEY_CONFIG_SNAPSHOT] and [ConfigKeys.KEY_LIVE_PACKET], parses the entire JSON packet
     * and swaps [snapshot] in a single atomic reference assignment (zero coordinate tearing).
     */
    fun updateSingleKey(prefs: SharedPreferences, key: String?) {
        if (key == null) {
            updateFromPreferences(prefs)
            return
        }
        when (key) {
            ConfigKeys.KEY_LIVE_PACKET -> {
                val raw = runCatching { prefs.getString(ConfigKeys.KEY_LIVE_PACKET, null) }.getOrNull()
                applyLivePacketJson(raw)
                return
            }
            ConfigKeys.KEY_CONFIG_SNAPSHOT -> {
                val raw = runCatching { prefs.getString(ConfigKeys.KEY_CONFIG_SNAPSHOT, null) }.getOrNull()
                applyConfigSnapshotJson(raw)
                return
            }
        }
        // Legacy fallback for individual keys
        synchronized(updateLock) {
            val cur = snapshot
            snapshot = when {
                key == ConfigKeys.KEY_ENABLED -> cur.copy(
                    enabled = prefs.getBoolean(ConfigKeys.KEY_ENABLED, cur.enabled)
                )
                key == ConfigKeys.KEY_LAT -> {
                    val v = CoordValidator.parseFiniteDouble(prefs.getString(ConfigKeys.KEY_LAT, null))
                    if (v != null && CoordValidator.isValidLat(v)) cur.copy(latitude = v) else cur
                }
                key == ConfigKeys.KEY_LNG -> {
                    val v = CoordValidator.parseFiniteDouble(prefs.getString(ConfigKeys.KEY_LNG, null))
                    if (v != null && CoordValidator.isValidLng(v)) cur.copy(longitude = v) else cur
                }
                key == ConfigKeys.KEY_ALT -> {
                    val v = CoordValidator.parseFiniteDouble(prefs.getString(ConfigKeys.KEY_ALT, null))
                    if (v != null && CoordValidator.isValidAlt(v)) cur.copy(altitude = v) else cur
                }
                key == ConfigKeys.KEY_ACCURACY -> cur.copy(
                    accuracy = CoordValidator.sanitizeAccuracy(prefs.getFloat(ConfigKeys.KEY_ACCURACY, cur.accuracy), cur.accuracy)
                )
                key == ConfigKeys.KEY_SPEED -> cur.copy(
                    speed = CoordValidator.sanitizeSpeed(prefs.getFloat(ConfigKeys.KEY_SPEED, cur.speed), cur.speed)
                )
                key == ConfigKeys.KEY_BEARING -> cur.copy(
                    bearing = CoordValidator.sanitizeBearing(prefs.getFloat(ConfigKeys.KEY_BEARING, cur.bearing), cur.bearing)
                )
                key == ConfigKeys.KEY_JITTER_ENABLED -> cur.copy(
                    jitterEnabled = prefs.getBoolean(ConfigKeys.KEY_JITTER_ENABLED, cur.jitterEnabled)
                )
                key == ConfigKeys.KEY_TARGET_PACKAGES -> cur.copy(
                    targetPackages = prefs.getStringSet(ConfigKeys.KEY_TARGET_PACKAGES, emptySet())?.toSet() ?: emptySet()
                )
                key == ConfigKeys.KEY_BLOCK_CELL_INFO -> cur.copy(
                    blockCellInfo = prefs.getBoolean(ConfigKeys.KEY_BLOCK_CELL_INFO, cur.blockCellInfo)
                )
                key == ConfigKeys.KEY_BLOCK_WIFI_SCAN -> cur.copy(
                    blockWifiScan = prefs.getBoolean(ConfigKeys.KEY_BLOCK_WIFI_SCAN, cur.blockWifiScan)
                )
                key == ConfigKeys.KEY_BLOCK_NMEA -> cur.copy(
                    blockNmea = prefs.getBoolean(ConfigKeys.KEY_BLOCK_NMEA, cur.blockNmea)
                )
                key == ConfigKeys.KEY_SPOOF_SYSTEM_NLP -> cur.copy(
                    spoofSystemNlp = prefs.getBoolean(ConfigKeys.KEY_SPOOF_SYSTEM_NLP, cur.spoofSystemNlp)
                )
                key.startsWith(ConfigKeys.KEY_APP_OVERRIDE_PREFIX) -> {
                    val pkg = key.removePrefix(ConfigKeys.KEY_APP_OVERRIDE_PREFIX)
                    val raw = prefs.getString(key, null)
                    val nextMap = HashMap(cur.appOverrides)
                    val parsed = raw?.let(::parseOverrideCoord)
                    if (parsed != null) {
                        nextMap[pkg] = parsed
                    } else {
                        nextMap.remove(pkg)
                    }
                    cur.copy(appOverrides = nextMap)
                }
                else -> cur
            }
        }
    }

    /**
     * Atomically parses and applies a [ConfigKeys.KEY_CONFIG_SNAPSHOT] JSON packet.
     * Rejects malformed, non-finite, out-of-range, or stale (`revision < current.revision`) packets.
     */
    fun applyConfigSnapshotJson(raw: String?): Boolean {
        synchronized(updateLock) {
            return applyConfigSnapshotJsonLocked(raw)
        }
    }

    /**
     * Atomically parses and applies a [ConfigKeys.KEY_LIVE_PACKET] JSON packet.
     * Rejects malformed, non-finite, out-of-range, or stale (`rev < current.revision`) packets.
     */
    fun applyLivePacketJson(raw: String?): Boolean {
        synchronized(updateLock) {
            return applyLivePacketJsonLocked(raw)
        }
    }

    private fun applyConfigSnapshotJsonLocked(raw: String?): Boolean {
        val parsed = ConfigPacketCodec.decodeConfigSnapshot(raw) ?: return false
        val cur = snapshot
        if (parsed.revision < cur.revision) return false

        val overrides = HashMap<String, OverrideCoord>(parsed.appOverrides.size)
        parsed.appOverrides.forEach { (pkg, ov) ->
            overrides[pkg] = OverrideCoord(ov.latitude, ov.longitude, ov.altitude)
        }
        snapshot = HookConfigSnapshot(
            revision = parsed.revision,
            updatedAt = parsed.updatedAt,
            enabled = parsed.enabled,
            latitude = parsed.latitude,
            longitude = parsed.longitude,
            altitude = parsed.altitude,
            accuracy = parsed.accuracy,
            speed = parsed.speed,
            bearing = parsed.bearing,
            jitterEnabled = parsed.jitterEnabled,
            targetPackages = parsed.targetPackages,
            blockCellInfo = parsed.blockCellInfo,
            blockWifiScan = parsed.blockWifiScan,
            blockNmea = parsed.blockNmea,
            spoofSystemNlp = parsed.spoofSystemNlp,
            appOverrides = overrides
        )
        return true
    }

    private fun applyLivePacketJsonLocked(raw: String?): Boolean {
        val pkt = ConfigPacketCodec.decodeLivePacket(raw) ?: return false
        val cur = snapshot
        if (pkt.rev < cur.revision) return false

        snapshot = cur.copy(
            revision = pkt.rev,
            updatedAt = pkt.ts,
            latitude = pkt.lat,
            longitude = pkt.lng,
            altitude = pkt.alt,
            speed = pkt.speed,
            bearing = pkt.bearing
        )
        return true
    }

    private fun parseOverrideCoord(raw: String): OverrideCoord? {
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
        return OverrideCoord(lat, lng, alt)
    }

    /**
     * Writes ONLY classloader-neutral primitives / JDK collections into [out] for API 102 hot reload.
     */
    fun writeToNeutralMap(out: HashMap<String, Any?>) {
        val s = snapshot
        out["cfg_rev"] = s.revision
        out["cfg_updated_at"] = s.updatedAt
        out["cfg_enabled"] = s.enabled
        out["cfg_lat"] = s.latitude
        out["cfg_lng"] = s.longitude
        out["cfg_alt"] = s.altitude
        out["cfg_acc"] = s.accuracy
        out["cfg_spd"] = s.speed
        out["cfg_brg"] = s.bearing
        out["cfg_jitter"] = s.jitterEnabled
        out["cfg_targets"] = ArrayList(s.targetPackages)
        out["cfg_cell"] = s.blockCellInfo
        out["cfg_wifi"] = s.blockWifiScan
        out["cfg_nmea"] = s.blockNmea
        out["cfg_spoof_nlp"] = s.spoofSystemNlp
        val serializedOverrides = HashMap<String, String>()
        s.appOverrides.forEach { (pkg, coord) ->
            serializedOverrides[pkg] = "${coord.latitude},${coord.longitude},${coord.altitude}"
        }
        out["cfg_overrides"] = serializedOverrides
    }

    @Suppress("UNCHECKED_CAST")
    fun restoreFromNeutralMap(saved: Map<*, *>) {
        synchronized(updateLock) {
            val rawTargets = (saved["cfg_targets"] as? List<*>)
                ?.mapNotNull { it as? String }
                ?.toSet()
                ?: emptySet()
            val rawOverrides = (saved["cfg_overrides"] as? Map<*, *>).orEmpty()
            val parsedOverrides = HashMap<String, OverrideCoord>()
            rawOverrides.forEach { (k, v) ->
                if (k is String && v is String) {
                    parseOverrideCoord(v)?.let { parsedOverrides[k] = it }
                }
            }
            snapshot = HookConfigSnapshot(
                revision = (saved["cfg_rev"] as? Long)?.coerceAtLeast(0L) ?: 0L,
                updatedAt = (saved["cfg_updated_at"] as? Long)?.coerceAtLeast(0L) ?: 0L,
                enabled = saved["cfg_enabled"] as? Boolean ?: false,
                latitude = CoordValidator.sanitizeLat(saved["cfg_lat"] as? Double ?: ConfigKeys.DEFAULT_LAT),
                longitude = CoordValidator.sanitizeLng(saved["cfg_lng"] as? Double ?: ConfigKeys.DEFAULT_LNG),
                altitude = CoordValidator.sanitizeAlt(saved["cfg_alt"] as? Double ?: ConfigKeys.DEFAULT_ALT),
                accuracy = CoordValidator.sanitizeAccuracy(saved["cfg_acc"] as? Float ?: ConfigKeys.DEFAULT_ACCURACY),
                speed = CoordValidator.sanitizeSpeed(saved["cfg_spd"] as? Float ?: 0f),
                bearing = CoordValidator.sanitizeBearing(saved["cfg_brg"] as? Float ?: 0f),
                jitterEnabled = saved["cfg_jitter"] as? Boolean ?: true,
                targetPackages = rawTargets,
                blockCellInfo = saved["cfg_cell"] as? Boolean ?: true,
                blockWifiScan = saved["cfg_wifi"] as? Boolean ?: true,
                blockNmea = saved["cfg_nmea"] as? Boolean ?: true,
                spoofSystemNlp = saved["cfg_spoof_nlp"] as? Boolean ?: true,
                appOverrides = parsedOverrides
            )
        }
    }
}
