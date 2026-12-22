package io.github.aeroloc.xposed

import io.github.aeroloc.xposed.data.ConfigPacketCodec
import io.github.aeroloc.xposed.hook.HookConfigSnapshot
import io.github.aeroloc.xposed.hook.HookConfigState
import io.github.aeroloc.xposed.model.AppOverride
import io.github.aeroloc.xposed.model.MockConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomicConfigPacketTest {

    @Test
    fun configSnapshotRoundTrip_preservesAllFieldsAtomically() {
        val original = MockConfig(
            revision = 42L,
            updatedAt = 1_700_000_000_000L,
            enabled = true,
            latitude = 35.658581,
            longitude = 139.745433,
            altitude = 21.5,
            accuracy = 4.2f,
            speed = 2.8f,
            bearing = 123.4f,
            jitterEnabled = false,
            targetPackages = setOf("com.example.maps", "com.example.social"),
            blockCellInfo = true,
            blockWifiScan = false,
            blockNmea = false,
            spoofSystemNlp = false,
            appOverrides = mapOf(
                "com.example.maps" to AppOverride("com.example.maps", 31.2397, 121.4998, 12.0)
            )
        )

        val encoded = ConfigPacketCodec.encodeConfigSnapshot(original)
        val decoded = ConfigPacketCodec.decodeConfigSnapshot(encoded)
        assertNotNull(decoded)
        assertEquals(original.revision, decoded!!.revision)
        assertEquals(original.updatedAt, decoded.updatedAt)
        assertEquals(original.enabled, decoded.enabled)
        assertEquals(original.latitude, decoded.latitude, 1e-9)
        assertEquals(original.longitude, decoded.longitude, 1e-9)
        assertEquals(original.altitude, decoded.altitude, 1e-9)
        assertEquals(original.accuracy, decoded.accuracy, 1e-5f)
        assertEquals(original.speed, decoded.speed, 1e-5f)
        assertEquals(original.bearing, decoded.bearing, 1e-4f)
        assertEquals(original.jitterEnabled, decoded.jitterEnabled)
        assertEquals(original.targetPackages, decoded.targetPackages)
        assertEquals(original.blockCellInfo, decoded.blockCellInfo)
        assertEquals(original.blockWifiScan, decoded.blockWifiScan)
        assertEquals(original.blockNmea, decoded.blockNmea)
        assertEquals(original.spoofSystemNlp, decoded.spoofSystemNlp)
        assertEquals(original.appOverrides, decoded.appOverrides)
    }

    @Test
    fun defaults_enableBlockWifiScanAndSpoofSystemNlp() {
        val defaultMock = MockConfig()
        assertTrue(defaultMock.blockWifiScan)
        assertTrue(defaultMock.spoofSystemNlp)

        val defaultSnap = HookConfigSnapshot()
        assertTrue(defaultSnap.blockWifiScan)
        assertTrue(defaultSnap.spoofSystemNlp)

        // Legacy v1 JSON missing blockWifiScan / spoofSystemNlp fields should default both to true
        val legacyJson = """{"revision":1,"updatedAt":100,"enabled":true,"latitude":39.9,"longitude":116.4,"altitude":40.0,"accuracy":5.0,"speed":0.0,"bearing":0.0}"""
        val decoded = ConfigPacketCodec.decodeConfigSnapshot(legacyJson)
        assertNotNull(decoded)
        assertTrue(decoded!!.blockWifiScan)
        assertTrue(decoded.spoofSystemNlp)
    }

    @Test
    fun hookConfigSnapshot_isTarget_handlesSystemNlpPenetrationCorrectly() {
        // Disabled -> never targets anything
        val disabled = HookConfigSnapshot(
            enabled = false,
            targetPackages = setOf("com.example.maps"),
            spoofSystemNlp = true
        )
        assertFalse(disabled.isTarget("com.example.maps"))
        assertFalse(disabled.isTarget("com.google.android.gms"))
        assertFalse(disabled.isTarget("com.oplus.location"))

        // Enabled with empty targetPackages -> must NOT spoof system NLP packages
        val emptyTargets = HookConfigSnapshot(
            enabled = true,
            targetPackages = emptySet(),
            spoofSystemNlp = true
        )
        assertFalse(emptyTargets.isTarget("com.google.android.gms"))
        assertFalse(emptyTargets.isTarget("com.oplus.location"))

        // Enabled with targetPackages + spoofSystemNlp=true -> spoofs target & all SYSTEM_NLP_PACKAGES
        val withNlp = HookConfigSnapshot(
            enabled = true,
            targetPackages = setOf("com.example.maps"),
            spoofSystemNlp = true
        )
        assertTrue(withNlp.isTarget("com.example.maps"))
        assertFalse(withNlp.isTarget("com.unrelated.app"))
        for (nlpPkg in HookConfigSnapshot.SYSTEM_NLP_PACKAGES) {
            assertTrue("Expected SYSTEM_NLP package $nlpPkg to be targeted", withNlp.isTarget(nlpPkg))
        }

        // Enabled with targetPackages + spoofSystemNlp=false -> spoofs ONLY explicit targets
        val withoutNlp = withNlp.copy(spoofSystemNlp = false)
        assertTrue(withoutNlp.isTarget("com.example.maps"))
        assertFalse(withoutNlp.isTarget("com.google.android.gms"))
        assertFalse(withoutNlp.isTarget("com.oplus.location"))
        assertFalse(withoutNlp.isTarget("com.coloros.location"))
    }

    @Test
    fun hookConfigState_enforcesMonotonicRevisionAndAtomicSwap() {
        val state = HookConfigState()

        val snap10 = MockConfig(
            revision = 10L,
            updatedAt = 1000L,
            enabled = true,
            latitude = 39.9042,
            longitude = 116.4074,
            altitude = 43.5,
            targetPackages = setOf("com.target.app"),
            spoofSystemNlp = true
        )
        assertTrue(state.applyConfigSnapshotJson(ConfigPacketCodec.encodeConfigSnapshot(snap10)))
        assertEquals(10L, state.snapshot.revision)
        assertEquals(39.9042, state.snapshot.latitude, 1e-9)
        assertEquals(116.4074, state.snapshot.longitude, 1e-9)
        assertTrue(state.snapshot.spoofSystemNlp)
        assertTrue(state.snapshot.blockWifiScan)

        // Newer live packet (rev=11) updates lat/lng/alt/speed/bearing together atomically
        val live11 = snap10.copy(
            revision = 11L,
            updatedAt = 1500L,
            latitude = 35.658581,
            longitude = 139.745433,
            altitude = 21.0,
            speed = 3.5f,
            bearing = 88.0f
        )
        assertTrue(state.applyLivePacketJson(ConfigPacketCodec.encodeLivePacket(live11)))
        val after11 = state.snapshot
        assertEquals(11L, after11.revision)
        assertEquals(35.658581, after11.latitude, 1e-9)
        assertEquals(139.745433, after11.longitude, 1e-9)
        assertEquals(21.0, after11.altitude, 1e-9)
        assertEquals(3.5f, after11.speed, 1e-5f)
        assertEquals(88.0f, after11.bearing, 1e-4f)
        assertTrue(after11.isTarget("com.target.app"))
        assertTrue(after11.isTarget("com.google.android.gms"))

        // Stale packet (rev=9) MUST be rejected without mutating snapshot
        val stale9 = snap10.copy(revision = 9L, latitude = 10.0, longitude = 20.0)
        assertFalse(state.applyLivePacketJson(ConfigPacketCodec.encodeLivePacket(stale9)))
        assertFalse(state.applyConfigSnapshotJson(ConfigPacketCodec.encodeConfigSnapshot(stale9)))
        assertEquals(11L, state.snapshot.revision)
        assertEquals(35.658581, state.snapshot.latitude, 1e-9)
        assertEquals(139.745433, state.snapshot.longitude, 1e-9)
    }

    @Test
    fun corruptedOrNonFinitePackets_areRejectedAtomically() {
        val state = HookConfigState()
        val valid = MockConfig(revision = 5L, enabled = true, latitude = 31.2397, longitude = 121.4998)
        assertTrue(state.applyConfigSnapshotJson(ConfigPacketCodec.encodeConfigSnapshot(valid)))

        val badLat = """{"rev":6,"lat":95.0,"lng":121.5,"alt":10.0,"speed":1.0,"bearing":0.0,"ts":2000}"""
        val badNan = """{"rev":7,"lat":"NaN","lng":121.5,"alt":10.0,"speed":1.0,"bearing":0.0,"ts":2000}"""
        val badInf = """{"rev":8,"lat":31.2,"lng":"Infinity","alt":10.0,"speed":1.0,"bearing":0.0,"ts":2000}"""
        val badAlt = """{"rev":9,"lat":31.2,"lng":121.5,"alt":-9999.0,"speed":1.0,"bearing":0.0,"ts":2000}"""

        assertNull(ConfigPacketCodec.decodeLivePacket(badLat))
        assertNull(ConfigPacketCodec.decodeLivePacket(badNan))
        assertNull(ConfigPacketCodec.decodeLivePacket(badInf))
        assertNull(ConfigPacketCodec.decodeLivePacket(badAlt))

        assertFalse(state.applyLivePacketJson(badLat))
        assertFalse(state.applyLivePacketJson(badNan))
        assertFalse(state.applyLivePacketJson(badInf))
        assertFalse(state.applyLivePacketJson(badAlt))

        // Previous snapshot remains completely intact
        assertEquals(5L, state.snapshot.revision)
        assertEquals(31.2397, state.snapshot.latitude, 1e-9)
        assertEquals(121.4998, state.snapshot.longitude, 1e-9)
    }

    @Test
    fun neutralMapHotReload_preservesRevisionAndState() {
        val oldState = HookConfigState()
        val cfg = MockConfig(
            revision = 77L,
            updatedAt = 999999L,
            enabled = true,
            latitude = 35.658581,
            longitude = 139.745433,
            altitude = 25.0,
            targetPackages = setOf("com.foo.bar"),
            blockWifiScan = false,
            spoofSystemNlp = false,
            appOverrides = mapOf("com.foo.bar" to AppOverride("com.foo.bar", 39.9, 116.4, 40.0))
        )
        assertTrue(oldState.applyConfigSnapshotJson(ConfigPacketCodec.encodeConfigSnapshot(cfg)))

        val map = HashMap<String, Any?>()
        oldState.writeToNeutralMap(map)

        val newState = HookConfigState()
        newState.restoreFromNeutralMap(map)

        assertEquals(77L, newState.snapshot.revision)
        assertEquals(999999L, newState.snapshot.updatedAt)
        assertEquals(35.658581, newState.snapshot.latitude, 1e-9)
        assertEquals(139.745433, newState.snapshot.longitude, 1e-9)
        assertFalse(newState.snapshot.blockWifiScan)
        assertFalse(newState.snapshot.spoofSystemNlp)
        assertTrue(newState.snapshot.isTarget("com.foo.bar"))
        assertFalse(newState.snapshot.isTarget("com.google.android.gms"))
        assertEquals(39.9, newState.snapshot.resolveCoord("com.foo.bar").latitude, 1e-9)
    }

    @Test
    fun hookConfigSnapshot_neverTargetsSelfAndAutoExpiresTemporaryNlpBypass() {
        val bypassDeadline = 200_000L
        val cfg = MockConfig(
            revision = 12L,
            updatedAt = 185_000L,
            enabled = true,
            latitude = 39.9042,
            longitude = 116.4074,
            targetPackages = setOf("com.example.maps", HookConfigSnapshot.SELF_PACKAGE),
            spoofSystemNlp = false,
            nlpBypassUntilMs = bypassDeadline
        )
        val encoded = ConfigPacketCodec.encodeConfigSnapshot(cfg)
        val state = HookConfigState()
        assertTrue(state.applyConfigSnapshotJson(encoded))
        val snap = state.snapshot

        // AeroLoc itself must NEVER be targeted even if present in targetPackages
        assertFalse(snap.isTargetAt(HookConfigSnapshot.SELF_PACKAGE, nowMs = 190_000L))
        assertFalse(snap.isTargetAt(HookConfigSnapshot.SELF_PACKAGE, nowMs = 250_000L))

        // Explicit target app stays spoofed throughout the real-location NLP bypass window
        assertTrue(snap.isTargetAt("com.example.maps", nowMs = 190_000L))
        assertTrue(snap.isTargetAt("com.example.maps", nowMs = 250_000L))

        // Before deadline: system NLP is temporarily bypassed so real location lookup works
        assertFalse(snap.isSystemNlpSpoofingActive(nowMs = 190_000L))
        assertFalse(snap.isTargetAt("com.google.android.gms", nowMs = 190_000L))
        assertFalse(snap.isTargetAt("com.oplus.location", nowMs = 190_000L))

        // After deadline: even if UI process died before restoring, system NLP spoofing auto-resumes
        assertTrue(snap.isSystemNlpSpoofingActive(nowMs = 200_000L))
        assertTrue(snap.isTargetAt("com.google.android.gms", nowMs = 200_000L))
        assertTrue(snap.isTargetAt("com.oplus.location", nowMs = 250_000L))

        // Hot-reload neutral map preserves nlpBypassUntilMs
        val neutral = HashMap<String, Any?>()
        state.writeToNeutralMap(neutral)
        val restored = HookConfigState()
        restored.restoreFromNeutralMap(neutral)
        assertEquals(bypassDeadline, restored.snapshot.nlpBypassUntilMs)
    }
}
