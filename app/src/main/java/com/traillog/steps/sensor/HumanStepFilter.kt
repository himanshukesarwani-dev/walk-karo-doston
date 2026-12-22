package com.traillog.steps.sensor

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Classifies gravity-free linear acceleration into physical human walking vs. stationary fidgeting
 * vs. high-frequency vehicle/shake chatter. Operates only during active motion windows.
 */
class ImuMotionAnalyzer {

    private data class MotionSample(
        val tsMs: Long,
        val mag: Float,
        val smoothMag: Float,
        val hfResidual: Float
    )

    private val window = ArrayDeque<MotionSample>()
    private val peakTimestampsMs = ArrayDeque<Long>()

    private var gravityInit = false
    private var gx = 0f
    private var gy = 0f
    private var gz = 0f

    private var lpInit = false
    private var lpx = 0f
    private var lpy = 0f
    private var lpz = 0f
    private var lastSampleTsMs = 0L

    private var peakArmed = false
    private var lastPeakTsMs = 0L
    private var burstPeakCount = 0

    fun onSample(
        ax: Float,
        ay: Float,
        az: Float,
        isLinear: Boolean,
        sensorTimestampMs: Long
    ) {
        val lx: Float
        val ly: Float
        val lz: Float
        if (isLinear) {
            lx = ax
            ly = ay
            lz = az
        } else {
            if (!gravityInit) {
                gx = ax
                gy = ay
                gz = az
                gravityInit = true
            } else {
                val dt = if (lastSampleTsMs > 0L) {
                    ((sensorTimestampMs - lastSampleTsMs).coerceIn(5L, 200L)) / 1000f
                } else {
                    0.025f
                }
                val alphaG = dt / (GRAVITY_TAU_SEC + dt)
                gx += alphaG * (ax - gx)
                gy += alphaG * (ay - gy)
                gz += alphaG * (az - gz)
            }
            lx = ax - gx
            ly = ay - gy
            lz = az - gz
        }

        val dtSec = if (lastSampleTsMs > 0L && sensorTimestampMs > lastSampleTsMs) {
            ((sensorTimestampMs - lastSampleTsMs).coerceIn(5L, 200L)) / 1000f
        } else {
            0.025f
        }
        lastSampleTsMs = sensorTimestampMs

        if (!lpInit) {
            lpx = lx
            lpy = ly
            lpz = lz
            lpInit = true
        } else {
            // 45 ms low-pass (~3.5 Hz cutoff): preserves 1.2-2.8 Hz human walking while separating 5-20 Hz chatter
            val alphaLp = dtSec / (WALK_LP_TAU_SEC + dtSec)
            lpx += alphaLp * (lx - lpx)
            lpy += alphaLp * (ly - lpy)
            lpz += alphaLp * (lz - lpz)
        }

        val mag = sqrt((lx * lx + ly * ly + lz * lz).toDouble()).toFloat()
        val smoothMag = sqrt((lpx * lpx + lpy * lpy + lpz * lpz).toDouble()).toFloat()
        val rx = lx - lpx
        val ry = ly - lpy
        val rz = lz - lpz
        val hfResidual = sqrt((rx * rx + ry * ry + rz * rz).toDouble()).toFloat()

        window.addLast(MotionSample(sensorTimestampMs, mag, smoothMag, hfResidual))
        while (window.isNotEmpty() && sensorTimestampMs - window.first().tsMs > WINDOW_SPAN_MS) {
            window.removeFirst()
        }

        if (!peakArmed && smoothMag >= IMU_PEAK_HIGH_MPS2) {
            peakArmed = true
        } else if (peakArmed && smoothMag <= IMU_PEAK_LOW_MPS2) {
            peakArmed = false
            if (lastPeakTsMs == 0L || sensorTimestampMs - lastPeakTsMs >= MIN_IMU_PEAK_GAP_MS) {
                lastPeakTsMs = sensorTimestampMs
                burstPeakCount++
                peakTimestampsMs.addLast(sensorTimestampMs)
                while (peakTimestampsMs.size > MAX_PEAKS ||
                    (peakTimestampsMs.isNotEmpty() && sensorTimestampMs - peakTimestampsMs.first() > PEAK_HISTORY_MS)
                ) {
                    peakTimestampsMs.removeFirst()
                }
            }
        }
    }

    fun hasDenseRecentWindow(nowTsMs: Long, minSpanMs: Long = 600L): Boolean {
        if (window.size < MIN_DENSE_SAMPLES) return false
        val firstTs = window.first().tsMs
        val lastTs = window.last().tsMs
        if (nowTsMs - lastTs > MAX_SAMPLE_STALENESS_MS) return false
        return (lastTs - firstTs) >= minSpanMs
    }

    fun isPhysicallyStill(nowTsMs: Long): Boolean {
        if (!hasDenseRecentWindow(nowTsMs, minSpanMs = STILLNESS_WINDOW_MS)) return false
        val recent = window.filter { nowTsMs - it.tsMs <= STILLNESS_WINDOW_MS }
        if (recent.size < 12) return false
        val walkRms = sqrt(recent.sumOf { (it.smoothMag * it.smoothMag).toDouble() } / recent.size).toFloat()
        val maxPeak = recent.maxOf { it.smoothMag }
        val minVal = recent.minOf { it.smoothMag }
        val meanMag = recent.sumOf { it.smoothMag.toDouble() } / recent.size
        val stdDev = sqrt(recent.sumOf { val d = it.smoothMag - meanMag; d * d } / recent.size).toFloat()
        val swing = maxPeak - minVal
        val timeSincePeak = if (lastPeakTsMs > 0L) nowTsMs - lastPeakTsMs else Long.MAX_VALUE
        val lowZeroReferenced = walkRms < STILL_WALK_RMS_MPS2 &&
            maxPeak < IMU_PEAK_HIGH_MPS2 &&
            timeSincePeak >= STILLNESS_WINDOW_MS
        // Handles phones whose virtual TYPE_LINEAR_ACCELERATION has a static calibration offset
        // while sitting completely motionless on a table or bed.
        val flatConstantBias = stdDev < STILL_FLAT_STDDEV_MPS2 && swing < STILL_FLAT_SWING_MPS2
        return lowZeroReferenced || flatConstantBias
    }

    fun isVibrationOrShakeChatter(nowTsMs: Long): Boolean {
        if (!hasDenseRecentWindow(nowTsMs, minSpanMs = 700L)) return false
        val recent = window.filter { nowTsMs - it.tsMs <= CHATTER_WINDOW_MS }
        if (recent.size < MIN_DENSE_SAMPLES) return false
        val walkRms = sqrt(recent.sumOf { (it.smoothMag * it.smoothMag).toDouble() } / recent.size).toFloat()
        val hfRms = sqrt(recent.sumOf { (it.hfResidual * it.hfResidual).toDouble() } / recent.size).toFloat()
        val chatterRatio = hfRms / walkRms.coerceAtLeast(0.15f)
        return hfRms >= CHATTER_MIN_HF_RMS_MPS2 && chatterRatio >= CHATTER_RATIO_THRESHOLD
    }

    fun recentImuPeakCount(windowMs: Long, nowTsMs: Long): Int {
        return peakTimestampsMs.count { nowTsMs - it in 0L..windowMs }
    }

    fun isImuCadenceWalking(nowTsMs: Long): Boolean {
        if (peakTimestampsMs.size >= 5) {
            val recentPeaks = peakTimestampsMs.filter { nowTsMs - it in 0L..6_000L }
            if (recentPeaks.size >= 5) {
                val intervals = (1 until recentPeaks.size).map { idx ->
                    (recentPeaks[idx] - recentPeaks[idx - 1]).toDouble()
                }.filter { it in 280.0..1_250.0 }
                if (intervals.size >= 4) {
                    val mean = intervals.average()
                    val variance = intervals.sumOf { val d = it - mean; d * d } / intervals.size
                    val cv = sqrt(variance) / mean
                    if (cv <= 0.34 && !isVibrationOrShakeChatter(nowTsMs)) return true
                }
            }
        }
        // Fallback when smoothMag stays dynamically elevated between pocket strides without dipping < 0.50:
        if (!hasDenseRecentWindow(nowTsMs, minSpanMs = 1_400L)) return false
        if (isPhysicallyStill(nowTsMs) || isVibrationOrShakeChatter(nowTsMs)) return false
        val recent = window.filter { nowTsMs - it.tsMs <= 1_800L }
        if (recent.size < 16) return false
        val mean = recent.sumOf { it.smoothMag.toDouble() } / recent.size
        val stdDev = sqrt(recent.sumOf { val d = it.smoothMag - mean; d * d } / recent.size).toFloat()
        val walkRms = sqrt(recent.sumOf { (it.smoothMag * it.smoothMag).toDouble() } / recent.size).toFloat()
        return walkRms in 0.70f..4.5f && stdDev >= 0.40f
    }

    fun resetBurstCounter() {
        burstPeakCount = 0
    }

    fun reset() {
        window.clear()
        peakTimestampsMs.clear()
        gravityInit = false
        lpInit = false
        lastSampleTsMs = 0L
        peakArmed = false
        lastPeakTsMs = 0L
        burstPeakCount = 0
    }

    companion object {
        private const val GRAVITY_TAU_SEC = 0.65f
        private const val WALK_LP_TAU_SEC = 0.045f
        private const val WINDOW_SPAN_MS = 2_600L
        private const val PEAK_HISTORY_MS = 12_000L
        private const val MAX_PEAKS = 24
        private const val MIN_DENSE_SAMPLES = 14
        private const val MAX_SAMPLE_STALENESS_MS = 450L
        private const val STILLNESS_WINDOW_MS = 1_150L
        private const val CHATTER_WINDOW_MS = 1_800L
        private const val STILL_WALK_RMS_MPS2 = 0.55f
        private const val STILL_FLAT_STDDEV_MPS2 = 0.14f
        private const val STILL_FLAT_SWING_MPS2 = 0.45f
        private const val IMU_PEAK_HIGH_MPS2 = 0.85f
        private const val IMU_PEAK_LOW_MPS2 = 0.50f
        private const val MIN_IMU_PEAK_GAP_MS = 280L
        private const val CHATTER_MIN_HF_RMS_MPS2 = 1.15f
        private const val CHATTER_RATIO_THRESHOLD = 0.92f
    }
}

/**
 * Filters out bike/scooter road vibrations, desk fidgeting, and post-walk hardware echoes
 * while keeping real short walks (e.g. 5-10 steps -> exact 5-10 steps, never >12) accurate.
 */
class HumanStepFilter {

    private val recentStepTimestampsMs = ArrayDeque<Long>()
    private val recentWallTimestampsMs = ArrayDeque<Long>()
    private val recentIntervalsMs = ArrayDeque<Long>()
    private val imuAnalyzer = ImuMotionAnalyzer()

    private var lastDetectorStepMs: Long = 0L
    private var lastImuSensorTsMs: Long = 0L
    private var lastImuWallMs: Long = 0L
    private var pendingCounterSteps: Int = 0
    private var pendingStartMs: Long = 0L
    private var lastVerifiedStepMs: Long = 0L
    private var gaitVerified: Boolean = false
    private var streakStartWallMs: Long = 0L
    private var committedInStreak: Int = 0
    private var stillnessConfirmedAtMs: Long = 0L

    fun onImuSample(
        ax: Float,
        ay: Float,
        az: Float,
        isLinear: Boolean,
        sensorTimestampMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (lastImuWallMs > 0L && nowMs - lastImuWallMs > MAX_IMU_WALL_STALENESS_MS) {
            imuAnalyzer.reset()
        }
        lastImuSensorTsMs = sensorTimestampMs
        lastImuWallMs = nowMs
        imuAnalyzer.onSample(ax, ay, az, isLinear, sensorTimestampMs)

        if (imuAnalyzer.isVibrationOrShakeChatter(sensorTimestampMs)) {
            discardUnverifiedAndSeal()
            return
        }

        if (imuAnalyzer.isPhysicallyStill(sensorTimestampMs)) {
            stillnessConfirmedAtMs = nowMs
            discardUnverifiedAndSeal()
            return
        }

        if (imuAnalyzer.recentImuPeakCount(2_000L, sensorTimestampMs) >= 2 &&
            imuAnalyzer.isImuCadenceWalking(sensorTimestampMs)
        ) {
            stillnessConfirmedAtMs = 0L
        }
    }

    fun markStillnessConfirmed(nowMs: Long = System.currentTimeMillis()) {
        stillnessConfirmedAtMs = nowMs
        discardUnverifiedAndSeal()
    }

    fun onSignificantMotion() {
        stillnessConfirmedAtMs = 0L
        imuAnalyzer.reset()
        lastImuSensorTsMs = 0L
        lastImuWallMs = 0L
    }

    private fun isImuFresh(nowMs: Long): Boolean {
        return lastImuSensorTsMs > 0L &&
            lastImuWallMs > 0L &&
            nowMs - lastImuWallMs in 0L..MAX_IMU_WALL_STALENESS_MS
    }

    fun isGaitVerified(): Boolean = gaitVerified

    fun isMotionChatterActive(nowMs: Long = lastImuWallMs): Boolean {
        return isImuFresh(nowMs) && imuAnalyzer.isVibrationOrShakeChatter(lastImuSensorTsMs)
    }

    fun isPhysicallyStill(nowMs: Long = lastImuWallMs): Boolean {
        return isImuFresh(nowMs) && imuAnalyzer.isPhysicallyStill(lastImuSensorTsMs)
    }

    fun onMotionStopped(nowMs: Long = System.currentTimeMillis()) {
        val elapsedSinceLastStep = if (lastVerifiedStepMs > 0L) nowMs - lastVerifiedStepMs else Long.MAX_VALUE
        if (gaitVerified && elapsedSinceLastStep >= POST_STOP_TAIL_LOCK_MS) {
            gaitVerified = false
            pendingCounterSteps = 0
            pendingStartMs = 0L
            recentIntervalsMs.clear()
            recentStepTimestampsMs.clear()
            committedInStreak = 0
            streakStartWallMs = 0L
        } else if (!gaitVerified && pendingStartMs > 0L && nowMs - pendingStartMs >= POST_STOP_TAIL_LOCK_MS) {
            pendingCounterSteps = 0
            pendingStartMs = 0L
            recentIntervalsMs.clear()
            recentStepTimestampsMs.clear()
        }
    }

    fun onDetectorStep(stepTimestampMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (lastDetectorStepMs > 0L) {
            val dt = stepTimestampMs - lastDetectorStepMs
            if (dt < 0L) return gaitVerified
            // Sub-260ms (>3.8 steps/sec) is mechanical buzz or bumpy wheel chatter, not human gait.
            if (dt < MIN_HUMAN_STEP_INTERVAL_MS) {
                return gaitVerified
            }
            if (dt > GAIT_RESET_GAP_MS) {
                resetStreak()
            } else {
                recentIntervalsMs.addLast(dt)
                while (recentIntervalsMs.size > INTERVAL_WINDOW_SIZE) {
                    recentIntervalsMs.removeFirst()
                }
            }
        }

        lastDetectorStepMs = stepTimestampMs
        recentStepTimestampsMs.addLast(stepTimestampMs)
        recentWallTimestampsMs.addLast(nowMs)
        while (recentStepTimestampsMs.size > STEP_WINDOW_SIZE) {
            recentStepTimestampsMs.removeFirst()
        }
        while (recentWallTimestampsMs.size > STEP_WINDOW_SIZE) {
            recentWallTimestampsMs.removeFirst()
        }

        val imuFresh = isImuFresh(nowMs)
        val imuChatter = imuFresh && imuAnalyzer.isVibrationOrShakeChatter(lastImuSensorTsMs)
        if (imuChatter) {
            discardUnverifiedAndSeal()
            return false
        }

        if (imuFresh && imuAnalyzer.isPhysicallyStill(lastImuSensorTsMs)) {
            stillnessConfirmedAtMs = nowMs
            discardUnverifiedAndSeal()
            return false
        }

        if (isCadenceRegular()) {
            stillnessConfirmedAtMs = 0L
            if (!gaitVerified) {
                streakStartWallMs = nowMs
                committedInStreak = 0
            }
            gaitVerified = true
            lastVerifiedStepMs = nowMs
        } else if (gaitVerified && nowMs - lastVerifiedStepMs > VERIFIED_GRACE_MS) {
            gaitVerified = false
            committedInStreak = 0
            streakStartWallMs = 0L
        }
        return gaitVerified
    }

    /**
     * Evaluates a delta from `Sensor.TYPE_STEP_COUNTER`.
     * Prevents pre-walk desk/pocket pickups from leaking into future walks, drops bike/shake chatter,
     * drops stationary hardware hallucinations, and caps single-burst hardware quantization inflation.
     */
    fun filterCounterDelta(
        rawDelta: Int,
        nowMs: Long = System.currentTimeMillis(),
        hasStepDetector: Boolean
    ): Int {
        if (rawDelta <= 0) {
            expireStalePending(nowMs)
            return 0
        }

        // Fast reject if live IMU sees road chatter or physical stillness
        val imuFresh = isImuFresh(nowMs)
        if (imuFresh) {
            if (imuAnalyzer.isVibrationOrShakeChatter(lastImuSensorTsMs)) {
                discardUnverifiedAndSeal()
                return 0
            }
            if (imuAnalyzer.isPhysicallyStill(lastImuSensorTsMs)) {
                stillnessConfirmedAtMs = nowMs
                discardUnverifiedAndSeal()
                return 0
            }
        }

        if (!hasStepDetector) {
            // Fallback for devices lacking TYPE_STEP_DETECTOR:
            // If IMU shows real cadence OR >= 5 steps confirm walk
            if (gaitVerified && nowMs - lastVerifiedStepMs <= VERIFIED_GRACE_MS) {
                lastVerifiedStepMs = nowMs
                return clampIfImuDense(rawDelta)
            }
            if (pendingStartMs > 0L && nowMs - pendingStartMs > PENDING_EXPIRY_MS) {
                pendingCounterSteps = 0
                pendingStartMs = 0L
            }
            pendingCounterSteps += rawDelta
            if (pendingStartMs == 0L) pendingStartMs = nowMs

            val imuCadenceOk = lastImuSensorTsMs > 0L && imuAnalyzer.isImuCadenceWalking(lastImuSensorTsMs)
            if (pendingCounterSteps >= MIN_FALLBACK_CONFIRM_STEPS || (imuCadenceOk && pendingCounterSteps >= 4)) {
                val release = clampIfImuDense(pendingCounterSteps)
                pendingCounterSteps = 0
                pendingStartMs = 0L
                gaitVerified = true
                lastVerifiedStepMs = nowMs
                streakStartWallMs = nowMs
                committedInStreak = release
                return release
            }
            return 0
        }

        expireStalePending(nowMs)

        if (gaitVerified && nowMs - lastVerifiedStepMs <= VERIFIED_GRACE_MS) {
            val combined = pendingCounterSteps + rawDelta
            pendingCounterSteps = 0
            pendingStartMs = 0L
            lastVerifiedStepMs = nowMs
            val allowed = clampStepIncrementInStreak(combined, nowMs)
            committedInStreak += allowed
            return allowed
        }

        if (pendingStartMs > 0L && nowMs - pendingStartMs > PENDING_EXPIRY_MS) {
            pendingCounterSteps = 0
            pendingStartMs = 0L
        }
        pendingCounterSteps += rawDelta
        if (pendingStartMs == 0L) pendingStartMs = nowMs

        val imuCadenceOk = lastImuSensorTsMs > 0L &&
            imuAnalyzer.isImuCadenceWalking(lastImuSensorTsMs) &&
            pendingCounterSteps >= MIN_IMU_FALLBACK_BATCH
        // When the phone was pocketed/screen-off, the SoC sensor hub may flush >= 12 real continuous
        // walking steps at once without live TYPE_STEP_DETECTOR pulses. Reject it whenever stillness
        // was recently confirmed (until real motion occurs) or delta exceeds one plausible burst.
        val stillnessRecentlyConfirmed = stillnessConfirmedAtMs > 0L &&
            nowMs - stillnessConfirmedAtMs in 0L until STILLNESS_WAKE_COOLDOWN_MS
        val hardwareCoProcessorWakeBatch = rawDelta in HARDWARE_WAKE_BATCH_MIN_STEPS..MAX_PLAUSIBLE_WAKE_BATCH_STEPS &&
            !stillnessRecentlyConfirmed &&
            !isMotionChatterActive(nowMs) &&
            !isPhysicallyStill(nowMs)

        if (isCadenceRegular() || imuCadenceOk || hardwareCoProcessorWakeBatch) {
            gaitVerified = true
            lastVerifiedStepMs = nowMs
            streakStartWallMs = pendingStartMs.takeIf { it > 0L } ?: nowMs
            val release = if (hardwareCoProcessorWakeBatch && recentWallTimestampsMs.isEmpty()) {
                clampIfImuDense(pendingCounterSteps, nowMs)
            } else {
                clampInitialBurst(pendingCounterSteps, nowMs)
            }
            pendingCounterSteps = 0
            pendingStartMs = 0L
            committedInStreak = release
            return release
        }
        return 0
    }

    /**
     * Releases buffered hardware steps once live IMU proves rhythmic walking, preventing batched
     * OEM counter updates from timing out after a brief pause or cooldown lock.
     */
    fun confirmPendingWithImu(nowMs: Long = System.currentTimeMillis()): Int {
        if (pendingCounterSteps < MIN_IMU_FALLBACK_BATCH || pendingStartMs <= 0L) return 0
        if (nowMs - pendingStartMs > PENDING_EXPIRY_MS) {
            pendingCounterSteps = 0
            pendingStartMs = 0L
            return 0
        }
        if (!isImuFresh(nowMs) || isPhysicallyStill(nowMs) || isMotionChatterActive(nowMs)) {
            return 0
        }
        if (!imuAnalyzer.isImuCadenceWalking(lastImuSensorTsMs)) {
            return 0
        }

        stillnessConfirmedAtMs = 0L
        gaitVerified = true
        lastVerifiedStepMs = nowMs
        streakStartWallMs = pendingStartMs
        // Hardware batch accumulated before IMU woke up: release full plausible batch once walking cadence is proven.
        val release = pendingCounterSteps.coerceAtMost(MAX_PLAUSIBLE_WAKE_BATCH_STEPS)
        pendingCounterSteps = 0
        pendingStartMs = 0L
        committedInStreak = release
        return release
    }

    private fun clampInitialBurst(steps: Int, nowMs: Long = lastImuWallMs): Int {
        if (steps <= 0) return 0
        // Cap initial confirmation burst if IMU was actively streaming and saw fewer physical cycles,
        // or if unverified spikes > max plausible ramp-up.
        val detectorCount = recentWallTimestampsMs.size
        val imuCeiling = if (isImuFresh(nowMs) && imuAnalyzer.hasDenseRecentWindow(lastImuSensorTsMs, minSpanMs = 1_150L)) {
            val imuPeaks = imuAnalyzer.recentImuPeakCount(6_000L, lastImuSensorTsMs)
            when {
                imuAnalyzer.isPhysicallyStill(lastImuSensorTsMs) -> 0
                imuPeaks >= 3 -> imuPeaks + 2
                else -> Int.MAX_VALUE
            }
        } else {
            Int.MAX_VALUE
        }
        val detectorCeiling = if (detectorCount >= MIN_CONFIRM_INTERVALS + 1) detectorCount + 2 else Int.MAX_VALUE
        val tightestCeiling = minOf(imuCeiling, detectorCeiling)
        return if (tightestCeiling < Int.MAX_VALUE) steps.coerceAtMost(tightestCeiling) else steps
    }

    private fun clampStepIncrementInStreak(delta: Int, nowMs: Long): Int {
        if (delta <= 0) return 0
        // Prevent single erratic hardware burst (>4 steps/sec) from adding phantom counts
        val elapsedSec = if (streakStartWallMs > 0L) {
            ((nowMs - streakStartWallMs).coerceAtLeast(1_000L)) / 1000.0
        } else {
            1.0
        }
        val maxPlausibleTotal = (elapsedSec * MAX_WALK_STEPS_PER_SEC + 3.0).toInt()
        val remainingPlausible = (maxPlausibleTotal - committedInStreak).coerceAtLeast(delta.coerceAtMost(3))
        var capped = delta.coerceAtMost(remainingPlausible)

        if (isImuFresh(nowMs) && imuAnalyzer.hasDenseRecentWindow(lastImuSensorTsMs, minSpanMs = 1_150L)) {
            val imuPeaks = imuAnalyzer.recentImuPeakCount(4_000L, lastImuSensorTsMs)
            capped = when {
                imuAnalyzer.isPhysicallyStill(lastImuSensorTsMs) -> 0
                imuPeaks >= 2 && capped > imuPeaks + 2 -> imuPeaks + 2
                else -> capped
            }
        }
        return capped.coerceAtLeast(0)
    }

    private fun clampIfImuDense(steps: Int, nowMs: Long = lastImuWallMs): Int {
        if (isImuFresh(nowMs) && imuAnalyzer.hasDenseRecentWindow(lastImuSensorTsMs, minSpanMs = 1_150L)) {
            if (imuAnalyzer.isPhysicallyStill(lastImuSensorTsMs)) return 0
            val imuPeaks = imuAnalyzer.recentImuPeakCount(6_000L, lastImuSensorTsMs)
            if (imuPeaks >= 3) {
                return steps.coerceAtMost(imuPeaks + 2)
            }
        }
        return steps
    }

    fun recentStepCount(windowMs: Long = 4_500L, nowMs: Long = System.currentTimeMillis()): Int {
        return recentWallTimestampsMs.count { nowMs - it in 0..windowMs }
    }

    fun recentStepsPerSecond(nowMs: Long = System.currentTimeMillis(), windowMs: Long = 10_000L): Double {
        val count = recentWallTimestampsMs.count { nowMs - it in 0..windowMs }
        return count / (windowMs / 1000.0)
    }

    fun clearPendingCounterBuffer() {
        pendingCounterSteps = 0
        pendingStartMs = 0L
        gaitVerified = false
        streakStartWallMs = 0L
        committedInStreak = 0
    }

    fun resetAll() {
        recentStepTimestampsMs.clear()
        recentWallTimestampsMs.clear()
        recentIntervalsMs.clear()
        imuAnalyzer.reset()
        lastDetectorStepMs = 0L
        lastImuSensorTsMs = 0L
        lastImuWallMs = 0L
        pendingCounterSteps = 0
        pendingStartMs = 0L
        lastVerifiedStepMs = 0L
        gaitVerified = false
        streakStartWallMs = 0L
        committedInStreak = 0
        stillnessConfirmedAtMs = 0L
    }

    private fun discardUnverifiedAndSeal() {
        recentIntervalsMs.clear()
        recentStepTimestampsMs.clear()
        recentWallTimestampsMs.clear()
        pendingCounterSteps = 0
        pendingStartMs = 0L
        gaitVerified = false
        streakStartWallMs = 0L
        committedInStreak = 0
    }

    private fun resetStreak() {
        // Critical fix: also discard stale pre-walk pendingCounterSteps so old desk/pickup bumps
        // cannot piggyback on top of a new 10-step walk!
        val wasVerified = gaitVerified
        recentIntervalsMs.clear()
        recentStepTimestampsMs.clear()
        recentWallTimestampsMs.clear()
        gaitVerified = false
        if (!wasVerified) {
            pendingCounterSteps = 0
            pendingStartMs = 0L
        }
        streakStartWallMs = 0L
        committedInStreak = 0
    }

    private fun expireStalePending(nowMs: Long) {
        if (pendingCounterSteps > 0 && pendingStartMs > 0L && nowMs - pendingStartMs > PENDING_EXPIRY_MS) {
            pendingCounterSteps = 0
            pendingStartMs = 0L
            if (nowMs - lastVerifiedStepMs > VERIFIED_GRACE_MS) {
                gaitVerified = false
                streakStartWallMs = 0L
                committedInStreak = 0
            }
        }
    }

    private fun isCadenceRegular(): Boolean {
        if (recentIntervalsMs.size < MIN_CONFIRM_INTERVALS) return false
        val mean = recentIntervalsMs.average()
        if (mean < MIN_MEAN_INTERVAL_MS || mean > MAX_MEAN_INTERVAL_MS) return false
        val variance = recentIntervalsMs.sumOf { dt ->
            val diff = dt - mean
            diff * diff
        } / recentIntervalsMs.size
        val cv = sqrt(variance) / mean
        return cv <= MAX_INTERVAL_CV
    }

    companion object {
        private const val MIN_HUMAN_STEP_INTERVAL_MS = 260L
        private const val GAIT_RESET_GAP_MS = 1_850L
        private const val VERIFIED_GRACE_MS = 4_000L
        private const val POST_STOP_TAIL_LOCK_MS = 1_000L
        private const val PENDING_EXPIRY_MS = 8_500L
        private const val MIN_CONFIRM_INTERVALS = 3 // 4 rhythmic steps (~1.8s) locks fast while blocking 1-3 bump shakes
        private const val MIN_FALLBACK_CONFIRM_STEPS = 5
        private const val MIN_IMU_FALLBACK_BATCH = 4
        private const val HARDWARE_WAKE_BATCH_MIN_STEPS = 8
        private const val MAX_PLAUSIBLE_WAKE_BATCH_STEPS = 5_000
        private const val STILLNESS_WAKE_COOLDOWN_MS = 15 * 60_000L
        private const val MAX_IMU_WALL_STALENESS_MS = 2_500L
        private const val INTERVAL_WINDOW_SIZE = 10
        private const val STEP_WINDOW_SIZE = 24
        private const val MIN_MEAN_INTERVAL_MS = 300.0
        private const val MAX_MEAN_INTERVAL_MS = 1_250.0
        private const val MAX_INTERVAL_CV = 0.34
        private const val MAX_WALK_STEPS_PER_SEC = 3.5
    }
}

/**
 * Software fallback step detector using `Sensor.TYPE_ACCELEROMETER` for phones that lack
 * hardware `TYPE_STEP_COUNTER` / `TYPE_STEP_DETECTOR` chips. Routes peaks through [HumanStepFilter]
 * so shakes and vehicle chatter stay ignored.
 */
class AccelerometerStepDetector(
    private val stepFilter: HumanStepFilter = HumanStepFilter()
) {
    private var avgMag = 0f
    private var initialized = false
    private var peakArmed = false
    private var lastStepMs = 0L

    fun onAccelerometerSample(
        ax: Float,
        ay: Float,
        az: Float,
        sensorTimestampMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val mag = sqrt((ax * ax + ay * ay + az * az).toDouble()).toFloat()
        if (!initialized) {
            avgMag = mag
            initialized = true
            return 0
        }
        avgMag = 0.90f * avgMag + 0.10f * mag
        val net = mag - avgMag

        if (!peakArmed && net >= PEAK_HIGH_MPS2) {
            peakArmed = true
            return 0
        }

        if (peakArmed && net <= PEAK_LOW_MPS2) {
            peakArmed = false
            if (lastStepMs == 0L || sensorTimestampMs - lastStepMs >= MIN_PEAK_GAP_MS) {
                lastStepMs = sensorTimestampMs
                stepFilter.onDetectorStep(sensorTimestampMs, nowMs)
                return stepFilter.filterCounterDelta(1, nowMs, hasStepDetector = true)
            }
        }
        return 0
    }

    fun reset() {
        initialized = false
        peakArmed = false
        lastStepMs = 0L
        stepFilter.resetAll()
    }

    companion object {
        private const val PEAK_HIGH_MPS2 = 1.65f
        private const val PEAK_LOW_MPS2 = 0.45f
        private const val MIN_PEAK_GAP_MS = 280L
    }
}
