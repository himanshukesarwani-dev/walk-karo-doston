package com.traillog.steps.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class RpcException(val statusCode: Int, message: String) : IllegalStateException(message)

class SupabaseSyncClient {

    suspend fun syncDailyTotals(
        config: CloudConfig,
        entries: List<DailyStepEntry>,
        walks: List<WalkSession>,
        liveWalk: LiveWalkSnapshot? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Supabase URL and anon key are required." }
            val walksByDate = walks.groupBy { it.date }
            val todayKey = LocalDate.now().toString()
            val payloadEntries = JSONArray()
            for (entry in entries.take(30)) {
                val dayWalks = walksByDate[entry.date].orEmpty()
                val mappedMeters = if (entry.date == todayKey) {
                    StepMetricsCalculator.computeMappedMetersToday(dayWalks, liveWalk)
                } else {
                    dayWalks.sumOf { it.distanceMeters }
                }
                payloadEntries.put(
                    JSONObject().apply {
                        put("date", entry.date)
                        put("steps", entry.steps)
                        put("mapped_meters", mappedMeters)
                    }
                )
            }
            val body = JSONObject().apply {
                put("p_device_id", config.deviceId)
                put("p_display_name", config.athleteName)
                put("p_entries", payloadEntries)
            }
            callRpc(config, "upsert_athlete_and_steps", body)

            val today = LocalDate.now()
            val start = today.minusDays(13).toString()
            val end = today.toString()
            val routesToSync = collectRoutesForWindow(
                deviceId = config.deviceId,
                displayName = config.athleteName,
                walks = walks,
                liveWalk = liveWalk,
                startDate = start,
                endDate = end
            )
            syncWalkRoutesInternal(config, routesToSync, start, end)
            Unit
        }
    }

    suspend fun syncTodayRealtime(
        config: CloudConfig,
        todayDate: String,
        todaySteps: Int,
        todayMappedMeters: Double,
        todayWalks: List<WalkSession> = emptyList(),
        liveWalk: LiveWalkSnapshot? = null,
        syncRoutes: Boolean = false
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Supabase not configured." }
            val payloadEntries = JSONArray().apply {
                put(
                    JSONObject().apply {
                        put("date", todayDate)
                        put("steps", todaySteps)
                        put("mapped_meters", todayMappedMeters)
                    }
                )
            }
            val body = JSONObject().apply {
                put("p_device_id", config.deviceId)
                put("p_display_name", config.athleteName)
                put("p_entries", payloadEntries)
            }
            callRpc(config, "upsert_athlete_and_steps", body)

            if (syncRoutes) {
                val routesToSync = collectRoutesForWindow(
                    deviceId = config.deviceId,
                    displayName = config.athleteName,
                    walks = todayWalks,
                    liveWalk = liveWalk,
                    startDate = todayDate,
                    endDate = todayDate
                )
                syncWalkRoutesInternal(config, routesToSync, todayDate, todayDate)
            }
            Unit
        }
    }

    private fun syncWalkRoutesInternal(
        config: CloudConfig,
        routes: List<MemberRoute>,
        startDate: String,
        endDate: String
    ) {
        val payloadRoutes = JSONArray()
        for (route in routes) {
            if (route.points.size < 2) continue
            val sampled = downsampleRoutePoints(route.points, MAX_SYNC_POINTS_PER_WALK)
            val ptsArr = JSONArray()
            for (pt in sampled) {
                ptsArr.put(
                    JSONObject().apply {
                        put("lat", pt.lat)
                        put("lng", pt.lng)
                        put("ts", pt.timestampMs)
                    }
                )
            }
            payloadRoutes.put(
                JSONObject().apply {
                    put("client_walk_id", route.remoteId)
                    put("date", route.date)
                    put("title", route.title)
                    put("start_time_ms", route.startTimeMs)
                    put("end_time_ms", route.endTimeMs)
                    put("steps", route.steps)
                    put("distance_meters", route.distanceMeters)
                    put("points_json", ptsArr)
                    put("is_live", route.isLive)
                }
            )
        }
        val body = JSONObject().apply {
            put("p_device_id", config.deviceId)
            put("p_display_name", config.athleteName)
            put("p_sync_start_date", startDate)
            put("p_sync_end_date", endDate)
            put("p_routes", payloadRoutes)
        }
        try {
            callRpc(config, "upsert_athlete_walk_routes", body)
        } catch (err: RpcException) {
            if (!isMissingFunctionError(err)) throw err
        }
    }

    suspend fun createGroup(
        config: CloudConfig,
        groupName: String,
        inviteCode: String
    ): Result<SocialGroup> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Configure Supabase first." }
            val body = JSONObject().apply {
                put("p_name", groupName.trim())
                put("p_invite_code", inviteCode.trim().uppercase())
                put("p_device_id", config.deviceId)
                put("p_display_name", config.athleteName)
            }
            val arr = JSONArray(callRpc(config, "create_group_with_owner", body))
            val obj = arr.getJSONObject(0)
            SocialGroup(
                id = obj.getString("id"),
                name = obj.getString("name"),
                inviteCode = obj.getString("invite_code"),
                memberCount = obj.optInt("member_count", 1)
            )
        }
    }

    suspend fun joinGroupByCode(
        config: CloudConfig,
        rawCodeOrLink: String
    ): Result<SocialGroup> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Configure Supabase first." }
            val code = extractInviteCode(rawCodeOrLink)
            require(code.isNotBlank()) { "Enter a valid invite code or link." }
            val body = JSONObject().apply {
                put("p_invite_code", code)
                put("p_device_id", config.deviceId)
                put("p_display_name", config.athleteName)
            }
            val arr = JSONArray(callRpc(config, "join_group_by_code", body))
            val obj = arr.getJSONObject(0)
            SocialGroup(
                id = obj.getString("id"),
                name = obj.getString("name"),
                inviteCode = obj.getString("invite_code"),
                memberCount = obj.optInt("member_count", 1)
            )
        }
    }

    suspend fun deleteOrLeaveGroup(
        config: CloudConfig,
        groupId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Configure Supabase first." }
            val body = JSONObject().apply {
                put("p_group_id", groupId)
                put("p_device_id", config.deviceId)
            }
            try {
                callRpc(config, "delete_or_leave_group", body)
            } catch (err: RpcException) {
                if (isMissingFunctionError(err)) {
                    error("Update Supabase SQL schema (delete_or_leave_group) first.")
                }
                throw err
            }
            Unit
        }
    }

    suspend fun fetchMyGroups(config: CloudConfig): Result<List<SocialGroup>> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(config.isConfigured) { "Configure Supabase first." }
                val body = JSONObject().apply {
                    put("p_device_id", config.deviceId)
                }
                val arr = JSONArray(callRpc(config, "get_my_groups", body))
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        add(
                            SocialGroup(
                                id = obj.getString("id"),
                                name = obj.getString("name"),
                                inviteCode = obj.getString("invite_code"),
                                memberCount = obj.optInt("member_count", 1)
                            )
                        )
                    }
                }
            }
        }

    suspend fun fetchLeaderboard(
        config: CloudConfig,
        groupId: String,
        startDate: String,
        endDate: String
    ): Result<List<LeaderboardEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Configure Supabase first." }
            val body = JSONObject().apply {
                put("p_group_id", groupId)
                put("p_start_date", startDate)
                put("p_end_date", endDate)
            }
            val arr = try {
                JSONArray(callRpc(config, "get_group_leaderboard_with_routes", body))
            } catch (err: RpcException) {
                if (isMissingFunctionError(err)) {
                    JSONArray(callRpc(config, "get_group_leaderboard", body))
                } else {
                    throw err
                }
            }
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val devId = obj.getString("device_id")
                    add(
                        LeaderboardEntry(
                            deviceId = devId,
                            displayName = obj.getString("display_name"),
                            totalSteps = obj.optInt("total_steps", 0),
                            totalMeters = obj.optDouble("total_meters", 0.0),
                            activeDays = obj.optInt("active_days", 0),
                            routeCount = obj.optInt("route_count", 0),
                            isLiveWalking = obj.optBoolean("is_live", false),
                            previewPoints = parsePointsArray(obj.optJSONArray("preview_points")),
                            isMe = devId == config.deviceId
                        )
                    )
                }
            }
        }
    }

    suspend fun fetchMemberRoutes(
        config: CloudConfig,
        groupId: String,
        targetDeviceId: String,
        startDate: String,
        endDate: String
    ): Result<List<MemberRoute>> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Configure Supabase first." }
            val body = JSONObject().apply {
                put("p_group_id", groupId)
                put("p_requester_device_id", config.deviceId)
                put("p_target_device_id", targetDeviceId)
                put("p_start_date", startDate)
                put("p_end_date", endDate)
            }
            val arr = JSONArray(callRpc(config, "get_member_routes", body))
            parseMemberRoutesArray(arr)
        }
    }

    suspend fun fetchGroupRoutes(
        config: CloudConfig,
        groupId: String,
        startDate: String,
        endDate: String
    ): Result<List<MemberRoute>> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Configure Supabase first." }
            val body = JSONObject().apply {
                put("p_group_id", groupId)
                put("p_requester_device_id", config.deviceId)
                put("p_start_date", startDate)
                put("p_end_date", endDate)
            }
            val arr = JSONArray(callRpc(config, "get_group_routes", body))
            parseMemberRoutesArray(arr)
        }
    }

    private fun parseMemberRoutesArray(arr: JSONArray): List<MemberRoute> = buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val points = parsePointsArray(obj.optJSONArray("points_json"))
            if (points.size < 2) continue
            add(
                MemberRoute(
                    remoteId = obj.optLong("client_walk_id", (i + 1).toLong()),
                    deviceId = obj.optString("device_id"),
                    displayName = obj.optString("display_name"),
                    date = obj.optString("date"),
                    title = obj.optString("title", "Walk"),
                    startTimeMs = obj.optLong("start_time_ms", 0L),
                    endTimeMs = obj.optLong("end_time_ms", 0L),
                    steps = obj.optInt("steps", 0),
                    distanceMeters = obj.optDouble("distance_meters", 0.0),
                    points = points,
                    isLive = obj.optBoolean("is_live", false)
                )
            )
        }
    }

    private fun parsePointsArray(arr: JSONArray?): List<RoutePoint> {
        if (arr == null || arr.length() == 0) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val lat = p.optDouble("lat", Double.NaN)
                val lng = p.optDouble("lng", Double.NaN)
                if (lat.isNaN() || lng.isNaN()) continue
                add(
                    RoutePoint(
                        lat = lat,
                        lng = lng,
                        timestampMs = p.optLong("ts", p.optLong("timestampMs", 0L))
                    )
                )
            }
        }
    }

    private fun isMissingFunctionError(err: RpcException): Boolean {
        if (err.statusCode == 404) return true
        val msg = err.message.orEmpty().lowercase(Locale.US)
        return msg.contains("could not find") || msg.contains("pgrst202") || msg.contains("does not exist")
    }

    private fun callRpc(config: CloudConfig, fnName: String, body: JSONObject): String {
        val baseUrl = config.supabaseUrl.trimEnd('/')
        val url = URL("$baseUrl/rest/v1/rpc/$fnName")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("apikey", config.supabaseAnonKey.trim())
            setRequestProperty("Authorization", "Bearer ${config.supabaseAnonKey.trim()}")
        }
        conn.outputStream.use { out ->
            out.write(body.toString().toByteArray(Charsets.UTF_8))
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
        conn.disconnect()
        if (code !in 200..299) {
            val message = runCatching { JSONObject(text).optString("message") }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: "HTTP $code"
            throw RpcException(code, message)
        }
        return text.ifBlank { "[]" }
    }

    companion object {
        private const val INVITE_WEB_BASE =
            "https://himanshukesarwani-dev.github.io/walk-karo-doston/join/"
        internal const val MAX_SYNC_POINTS_PER_WALK = 160

        fun collectRoutesForWindow(
            deviceId: String,
            displayName: String,
            walks: List<WalkSession>,
            liveWalk: LiveWalkSnapshot?,
            startDate: String,
            endDate: String,
            today: String = LocalDate.now().toString()
        ): List<MemberRoute> {
            val resumingId = if (liveWalk?.isRecording == true) liveWalk.resumingWalkId else 0L
            val result = mutableListOf<MemberRoute>()

            for (walk in walks) {
                if (walk.date < startDate || walk.date > endDate) continue
                if (walk.points.size < 2) continue
                if (resumingId > 0L && walk.id == resumingId) continue
                result.add(
                    MemberRoute(
                        remoteId = walk.id,
                        deviceId = deviceId,
                        displayName = displayName,
                        date = walk.date,
                        title = walk.title,
                        startTimeMs = walk.startTimeMs,
                        endTimeMs = walk.endTimeMs,
                        steps = walk.steps,
                        distanceMeters = walk.distanceMeters,
                        points = walk.points,
                        breaks = walk.effectiveBreaks,
                        isLive = false
                    )
                )
            }

            if (liveWalk != null &&
                liveWalk.isRecording &&
                liveWalk.points.size >= 2 &&
                today >= startDate &&
                today <= endDate
            ) {
                val endMs = liveWalk.points.lastOrNull()?.timestampMs
                    ?.coerceAtLeast(liveWalk.startTimeMs)
                    ?: System.currentTimeMillis().coerceAtLeast(liveWalk.startTimeMs)
                val liveId = if (liveWalk.resumingWalkId > 0L) liveWalk.resumingWalkId else -1L
                val existingTitle = if (liveWalk.resumingWalkId > 0L) {
                    walks.firstOrNull { it.id == liveWalk.resumingWalkId }?.title
                } else {
                    null
                }
                result.add(
                    0,
                    MemberRoute(
                        remoteId = liveId,
                        deviceId = deviceId,
                        displayName = displayName,
                        date = today,
                        title = existingTitle ?: inferLiveWalkTitle(liveWalk.startTimeMs),
                        startTimeMs = liveWalk.startTimeMs,
                        endTimeMs = endMs,
                        steps = liveWalk.steps,
                        distanceMeters = liveWalk.distanceMeters,
                        points = liveWalk.points,
                        breaks = liveWalk.breaks,
                        isLive = true
                    )
                )
            }
            return result
        }

        internal fun downsampleRoutePoints(points: List<RoutePoint>, maxPoints: Int): List<RoutePoint> {
            if (points.size <= maxPoints || maxPoints < 2) return points
            val step = (points.size - 1).toDouble() / (maxPoints - 1).toDouble()
            return List(maxPoints) { idx ->
                val rawIdx = (idx * step).toInt().coerceIn(0, points.lastIndex)
                points[rawIdx]
            }
        }

        private fun inferLiveWalkTitle(startMs: Long): String {
            val hour = Instant.ofEpochMilli(startMs).atZone(ZoneId.systemDefault()).hour
            return when {
                hour < 12 -> "Morning Walk"
                hour < 17 -> "Afternoon Walk"
                else -> "Evening Walk"
            }
        }

        fun extractInviteCode(raw: String): String {
            val trimmed = raw.trim()
            val queryMatch = Regex("(?i)(?:^|[?&\\s])code=([A-Za-z0-9-]+)").find(trimmed)
            if (queryMatch != null) {
                return queryMatch.groupValues[1].trim().uppercase()
            }
            if (trimmed.contains("/join/", ignoreCase = true)) {
                val afterJoin = trimmed.substring(trimmed.indexOf("/join/", ignoreCase = true) + 6)
                val cleaned = afterJoin
                    .substringBefore("?")
                    .substringBefore("#")
                    .trim('/')
                    .lineSequence()
                    .firstOrNull()
                    .orEmpty()
                    .trim()
                if (cleaned.isNotEmpty()) return cleaned.uppercase()
            }
            if (trimmed.contains("#")) {
                val frag = trimmed.substringAfterLast("#").substringBefore("?").trim('/').trim()
                if (frag.isNotEmpty()) return frag.uppercase().filter { it.isLetterOrDigit() || it == '-' }
            }
            return trimmed.uppercase().filter { it.isLetterOrDigit() || it == '-' }
        }

        fun buildShareText(group: SocialGroup): String {
            val webLink = buildQrPayload(group)
            val appLink = "traillog://join/${group.inviteCode}"
            return "Join my Walk Karo Doston room \"${group.name}\" and compete on the live leaderboard!\n\n" +
                "Room Code: ${group.inviteCode}\n" +
                "Download & Join: $webLink\n" +
                "Already have Walk Karo Doston? $appLink"
        }

        fun buildQrPayload(group: SocialGroup): String =
            "$INVITE_WEB_BASE?code=${group.inviteCode}"

        fun generateInviteCode(): String {
            val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            return (1..6).map { chars.random() }.joinToString("")
        }
    }
}
