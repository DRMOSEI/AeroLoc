package io.github.aeroloc.xposed

import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import io.github.aeroloc.xposed.data.ConfigKeys
import io.github.aeroloc.xposed.data.ConfigPacketCodec
import io.github.aeroloc.xposed.hook.HookConfigState
import io.github.aeroloc.xposed.hook.HookPreferences
import io.github.aeroloc.xposed.model.HookedTargetSnapshot
import io.github.aeroloc.xposed.model.MockConfig
import io.github.aeroloc.xposed.model.XposedEngineStatus
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupRecoveryTest {
    private val config = MockConfig(revision = 7, enabled = true, targetPackages = setOf("example.maps"))
    private val state = HookConfigState()
    private val binding = HookPreferences(state) { _, error -> assertNull(error) }

    private class Remote(var config: MockConfig) {
        var failRegister = false
        var failRead = false
        val listeners = mutableListOf<OnSharedPreferenceChangeListener>()
        val prefs = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "registerOnSharedPreferenceChangeListener" -> {
                    listeners.add(args[0] as OnSharedPreferenceChangeListener)
                    check(!failRegister)
                    null
                }
                "unregisterOnSharedPreferenceChangeListener" -> {
                    listeners.remove(args[0] as OnSharedPreferenceChangeListener)
                    null
                }
                "getString" -> {
                    check(listeners.isNotEmpty()) { "read before subscribing" }
                    check(!failRead)
                    if (args[0] == ConfigKeys.KEY_CONFIG_SNAPSHOT) ConfigPacketCodec.encodeConfigSnapshot(config)
                    else null
                }
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences

        fun publish(next: MockConfig) {
            config = next
            listeners.single().onSharedPreferenceChanged(prefs, ConfigKeys.KEY_CONFIG_SNAPSHOT)
        }
    }

    @Test
    fun normalStartSubscribesOnceAndIgnoresCallbacksAfterRetirement() {
        val remote = Remote(config)
        binding.connect(null) { remote.prefs }
        binding.connect(null) { error("already bound") }
        assertTrue(state.snapshot.isTarget("example.maps"))
        assertFalse(state.isSoftRebootFuseTripped)
        val old = remote.listeners.single()
        remote.publish(config.copy(revision = 8, enabled = false))
        assertFalse(state.snapshot.enabled)
        binding.close()
        assertFalse(binding.connected)
        assertTrue(remote.listeners.isEmpty())
        remote.config = config.copy(revision = 9)
        old.onSharedPreferenceChanged(remote.prefs, ConfigKeys.KEY_CONFIG_SNAPSHOT)
        binding.connect(null) { error("retired") }
        assertEquals(8L, state.currentRevision)
    }

    @Test
    fun lateServiceRecoversAfterRegistrationAndInitialReadErrors() {
        val remote = Remote(config)
        remote.failRegister = true
        assertThrows(IllegalStateException::class.java) { binding.connect(1000L) { remote.prefs } }
        assertFalse(binding.connected)
        assertTrue(remote.listeners.isEmpty())
        remote.failRegister = false
        remote.failRead = true
        assertThrows(IllegalStateException::class.java) { binding.connect(1000L) { remote.prefs } }
        assertFalse(binding.connected)
        assertTrue(remote.listeners.isEmpty())
        remote.failRead = false
        binding.connect(1000L) { remote.prefs }
        assertTrue(binding.connected)
        assertTrue(state.isSoftRebootFuseTripped)
        remote.publish(config)
        assertFalse(state.snapshot.enabled)
        remote.publish(config.copy(revision = 8))
        assertTrue(state.snapshot.isTarget("example.maps"))
        assertFalse(state.isSoftRebootFuseTripped)
    }

    @Test
    fun manualReapplyDuringStartupIsNotSuspendedOnDelayedBind() {
        val remote = Remote(config.copy(updatedAt = 990L))
        assertThrows(IllegalStateException::class.java) { binding.connect(1000L) { error("not ready") } }
        remote.config = config.copy(updatedAt = 1100L, revision = 8)
        binding.connect(1000L) { remote.prefs }
        assertFalse(state.isSoftRebootFuseTripped)
        assertTrue(state.snapshot.isTarget("example.maps"))
    }

    @Test
    fun invalidOrOldTimestampsKeepSoftRebootProtection() {
        for (time in listOf(0L, 999L, 1000L, Long.MAX_VALUE)) {
            val remote = Remote(config.copy(updatedAt = time))
            val lateState = HookConfigState()
            HookPreferences(lateState) { _, _ -> }.connect(1000L) { remote.prefs }
            assertTrue(lateState.isSoftRebootFuseTripped)
            assertFalse(lateState.snapshot.enabled)
        }
    }

    @Test
    fun lateStartNeverEnablesDisabledConfig() {
        val remote = Remote(config.copy(enabled = false))
        binding.connect(1000L) { remote.prefs }
        assertFalse(state.isSoftRebootFuseTripped)
        assertFalse(state.snapshot.enabled)
        remote.publish(config.copy(revision = 8, enabled = false))
        assertFalse(state.snapshot.enabled)
    }

    @Test
    fun phoneServiceAloneIsNotTheFrameworkEvenWhenScopeWasGranted() {
        val phone = HookedTargetSnapshot("com.android.phone", 1001, 51, "UP_TO_DATE", 12)
        val status = XposedEngineStatus(
            connected = true, apiVersion = 102, hasSystemCap = true,
            scope = listOf("system", "com.android.phone"), runningTargets = listOf(phone)
        )
        assertNull(status.systemTarget)
        assertTrue(status.systemWarning.orEmpty().contains("system_server"))
        assertTrue(status.copy(scope = listOf("com.android.phone")).systemWarning.orEmpty().contains("勾选"))
        for (name in listOf("system", "system_server", "android")) {
            val system = phone.copy(processName = name, uid = 1000, pid = 42)
            assertFalse(system.copy(uid = 10123).isSystemServer)
            assertNull(status.copy(runningTargets = listOf(phone, system)).systemWarning)
            assertNotNull(status.copy(runningTargets = listOf(system.copy(stateName = "FAILED"))).systemWarning)
        }
    }
}
