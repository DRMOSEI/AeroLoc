package io.github.aeroloc.xposed.hook

import android.location.Location
import java.util.Collections

internal data class ShortCircuitResult(
    val handled: Boolean,
    val value: Any?
)

internal object HookReturnGuards {
    const val TYPE_ICANCELLATION_SIGNAL = "android.os.ICancellationSignal"
    const val TYPE_WIFI_INFO = "android.net.wifi.WifiInfo"

    fun isLocationReturnType(returnType: Class<*>): Boolean {
        return Location::class.java.isAssignableFrom(returnType)
    }

    fun isBooleanReturnType(returnType: Class<*>): Boolean {
        return returnType == Boolean::class.javaPrimitiveType ||
            returnType == Boolean::class.javaObjectType
    }

    fun isNullableObjectReturnType(returnType: Class<*>): Boolean {
        return !returnType.isPrimitive && returnType != Void.TYPE
    }

    fun isWifiInfoReturnType(returnType: Class<*>): Boolean {
        return returnType.name == TYPE_WIFI_INFO
    }

    fun isGetCurrentLocationSupportedReturnType(returnType: Class<*>): Boolean {
        return returnType.name == TYPE_ICANCELLATION_SIGNAL || returnType == Void.TYPE
    }

    /**
     * Resolves a type-safe return value for void / boolean suppression hooks
     * (e.g. Gnss*Provider.addListener, PhoneInterfaceManager.requestCellInfoUpdate).
     */
    fun resolveSuccessSuppressValue(returnType: Class<*>): ShortCircuitResult {
        return when {
            returnType == Void.TYPE -> ShortCircuitResult(handled = true, value = null)
            isBooleanReturnType(returnType) -> ShortCircuitResult(handled = true, value = true)
            else -> ShortCircuitResult(handled = false, value = null)
        }
    }

    /**
     * Resolves a type-safe deny return value (`false`) strictly for boolean / Boolean access checks.
     */
    fun resolveBooleanDenyValue(returnType: Class<*>): ShortCircuitResult {
        return if (isBooleanReturnType(returnType)) {
            ShortCircuitResult(handled = true, value = false)
        } else {
            ShortCircuitResult(handled = false, value = null)
        }
    }

    /**
     * Resolves an empty List or empty ParceledListSlice matching [returnType].
     * Never returns null or a mismatched type.
     */
    fun resolveEmptyListOrSlice(returnType: Class<*>): ShortCircuitResult {
        if (List::class.java.isAssignableFrom(returnType)) {
            return ShortCircuitResult(handled = true, value = Collections.emptyList<Any>())
        }
        if (returnType.name.endsWith("ParceledListSlice")) {
            val slice = runCatching {
                val ctor = returnType.getDeclaredConstructor(List::class.java)
                ctor.isAccessible = true
                ctor.newInstance(Collections.emptyList<Any>())
            }.getOrNull()
            if (slice != null) {
                return ShortCircuitResult(handled = true, value = slice)
            }
        }
        return ShortCircuitResult(handled = false, value = null)
    }

    /**
     * Resolves the return value for getCurrentLocation according to [returnType]:
     * - ICancellationSignal -> supplied cancelTransport (must be non-null)
     * - void -> null
     * - anything else -> unhandled (proceed)
     */
    fun resolveGetCurrentLocationReturn(
        returnType: Class<*>,
        cancelTransportSupplier: () -> Any?
    ): ShortCircuitResult {
        return when {
            returnType.name == TYPE_ICANCELLATION_SIGNAL -> {
                val transport = cancelTransportSupplier()
                if (transport != null) {
                    ShortCircuitResult(handled = true, value = transport)
                } else {
                    ShortCircuitResult(handled = false, value = null)
                }
            }
            returnType == Void.TYPE -> ShortCircuitResult(handled = true, value = null)
            else -> ShortCircuitResult(handled = false, value = null)
        }
    }
}
