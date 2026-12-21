package com.traillog.steps.sensor

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.traillog.steps.MainActivity
import com.traillog.steps.R
import com.traillog.steps.data.AppUpdateManager
import com.traillog.steps.data.AppUpdateUiState
import com.traillog.steps.data.ReleaseUpdateInfo
import com.traillog.steps.data.StepMetricsCalculator
import com.traillog.steps.data.StepRepository
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.text.NumberFormat
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class StepSnapshotWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repository = StepRepository.getInstance(applicationContext)
        if (!repository.trackingEnabled.value) return Result.success()

        repository.ensureTodayEntryInitialized()
        StepCounterService.tryReviveFromBackground(applicationContext)

        val hasActivityPermission = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            androidx.core.content.ContextCompat.checkSelfPermission(
                applicationContext,
                android.Manifest.permission.ACTIVITY_RECOGNITION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        if (!StepCounterService.isServiceRunning && hasActivityPermission) {
            val sensorManager =
                applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            val stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            if (stepSensor != null) {
                val reading = withTimeoutOrNull(4_000L) {
                    suspendCancellableCoroutine<Float?> { cont ->
                        val listener = object : SensorEventListener {
                            override fun onSensorChanged(event: SensorEvent?) {
                                val value = event?.values?.firstOrNull()
                                sensorManager.unregisterListener(this)
                                if (cont.isActive) cont.resume(value)
                            }

                            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
                        }
                        val registered = sensorManager.registerListener(
                            listener,
                            stepSensor,
                            SensorManager.SENSOR_DELAY_NORMAL,
                            0
                        )
                        if (registered) {
                            runCatching { sensorManager.flush(listener) }
                        } else if (cont.isActive) {
                            cont.resume(null)
                        }
                        cont.invokeOnCancellation {
                            sensorManager.unregisterListener(listener)
                        }
                    }
                }

                if (reading != null) {
                    repository.reconcileBackgroundHardwareReading(reading)
                }
            }
        }

        maybeSendStreakSaverReminder(repository)
        maybePreloadAppUpdateInBackground()

        val cloudConfig = repository.cloudConfig.value
        if (cloudConfig.isConfigured && repository.shouldBackgroundCloudSync()) {
            val fingerprint = repository.currentCloudSyncFingerprint()
            runCatching {
                com.traillog.steps.data.SupabaseSyncClient().syncDailyTotals(
                    config = cloudConfig,
                    entries = repository.entries.value,
                    walks = repository.walks.value,
                    liveWalk = repository.liveWalk.value
                ).onSuccess {
                    repository.markCloudSynced(fingerprint)
                }
            }
        }
        return Result.success()
    }

    private fun maybeSendStreakSaverReminder(repository: StepRepository) {
        val today = LocalDate.now()
        val todayKey = today.toString()
        val nowTime = LocalTime.now()
        val entries = repository.entries.value
        val dailyGoal = repository.dailyGoal.value
        val todaySteps = entries.firstOrNull { it.date == todayKey }?.steps ?: 0
        val currentStreak = StepMetricsCalculator.computeCurrentStreak(entries, dailyGoal, today)

        val shouldSend = StepMetricsCalculator.shouldSendStreakSaverReminder(
            enabled = repository.streakReminderEnabled.value,
            lastSentDate = if (repository.wasStreakReminderSentForDate(todayKey)) todayKey else "",
            todayDate = todayKey,
            hourOfDay = nowTime.hour,
            minuteOfHour = nowTime.minute,
            todaySteps = todaySteps,
            dailyGoal = dailyGoal,
            currentStreak = currentStreak
        )
        if (!shouldSend) return

        val nf = NumberFormat.getIntegerInstance()
        val remaining = (dailyGoal - todaySteps).coerceAtLeast(1)
        val title = if (currentStreak >= 1) {
            "Protect your $currentStreak-day streak"
        } else {
            "Keep moving for today's goal"
        }
        val body = "${nf.format(remaining)} steps left to reach ${nf.format(dailyGoal)} steps today."

        val posted = postNotification(
            channelId = REMINDER_CHANNEL_ID,
            channelName = "Streak Saver Reminders",
            channelDescription = "Evening nudge when you are close to keeping your daily step streak alive.",
            notificationId = REMINDER_NOTIFICATION_ID,
            requestCode = 104,
            title = title,
            body = body
        )
        if (posted) {
            repository.markStreakReminderSentForDate(todayKey)
        }
    }

    private suspend fun maybePreloadAppUpdateInBackground() {
        val updater = AppUpdateManager(applicationContext)
        updater.cleanupStaleUpdatesIfInstalled()
        if (!updater.shouldRunAutoCheck()) return
        val readyInfo: ReleaseUpdateInfo = when (val checkResult = updater.checkForUpdate().getOrNull()) {
            is AppUpdateUiState.ReadyToInstall -> checkResult.info
            is AppUpdateUiState.Available -> {
                updater.downloadUpdate(checkResult.info) {}.getOrNull() ?: return
                checkResult.info
            }
            else -> return
        }
        maybeNotifyUpdateReady(updater, readyInfo)
    }

    private fun maybeNotifyUpdateReady(updater: AppUpdateManager, info: ReleaseUpdateInfo) {
        val updateKey = AppUpdateManager.updateNotificationKey(info)
        val shouldNotify = AppUpdateManager.shouldNotifyUpdateReady(
            hasPermission = hasNotificationPermission(),
            lastNotifiedKey = updater.getNotifiedUpdateKey(),
            updateKey = updateKey
        )
        if (!shouldNotify) return

        val posted = postNotification(
            channelId = UPDATE_CHANNEL_ID,
            channelName = "App Updates",
            channelDescription = "Notifies you when a new Walk Karo Doston update is downloaded and ready.",
            notificationId = UPDATE_NOTIFICATION_ID,
            requestCode = 105,
            title = "New update ready",
            body = "Tap to install the latest Walk Karo Doston update.",
            applyReadyUpdate = true
        )
        if (posted) {
            updater.markUpdateNotifiedForKey(updateKey)
        }
    }

    private fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun postNotification(
        channelId: String,
        channelName: String,
        channelDescription: String,
        notificationId: Int,
        requestCode: Int,
        title: String,
        body: String,
        applyReadyUpdate: Boolean = false
    ): Boolean {
        if (!hasNotificationPermission()) return false
        val manager = applicationContext.getSystemService(NotificationManager::class.java) ?: return false
        val channel = NotificationChannel(
            channelId,
            channelName,
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = channelDescription
        }
        manager.createNotificationChannel(channel)

        val openIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (applyReadyUpdate) {
                putExtra(AppUpdateManager.EXTRA_INSTALL_READY_UPDATE, true)
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            requestCode,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(R.drawable.ic_stat_traillog)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        manager.notify(notificationId, notification)
        return true
    }

    companion object {
        private const val WORK_NAME = "traillog_step_snapshot"
        private const val REMINDER_CHANNEL_ID = "traillog_streak_reminder"
        private const val REMINDER_NOTIFICATION_ID = 1002
        private const val UPDATE_CHANNEL_ID = "traillog_app_updates"
        private const val UPDATE_NOTIFICATION_ID = 1003

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<StepSnapshotWorker>(
                60,
                TimeUnit.MINUTES
            ).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }
}
