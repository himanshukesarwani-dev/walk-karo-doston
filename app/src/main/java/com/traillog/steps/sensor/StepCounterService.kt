package com.traillog.steps.sensor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.traillog.steps.MainActivity
import com.traillog.steps.R
import com.traillog.steps.data.StepRepository
import java.text.NumberFormat
import java.time.LocalDate

class StepCounterService : Service(), SensorEventListener {

    private lateinit var sensorManager: SensorManager
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationManager: LocationManager
    private lateinit var repository: StepRepository
    private lateinit var walkTracker: AutoWalkTracker
    private val stepFilter = HumanStepFilter()
    private val accelerometerFallback = AccelerometerStepDetector(stepFilter)
    private var stepCounterSensor: Sensor? = null
    private var stepDetectorSensor: Sensor? = null
    private var hasWakeStepDetector = false
    private var linearAccelSensor: Sensor? = null
    private var accelerometerSensor: Sensor? = null
    private var significantMotionSensor: Sensor? = null
    private var isForegroundActive = false
    private var hasLocationForegroundType = false
    private var transitionsRegistered = false
    private var activityUpdatesActive = false
    private var sensorsRegistered = false
    private var imuRegistered = false
    private var detectorFlushCounter = 0
    private var lastVehicleProbeMs = 0L
    private var vehicleSpeedStrikes = 0
    private var lastProbeWakeLockMs = 0L
    private var lastNotificationSteps = -1
    private var lastNotificationAtMs = 0L
    private var lastNotificationStatusSig = ""
    private var probeWakeLock: PowerManager.WakeLock? = null
    private var lastServiceDate = LocalDate.now().toString()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingVehicleExitRunnable: Runnable? = null
    private val imuIdleStopRunnable = Runnable {
        if (stepFilter.isPhysicallyStill()) {
            stepFilter.markStillnessConfirmed()
        }
        unregisterImuVerification()
        stepFilter.onMotionStopped()
        armSignificantMotion()
    }
    private val dayRolloverReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDayRolloverIfNeeded(forceUpdate = intent?.action == Intent.ACTION_DATE_CHANGED)
        }
    }
    private var dayReceiverRegistered = false

    private val significantMotionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            if (!isServiceRunning) return
            stepFilter.onSignificantMotion()
            acquireProbeWakeLock(4_500L)
            registerStepSensors()
            flushHardwareStepCounter()
            armSignificantMotion()
        }
    }

    private fun acquireProbeWakeLock(durationMs: Long) {
        val nowMs = System.currentTimeMillis()
        if (probeWakeLock?.isHeld == true && nowMs - lastProbeWakeLockMs < durationMs / 2) return
        lastProbeWakeLockMs = nowMs
        runCatching {
            val wl = probeWakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TrailLog::MotionProbe")
                .also {
                    it.setReferenceCounted(false)
                    probeWakeLock = it
                }
            wl.acquire(durationMs)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        repository = StepRepository.getInstance(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        // Prefer wake-up TYPE_STEP_DETECTOR when available; if this phone lacks wake-up
        // step detector hardware, promote wake-up TYPE_STEP_COUNTER so screen-off walks count.
        val wakeStepDetector = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR, true)
        hasWakeStepDetector = wakeStepDetector != null
        stepDetectorSensor = wakeStepDetector
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
        stepCounterSensor = if (!hasWakeStepDetector) {
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER, true)
                ?: sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        } else {
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
                ?: sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER, true)
        }
        linearAccelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        accelerometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        significantMotionSensor = sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        walkTracker = AutoWalkTracker(
            context = this,
            repository = repository,
            onStateUpdated = {
                updateNotification(currentTodaySteps())
                if (walkTracker.isWalkActive() || repository.isInVehicle()) {
                    startActivityUpdates()
                } else {
                    stopActivityUpdates()
                    armSignificantMotion()
                }
            }
        )
        createNotificationChannel()
        registerDayRolloverReceiver()
    }

    private fun registerDayRolloverReceiver() {
        if (dayReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                dayRolloverReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            dayReceiverRegistered = true
        }
    }

    private fun syncDayRolloverIfNeeded(forceUpdate: Boolean = false) {
        val today = LocalDate.now().toString()
        if (today != lastServiceDate || forceUpdate) {
            lastServiceDate = today
            repository.ensureTodayEntryInitialized()
            updateNotification(currentTodaySteps())
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromUi = intent?.getBooleanExtra(EXTRA_FROM_UI, false) ?: false
        val startedViaForeground = intent?.getBooleanExtra(EXTRA_FOREGROUND_DISPATCH, true) ?: true
        if (startedViaForeground || !isForegroundActive) {
            if (!startForegroundCompat(buildNotification(currentTodaySteps()), fromUi)) {
                return START_NOT_STICKY
            }
        }

        when (intent?.action) {
            ACTION_STOP -> {
                mainHandler.removeCallbacksAndMessages(null)
                pendingVehicleExitRunnable = null
                stopActivityUpdates()
                unregisterActivityTransitions()
                stepFilter.resetAll()
                accelerometerFallback.reset()
                walkTracker.stop()
                @Suppress("DEPRECATION")
                stopForeground(true)
                isForegroundActive = false
                hasLocationForegroundType = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_WALK_ENTER -> {
                acquireProbeWakeLock(6_000L)
                registerStepSensors()
                startActivityUpdates()
                flushHardwareStepCounter()
                walkTracker.onActivityTransitionWalkStarted()
                return START_STICKY
            }
            ACTION_WALK_EXIT -> {
                flushHardwareStepCounter()
                walkTracker.onActivityTransitionStill()
                if (!walkTracker.isWalkActive() && !repository.isInVehicle()) {
                    stopActivityUpdates()
                }
                return START_STICKY
            }
            ACTION_VEHICLE_STATE -> {
                val inVehicle = intent.getBooleanExtra(EXTRA_IN_VEHICLE, false)
                val confirmedVehicleTrip = intent.getBooleanExtra(EXTRA_CONFIRMED_VEHICLE_TRIP, false)
                pendingVehicleExitRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingVehicleExitRunnable = null
                if (inVehicle) {
                    // Activate vehicle suppression first so flushed HAL samples drop immediately.
                    repository.setInVehicle(true, confirmedVehicleTrip = confirmedVehicleTrip)
                    flushHardwareStepCounter()
                    stepFilter.resetAll()
                    accelerometerFallback.reset()
                    walkTracker.finishWalkIfActive()
                    startActivityUpdates()
                } else {
                    // Flush HAL batch while vehicle suppression is still on, then exit vehicle mode shortly after.
                    flushHardwareStepCounter()
                    val exitRunnable = Runnable {
                        pendingVehicleExitRunnable = null
                        repository.setInVehicle(false, confirmedVehicleTrip = confirmedVehicleTrip)
                        if (!walkTracker.isWalkActive()) {
                            stopActivityUpdates()
                        }
                        updateNotification(currentTodaySteps(), force = true)
                    }
                    pendingVehicleExitRunnable = exitRunnable
                    mainHandler.postDelayed(exitRunnable, 280L)
                }
                updateNotification(currentTodaySteps(), force = true)
                return START_STICKY
            }
            ACTION_FLUSH -> {
                registerStepSensors()
                flushHardwareStepCounter()
                return START_STICKY
            }
            ACTION_FORCE_FINISH -> {
                flushHardwareStepCounter()
                walkTracker.finishWalkIfActive()
                return START_STICKY
            }
            ACTION_FORCE_START -> {
                registerStepSensors()
                flushHardwareStepCounter()
                walkTracker.forceStartTestWalk()
                return START_STICKY
            }
        }

        registerStepSensors()
        flushHardwareStepCounter()
        armSignificantMotion()
        registerActivityTransitions()

        return START_STICKY
    }

    private fun registerStepSensors() {
        if (sensorsRegistered) return
        var anyRegistered = false
        val counterBatchUs = if (hasWakeStepDetector) 1_500_000 else 0
        stepCounterSensor?.let { sensor ->
            if (sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL, counterBatchUs)) {
                anyRegistered = true
            }
        }
        stepDetectorSensor?.let { detector ->
            if (sensorManager.registerListener(this, detector, SensorManager.SENSOR_DELAY_NORMAL, 0)) {
                anyRegistered = true
            }
        }
        if (stepCounterSensor == null && stepDetectorSensor == null) {
            accelerometerSensor?.let { accel ->
                if (sensorManager.registerListener(this, accel, 25_000)) {
                    anyRegistered = true
                }
            }
        }
        sensorsRegistered = anyRegistered
    }

    private fun activateImuVerification() {
        if (stepCounterSensor == null && stepDetectorSensor == null) return
        val imuSensor = linearAccelSensor ?: accelerometerSensor ?: return
        if (!imuRegistered) {
            // 40 Hz (25 ms) sampling only while active steps arrive: near-zero battery when idle
            if (sensorManager.registerListener(this, imuSensor, 25_000)) {
                imuRegistered = true
            }
        }
        mainHandler.removeCallbacks(imuIdleStopRunnable)
        mainHandler.postDelayed(imuIdleStopRunnable, IMU_IDLE_TIMEOUT_MS)
    }

    private fun unregisterImuVerification() {
        mainHandler.removeCallbacks(imuIdleStopRunnable)
        if (!imuRegistered) return
        val imuSensor = linearAccelSensor ?: accelerometerSensor
        if (imuSensor != null) {
            runCatching { sensorManager.unregisterListener(this, imuSensor) }
        }
        imuRegistered = false
    }

    private fun flushHardwareStepCounter() {
        runCatching {
            sensorManager.flush(this)
        }
    }

    private fun armSignificantMotion() {
        significantMotionSensor?.let { sensor ->
            runCatching {
                sensorManager.cancelTriggerSensor(significantMotionListener, sensor)
                sensorManager.requestTriggerSensor(significantMotionListener, sensor)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerActivityTransitions() {
        if (transitionsRegistered || !hasActivityPermission()) return
        val transitions = listOf(
            DetectedActivity.WALKING,
            DetectedActivity.ON_FOOT,
            DetectedActivity.RUNNING,
            DetectedActivity.IN_VEHICLE,
            DetectedActivity.ON_BICYCLE
        ).flatMap { activity ->
            listOf(
                ActivityTransition.Builder()
                    .setActivityType(activity)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                    .build(),
                ActivityTransition.Builder()
                    .setActivityType(activity)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT)
                    .build()
            )
        } + ActivityTransition.Builder()
            .setActivityType(DetectedActivity.STILL)
            .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
            .build()

        val request = ActivityTransitionRequest(transitions)
        runCatching {
            ActivityRecognition.getClient(this)
                .requestActivityTransitionUpdates(request, transitionPendingIntent())
                .addOnSuccessListener { transitionsRegistered = true }
        }
    }

    @SuppressLint("MissingPermission")
    private fun unregisterActivityTransitions() {
        if (!transitionsRegistered) return
        runCatching {
            ActivityRecognition.getClient(this)
                .removeActivityTransitionUpdates(transitionPendingIntent())
        }
        transitionsRegistered = false
    }

    private fun transitionPendingIntent(): PendingIntent {
        val intent = Intent(this, ActivityTransitionReceiver::class.java)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(this, 2002, intent, flags)
    }

    private fun activityRecognitionPendingIntent(): PendingIntent {
        val intent = Intent(this, ActivityTransitionReceiver::class.java)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(this, 2003, intent, flags)
    }

    @SuppressLint("MissingPermission")
    private fun startActivityUpdates() {
        if (activityUpdatesActive || !hasActivityPermission()) return
        runCatching {
            ActivityRecognition.getClient(this)
                .requestActivityUpdates(12_000L, activityRecognitionPendingIntent())
                .addOnSuccessListener { activityUpdatesActive = true }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopActivityUpdates() {
        if (!activityUpdatesActive) return
        runCatching {
            ActivityRecognition.getClient(this)
                .removeActivityUpdates(activityRecognitionPendingIntent())
        }
        activityUpdatesActive = false
    }

    private fun startForegroundCompat(notification: Notification, fromUi: Boolean): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val canUseLocationType = hasLocationPermission() &&
                    (fromUi || hasBackgroundLocationPermission() || hasLocationForegroundType)
                val serviceType = if (canUseLocationType) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
                }
                try {
                    startForeground(NOTIFICATION_ID, notification, serviceType)
                    hasLocationForegroundType =
                        (serviceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) != 0
                } catch (_: SecurityException) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
                    hasLocationForegroundType = false
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
                hasLocationForegroundType = hasLocationPermission()
            }
            isForegroundActive = true
            true
        } catch (_: SecurityException) {
            isForegroundActive = false
            hasLocationForegroundType = false
            stopSelf()
            false
        } catch (_: IllegalStateException) {
            isForegroundActive = false
            hasLocationForegroundType = false
            stopSelf()
            false
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        when (event?.sensor?.type) {
            Sensor.TYPE_STEP_COUNTER -> {
                val totalSinceBoot = event.values.firstOrNull() ?: return
                val nowMs = System.currentTimeMillis()
                val rawDelta = repository.consumeRawHardwareDelta(totalSinceBoot)
                if (rawDelta > 0) {
                    if (rawDelta >= 3 && !repository.isInVehicle(nowMs)) {
                        acquireProbeWakeLock(4_500L)
                    }
                    activateImuVerification()
                }
                if (repository.isInVehicle(nowMs)) {
                    // Only clear pending counter backlog so TYPE_STEP_DETECTOR exit cadence stays intact.
                    stepFilter.clearPendingCounterBuffer()
                    updateNotification(currentTodaySteps())
                    return
                }
                val verifiedDelta = stepFilter.filterCounterDelta(
                    rawDelta = rawDelta,
                    nowMs = nowMs,
                    hasStepDetector = stepDetectorSensor != null
                )
                if (verifiedDelta > 0) {
                    repository.commitVerifiedSteps(verifiedDelta)
                    walkTracker.onStepDelta(verifiedDelta)
                } else if (rawDelta >= 6 && stepFilter.recentStepsPerSecond(nowMs) >= 0.6) {
                    startActivityUpdates()
                }
                updateNotification(currentTodaySteps())
            }
            Sensor.TYPE_STEP_DETECTOR -> {
                val nowMs = System.currentTimeMillis()
                val stepTimestampMs = event.timestamp / 1_000_000L
                acquireProbeWakeLock(4_500L)
                activateImuVerification()
                val gaitOk = stepFilter.onDetectorStep(stepTimestampMs, nowMs)
                val recentStepCount = stepFilter.recentStepCount(4_500L, nowMs)
                if (!walkTracker.isWalkActive() && recentStepCount >= 3) {
                    walkTracker.prewarmStartAnchor()
                }
                if (repository.isInVehicle(nowMs)) {
                    if (gaitOk) {
                        probeVehicleExitOnRhythmicWalk(nowMs)
                    }
                    return
                }
                if (recentStepCount >= 3 && stepFilter.recentStepsPerSecond(nowMs) >= 0.7) {
                    startActivityUpdates()
                    probeVehicleEntryIfFastMoving(nowMs, cadenceSps = stepFilter.recentStepsPerSecond(nowMs))
                }
                if (stepCounterSensor == null) {
                    val fallbackDelta = stepFilter.filterCounterDelta(
                        rawDelta = 1,
                        nowMs = nowMs,
                        hasStepDetector = true
                    )
                    if (fallbackDelta > 0) {
                        repository.commitVerifiedSteps(fallbackDelta)
                        walkTracker.onStepDelta(fallbackDelta)
                        updateNotification(currentTodaySteps())
                    }
                } else {
                    if (gaitOk) {
                        walkTracker.onStepDetectedPing()
                    }
                    detectorFlushCounter++
                    val shouldFlush = if (walkTracker.isWalkActive()) {
                        detectorFlushCounter >= 8
                    } else {
                        recentStepCount >= 3 || detectorFlushCounter >= 4
                    }
                    if (shouldFlush) {
                        detectorFlushCounter = 0
                        flushHardwareStepCounter()
                    }
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (event.values.size < 3) return
                val nowMs = System.currentTimeMillis()
                val sampleTsMs = event.timestamp / 1_000_000L
                stepFilter.onImuSample(
                    ax = event.values[0],
                    ay = event.values[1],
                    az = event.values[2],
                    isLinear = true,
                    sensorTimestampMs = sampleTsMs,
                    nowMs = nowMs
                )
                if (!repository.isInVehicle(nowMs)) {
                    val unlocked = stepFilter.confirmPendingWithImu(nowMs)
                    if (unlocked > 0) {
                        repository.commitVerifiedSteps(unlocked)
                        walkTracker.onStepDelta(unlocked, nowMs)
                        updateNotification(currentTodaySteps())
                    }
                }
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (event.values.size < 3) return
                val nowMs = System.currentTimeMillis()
                val sampleTsMs = event.timestamp / 1_000_000L
                if (stepCounterSensor != null || stepDetectorSensor != null) {
                    if (linearAccelSensor == null) {
                        stepFilter.onImuSample(
                            ax = event.values[0],
                            ay = event.values[1],
                            az = event.values[2],
                            isLinear = false,
                            sensorTimestampMs = sampleTsMs,
                            nowMs = nowMs
                        )
                        if (!repository.isInVehicle(nowMs)) {
                            val unlocked = stepFilter.confirmPendingWithImu(nowMs)
                            if (unlocked > 0) {
                                repository.commitVerifiedSteps(unlocked)
                                walkTracker.onStepDelta(unlocked, nowMs)
                                updateNotification(currentTodaySteps())
                            }
                        }
                    }
                    return
                }
                if (repository.isInVehicle(nowMs)) {
                    accelerometerFallback.reset()
                    return
                }
                val delta = accelerometerFallback.onAccelerometerSample(
                    ax = event.values[0],
                    ay = event.values[1],
                    az = event.values[2],
                    sensorTimestampMs = sampleTsMs,
                    nowMs = nowMs
                )
                if (delta > 0) {
                    repository.commitVerifiedSteps(delta)
                    walkTracker.onStepDelta(delta)
                    updateNotification(currentTodaySteps())
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun probeVehicleEntryIfFastMoving(nowMs: Long, cadenceSps: Double) {
        if (nowMs - lastVehicleProbeMs < 8_000L || !hasLocationPermission()) return
        // Only check vehicle speed if cadence is not high-frequency sprinting
        if (cadenceSps >= 2.3) return
        lastVehicleProbeMs = nowMs

        fun evaluateSpeed(speedMps: Float) {
            when {
                speedMps > 5.2f -> {
                    vehicleSpeedStrikes++
                    if (vehicleSpeedStrikes >= 2) {
                        markVehicleDetected(System.currentTimeMillis())
                    }
                }
                speedMps > 2.8f -> {
                    vehicleSpeedStrikes++
                    if (vehicleSpeedStrikes >= 2) {
                        markVehicleDetected(System.currentTimeMillis())
                    }
                }
                else -> vehicleSpeedStrikes = 0
            }
        }

        val cached = runCatching {
            locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        }.getOrNull()
        if (cached != null && nowMs - cached.time <= 12_000L && cached.hasSpeed()) {
            evaluateSpeed(cached.speed)
            return
        }
        val gmsReady = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this) == ConnectionResult.SUCCESS
        }.getOrDefault(false)
        if (gmsReady) {
            runCatching {
                fusedLocationClient.lastLocation.addOnSuccessListener { loc ->
                    val checkNow = System.currentTimeMillis()
                    if (loc != null && checkNow - loc.time <= 12_000L && loc.hasSpeed()) {
                        evaluateSpeed(loc.speed)
                    }
                }
            }
        }
    }

    private fun markVehicleDetected(nowMs: Long) {
        vehicleSpeedStrikes = 0
        repository.setInVehicle(true, nowMs, confirmedVehicleTrip = false)
        stepFilter.resetAll()
        accelerometerFallback.reset()
        walkTracker.finishWalkIfActive()
        startActivityUpdates()
        updateNotification(currentTodaySteps())
    }

    @SuppressLint("MissingPermission")
    private fun probeVehicleExitOnRhythmicWalk(nowMs: Long) {
        if (nowMs - lastVehicleProbeMs < 8_000L || !hasLocationPermission()) return
        lastVehicleProbeMs = nowMs
        val gmsReady = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this) == ConnectionResult.SUCCESS
        }.getOrDefault(false)

        if (!gmsReady) {
            val cached = runCatching {
                locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            }.getOrNull()
            if (cached != null && nowMs - cached.time <= 15_000L && (!cached.hasSpeed() || cached.speed < 2.3f)) {
                repository.setInVehicle(false)
                walkTracker.onStepDetectedPing()
                flushHardwareStepCounter()
            }
            return
        }

        runCatching {
            fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                .addOnSuccessListener { location ->
                    if (location != null && (!location.hasSpeed() || location.speed < 2.3f)) {
                        repository.setInVehicle(false)
                        walkTracker.onStepDetectedPing()
                        flushHardwareStepCounter()
                    }
                }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        isServiceRunning = false
        isForegroundActive = false
        hasLocationForegroundType = false
        pendingVehicleExitRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
        significantMotionSensor?.let { sensor ->
            runCatching { sensorManager.cancelTriggerSensor(significantMotionListener, sensor) }
        }
        if (dayReceiverRegistered) {
            runCatching { unregisterReceiver(dayRolloverReceiver) }
            dayReceiverRegistered = false
        }
        unregisterImuVerification()
        stopActivityUpdates()
        unregisterActivityTransitions()
        walkTracker.stop()
        sensorManager.unregisterListener(this)
        sensorsRegistered = false
        runCatching {
            if (probeWakeLock?.isHeld == true) {
                probeWakeLock?.release()
            }
        }
        probeWakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun currentTodaySteps(): Int {
        val today = LocalDate.now().toString()
        return repository.entries.value.firstOrNull { it.date == today }?.steps ?: 0
    }

    private fun hasActivityPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACTIVITY_RECOGNITION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun hasBackgroundLocationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Automatic Step & Route Tracking",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps pocket step counting and automatic walk route mapping active."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(todaySteps: Int, force: Boolean = false) {
        if (!isForegroundActive) return
        val nowMs = System.currentTimeMillis()
        val liveWalk = repository.liveWalk.value
        val statusSig = "${repository.isInVehicle()}|${liveWalk.isRecording}|${liveWalk.points.size}"
        val stepDelta = kotlin.math.abs(todaySteps - lastNotificationSteps)
        val elapsedMs = nowMs - lastNotificationAtMs
        if (
            !force &&
            statusSig == lastNotificationStatusSig &&
            lastNotificationSteps >= 0 &&
            (stepDelta == 0 || (stepDelta < 10 && elapsedMs < 15_000L) || elapsedMs < 4_000L)
        ) {
            return
        }
        lastNotificationSteps = todaySteps
        lastNotificationAtMs = nowMs
        lastNotificationStatusSig = statusSig
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(todaySteps))
    }

    private fun buildNotification(todaySteps: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val goal = repository.dailyGoal.value
        val formattedSteps = NumberFormat.getIntegerInstance().format(todaySteps)
        val formattedGoal = NumberFormat.getIntegerInstance().format(goal)
        val liveWalk = repository.liveWalk.value

        val statusLine = when {
            repository.isInVehicle() -> "Vehicle detected • ignoring road bumps"
            liveWalk.isRecording -> {
                val km = "%.2f km".format(liveWalk.distanceMeters / 1000.0)
                "Mapping walk ($km, ${liveWalk.points.size} pts) • Goal $formattedGoal"
            }
            hasLocationPermission() -> "Pocket & route auto-tracking • Goal $formattedGoal"
            else -> "Pocket tracking active • Allow location for maps"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_traillog)
            .setContentTitle("$formattedSteps steps today")
            .setContentText(statusLine)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        @Volatile
        var isServiceRunning: Boolean = false
            private set

        private const val IMU_IDLE_TIMEOUT_MS = 4_500L
        private const val CHANNEL_ID = "traillog_step_service"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.traillog.steps.STOP_SERVICE"
        private const val ACTION_WALK_ENTER = "com.traillog.steps.WALK_ENTER"
        private const val ACTION_WALK_EXIT = "com.traillog.steps.WALK_EXIT"
        private const val ACTION_VEHICLE_STATE = "com.traillog.steps.VEHICLE_STATE"
        private const val ACTION_FLUSH = "com.traillog.steps.FLUSH"
        private const val ACTION_FORCE_FINISH = "com.traillog.steps.FORCE_FINISH"
        private const val ACTION_FORCE_START = "com.traillog.steps.FORCE_START"
        private const val EXTRA_FROM_UI = "from_ui"
        private const val EXTRA_FOREGROUND_DISPATCH = "fg_dispatch"
        private const val EXTRA_IN_VEHICLE = "in_vehicle"
        private const val EXTRA_CONFIRMED_VEHICLE_TRIP = "confirmed_vehicle_trip"

        private fun hasActivityRecognitionPermission(context: Context): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACTIVITY_RECOGNITION
                ) == PackageManager.PERMISSION_GRANTED
        }

        private fun startServiceSafely(
            context: Context,
            intent: Intent,
            foregroundPreferred: Boolean
        ) {
            if (foregroundPreferred && !hasActivityRecognitionPermission(context)) {
                return
            }
            intent.putExtra(EXTRA_FOREGROUND_DISPATCH, foregroundPreferred)
            runCatching {
                if (foregroundPreferred) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun start(context: Context, fromUi: Boolean = false) {
            if (!hasActivityRecognitionPermission(context)) return
            val intent = Intent(context, StepCounterService::class.java).apply {
                putExtra(EXTRA_FROM_UI, fromUi)
            }
            startServiceSafely(context, intent, foregroundPreferred = true)
        }

        fun tryReviveFromBackground(context: Context) {
            if (!hasActivityRecognitionPermission(context)) return
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val batteryExempt = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || batteryExempt) {
                start(context, fromUi = false)
            }
        }

        fun flushNow(context: Context) {
            val intent = Intent(context, StepCounterService::class.java).apply {
                action = ACTION_FLUSH
                putExtra(EXTRA_FROM_UI, true)
            }
            startServiceSafely(context, intent, foregroundPreferred = true)
        }

        fun notifyWalkTransition(context: Context, started: Boolean, fromUi: Boolean = false) {
            val intent = Intent(context, StepCounterService::class.java).apply {
                action = if (started) ACTION_WALK_ENTER else ACTION_WALK_EXIT
                putExtra(EXTRA_FROM_UI, fromUi)
            }
            startServiceSafely(context, intent, foregroundPreferred = true)
        }

        fun notifyVehicleState(context: Context, inVehicle: Boolean, confirmedVehicleTrip: Boolean = false) {
            val intent = Intent(context, StepCounterService::class.java).apply {
                action = ACTION_VEHICLE_STATE
                putExtra(EXTRA_IN_VEHICLE, inVehicle)
                putExtra(EXTRA_CONFIRMED_VEHICLE_TRIP, confirmedVehicleTrip)
            }
            startServiceSafely(context, intent, foregroundPreferred = true)
        }

        fun forceStartWalk(context: Context) {
            val intent = Intent(context, StepCounterService::class.java).apply {
                action = ACTION_FORCE_START
                putExtra(EXTRA_FROM_UI, true)
            }
            startServiceSafely(context, intent, foregroundPreferred = true)
        }

        fun forceFinishWalk(context: Context) {
            val intent = Intent(context, StepCounterService::class.java).apply {
                action = ACTION_FORCE_FINISH
            }
            startServiceSafely(context, intent, foregroundPreferred = false)
        }

        fun stop(context: Context) {
            val intent = Intent(context, StepCounterService::class.java).apply {
                action = ACTION_STOP
            }
            startServiceSafely(context, intent, foregroundPreferred = false)
        }
    }
}
