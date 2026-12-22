package io.github.aeroloc.xposed.data

import io.github.aeroloc.xposed.model.AppOverride
import io.github.aeroloc.xposed.model.CoordValidator
import io.github.aeroloc.xposed.model.MockConfig
import org.json.JSONArray
import org.json.JSONObject

data class LivePacket(
    val rev: Long,
    val lat: Double,
    val lng: Double,
    val alt: Double,
    val speed: Float,
    val bearing: Float,
    val ts: Long
)

/**
 * Pure-JVM atomic JSON codec for [ConfigKeys.KEY_CONFIG_SNAPSHOT] and [ConfigKeys.KEY_LIVE_PACKET].
 * Ensures every write is a single atomic string value and every read validates finiteness & bounds.
 */
object ConfigPacketCodec {

    fun encodeConfigSnapshot(config: MockConfig): String {
        val safe = CoordValidator.sanitizeConfig(config)
        val obj = JSONObject()
        obj.put("revision", safe.revision)
        obj.put("updatedAt", safe.updatedAt)
        obj.put("enabled", safe.enabled)
        obj.put("latitude", safe.latitude)
        obj.put("longitude", safe.longitude)
        obj.put("altitude", safe.altitude)
        obj.put("accuracy", safe.accuracy.toDouble())
        obj.put("speed", safe.speed.toDouble())
        obj.put("bearing", safe.bearing.toDouble())
        obj.put("jitterEnabled", safe.jitterEnabled)
        obj.put("blockCellInfo", safe.blockCellInfo)
        obj.put("blockWifiScan", safe.blockWifiScan)
        obj.put("blockNmea", safe.blockNmea)
        obj.put("spoofSystemNlp", safe.spoofSystemNlp)
        if (safe.nlpBypassUntilMs > 0L) {
            obj.put("nlpBypassUntilMs", safe.nlpBypassUntilMs)
        }

        val pkgs = JSONArray()
        safe.targetPackages.forEach { pkgs.put(it) }
        obj.put("targetPackages", pkgs)

        val overridesObj = JSONObject()
        safe.appOverrides.forEach { (pkg, ov) ->
            val ovObj = JSONObject()
            ovObj.put("lat", ov.latitude)
            ovObj.put("lng", ov.longitude)
            ovObj.put("alt", ov.altitude)
            overridesObj.put(pkg, ovObj)
        }
        obj.put("appOverrides", overridesObj)
        return obj.toString()
    }

    fun decodeConfigSnapshot(raw: String?): MockConfig? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            val rev = obj.optLong("revision", -1L)
            if (rev < 0L) return null
            val updatedAt = obj.optLong("updatedAt", 0L).coerceAtLeast(0L)

            val lat = strictDouble(obj, "latitude") ?: return null
            val lng = strictDouble(obj, "longitude") ?: return null
            val alt = strictDouble(obj, "altitude") ?: return null
            val accD = strictDouble(obj, "accuracy") ?: return null
            val spdD = strictDouble(obj, "speed") ?: return null
            val brgD = strictDouble(obj, "bearing") ?: return null

            if (!CoordValidator.isValidLat(lat) ||
                !CoordValidator.isValidLng(lng) ||
                !CoordValidator.isValidAlt(alt)
            ) {
                return null
            }
            val acc = accD.toFloat()
            val spd = spdD.toFloat()
            val brg = brgD.toFloat()
            if (!CoordValidator.isValidAccuracy(acc) ||
                !CoordValidator.isValidSpeed(spd) ||
                !brg.isFinite()
            ) {
                return null
            }

            val targets = HashSet<String>()
            val pkgsArr = obj.optJSONArray("targetPackages")
            if (pkgsArr != null) {
                for (i in 0 until pkgsArr.length()) {
                    val pkg = pkgsArr.optString(i, "")
                    if (pkg.isNotBlank()) targets.add(pkg)
                }
            }

            val overrides = HashMap<String, AppOverride>()
            val ovObj = obj.optJSONObject("appOverrides")
            if (ovObj != null) {
                val keys = ovObj.keys()
                while (keys.hasNext()) {
                    val pkg = keys.next()
                    val entry = ovObj.optJSONObject(pkg) ?: continue
                    val oLat = strictDouble(entry, "lat") ?: continue
                    val oLng = strictDouble(entry, "lng") ?: continue
                    val oAlt = strictDouble(entry, "alt") ?: ConfigKeys.DEFAULT_ALT
                    if (CoordValidator.isValidLat(oLat) &&
                        CoordValidator.isValidLng(oLng) &&
                        CoordValidator.isValidAlt(oAlt)
                    ) {
                        overrides[pkg] = AppOverride(pkg, oLat, oLng, oAlt)
                    }
                }
            }

            MockConfig(
                revision = rev,
                updatedAt = updatedAt,
                enabled = obj.optBoolean("enabled", false),
                latitude = lat,
                longitude = lng,
                altitude = alt,
                accuracy = acc,
                speed = spd,
                bearing = CoordValidator.sanitizeBearing(brg),
                jitterEnabled = obj.optBoolean("jitterEnabled", true),
                targetPackages = targets,
                blockCellInfo = obj.optBoolean("blockCellInfo", true),
                blockWifiScan = obj.optBoolean("blockWifiScan", true),
                blockNmea = obj.optBoolean("blockNmea", true),
                spoofSystemNlp = obj.optBoolean("spoofSystemNlp", true),
                nlpBypassUntilMs = obj.optLong("nlpBypassUntilMs", 0L).coerceAtLeast(0L),
                appOverrides = overrides
            )
        }.getOrNull()
    }

    fun encodeLivePacket(config: MockConfig): String {
        val safe = CoordValidator.sanitizeConfig(config)
        val obj = JSONObject()
        obj.put("rev", safe.revision)
        obj.put("lat", safe.latitude)
        obj.put("lng", safe.longitude)
        obj.put("alt", safe.altitude)
        obj.put("speed", safe.speed.toDouble())
        obj.put("bearing", safe.bearing.toDouble())
        obj.put("ts", safe.updatedAt)
        return obj.toString()
    }

    fun decodeLivePacket(raw: String?): LivePacket? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            val rev = obj.optLong("rev", -1L)
            if (rev < 0L) return null
            val lat = strictDouble(obj, "lat") ?: return null
            val lng = strictDouble(obj, "lng") ?: return null
            val alt = strictDouble(obj, "alt") ?: return null
            val spdD = strictDouble(obj, "speed") ?: return null
            val brgD = strictDouble(obj, "bearing") ?: return null
            val ts = obj.optLong("ts", 0L).coerceAtLeast(0L)

            if (!CoordValidator.isValidLat(lat) ||
                !CoordValidator.isValidLng(lng) ||
                !CoordValidator.isValidAlt(alt)
            ) {
                return null
            }
            val spd = spdD.toFloat()
            val brg = brgD.toFloat()
            if (!CoordValidator.isValidSpeed(spd) || !brg.isFinite()) {
                return null
            }
            LivePacket(
                rev = rev,
                lat = lat,
                lng = lng,
                alt = alt,
                speed = spd,
                bearing = CoordValidator.sanitizeBearing(brg),
                ts = ts
            )
        }.getOrNull()
    }

    private fun strictDouble(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key) ?: return null
        val v = when (raw) {
            is Number -> raw.toDouble()
            is String -> CoordValidator.parseFiniteDouble(raw)
            else -> null
        } ?: return null
        return if (v.isFinite()) v else null
    }
}
