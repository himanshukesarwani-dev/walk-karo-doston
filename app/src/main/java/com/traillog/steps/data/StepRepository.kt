package com.traillog.steps.data

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.traillog.steps.widget.TrailLogWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

class StepRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val db = StepDatabaseHelper(appContext)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val realtimePushLock = Any()
    private val realtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val realtimeSyncClient = SupabaseSyncClient()
    @Volatile
    private var lastRealtimePushMs: Long = 0L
    @Volatile
    private var lastRealtimeRoutePushMs: Long = 0L
    @Volatile
    private var trailingPushJob: Job? = null
    @Volatile
    private var pendingRealtimeIncludeRoutes: Boolean = false

    private val _entries = MutableStateFlow<List<DailyStepEntry>>(emptyList())
    val entries: StateFlow<List<DailyStepEntry>> = _entries.asStateFlow()

    private val _walks = MutableStateFlow<List<WalkSession>>(emptyList())
    val walks: StateFlow<List<WalkSession>> = _walks.asStateFlow()

    private val _liveWalk = MutableStateFlow(LiveWalkSnapshot())
    val liveWalk: StateFlow<LiveWalkSnapshot> = _liveWalk.asStateFlow()

    private val _dailyGoal = MutableStateFlow(loadGoal())
    val dailyGoal: StateFlow<Int> = _dailyGoal.asStateFlow()

    private val _trackingEnabled = MutableStateFlow(loadTrackingEnabled())
    val trackingEnabled: StateFlow<Boolean> = _trackingEnabled.asStateFlow()

    private val _darkTheme = MutableStateFlow(loadDarkTheme())
    val darkTheme: StateFlow<Boolean> = _darkTheme.asStateFlow()

    private val _streakReminderEnabled = MutableStateFlow(loadStreakReminderEnabled())
    val streakReminderEnabled: StateFlow<Boolean> = _streakReminderEnabled.asStateFlow()

    private val _cloudConfig = MutableStateFlow(loadCloudConfig())
    val cloudConfig: StateFlow<CloudConfig> = _cloudConfig.asStateFlow()

    @Volatile
    private var inVehicleUntilMs: Long = 0L

    @Volatile
    private var lastVehicleConfirmedMs: Long = 0L

    init {
        val mergedExisting = autoMergeExistingSameParkWalks()
        refresh()
        if (mergedExisting) {
            scheduleRealtimePush(includeRoutes = true)
        }
    }

    private fun autoMergeExistingSameParkWalks(): Boolean {
        var changed = false
        synchronized(lock) {
            val all = db.getAllWalkSessions()
            val groupsToMerge = findSameParkMergeGroups(all)
            for (group in groupsToMerge) {
                val merged = mergeWalkSessions(group) ?: continue
                val redundantIds = group.filter { it.id != merged.id }.map { it.id }
                db.replaceMergedWalkSession(merged, redundantIds)
                changed = true
            }
        }
        return changed
    }

    fun refresh() {
        synchronized(lock) {
            _entries.value = db.getAllEntries()
            _walks.value = db.getAllWalkSessions()
        }
        TrailLogWidgetProvider.requestUpdate(appContext)
    }

    /**
     * Ensures today's row exists at 0 right after midnight / morning rollover so the UI,
     * notification, and home-screen widget never display stale yesterday totals.
     */
    fun ensureTodayEntryInitialized(): Boolean {
        var created = false
        synchronized(lock) {
            val today = LocalDate.now().toString()
            if (db.getEntry(today) == null) {
                db.incrementStepsForDate(today, 0)
                _entries.value = db.getAllEntries()
                prefs.edit().putInt(KEY_PENDING_BG_STEPS, 0).apply()
                created = true
            }
        }
        if (created) {
            TrailLogWidgetProvider.requestUpdate(appContext)
        }
        return created
    }

    fun wasStreakReminderSentForDate(date: String): Boolean {
        return prefs.getString(KEY_LAST_REMINDER_DATE, "") == date
    }

    fun markStreakReminderSentForDate(date: String) {
        prefs.edit().putString(KEY_LAST_REMINDER_DATE, date).apply()
    }

    fun setInVehicle(
        inVehicle: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        confirmedVehicleTrip: Boolean = false
    ) {
        inVehicleUntilMs = if (inVehicle) nowMs + VEHICLE_STALE_TIMEOUT_MS else 0L
        if (inVehicle && confirmedVehicleTrip) {
            lastVehicleConfirmedMs = maxOf(lastVehicleConfirmedMs, nowMs)
        }
    }

    fun isInVehicle(nowMs: Long = System.currentTimeMillis()): Boolean {
        return inVehicleUntilMs > nowMs
    }

    fun wasInVehicleAfter(timestampMs: Long): Boolean {
        return lastVehicleConfirmedMs > timestampMs
    }

    /**
     * Reads the hardware step counter delta and advances the persisted sensor baseline.
     * Drops 100% of vibration bumps while [isInVehicle] is active so vehicle noise never
     * leaks into daily totals or builds up a phantom backlog when exiting the vehicle.
     */
    fun consumeRawHardwareDelta(totalStepsSinceBoot: Float): Int {
        val nowMs = System.currentTimeMillis()
        synchronized(lock) {
            val today = LocalDate.now().toString()
            val lastVal = prefs.getFloat(KEY_LAST_SENSOR, -1f)
            val savedBootEpoch = prefs.getLong(KEY_BOOT_EPOCH_MS, -1L)
            val savedBootCount = prefs.getInt(KEY_LAST_BOOT_COUNT, -1)
            val savedElapsedMs = prefs.getLong(KEY_LAST_ELAPSED_MS, -1L)
            val savedWallMs = prefs.getLong(KEY_LAST_DELTA_WALL_MS, -1L)
            val currentElapsedMs = SystemClock.elapsedRealtime()
            val currentBootEpoch = nowMs - currentElapsedMs
            val currentBootCount = runCatching {
                Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
            }.getOrDefault(-1)
            val lastDate = prefs.getString(KEY_LAST_DATE, null)
            val elapsedSinceLastReadingMs = if (savedWallMs > 0L && nowMs > savedWallMs) nowMs - savedWallMs else -1L

            // Use hardware BOOT_COUNT and monotonic elapsedRealtime so timezone/NTP clock adjustments
            // can never spoof a device reboot and dump the full sensor total as ghost steps.
            val rebootOverride: Boolean? = when {
                savedBootCount >= 0 && currentBootCount >= 0 ->
                    currentBootCount != savedBootCount || (savedElapsedMs > 0L && currentElapsedMs < savedElapsedMs)
                savedElapsedMs > 0L ->
                    currentElapsedMs < savedElapsedMs
                else -> null
            }

            val rawDelta = computeHardwareStepDelta(
                totalStepsSinceBoot = totalStepsSinceBoot,
                lastRecordedSensor = lastVal,
                currentBootEpochMs = currentBootEpoch,
                savedBootEpochMs = savedBootEpoch,
                rebootDetectedOverride = rebootOverride,
                elapsedSinceLastReadingMs = elapsedSinceLastReadingMs
            )

            prefs.edit()
                .putFloat(KEY_LAST_SENSOR, totalStepsSinceBoot)
                .putLong(KEY_BOOT_EPOCH_MS, currentBootEpoch)
                .putInt(KEY_LAST_BOOT_COUNT, currentBootCount)
                .putLong(KEY_LAST_ELAPSED_MS, currentElapsedMs)
                .putLong(KEY_LAST_DELTA_WALL_MS, nowMs)
                .putString(KEY_LAST_DATE, today)
                .apply()

            if (db.getEntry(today) == null) {
                db.incrementStepsForDate(today, 0)
                _entries.value = db.getAllEntries()
                prefs.edit().putInt(KEY_PENDING_BG_STEPS, 0).apply()
            } else if (lastDate != null && lastDate != today) {
                prefs.edit().putInt(KEY_PENDING_BG_STEPS, 0).apply()
            }

            return when {
                rawDelta <= 0 -> 0
                isInVehicle(nowMs) -> 0
                lastDate != null && lastDate != today && rawDelta > CROSS_DAY_SANITY_CAP -> 0
                else -> rawDelta
            }
        }
    }

    /** Persists human-verified steps after cadence filtering and notifies listeners. */
    fun commitVerifiedSteps(steps: Int) {
        if (steps <= 0) return
        synchronized(lock) {
            val today = LocalDate.now().toString()
            db.incrementStepsForDate(today, steps)
            _entries.value = db.getAllEntries()
        }
        TrailLogWidgetProvider.requestUpdate(appContext)
        scheduleRealtimePush()
    }

    /**
     * Reconciles a hardware counter snapshot when WorkManager runs in the background.
     * Accumulates sub-threshold steps across checks so casual indoor movement is never
     * erased permanently when the foreground service was killed by OEM battery savers.
     */
    fun reconcileBackgroundHardwareReading(totalStepsSinceBoot: Float): Int {
        val toCommit = synchronized(lock) {
            val addedDelta = consumeRawHardwareDelta(totalStepsSinceBoot)
            if (addedDelta <= 0) return 0
            val currentPending = prefs.getInt(KEY_PENDING_BG_STEPS, 0)
            val (readySteps, remainingPending) = accumulateBackgroundRecoverySteps(
                currentPending = currentPending,
                addedDelta = addedDelta
            )
            prefs.edit().putInt(KEY_PENDING_BG_STEPS, remainingPending).apply()
            if (readySteps > 0) {
                val today = LocalDate.now().toString()
                db.incrementStepsForDate(today, readySteps)
                _entries.value = db.getAllEntries()
            }
            readySteps
        }
        if (toCommit > 0) {
            TrailLogWidgetProvider.requestUpdate(appContext)
            scheduleRealtimePush()
        }
        return toCommit
    }

    fun pushCurrentSnapshotAsync() {
        scheduleRealtimePush(includeRoutes = true)
    }

    private fun scheduleRealtimePush(includeRoutes: Boolean = false) {
        val cfg = _cloudConfig.value
        if (!cfg.isConfigured) return
        synchronized(realtimePushLock) {
            val now = System.currentTimeMillis()
            val elapsed = now - lastRealtimePushMs
            if (elapsed >= REALTIME_PUSH_MIN_INTERVAL_MS && trailingPushJob?.isActive != true) {
                lastRealtimePushMs = now
                val pushRoutes = includeRoutes ||
                    pendingRealtimeIncludeRoutes ||
                    (now - lastRealtimeRoutePushMs >= REALTIME_ROUTE_PUSH_INTERVAL_MS)
                pendingRealtimeIncludeRoutes = false
                if (pushRoutes) lastRealtimeRoutePushMs = now
                realtimeScope.launch { pushTodayToCloudWithRetry(cfg, syncRoutes = pushRoutes) }
            } else {
                pendingRealtimeIncludeRoutes = pendingRealtimeIncludeRoutes || includeRoutes
                if (trailingPushJob?.isActive != true) {
                    val waitMs = (REALTIME_PUSH_MIN_INTERVAL_MS - elapsed).coerceAtLeast(250L)
                    trailingPushJob = realtimeScope.launch {
                        delay(waitMs)
                        val pushRoutes = synchronized(realtimePushLock) {
                            val ts = System.currentTimeMillis()
                            lastRealtimePushMs = ts
                            val shouldPush = pendingRealtimeIncludeRoutes ||
                                (ts - lastRealtimeRoutePushMs >= REALTIME_ROUTE_PUSH_INTERVAL_MS)
                            pendingRealtimeIncludeRoutes = false
                            if (shouldPush) lastRealtimeRoutePushMs = ts
                            shouldPush
                        }
                        pushTodayToCloudWithRetry(_cloudConfig.value, syncRoutes = pushRoutes)
                    }
                }
            }
        }
    }

    private suspend fun pushTodayToCloudWithRetry(cfg: CloudConfig, syncRoutes: Boolean) {
        val first = pushTodayToCloud(cfg, syncRoutes = syncRoutes)
        if (first.isFailure) {
            delay(4_000L)
            pushTodayToCloud(_cloudConfig.value, syncRoutes = syncRoutes)
        }
    }

    private suspend fun pushTodayToCloud(cfg: CloudConfig, syncRoutes: Boolean = false): Result<Unit> {
        if (!cfg.isConfigured) return Result.success(Unit)
        val today = LocalDate.now().toString()
        val todaySteps: Int
        val todayMeters: Double
        val todayWalks: List<WalkSession>
        val liveSnapshot = _liveWalk.value
        synchronized(lock) {
            todaySteps = _entries.value.firstOrNull { it.date == today }?.steps ?: 0
            todayWalks = _walks.value.filter { it.date == today }
            todayMeters = StepMetricsCalculator.computeMappedMetersToday(todayWalks, liveSnapshot)
        }
        return realtimeSyncClient.syncTodayRealtime(
            config = cfg,
            todayDate = today,
            todaySteps = todaySteps,
            todayMappedMeters = todayMeters,
            todayWalks = todayWalks,
            liveWalk = liveSnapshot,
            syncRoutes = syncRoutes
        )
    }

    fun currentCloudSyncFingerprint(): String {
        val entriesSig = _entries.value.take(30).joinToString(";") { "${it.date}:${it.steps}" }
        val walksSig = _walks.value.take(20).joinToString(";") { "${it.id}:${it.steps}:${it.points.size}" }
        val live = _liveWalk.value
        val liveSig = "${live.isRecording}:${live.steps}:${live.points.size}"
        return "${_cloudConfig.value.athleteName}|$entriesSig|$walksSig|$liveSig"
    }

    fun shouldBackgroundCloudSync(): Boolean {
        if (!_cloudConfig.value.isConfigured) return false
        return prefs.getString(KEY_LAST_CLOUD_SYNC_FP, "") != currentCloudSyncFingerprint()
    }

    fun markCloudSynced(fingerprint: String = currentCloudSyncFingerprint()) {
        prefs.edit().putString(KEY_LAST_CLOUD_SYNC_FP, fingerprint).apply()
    }

    fun updateLiveWalk(snapshot: LiveWalkSnapshot) {
        val prev = _liveWalk.value
        _liveWalk.value = snapshot
        if (prev.isRecording != snapshot.isRecording ||
            (snapshot.isRecording && snapshot.points.size >= 2 && snapshot.points.size != prev.points.size)
        ) {
            scheduleRealtimePush(includeRoutes = true)
        }
    }

    fun findLatestWalkForDate(date: String): WalkSession? {
        synchronized(lock) {
            return _walks.value.firstOrNull { it.date == date }
        }
    }

    fun saveWalkSession(session: WalkSession) {
        synchronized(lock) {
            val updatedRows = if (session.id > 0L) db.updateWalkSession(session) else 0
            if (updatedRows == 0) {
                val previousSameDay = _walks.value.firstOrNull { it.date == session.date }
                val shouldAutoMerge = previousSameDay != null &&
                    !wasInVehicleAfter(previousSameDay.endTimeMs) &&
                    session.points.isNotEmpty() &&
                    (
                        com.traillog.steps.sensor.AutoWalkTracker.isSameParkContinuation(
                            previous = previousSameDay,
                            candidateDate = session.date,
                            candidateStartMs = session.startTimeMs,
                            candidateLat = session.points.first().lat,
                            candidateLng = session.points.first().lng
                        ) || com.traillog.steps.sensor.AutoWalkTracker.isSameParkContinuation(
                            previous = previousSameDay,
                            candidateDate = session.date,
                            candidateStartMs = session.startTimeMs,
                            candidateLat = session.points.last().lat,
                            candidateLng = session.points.last().lng
                        )
                    )
                if (shouldAutoMerge) {
                    val merged = mergeWalkSessions(listOf(previousSameDay!!, session))
                    if (merged != null) {
                        db.updateWalkSession(merged)
                    } else {
                        db.insertWalkSession(session)
                    }
                } else {
                    db.insertWalkSession(session)
                }
            }
            _walks.value = db.getAllWalkSessions()
        }
        TrailLogWidgetProvider.requestUpdate(appContext)
        scheduleRealtimePush(includeRoutes = true)
    }

    fun mergeWalksForDate(date: String): Boolean {
        var didMerge = false
        synchronized(lock) {
            val dayWalks = db.getAllWalkSessions().filter { it.date == date }
            if (dayWalks.size >= 2) {
                val merged = mergeWalkSessions(dayWalks)
                if (merged != null) {
                    val redundantIds = dayWalks.filter { it.id != merged.id }.map { it.id }
                    db.replaceMergedWalkSession(merged, redundantIds)
                    _walks.value = db.getAllWalkSessions()
                    didMerge = true
                }
            }
        }
        if (didMerge) {
            TrailLogWidgetProvider.requestUpdate(appContext)
            scheduleRealtimePush(includeRoutes = true)
        }
        return didMerge
    }

    fun deleteWalkSession(walkId: Long) {
        synchronized(lock) {
            db.deleteWalkSession(walkId)
            _walks.value = db.getAllWalkSessions()
        }
        scheduleRealtimePush(includeRoutes = true)
    }

    fun saveNote(date: String, note: String, tag: WalkTag) {
        synchronized(lock) {
            db.updateNoteAndTag(date, note, tag)
            _entries.value = db.getAllEntries()
        }
    }

    fun deleteEntry(date: String) {
        synchronized(lock) {
            db.deleteEntry(date)
            _entries.value = db.getAllEntries()
            _walks.value = db.getAllWalkSessions()
        }
        TrailLogWidgetProvider.requestUpdate(appContext)
        scheduleRealtimePush(includeRoutes = true)
    }

    fun resetTodaySteps() {
        val today = LocalDate.now().toString()
        prefs.edit().putInt(KEY_PENDING_BG_STEPS, 0).apply()
        synchronized(lock) {
            db.resetStepsForDate(today)
            _entries.value = db.getAllEntries()
        }
        TrailLogWidgetProvider.requestUpdate(appContext)
        scheduleRealtimePush(includeRoutes = false)
    }

    fun setDailyGoal(goal: Int) {
        val clamped = goal.coerceIn(500, 100_000)
        prefs.edit().putInt(KEY_DAILY_GOAL, clamped).apply()
        _dailyGoal.value = clamped
        TrailLogWidgetProvider.requestUpdate(appContext)
    }

    fun setTrackingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TRACKING_ENABLED, enabled).apply()
        _trackingEnabled.value = enabled
    }

    fun setDarkTheme(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DARK_THEME, enabled).apply()
        _darkTheme.value = enabled
    }

    fun setStreakReminderEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STREAK_REMINDER, enabled).apply()
        _streakReminderEnabled.value = enabled
    }

    fun updateCloudConfig(supabaseUrl: String, supabaseAnonKey: String, athleteName: String) {
        val cleanUrl = supabaseUrl.trim().trimEnd('/')
        val cleanKey = supabaseAnonKey.trim()
        val cleanName = athleteName.trim().ifBlank { "Runner" }
        prefs.edit()
            .putString(KEY_SUPABASE_URL, cleanUrl)
            .putString(KEY_SUPABASE_KEY, cleanKey)
            .putString(KEY_ATHLETE_NAME, cleanName)
            .apply()
        _cloudConfig.value = _cloudConfig.value.copy(
            supabaseUrl = cleanUrl,
            supabaseAnonKey = cleanKey,
            athleteName = cleanName
        )
    }

    fun updateAthleteName(athleteName: String) {
        val cleanName = athleteName.trim().ifBlank { "Runner" }
        prefs.edit().putString(KEY_ATHLETE_NAME, cleanName).apply()
        _cloudConfig.value = _cloudConfig.value.copy(athleteName = cleanName)
    }

    fun importJson(rawJson: String): Result<Pair<Int, Int>> = runCatching {
        val root = JSONObject(rawJson)
        val goal = root.optInt("dailyGoal", -1)
        if (goal in 500..100_000) {
            setDailyGoal(goal)
        }

        var entryCount = 0
        var walkCount = 0
        val importedName = root.optString("athleteName", "").trim()
        val importedDeviceId = root.optString("deviceId", "").trim()
        val validImportedDeviceId = importedDeviceId.takeIf { rawId ->
            rawId.isNotBlank() && runCatching { UUID.fromString(rawId) }.isSuccess
        }
        if (importedName.isNotBlank() || validImportedDeviceId != null) {
            val edit = prefs.edit()
            if (importedName.isNotBlank()) edit.putString(KEY_ATHLETE_NAME, importedName)
            if (validImportedDeviceId != null) edit.putString(KEY_DEVICE_ID, validImportedDeviceId)
            edit.apply()
            _cloudConfig.value = _cloudConfig.value.copy(
                athleteName = importedName.ifBlank { _cloudConfig.value.athleteName },
                deviceId = validImportedDeviceId ?: _cloudConfig.value.deviceId
            )
        }

        synchronized(lock) {
            db.runInTransaction {
                val entriesArr = root.optJSONArray("entries") ?: JSONArray()
                for (i in 0 until entriesArr.length()) {
                    val obj = entriesArr.getJSONObject(i)
                    val date = obj.optString("date").trim()
                    if (date.isBlank() || runCatching { LocalDate.parse(date) }.isFailure) continue
                    db.mergeImportedEntry(
                        DailyStepEntry(
                            date = date,
                            steps = obj.optInt("steps", 0),
                            note = obj.optString("note", ""),
                            tag = WalkTag.fromLabel(obj.optString("tag", "")),
                            updatedAt = obj.optString("updatedAt", Instant.now().toString())
                        )
                    )
                    entryCount++
                }

                val walksArr = root.optJSONArray("walks") ?: JSONArray()
                for (i in 0 until walksArr.length()) {
                    val obj = walksArr.getJSONObject(i)
                    val startMs = obj.optLong("startTimeMs", 0L)
                    val endMs = obj.optLong("endTimeMs", 0L)
                    if (startMs <= 0L || db.hasWalkSession(startMs, endMs)) continue
                    val ptsArr = obj.optJSONArray("points") ?: JSONArray()
                    val pts = buildList {
                        for (j in 0 until ptsArr.length()) {
                            val p = ptsArr.getJSONObject(j)
                            add(
                                RoutePoint(
                                    lat = p.getDouble("lat"),
                                    lng = p.getDouble("lng"),
                                    timestampMs = p.optLong("timestampMs", startMs)
                                )
                            )
                        }
                    }
                    val breaksArr = obj.optJSONArray("breaks") ?: JSONArray()
                    val importedBreaks = buildList {
                        for (j in 0 until breaksArr.length()) {
                            val b = breaksArr.getJSONObject(j)
                            val lat = b.optDouble("lat", Double.NaN).takeIf { !it.isNaN() }
                            val lng = b.optDouble("lng", Double.NaN).takeIf { !it.isNaN() }
                            add(
                                WalkBreak(
                                    startTimeMs = b.optLong("startTimeMs", startMs),
                                    endTimeMs = b.optLong("endTimeMs", startMs),
                                    lat = lat,
                                    lng = lng
                                )
                            )
                        }
                    }
                    val walkDate = obj.optString("date").trim()
                    if (runCatching { LocalDate.parse(walkDate) }.isFailure) continue
                    db.insertWalkSession(
                        WalkSession(
                            date = walkDate,
                            title = obj.optString("title", "Walk"),
                            startTimeMs = startMs,
                            endTimeMs = endMs,
                            steps = obj.optInt("steps", 0),
                            distanceMeters = obj.optDouble("distanceMeters", 0.0),
                            points = pts,
                            breaks = importedBreaks
                        )
                    )
                    walkCount++
                }
            }

            _entries.value = db.getAllEntries()
            _walks.value = db.getAllWalkSessions()
        }
        TrailLogWidgetProvider.requestUpdate(appContext)
        scheduleRealtimePush(includeRoutes = true)
        entryCount to walkCount
    }

    fun exportCsv(): String {
        val goal = _dailyGoal.value
        val list = _entries.value
        val walksByDate = _walks.value.groupBy { it.date }
        val sb = StringBuilder("date,steps,goal,goal_met,walks_mapped,mapped_distance_km,tag,note,updated_at\n")
        for (e in list) {
            val met = if (e.steps >= goal) "yes" else "no"
            val dayWalks = walksByDate[e.date].orEmpty()
            val mappedKm = String.format(Locale.US, "%.2f", dayWalks.sumOf { it.distanceMeters } / 1000.0)
            sb.append(e.date).append(',')
                .append(e.steps).append(',')
                .append(goal).append(',')
                .append(met).append(',')
                .append(dayWalks.size).append(',')
                .append(mappedKm).append(',')
                .append(e.tag.label).append(',')
                .append(escapeCsv(e.note)).append(',')
                .append(e.updatedAt).append('\n')
        }
        return sb.toString()
    }

    fun exportJson(): String {
        val root = JSONObject().apply {
            val cfg = _cloudConfig.value
            put("exportedAt", Instant.now().toString())
            put("dailyGoal", _dailyGoal.value)
            put("athleteName", cfg.athleteName)
            put("deviceId", cfg.deviceId)
            val arr = JSONArray()
            for (e in _entries.value) {
                arr.put(
                    JSONObject().apply {
                        put("date", e.date)
                        put("steps", e.steps)
                        put("note", e.note)
                        put("tag", e.tag.label)
                        put("updatedAt", e.updatedAt)
                    }
                )
            }
            put("entries", arr)

            val walksArr = JSONArray()
            for (w in _walks.value) {
                val pts = JSONArray()
                for (p in w.points) {
                    pts.put(
                        JSONObject().apply {
                            put("lat", p.lat)
                            put("lng", p.lng)
                            put("timestampMs", p.timestampMs)
                        }
                    )
                }
                val brks = JSONArray()
                for (b in w.effectiveBreaks) {
                    brks.put(
                        JSONObject().apply {
                            put("startTimeMs", b.startTimeMs)
                            put("endTimeMs", b.endTimeMs)
                            b.lat?.let { put("lat", it) }
                            b.lng?.let { put("lng", it) }
                        }
                    )
                }
                walksArr.put(
                    JSONObject().apply {
                        put("id", w.id)
                        put("date", w.date)
                        put("title", w.title)
                        put("startTimeMs", w.startTimeMs)
                        put("endTimeMs", w.endTimeMs)
                        put("steps", w.steps)
                        put("distanceMeters", w.distanceMeters)
                        put("points", pts)
                        put("breaks", brks)
                    }
                )
            }
            put("walks", walksArr)
        }
        return root.toString(2)
    }

    private fun escapeCsv(value: String): String {
        return if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
    }

    private fun loadGoal(): Int = prefs.getInt(KEY_DAILY_GOAL, 8000)

    private fun loadTrackingEnabled(): Boolean = prefs.getBoolean(KEY_TRACKING_ENABLED, true)

    private fun loadDarkTheme(): Boolean = prefs.getBoolean(KEY_DARK_THEME, true)

    private fun loadStreakReminderEnabled(): Boolean = prefs.getBoolean(KEY_STREAK_REMINDER, true)

    private fun loadCloudConfig(): CloudConfig {
        var devId = prefs.getString(KEY_DEVICE_ID, null)
        if (devId.isNullOrBlank()) {
            devId = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, devId).apply()
        }
        val savedUrl = prefs.getString(KEY_SUPABASE_URL, "").orEmpty()
        val savedKey = prefs.getString(KEY_SUPABASE_KEY, "").orEmpty()
        return CloudConfig(
            supabaseUrl = savedUrl.ifBlank { DEFAULT_SUPABASE_URL },
            supabaseAnonKey = savedKey.ifBlank { DEFAULT_SUPABASE_ANON_KEY },
            athleteName = prefs.getString(KEY_ATHLETE_NAME, "Athlete").orEmpty(),
            deviceId = devId
        )
    }

    companion object {
        private const val PREFS_NAME = "traillog_prefs"
        private const val KEY_LAST_SENSOR = "last_sensor_value"
        private const val KEY_BOOT_EPOCH_MS = "last_boot_epoch_ms"
        private const val KEY_LAST_BOOT_COUNT = "last_boot_count"
        private const val KEY_LAST_ELAPSED_MS = "last_elapsed_ms"
        private const val KEY_LAST_DELTA_WALL_MS = "last_sensor_wall_ms"
        private const val KEY_LAST_DATE = "last_sensor_date"
        private const val KEY_DAILY_GOAL = "daily_goal"
        private const val KEY_TRACKING_ENABLED = "tracking_enabled"
        private const val KEY_DARK_THEME = "dark_theme"
        private const val KEY_STREAK_REMINDER = "streak_reminder_enabled"
        private const val KEY_LAST_REMINDER_DATE = "last_streak_reminder_date"
        private const val KEY_SUPABASE_URL = "supabase_url"
        private const val KEY_SUPABASE_KEY = "supabase_anon_key"
        private const val KEY_ATHLETE_NAME = "athlete_name"
        private const val KEY_DEVICE_ID = "device_uuid"
        private const val KEY_LAST_CLOUD_SYNC_FP = "last_cloud_sync_fingerprint"
        private const val KEY_PENDING_BG_STEPS = "pending_bg_recovery_steps"
        private const val DEFAULT_SUPABASE_URL = "https://jhtuuulbehpvazrdelsf.supabase.co"
        private const val DEFAULT_SUPABASE_ANON_KEY =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6ImpodHV1dWxiZWhwdmF6cmRlbHNmIiwicm9sZSI6ImFub24iLCJpYXQiOjE3OTcwNTY0OTMsImV4cCI6MjExMjYzMjQ5M30.zimZwzcYrpql0HAzXC-yl-9XxW7d1QtBOe0otxsPl1g"
        private const val REALTIME_PUSH_MIN_INTERVAL_MS = 3_000L
        private const val REALTIME_ROUTE_PUSH_INTERVAL_MS = 10_000L
        private const val BOOT_DRIFT_TOLERANCE_MS = 120_000L
        private const val VEHICLE_STALE_TIMEOUT_MS = 5 * 60_000L
        private const val CROSS_DAY_SANITY_CAP = 12_000
        private const val MAX_SINGLE_DELTA_SANITY_CAP = 12_000
        private const val MAX_PLAUSIBLE_POST_BOOT_UNCOUNTED_STEPS = 4_000
        private const val SMALL_COUNTER_JITTER_ALLOWANCE = 50
        private const val MAX_HUMAN_DELTA_RATE_PER_SEC = 4.5
        private const val BACKGROUND_RECOVERY_MIN_STEPS = 15
        private const val MAX_BACKGROUND_RECOVERY_STEPS = 6_000

        internal fun accumulateBackgroundRecoverySteps(
            currentPending: Int,
            addedDelta: Int
        ): Pair<Int, Int> {
            if (addedDelta <= 0) return 0 to currentPending.coerceAtLeast(0)
            val total = (currentPending.coerceAtLeast(0) + addedDelta).coerceAtMost(MAX_BACKGROUND_RECOVERY_STEPS)
            return if (total >= BACKGROUND_RECOVERY_MIN_STEPS) {
                total to 0
            } else {
                0 to total
            }
        }

        internal fun computeHardwareStepDelta(
            totalStepsSinceBoot: Float,
            lastRecordedSensor: Float,
            currentBootEpochMs: Long,
            savedBootEpochMs: Long,
            rebootDetectedOverride: Boolean? = null,
            elapsedSinceLastReadingMs: Long = -1L
        ): Int {
            val currentInt = kotlin.math.round(totalStepsSinceBoot.toDouble()).toInt().coerceAtLeast(0)
            if (lastRecordedSensor < 0f) return 0
            val lastInt = kotlin.math.round(lastRecordedSensor.toDouble()).toInt().coerceAtLeast(0)
            val rebooted = rebootDetectedOverride ?: (
                savedBootEpochMs > 0L &&
                    kotlin.math.abs(currentBootEpochMs - savedBootEpochMs) > BOOT_DRIFT_TOLERANCE_MS
                )
            val raw = when {
                rebooted -> {
                    // Reject retained multi-day sensor hub totals (e.g. 110k steps) on soft framework/boot drift
                    if (currentInt <= MAX_PLAUSIBLE_POST_BOOT_UNCOUNTED_STEPS) currentInt else 0
                }
                currentInt >= lastInt -> currentInt - lastInt
                // Count as post-reboot reset only if counter dropped sharply to a small post-boot total;
                // ignore tiny OEM sensor fluctuations so cumulative step counts never duplicate.
                lastInt - currentInt > SMALL_COUNTER_JITTER_ALLOWANCE &&
                    currentInt <= MAX_PLAUSIBLE_POST_BOOT_UNCOUNTED_STEPS &&
                    currentInt < lastInt / 2 -> currentInt
                else -> 0
            }
            if (raw <= 0) return 0
            if (raw > MAX_SINGLE_DELTA_SANITY_CAP) return 0
            if (elapsedSinceLastReadingMs >= 0L) {
                val elapsedSec = elapsedSinceLastReadingMs / 1000.0
                val maxHumanForElapsed = (elapsedSec * MAX_HUMAN_DELTA_RATE_PER_SEC + 45.0).toInt()
                if (raw > maxHumanForElapsed) return 0
            }
            return raw
        }

        internal fun mergeWalkSessions(sessions: List<WalkSession>): WalkSession? {
            if (sessions.isEmpty()) return null
            val ordered = sessions.sortedBy { it.startTimeMs }
            if (ordered.size == 1) return ordered.first()
            val primary = ordered.first()
            val combinedPoints = mutableListOf<RoutePoint>()
            val combinedBreaks = mutableListOf<WalkBreak>()
            combinedPoints.addAll(primary.points)
            combinedBreaks.addAll(primary.effectiveBreaks)
            var totalSteps = primary.steps
            var totalDist = primary.distanceMeters
            var endMs = primary.endTimeMs

            for (i in 1 until ordered.size) {
                val prev = ordered[i - 1]
                val cur = ordered[i]
                val gapMs = cur.startTimeMs - maxOf(prev.endTimeMs, endMs)
                if (gapMs >= 60_000L) {
                    val anchor = combinedPoints.lastOrNull() ?: cur.points.firstOrNull()
                    combinedBreaks.add(
                        WalkBreak(
                            startTimeMs = maxOf(prev.endTimeMs, endMs),
                            endTimeMs = cur.startTimeMs,
                            lat = anchor?.lat,
                            lng = anchor?.lng
                        )
                    )
                }
                combinedBreaks.addAll(cur.effectiveBreaks)
                combinedPoints.addAll(cur.points)
                totalSteps += cur.steps
                totalDist += cur.distanceMeters
                endMs = maxOf(endMs, cur.endTimeMs)
            }

            val sortedPoints = combinedPoints
                .sortedBy { it.timestampMs }
                .distinctBy { Triple(it.timestampMs, it.lat, it.lng) }
            val sortedBreaks = combinedBreaks
                .sortedBy { it.startTimeMs }
                .distinctBy { it.startTimeMs to it.endTimeMs }

            return primary.copy(
                startTimeMs = primary.startTimeMs,
                endTimeMs = maxOf(primary.startTimeMs, endMs),
                steps = totalSteps,
                distanceMeters = totalDist,
                points = sortedPoints,
                breaks = sortedBreaks
            )
        }

        internal fun findSameParkMergeGroups(walks: List<WalkSession>): List<List<WalkSession>> {
            val out = mutableListOf<List<WalkSession>>()
            val byDate = walks.groupBy { it.date }
            for ((date, dayWalks) in byDate) {
                if (dayWalks.size < 2) continue
                val ordered = dayWalks.sortedBy { it.startTimeMs }
                var currentCluster = mutableListOf(ordered.first())
                var clusterTail = ordered.first()
                for (i in 1 until ordered.size) {
                    val next = ordered[i]
                    val matchesCluster = next.points.isNotEmpty() && (
                        com.traillog.steps.sensor.AutoWalkTracker.isSameParkContinuation(
                            previous = clusterTail,
                            candidateDate = date,
                            candidateStartMs = next.startTimeMs,
                            candidateLat = next.points.first().lat,
                            candidateLng = next.points.first().lng
                        ) || com.traillog.steps.sensor.AutoWalkTracker.isSameParkContinuation(
                            previous = clusterTail,
                            candidateDate = date,
                            candidateStartMs = next.startTimeMs,
                            candidateLat = next.points.last().lat,
                            candidateLng = next.points.last().lng
                        )
                    )
                    if (matchesCluster) {
                        currentCluster.add(next)
                        clusterTail = mergeWalkSessions(currentCluster) ?: next
                    } else {
                        if (currentCluster.size >= 2) {
                            out.add(currentCluster)
                        }
                        currentCluster = mutableListOf(next)
                        clusterTail = next
                    }
                }
                if (currentCluster.size >= 2) {
                    out.add(currentCluster)
                }
            }
            return out
        }

        @Volatile
        private var instance: StepRepository? = null

        fun getInstance(context: Context): StepRepository {
            return instance ?: synchronized(this) {
                instance ?: StepRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
