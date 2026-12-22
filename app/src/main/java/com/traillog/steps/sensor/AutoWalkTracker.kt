package com.traillog.steps.sensor

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.traillog.steps.data.LiveWalkSnapshot
import com.traillog.steps.data.RoutePoint
import com.traillog.steps.data.StepRepository
import com.traillog.steps.data.WalkBreak
import com.traillog.steps.data.WalkSession
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

class AutoWalkTracker(
    context: Context,
    private val repository: StepRepository,
    private val onStateUpdated: () -> Unit
) {
    private val appContext = context.applicationContext
    private val fusedClient = LocationServices.getFusedLocationProviderClient(appContext)
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val handler = Handler(Looper.getMainLooper())

    private val recentBursts = ArrayDeque<Pair<Long, Int>>()
    private var activeWalkDate: String = ""
    private var activeSessionId: Long = 0L
    private var activeWalkTitle: String = ""
    private var walkStartTimeMs: Long = 0L
    private var lastStepTimeMs: Long = 0L
    private var walkSteps: Int = 0
    private var stepsAtLastPoint: Int = 0
    private var walkDistanceMeters: Double = 0.0
    private val walkPoints = mutableListOf<RoutePoint>()
    private val activeWalkBreaks = mutableListOf<WalkBreak>()
    private var isRecording = false
    private var locationActive = false
    private var gmsLocationActive = false
    private var usingFrameworkLocation = false
    private var receivedFixSinceStart = false
    private var highSpeedStrikes = 0
    private var checkedParkResume = false
    private var justResumedFromBreak = false
    private var prewarmAnchorLocation: Location? = null
    private var prewarmAnchorTimeMs: Long = 0L
    private var lastPrewarmAttemptMs: Long = 0L
    private var pendingGapLocation: Location? = null

    @SuppressLint("MissingPermission")
    fun prewarmStartAnchor(nowMs: Long = System.currentTimeMillis()) {
        if (isRecording || !hasLocationPermission() || repository.isInVehicle(nowMs)) return
        if (nowMs - lastPrewarmAttemptMs < 10_000L) return
        lastPrewarmAttemptMs = nowMs

        val cached = runCatching {
            locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        }.getOrNull()
        if (cached != null && nowMs - cached.time <= 30_000L && (!cached.hasAccuracy() || cached.accuracy <= MAX_ACCURACY_M)) {
            if (!cached.hasSpeed() || cached.speed < RIDING_SUSPECT_SPEED_MPS) {
                prewarmAnchorLocation = cached
                prewarmAnchorTimeMs = if (cached.time > 0L) cached.time else nowMs
                return
            }
        }

        val gmsReady = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext) == ConnectionResult.SUCCESS
        }.getOrDefault(false)
        if (gmsReady) {
            runCatching {
                fusedClient.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null)
                    .addOnSuccessListener { loc ->
                        val captureNow = System.currentTimeMillis()
                        if (loc != null &&
                            (!loc.hasAccuracy() || loc.accuracy <= MAX_ACCURACY_M) &&
                            (!loc.hasSpeed() || loc.speed < RIDING_SUSPECT_SPEED_MPS)
                        ) {
                            prewarmAnchorLocation = loc
                            prewarmAnchorTimeMs = captureNow
                        }
                    }
            }
        }
    }

    private val locationWatchdogRunnable = Runnable {
        if (isRecording && !receivedFixSinceStart) {
            if (gmsLocationActive) {
                runCatching { fusedClient.removeLocationUpdates(locationCallback) }
                gmsLocationActive = false
            }
            locationActive = false
            startFrameworkLocationUpdates()
        }
    }

    private val idleChecker = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val now = System.currentTimeMillis()
            val today = LocalDate.now().toString()
            if (now - lastStepTimeMs >= IDLE_TIMEOUT_MS || today != activeWalkDate) {
                finishWalkIfActive()
            } else {
                handler.postDelayed(this, IDLE_CHECK_INTERVAL_MS)
            }
        }
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (loc in result.locations) {
                handleLocation(loc)
            }
        }
    }

    private val frameworkLocationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            handleLocation(location)
        }
    }

    fun isWalkActive(): Boolean = isRecording

    fun onStepDelta(delta: Int, nowMs: Long = System.currentTimeMillis()) {
        if (delta <= 0) return

        val today = LocalDate.now().toString()
        if (isRecording && today != activeWalkDate) {
            finishWalkIfActive()
        }

        if (isRecording) {
            val pauseGapMs = nowMs - lastStepTimeMs
            if (pauseGapMs >= MIN_RECORDED_BREAK_MS) {
                val anchor = walkPoints.lastOrNull()
                activeWalkBreaks.add(
                    WalkBreak(
                        startTimeMs = lastStepTimeMs,
                        endTimeMs = nowMs,
                        lat = anchor?.lat,
                        lng = anchor?.lng
                    )
                )
                justResumedFromBreak = true
            }
            walkSteps += delta
            lastStepTimeMs = nowMs
            recentBursts.addLast(nowMs to delta)
            while (recentBursts.isNotEmpty() && nowMs - recentBursts.first().first > CADENCE_WINDOW_MS) {
                recentBursts.removeFirst()
            }
            val deferredFix = pendingGapLocation
            pendingGapLocation = null
            if (deferredFix != null) {
                handleLocation(deferredFix)
            } else {
                publishLiveState()
            }
            return
        }

        if (repository.isInVehicle(nowMs)) {
            recentBursts.clear()
            return
        }

        recentBursts.addLast(nowMs to delta)
        while (recentBursts.isNotEmpty() && nowMs - recentBursts.first().first > BURST_WINDOW_MS) {
            recentBursts.removeFirst()
        }

        val rollingSteps = recentBursts.sumOf { it.second }
        if (rollingSteps >= BURST_START_STEPS) {
            val startMs = recentBursts.firstOrNull()?.first ?: nowMs
            startWalk(startMs = startMs, initialSteps = rollingSteps, nowMs = nowMs)
        }
    }

    fun onStepDetectedPing(nowMs: Long = System.currentTimeMillis()) {
        if (isRecording) {
            val today = LocalDate.now().toString()
            if (today != activeWalkDate) {
                finishWalkIfActive()
                return
            }
            lastStepTimeMs = nowMs
        }
    }

    fun forceStartTestWalk(nowMs: Long = System.currentTimeMillis()) {
        if (isRecording) return
        recentBursts.clear()
        startWalk(startMs = nowMs, initialSteps = 0, nowMs = nowMs)
    }

    fun onActivityTransitionWalkStarted(nowMs: Long = System.currentTimeMillis()) {
        if (isRecording) {
            lastStepTimeMs = nowMs
            return
        }
        while (recentBursts.isNotEmpty() && nowMs - recentBursts.first().first > CADENCE_WINDOW_MS) {
            recentBursts.removeFirst()
        }
        // Wait for at least minimal real step momentum before turning on high-accuracy GPS,
        // so indoor pickups / desk shifts don't spin up noisy building GPS traces.
        val buffered = recentBursts.sumOf { it.second }
        if (buffered >= ACTIVITY_MIN_STEPS_TO_START) {
            val startMs = recentBursts.firstOrNull()?.first ?: nowMs
            startWalk(startMs = startMs, initialSteps = buffered, nowMs = nowMs)
        }
    }

    fun onActivityTransitionStill(nowMs: Long = System.currentTimeMillis()) {
        if (!isRecording) return
        if (nowMs - lastStepTimeMs >= STILL_EXIT_GRACE_MS) {
            finishWalkIfActive()
        }
    }

    fun finishWalkIfActive() {
        if (!isRecording) return
        stopLocationUpdates()
        handler.removeCallbacks(idleChecker)

        val endMs = lastStepTimeMs.coerceAtLeast(walkStartTimeMs)
        val sessionToSave = if (isGenuineOutdoorWalk(walkPoints, walkSteps, walkDistanceMeters)) {
            WalkSession(
                id = activeSessionId,
                date = activeWalkDate,
                title = activeWalkTitle.ifBlank { buildWalkTitle(walkStartTimeMs) },
                startTimeMs = walkStartTimeMs,
                endTimeMs = endMs,
                steps = walkSteps,
                distanceMeters = walkDistanceMeters,
                points = walkPoints.toList(),
                breaks = activeWalkBreaks.toList()
            )
        } else {
            null
        }

        // Clear live state BEFORE saving the completed session so Steps+Map totals never double-count.
        isRecording = false
        highSpeedStrikes = 0
        activeSessionId = 0L
        activeWalkTitle = ""
        checkedParkResume = false
        justResumedFromBreak = false
        walkSteps = 0
        stepsAtLastPoint = 0
        walkDistanceMeters = 0.0
        walkPoints.clear()
        activeWalkBreaks.clear()
        recentBursts.clear()
        pendingGapLocation = null
        repository.updateLiveWalk(LiveWalkSnapshot())
        if (sessionToSave != null) {
            repository.saveWalkSession(sessionToSave)
        }
        onStateUpdated()
    }

    fun stop() {
        finishWalkIfActive()
    }

    private fun startWalk(startMs: Long, initialSteps: Int, nowMs: Long) {
        isRecording = true
        highSpeedStrikes = 0
        activeSessionId = 0L
        activeWalkTitle = ""
        checkedParkResume = false
        justResumedFromBreak = false
        activeWalkDate = LocalDate.now().toString()
        walkStartTimeMs = startMs
        lastStepTimeMs = nowMs
        walkSteps = initialSteps
        stepsAtLastPoint = initialSteps
        walkDistanceMeters = 0.0
        pendingGapLocation = null
        walkPoints.clear()
        activeWalkBreaks.clear()

        seedStartAnchorIfFresh(nowMs)
        startLocationUpdates()
        handler.removeCallbacks(idleChecker)
        handler.postDelayed(idleChecker, IDLE_CHECK_INTERVAL_MS)
        publishLiveState()
        onStateUpdated()
    }

    @SuppressLint("MissingPermission")
    private fun seedStartAnchorIfFresh(nowMs: Long) {
        var anchor = prewarmAnchorLocation
        var captureMs = prewarmAnchorTimeMs
        if (anchor == null && hasLocationPermission()) {
            anchor = runCatching {
                locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            }.getOrNull()
            captureMs = anchor?.time ?: 0L
        }
        if (anchor == null) return
        if (nowMs - captureMs > 25_000L) {
            prewarmAnchorLocation = null
            return
        }
        val ts = if (anchor.time > 0L) anchor.time else nowMs
        if (ts < walkStartTimeMs - 15_000L) {
            prewarmAnchorLocation = null
            return
        }
        val accuracy = if (anchor.hasAccuracy()) anchor.accuracy else MAX_ACCURACY_M
        if (accuracy > MAX_ACCURACY_M) {
            prewarmAnchorLocation = null
            return
        }
        if (anchor.hasSpeed() && anchor.speed >= RIDING_SUSPECT_SPEED_MPS) {
            prewarmAnchorLocation = null
            return
        }
        if (!checkedParkResume && walkPoints.isEmpty()) {
            checkedParkResume = true
            tryResumeSameParkWalk(anchor.latitude, anchor.longitude)
        }
        val prev = walkPoints.lastOrNull()
        if (prev == null) {
            walkPoints.add(RoutePoint(anchor.latitude, anchor.longitude, ts, accuracy))
            stepsAtLastPoint = walkSteps
        }
        prewarmAnchorLocation = null
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (locationActive || !hasLocationPermission()) return
        receivedFixSinceStart = false
        val gmsReady = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext) == ConnectionResult.SUCCESS
        }.getOrDefault(false)

        if (!gmsReady) {
            startFrameworkLocationUpdates()
            return
        }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, GPS_INTERVAL_MS)
            .setMinUpdateIntervalMillis(GPS_MIN_INTERVAL_MS)
            .setMinUpdateDistanceMeters(GPS_MIN_DISTANCE_M)
            .setMaxUpdateDelayMillis(GPS_MAX_BATCH_DELAY_MS)
            .setWaitForAccurateLocation(false)
            .build()

        runCatching {
            fusedClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
                .addOnFailureListener {
                    if (isRecording) {
                        gmsLocationActive = false
                        locationActive = false
                        startFrameworkLocationUpdates()
                    }
                }
            gmsLocationActive = true
            locationActive = true
            handler.removeCallbacks(locationWatchdogRunnable)
            handler.postDelayed(locationWatchdogRunnable, GMS_GPS_WATCHDOG_MS)
        }.onFailure {
            gmsLocationActive = false
            locationActive = false
            startFrameworkLocationUpdates()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startFrameworkLocationUpdates() {
        if (usingFrameworkLocation || !hasLocationPermission()) return
        var anyBound = false
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).forEach { provider ->
            runCatching {
                if (locationManager.isProviderEnabled(provider)) {
                    locationManager.requestLocationUpdates(
                        provider,
                        GPS_INTERVAL_MS,
                        GPS_MIN_DISTANCE_M,
                        frameworkLocationListener,
                        Looper.getMainLooper()
                    )
                    anyBound = true
                }
            }
        }
        if (anyBound) {
            locationActive = true
            usingFrameworkLocation = true
        }
    }

    private fun stopLocationUpdates() {
        handler.removeCallbacks(locationWatchdogRunnable)
        if (!locationActive && !gmsLocationActive && !usingFrameworkLocation) return
        if (gmsLocationActive) {
            runCatching {
                fusedClient.removeLocationUpdates(locationCallback)
            }
            gmsLocationActive = false
        }
        if (usingFrameworkLocation) {
            runCatching {
                locationManager.removeUpdates(frameworkLocationListener)
            }
            usingFrameworkLocation = false
        }
        locationActive = false
        receivedFixSinceStart = false
    }

    private fun handleLocation(location: Location) {
        if (!isRecording) return
        receivedFixSinceStart = true
        handler.removeCallbacks(locationWatchdogRunnable)
        val nowMs = System.currentTimeMillis()
        if (repository.isInVehicle(nowMs)) {
            finishWalkIfActive()
            return
        }

        val ts = if (location.time > 0L) location.time else nowMs
        // Discard stale cached fixes from before the walk began (prevents cross-block jump lines)
        if (ts < walkStartTimeMs - STALE_PREWALK_TOLERANCE_MS) return

        // Hold the latest accurate outdoor fix if steps are temporarily batched by the OEM,
        // and discard if still stationary when steps stop arriving.
        if (nowMs - lastStepTimeMs > MAX_STEP_GAP_FOR_POINT_MS) {
            val acc = if (location.hasAccuracy()) location.accuracy else 99f
            if (acc <= MAX_ACCURACY_M) {
                pendingGapLocation = Location(location)
            }
            return
        }
        pendingGapLocation = null

        val accuracy = if (location.hasAccuracy()) location.accuracy else 99f
        if (accuracy > MAX_ACCURACY_M) return

        val cadenceSps = recentCadenceStepsPerSec(nowMs)
        val hasDoppler = location.hasSpeed()
        val dopplerSpeed = if (hasDoppler) location.speed.toDouble() else 0.0

        // Speed + cadence vehicle detector:
        // Require >= 2 consecutive fast fixes so a single GPS Doppler spike never splits a walk.
        if (hasDoppler && dopplerSpeed > INSTANT_VEHICLE_SPEED_MPS) {
            highSpeedStrikes++
            if (highSpeedStrikes >= 2) {
                cutOffVehicleWalk(ts, nowMs)
            }
            return
        }
        if (hasDoppler && dopplerSpeed > RIDING_SUSPECT_SPEED_MPS && cadenceSps < MIN_RUNNING_CADENCE_SPS) {
            highSpeedStrikes++
            if (highSpeedStrikes >= 2) {
                cutOffVehicleWalk(ts, nowMs)
            }
            return
        }

        if (!checkedParkResume && walkPoints.isEmpty()) {
            checkedParkResume = true
            tryResumeSameParkWalk(location.latitude, location.longitude)
        }

        val prev = walkPoints.lastOrNull()
        if (prev != null) {
            if (ts <= prev.timestampMs) return
            val distM = haversineMeters(prev.lat, prev.lng, location.latitude, location.longitude)
            // Require distance above GPS uncertainty noise floor to prevent indoor zig-zag drift
            val minSpacing = if (accuracy <= OPEN_SKY_POINT_ACCURACY_M) {
                max(OPEN_SKY_MIN_POINT_SPACING_M, accuracy * NOISE_ACCURACY_FACTOR)
            } else {
                max(MIN_POINT_SPACING_M, accuracy * NOISE_ACCURACY_FACTOR)
            }
            if (distM < minSpacing) {
                if (justResumedFromBreak) {
                    justResumedFromBreak = false
                    publishLiveState()
                    onStateUpdated()
                }
                return
            }

            val dtSec = ((ts - prev.timestampMs) / 1000.0).coerceAtLeast(1.0)
            val segmentSpeed = distM / dtSec
            if (segmentSpeed > INSTANT_VEHICLE_SPEED_MPS) {
                // If step count barely moved, reject single GPS teleport; if real travel happened, cut off walk
                val segSteps = (walkSteps - stepsAtLastPoint).coerceAtLeast(0)
                if (segSteps <= 15 && distM > 60.0) {
                    return // Ignore isolated GPS jump spike
                }
                highSpeedStrikes++
                if (highSpeedStrikes >= 2) {
                    cutOffVehicleWalk(ts, nowMs)
                }
                return
            }

            if (segmentSpeed > RIDING_SUSPECT_SPEED_MPS && cadenceSps < MIN_RUNNING_CADENCE_SPS) {
                highSpeedStrikes++
                if (highSpeedStrikes >= 2) {
                    cutOffVehicleWalk(ts, nowMs)
                }
                return
            }

            val stepsDelta = (walkSteps - stepsAtLastPoint).coerceAtLeast(0)
            if (justResumedFromBreak) {
                justResumedFromBreak = false
                walkDistanceMeters += min(distM, (stepsDelta * 0.85).coerceAtLeast(0.0))
            } else {
                // Cross-check segment distance against steps taken since last accepted point
                if (!isStepConsistentSegment(distM, stepsDelta)) {
                    return
                }
                walkDistanceMeters += distM
            }
            highSpeedStrikes = 0
        }

        stepsAtLastPoint = walkSteps
        walkPoints.add(
            RoutePoint(
                lat = location.latitude,
                lng = location.longitude,
                timestampMs = ts,
                accuracyM = accuracy
            )
        )
        publishLiveState()
        onStateUpdated()
    }

    private fun recentCadenceStepsPerSec(nowMs: Long): Double {
        while (recentBursts.isNotEmpty() && nowMs - recentBursts.first().first > CADENCE_WINDOW_MS) {
            recentBursts.removeFirst()
        }
        if (recentBursts.isEmpty()) return 0.0
        val steps = recentBursts.sumOf { it.second }
        val spanSec = if (recentBursts.size >= 2) {
            ((nowMs - recentBursts.first().first) / 1000.0).coerceIn(1.5, CADENCE_WINDOW_MS / 1000.0)
        } else {
            2.0
        }
        return steps / spanSec
    }

    private fun rollbackTrailingFastPoints(cutoffNowMs: Long) {
        while (walkPoints.size >= 2) {
            val last = walkPoints.last()
            val prev = walkPoints[walkPoints.lastIndex - 1]
            if (cutoffNowMs - last.timestampMs > 45_000L) break
            val dist = haversineMeters(prev.lat, prev.lng, last.lat, last.lng)
            val dt = ((last.timestampMs - prev.timestampMs) / 1000.0).coerceAtLeast(1.0)
            if (dist / dt > RIDING_SUSPECT_SPEED_MPS) {
                walkPoints.removeAt(walkPoints.lastIndex)
                walkDistanceMeters = (walkDistanceMeters - dist).coerceAtLeast(0.0)
            } else {
                break
            }
        }
    }

    private fun tryResumeSameParkWalk(lat: Double, lng: Double) {
        val previous = repository.findLatestWalkForDate(activeWalkDate) ?: return
        if (repository.wasInVehicleAfter(previous.endTimeMs)) return
        if (!isSameParkContinuation(previous, activeWalkDate, walkStartTimeMs, lat, lng)) return

        val resumedBreaks = mergeResumedWalkBreaks(previous, walkStartTimeMs)
        activeSessionId = previous.id
        activeWalkTitle = previous.title
        walkStartTimeMs = previous.startTimeMs
        stepsAtLastPoint = previous.steps
        walkSteps += previous.steps
        walkDistanceMeters = previous.distanceMeters
        walkPoints.addAll(previous.points)
        activeWalkBreaks.clear()
        activeWalkBreaks.addAll(resumedBreaks)
        justResumedFromBreak = true
    }

    private fun publishLiveState() {
        repository.updateLiveWalk(
            LiveWalkSnapshot(
                isRecording = isRecording,
                resumingWalkId = activeSessionId,
                startTimeMs = walkStartTimeMs,
                steps = walkSteps,
                distanceMeters = walkDistanceMeters,
                points = walkPoints.toList(),
                breaks = activeWalkBreaks.toList()
            )
        )
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun buildWalkTitle(startMs: Long): String {
        val hour = Instant.ofEpochMilli(startMs)
            .atZone(ZoneId.systemDefault())
            .hour
        return when (hour) {
            in 5..10 -> "Morning Walk"
            in 11..13 -> "Midday Walk"
            in 14..16 -> "Afternoon Walk"
            in 17..20 -> "Evening Walk"
            else -> "Night Walk"
        }
    }

    private fun cutOffVehicleWalk(pointTs: Long, nowMs: Long) {
        // Use a temporary vehicle cooldown without permanently blocking same-park resume,
        // in case urban/tree GPS multipath caused two brief high-speed jumps while walking.
        repository.setInVehicle(true, nowMs, confirmedVehicleTrip = false)
        rollbackTrailingFastPoints(pointTs)
        finishWalkIfActive()
    }

    companion object {
        private const val BURST_WINDOW_MS = 20_000L
        private const val BURST_START_STEPS = 6
        private const val ACTIVITY_MIN_STEPS_TO_START = 4
        private const val CADENCE_WINDOW_MS = 12_000L
        private const val IDLE_TIMEOUT_MS = 210_000L
        private const val STILL_EXIT_GRACE_MS = 150_000L
        private const val IDLE_CHECK_INTERVAL_MS = 10_000L
        private const val MAX_STEP_GAP_FOR_POINT_MS = 20_000L
        private const val STALE_PREWALK_TOLERANCE_MS = 5_000L
        private const val GPS_INTERVAL_MS = 4_000L
        private const val GPS_MIN_INTERVAL_MS = 3_000L
        private const val GPS_MAX_BATCH_DELAY_MS = 6_000L
        private const val GPS_MIN_DISTANCE_M = 4f
        private const val GMS_GPS_WATCHDOG_MS = 12_000L
        private const val MAX_ACCURACY_M = 28f
        private const val OPEN_SKY_POINT_ACCURACY_M = 9f
        private const val OPEN_SKY_MAX_MEDIAN_ACCURACY_M = 8.0f
        private const val MIN_POINT_SPACING_M = 8.0
        private const val OPEN_SKY_MIN_POINT_SPACING_M = 4.5
        private const val NOISE_ACCURACY_FACTOR = 0.65
        private const val RIDING_SUSPECT_SPEED_MPS = 2.5 // ~9.0 km/h unless high running cadence
        private const val INSTANT_VEHICLE_SPEED_MPS = 5.5 // ~19.8 km/h immediate vehicle threshold (2-strike)
        private const val MIN_RUNNING_CADENCE_SPS = 1.2
        private const val MIN_SAVE_STEPS = 90
        private const val MIN_SAVE_POINTS = 5
        private const val MIN_SAVE_DISTANCE_M = 100.0
        private const val MIN_DISPLACEMENT_M = 45.0
        private const val MIN_METERS_PER_STEP = 0.25
        private const val MAX_METERS_PER_STEP = 1.35
        private const val COMPACT_SAVE_STEPS = 250
        private const val COMPACT_SAVE_POINTS = 4
        private const val COMPACT_SAVE_DISTANCE_M = 60.0
        private const val COMPACT_DISPLACEMENT_M = 22.0
        private const val COMPACT_MIN_METERS_PER_STEP = 0.08
        private const val MAX_PARK_BREAK_MS = 90 * 60_000L
        private const val MIN_RECORDED_BREAK_MS = 60_000L
        private const val MAX_PARK_BOUNDARY_DIST_M = 350.0
        private const val MAX_BREAK_RESUME_DRIFT_M = 600.0

        internal fun mergeResumedWalkBreaks(
            previous: WalkSession,
            resumedStartMs: Long
        ): List<WalkBreak> {
            val out = previous.effectiveBreaks.toMutableList()
            val gapMs = resumedStartMs - previous.endTimeMs
            if (gapMs >= MIN_RECORDED_BREAK_MS) {
                val anchor = previous.points.lastOrNull()
                out.add(
                    WalkBreak(
                        startTimeMs = previous.endTimeMs,
                        endTimeMs = resumedStartMs,
                        lat = anchor?.lat,
                        lng = anchor?.lng
                    )
                )
            }
            return out
        }

        internal fun isSameParkContinuation(
            previous: WalkSession,
            candidateDate: String,
            candidateStartMs: Long,
            candidateLat: Double,
            candidateLng: Double
        ): Boolean {
            if (previous.date != candidateDate || previous.points.isEmpty()) return false
            val gapMs = candidateStartMs - previous.endTimeMs
            if (gapMs < -5_000L || gapMs > MAX_PARK_BREAK_MS) return false

            val distFromLast = previous.points.last().let { last ->
                haversineMeters(last.lat, last.lng, candidateLat, candidateLng)
            }
            if (distFromLast > MAX_BREAK_RESUME_DRIFT_M) return false

            val minToRoute = previous.points.minOf { pt ->
                haversineMeters(pt.lat, pt.lng, candidateLat, candidateLng)
            }
            return minToRoute <= MAX_PARK_BOUNDARY_DIST_M
        }

        internal fun isStepConsistentSegment(distM: Double, stepsDelta: Int): Boolean {
            return distM <= (stepsDelta * 1.50) + 45.0
        }

        internal fun isGenuineOutdoorWalk(
            points: List<RoutePoint>,
            steps: Int,
            distanceMeters: Double
        ): Boolean {
            if (steps <= 0 || points.isEmpty()) return false
            val metersPerStep = distanceMeters / steps.toDouble()
            if (metersPerStep > MAX_METERS_PER_STEP) return false

            val start = points.first()
            val maxDisplacement = points.maxOf { p ->
                haversineMeters(start.lat, start.lng, p.lat, p.lng)
            }

            // Standard full outdoor route walk
            if (
                points.size >= MIN_SAVE_POINTS &&
                steps >= MIN_SAVE_STEPS &&
                distanceMeters >= MIN_SAVE_DISTANCE_M &&
                metersPerStep >= MIN_METERS_PER_STEP &&
                maxDisplacement >= MIN_DISPLACEMENT_M
            ) {
                return true
            }

            // Compact open-sky outdoor workout (ghat stairs, hillside steps, small courtyard loops):
            // requires crisp open-sky GPS accuracy, sustained effort (>= 250 steps), and > 22m span.
            val accSamples = points.mapNotNull { it.accuracyM.takeIf { a -> a > 0f } }.sorted()
            val medianAccuracy = if (accSamples.isEmpty()) 99f else accSamples[accSamples.size / 2]
            return medianAccuracy <= OPEN_SKY_MAX_MEDIAN_ACCURACY_M &&
                points.size >= COMPACT_SAVE_POINTS &&
                steps >= COMPACT_SAVE_STEPS &&
                distanceMeters >= COMPACT_SAVE_DISTANCE_M &&
                metersPerStep >= COMPACT_MIN_METERS_PER_STEP &&
                maxDisplacement >= COMPACT_DISPLACEMENT_M
        }

        internal fun haversineMeters(
            lat1: Double,
            lng1: Double,
            lat2: Double,
            lng2: Double
        ): Double {
            val r = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLng = Math.toRadians(lng2 - lng1)
            val a = (
                sin(dLat / 2) * sin(dLat / 2) +
                    cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                    sin(dLng / 2) * sin(dLng / 2)
                ).coerceIn(0.0, 1.0)
            val c = 2 * atan2(sqrt(a), sqrt(1 - a))
            return r * c
        }
    }
}
