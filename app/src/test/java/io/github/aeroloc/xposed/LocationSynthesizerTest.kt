package io.github.aeroloc.xposed

import io.github.aeroloc.xposed.hook.LocationSynthesizer
import io.github.aeroloc.xposed.hook.PhoneHooks
import io.github.aeroloc.xposed.hook.SystemServerHooks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocationSynthesizerTest {

    @Before
    fun setUp() {
        LocationSynthesizer.clearJitterCacheForTesting()
    }

    @After
    fun tearDown() {
        LocationSynthesizer.clearJitterCacheForTesting()
    }

    @Test
    fun jitterOffset_isStableWithin1500msBucket_andRotatesOnNextBucket() {
        val first = LocationSynthesizer.resolveJitterOffset(
            jitterEnabled = true,
            provider = "gps",
            packageName = "com.example.maps",
            nowMs = 3_000L
        )
        val sameBucket = LocationSynthesizer.resolveJitterOffset(
            jitterEnabled = true,
            provider = "gps",
            packageName = "com.example.maps",
            nowMs = 4_499L
        )
        assertEquals("Bucket should match within 1500ms window", first.bucket, sameBucket.bucket)
        assertEquals(first.latJitter, sameBucket.latJitter, 0.0)
        assertEquals(first.lngJitter, sameBucket.lngJitter, 0.0)
        assertEquals(first.altJitter, sameBucket.altJitter, 0.0)
        assertEquals(first.accJitter, sameBucket.accJitter, 0f)

        val nextBucket = LocationSynthesizer.resolveJitterOffset(
            jitterEnabled = true,
            provider = "gps",
            packageName = "com.example.maps",
            nowMs = 4_500L
        )
        assertNotEquals("Bucket should advance at 1500ms boundary", first.bucket, nextBucket.bucket)
        assertTrue(nextBucket.latJitter in -0.000014..0.000014)
        assertTrue(nextBucket.lngJitter in -0.000014..0.000014)
        assertTrue(nextBucket.altJitter in -0.6..0.6)
        assertTrue(nextBucket.accJitter in 0f..3.5f)
    }

    @Test
    fun jitterOffset_disabledReturnsExactZeroes() {
        val zero = LocationSynthesizer.resolveJitterOffset(
            jitterEnabled = false,
            provider = "gps",
            packageName = "com.example.maps",
            nowMs = 10_000L
        )
        assertEquals(0.0, zero.latJitter, 0.0)
        assertEquals(0.0, zero.lngJitter, 0.0)
        assertEquals(0.0, zero.altJitter, 0.0)
        assertEquals(0f, zero.accJitter, 0f)
    }

    @Test
    fun hookIds_areFullyQualifiedWithDeclaringClassAndParamNames() {
        val method = String::class.java.getDeclaredMethod("substring", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        val ctor = String::class.java.getDeclaredConstructor(String::class.java)
        val sysId = SystemServerHooks.hookIdFor(method)
        val sysCtorId = SystemServerHooks.hookIdFor(ctor)
        val phoneId = PhoneHooks.hookIdFor(method)
        assertEquals("aeroloc:sys:java.lang.String#substring(int,int)", sysId)
        assertEquals("aeroloc:sys:java.lang.String#<init>(java.lang.String)", sysCtorId)
        assertEquals("aeroloc:phone:java.lang.String#substring(int,int)", phoneId)
    }
}
