package com.traillog.steps

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DirectionsWalk
import androidx.compose.material.icons.automirrored.outlined.ShowChart
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.traillog.steps.data.AppUpdateManager
import com.traillog.steps.data.AppUpdateUiState
import com.traillog.steps.data.InstallLaunchResult
import com.traillog.steps.data.MemberRoute
import com.traillog.steps.data.SocialGroup
import com.traillog.steps.data.SupabaseSyncClient
import com.traillog.steps.data.WalkSession
import com.traillog.steps.ui.StepsViewModel
import com.traillog.steps.ui.components.DayWalksSheet
import com.traillog.steps.ui.components.MemberRoutesSheet
import com.traillog.steps.ui.components.MultiRouteMapDialog
import com.traillog.steps.ui.components.RouteDetailDialog
import com.traillog.steps.ui.screens.CloudSetupSheet
import com.traillog.steps.ui.screens.CompeteScreen
import com.traillog.steps.ui.screens.CreateGroupSheet
import com.traillog.steps.ui.screens.GoalEditorSheet
import com.traillog.steps.ui.screens.JoinGroupSheet
import com.traillog.steps.ui.screens.OverviewScreen
import com.traillog.steps.ui.screens.RoomInviteQrSheet
import com.traillog.steps.ui.screens.SettingsSheet
import com.traillog.steps.ui.screens.TodayScreen
import com.traillog.steps.ui.screens.TrackingHealthSheet
import com.traillog.steps.ui.screens.TrendsScreen
import com.traillog.steps.ui.theme.TrailLogTheme
import com.traillog.steps.ui.theme.TrailPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val viewModel: StepsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#161513")),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#161513"))
        )
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }

        setContent {
            val darkTheme by viewModel.darkTheme.collectAsState()
            LaunchedEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(AndroidColor.parseColor("#161513"))
                    } else {
                        SystemBarStyle.light(
                            AndroidColor.parseColor("#EDEAE2"),
                            AndroidColor.parseColor("#EDEAE2")
                        )
                    },
                    navigationBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(AndroidColor.parseColor("#161513"))
                    } else {
                        SystemBarStyle.light(
                            AndroidColor.parseColor("#EDEAE2"),
                            AndroidColor.parseColor("#EDEAE2")
                        )
                    }
                )
            }
            TrailLogTheme(darkTheme = darkTheme) {
                TrailLogRoot(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.syncPermissionsAndService()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(AppUpdateManager.EXTRA_INSTALL_READY_UPDATE, false) == true) {
            intent.removeExtra(AppUpdateManager.EXTRA_INSTALL_READY_UPDATE)
            viewModel.requestInstallFromNotification()
        }
        val dataString = intent?.dataString ?: return
        if (dataString.contains("/join") || dataString.contains("traillog://join")) {
            viewModel.handleDeepLinkInvite(dataString)
        }
    }
}

@SuppressLint("BatteryLife")
@Composable
private fun TrailLogRoot(
    viewModel: StepsViewModel
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val entries by viewModel.entries.collectAsState()
    val walks by viewModel.walks.collectAsState()
    val liveWalk by viewModel.liveWalk.collectAsState()
    val dailyGoal by viewModel.dailyGoal.collectAsState()
    val trackingStatus by viewModel.trackingStatus.collectAsState()
    val trackingEnabled by viewModel.trackingEnabled.collectAsState()
    val darkTheme by viewModel.darkTheme.collectAsState()
    val streakReminderEnabled by viewModel.streakReminderEnabled.collectAsState()
    val appUpdateState by viewModel.appUpdateState.collectAsState()
    val autoUpdateEnabled by viewModel.autoUpdateEnabled.collectAsState()
    val pendingUpdateInstallPrompt by viewModel.pendingUpdateInstallPrompt.collectAsState()
    val readiness by viewModel.readiness.collectAsState()

    val cloudConfig by viewModel.cloudConfig.collectAsState()
    val groups by viewModel.groups.collectAsState()
    val selectedGroup by viewModel.selectedGroup.collectAsState()
    val leaderboard by viewModel.leaderboard.collectAsState()
    val leaderboardsByGroup by viewModel.leaderboardsByGroup.collectAsState()
    val leaderboardPeriod by viewModel.leaderboardPeriod.collectAsState()
    val syncError by viewModel.syncError.collectAsState()
    val pendingInviteCode by viewModel.pendingInviteCode.collectAsState()
    val selectedMemberEntry by viewModel.selectedMemberEntry.collectAsState()
    val memberRoutes by viewModel.memberRoutes.collectAsState()
    val memberRoutesLoading by viewModel.memberRoutesLoading.collectAsState()
    val memberRoutesError by viewModel.memberRoutesError.collectAsState()
    val groupRoutes by viewModel.groupRoutes.collectAsState()
    val roomMapOpen by viewModel.roomMapOpen.collectAsState()

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 4 })
    var selectedWalk by remember { mutableStateOf<WalkSession?>(null) }
    var inspectingLiveWalk by remember { mutableStateOf(false) }
    var selectedFriendRoute by remember { mutableStateOf<MemberRoute?>(null) }
    var inspectingMemberAllOnMap by remember { mutableStateOf(false) }
    var selectedDayDetail by remember { mutableStateOf<Pair<String, String>?>(null) }
    var inviteQrGroup by remember { mutableStateOf<SocialGroup?>(null) }
    var showSettingsSheet by remember { mutableStateOf(false) }
    var showTrackingHealthSheet by remember { mutableStateOf(false) }
    var showGoalSheet by remember { mutableStateOf(false) }
    var showBackgroundLocationGuide by remember { mutableStateOf(false) }
    var autoTriggeredInstallDigest by rememberSaveable { mutableStateOf<String?>(null) }
    var showCreateGroupSheet by remember { mutableStateOf(false) }
    var showJoinGroupSheet by remember { mutableStateOf(false) }
    var showCloudSetupSheet by remember { mutableStateOf(false) }

    LaunchedEffect(pendingInviteCode) {
        if (!pendingInviteCode.isNullOrBlank()) {
            pagerState.animateScrollToPage(3)
            if (cloudConfig.isConfigured) {
                showJoinGroupSheet = true
            } else {
                showCloudSetupSheet = true
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        viewModel.syncPermissionsAndService()
        val hasLocationNow = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            viewModel.readiness.value.hasFineLocation
        if (hasLocationNow &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !viewModel.readiness.value.hasBackgroundLocation
        ) {
            showBackgroundLocationGuide = true
        }
    }

    val backgroundLocationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.syncPermissionsAndService()
        if (!granted) {
            scope.launch {
                snackbarHostState.showSnackbar("Open Permissions -> Location -> Allow all the time")
            }
            val settingsIntent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )
            runCatching { context.startActivity(settingsIntent) }
        }
    }

    val jsonExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val payload = viewModel.buildJsonExport().toByteArray()
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(payload)
                        } ?: error("Could not open output stream")
                    }
                }.onSuccess {
                    snackbarHostState.showSnackbar("Backup exported")
                }.onFailure {
                    snackbarHostState.showSnackbar("Could not export backup")
                }
            }
        }
    }

    val jsonImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                            ?: error("Empty file")
                    }
                }.onSuccess { raw ->
                    viewModel.importJsonBackup(raw) { result ->
                        result.onSuccess { (eCount, wCount) ->
                            scope.launch {
                                snackbarHostState.showSnackbar("Restored $eCount days & $wCount routes")
                            }
                        }.onFailure {
                            scope.launch { snackbarHostState.showSnackbar("Invalid backup file") }
                        }
                    }
                }.onFailure {
                    snackbarHostState.showSnackbar("Could not read backup file")
                }
            }
        }
    }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (viewModel.canRequestPackageInstalls()) {
            viewModel.installReadyUpdate(context)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.syncPermissionsAndService()
        viewModel.checkForAppUpdatesIfNeeded(force = false)
    }

    val triggerInstall: () -> Unit = {
        when (viewModel.installReadyUpdate(context)) {
            InstallLaunchResult.LAUNCHED -> Unit
            InstallLaunchResult.NEEDS_UNKNOWN_SOURCES_PERMISSION -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    unknownSourcesLauncher.launch(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                } else {
                    viewModel.openUnknownSourcesSettings(context)
                }
            }
            InstallLaunchResult.MISSING_FILE -> Unit
        }
    }

    LaunchedEffect(appUpdateState, autoUpdateEnabled, pendingUpdateInstallPrompt) {
        val ready = appUpdateState as? AppUpdateUiState.ReadyToInstall
        if (ready != null && pendingUpdateInstallPrompt) {
            viewModel.clearPendingUpdateInstallPrompt()
            autoTriggeredInstallDigest = ready.info.sha256Hex
            triggerInstall()
        } else if (ready != null && autoUpdateEnabled && autoTriggeredInstallDigest != ready.info.sha256Hex) {
            autoTriggeredInstallDigest = ready.info.sha256Hex
            if (viewModel.canRequestPackageInstalls()) {
                viewModel.installReadyUpdate(context)
            }
        }
    }

    val requestCorePermissions = {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(Manifest.permission.ACTIVITY_RECOGNITION)
            }
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        permissionLauncher.launch(perms)
    }

    val requestBackgroundLocation = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    }

    val onOpenLocationSettings: () -> Unit = {
        val locIntent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        runCatching { context.startActivity(locIntent) }
        Unit
    }

    val requestUnrestrictedBattery: () -> Unit = {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
        runCatching { context.startActivity(intent) }.onFailure {
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            runCatching { context.startActivity(fallback) }
        }
        Unit
    }

    val shareInviteLink: (SocialGroup) -> Unit = { group ->
        val shareText = SupabaseSyncClient.buildShareText(group)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Join ${group.name} on Walk Karo Doston")
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        context.startActivity(Intent.createChooser(sendIntent, "Share room invite link"))
    }

    val launchQrScanner: () -> Unit = {
        runCatching {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .enableAutoZoom()
                .build()
            GmsBarcodeScanning.getClient(context, options)
                .startScan()
                .addOnSuccessListener { barcode ->
                    val raw = barcode.rawValue.orEmpty()
                    if (raw.isNotBlank()) {
                        showJoinGroupSheet = false
                        viewModel.joinGroup(
                            codeOrLink = raw,
                            onSuccess = { joined ->
                                scope.launch { snackbarHostState.showSnackbar("Joined ${joined.name}") }
                            },
                            onError = { msg ->
                                scope.launch { snackbarHostState.showSnackbar(msg) }
                            }
                        )
                    }
                }
                .addOnFailureListener {
                    scope.launch {
                        snackbarHostState.showSnackbar("QR scanner unavailable. Paste the room code.")
                    }
                    showJoinGroupSheet = true
                }
        }.onFailure {
            scope.launch {
                snackbarHostState.showSnackbar("QR scanner unavailable on this phone. Paste the room code.")
            }
            showJoinGroupSheet = true
        }
    }

    val todayDate = LocalDate.now()
    val todayKey = todayDate.toString()
    val todayEntry = entries.firstOrNull { it.date == todayKey }
    val todayWalks = remember(walks, todayKey) { walks.filter { it.date == todayKey } }
    val weeklySummaries = remember(entries, walks, dailyGoal) {
        viewModel.buildWeeklySummaries(entries, walks, dailyGoal)
    }
    val overallAnalytics = remember(entries, walks, dailyGoal) {
        viewModel.buildOverallAnalytics(entries, walks, dailyGoal)
    }
    val todayTitle = remember(todayKey) {
        todayDate.format(DateTimeFormatter.ofPattern("EEEE, MMM d", Locale.getDefault()))
    }

    val nf = NumberFormat.getIntegerInstance()

    Scaffold(
        containerColor = TrailPalette.PuttyGround,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(TrailPalette.PuttyGround)
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Crossfade(
                    targetState = pagerState.currentPage,
                    animationSpec = tween(durationMillis = 160),
                    label = "headerTitle"
                ) { page ->
                    val label = when (page) {
                        0 -> todayTitle
                        1 -> "Overview"
                        2 -> "Trends"
                        else -> "Rooms"
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.headlineSmall,
                        color = TrailPalette.InkPrimary
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = TrailPalette.StoneSurface,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable { showSettingsSheet = true }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "Settings",
                            tint = TrailPalette.InkPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(TrailPalette.StoneSurface)
                    .navigationBarsPadding()
            ) {
                HorizontalDivider(color = TrailPalette.RuleLine)
                val navItems = listOf(
                    "Today" to Icons.AutoMirrored.Outlined.DirectionsWalk,
                    "Overview" to Icons.Outlined.CalendarToday,
                    "Trends" to Icons.AutoMirrored.Outlined.ShowChart,
                    "Rooms" to Icons.Outlined.Groups
                )
                val indicatorFraction =
                    (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, 3f)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    navItems.forEachIndexed { idx, (label, icon) ->
                        val active = pagerState.currentPage == idx
                        val proximity =
                            (1f - kotlin.math.abs(indicatorFraction - idx)).coerceIn(0f, 1f)
                        val interactionSource = remember { MutableInteractionSource() }
                        val pillColor = lerp(
                            Color.Transparent,
                            TrailPalette.VermilionTint,
                            proximity
                        )
                        val contentTint = lerp(
                            TrailPalette.InkSecondary,
                            TrailPalette.FitBlue,
                            proximity
                        )
                        val labelColor = lerp(
                            TrailPalette.InkSecondary,
                            TrailPalette.InkPrimary,
                            proximity
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 56.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .semantics {
                                    role = Role.Tab
                                    selected = active
                                }
                                .clickable(
                                    interactionSource = interactionSource,
                                    indication = null
                                ) {
                                    scope.launch {
                                        pagerState.animateScrollToPage(
                                            page = idx,
                                            animationSpec = spring(
                                                dampingRatio = Spring.DampingRatioNoBouncy,
                                                stiffness = Spring.StiffnessMediumLow
                                            )
                                        )
                                    }
                                }
                                .padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(56.dp)
                                    .height(30.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(pillColor),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = label,
                                    tint = contentTint,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                                ),
                                maxLines = 1,
                                color = labelColor,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val readyUpd = appUpdateState as? AppUpdateUiState.ReadyToInstall
            if (readyUpd != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = TrailPalette.ForestGreenTint,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { triggerInstall() }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Update ready",
                            style = MaterialTheme.typography.labelLarge,
                            color = TrailPalette.InkPrimary
                        )
                        Text(
                            text = if (viewModel.canRequestPackageInstalls()) "Tap to update" else "Allow once & update",
                            style = MaterialTheme.typography.labelLarge,
                            color = TrailPalette.FitEmerald,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 3,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) { page ->
            when (page) {
                0 -> TodayScreen(
                    todayEntry = todayEntry,
                    todayWalks = todayWalks,
                    liveWalk = liveWalk,
                    dailyGoal = dailyGoal,
                    trackingStatus = trackingStatus,
                    readiness = readiness,
                    onRequestCorePermissions = requestCorePermissions,
                    onRequestBackgroundLocation = requestBackgroundLocation,
                    onRequestUnrestrictedBattery = requestUnrestrictedBattery,
                    onOpenLocationSettings = onOpenLocationSettings,
                    onOpenLiveWalk = { inspectingLiveWalk = true },
                    onOpenWalk = { walk -> selectedWalk = walk }
                )

                1 -> OverviewScreen(
                    entries = entries,
                    walks = walks,
                    analytics = overallAnalytics,
                    dailyGoal = dailyGoal,
                    strideMeters = readiness.calibratedStrideMeters,
                    onOpenDay = { dateKey, label ->
                        selectedDayDetail = dateKey to label
                    }
                )

                2 -> TrendsScreen(
                    entries = entries,
                    walks = walks,
                    weeks = weeklySummaries,
                    analytics = overallAnalytics,
                    dailyGoal = dailyGoal
                )

                else -> CompeteScreen(
                    cloudConfig = cloudConfig,
                    groups = groups,
                    selectedGroup = selectedGroup,
                    leaderboard = leaderboard,
                    leaderboardsByGroup = leaderboardsByGroup,
                    period = leaderboardPeriod,
                    syncError = syncError,
                    onStartPolling = { viewModel.startRealtimeLeaderboardPolling() },
                    onStopPolling = { viewModel.stopRealtimeLeaderboardPolling() },
                    onSelectGroup = { viewModel.selectGroup(it) },
                    onSelectPeriod = { viewModel.setLeaderboardPeriod(it) },
                    onSelectMember = { entry ->
                        inspectingMemberAllOnMap = false
                        selectedFriendRoute = null
                        viewModel.openMemberRoutes(entry)
                    },
                    onOpenRoomMap = {
                        selectedFriendRoute = null
                        viewModel.openRoomMap()
                    },
                    onOpenRoomInviteQr = { group -> inviteQrGroup = group },
                    onScanQrToJoin = launchQrScanner,
                    onOpenCreateGroup = { showCreateGroupSheet = true },
                    onOpenJoinGroup = { showJoinGroupSheet = true },
                    onOpenCloudSetup = { showCloudSetupSheet = true },
                    onDeleteRoom = { group ->
                        viewModel.deleteGroup(
                            group = group,
                            onSuccess = {
                                scope.launch { snackbarHostState.showSnackbar("Removed ${group.name}") }
                            },
                            onError = { msg ->
                                scope.launch { snackbarHostState.showSnackbar(msg) }
                            }
                        )
                    },
                    isVisible = pagerState.settledPage == 3
                )
            }
        }
        }
    }

    LaunchedEffect(liveWalk.isRecording) {
        if (!liveWalk.isRecording) {
            inspectingLiveWalk = false
        }
    }

    if (inspectingLiveWalk && liveWalk.isRecording) {
        val endMs = liveWalk.points.lastOrNull()?.timestampMs
            ?.coerceAtLeast(liveWalk.startTimeMs)
            ?: System.currentTimeMillis().coerceAtLeast(liveWalk.startTimeMs)
        val liveSession = WalkSession(
            id = if (liveWalk.resumingWalkId > 0L) liveWalk.resumingWalkId else -1L,
            date = todayKey,
            title = "Active Walk",
            startTimeMs = liveWalk.startTimeMs,
            endTimeMs = endMs,
            steps = liveWalk.steps,
            distanceMeters = liveWalk.distanceMeters,
            points = liveWalk.points,
            breaks = liveWalk.breaks
        )
        RouteDetailDialog(
            walk = liveSession,
            onDismiss = { inspectingLiveWalk = false },
            onDelete = {},
            isLive = true
        )
    } else if (selectedWalk == null) {
        selectedDayDetail?.let { (dateKey, label) ->
            val liveDaySteps = entries.firstOrNull { it.date == dateKey }?.steps ?: 0
            val liveDayWalks = walks.filter { it.date == dateKey }
            DayWalksSheet(
                dateLabel = label,
                steps = liveDaySteps,
                walks = liveDayWalks,
                onDismiss = { selectedDayDetail = null },
                onOpenWalk = { walk ->
                    selectedWalk = walk
                },
                onMergeWalks = {
                    if (viewModel.mergeWalksForDate(dateKey)) {
                        scope.launch {
                            snackbarHostState.showSnackbar("Combined into 1 singular walk")
                        }
                    }
                }
            )
        }
    }

    if (!inspectingLiveWalk) {
        selectedWalk?.let { walk ->
            RouteDetailDialog(
                walk = walk,
                onDismiss = { selectedWalk = null },
                onDelete = { walkId ->
                    viewModel.deleteWalk(walkId)
                    selectedWalk = null
                    scope.launch { snackbarHostState.showSnackbar("Route deleted") }
                }
            )
        }
    }

    val activeFriendRoute = selectedFriendRoute
    val activeMember = selectedMemberEntry
    val activeGroup = selectedGroup
    when {
        activeFriendRoute != null -> {
            val ownerName = activeFriendRoute.displayName.ifBlank {
                activeMember?.displayName.orEmpty()
            }
            val sub = when {
                activeFriendRoute.isLive && ownerName.isNotBlank() -> "$ownerName · Walking now"
                activeFriendRoute.isLive -> "Walking now · Live map"
                ownerName.isNotBlank() -> "$ownerName · ${leaderboardPeriod.label}"
                else -> null
            }
            RouteDetailDialog(
                walk = activeFriendRoute.toWalkSession(),
                onDismiss = { selectedFriendRoute = null },
                onDelete = {},
                isLive = activeFriendRoute.isLive,
                canDelete = false,
                subtitleOverride = sub
            )
        }

        inspectingMemberAllOnMap && activeMember != null -> {
            val count = memberRoutes.size
            MultiRouteMapDialog(
                title = "${activeMember.displayName}'s Paths",
                subtitle = "${leaderboardPeriod.label} · $count ${if (count == 1) "path" else "paths"}",
                routes = memberRoutes,
                errorMessage = memberRoutesError,
                onDismiss = { inspectingMemberAllOnMap = false },
                onInspectSingleRoute = { route -> selectedFriendRoute = route }
            )
        }

        roomMapOpen && activeGroup != null -> {
            val count = groupRoutes.size
            val walkers = groupRoutes.map { it.deviceId }.distinct().size
            MultiRouteMapDialog(
                title = "${activeGroup.name} Map",
                subtitle = "${leaderboardPeriod.label} · $count ${if (count == 1) "path" else "paths"} · $walkers ${if (walkers == 1) "walker" else "walkers"}",
                routes = groupRoutes,
                errorMessage = memberRoutesError,
                onDismiss = { viewModel.closeRoomMap() },
                onInspectSingleRoute = { route -> selectedFriendRoute = route }
            )
        }

        activeMember != null -> {
            MemberRoutesSheet(
                member = activeMember,
                periodLabel = leaderboardPeriod.label,
                routes = memberRoutes,
                isLoading = memberRoutesLoading,
                errorMessage = memberRoutesError,
                onDismiss = {
                    inspectingMemberAllOnMap = false
                    selectedFriendRoute = null
                    viewModel.closeMemberRoutes()
                },
                onOpenRoute = { route -> selectedFriendRoute = route },
                onOpenAllOnMap = { inspectingMemberAllOnMap = true }
            )
        }
    }

    if (showSettingsSheet) {
        SettingsSheet(
            dailyGoal = dailyGoal,
            trackingEnabled = trackingEnabled,
            darkTheme = darkTheme,
            streakReminderEnabled = streakReminderEnabled,
            autoUpdateEnabled = autoUpdateEnabled,
            appUpdateState = appUpdateState,
            todaySteps = todayEntry?.steps ?: 0,
            readiness = readiness,
            cloudConfig = cloudConfig,
            onDismiss = { showSettingsSheet = false },
            onToggleTracking = { viewModel.toggleTracking(it) },
            onToggleDarkTheme = { viewModel.toggleDarkTheme(it) },
            onToggleStreakReminder = { viewModel.toggleStreakReminder(it) },
            onToggleAutoUpdate = { viewModel.toggleAutoUpdate(it) },
            onCheckOrApplyUpdate = {
                when (val upd = appUpdateState) {
                    is AppUpdateUiState.ReadyToInstall -> {
                        showSettingsSheet = false
                        triggerInstall()
                    }
                    is AppUpdateUiState.Available -> viewModel.downloadAppUpdate(upd.info)
                    else -> viewModel.checkForAppUpdatesIfNeeded(force = true)
                }
            },
            onResetTodaySteps = {
                viewModel.resetTodaySteps()
                scope.launch { snackbarHostState.showSnackbar("Today's steps reset to 0") }
            },
            onOpenGoalEditor = { showGoalSheet = true },
            onOpenCloudSetup = { showCloudSetupSheet = true },
            onExportJson = { jsonExportLauncher.launch("walk-karo-doston-backup-$todayKey.json") },
            onImportJson = { jsonImportLauncher.launch(arrayOf("application/json", "*/*")) },
            onOpenTrackingHealth = { showTrackingHealthSheet = true }
        )
    }

    if (showTrackingHealthSheet) {
        TrackingHealthSheet(
            readiness = readiness,
            onDismiss = { showTrackingHealthSheet = false },
            onRequestCorePermissions = requestCorePermissions,
            onRequestBackgroundLocation = requestBackgroundLocation,
            onRequestUnrestrictedBattery = requestUnrestrictedBattery,
            onOpenLocationSettings = onOpenLocationSettings,
            onOpenOemAutostart = { openOemBackgroundSettings(context) }
        )
    }

    if (showBackgroundLocationGuide) {
        AlertDialog(
            onDismissRequest = { showBackgroundLocationGuide = false },
            containerColor = TrailPalette.StoneElevated,
            titleContentColor = TrailPalette.InkPrimary,
            textContentColor = TrailPalette.InkSecondary,
            title = { Text("Enable Pocket Walk Maps") },
            text = {
                Text(
                    "Choose 'Allow all the time' on the next screen so your phone draws outdoor maps even while locked in your pocket."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBackgroundLocationGuide = false
                        requestBackgroundLocation()
                    }
                ) {
                    Text("Allow All the Time", color = TrailPalette.FitBlue)
                }
            },
            dismissButton = {
                TextButton(onClick = { showBackgroundLocationGuide = false }) {
                    Text("Later", color = TrailPalette.InkSecondary)
                }
            }
        )
    }

    if (showGoalSheet) {
        GoalEditorSheet(
            currentGoal = dailyGoal,
            onDismiss = { showGoalSheet = false },
            onSave = { newGoal ->
                viewModel.updateDailyGoal(newGoal)
                showGoalSheet = false
                scope.launch {
                    snackbarHostState.showSnackbar("Goal set to ${nf.format(newGoal)} steps")
                }
            }
        )
    }

    if (showCreateGroupSheet) {
        CreateGroupSheet(
            onDismiss = { showCreateGroupSheet = false },
            onCreate = { groupName ->
                viewModel.createGroup(
                    name = groupName,
                    onSuccess = { created ->
                        showCreateGroupSheet = false
                        inviteQrGroup = created
                    },
                    onError = { msg ->
                        scope.launch { snackbarHostState.showSnackbar(msg) }
                    }
                )
            }
        )
    }

    inviteQrGroup?.let { group ->
        RoomInviteQrSheet(
            group = group,
            onDismiss = { inviteQrGroup = null },
            onShareLink = shareInviteLink,
            onCopiedCode = {
                scope.launch { snackbarHostState.showSnackbar("Copied room code ${group.inviteCode}") }
            }
        )
    }

    if (showJoinGroupSheet) {
        JoinGroupSheet(
            initialCode = pendingInviteCode.orEmpty(),
            onDismiss = {
                showJoinGroupSheet = false
                viewModel.clearPendingInviteCode()
            },
            onScanQr = launchQrScanner,
            onJoin = { codeOrLink ->
                viewModel.joinGroup(
                    codeOrLink = codeOrLink,
                    onSuccess = { joined ->
                        showJoinGroupSheet = false
                        scope.launch { snackbarHostState.showSnackbar("Joined ${joined.name}") }
                    },
                    onError = { msg ->
                        scope.launch { snackbarHostState.showSnackbar(msg) }
                    }
                )
            }
        )
    }

    if (showCloudSetupSheet) {
        CloudSetupSheet(
            currentConfig = cloudConfig,
            onDismiss = { showCloudSetupSheet = false },
            onSave = { url, key, name ->
                viewModel.saveCloudSetup(url, key, name) {
                    showCloudSetupSheet = false
                    if (!pendingInviteCode.isNullOrBlank()) {
                        showJoinGroupSheet = true
                    } else {
                        scope.launch { snackbarHostState.showSnackbar("Name updated") }
                    }
                }
            }
        )
    }
}

private fun openOemBackgroundSettings(context: Context) {
    val candidates = listOf(
        Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
        Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
        Intent().setComponent(ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
        Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity")),
        Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
        Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
        Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
        Intent().setComponent(ComponentName("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")),
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)
        )
    )
    for (candidate in candidates) {
        if (runCatching { context.startActivity(candidate) }.isSuccess) {
            return
        }
    }
}
