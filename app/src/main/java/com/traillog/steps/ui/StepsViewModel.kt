package com.traillog.steps.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.LocationManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.traillog.steps.data.AppUpdateManager
import com.traillog.steps.data.AppUpdateUiState
import com.traillog.steps.data.CloudConfig
import com.traillog.steps.data.DailyStepEntry
import com.traillog.steps.data.InstallLaunchResult
import com.traillog.steps.data.LeaderboardEntry
import com.traillog.steps.data.LiveWalkSnapshot
import com.traillog.steps.data.MemberRoute
import com.traillog.steps.data.OverallAnalytics
import com.traillog.steps.data.PermissionReadiness
import com.traillog.steps.data.ReleaseUpdateInfo
import com.traillog.steps.data.SocialGroup
import com.traillog.steps.data.StepMetricsCalculator
import com.traillog.steps.data.StepRepository
import com.traillog.steps.data.SupabaseSyncClient
import com.traillog.steps.data.TrackingStatus
import com.traillog.steps.data.WalkSession
import com.traillog.steps.data.WalkTag
import com.traillog.steps.data.WeeklyDayRow
import com.traillog.steps.data.WeeklySummary
import com.traillog.steps.sensor.StepCounterService
import com.traillog.steps.sensor.StepSnapshotWorker
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale

enum class LeaderboardPeriod(val label: String) {
    TODAY("Today"),
    WEEK("This Week")
}

class StepsViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = StepRepository.getInstance(application)
    private val syncClient = SupabaseSyncClient()
    private val updateManager = AppUpdateManager(application)

    val entries: StateFlow<List<DailyStepEntry>> = repository.entries
    val walks: StateFlow<List<WalkSession>> = repository.walks
    val liveWalk: StateFlow<LiveWalkSnapshot> = repository.liveWalk
    val dailyGoal: StateFlow<Int> = repository.dailyGoal
    val trackingEnabled: StateFlow<Boolean> = repository.trackingEnabled
    val darkTheme: StateFlow<Boolean> = repository.darkTheme
    val streakReminderEnabled: StateFlow<Boolean> = repository.streakReminderEnabled
    val cloudConfig: StateFlow<CloudConfig> = repository.cloudConfig

    private val _trackingStatus = MutableStateFlow(resolveTrackingStatus())
    val trackingStatus: StateFlow<TrackingStatus> = _trackingStatus.asStateFlow()

    private val _readiness = MutableStateFlow(resolveReadiness())
    val readiness: StateFlow<PermissionReadiness> = _readiness.asStateFlow()

    private val _groups = MutableStateFlow<List<SocialGroup>>(emptyList())
    val groups: StateFlow<List<SocialGroup>> = _groups.asStateFlow()

    private val _selectedGroup = MutableStateFlow<SocialGroup?>(null)
    val selectedGroup: StateFlow<SocialGroup?> = _selectedGroup.asStateFlow()

    private val _leaderboard = MutableStateFlow<List<LeaderboardEntry>>(emptyList())
    val leaderboard: StateFlow<List<LeaderboardEntry>> = _leaderboard.asStateFlow()

    private val _leaderboardsByGroup = MutableStateFlow<Map<String, List<LeaderboardEntry>>>(emptyMap())
    val leaderboardsByGroup: StateFlow<Map<String, List<LeaderboardEntry>>> = _leaderboardsByGroup.asStateFlow()

    private val _leaderboardPeriod = MutableStateFlow(LeaderboardPeriod.TODAY)
    val leaderboardPeriod: StateFlow<LeaderboardPeriod> = _leaderboardPeriod.asStateFlow()

    private val _syncBusy = MutableStateFlow(false)
    val syncBusy: StateFlow<Boolean> = _syncBusy.asStateFlow()

    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    private val _pendingInviteCode = MutableStateFlow<String?>(null)
    val pendingInviteCode: StateFlow<String?> = _pendingInviteCode.asStateFlow()

    private val _lastSyncEpochMs = MutableStateFlow(0L)
    val lastSyncEpochMs: StateFlow<Long> = _lastSyncEpochMs.asStateFlow()

    private val _selectedMemberEntry = MutableStateFlow<LeaderboardEntry?>(null)
    val selectedMemberEntry: StateFlow<LeaderboardEntry?> = _selectedMemberEntry.asStateFlow()

    private val _memberRoutes = MutableStateFlow<List<MemberRoute>>(emptyList())
    val memberRoutes: StateFlow<List<MemberRoute>> = _memberRoutes.asStateFlow()

    private val _memberRoutesLoading = MutableStateFlow(false)
    val memberRoutesLoading: StateFlow<Boolean> = _memberRoutesLoading.asStateFlow()

    private val _memberRoutesError = MutableStateFlow<String?>(null)
    val memberRoutesError: StateFlow<String?> = _memberRoutesError.asStateFlow()

    private val _groupRoutes = MutableStateFlow<List<MemberRoute>>(emptyList())
    val groupRoutes: StateFlow<List<MemberRoute>> = _groupRoutes.asStateFlow()

    private val _roomMapOpen = MutableStateFlow(false)
    val roomMapOpen: StateFlow<Boolean> = _roomMapOpen.asStateFlow()

    private val _appUpdateState = MutableStateFlow<AppUpdateUiState>(
        AppUpdateUiState.UpToDate(updateManager.currentInstalledVersionLabel())
    )
    val appUpdateState: StateFlow<AppUpdateUiState> = _appUpdateState.asStateFlow()

    private val _autoUpdateEnabled = MutableStateFlow(updateManager.isAutoUpdateEnabled())
    val autoUpdateEnabled: StateFlow<Boolean> = _autoUpdateEnabled.asStateFlow()

    private val _pendingUpdateInstallPrompt = MutableStateFlow(false)
    val pendingUpdateInstallPrompt: StateFlow<Boolean> = _pendingUpdateInstallPrompt.asStateFlow()

    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var realtimePollingJob: Job? = null
    private var refreshSocialJob: Job? = null

    init {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            updateManager.cleanupStaleUpdatesIfInstalled()
        }
        viewModelScope.launch {
            repository.entries.collect { currentEntries ->
                rehydrateCachedOwnRows(currentEntries, repository.walks.value, repository.liveWalk.value)
            }
        }
        viewModelScope.launch {
            repository.liveWalk.collect { live ->
                rehydrateCachedOwnRows(repository.entries.value, repository.walks.value, live)
            }
        }
        viewModelScope.launch {
            repository.walks.collect { currentWalks ->
                _readiness.value = _readiness.value.copy(
                    calibratedStrideMeters = StepMetricsCalculator.estimateStrideMeters(currentWalks)
                )
                rehydrateCachedOwnRows(repository.entries.value, currentWalks, repository.liveWalk.value)
            }
        }
    }

    fun syncPermissionsAndService() {
        val status = resolveTrackingStatus()
        _trackingStatus.value = status
        repository.ensureTodayEntryInitialized()
        _readiness.value = resolveReadiness()
        val ctx = getApplication<Application>()
        if (status == TrackingStatus.ACTIVE) {
            StepCounterService.start(ctx, fromUi = true)
            StepCounterService.flushNow(ctx)
            StepSnapshotWorker.schedule(ctx)
        }
        if (repository.cloudConfig.value.isConfigured) {
            if (_groups.value.isEmpty()) {
                refreshSocial(syncStepsFirst = true)
            } else {
                repository.pushCurrentSnapshotAsync()
            }
        }
    }

    fun toggleTracking(enabled: Boolean) {
        repository.setTrackingEnabled(enabled)
        val ctx = getApplication<Application>()
        if (enabled) {
            syncPermissionsAndService()
        } else {
            StepCounterService.stop(ctx)
            _trackingStatus.value = TrackingStatus.PAUSED
        }
    }

    fun saveNote(date: String, note: String, tag: WalkTag) {
        repository.saveNote(date, note, tag)
    }

    fun deleteEntry(date: String) {
        repository.deleteEntry(date)
    }

    fun resetTodaySteps() {
        repository.resetTodaySteps()
    }

    fun deleteWalk(walkId: Long) {
        repository.deleteWalkSession(walkId)
    }

    fun mergeWalksForDate(date: String): Boolean {
        return repository.mergeWalksForDate(date)
    }

    fun startWalkNow() {
        StepCounterService.forceStartWalk(getApplication())
    }

    fun finishWalkNow() {
        StepCounterService.forceFinishWalk(getApplication())
    }

    fun updateDailyGoal(goal: Int) {
        repository.setDailyGoal(goal)
    }

    fun toggleDarkTheme(enabled: Boolean) {
        repository.setDarkTheme(enabled)
    }

    fun toggleStreakReminder(enabled: Boolean) {
        repository.setStreakReminderEnabled(enabled)
    }

    fun toggleAutoUpdate(enabled: Boolean) {
        updateManager.setAutoUpdateEnabled(enabled)
        _autoUpdateEnabled.value = enabled
        if (enabled) {
            checkForAppUpdatesIfNeeded(force = false)
        }
    }

    fun checkForAppUpdatesIfNeeded(force: Boolean = false) {
        if (!force && !updateManager.shouldRunAutoCheck()) return
        if (updateCheckJob?.isActive == true || updateDownloadJob?.isActive == true) return
        updateCheckJob = viewModelScope.launch {
            _appUpdateState.value = AppUpdateUiState.Checking
            updateManager.checkForUpdate()
                .onSuccess { state ->
                    _appUpdateState.value = state
                    if (state is AppUpdateUiState.Available && (force || updateManager.isAutoUpdateEnabled())) {
                        downloadAppUpdate(state.info)
                    } else if (state !is AppUpdateUiState.ReadyToInstall && state !is AppUpdateUiState.Available) {
                        _pendingUpdateInstallPrompt.value = false
                    }
                }
                .onFailure { err ->
                    _pendingUpdateInstallPrompt.value = false
                    _appUpdateState.value = if (force) {
                        AppUpdateUiState.Error(err.message ?: "Could not check for updates")
                    } else {
                        AppUpdateUiState.UpToDate(updateManager.currentInstalledVersionLabel())
                    }
                }
        }
    }

    fun downloadAppUpdate(info: ReleaseUpdateInfo) {
        if (updateDownloadJob?.isActive == true) return
        updateDownloadJob = viewModelScope.launch {
            _appUpdateState.value = AppUpdateUiState.Downloading(info, 0)
            updateManager.downloadUpdate(info) { pct ->
                _appUpdateState.value = AppUpdateUiState.Downloading(info, pct)
            }.onSuccess { file ->
                _appUpdateState.value = AppUpdateUiState.ReadyToInstall(info, file.absolutePath)
            }.onFailure { err ->
                _pendingUpdateInstallPrompt.value = false
                _appUpdateState.value = AppUpdateUiState.Error(err.message ?: "Update download failed")
            }
        }
    }

    fun requestInstallFromNotification() {
        _pendingUpdateInstallPrompt.value = true
        if (_appUpdateState.value !is AppUpdateUiState.ReadyToInstall) {
            val cached = updateManager.getCachedReadyUpdate()
            if (cached != null) {
                _appUpdateState.value = cached
            } else {
                checkForAppUpdatesIfNeeded(force = true)
            }
        }
    }

    fun clearPendingUpdateInstallPrompt() {
        _pendingUpdateInstallPrompt.value = false
    }

    fun installReadyUpdate(activityContext: Context): InstallLaunchResult {
        val current = _appUpdateState.value as? AppUpdateUiState.ReadyToInstall ?: return InstallLaunchResult.MISSING_FILE
        val res = updateManager.launchApkInstaller(activityContext, current.info, current.apkPath)
        if (res == InstallLaunchResult.MISSING_FILE) {
            downloadAppUpdate(current.info)
        }
        return res
    }

    fun canRequestPackageInstalls(): Boolean = updateManager.canRequestPackageInstalls()

    fun openUnknownSourcesSettings(activityContext: Context) {
        updateManager.openUnknownSourcesPermissionSettings(activityContext)
    }

    fun buildCsvExport(): String = repository.exportCsv()

    fun buildJsonExport(): String = repository.exportJson()

    fun importJsonBackup(rawJson: String, onDone: (Result<Pair<Int, Int>>) -> Unit) {
        viewModelScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                repository.importJson(rawJson)
            }
            onDone(result)
        }
    }

    fun handleDeepLinkInvite(rawUrlOrCode: String) {
        val code = SupabaseSyncClient.extractInviteCode(rawUrlOrCode)
        if (code.isNotBlank()) {
            _pendingInviteCode.value = code
        }
    }

    fun clearPendingInviteCode() {
        _pendingInviteCode.value = null
    }

    fun saveCloudSetup(
        url: String,
        anonKey: String,
        athleteName: String,
        onComplete: () -> Unit
    ) {
        repository.updateCloudConfig(url, anonKey, athleteName)
        _syncError.value = null
        if (repository.cloudConfig.value.isConfigured) {
            refreshSocial(syncStepsFirst = true)
        }
        onComplete()
    }

    fun updateAthleteName(name: String) {
        repository.updateAthleteName(name)
        if (repository.cloudConfig.value.isConfigured) {
            refreshSocial(syncStepsFirst = true)
        }
    }

    fun refreshSocial(syncStepsFirst: Boolean = true) {
        val cfg = repository.cloudConfig.value
        if (!cfg.isConfigured) return
        if (refreshSocialJob?.isActive == true) return
        refreshSocialJob = viewModelScope.launch {
            _syncBusy.value = true
            _syncError.value = null
            if (syncStepsFirst) {
                syncClient.syncDailyTotals(
                    config = cfg,
                    entries = repository.entries.value,
                    walks = repository.walks.value,
                    liveWalk = repository.liveWalk.value
                ).onFailure { _syncError.value = it.message }
            }
            syncClient.fetchMyGroups(cfg)
                .onSuccess { list ->
                    _groups.value = list
                    val currentId = _selectedGroup.value?.id
                    val target = list.firstOrNull { it.id == currentId } ?: list.firstOrNull()
                    _selectedGroup.value = target
                    if (target != null) {
                        loadLeaderboardForGroup(cfg, target.id, _leaderboardPeriod.value)
                        list.filter { it.id != target.id }.forEach { other ->
                            loadLeaderboardForGroup(cfg, other.id, _leaderboardPeriod.value)
                        }
                    } else {
                        _leaderboard.value = emptyList()
                    }
                }
                .onFailure { err ->
                    _syncError.value = err.message ?: "Could not load groups"
                }
            _syncBusy.value = false
        }
    }

    fun startRealtimeLeaderboardPolling() {
        if (realtimePollingJob?.isActive == true) return
        realtimePollingJob = viewModelScope.launch {
            var pollTick = 0
            var lastPushedSig = ""
            var lastPushedRouteSig = ""
            while (isActive) {
                val cfg = repository.cloudConfig.value
                val group = _selectedGroup.value
                if (cfg.isConfigured) {
                    val today = LocalDate.now().toString()
                    val todaySteps = repository.entries.value.firstOrNull { it.date == today }?.steps ?: 0
                    val todayWalks = repository.walks.value.filter { it.date == today }
                    val live = repository.liveWalk.value
                    val todayMeters = StepMetricsCalculator.computeMappedMetersToday(todayWalks, live)
                    val routeSig = "${todayWalks.size}|${live.isRecording}|${live.points.size}|${live.resumingWalkId}"
                    val currentSig = "$today|$todaySteps|${todayMeters.toInt()}|$routeSig"
                    val routeChanged = routeSig != lastPushedRouteSig
                    if (currentSig != lastPushedSig || pollTick == 0) {
                        val shouldSyncRoutes = (pollTick % 2 == 0) || routeChanged
                        syncClient.syncTodayRealtime(
                            config = cfg,
                            todayDate = today,
                            todaySteps = todaySteps,
                            todayMappedMeters = todayMeters,
                            todayWalks = todayWalks,
                            liveWalk = live,
                            syncRoutes = shouldSyncRoutes
                        ).onSuccess {
                            lastPushedSig = currentSig
                            if (shouldSyncRoutes) {
                                lastPushedRouteSig = routeSig
                            }
                        }
                    }
                    if (pollTick % 6 == 0) {
                        syncClient.fetchMyGroups(cfg).onSuccess { list ->
                            _groups.value = list
                            val selId = _selectedGroup.value?.id
                            if (selId != null && list.none { it.id == selId }) {
                                _selectedGroup.value = list.firstOrNull()
                            } else if (selId == null && list.isNotEmpty()) {
                                _selectedGroup.value = list.first()
                            }
                        }
                    }
                    val currentGroup = _selectedGroup.value ?: group
                    if (currentGroup != null) {
                        loadLeaderboardForGroup(cfg, currentGroup.id, _leaderboardPeriod.value)
                        if (pollTick % 3 == 0) {
                            _groups.value.filter { it.id != currentGroup.id }.forEach { other ->
                                loadLeaderboardForGroup(cfg, other.id, _leaderboardPeriod.value)
                            }
                        }
                        val member = _selectedMemberEntry.value
                        if (member != null && pollTick % 2 == 0) {
                            refreshMemberRoutesInternal(cfg, currentGroup.id, member, _leaderboardPeriod.value)
                        }
                        if (_roomMapOpen.value && pollTick % 2 == 0) {
                            refreshGroupRoutesInternal(cfg, currentGroup.id, _leaderboardPeriod.value)
                        }
                    }
                }
                pollTick++
                delay(10_000L)
            }
        }
    }

    fun stopRealtimeLeaderboardPolling() {
        realtimePollingJob?.cancel()
        realtimePollingJob = null
    }

    fun selectGroup(group: SocialGroup) {
        _selectedGroup.value = group
        _leaderboardsByGroup.value[group.id]?.let { cached ->
            _leaderboard.value = cached
        }
        val cfg = repository.cloudConfig.value
        if (!cfg.isConfigured) return
        viewModelScope.launch {
            _syncBusy.value = true
            _syncError.value = null
            loadLeaderboardForGroup(cfg, group.id, _leaderboardPeriod.value)
            _syncBusy.value = false
        }
    }

    fun setLeaderboardPeriod(period: LeaderboardPeriod) {
        _leaderboardPeriod.value = period
        rehydrateCachedOwnRows(repository.entries.value, repository.walks.value, repository.liveWalk.value)
        val cfg = repository.cloudConfig.value
        val group = _selectedGroup.value ?: return
        if (!cfg.isConfigured) return
        viewModelScope.launch {
            _syncBusy.value = true
            _syncError.value = null
            loadLeaderboardForGroup(cfg, group.id, period)
            _groups.value.filter { it.id != group.id }.forEach { other ->
                loadLeaderboardForGroup(cfg, other.id, period)
            }
            _syncBusy.value = false
        }
    }

    fun createGroup(name: String, onSuccess: (SocialGroup) -> Unit, onError: (String) -> Unit) {
        val cfg = repository.cloudConfig.value
        if (!cfg.isConfigured) {
            onError("Connect Supabase first.")
            return
        }
        val cleanName = name.trim()
        if (cleanName.isBlank()) {
            onError("Enter a group name.")
            return
        }
        viewModelScope.launch {
            _syncBusy.value = true
            _syncError.value = null
            syncClient.syncDailyTotals(
                config = cfg,
                entries = repository.entries.value,
                walks = repository.walks.value,
                liveWalk = repository.liveWalk.value
            )
            val code = SupabaseSyncClient.generateInviteCode()
            syncClient.createGroup(cfg, cleanName, code)
                .onSuccess { created ->
                    _groups.value = listOf(created) + _groups.value.filterNot { it.id == created.id }
                    _selectedGroup.value = created
                    loadLeaderboardForGroup(cfg, created.id, _leaderboardPeriod.value)
                    onSuccess(created)
                }
                .onFailure { err ->
                    val msg = err.message ?: "Failed to create group"
                    _syncError.value = msg
                    onError(msg)
                }
            _syncBusy.value = false
        }
    }

    fun joinGroup(
        codeOrLink: String,
        onSuccess: (SocialGroup) -> Unit,
        onError: (String) -> Unit
    ) {
        val cfg = repository.cloudConfig.value
        if (!cfg.isConfigured) {
            onError("Connect Supabase first.")
            return
        }
        viewModelScope.launch {
            _syncBusy.value = true
            _syncError.value = null
            syncClient.syncDailyTotals(
                config = cfg,
                entries = repository.entries.value,
                walks = repository.walks.value,
                liveWalk = repository.liveWalk.value
            )
            syncClient.joinGroupByCode(cfg, codeOrLink)
                .onSuccess { joined ->
                    _groups.value = listOf(joined) + _groups.value.filterNot { it.id == joined.id }
                    _selectedGroup.value = joined
                    _pendingInviteCode.value = null
                    loadLeaderboardForGroup(cfg, joined.id, _leaderboardPeriod.value)
                    onSuccess(joined)
                }
                .onFailure { err ->
                    val msg = err.message ?: "Could not join group"
                    _syncError.value = msg
                    onError(msg)
                }
            _syncBusy.value = false
        }
    }

    fun deleteGroup(
        group: SocialGroup,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        val cfg = repository.cloudConfig.value
        if (!cfg.isConfigured) {
            onError("Connect Supabase first.")
            return
        }
        viewModelScope.launch {
            _syncBusy.value = true
            _syncError.value = null
            syncClient.deleteOrLeaveGroup(cfg, group.id)
                .onSuccess {
                    val remaining = _groups.value.filterNot { it.id == group.id }
                    _groups.value = remaining
                    _leaderboardsByGroup.value = _leaderboardsByGroup.value - group.id
                    if (_selectedGroup.value?.id == group.id) {
                        val next = remaining.firstOrNull()
                        _selectedGroup.value = next
                        if (next != null) {
                            _leaderboard.value = _leaderboardsByGroup.value[next.id].orEmpty()
                            loadLeaderboardForGroup(cfg, next.id, _leaderboardPeriod.value)
                        } else {
                            _leaderboard.value = emptyList()
                        }
                    }
                    onSuccess()
                }
                .onFailure { err ->
                    val msg = err.message ?: "Could not delete room"
                    _syncError.value = msg
                    onError(msg)
                }
            _syncBusy.value = false
        }
    }

    fun openMemberRoutes(entry: LeaderboardEntry) {
        _selectedMemberEntry.value = entry
        _memberRoutes.value = emptyList()
        _memberRoutesError.value = null
        val cfg = repository.cloudConfig.value
        val group = _selectedGroup.value
        val period = _leaderboardPeriod.value
        if (entry.isMe) {
            val (start, end) = periodDateRange(period)
            _memberRoutes.value = SupabaseSyncClient.collectRoutesForWindow(
                deviceId = cfg.deviceId,
                displayName = entry.displayName,
                walks = repository.walks.value,
                liveWalk = repository.liveWalk.value,
                startDate = start,
                endDate = end
            )
        }
        if (!cfg.isConfigured || group == null) return
        viewModelScope.launch {
            _memberRoutesLoading.value = true
            refreshMemberRoutesInternal(cfg, group.id, entry, period)
            _memberRoutesLoading.value = false
        }
    }

    fun closeMemberRoutes() {
        _selectedMemberEntry.value = null
        _memberRoutes.value = emptyList()
        _memberRoutesError.value = null
        _memberRoutesLoading.value = false
    }

    fun openRoomMap() {
        _roomMapOpen.value = true
        _groupRoutes.value = emptyList()
        _memberRoutesError.value = null
        val cfg = repository.cloudConfig.value
        val group = _selectedGroup.value ?: return
        if (!cfg.isConfigured) return
        viewModelScope.launch {
            _memberRoutesLoading.value = true
            refreshGroupRoutesInternal(cfg, group.id, _leaderboardPeriod.value)
            _memberRoutesLoading.value = false
        }
    }

    fun closeRoomMap() {
        _roomMapOpen.value = false
        _groupRoutes.value = emptyList()
        _memberRoutesError.value = null
        _memberRoutesLoading.value = false
    }

    private fun periodDateRange(period: LeaderboardPeriod): Pair<String, String> {
        val today = LocalDate.now()
        val start = when (period) {
            LeaderboardPeriod.TODAY -> today
            LeaderboardPeriod.WEEK -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        }
        return start.toString() to today.toString()
    }

    private suspend fun refreshMemberRoutesInternal(
        cfg: CloudConfig,
        groupId: String,
        entry: LeaderboardEntry,
        period: LeaderboardPeriod
    ) {
        val (start, end) = periodDateRange(period)
        if (entry.isMe) {
            if (_selectedMemberEntry.value?.deviceId == entry.deviceId &&
                _selectedGroup.value?.id == groupId &&
                _leaderboardPeriod.value == period
            ) {
                _memberRoutes.value = SupabaseSyncClient.collectRoutesForWindow(
                    deviceId = cfg.deviceId,
                    displayName = entry.displayName,
                    walks = repository.walks.value,
                    liveWalk = repository.liveWalk.value,
                    startDate = start,
                    endDate = end
                )
                _memberRoutesError.value = null
            }
            return
        }
        syncClient.fetchMemberRoutes(
            config = cfg,
            groupId = groupId,
            targetDeviceId = entry.deviceId,
            startDate = start,
            endDate = end
        ).onSuccess { list ->
            if (_selectedMemberEntry.value?.deviceId == entry.deviceId &&
                _selectedGroup.value?.id == groupId &&
                _leaderboardPeriod.value == period
            ) {
                _memberRoutes.value = list
                _memberRoutesError.value = null
            }
        }.onFailure { err ->
            if (_selectedMemberEntry.value?.deviceId == entry.deviceId &&
                _selectedGroup.value?.id == groupId &&
                _leaderboardPeriod.value == period
            ) {
                val raw = err.message.orEmpty()
                _memberRoutesError.value = if (raw.contains("404") || raw.contains("Could not find", ignoreCase = true)) {
                    "Shared route maps need the latest Supabase SQL schema update."
                } else {
                    raw.ifBlank { "Could not load member routes" }
                }
            }
        }
    }

    private suspend fun refreshGroupRoutesInternal(
        cfg: CloudConfig,
        groupId: String,
        period: LeaderboardPeriod
    ) {
        val (start, end) = periodDateRange(period)
        syncClient.fetchGroupRoutes(
            config = cfg,
            groupId = groupId,
            startDate = start,
            endDate = end
        ).onSuccess { list ->
            if (_roomMapOpen.value &&
                _selectedGroup.value?.id == groupId &&
                _leaderboardPeriod.value == period
            ) {
                _groupRoutes.value = list
                _memberRoutesError.value = null
            }
        }.onFailure { err ->
            if (_roomMapOpen.value &&
                _selectedGroup.value?.id == groupId &&
                _leaderboardPeriod.value == period
            ) {
                val localOwn = SupabaseSyncClient.collectRoutesForWindow(
                    deviceId = cfg.deviceId,
                    displayName = cfg.athleteName.ifBlank { "You" },
                    walks = repository.walks.value,
                    liveWalk = repository.liveWalk.value,
                    startDate = start,
                    endDate = end
                )
                _groupRoutes.value = localOwn
                val raw = err.message.orEmpty()
                _memberRoutesError.value = if (raw.contains("404") || raw.contains("Could not find", ignoreCase = true)) {
                    "Friend route maps need the latest Supabase SQL schema update."
                } else {
                    raw.ifBlank { "Could not load room routes" }
                }
            }
        }
    }

    private fun rehydrateCachedOwnRows(
        currentEntries: List<DailyStepEntry>,
        currentWalks: List<WalkSession>,
        liveWalk: LiveWalkSnapshot
    ) {
        val cfg = repository.cloudConfig.value
        val (start, end) = periodDateRange(_leaderboardPeriod.value)
        if (_leaderboard.value.isNotEmpty()) {
            _leaderboard.value = hydrateOwnLeaderboardRow(
                rows = _leaderboard.value,
                entriesList = currentEntries,
                walksList = currentWalks,
                liveWalk = liveWalk,
                deviceId = cfg.deviceId,
                displayName = cfg.athleteName,
                startDate = start,
                endDate = end
            )
        }
        val byGroup = _leaderboardsByGroup.value
        if (byGroup.isNotEmpty()) {
            _leaderboardsByGroup.value = byGroup.mapValues { (_, list) ->
                hydrateOwnLeaderboardRow(
                    rows = list,
                    entriesList = currentEntries,
                    walksList = currentWalks,
                    liveWalk = liveWalk,
                    deviceId = cfg.deviceId,
                    displayName = cfg.athleteName,
                    startDate = start,
                    endDate = end
                )
            }
        }
    }

    private suspend fun loadLeaderboardForGroup(
        cfg: CloudConfig,
        groupId: String,
        period: LeaderboardPeriod
    ) {
        val (start, end) = periodDateRange(period)
        syncClient.fetchLeaderboard(
            config = cfg,
            groupId = groupId,
            startDate = start,
            endDate = end
        ).onSuccess { rows ->
            val hydrated = hydrateOwnLeaderboardRow(
                rows = rows,
                entriesList = repository.entries.value,
                walksList = repository.walks.value,
                liveWalk = repository.liveWalk.value,
                deviceId = cfg.deviceId,
                displayName = cfg.athleteName,
                startDate = start,
                endDate = end
            )
            _syncError.value = null
            _leaderboardsByGroup.value = _leaderboardsByGroup.value + (groupId to hydrated)
            if (_selectedGroup.value?.id == groupId && period == _leaderboardPeriod.value) {
                _leaderboard.value = hydrated
            }
            _lastSyncEpochMs.value = System.currentTimeMillis()
        }.onFailure { err ->
            _syncError.value = err.message ?: "Failed to load leaderboard"
        }
    }

    fun currentStreak(entriesList: List<DailyStepEntry>, goal: Int): Int {
        return computeGoalStreakStats(entriesList, goal).currentStreak
    }

    fun buildWeeklySummaries(
        entriesList: List<DailyStepEntry>,
        walksList: List<WalkSession>,
        goal: Int
    ): List<WeeklySummary> = buildRollingSevenDaySummaries(
        entriesList = entriesList,
        walksList = walksList,
        goal = goal
    )

    fun buildOverallAnalytics(
        entriesList: List<DailyStepEntry>,
        walksList: List<WalkSession>,
        goal: Int
    ): OverallAnalytics {
        val totalSteps = entriesList.sumOf { it.steps }
        val activeEntries = entriesList.filter { it.steps > 0 }
        val activeDays = activeEntries.size
        val dailyAvg = if (activeDays > 0) totalSteps / activeDays else 0
        val goalMetDays = entriesList.count { it.steps >= goal }
        val streakStats = computeGoalStreakStats(entriesList, goal)

        val walksByDate = walksList.groupBy { it.date }
        val strideM = StepMetricsCalculator.estimateStrideMeters(walksList)
        val totalKm = entriesList.sumOf { entry ->
            val dayWalks = walksByDate[entry.date].orEmpty()
            val mappedM = dayWalks.sumOf { it.distanceMeters }
            if (mappedM > 0.0) mappedM / 1000.0 else (entry.steps * strideM) / 1000.0
        }

        val best = activeEntries.maxByOrNull { it.steps }
        val bestFmt = DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())
        val bestLabel = best?.let { e ->
            runCatching { LocalDate.parse(e.date).format(bestFmt) }.getOrNull() ?: e.date
        } ?: "--"

        val monthFmt = DateTimeFormatter.ofPattern("MMM", Locale.getDefault())
        val byMonth = entriesList
            .mapNotNull { e ->
                runCatching { YearMonth.from(LocalDate.parse(e.date)) to e.steps }.getOrNull()
            }
            .groupBy({ it.first }, { it.second })
            .toSortedMap()
        val currentMonth = YearMonth.now()
        val recentMonths = (5L downTo 0L).map { offset ->
            val ym = currentMonth.minusMonths(offset)
            val sum = byMonth[ym]?.sum() ?: 0
            ym.format(monthFmt) to sum
        }

        return OverallAnalytics(
            totalSteps = totalSteps,
            totalDistanceKm = totalKm,
            dailyAverage = dailyAvg,
            activeDays = activeDays,
            goalMetDays = goalMetDays,
            currentStreak = streakStats.currentStreak,
            bestStreak = streakStats.bestStreak,
            todayStreakActive = streakStats.todayActive,
            lastSevenStreakDays = streakStats.lastSevenActive,
            bestDaySteps = best?.steps ?: 0,
            bestDayLabel = bestLabel,
            totalRoutesMapped = walksList.size,
            monthlyTotals = recentMonths
        )
    }

    private fun resolveTrackingStatus(): TrackingStatus {
        val ctx = getApplication<Application>()
        val sensorManager = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val hasMotionSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null ||
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null ||
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
        if (!hasMotionSensor) {
            return TrackingStatus.SENSOR_UNAVAILABLE
        }
        if (!repository.trackingEnabled.value) {
            return TrackingStatus.PAUSED
        }
        return if (hasActivityPermission(ctx)) {
            TrackingStatus.ACTIVE
        } else {
            TrackingStatus.PERMISSION_REQUIRED
        }
    }

    private fun resolveReadiness(): PermissionReadiness {
        val ctx = getApplication<Application>()
        val hasActivity = hasActivityPermission(ctx)
        val hasFine = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasBg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val powerManager = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = powerManager.isIgnoringBatteryOptimizations(ctx.packageName)
        val locationManager = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val systemLocationOn = runCatching {
            LocationManagerCompat.isLocationEnabled(locationManager)
        }.getOrDefault(true)
        val sensorManager = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensorLabel = when {
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null -> "Hardware pedometer"
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null -> "Hardware detector"
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null -> "Accelerometer fallback"
            else -> "Unavailable"
        }
        val strideMeters = StepMetricsCalculator.estimateStrideMeters(walks.value)

        return PermissionReadiness(
            hasActivityRecognition = hasActivity,
            hasFineLocation = hasFine,
            hasBackgroundLocation = hasBg,
            hasNotifications = hasNotif,
            isBatteryUnrestricted = batteryOk,
            isSystemLocationEnabled = systemLocationOn,
            sensorModeLabel = sensorLabel,
            calibratedStrideMeters = strideMeters
        )
    }

    private fun hasActivityPermission(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.ACTIVITY_RECOGNITION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    companion object {
        internal fun hydrateOwnLeaderboardRow(
            rows: List<LeaderboardEntry>,
            entriesList: List<DailyStepEntry>,
            walksList: List<WalkSession>,
            liveWalk: LiveWalkSnapshot?,
            deviceId: String,
            displayName: String,
            startDate: String,
            endDate: String,
            today: LocalDate = LocalDate.now()
        ): List<LeaderboardEntry> {
            val windowEntries = entriesList.filter { it.date >= startDate && it.date <= endDate }
            val localSteps = windowEntries.sumOf { it.steps }
            val activeDays = windowEntries.count { it.steps > 0 }
            val todayStr = today.toString()
            val windowWalks = walksList.filter { it.date >= startDate && it.date <= endDate }
            val nonTodayMeters = windowWalks.filter { it.date != todayStr }.sumOf { it.distanceMeters }
            val includeToday = todayStr in startDate..endDate
            val todayMeters = if (includeToday) {
                StepMetricsCalculator.computeMappedMetersToday(
                    todayWalks = windowWalks.filter { it.date == todayStr },
                    liveWalk = liveWalk
                )
            } else {
                0.0
            }
            val liveOverlap = includeToday && liveWalk != null && liveWalk.isRecording
            val localMeters = nonTodayMeters + todayMeters
            val strideM = StepMetricsCalculator.estimateStrideMeters(walksList)
            val localRoutes = SupabaseSyncClient.collectRoutesForWindow(
                deviceId = deviceId,
                displayName = displayName,
                walks = walksList,
                liveWalk = liveWalk,
                startDate = startDate,
                endDate = endDate,
                today = todayStr
            )
            val latest = localRoutes.firstOrNull()

            return rows.map { row ->
                if (!row.isMe) {
                    row
                } else {
                    row.copy(
                        totalSteps = localSteps,
                        totalMeters = maxOf(localMeters, (localSteps * strideM).takeIf { localWalksEmpty(windowWalks, liveOverlap) } ?: localMeters),
                        activeDays = activeDays,
                        routeCount = maxOf(row.routeCount, localRoutes.size),
                        isLiveWalking = latest?.isLive == true || row.isLiveWalking,
                        previewPoints = latest?.points ?: row.previewPoints
                    )
                }
            }.sortedWith(
                compareByDescending<LeaderboardEntry> { it.totalSteps }
                    .thenBy { it.displayName.lowercase(Locale.US) }
            )
        }

        private fun localWalksEmpty(windowWalks: List<WalkSession>, liveOverlap: Boolean): Boolean {
            return windowWalks.isEmpty() && !liveOverlap
        }

        internal data class StreakStats(
            val currentStreak: Int,
            val bestStreak: Int,
            val todayActive: Boolean,
            val lastSevenActive: List<Boolean>
        )

        /**
         * Builds daily streaks strictly from consecutive days meeting the user's daily step goal.
         */
        internal fun computeGoalStreakStats(
            entriesList: List<DailyStepEntry>,
            goal: Int,
            today: LocalDate = LocalDate.now()
        ): StreakStats {
            val safeGoal = goal.coerceAtLeast(1)
            val stepsByDate = entriesList.associate { it.date to it.steps }

            fun qualifies(date: LocalDate): Boolean {
                if (date.isAfter(today)) return false
                return (stepsByDate[date.toString()] ?: 0) >= safeGoal
            }

            val todayQualified = qualifies(today)
            var cursor = if (todayQualified) today else today.minusDays(1)
            var currentStreak = 0
            while (qualifies(cursor)) {
                currentStreak++
                cursor = cursor.minusDays(1)
            }

            val qualifiedDates = entriesList
                .filter { it.steps >= safeGoal }
                .mapNotNull { runCatching { LocalDate.parse(it.date) }.getOrNull() }
                .filter { !it.isAfter(today) }
                .distinct()
                .sorted()

            var bestStreak = currentStreak
            var runLen = 0
            var prevDate: LocalDate? = null
            for (d in qualifiedDates) {
                runLen = if (prevDate != null && d == prevDate.plusDays(1)) {
                    runLen + 1
                } else {
                    1
                }
                if (runLen > bestStreak) bestStreak = runLen
                prevDate = d
            }

            val lastSeven = (6L downTo 0L).map { offset -> qualifies(today.minusDays(offset)) }

            return StreakStats(
                currentStreak = currentStreak,
                bestStreak = bestStreak,
                todayActive = todayQualified,
                lastSevenActive = lastSeven
            )
        }

        internal fun buildRollingSevenDaySummaries(
            entriesList: List<DailyStepEntry>,
            walksList: List<WalkSession>,
            goal: Int,
            today: LocalDate = LocalDate.now()
        ): List<WeeklySummary> {
            val entryMap = entriesList.associateBy { it.date }
            val walksByDate = walksList.groupBy { it.date }

            val earliestDate = buildList {
                entriesList.mapNotNull { runCatching { LocalDate.parse(it.date) }.getOrNull() }
                    .forEach { if (!it.isAfter(today)) add(it) }
                walksList.mapNotNull { runCatching { LocalDate.parse(it.date) }.getOrNull() }
                    .forEach { if (!it.isAfter(today)) add(it) }
            }.minOrNull() ?: today

            val spanDays = ChronoUnit.DAYS.between(earliestDate, today).coerceAtLeast(0L)
            val windowCount = (spanDays / 7L).toInt() + 1
            val rangeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())

            return (0 until windowCount).map { idx ->
                val windowEnd = today.minusDays(idx * 7L)
                val windowStart = windowEnd.minusDays(6L)
                val days = (0L..6L).map { offset ->
                    val d = windowStart.plusDays(offset)
                    val key = d.toString()
                    val entry = entryMap[key]
                    WeeklyDayRow(
                        date = d,
                        steps = entry?.steps ?: 0,
                        note = entry?.note.orEmpty(),
                        tag = entry?.tag ?: WalkTag.NONE,
                        walks = walksByDate[key].orEmpty()
                    )
                }

                val windowWalks = days.flatMap { it.walks }
                val totalSteps = days.sumOf { it.steps }
                val totalDistance = windowWalks.sumOf { it.distanceMeters }
                val totalDuration = windowWalks.sumOf { it.durationMs }
                val goalMetDays = days.count { it.steps >= goal }
                val activeDays = days.count { it.steps > 0 }

                val label = when (idx) {
                    0 -> "Last 7 Days"
                    1 -> "Prior 7 Days"
                    else -> "${windowStart.format(rangeFormatter)} – ${windowEnd.format(rangeFormatter)}"
                }

                WeeklySummary(
                    weekStart = windowStart,
                    weekEnd = windowEnd,
                    label = label,
                    totalSteps = totalSteps,
                    totalDistanceMeters = totalDistance,
                    totalDurationMs = totalDuration,
                    goalMetDays = goalMetDays,
                    activeDays = activeDays,
                    dailyAverage = totalSteps / 7,
                    walks = windowWalks,
                    days = days
                )
            }
        }
    }
}
