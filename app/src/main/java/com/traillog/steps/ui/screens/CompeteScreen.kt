package com.traillog.steps.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.traillog.steps.data.CloudConfig
import com.traillog.steps.data.LeaderboardEntry
import com.traillog.steps.data.SocialGroup
import com.traillog.steps.data.SupabaseSyncClient
import com.traillog.steps.ui.LeaderboardPeriod
import com.traillog.steps.ui.components.RoutePathThumbnail
import com.traillog.steps.ui.components.generateQrBitmap
import com.traillog.steps.ui.theme.TrailPalette
import kotlinx.coroutines.launch
import java.text.NumberFormat

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CompeteScreen(
    cloudConfig: CloudConfig,
    groups: List<SocialGroup>,
    selectedGroup: SocialGroup?,
    leaderboard: List<LeaderboardEntry>,
    leaderboardsByGroup: Map<String, List<LeaderboardEntry>> = emptyMap(),
    period: LeaderboardPeriod,
    syncError: String?,
    onStartPolling: () -> Unit,
    onStopPolling: () -> Unit,
    onSelectGroup: (SocialGroup) -> Unit,
    onSelectPeriod: (LeaderboardPeriod) -> Unit,
    onSelectMember: (LeaderboardEntry) -> Unit,
    onOpenRoomMap: () -> Unit,
    onOpenRoomInviteQr: (SocialGroup) -> Unit,
    onScanQrToJoin: () -> Unit,
    onOpenCreateGroup: () -> Unit,
    onOpenJoinGroup: () -> Unit,
    onOpenCloudSetup: () -> Unit,
    onDeleteRoom: (SocialGroup) -> Unit = {},
    isVisible: Boolean = true,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(isVisible, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> if (isVisible) onStartPolling()
                Lifecycle.Event.ON_STOP -> onStopPolling()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (isVisible && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            onStartPolling()
        } else {
            onStopPolling()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onStopPolling()
        }
    }

    val nf = NumberFormat.getIntegerInstance()
    val scope = rememberCoroutineScope()
    var pendingDeleteGroup by remember { mutableStateOf<SocialGroup?>(null) }

    if (!cloudConfig.isConfigured) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Walk With Friends",
                style = MaterialTheme.typography.headlineSmall,
                color = TrailPalette.InkPrimary
            )
            Text(
                text = "Create a private room, share a QR code or invite link, and follow live daily and weekly step leaderboards together.",
                style = MaterialTheme.typography.bodyMedium,
                color = TrailPalette.InkSecondary
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(TrailPalette.StoneSurface)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "1. Pick your leaderboard display name",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TrailPalette.InkPrimary
                )
                Text(
                    text = "2. Enter your room sync server URL & key",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TrailPalette.InkPrimary
                )
                Text(
                    text = "3. Create or join a room with a friend's QR",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TrailPalette.InkPrimary
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Button(
                onClick = onOpenCloudSetup,
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TrailPalette.InkPrimary,
                    contentColor = TrailPalette.PuttyGround
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
            ) {
                Text("Set Up Live Rooms", style = MaterialTheme.typography.labelLarge)
            }
        }
        return
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Quiet monochrome utility strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = TrailPalette.StoneSurface,
                    border = BorderStroke(1.dp, TrailPalette.RuleLine),
                    modifier = Modifier
                        .heightIn(min = 34.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenJoinGroup)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Join",
                            style = MaterialTheme.typography.labelMedium,
                            color = TrailPalette.InkPrimary
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = TrailPalette.StoneElevated,
                    border = BorderStroke(1.dp, TrailPalette.RuleLine),
                    modifier = Modifier
                        .heightIn(min = 34.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenCreateGroup)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "+ New",
                            style = MaterialTheme.typography.labelMedium,
                            color = TrailPalette.InkPrimary
                        )
                    }
                }
            }
        }

        if (!syncError.isNullOrBlank()) {
            Text(
                text = syncError,
                style = MaterialTheme.typography.bodyMedium,
                color = TrailPalette.CrimsonError,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
            )
        }

        if (groups.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "No rooms yet",
                    style = MaterialTheme.typography.headlineSmall,
                    color = TrailPalette.InkPrimary
                )
                Text(
                    text = "Create a private room or scan a friend's QR to see steps and live routes together.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TrailPalette.InkSecondary
                )
                Spacer(modifier = Modifier.height(6.dp))
                Button(
                    onClick = onOpenCreateGroup,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TrailPalette.InkPrimary,
                        contentColor = TrailPalette.PuttyGround
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                ) {
                    Text("Create Room", style = MaterialTheme.typography.labelLarge)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onScanQrToJoin,
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TrailPalette.StoneElevated,
                            contentColor = TrailPalette.InkPrimary
                        ),
                        border = BorderStroke(1.dp, TrailPalette.RuleLine),
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp)
                    ) {
                        Text("Scan QR", style = MaterialTheme.typography.labelLarge)
                    }
                    Button(
                        onClick = onOpenJoinGroup,
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TrailPalette.StoneSurface,
                            contentColor = TrailPalette.InkPrimary
                        ),
                        border = BorderStroke(1.dp, TrailPalette.RuleLine),
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp)
                    ) {
                        Text("Enter Code", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            return@Column
        }

        val initialIdx = remember(groups.size) {
            val selId = selectedGroup?.id
            groups.indexOfFirst { it.id == selId }.coerceAtLeast(0)
        }
        val roomPagerState = rememberPagerState(
            initialPage = initialIdx,
            pageCount = { groups.size }
        )

        LaunchedEffect(roomPagerState.settledPage, roomPagerState.isScrollInProgress, groups) {
            val target = groups.getOrNull(roomPagerState.settledPage)
            if (!roomPagerState.isScrollInProgress &&
                roomPagerState.settledPage == roomPagerState.currentPage &&
                target != null &&
                target.id != selectedGroup?.id &&
                groups.none { it.id == selectedGroup?.id && roomPagerState.settledPage != groups.indexOf(it) }
            ) {
                onSelectGroup(target)
            }
        }

        LaunchedEffect(selectedGroup?.id, groups) {
            val targetIdx = groups.indexOfFirst { it.id == selectedGroup?.id }
            if (targetIdx >= 0 && targetIdx != roomPagerState.currentPage && !roomPagerState.isScrollInProgress) {
                roomPagerState.animateScrollToPage(targetIdx)
            }
        }

        if (groups.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                groups.forEachIndexed { idx, group ->
                    val active = roomPagerState.currentPage == idx
                    Column(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .semantics {
                                role = Role.Tab
                                selected = active
                            }
                            .clickable {
                                scope.launch { roomPagerState.animateScrollToPage(idx) }
                            }
                            .padding(vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = group.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) TrailPalette.InkPrimary else TrailPalette.InkSecondary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .width(22.dp)
                                .height(2.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (active) TrailPalette.InkPrimary else Color.Transparent)
                        )
                    }
                }
            }
        }

        CompositionLocalProvider(LocalOverscrollConfiguration provides null) {
            HorizontalPager(
                state = roomPagerState,
                userScrollEnabled = groups.size > 1,
                beyondViewportPageCount = 1,
                pageSpacing = 12.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) { pageIdx ->
            val group = groups[pageIdx]
            val pageRows = leaderboardsByGroup[group.id]
                ?: if (selectedGroup?.id == group.id) leaderboard else emptyList()
            val totalPaths = pageRows.sumOf { it.routeCount }
            val liveWalkers = pageRows.count { it.isLiveWalking }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)
            ) {
                item {
                    // Google Fit M3 room summary card
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .background(TrailPalette.StoneSurface)
                            .padding(18.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = group.name,
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = TrailPalette.InkPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "${group.memberCount} ${if (group.memberCount == 1) "member" else "members"} · $totalPaths ${if (totalPaths == 1) "path" else "paths"}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TrailPalette.InkSecondary
                                    )
                                    if (liveWalkers > 0) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(7.dp)
                                                    .clip(CircleShape)
                                                    .background(TrailPalette.FitEmerald)
                                            )
                                            Text(
                                                text = "$liveWalkers live",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = TrailPalette.InkPrimary
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.width(12.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = TrailPalette.StoneElevated,
                                    border = BorderStroke(1.dp, TrailPalette.RuleLine),
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .clickable { pendingDeleteGroup = group }
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Outlined.DeleteOutline,
                                            contentDescription = "Delete room",
                                            tint = TrailPalette.CrimsonError,
                                            modifier = Modifier.size(19.dp)
                                        )
                                    }
                                }
                                Surface(
                                    shape = CircleShape,
                                    color = TrailPalette.StoneElevated,
                                    border = BorderStroke(1.dp, TrailPalette.RuleLine),
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .clickable { onOpenRoomInviteQr(group) }
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Outlined.QrCode2,
                                            contentDescription = "Invite QR",
                                            tint = TrailPalette.InkPrimary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        HorizontalDivider(color = TrailPalette.RuleLine)
                        Spacer(modifier = Modifier.height(14.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Tonal period capsule (zero blinding white slab)
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(TrailPalette.PuttyGround)
                                    .border(1.dp, TrailPalette.RuleLine, RoundedCornerShape(999.dp))
                                    .padding(3.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                LeaderboardPeriod.entries.forEach { tab ->
                                    val active = period == tab
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (active) TrailPalette.StoneElevated else Color.Transparent)
                                            .then(
                                                if (active) {
                                                    Modifier.border(1.dp, TrailPalette.RuleLine, RoundedCornerShape(999.dp))
                                                } else {
                                                    Modifier
                                                }
                                            )
                                            .semantics {
                                                role = Role.Tab
                                                selected = active
                                            }
                                            .clickable { onSelectPeriod(tab) }
                                            .padding(horizontal = 14.dp, vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = tab.label,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (active) TrailPalette.InkPrimary else TrailPalette.InkSecondary
                                        )
                                    }
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = TrailPalette.StoneElevated,
                                border = BorderStroke(1.dp, TrailPalette.RuleLine),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable(onClick = onOpenRoomMap)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Map,
                                        contentDescription = null,
                                        tint = TrailPalette.InkPrimary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "Room Map",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = TrailPalette.InkPrimary
                                    )
                                }
                            }
                        }

                        if (groups.size > 1) {
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                groups.forEachIndexed { dotIdx, _ ->
                                    val isCurrent = pageIdx == dotIdx
                                    Box(
                                        modifier = Modifier
                                            .padding(horizontal = 3.dp)
                                            .width(if (isCurrent) 18.dp else 5.dp)
                                            .height(4.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (isCurrent) TrailPalette.InkPrimary else TrailPalette.InkDisabled)
                                    )
                                }
                            }
                        }

                        if (period == LeaderboardPeriod.TODAY &&
                            pageRows.isNotEmpty() &&
                            pageRows.none { it.routeCount > 0 || it.isLiveWalking }
                        ) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = TrailPalette.PuttyGround,
                                border = BorderStroke(1.dp, TrailPalette.RuleLine),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onSelectPeriod(LeaderboardPeriod.WEEK) }
                            ) {
                                Text(
                                    text = "No maps recorded today yet. Tap to view This Week maps",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TrailPalette.FitBlue,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }

                itemsIndexed(pageRows, key = { _, row -> "${group.id}:${row.deviceId}" }) { idx, row ->
                    val rank = idx + 1
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectMember(row) }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 15.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = rank.toString(),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (rank == 1) TrailPalette.InkPrimary else TrailPalette.InkDisabled,
                                    modifier = Modifier.width(26.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = buildAnnotatedString {
                                                append(row.displayName)
                                                if (row.isMe) {
                                                    withStyle(SpanStyle(color = TrailPalette.InkSecondary, fontWeight = FontWeight.Normal)) {
                                                        append(" · you")
                                                    }
                                                }
                                            },
                                            style = MaterialTheme.typography.titleMedium,
                                            color = TrailPalette.InkPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (row.isLiveWalking) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(6.dp)
                                                        .clip(CircleShape)
                                                        .background(TrailPalette.Vermilion)
                                                )
                                                Text(
                                                    text = "Live",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = TrailPalette.Vermilion
                                                )
                                            }
                                        }
                                    }
                                    val pathText = "${row.routeCount} ${if (row.routeCount == 1) "path" else "paths"}"
                                    Text(
                                        text = "%.1f km · %s".format(row.totalMeters / 1000.0, pathText),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TrailPalette.InkSecondary
                                    )
                                }
                            }

                            if (row.previewPoints.size >= 2) {
                                RoutePathThumbnail(
                                    points = row.previewPoints,
                                    strokeColorOverride = if (row.isLiveWalking) {
                                        TrailPalette.Vermilion
                                    } else {
                                        TrailPalette.InkPrimary.copy(alpha = 0.85f)
                                    },
                                    cornerRadiusDp = 10,
                                    modifier = Modifier
                                        .padding(end = 12.dp)
                                        .size(40.dp)
                                )
                            }

                            Text(
                                text = nf.format(row.totalSteps),
                                style = MaterialTheme.typography.headlineSmall,
                                color = TrailPalette.InkPrimary
                            )
                        }
                        HorizontalDivider(color = TrailPalette.RuleLine.copy(alpha = 0.65f))
                    }
                }
            }
            }
        }

        val groupToDelete = pendingDeleteGroup
        if (groupToDelete != null) {
            AlertDialog(
                onDismissRequest = { pendingDeleteGroup = null },
                containerColor = TrailPalette.StoneSurface,
                titleContentColor = TrailPalette.InkPrimary,
                textContentColor = TrailPalette.InkSecondary,
                title = { Text("Delete \"${groupToDelete.name}\"?") },
                text = {
                    Text("If you created this room, it will be deleted for all members. Otherwise, you will leave the room.")
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingDeleteGroup = null
                            onDeleteRoom(groupToDelete)
                        }
                    ) {
                        Text(
                            text = "Delete",
                            color = TrailPalette.CrimsonError,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDeleteGroup = null }) {
                        Text("Cancel", color = TrailPalette.InkSecondary)
                    }
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomInviteQrSheet(
    group: SocialGroup,
    onDismiss: () -> Unit,
    onShareLink: (SocialGroup) -> Unit,
    onCopiedCode: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val qrPayload = remember(group.inviteCode) { SupabaseSyncClient.buildQrPayload(group) }
    val qrBitmap = remember(qrPayload) { generateQrBitmap(qrPayload, 512) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = TrailPalette.StoneElevated,
        contentColor = TrailPalette.InkPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Invite to ${group.name}",
                style = MaterialTheme.typography.headlineSmall,
                color = TrailPalette.InkPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Friends can scan with any camera to download & join · Code: ${group.inviteCode}",
                style = MaterialTheme.typography.bodyMedium,
                color = TrailPalette.InkSecondary,
                modifier = Modifier.clickable {
                    clipboard.setText(AnnotatedString(group.inviteCode))
                    onCopiedCode()
                }
            )
            Spacer(modifier = Modifier.height(18.dp))

            if (qrBitmap != null) {
                Surface(
                    color = Color.White,
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Image(
                        bitmap = qrBitmap,
                        contentDescription = "Room QR Code",
                        modifier = Modifier
                            .size(196.dp)
                            .padding(12.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(22.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                ) {
                    Text("Close", style = MaterialTheme.typography.labelLarge, color = TrailPalette.InkSecondary)
                }
                Button(
                    onClick = { onShareLink(group) },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TrailPalette.InkPrimary,
                        contentColor = TrailPalette.PuttyGround
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                ) {
                    Text("Share Link", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateGroupSheet(
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit
) {
    var name by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = TrailPalette.StoneElevated,
        contentColor = TrailPalette.InkPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 26.dp)
                .imePadding()
        ) {
            Text(
                text = "New Room",
                style = MaterialTheme.typography.headlineSmall,
                color = TrailPalette.InkPrimary
            )
            Spacer(modifier = Modifier.height(14.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Room name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                ) {
                    Text("Cancel", style = MaterialTheme.typography.labelLarge, color = TrailPalette.InkSecondary)
                }
                Button(
                    onClick = { onCreate(name) },
                    enabled = name.trim().isNotEmpty(),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TrailPalette.InkPrimary,
                        contentColor = TrailPalette.PuttyGround
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                ) {
                    Text("Create", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JoinGroupSheet(
    initialCode: String,
    onDismiss: () -> Unit,
    onScanQr: () -> Unit,
    onJoin: (String) -> Unit
) {
    var codeOrLink by remember(initialCode) { mutableStateOf(initialCode) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = TrailPalette.StoneElevated,
        contentColor = TrailPalette.InkPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 26.dp)
                .imePadding()
        ) {
            Text(
                text = "Join Room",
                style = MaterialTheme.typography.headlineSmall,
                color = TrailPalette.InkPrimary
            )
            Spacer(modifier = Modifier.height(14.dp))
            OutlinedTextField(
                value = codeOrLink,
                onValueChange = { codeOrLink = it },
                label = { Text("Invite link or code") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onScanQr,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TrailPalette.Vermilion,
                        contentColor = TrailPalette.OnVermilion
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                ) {
                    Text("Scan QR", style = MaterialTheme.typography.labelLarge)
                }
                Button(
                    onClick = { onJoin(codeOrLink) },
                    enabled = codeOrLink.trim().isNotEmpty(),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TrailPalette.InkPrimary,
                        contentColor = TrailPalette.PuttyGround
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                ) {
                    Text("Join", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudSetupSheet(
    currentConfig: CloudConfig,
    onDismiss: () -> Unit,
    onSave: (url: String, key: String, athleteName: String) -> Unit
) {
    var athleteName by remember(currentConfig.athleteName) { mutableStateOf(currentConfig.athleteName) }
    var supabaseUrl by remember(currentConfig.supabaseUrl) { mutableStateOf(currentConfig.supabaseUrl) }
    var supabaseKey by remember(currentConfig.supabaseAnonKey) { mutableStateOf(currentConfig.supabaseAnonKey) }
    var showServerFields by remember(currentConfig.isConfigured) { mutableStateOf(!currentConfig.isConfigured) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = TrailPalette.StoneElevated,
        contentColor = TrailPalette.InkPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 26.dp)
                .imePadding()
        ) {
            Text(
                text = "Your Name",
                style = MaterialTheme.typography.headlineSmall,
                color = TrailPalette.InkPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Shown to friends on your room leaderboards.",
                style = MaterialTheme.typography.bodyMedium,
                color = TrailPalette.InkSecondary
            )
            Spacer(modifier = Modifier.height(14.dp))
            OutlinedTextField(
                value = athleteName,
                onValueChange = { athleteName = it },
                label = { Text("Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (showServerFields) {
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = supabaseUrl,
                    onValueChange = { supabaseUrl = it },
                    label = { Text("Sync URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = supabaseKey,
                    onValueChange = { supabaseKey = it },
                    label = { Text("Sync Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Custom server settings",
                    style = MaterialTheme.typography.labelMedium,
                    color = TrailPalette.InkSecondary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showServerFields = true }
                        .padding(vertical = 6.dp)
                )
            }
            Spacer(modifier = Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                ) {
                    Text("Cancel", style = MaterialTheme.typography.labelLarge, color = TrailPalette.InkSecondary)
                }
                Button(
                    onClick = { onSave(supabaseUrl, supabaseKey, athleteName) },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TrailPalette.InkPrimary,
                        contentColor = TrailPalette.PuttyGround
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                ) {
                    Text("Save", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
