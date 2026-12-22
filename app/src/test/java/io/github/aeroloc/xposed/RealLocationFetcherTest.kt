package io.github.aeroloc.xposed

import android.location.LocationManager
import io.github.aeroloc.xposed.model.LatLng
import io.github.aeroloc.xposed.model.RealLocationFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RealLocationFetcherTest {

    private val beijingMock = LatLng(39.904200, 116.407400)
    private val tokyoOldMock = LatLng(35.658581, 139.745433)
    private val shanghaiReal = LatLng(31.230416, 121.473701)

    private fun sample(
        coord: LatLng,
        provider: String,
        elapsedNanos: Long,
        wallMs: Long = 10_000L,
        isMock: Boolean = false
    ): RealLocationFetcher.CandidateSample {
        return RealLocationFetcher.CandidateSample(
            fix = RealLocationFetcher.RealLocationFix(
                latitude = coord.lat,
                longitude = coord.lng,
                altitude = 12.0,
                accuracyMeters = 8.0f,
                provider = provider
            ),
            elapsedRealtimeNanos = elapsedNanos,
            wallTimeMs = wallMs,
            isMock = isMock
        )
    }

    @Test
    fun evaluateLiveCandidate_rejectsStaleAndMockFlaggedLocations() {
        val startNanos = 100_000_000_000L
        val startWall = 50_000L

        // Pre-request cached fix (2 seconds older than request start) must be rejected
        val staleFix = sample(
            coord = shanghaiReal,
            provider = LocationManager.FUSED_PROVIDER,
            elapsedNanos = startNanos - 2_000_000_000L,
            wallMs = startWall - 2_000L
        )
        assertEquals(
            RealLocationFetcher.LiveCandidateDecision.REJECT,
            RealLocationFetcher.evaluateLiveCandidate(
                sample = staleFix,
                requestStartElapsedNanos = startNanos,
                requestStartWallMs = startWall,
                avoidMockCoords = listOf(beijingMock),
                spoofingActive = true
            )
        )

        // Mock-flagged fix must be rejected even if fresh
        val mockFlagged = sample(
            coord = shanghaiReal,
            provider = LocationManager.GPS_PROVIDER,
            elapsedNanos = startNanos + 500_000_000L,
            wallMs = startWall + 500L,
            isMock = true
        )
        assertEquals(
            RealLocationFetcher.LiveCandidateDecision.REJECT,
            RealLocationFetcher.evaluateLiveCandidate(
                sample = mockFlagged,
                requestStartElapsedNanos = startNanos,
                requestStartWallMs = startWall,
                avoidMockCoords = emptyList(),
                spoofingActive = false
            )
        )
    }

    @Test
    fun evaluateLiveCandidate_defersNearMockNlpEchoesAndAcceptsRealOrHardwareGpsImmediately() {
        val startNanos = 100_000_000_000L
        val startWall = 50_000L
        val avoid = listOf(beijingMock, tokyoOldMock)

        // Re-stamped fused echo landing on current mock coordinate -> defer
        val fusedCurrentMockEcho = sample(
            coord = LatLng(beijingMock.lat + 0.00005, beijingMock.lng),
            provider = LocationManager.FUSED_PROVIDER,
            elapsedNanos = startNanos + 80_000_000L,
            wallMs = startWall + 80L
        )
        assertEquals(
            RealLocationFetcher.LiveCandidateDecision.DEFER_NEAR_MOCK,
            RealLocationFetcher.evaluateLiveCandidate(
                sample = fusedCurrentMockEcho,
                requestStartElapsedNanos = startNanos,
                requestStartWallMs = startWall,
                avoidMockCoords = avoid,
                spoofingActive = true
            )
        )

        // Re-stamped network echo landing on previous mock coordinate -> defer
        val networkOldMockEcho = sample(
            coord = tokyoOldMock,
            provider = LocationManager.NETWORK_PROVIDER,
            elapsedNanos = startNanos + 120_000_000L,
            wallMs = startWall + 120L
        )
        assertEquals(
            RealLocationFetcher.LiveCandidateDecision.DEFER_NEAR_MOCK,
            RealLocationFetcher.evaluateLiveCandidate(
                sample = networkOldMockEcho,
                requestStartElapsedNanos = startNanos,
                requestStartWallMs = startWall,
                avoidMockCoords = avoid,
                spoofingActive = true
            )
        )

        // Fresh network fix at real Shanghai position -> accept immediately
        val networkReal = sample(
            coord = shanghaiReal,
            provider = LocationManager.NETWORK_PROVIDER,
            elapsedNanos = startNanos + 900_000_000L,
            wallMs = startWall + 900L
        )
        assertEquals(
            RealLocationFetcher.LiveCandidateDecision.ACCEPT_IMMEDIATELY,
            RealLocationFetcher.evaluateLiveCandidate(
                sample = networkReal,
                requestStartElapsedNanos = startNanos,
                requestStartWallMs = startWall,
                avoidMockCoords = avoid,
                spoofingActive = true
            )
        )

        // Fresh hardware GPS fix is trusted immediately even if user physically stands at mocked point
        val hardwareGps = sample(
            coord = beijingMock,
            provider = LocationManager.GPS_PROVIDER,
            elapsedNanos = startNanos + 1_200_000_000L,
            wallMs = startWall + 1_200L
        )
        assertEquals(
            RealLocationFetcher.LiveCandidateDecision.ACCEPT_IMMEDIATELY,
            RealLocationFetcher.evaluateLiveCandidate(
                sample = hardwareGps,
                requestStartElapsedNanos = startNanos,
                requestStartWallMs = startWall,
                avoidMockCoords = avoid,
                spoofingActive = true
            )
        )
    }

    @Test
    fun selectFallbackLastKnown_neverReturnsPoisonedMockCacheAndPrefersHardwareGps() {
        val avoid = listOf(beijingMock, tokyoOldMock)

        // Only poisoned mock caches available while spoofing active -> return null instead of jumping to old mock
        val onlyPoisoned = listOf(
            sample(beijingMock, LocationManager.FUSED_PROVIDER, 90_000_000_000L),
            sample(tokyoOldMock, LocationManager.NETWORK_PROVIDER, 95_000_000_000L)
        )
        assertNull(
            RealLocationFetcher.selectFallbackLastKnown(
                samples = onlyPoisoned,
                avoidMockCoords = avoid,
                spoofingActive = true
            )
        )

        // Unpoisoned GPS + newer network fix -> prefers GPS over network/fused
        val mixed = listOf(
            sample(beijingMock, LocationManager.FUSED_PROVIDER, 99_000_000_000L),
            sample(LatLng(31.235, 121.480), LocationManager.NETWORK_PROVIDER, 98_000_000_000L),
            sample(shanghaiReal, LocationManager.GPS_PROVIDER, 80_000_000_000L)
        )
        val selected = RealLocationFetcher.selectFallbackLastKnown(
            samples = mixed,
            avoidMockCoords = avoid,
            spoofingActive = true
        )
        assertEquals(LocationManager.GPS_PROVIDER, selected?.provider)
        assertEquals(shanghaiReal.lat, selected!!.latitude, 1e-6)
        assertEquals(shanghaiReal.lng, selected.longitude, 1e-6)
    }
}
