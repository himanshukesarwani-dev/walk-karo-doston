package com.traillog.steps

import com.traillog.steps.data.AppUpdateManager
import com.traillog.steps.data.DailyStepEntry
import com.traillog.steps.data.LeaderboardEntry
import com.traillog.steps.data.LiveWalkSnapshot
import com.traillog.steps.data.PermissionReadiness
import com.traillog.steps.data.ReleaseUpdateInfo
import com.traillog.steps.data.RouteLapAnalyzer
import com.traillog.steps.data.RoutePoint
import com.traillog.steps.data.SocialGroup
import com.traillog.steps.data.StepMetricsCalculator
import com.traillog.steps.data.StepRepository
import com.traillog.steps.data.SupabaseSyncClient
import com.traillog.steps.data.WalkBreak
import com.traillog.steps.data.WalkSession
import com.traillog.steps.data.WalkTag
import com.traillog.steps.sensor.AccelerometerStepDetector
import com.traillog.steps.sensor.AutoWalkTracker
import com.traillog.steps.sensor.HumanStepFilter
import com.traillog.steps.ui.StepsViewModel
import com.traillog.steps.ui.components.computeClampedMapBounds
import java.time.LocalDate
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingAccuracyTest {

    @Test
    fun firstHardwareReadingSetsBaselineWithoutSpuriousJump() {
        val delta = StepRepository.computeHardwareStepDelta(
            totalStepsSinceBoot = 4820f,
            lastRecordedSensor = -1f,
            currentBootEpochMs = 1_700_000_000_000L,
            savedBootEpochMs = -1L
        )
        assertEquals(0, delta)
    }

    @Test
    fun sameBootSensorDeltaCountsExactSteps() {
        val bootMs = 1_700_000_000_000L
        val delta = StepRepository.computeHardwareStepDelta(
            totalStepsSinceBoot = 1543f,
            lastRecordedSensor = 1200f,
            currentBootEpochMs = bootMs + 400L,
            savedBootEpochMs = bootMs
        )
        assertEquals(343, delta)
    }

    @Test
    fun rebootDetectedByBootEpochShiftResetsCleanlyToPostBootCount() {
        val delta = StepRepository.computeHardwareStepDelta(
            totalStepsSinceBoot = 820f,
            lastRecordedSensor = 500f,
            currentBootEpochMs = 1_700_050_000_000L,
            savedBootEpochMs = 1_700_000_000_000L
        )
        assertEquals(820, delta)
    }

    @Test
    fun sensorResetLowerThanLastCountsPostBootSteps() {
        val bootMs = 1_700_000_000_000L
        val delta = StepRepository.computeHardwareStepDelta(
            totalStepsSinceBoot = 215f,
            lastRecordedSensor = 9420f,
            currentBootEpochMs = bootMs,
            savedBootEpochMs = bootMs
        )
        assertEquals(215, delta)
    }

    @Test
    fun indoorMultipathTeleportWalkIsRejected() {
        // Simulates 156 steps inside a building with 370m of GPS multipath jump
        val pts = listOf(
            RoutePoint(25.4480, 81.8320, 1000L, 12f),
            RoutePoint(25.4485, 81.8326, 4000L, 14f),
            RoutePoint(25.4491, 81.8331, 7000L, 15f),
            RoutePoint(25.4487, 81.8324, 10000L, 12f),
            RoutePoint(25.4482, 81.8328, 13000L, 14f),
            RoutePoint(25.4488, 81.8333, 16000L, 13f)
        )
        assertFalse(
            AutoWalkTracker.isGenuineOutdoorWalk(
                points = pts,
                steps = 156,
                distanceMeters = 370.0
            )
        )
    }

    @Test
    fun indoorPacingWithinApartmentIsRejected() {
        // High step count (350 steps) pacing inside a 15m apartment
        val pts = listOf(
            RoutePoint(25.44800, 81.83200, 1000L, 10f),
            RoutePoint(25.44808, 81.83206, 4000L, 10f),
            RoutePoint(25.44802, 81.83210, 7000L, 10f),
            RoutePoint(25.44810, 81.83204, 10000L, 10f),
            RoutePoint(25.44801, 81.83208, 13000L, 10f),
            RoutePoint(25.44809, 81.83202, 16000L, 10f)
        )
        assertFalse(
            AutoWalkTracker.isGenuineOutdoorWalk(
                points = pts,
                steps = 350,
                distanceMeters = 180.0
            )
        )
    }

    @Test
    fun genuineOutdoorParkWalkPassesAllChecks() {
        val pts = listOf(
            RoutePoint(25.4510, 81.8400, 1000L, 6f),
            RoutePoint(25.4525, 81.8402, 60000L, 5f),
            RoutePoint(25.4545, 81.8415, 180000L, 5f),
            RoutePoint(25.4538, 81.8435, 300000L, 6f),
            RoutePoint(25.4518, 81.8425, 420000L, 5f),
            RoutePoint(25.4511, 81.8404, 540000L, 5f)
        )
        assertTrue(
            AutoWalkTracker.isGenuineOutdoorWalk(
                points = pts,
                steps = 4513,
                distanceMeters = 3840.0
            )
        )
    }

    @Test
    fun segmentConsistencyRejectsGpsJumpWithLowSteps() {
        assertFalse(AutoWalkTracker.isStepConsistentSegment(distM = 180.0, stepsDelta = 8))
        assertTrue(AutoWalkTracker.isStepConsistentSegment(distM = 90.0, stepsDelta = 95))
    }

    @Test
    fun rhythmicHumanWalkCommitsAllInitialStepsWithoutLoss() {
        val filter = HumanStepFilter()
        val uptimeBase = 500_000L
        val wallBase = 1_797_000_000_000L
        var committed = 0

        // Simulate 6 human walking steps ~550ms apart, counter batching every 2 steps
        for (i in 0 until 6) {
            val uptimeMs = uptimeBase + i * 550L
            val wallMs = wallBase + i * 550L
            filter.onDetectorStep(uptimeMs, wallMs)
            if (i % 2 == 1) {
                committed += filter.filterCounterDelta(2, wallMs, hasStepDetector = true)
            }
        }
        assertEquals(6, committed)
        assertTrue(filter.recentStepsPerSecond(wallBase + 3_000L) > 0.5)

        // Subsequent steps commit immediately
        filter.onDetectorStep(uptimeBase + 6 * 550L, wallBase + 6 * 550L)
        assertEquals(1, filter.filterCounterDelta(1, wallBase + 6 * 550L, hasStepDetector = true))
    }

    @Test
    fun erraticBikeBumpsAreRejectedAndExpireWithoutLeakingSteps() {
        val filter = HumanStepFilter()
        val intervals = listOf(180L, 310L, 1_450L, 260L, 1_900L, 390L, 220L)
        var uptimeMs = 100_000L
        var wallMs = 1_797_000_100_000L
        var committed = 0

        filter.onDetectorStep(uptimeMs, wallMs)
        for (dt in intervals) {
            uptimeMs += dt
            wallMs += dt
            filter.onDetectorStep(uptimeMs, wallMs)
            committed += filter.filterCounterDelta(1, wallMs, hasStepDetector = true)
        }
        assertEquals(0, committed)

        // After pending expiry (> 9s idle), stale bumps are cleared
        assertEquals(0, filter.filterCounterDelta(0, wallMs + 10_000L, hasStepDetector = true))
    }

    @Test
    fun isolatedPocketShakesNeverCommitInFallbackMode() {
        val filter = HumanStepFilter()
        val wallBase = 1_797_000_200_000L
        assertEquals(0, filter.filterCounterDelta(3, wallBase, hasStepDetector = false))
        // Still 0 after expiry even if another isolated 2-bump shake occurs later
        assertEquals(0, filter.filterCounterDelta(2, wallBase + 12_000L, hasStepDetector = false))
    }

    @Test
    fun briefCrosswalkPauseKeepsVerifiedGait() {
        val filter = HumanStepFilter()
        var uptimeMs = 200_000L
        var wallMs = 1_797_000_300_000L
        for (i in 0 until 6) {
            uptimeMs += 520L
            wallMs += 520L
            filter.onDetectorStep(uptimeMs, wallMs)
        }
        assertEquals(6, filter.filterCounterDelta(6, wallMs, hasStepDetector = true))

        // Pause 3.5 seconds at a crosswalk (< VERIFIED_GRACE_MS = 5s)
        uptimeMs += 3_500L
        wallMs += 3_500L
        assertEquals(2, filter.filterCounterDelta(2, wallMs, hasStepDetector = true))
    }

    @Test
    fun universalQrInviteUrlExtractsCleanCode() {
        val group = SocialGroup(id = "1", name = "Morning Crew", inviteCode = "K9P4MX", memberCount = 1)
        val qrUrl = SupabaseSyncClient.buildQrPayload(group)
        assertTrue(qrUrl.startsWith("https://himanshukesarwani-dev.github.io/walk-karo-doston/join/?code="))
        assertEquals("K9P4MX", SupabaseSyncClient.extractInviteCode(qrUrl))
        assertEquals("K9P4MX", SupabaseSyncClient.extractInviteCode("traillog://join/k9p4mx"))
        assertEquals("K9P4MX", SupabaseSyncClient.extractInviteCode("k9p4mx"))
    }

    @Test
    fun fiveMinuteBreakInSameParkContinuesExistingWalk() {
        val baseEnd = 1_797_100_000_000L
        val parkWalk = WalkSession(
            id = 42L,
            date = "2026-12-13",
            title = "Morning Walk",
            startTimeMs = baseEnd - 25 * 60_000L,
            endTimeMs = baseEnd,
            steps = 2200,
            distanceMeters = 1650.0,
            points = listOf(
                RoutePoint(12.9760, 77.5920, baseEnd - 20 * 60_000L, 5f),
                RoutePoint(12.9772, 77.5935, baseEnd - 10 * 60_000L, 5f),
                RoutePoint(12.9764, 77.5924, baseEnd, 5f)
            )
        )

        // Resuming 5 minutes later ~45m away inside the same park -> continues same walk
        assertTrue(
            AutoWalkTracker.isSameParkContinuation(
                previous = parkWalk,
                candidateDate = "2026-12-13",
                candidateStartMs = baseEnd + 5 * 60_000L,
                candidateLat = 12.9767,
                candidateLng = 77.5926
            )
        )

        // Walking 600m away in another neighborhood 10 min later -> starts a new walk
        assertFalse(
            AutoWalkTracker.isSameParkContinuation(
                previous = parkWalk,
                candidateDate = "2026-12-13",
                candidateStartMs = baseEnd + 10 * 60_000L,
                candidateLat = 12.9825,
                candidateLng = 77.5980
            )
        )

        // Returning to the same park 2 hours later -> starts a new walk
        assertFalse(
            AutoWalkTracker.isSameParkContinuation(
                previous = parkWalk,
                candidateDate = "2026-12-13",
                candidateStartMs = baseEnd + 2 * 60 * 60_000L,
                candidateLat = 12.9765,
                candidateLng = 77.5925
            )
        )
    }

    @Test
    fun outdoorGhatStairsWithClearGpsPassesCompactRule() {
        // Walking back and forth across ~28m of outdoor ghat stairs with 340 vertical steps
        // under crisp open-sky GPS (5-6m accuracy) should map cleanly.
        val pts = listOf(
            RoutePoint(25.30600, 83.01000, 1_000L, 5f),
            RoutePoint(25.30612, 83.01012, 15_000L, 6f),
            RoutePoint(25.30624, 83.01020, 30_000L, 5f),
            RoutePoint(25.30610, 83.01009, 45_000L, 6f),
            RoutePoint(25.30602, 83.01001, 60_000L, 5f)
        )
        assertTrue(
            AutoWalkTracker.isGenuineOutdoorWalk(
                points = pts,
                steps = 340,
                distanceMeters = 78.0
            )
        )
    }

    @Test
    fun compactRoomUnder22mRemainsRejectedEvenWithGoodAccuracy() {
        val pts = listOf(
            RoutePoint(25.30600, 83.01000, 1_000L, 6f),
            RoutePoint(25.30608, 83.01005, 10_000L, 6f),
            RoutePoint(25.30601, 83.01002, 20_000L, 6f),
            RoutePoint(25.30609, 83.01004, 30_000L, 6f)
        )
        assertFalse(
            AutoWalkTracker.isGenuineOutdoorWalk(
                points = pts,
                steps = 320,
                distanceMeters = 75.0
            )
        )
    }

    @Test
    fun repeatingParkCirclesDetectsExactRoundsAndSegments() {
        // 3 full circles around a ~90m-radius park track (~565m per lap), 12 samples per lap
        val centerLat = 12.9760
        val centerLng = 77.5920
        val radiusLat = 0.00081 // ~90m
        val radiusLng = 0.00083 // ~90m
        val pts = mutableListOf<RoutePoint>()
        var ts = 1_797_500_000_000L
        val stepsPerLap = 16
        for (lap in 0 until 3) {
            for (k in 0 until stepsPerLap) {
                val angle = (2.0 * Math.PI * k) / stepsPerLap
                pts.add(
                    RoutePoint(
                        lat = centerLat + radiusLat * sin(angle),
                        lng = centerLng + radiusLng * cos(angle),
                        timestampMs = ts,
                        accuracyM = 5f
                    )
                )
                ts += 15_000L
            }
        }
        // Final closure point back at start of circle
        pts.add(RoutePoint(centerLat, centerLng + radiusLng, ts, 5f))

        val summary = RouteLapAnalyzer.analyze(pts)
        assertEquals(3, summary.completedRounds)
        assertEquals(3, summary.laps.size)
        assertTrue(summary.laps.all { it.isComplete && it.distanceMeters > 450.0 })
    }

    @Test
    fun approachWalkIntoParkThenThreeCirclesStillDetectsThreeRounds() {
        val centerLat = 12.9760
        val centerLng = 77.5920
        val radiusLat = 0.00081
        val radiusLng = 0.00083
        val pts = mutableListOf<RoutePoint>()
        var ts = 1_797_500_000_000L

        // 150m approach walk from street to park track entry (centerLat, centerLng + radiusLng)
        for (i in 4 downTo 1) {
            pts.add(RoutePoint(centerLat, centerLng + radiusLng + i * 0.00034, ts, 6f))
            ts += 10_000L
        }
        for (lap in 0 until 3) {
            for (k in 0 until 16) {
                val angle = (2.0 * Math.PI * k) / 16
                pts.add(
                    RoutePoint(
                        lat = centerLat + radiusLat * sin(angle),
                        lng = centerLng + radiusLng * cos(angle),
                        timestampMs = ts,
                        accuracyM = 5f
                    )
                )
                ts += 15_000L
            }
        }
        pts.add(RoutePoint(centerLat, centerLng + radiusLng, ts, 5f))

        val summary = RouteLapAnalyzer.analyze(pts)
        assertEquals(3, summary.completedRounds)
    }

    @Test
    fun straightPointToPointWalkDoesNotCountFalseRounds() {
        val pts = (0 until 12).map { i ->
            RoutePoint(12.9700 + i * 0.0004, 77.5900 + i * 0.0002, 1_000L + i * 15_000L, 6f)
        }
        val summary = RouteLapAnalyzer.analyze(pts)
        assertEquals(0, summary.completedRounds)
        assertEquals(1, summary.laps.size)
    }

    @Test
    fun overviewUsesRollingLastSevenDaysNotCalendarWeek() {
        val today = LocalDate.of(2026, 12, 17) // Thursday
        val entries = listOf(
            DailyStepEntry("2026-12-09", 4000, "", WalkTag.NONE, ""),
            DailyStepEntry("2026-12-11", 5000, "", WalkTag.NONE, ""),
            DailyStepEntry("2026-12-14", 6000, "", WalkTag.NONE, ""),
            DailyStepEntry("2026-12-17", 7000, "", WalkTag.NONE, "")
        )
        val windows = StepsViewModel.buildRollingSevenDaySummaries(
            entriesList = entries,
            walksList = emptyList(),
            goal = 8000,
            today = today
        )
        assertEquals(2, windows.size)
        val latest = windows[0]
        assertEquals("Last 7 Days", latest.label)
        assertEquals(LocalDate.of(2026, 12, 11), latest.weekStart)
        assertEquals(LocalDate.of(2026, 12, 17), latest.weekEnd)
        assertEquals(18_000, latest.totalSteps)

        val prior = windows[1]
        assertEquals("Prior 7 Days", prior.label)
        assertEquals(LocalDate.of(2026, 12, 4), prior.weekStart)
        assertEquals(LocalDate.of(2026, 12, 10), prior.weekEnd)
        assertEquals(4_000, prior.totalSteps)
    }

    @Test
    fun streakRequiresHittingDailyGoalEveryConsecutiveDay() {
        val today = LocalDate.of(2026, 12, 17)
        val goal = 8_000
        val entries = listOf(
            // Earlier 2-day goal streak (Dec 12..13), Dec 14 missed (6k < 8k goal)
            DailyStepEntry("2026-12-12", 9_200, "", WalkTag.NONE, ""),
            DailyStepEntry("2026-12-13", 8_100, "", WalkTag.NONE, ""),
            DailyStepEntry("2026-12-14", 6_000, "", WalkTag.NONE, ""),
            // Current 3-day goal streak ending today (Dec 15..17)
            DailyStepEntry("2026-12-15", 8_050, "", WalkTag.NONE, ""),
            DailyStepEntry("2026-12-16", 10_400, "", WalkTag.NONE, ""),
            DailyStepEntry("2026-12-17", 8_300, "", WalkTag.NONE, "")
        )
        val stats = StepsViewModel.computeGoalStreakStats(entries, goal, today)
        assertEquals(3, stats.currentStreak)
        assertEquals(3, stats.bestStreak)
        assertTrue(stats.todayActive)
    }

    @Test
    fun pendingGoalTodayPreservesYesterdayGoalStreak() {
        val today = LocalDate.of(2026, 12, 17)
        val goal = 8_000
        val entries = listOf(
            DailyStepEntry("2026-12-15", 8_500, "", WalkTag.NONE, ""),
            DailyStepEntry("2026-12-16", 9_100, "", WalkTag.NONE, ""),
            // Walked 3,500 steps today (below 8k daily goal), so today does not increment yet
            DailyStepEntry("2026-12-17", 3_500, "", WalkTag.NONE, "")
        )
        val stats = StepsViewModel.computeGoalStreakStats(entries, goal, today)
        assertEquals(2, stats.currentStreak)
        assertEquals(2, stats.bestStreak)
        assertFalse(stats.todayActive)
    }

    @Test
    fun walkingBelowGoalWithoutYesterdayGoalGivesZeroStreak() {
        val today = LocalDate.of(2026, 12, 17)
        val entries = listOf(
            DailyStepEntry("2026-12-16", 5_400, "", WalkTag.NONE, ""),
            DailyStepEntry("2026-12-17", 4_200, "", WalkTag.NONE, "")
        )
        val stats = StepsViewModel.computeGoalStreakStats(entries, 8_000, today)
        assertEquals(0, stats.currentStreak)
        assertFalse(stats.todayActive)
    }

    @Test
    fun collectRoutesForWindowIncludesLiveWalkAndAvoidsResumedDuplicate() {
        val today = "2026-12-17"
        val pts = listOf(
            RoutePoint(12.971, 77.591, 1_000L, 5f),
            RoutePoint(12.972, 77.592, 10_000L, 5f)
        )
        val walks = listOf(
            WalkSession(10L, "2026-12-16", "Yesterday Walk", 100L, 500L, 900, 700.0, pts),
            WalkSession(11L, today, "Morning Walk", 1_000L, 2_000L, 1200, 950.0, pts),
            WalkSession(12L, today, "Afternoon Resumed", 3_000L, 4_000L, 600, 480.0, pts)
        )
        val live = LiveWalkSnapshot(
            isRecording = true,
            resumingWalkId = 12L,
            startTimeMs = 3_000L,
            steps = 850,
            distanceMeters = 680.0,
            points = pts
        )

        val collected = SupabaseSyncClient.collectRoutesForWindow(
            deviceId = "dev-1",
            displayName = "Aarav",
            walks = walks,
            liveWalk = live,
            startDate = "2026-12-17",
            endDate = "2026-12-17",
            today = today
        )

        assertEquals(2, collected.size)
        val liveEntry = collected.first()
        assertEquals(12L, liveEntry.remoteId)
        assertTrue(liveEntry.isLive)
        assertEquals("Afternoon Resumed", liveEntry.title)
        assertEquals(850, liveEntry.steps)
        assertEquals(11L, collected[1].remoteId)
        assertFalse(collected[1].isLive)
    }

    @Test
    fun downsampleRoutePointsPreservesEndpointsAndRespectsMaxCount() {
        val pts = (0 until 400).map { idx ->
            RoutePoint(12.97 + idx * 0.0001, 77.59 + idx * 0.0001, idx * 1_000L, 5f)
        }
        val sampled = SupabaseSyncClient.downsampleRoutePoints(pts, 160)
        assertEquals(160, sampled.size)
        assertEquals(pts.first(), sampled.first())
        assertEquals(pts.last(), sampled.last())
    }

    @Test
    fun walkWithFortyFiveWalkTwentyFiveBreakFortyFiveWalkCountsNinetyMinutes() {
        val minMs = 60_000L
        val t0 = 1_797_500_000_000L
        val firstEnd = t0 + 45 * minMs
        val secondStart = firstEnd + 25 * minMs
        val secondEnd = secondStart + 45 * minMs

        val seg1Pts = (0..45 step 5).map { m ->
            RoutePoint(12.9750 + m * 0.0005, 77.5910, t0 + m * minMs, 5f)
        }
        val firstWalk = WalkSession(
            id = 7L,
            date = "2026-12-17",
            title = "Morning Walk",
            startTimeMs = t0,
            endTimeMs = firstEnd,
            steps = 4500,
            distanceMeters = 3300.0,
            points = seg1Pts
        )
        val mergedBreaks = AutoWalkTracker.mergeResumedWalkBreaks(firstWalk, secondStart)
        val seg2Pts = (0..45 step 5).map { m ->
            RoutePoint(seg1Pts.last().lat + 0.0001 + m * 0.0005, 77.5910, secondStart + m * minMs, 5f)
        }
        val fullWalk = firstWalk.copy(
            endTimeMs = secondEnd,
            steps = 9000,
            distanceMeters = 6600.0,
            points = seg1Pts + seg2Pts,
            breaks = mergedBreaks
        )

        assertEquals(1, fullWalk.effectiveBreaks.size)
        assertEquals(25 * minMs, fullWalk.totalBreakMs)
        assertEquals(115 * minMs, fullWalk.elapsedSpanMs)
        assertEquals(90 * minMs, fullWalk.durationMs)
        assertEquals(seg1Pts.last().lat, fullWalk.effectiveBreaks.first().lat!!, 1e-6)
    }

    @Test
    fun stationaryPointGapFallbackDetectsBreakWithoutExplicitList() {
        val minMs = 60_000L
        val t0 = 1_797_500_000_000L
        val tBreakStart = t0 + 30 * minMs
        val tBreakEnd = tBreakStart + 20 * minMs
        val tEnd = tBreakEnd + 30 * minMs
        val seg1 = (0..30 step 5).map { m ->
            RoutePoint(12.9750 + m * 0.0005, 77.5910, t0 + m * minMs, 5f)
        }
        val seg2 = (0..30 step 5).map { m ->
            RoutePoint(seg1.last().lat + 0.0001 + m * 0.0005, 77.5910, tBreakEnd + m * minMs, 5f)
        }
        val pts = seg1 + seg2
        val walk = WalkSession(
            id = 9L,
            date = "2026-12-17",
            title = "Evening Walk",
            startTimeMs = t0,
            endTimeMs = tEnd,
            steps = 6000,
            distanceMeters = 4500.0,
            points = pts,
            breaks = emptyList()
        )

        assertEquals(1, walk.effectiveBreaks.size)
        assertEquals(20 * minMs, walk.totalBreakMs)
        assertEquals(60 * minMs, walk.durationMs)
    }

    @Test
    fun goalDialSpecMapsAndClampsTicksDecreasingLeftIncreasingRight() {
        val idx5k = com.traillog.steps.ui.screens.GoalDialSpec.nearestIndexForGoal(5000)
        val idx6k = com.traillog.steps.ui.screens.GoalDialSpec.nearestIndexForGoal(6000)
        val idx8k = com.traillog.steps.ui.screens.GoalDialSpec.nearestIndexForGoal(8000)

        assertTrue(idx5k < idx6k && idx6k < idx8k)
        assertEquals(5000, com.traillog.steps.ui.screens.GoalDialSpec.stepsForIndex(idx5k))
        assertEquals(6000, com.traillog.steps.ui.screens.GoalDialSpec.stepsForIndex(idx6k))
        assertEquals(8000, com.traillog.steps.ui.screens.GoalDialSpec.stepsForIndex(idx8k))

        // Rounding to nearest 250-step tick and clamping bounds
        val idxRounded = com.traillog.steps.ui.screens.GoalDialSpec.nearestIndexForGoal(8150)
        assertEquals(8250, com.traillog.steps.ui.screens.GoalDialSpec.stepsForIndex(idxRounded))
        assertEquals(500, com.traillog.steps.ui.screens.GoalDialSpec.stepsForIndex(
            com.traillog.steps.ui.screens.GoalDialSpec.nearestIndexForGoal(100)
        ))
        assertEquals(30_000, com.traillog.steps.ui.screens.GoalDialSpec.stepsForIndex(
            com.traillog.steps.ui.screens.GoalDialSpec.nearestIndexForGoal(50_000)
        ))
        assertEquals("8k", com.traillog.steps.ui.screens.GoalDialSpec.majorLabelForSteps(8000))
        assertEquals(null, com.traillog.steps.ui.screens.GoalDialSpec.majorLabelForSteps(8250))
    }

    @Test
    fun routeEndpointColorsUseGreenStartAndRedEnd() {
        assertEquals("#22C55E", com.traillog.steps.ui.components.routeStartDotHex(isDark = true))
        assertEquals("#16A34A", com.traillog.steps.ui.components.routeStartDotHex(isDark = false))
        assertEquals("#EF4444", com.traillog.steps.ui.components.routeEndDotHex(isDark = true))
        assertEquals("#DC2626", com.traillog.steps.ui.components.routeEndDotHex(isDark = false))
    }

    @Test
    fun accelerometerFallbackCountsRhythmicWalkingAndIgnoresIdleOrSingleBump() {
        val detector = AccelerometerStepDetector()
        var ts = 10_000L
        var now = 1_797_600_000_000L

        // Prime gravity baseline at ~9.81 m/s^2
        repeat(15) {
            ts += 50L
            now += 50L
            assertEquals(0, detector.onAccelerometerSample(0f, 9.81f, 0f, ts, now))
        }

        // Single isolated bump followed by a pause never commits steps
        ts += 100L; now += 100L
        detector.onAccelerometerSample(0f, 15.0f, 0f, ts, now)
        ts += 100L; now += 100L
        assertEquals(0, detector.onAccelerometerSample(0f, 9.81f, 0f, ts, now))
        ts += 10_000L; now += 10_000L

        // Sustained 2 Hz rhythmic stride waveform (~500ms step interval, 12 steps)
        var counted = 0
        for (step in 1..12) {
            ts += 350L; now += 350L
            counted += detector.onAccelerometerSample(0f, 14.5f, 0f, ts, now)
            ts += 150L; now += 150L
            counted += detector.onAccelerometerSample(0f, 9.5f, 0f, ts, now)
        }
        assertEquals(12, counted)
    }

    @Test
    fun calendarSelectedDateLabelKeepsTodayOnlyAndFormatsAllOtherDatesCleanly() {
        val today = LocalDate.of(2026, 12, 17)
        assertEquals(
            "Today · Dec 17",
            com.traillog.steps.ui.screens.formatCalendarSelectedDateLabel(today, today)
        )
        assertEquals(
            "Dec 16, 2026",
            com.traillog.steps.ui.screens.formatCalendarSelectedDateLabel(today.minusDays(1), today)
        )
        assertEquals(
            "Dec 15, 2026",
            com.traillog.steps.ui.screens.formatCalendarSelectedDateLabel(today.minusDays(2), today)
        )
    }

    @Test
    fun monthGoalSummaryCountsHitAndMissedDaysUpToToday() {
        val today = LocalDate.of(2026, 12, 17)
        val dec = java.time.YearMonth.of(2026, 12)
        val entries = (1..17).map { d ->
            DailyStepEntry(
                date = dec.atDay(d).toString(),
                steps = if (d <= 10) 8500 else 5000,
                note = "",
                tag = WalkTag.NONE,
                updatedAt = ""
            )
        }.associateBy { it.date }

        val decSummary = com.traillog.steps.ui.screens.computeMonthGoalSummary(dec, entries, 8000, today)
        assertEquals(17, decSummary.elapsedDays)
        assertEquals(10, decSummary.goalsHit)
        assertEquals(6, decSummary.goalsMissed)

        val nov = java.time.YearMonth.of(2026, 11)
        val novSummary = com.traillog.steps.ui.screens.computeMonthGoalSummary(nov, emptyMap(), 8000, today)
        assertEquals(30, novSummary.elapsedDays)
        assertEquals(0, novSummary.goalsHit)
        assertEquals(30, novSummary.goalsMissed)
    }

    @Test
    fun leaderboardHydrationForcesOwnRowToMatchLocalTodayStepsAndResorts() {
        val today = LocalDate.of(2026, 12, 17)
        val todayKey = today.toString()
        val entries = listOf(
            DailyStepEntry(date = todayKey, steps = 5_540, note = "", tag = WalkTag.NONE, updatedAt = "")
        )
        val staleServerRows = listOf(
            LeaderboardEntry(
                deviceId = "me",
                displayName = "Himanshu",
                totalSteps = 7_120,
                totalMeters = 5200.0,
                activeDays = 1,
                isMe = true
            ),
            LeaderboardEntry(
                deviceId = "friend",
                displayName = "Aarav",
                totalSteps = 6_400,
                totalMeters = 4700.0,
                activeDays = 1,
                isMe = false
            )
        )

        val hydrated = StepsViewModel.hydrateOwnLeaderboardRow(
            rows = staleServerRows,
            entriesList = entries,
            walksList = emptyList(),
            liveWalk = null,
            deviceId = "me",
            displayName = "Himanshu",
            startDate = todayKey,
            endDate = todayKey,
            today = today
        )

        assertEquals(2, hydrated.size)
        // Aarav (6,400) should now rank above Himanshu (synced exact local 5,540)
        assertEquals("Aarav", hydrated[0].displayName)
        assertEquals("Himanshu", hydrated[1].displayName)
        assertEquals(5_540, hydrated[1].totalSteps)
    }

    @Test
    fun monthBriefSummaryAndAxisScalingComputeLastMonthStatsCleanly() {
        val today = LocalDate.of(2026, 12, 17)
        val nov = java.time.YearMonth.of(2026, 11)
        val entries = (1..30).associate { d ->
            val dateKey = nov.atDay(d).toString()
            dateKey to DailyStepEntry(
                date = dateKey,
                steps = if (d % 2 == 0) 9_000 else 5_000,
                note = "",
                tag = WalkTag.NONE,
                updatedAt = ""
            )
        }
        val summary = com.traillog.steps.ui.screens.computeMonthBriefSummary(
            month = nov,
            entryMap = entries,
            walksByDate = emptyMap(),
            dailyGoal = 8_000,
            today = today
        )
        assertEquals(30, summary.elapsedDays)
        assertEquals(15, summary.goalsHit)
        assertEquals(210_000, summary.totalSteps)
        assertEquals(7_000, summary.dailyAvg)

        assertEquals(8_000, com.traillog.steps.ui.screens.niceAxisMax(8_000))
        assertEquals(12_000, com.traillog.steps.ui.screens.niceAxisMax(11_200))
        assertEquals("9k", com.traillog.steps.ui.screens.formatAxisStepLabel(9_000))
        assertEquals("7.5k", com.traillog.steps.ui.screens.formatAxisStepLabel(7_500))
    }

    @Test
    fun calendarGoalTierUsesGreenOnMetOrangeWhenCloseAndGreyWhenBelow() {
        assertEquals(
            com.traillog.steps.ui.screens.CalendarGoalTier.NONE,
            com.traillog.steps.ui.screens.classifyCalendarGoalTier(0, 8_000)
        )
        assertEquals(
            com.traillog.steps.ui.screens.CalendarGoalTier.BELOW,
            com.traillog.steps.ui.screens.classifyCalendarGoalTier(4_800, 8_000)
        )
        assertEquals(
            com.traillog.steps.ui.screens.CalendarGoalTier.CLOSE,
            com.traillog.steps.ui.screens.classifyCalendarGoalTier(6_000, 8_000)
        )
        assertEquals(
            com.traillog.steps.ui.screens.CalendarGoalTier.CLOSE,
            com.traillog.steps.ui.screens.classifyCalendarGoalTier(7_400, 8_000)
        )
        assertEquals(
            com.traillog.steps.ui.screens.CalendarGoalTier.MET,
            com.traillog.steps.ui.screens.classifyCalendarGoalTier(8_000, 8_000)
        )
        assertEquals(
            com.traillog.steps.ui.screens.CalendarGoalTier.MET,
            com.traillog.steps.ui.screens.classifyCalendarGoalTier(9_500, 8_000)
        )
    }

    @Test
    fun tenStepWalkAfterDeskPickupsCountsExactTenStepsWithinMaxTwelveCap() {
        val filter = HumanStepFilter()
        var uptimeMs = 500_000L
        var wallMs = 1_797_700_000_000L
        var committed = 0

        // Simulate 4 scattered desk/pickup false triggers separated by >2s pauses
        filter.onDetectorStep(uptimeMs, wallMs)
        committed += filter.filterCounterDelta(2, wallMs, hasStepDetector = true)
        uptimeMs += 2_200L; wallMs += 2_200L
        filter.onDetectorStep(uptimeMs, wallMs)
        committed += filter.filterCounterDelta(2, wallMs, hasStepDetector = true)
        assertEquals(0, committed)

        // Pause 2.1s, then take 10 genuine walking steps ~540ms apart
        uptimeMs += 2_100L; wallMs += 2_100L
        for (i in 0 until 10) {
            uptimeMs += 540L; wallMs += 540L
            filter.onDetectorStep(uptimeMs, wallMs)
            committed += filter.filterCounterDelta(1, wallMs, hasStepDetector = true)
        }
        assertEquals(10, committed)
    }

    @Test
    fun postWalkStillnessAndHardwareEchoAddZeroGhostSteps() {
        val filter = HumanStepFilter()
        var uptimeMs = 600_000L
        var wallMs = 1_797_710_000_000L
        var committed = 0

        // Feed 40 Hz walking linear acceleration alongside 10 detector steps (2 Hz sinusoid)
        for (step in 0 until 10) {
            for (tick in 0 until 20) {
                uptimeMs += 25L; wallMs += 25L
                val phase = (tick / 20.0) * Math.PI
                val ay = (2.4 * sin(phase)).toFloat()
                filter.onImuSample(0.2f, ay, 0.1f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
            }
            filter.onDetectorStep(uptimeMs, wallMs)
            committed += filter.filterCounterDelta(1, wallMs, hasStepDetector = true)
        }
        assertEquals(10, committed)

        // User stops walking: 1.4 seconds of stationary 40 Hz IMU noise
        for (tick in 0 until 56) {
            uptimeMs += 25L; wallMs += 25L
            filter.onImuSample(0.05f, 0.08f, -0.04f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
        }

        // Hardware pedometer emits +4 trailing ghost counts while user is stationary -> 0 committed!
        committed += filter.filterCounterDelta(4, wallMs, hasStepDetector = true)
        assertEquals(10, committed)
    }

    @Test
    fun highFrequencyScooterOrHandShakeChatterRejectsAllSteps() {
        val filter = HumanStepFilter()
        var uptimeMs = 700_000L
        var wallMs = 1_797_720_000_000L
        var committed = 0

        // Feed 1.6s of 40 Hz high-frequency vibration (alternating +/-4.5 m/s^2 every 25ms = 20 Hz chatter)
        for (tick in 0 until 64) {
            uptimeMs += 25L; wallMs += 25L
            val sign = if (tick % 2 == 0) 1f else -1f
            filter.onImuSample(sign * 3.2f, sign * 4.5f, sign * 2.1f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
            if (tick % 20 == 19) {
                filter.onDetectorStep(uptimeMs, wallMs)
                committed += filter.filterCounterDelta(2, wallMs, hasStepDetector = true)
            }
        }
        assertTrue(filter.isMotionChatterActive())
        assertEquals(0, committed)
    }

    @Test
    fun clockShiftWithoutRebootDoesNotDuplicateFullHardwareTotal() {
        val savedBootMs = 1_700_000_000_000L
        val shiftedClockBootMs = savedBootMs + 3_600_000L
        val delta = StepRepository.computeHardwareStepDelta(
            totalStepsSinceBoot = 25_012f,
            lastRecordedSensor = 25_000f,
            currentBootEpochMs = shiftedClockBootMs,
            savedBootEpochMs = savedBootMs,
            rebootDetectedOverride = false
        )
        assertEquals(12, delta)
    }

    @Test
    fun imuCadenceVerifiesBatchedStepsWhenStepDetectorIsThrottled() {
        val filter = HumanStepFilter()
        var uptimeMs = 800_000L
        var wallMs = 1_797_730_000_000L

        // Feed 10 smooth walking steps on linear accelerometer with zero TYPE_STEP_DETECTOR pulses
        for (step in 0 until 10) {
            for (tick in 0 until 20) {
                uptimeMs += 25L; wallMs += 25L
                val phase = (tick / 20.0) * 2.0 * Math.PI
                val ay = (2.2 * sin(phase)).toFloat()
                filter.onImuSample(0.15f, ay, 0.1f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
            }
        }

        val committed = filter.filterCounterDelta(10, wallMs, hasStepDetector = true)
        assertEquals(10, committed)
    }

    @Test
    fun liveMappedDistanceSumsNewAndResumedWalksWithoutDoubleCountingOrZeroing() {
        val morning = WalkSession(
            id = 10L,
            date = "2026-12-18",
            title = "Morning Walk",
            startTimeMs = 1_000L,
            endTimeMs = 2_000L,
            steps = 2000,
            distanceMeters = 1500.0,
            points = emptyList()
        )
        // 1. Brand-new live walk (resumingWalkId == 0L) adds cleanly on top of morning walk
        val newLive = LiveWalkSnapshot(
            isRecording = true,
            resumingWalkId = 0L,
            distanceMeters = 820.0
        )
        assertEquals(2320.0, StepMetricsCalculator.computeMappedMetersToday(listOf(morning), newLive), 0.1)

        // 2. Resumed park walk (resumingWalkId == 10L) excludes duplicate morning record & uses cumulative live meters
        val resumedLive = LiveWalkSnapshot(
            isRecording = true,
            resumingWalkId = 10L,
            distanceMeters = 2150.0
        )
        assertEquals(2150.0, StepMetricsCalculator.computeMappedMetersToday(listOf(morning), resumedLive), 0.1)

        // 3. No live walk uses finished total
        assertEquals(1500.0, StepMetricsCalculator.computeMappedMetersToday(listOf(morning), LiveWalkSnapshot()), 0.1)
    }

    @Test
    fun strideCalibrationLearnsFromMappedWalksAndFallsBackCleanly() {
        assertEquals(0.74, StepMetricsCalculator.estimateStrideMeters(emptyList()), 0.001)
        val walks = listOf(
            WalkSession(1L, "2026-12-16", "Walk 1", 1000L, 2000L, steps = 1000, distanceMeters = 800.0, points = emptyList()),
            WalkSession(2L, "2026-12-17", "Walk 2", 1000L, 2000L, steps = 2000, distanceMeters = 1640.0, points = emptyList()),
            WalkSession(3L, "2026-12-18", "Tiny", 1000L, 2000L, steps = 50, distanceMeters = 30.0, points = emptyList())
        )
        // Stride samples = [0.80, 0.82], median = 0.81
        assertEquals(0.81, StepMetricsCalculator.estimateStrideMeters(walks), 0.001)
    }

    @Test
    fun streakSaverReminderFiresOnceInEveningWindowOnlyWhenShortOfGoal() {
        assertFalse(
            StepMetricsCalculator.shouldSendStreakSaverReminder(
                enabled = true,
                lastSentDate = "",
                todayDate = "2026-12-18",
                hourOfDay = 14,
                minuteOfHour = 0,
                todaySteps = 6000,
                dailyGoal = 8000,
                currentStreak = 3
            )
        )
        assertTrue(
            StepMetricsCalculator.shouldSendStreakSaverReminder(
                enabled = true,
                lastSentDate = "2026-12-17",
                todayDate = "2026-12-18",
                hourOfDay = 20,
                minuteOfHour = 15,
                todaySteps = 6500,
                dailyGoal = 8000,
                currentStreak = 3
            )
        )
        // Already notified today -> false
        assertFalse(
            StepMetricsCalculator.shouldSendStreakSaverReminder(
                enabled = true,
                lastSentDate = "2026-12-18",
                todayDate = "2026-12-18",
                hourOfDay = 20,
                minuteOfHour = 45,
                todaySteps = 6500,
                dailyGoal = 8000,
                currentStreak = 3
            )
        )
        // Goal already met -> false
        assertFalse(
            StepMetricsCalculator.shouldSendStreakSaverReminder(
                enabled = true,
                lastSentDate = "",
                todayDate = "2026-12-18",
                hourOfDay = 20,
                minuteOfHour = 15,
                todaySteps = 8200,
                dailyGoal = 8000,
                currentStreak = 4
            )
        )
    }

    @Test
    fun appUpdateEvaluationDetectsNewDigestAndNewTagWithoutFalseDowngrade() {
        val remoteDigest = AppUpdateManager.normalizeSha256Digest(
            "sha256:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
        )
        assertEquals("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", remoteDigest)
        assertEquals("", AppUpdateManager.normalizeSha256Digest("invalid-digest"))

        // Exact same APK installed -> up to date
        assertFalse(
            AppUpdateManager.evaluateUpdateAvailable(
                remoteTag = "v1.1.0",
                localVersion = "1.1.0",
                remoteSha256 = remoteDigest,
                localSha256 = remoteDigest
            )
        )

        // Newer upload on same tag -> update available
        assertTrue(
            AppUpdateManager.evaluateUpdateAvailable(
                remoteTag = "v1.1.0",
                localVersion = "1.1.0",
                remoteSha256 = remoteDigest,
                localSha256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            )
        )

        // Already triggered and installed cleanly after trigger time -> up to date
        assertFalse(
            AppUpdateManager.evaluateUpdateAvailable(
                remoteTag = "v1.1.0",
                localVersion = "1.1.0",
                remoteSha256 = remoteDigest,
                localSha256 = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
                lastTriggeredDigest = remoteDigest,
                lastTriggeredAtMs = 1_700_000_000_000L,
                packageLastUpdateMs = 1_700_000_030_000L
            )
        )

        // Higher semver tag -> update available; lower semver -> never downgrade
        assertTrue(AppUpdateManager.evaluateUpdateAvailable("v1.2.0", "1.1.0", "", ""))
        assertFalse(AppUpdateManager.evaluateUpdateAvailable("v1.1.0", "1.2.0", remoteDigest, "aaaa"))
        assertTrue(AppUpdateManager.compareSemver("v1.2.1", "1.2.0") > 0)
        assertEquals(0, AppUpdateManager.compareSemver("v1.1.0", "1.1.0"))
    }

    @Test
    fun screenOffHardwareBatchAndFastFourStepStartCommitImmediately() {
        // 1. Batched pocket wake flush (>= 12 steps) with 0 prior detector pings commits immediately
        val sleepFilter = HumanStepFilter()
        val now = 1_798_000_000_000L
        assertEquals(18, sleepFilter.filterCounterDelta(18, now, hasStepDetector = true))

        // 2. Fast 4-step rhythmic start (~1.6s) commits cleanly on step 4
        val fastFilter = HumanStepFilter()
        var uptime = 200_000L
        var wall = 1_798_000_100_000L
        var committed = 0
        for (i in 0 until 4) {
            uptime += 520L
            wall += 520L
            fastFilter.onDetectorStep(uptime, wall)
            committed += fastFilter.filterCounterDelta(1, wall, hasStepDetector = true)
        }
        assertEquals(4, committed)
    }

    @Test
    fun updateReadyNotificationFiresOncePerReleaseKey() {
        val withSha = ReleaseUpdateInfo(
            tagName = "v1.1.0",
            releaseName = "Walk Karo Doston",
            downloadUrl = "https://example.com/app.apk",
            htmlUrl = "https://example.com/release",
            assetSizeBytes = 123456L,
            sha256Hex = "abc123",
            updatedAt = "2026-12-19T12:00:00Z"
        )
        val withoutSha = withSha.copy(sha256Hex = "")

        assertEquals("abc123", AppUpdateManager.updateNotificationKey(withSha))
        assertEquals("v1.1.0|2026-12-19T12:00:00Z", AppUpdateManager.updateNotificationKey(withoutSha))

        assertTrue(AppUpdateManager.shouldNotifyUpdateReady(hasPermission = true, lastNotifiedKey = "", updateKey = "abc123"))
        assertFalse(AppUpdateManager.shouldNotifyUpdateReady(hasPermission = true, lastNotifiedKey = "abc123", updateKey = "abc123"))
        assertTrue(AppUpdateManager.shouldNotifyUpdateReady(hasPermission = true, lastNotifiedKey = "abc123", updateKey = "def456"))
        assertFalse(AppUpdateManager.shouldNotifyUpdateReady(hasPermission = false, lastNotifiedKey = "", updateKey = "def456"))
        assertFalse(AppUpdateManager.shouldNotifyUpdateReady(hasPermission = true, lastNotifiedKey = "", updateKey = ""))
    }

    @Test
    fun stationarySleepingPhoneWithPhantomDetectorAndBiasedLinearAccelAddsZeroSteps() {
        val filter = HumanStepFilter()
        var uptimeMs = 900_000L
        var wallMs = 1_798_100_000_000L
        var committed = 0

        // Biased TYPE_LINEAR_ACCELERATION sitting motionless on a bedside table (+0.85 m/s^2 offset)
        for (tick in 0 until 80) {
            uptimeMs += 25L
            wallMs += 25L
            val jitter = if (tick % 2 == 0) 0.02f else -0.02f
            filter.onImuSample(0.85f + jitter, -0.45f, 0.35f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
        }
        assertTrue(filter.isPhysicallyStill())

        // Buggy sensor chip emits periodic STEP_DETECTOR pulses every 520ms + STEP_COUNTER deltas while sleeping
        for (pulse in 0 until 20) {
            for (tick in 0 until 20) {
                uptimeMs += 25L
                wallMs += 25L
                val jitter = if (tick % 2 == 0) 0.02f else -0.02f
                filter.onImuSample(0.85f + jitter, -0.45f, 0.35f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
            }
            filter.onDetectorStep(uptimeMs, wallMs)
            committed += filter.filterCounterDelta(2, wallMs, hasStepDetector = true)
        }
        assertEquals(0, committed)
    }

    @Test
    fun stationaryPhoneWakeBatchAfterStillnessIsBlockedUntilSignificantMotion() {
        val filter = HumanStepFilter()
        var uptimeMs = 950_000L
        var wallMs = 1_798_200_000_000L
        var committed = 0

        // Phone goes still on table -> stillness lock confirmed
        for (tick in 0 until 56) {
            uptimeMs += 25L
            wallMs += 25L
            filter.onImuSample(0.02f, 0.03f, -0.02f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
        }
        assertTrue(filter.isPhysicallyStill())
        filter.markStillnessConfirmed(wallMs)

        // Repeated phantom hardware wake batches (+25) over next 3 minutes stay blocked
        repeat(10) {
            wallMs += 15_000L
            committed += filter.filterCounterDelta(25, wallMs, hasStepDetector = true)
        }
        assertEquals(0, committed)

        // User picks phone up (SignificantMotion) and actually walks -> resumes counting cleanly
        filter.onSignificantMotion()
        committed += filter.filterCounterDelta(18, wallMs + 20_000L, hasStepDetector = true)
        assertEquals(18, committed)
    }

    @Test
    fun retainedLargeHardwareCounterAcrossRebootOrJitterDoesNotDumpGhostSteps() {
        val bootMs = 1_700_000_000_000L
        // 1. Soft framework/boot drift where hardware sensor hub kept 110,144 multi-week steps
        assertEquals(
            0,
            StepRepository.computeHardwareStepDelta(
                totalStepsSinceBoot = 110_144f,
                lastRecordedSensor = 110_144f,
                currentBootEpochMs = bootMs + 500_000L,
                savedBootEpochMs = bootMs,
                rebootDetectedOverride = true
            )
        )
        // 2. Tiny 1-step OEM sensor HAL backward fluctuation never re-adds 55,071 steps
        assertEquals(
            0,
            StepRepository.computeHardwareStepDelta(
                totalStepsSinceBoot = 55_071f,
                lastRecordedSensor = 55_072f,
                currentBootEpochMs = bootMs,
                savedBootEpochMs = bootMs
            )
        )
        // 3. Impossible 500-step burst in 2 seconds is rejected by human rate guard
        assertEquals(
            0,
            StepRepository.computeHardwareStepDelta(
                totalStepsSinceBoot = 1_500f,
                lastRecordedSensor = 1_000f,
                currentBootEpochMs = bootMs,
                savedBootEpochMs = bootMs,
                rebootDetectedOverride = false,
                elapsedSinceLastReadingMs = 2_000L
            )
        )
    }

    @Test
    fun longerBreakUpToEightyMinutesInSameParkContinuesOneWalk() {
        val baseEnd = 1_797_100_000_000L
        val earlier = WalkSession(
            id = 55L,
            date = "2026-12-19",
            title = "Evening Walk",
            startTimeMs = baseEnd - 30 * 60_000L,
            endTimeMs = baseEnd,
            steps = 2500,
            distanceMeters = 1900.0,
            points = listOf(
                RoutePoint(25.3060, 83.0100, baseEnd - 25 * 60_000L, 5f),
                RoutePoint(25.3075, 83.0115, baseEnd - 12 * 60_000L, 5f),
                RoutePoint(25.3065, 83.0106, baseEnd, 5f)
            )
        )

        // 75-minute break within 260m of the loop still resumes as one singular walk
        assertTrue(
            AutoWalkTracker.isSameParkContinuation(
                previous = earlier,
                candidateDate = "2026-12-19",
                candidateStartMs = baseEnd + 75 * 60_000L,
                candidateLat = 25.3082,
                candidateLng = 83.0120
            )
        )

        // Merging two split sessions preserves total steps, points, and records the break gap
        val part2Start = baseEnd + 18 * 60_000L
        val part2End = part2Start + 25 * 60_000L
        val second = WalkSession(
            id = 56L,
            date = "2026-12-19",
            title = "Evening Walk 2",
            startTimeMs = part2Start,
            endTimeMs = part2End,
            steps = 2100,
            distanceMeters = 1600.0,
            points = listOf(
                RoutePoint(25.3066, 83.0107, part2Start, 5f),
                RoutePoint(25.3078, 83.0118, part2End, 5f)
            )
        )
        val merged = StepRepository.mergeWalkSessions(listOf(earlier, second))!!
        assertEquals(55L, merged.id)
        assertEquals(4600, merged.steps)
        assertEquals(3500.0, merged.distanceMeters, 0.01)
        assertEquals(5, merged.points.size)
        assertEquals(1, merged.effectiveBreaks.size)
        assertEquals(18 * 60_000L, merged.effectiveBreaks.first().durationMs)
    }

    @Test
    fun backgroundRecoveryAccumulatesSubThresholdStepsWithoutErasingThem() {
        // Two small 8-step walks between WorkManager checks accumulate to 16 >= 15 and commit together
        val (c1, rem1) = StepRepository.accumulateBackgroundRecoverySteps(currentPending = 0, addedDelta = 8)
        assertEquals(0, c1)
        assertEquals(8, rem1)

        val (c2, rem2) = StepRepository.accumulateBackgroundRecoverySteps(currentPending = rem1, addedDelta = 8)
        assertEquals(16, c2)
        assertEquals(0, rem2)
    }

    @Test
    fun slowerSixSecondHardwareBatchesStillCommitWhenWalking() {
        val filter = HumanStepFilter()
        var wallMs = 1_798_300_000_000L
        var committed = 0

        // Simulate hardware STEP_COUNTER delivering +5 steps at t=0s and +5 at t=6s
        // while STEP_DETECTOR runs throttled/absent and live IMU shows real walking oscillation
        committed += filter.filterCounterDelta(5, wallMs, hasStepDetector = true)
        assertEquals(0, committed)

        var uptimeMs = 500_000L
        for (i in 0 until 240) { // 6s at 40Hz walking motion
            uptimeMs += 25L
            wallMs += 25L
            val wave = (2.1 * sin((i % 20) / 20.0 * Math.PI)).toFloat()
            filter.onImuSample(0.1f, wave, 0.1f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
        }
        committed += filter.filterCounterDelta(5, wallMs, hasStepDetector = true)
        assertEquals(10, committed)
    }

    @Test
    fun systemGpsToggleRequiredForHandsFreeAndMapBoundsClampAllPhoneSizes() {
        val gpsOff = PermissionReadiness(
            hasActivityRecognition = true,
            hasFineLocation = true,
            hasBackgroundLocation = true,
            hasNotifications = true,
            isBatteryUnrestricted = true,
            isSystemLocationEnabled = false
        )
        assertFalse(gpsOff.isFullyHandsFree)
        assertTrue(gpsOff.copy(isSystemLocationEnabled = true).isFullyHandsFree)

        val bounds = computeClampedMapBounds(
            latitudes = listOf(25.3060, 25.3062),
            longitudes = listOf(83.0100, 83.0102)
        )
        assertEquals(4, bounds.size)
        assertTrue(bounds[0] - bounds[2] >= 0.0028 - 1e-6)
        assertTrue(bounds[1] - bounds[3] >= 0.0028 - 1e-6)
    }

    @Test
    fun autoMergeSameLocationWalksCombinesSplitEveningParkWalkAndKeepsSeparateSessions() {
        val part1 = WalkSession(
            id = 18L,
            date = "2026-12-19",
            title = "Evening Walk",
            startTimeMs = 1_797_691_576_780L,
            endTimeMs = 1_797_692_081_128L,
            steps = 460,
            distanceMeters = 453.6,
            points = listOf(
                RoutePoint(25.42919, 81.85687, 1_797_691_579_975L, 5f),
                RoutePoint(25.42910, 81.85662, 1_797_692_078_724L, 5f)
            )
        )
        val part2 = WalkSession(
            id = 19L,
            date = "2026-12-19",
            title = "Evening Walk",
            startTimeMs = 1_797_692_087_620L,
            endTimeMs = 1_797_695_014_566L,
            steps = 1025,
            distanceMeters = 1125.6,
            points = listOf(
                RoutePoint(25.42901, 81.85645, 1_797_692_084_000L, 5f),
                RoutePoint(25.42938, 81.85727, 1_797_695_012_686L, 5f)
            )
        )
        // Separate morning walk 12 hours earlier stays untouched
        val morning = WalkSession(
            id = 17L,
            date = "2026-12-19",
            title = "Morning Walk",
            startTimeMs = 1_797_648_000_000L,
            endTimeMs = 1_797_649_200_000L,
            steps = 800,
            distanceMeters = 600.0,
            points = listOf(
                RoutePoint(25.42915, 81.85680, 1_797_648_000_000L, 5f),
                RoutePoint(25.42930, 81.85700, 1_797_649_200_000L, 5f)
            )
        )

        val groups = StepRepository.findSameParkMergeGroups(listOf(part2, part1, morning))
        assertEquals(1, groups.size)
        assertEquals(listOf(18L, 19L), groups.first().map { it.id })

        val merged = StepRepository.mergeWalkSessions(groups.first())!!
        assertEquals(1485, merged.steps)
        assertEquals(1579.2, merged.distanceMeters, 0.01)
        assertEquals(4, merged.points.size)
    }

    @Test
    fun encodeBreaksOmitsNullAndNaNCoordinatesWithoutWritingNaN() {
        val rawBreaks = listOf(
            WalkBreak(startTimeMs = 1_000L, endTimeMs = 601_000L, lat = null, lng = null),
            WalkBreak(startTimeMs = 700_000L, endTimeMs = 800_000L, lat = Double.NaN, lng = 81.85),
            WalkBreak(startTimeMs = 900_000L, endTimeMs = 1_200_000L, lat = 25.4312, lng = 81.8591)
        )
        val encoded = com.traillog.steps.data.StepDatabaseHelper.encodeBreaks(rawBreaks)
        assertFalse(encoded.contains("NaN"))
        assertEquals(
            "[[1000,601000],[700000,800000],[900000,1200000,25.4312,81.8591]]",
            encoded
        )
    }

    @Test
    fun computeMappedMetersTodayReplacesResumedBaseWalkInsteadOfDoubleCounting() {
        val baseWalk = WalkSession(
            id = 5L,
            date = "2026-12-20",
            title = "Evening Walk",
            startTimeMs = 1_000L,
            endTimeMs = 2_000L,
            steps = 500,
            distanceMeters = 400.0,
            points = emptyList()
        )
        val otherWalk = WalkSession(
            id = 4L,
            date = "2026-12-20",
            title = "Morning Walk",
            startTimeMs = 500L,
            endTimeMs = 800L,
            steps = 300,
            distanceMeters = 250.0,
            points = emptyList()
        )
        val liveResumed = LiveWalkSnapshot(
            isRecording = true,
            resumingWalkId = 5L,
            steps = 900,
            distanceMeters = 720.0
        )
        val total = StepMetricsCalculator.computeMappedMetersToday(
            todayWalks = listOf(baseWalk, otherWalk),
            liveWalk = liveResumed
        )
        assertEquals(970.0, total, 0.01)
    }

    @Test
    fun extractInviteCodeHandlesFragmentsTrailingSlashesAndShareCopy() {
        assertEquals(
            "AB12CD",
            SupabaseSyncClient.extractInviteCode("https://walkkaro.app/join/ab12cd#invite")
        )
        assertEquals(
            "XY98ZW",
            SupabaseSyncClient.extractInviteCode("https://walkkaro.app/join/xy98zw/?ref=wa#top")
        )
        assertEquals(
            "PQ34RS",
            SupabaseSyncClient.extractInviteCode("traillog://join?code=pq34rs#done")
        )
        val shareCopy = SupabaseSyncClient.buildShareText(
            SocialGroup(id = "g1", name = "Morning Crew", inviteCode = "Q7K9M2", memberCount = 2)
        )
        assertEquals("Q7K9M2", SupabaseSyncClient.extractInviteCode(shareCopy))
    }

    @Test
    fun monthGoalSummaryExcludesIncompleteTodayFromMissedGoals() {
        val today = LocalDate.of(2026, 12, 17)
        val month = java.time.YearMonth.of(2026, 12)
        val entries = (1..16).associate { day ->
            val date = LocalDate.of(2026, 12, day).toString()
            val steps = if (day == 15) 9_200 else 3_000
            date to DailyStepEntry(date, steps, "", WalkTag.NONE, "")
        } + ("2026-12-17" to DailyStepEntry("2026-12-17", 1_200, "", WalkTag.NONE, ""))

        val inProgress = com.traillog.steps.ui.screens.computeMonthGoalSummary(
            month = month,
            entryMap = entries,
            dailyGoal = 8_000,
            today = today
        )
        assertEquals(1, inProgress.goalsHit)
        assertEquals(15, inProgress.goalsMissed)

        val hitToday = entries + ("2026-12-17" to DailyStepEntry("2026-12-17", 8_400, "", WalkTag.NONE, ""))
        val completed = com.traillog.steps.ui.screens.computeMonthGoalSummary(
            month = month,
            entryMap = hitToday,
            dailyGoal = 8_000,
            today = today
        )
        assertEquals(2, completed.goalsHit)
        assertEquals(15, completed.goalsMissed)
    }

    @Test
    fun mergeWalkSessionsSortsPointsChronologicallyAndDeduplicatesBoundaryPoints() {
        val p1 = RoutePoint(25.4291, 81.8568, 1_000L, 5f)
        val p2 = RoutePoint(25.4293, 81.8570, 5_000L, 5f)
        val p3 = RoutePoint(25.4295, 81.8572, 9_000L, 5f)
        val w1 = WalkSession(1L, "2026-12-20", "Walk", 1_000L, 5_000L, 200, 150.0, listOf(p2, p1))
        val w2 = WalkSession(2L, "2026-12-20", "Walk", 6_000L, 9_000L, 250, 190.0, listOf(p2, p3))

        val merged = StepRepository.mergeWalkSessions(listOf(w2, w1))!!
        assertEquals(listOf(1_000L, 5_000L, 9_000L), merged.points.map { it.timestampMs })
    }

    @Test
    fun confirmPendingWithImuUnlocksPocketBatchWhenWalkingResumesAfterStillness() {
        val filter = HumanStepFilter()
        var uptimeMs = 400_000L
        var wallMs = 1_798_500_000_000L

        // Confirm stillness first (brief pause)
        repeat(56) {
            uptimeMs += 25L
            wallMs += 25L
            filter.onImuSample(0.01f, 0.02f, -0.01f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
        }
        assertTrue(filter.isPhysicallyStill())
        filter.markStillnessConfirmed(wallMs)

        // Next pocket hardware batch arrives before SignificantMotion re-fires
        wallMs += 5_000L
        uptimeMs += 5_000L
        assertEquals(0, filter.filterCounterDelta(16, wallMs, hasStepDetector = true))
        assertEquals(0, filter.confirmPendingWithImu(wallMs))

        // Live IMU now captures real ~2Hz walking oscillation -> immediately releases the 16 steps
        for (i in 0 until 72) {
            uptimeMs += 25L
            wallMs += 25L
            val wave = (2.2 * sin((i % 20) / 20.0 * Math.PI)).toFloat()
            filter.onImuSample(0.15f, wave, 0.1f, isLinear = true, sensorTimestampMs = uptimeMs, nowMs = wallMs)
        }
        assertEquals(16, filter.confirmPendingWithImu(wallMs))
    }
}
