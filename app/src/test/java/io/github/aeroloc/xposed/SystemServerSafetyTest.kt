package io.github.aeroloc.xposed

import android.location.Location
import io.github.aeroloc.xposed.data.ConfigPacketCodec
import io.github.aeroloc.xposed.hook.HookConfigState
import io.github.aeroloc.xposed.hook.HookReturnGuards
import io.github.aeroloc.xposed.hook.SystemServerHooks
import io.github.aeroloc.xposed.model.MockConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemServerSafetyTest {

    private class FakeParceledListSlice(val items: List<*>)

    private class IdentityWithIsMyProcess(private val myProc: Boolean) {
        fun isMyProcess(): Boolean = myProc
    }

    private class IdentityWithPid(private val pid: Int) {
        fun getPid(): Int = pid
    }

    private class FakeRegistration(private val identity: Any?) {
        fun getIdentity(): Any? = identity
    }

    @After
    fun tearDown() {
        SystemServerHooks.myPidProvider = { android.os.Process.myPid() }
    }

    @Test
    fun softRebootFuse_suspendsSpoofingUntilRevisionAdvancesOrCleared() {
        assertFalse(HookConfigState.isSuspectedSoftReboot(0L))
        assertFalse(HookConfigState.isSuspectedSoftReboot(89_999L))
        assertTrue(HookConfigState.isSuspectedSoftReboot(90_000L))
        assertTrue(HookConfigState.isSuspectedSoftReboot(240_000L))

        val state = HookConfigState()
        val cfgRev10 = MockConfig(
            revision = 10L,
            updatedAt = 1000L,
            enabled = true,
            latitude = 35.658581,
            longitude = 139.745433,
            targetPackages = setOf("com.example.maps")
        )
        assertTrue(state.applyConfigSnapshotJson(ConfigPacketCodec.encodeConfigSnapshot(cfgRev10)))
        assertTrue(state.snapshot.enabled)
        assertTrue(state.rawEnabled)
        assertFalse(state.isSoftRebootFuseTripped)

        // Arm soft-reboot fuse at rev=10
        state.armSoftRebootFuse(state.currentRevision)
        assertTrue(state.isSoftRebootFuseTripped)
        assertEquals(10L, state.fuseTrippedRevision)
        assertTrue(state.rawEnabled)
        assertFalse(state.snapshot.enabled)
        assertEquals(35.658581, state.snapshot.latitude, 1e-9)
        assertEquals(setOf("com.example.maps"), state.snapshot.targetPackages)

        // Same revision packet must NOT disarm the fuse
        assertTrue(state.applyConfigSnapshotJson(ConfigPacketCodec.encodeConfigSnapshot(cfgRev10)))
        assertTrue(state.isSoftRebootFuseTripped)
        assertFalse(state.snapshot.enabled)

        // Higher revision packet (rev=11) MUST automatically disarm the fuse and restore enabled=true
        val cfgRev11 = cfgRev10.copy(revision = 11L, updatedAt = 2000L, enabled = true)
        assertTrue(state.applyConfigSnapshotJson(ConfigPacketCodec.encodeConfigSnapshot(cfgRev11)))
        assertFalse(state.isSoftRebootFuseTripped)
        assertEquals(-1L, state.fuseTrippedRevision)
        assertTrue(state.snapshot.enabled)
    }

    @Test
    fun softRebootFuse_neutralMapSerialization_preservesFuseAndRestoresOnClear() {
        val oldState = HookConfigState()
        val cfg = MockConfig(
            revision = 25L,
            updatedAt = 5000L,
            enabled = true,
            latitude = 31.2397,
            longitude = 121.4998,
            targetPackages = setOf("com.target.app")
        )
        assertTrue(oldState.applyConfigSnapshotJson(ConfigPacketCodec.encodeConfigSnapshot(cfg)))
        oldState.armSoftRebootFuse(25L)
        assertFalse(oldState.snapshot.enabled)

        val neutralMap = HashMap<String, Any?>()
        oldState.writeToNeutralMap(neutralMap)

        val newState = HookConfigState()
        newState.restoreFromNeutralMap(neutralMap)
        assertEquals(25L, newState.currentRevision)
        assertTrue(newState.rawEnabled)
        assertTrue(newState.isSoftRebootFuseTripped)
        assertEquals(25L, newState.fuseTrippedRevision)
        assertFalse(newState.snapshot.enabled)

        // Explicit clear (as triggered on user Hot Reload) immediately restores enabled=true
        newState.clearSoftRebootFuse()
        assertFalse(newState.isSoftRebootFuseTripped)
        assertTrue(newState.snapshot.enabled)
    }

    @Test
    fun shouldResetLastDeliveredLocation_handlesFirstFixJitterJoystickAndTeleport() {
        val baseLat = 39.9042
        val baseLng = 116.4074

        // 1. First frame ever -> always reset
        assertTrue(
            SystemServerHooks.shouldResetLastDeliveredLocation(
                hasDeliveredOnce = false,
                prevLat = baseLat,
                prevLng = baseLng,
                targetLat = baseLat,
                targetLng = baseLng,
                speedMps = 0f
            )
        )

        // Non-finite previous coords -> always reset
        assertTrue(
            SystemServerHooks.shouldResetLastDeliveredLocation(
                hasDeliveredOnce = true,
                prevLat = Double.NaN,
                prevLng = baseLng,
                targetLat = baseLat,
                targetLng = baseLng,
                speedMps = 0f
            )
        )

        // 2. Stationary micro-jitter (~2m) -> do NOT reset
        assertFalse(
            SystemServerHooks.shouldResetLastDeliveredLocation(
                hasDeliveredOnce = true,
                prevLat = baseLat,
                prevLng = baseLng,
                targetLat = baseLat + 0.000015,
                targetLng = baseLng + 0.000015,
                speedMps = 0f
            )
        )

        // 3. Smooth joystick movement (~60m step at 3.0 m/s) -> do NOT reset
        assertFalse(
            SystemServerHooks.shouldResetLastDeliveredLocation(
                hasDeliveredOnce = true,
                prevLat = baseLat,
                prevLng = baseLng,
                targetLat = baseLat + 0.0005,
                targetLng = baseLng,
                speedMps = 3.0f
            )
        )

        // 4. Map-pick / favorite teleport (~55m at 0 m/s > 25m) -> reset
        assertTrue(
            SystemServerHooks.shouldResetLastDeliveredLocation(
                hasDeliveredOnce = true,
                prevLat = baseLat,
                prevLng = baseLng,
                targetLat = baseLat + 0.0005,
                targetLng = baseLng,
                speedMps = 0f
            )
        )

        // 5. Large cross-city teleport (> 500m) even while moving -> reset
        assertTrue(
            SystemServerHooks.shouldResetLastDeliveredLocation(
                hasDeliveredOnce = true,
                prevLat = baseLat,
                prevLng = baseLng,
                targetLat = baseLat + 0.01,
                targetLng = baseLng,
                speedMps = 15.0f
            )
        )
    }

    @Test
    fun hookReturnGuards_enforceStrictReturnTypeCompatibility() {
        // void / boolean / Boolean suppression (addListener, requestCellInfoUpdate)
        val voidRes = HookReturnGuards.resolveSuccessSuppressValue(Void.TYPE)
        assertTrue(voidRes.handled)
        assertNull(voidRes.value)

        val primBoolRes = HookReturnGuards.resolveSuccessSuppressValue(Boolean::class.javaPrimitiveType!!)
        assertTrue(primBoolRes.handled)
        assertEquals(true, primBoolRes.value)

        val boxedBoolRes = HookReturnGuards.resolveSuccessSuppressValue(Boolean::class.javaObjectType)
        assertTrue(boxedBoolRes.handled)
        assertEquals(true, boxedBoolRes.value)

        // Primitive int / Object must NOT short-circuit with null or Boolean
        assertFalse(HookReturnGuards.resolveSuccessSuppressValue(Int::class.javaPrimitiveType!!).handled)
        assertFalse(HookReturnGuards.resolveSuccessSuppressValue(String::class.java).handled)

        // Boolean deny (TelephonyRegistry.check*LocationAccess)
        val denyPrim = HookReturnGuards.resolveBooleanDenyValue(Boolean::class.javaPrimitiveType!!)
        assertTrue(denyPrim.handled)
        assertEquals(false, denyPrim.value)
        val denyBoxed = HookReturnGuards.resolveBooleanDenyValue(Boolean::class.javaObjectType)
        assertTrue(denyBoxed.handled)
        assertEquals(false, denyBoxed.value)
        assertFalse(HookReturnGuards.resolveBooleanDenyValue(Void.TYPE).handled)
        assertFalse(HookReturnGuards.resolveBooleanDenyValue(Int::class.javaPrimitiveType!!).handled)

        // Location return check
        assertTrue(HookReturnGuards.isLocationReturnType(Location::class.java))
        assertFalse(HookReturnGuards.isLocationReturnType(Void.TYPE))
        assertFalse(HookReturnGuards.isLocationReturnType(String::class.java))

        // List / ParceledListSlice return check
        val listRes = HookReturnGuards.resolveEmptyListOrSlice(List::class.java)
        assertTrue(listRes.handled)
        assertTrue(listRes.value is List<*>)
        assertTrue((listRes.value as List<*>).isEmpty())

        val sliceRes = HookReturnGuards.resolveEmptyListOrSlice(FakeParceledListSlice::class.java)
        assertTrue(sliceRes.handled)
        assertNotNull(sliceRes.value)
        assertTrue(sliceRes.value is FakeParceledListSlice)
        assertTrue((sliceRes.value as FakeParceledListSlice).items.isEmpty())

        assertFalse(HookReturnGuards.resolveEmptyListOrSlice(Int::class.javaPrimitiveType!!).handled)
        assertFalse(HookReturnGuards.resolveEmptyListOrSlice(String::class.java).handled)

        // Nullable object check (getCellLocation)
        assertTrue(HookReturnGuards.isNullableObjectReturnType(Any::class.java))
        assertFalse(HookReturnGuards.isNullableObjectReturnType(Void.TYPE))
        assertFalse(HookReturnGuards.isNullableObjectReturnType(Int::class.javaPrimitiveType!!))
        assertFalse(HookReturnGuards.isNullableObjectReturnType(Boolean::class.javaPrimitiveType!!))

        // getCurrentLocation return check
        val voidGetCurrent = HookReturnGuards.resolveGetCurrentLocationReturn(Void.TYPE) { null }
        assertTrue(voidGetCurrent.handled)
        assertNull(voidGetCurrent.value)
        assertFalse(HookReturnGuards.resolveGetCurrentLocationReturn(Int::class.javaPrimitiveType!!) { null }.handled)
        assertFalse(HookReturnGuards.resolveGetCurrentLocationReturn(String::class.java) { "bad" }.handled)
    }

    @Test
    fun inProcessSystemServerGuard_andLegacyVectorSkipWorkAsExpected() {
        SystemServerHooks.myPidProvider = { 1234 }

        assertTrue(SystemServerHooks.isInProcessSystemServerIdentity(IdentityWithIsMyProcess(true)))
        assertFalse(SystemServerHooks.isInProcessSystemServerIdentity(IdentityWithIsMyProcess(false)))
        assertTrue(SystemServerHooks.isInProcessSystemServerIdentity(IdentityWithPid(1234)))
        assertFalse(SystemServerHooks.isInProcessSystemServerIdentity(IdentityWithPid(5678)))
        assertFalse(SystemServerHooks.isInProcessSystemServerIdentity(null))

        assertTrue(SystemServerHooks.isInProcessSystemServerRegistration(FakeRegistration(IdentityWithPid(1234))))
        assertFalse(SystemServerHooks.isInProcessSystemServerRegistration(FakeRegistration(IdentityWithPid(9999))))
        assertFalse(SystemServerHooks.isInProcessSystemServerRegistration(null))

        assertTrue(SystemServerHooks.shouldSkipDeoptimizeForFramework("Vector", 3080L))
        assertTrue(SystemServerHooks.shouldSkipDeoptimizeForFramework("vector", 3119L))
        assertFalse(SystemServerHooks.shouldSkipDeoptimizeForFramework("Vector", 3120L))
        assertFalse(SystemServerHooks.shouldSkipDeoptimizeForFramework("Vector", 0L))
        assertFalse(SystemServerHooks.shouldSkipDeoptimizeForFramework("LSPosed", 3080L))
    }
}
