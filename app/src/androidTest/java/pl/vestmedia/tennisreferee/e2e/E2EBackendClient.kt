package pl.vestmedia.tennisreferee.e2e

import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import pl.vestmedia.tennisreferee.data.auth.CourtSession
import androidx.test.core.app.ApplicationProvider
import pl.vestmedia.tennisreferee.TennisRefereeApp
import pl.vestmedia.tennisreferee.data.auth.parseSessionExpiry
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Admin/E2E HTTP client for instrumentation tests.
 *
 * Base URL resolution order:
 * 1. instrumentation arg `e2e.baseUrl`
 * 2. env `E2E_BASE_URL` / `e2e.baseUrl`
 * 3. default `http://10.0.2.2:18087` (emulator → host Docker e2e)
 *
 * Admin password:
 * 1. instrumentation arg `e2e.adminPassword`
 * 2. env `E2E_ADMIN_PASSWORD`
 * 3. default `e2e-admin` (docker-compose.e2e.yml)
 */
class E2EBackendClient(
    baseUrl: String = resolveBaseUrl()
) {
    val baseUrl: String = baseUrl.trimEnd('/')

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var adminToken: String? = null

    fun createTournamentFixture(marker: String, publicOverlay: Boolean = false): TournamentFixture {
        ensureAdminToken()
        val today = LocalDate.now()
        try {
            val tournament = postJson(
                "/admin/api/tournaments",
                JSONObject()
                    .put("name", "$marker Android Emulator Open")
                    .put("start_date", today.toString())
                    .put("end_date", today.plusDays(1).toString())
                    .put("active", true)
                    .put("is_simulation", !publicOverlay)
                    .put("is_public", publicOverlay)
                    .put("office_password", "test")
                    .put("city", "E2E")
                    .put("country", "PL")
                    .put("court_count", 8)
            )
            val tournamentId = when {
                tournament.has("id") -> tournament.getInt("id")
                tournament.has("tournament") -> tournament.getJSONObject("tournament").getInt("id")
                else -> error("Tournament create response missing id: $tournament")
            }
            val players = createPlayers(marker, tournamentId)
            val doublesCategoryId = createCategory(tournamentId, "E2E Doubles")
            val mixedCategoryId = createCategory(tournamentId, "E2E Mixed")
            val regularPairA = createTeam(tournamentId, doublesCategoryId, players[0].id, players[1].id)
            val regularPairB = createTeam(tournamentId, doublesCategoryId, players[2].id, players[3].id)
            val mixedPairA = createTeam(tournamentId, mixedCategoryId, players[0].id, players[5].id)
            val mixedPairB = createTeam(tournamentId, mixedCategoryId, players[2].id, players[7].id)
            putJson(
                "/admin/api/tournaments/$tournamentId/bracket/groups",
                JSONObject().put(
                    "groups",
                    JSONArray()
                        .put(JSONObject().put("name", "Group A").put("players", JSONArray(listOf(players[0].id, players[1].id, players[2].id, players[3].id))))
                        .put(JSONObject().put("name", "Group B").put("players", JSONArray(listOf(players[4].id, players[5].id, players[6].id, players[7].id))))
                        .put(
                            JSONObject()
                                .put("name", "E2E Doubles — Grupa A")
                                .put("tournament_category_id", doublesCategoryId)
                                .put("play_format", "round_robin")
                                .put("teams", JSONArray(listOf(regularPairA, regularPairB)))
                        )
                        .put(
                            JSONObject()
                                .put("name", "E2E Mixed — Grupa A")
                                .put("tournament_category_id", mixedCategoryId)
                                .put("play_format", "round_robin")
                                .put("teams", JSONArray(listOf(mixedPairA, mixedPairB)))
                        )
                )
            )
            putJson(
                "/admin/api/tournaments/$tournamentId/bracket/knockout",
                JSONObject().put(
                    "knockout",
                    JSONArray()
                        .put(JSONObject().put("phase", "semifinal").put("position", 1).put("player1_name", players[0].fullName).put("player2_name", players[4].fullName))
                        .put(JSONObject().put("phase", "semifinal").put("position", 2).put("player1_name", players[1].fullName).put("player2_name", players[5].fullName))
                        .put(JSONObject().put("phase", "final").put("position", 1))
                        .put(JSONObject().put("phase", "third_place").put("position", 1))
                )
            )
            return TournamentFixture(marker, tournamentId, players)
        } catch (error: Throwable) {
            cleanup(marker)
            throw error
        }
    }

    fun loadTournamentFixture(marker: String, tournamentId: Int): TournamentFixture {
        ensureAdminToken()
        val playersJson = getJsonArray("/admin/api/tournaments/$tournamentId/players")
        val players = mutableListOf<E2EPlayer>()
        for (index in 0 until playersJson.length()) {
            val row = playersJson.getJSONObject(index)
            players += E2EPlayer(
                id = row.getInt("id"),
                firstName = row.optString("first_name"),
                lastName = row.optString("last_name"),
                gender = row.optString("gender"),
                country = row.optString("country")
            )
        }
        val ordered = players.sortedWith(
            compareBy<E2EPlayer> { playerOrdinal(it.lastName) }.thenBy { it.lastName }.thenBy { it.firstName }
        )
        require(ordered.size >= 8) {
            "Expected at least 8 players for marker=$marker tournamentId=$tournamentId, got ${ordered.size}"
        }
        return TournamentFixture(marker, tournamentId, ordered)
    }

    fun cleanup(marker: String) {
        ensureAdminToken(allowFailure = true)
        postJson("/admin/api/e2e/cleanup", JSONObject().put("marker", marker), allowFailure = true)
    }

    /**
     * Seeds a doubles category, two pairs, one RR slot on [courtId], and publishes it
     * so the umpire suggestion card can apply Debel without dropping scheduleId.
     * Returns the slot's schedule id.
     */
    fun seedDoublesSuggestedMatch(fixture: TournamentFixture, courtId: String): Int {
        ensureAdminToken()
        val today = LocalDate.now().toString()
        val now = java.time.LocalTime.now().withSecond(0).withNano(0).toString().take(5)
        val category = postJson(
            "/admin/api/tournaments/${fixture.tournamentId}/categories",
            JSONObject().put("label", "B1 Double").put("is_doubles", true)
        )
        val categoryId = when {
            category.has("id") -> category.getInt("id")
            category.has("category") -> category.getJSONObject("category").getInt("id")
            else -> error("Category create response missing id: $category")
        }
        val teamA = createTeam(fixture.tournamentId, categoryId, fixture.players[0].id, fixture.players[1].id)
        val teamB = createTeam(fixture.tournamentId, categoryId, fixture.players[2].id, fixture.players[3].id)
        putJson(
            "/admin/api/tournaments/${fixture.tournamentId}/bracket/groups",
            JSONObject().put(
                "groups",
                JSONArray().put(
                    JSONObject()
                        .put("name", "B1 Double — Grupa A")
                        .put("tournament_category_id", categoryId)
                        .put("play_format", "round_robin")
                        .put("teams", JSONArray(listOf(teamA, teamB)))
                )
            )
        )
        val schedulePayload = getJson("/admin/api/tournaments/${fixture.tournamentId}/schedule")
        val entries = schedulePayload.optJSONArray("schedule") ?: JSONArray()
        require(entries.length() >= 1) { "Expected generated doubles schedule, got $schedulePayload" }
        val scheduleId = entries.getJSONObject(0).getInt("id")
        putJson(
            "/admin/api/tournaments/${fixture.tournamentId}/schedule/$scheduleId",
            JSONObject()
                .put("day_date", today)
                .put("scheduled_time", now)
                .put("court_id", courtId)
                .put("status", "planned")
        )
        return scheduleId
    }

    fun scheduleEntry(tournamentId: Int, scheduleId: Int): JSONObject? {
        ensureAdminToken()
        val entries = getJson("/admin/api/tournaments/$tournamentId/schedule").optJSONArray("schedule") ?: return null
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            if (entry.optInt("id") == scheduleId) return entry
        }
        return null
    }

    /** Waits until the schedule slot satisfies [predicate]; the last state is in the failure message. */
    fun waitForScheduleEntry(
        tournamentId: Int,
        scheduleId: Int,
        description: String,
        timeoutMs: Long = 30_000,
        predicate: (JSONObject) -> Boolean
    ): JSONObject {
        var last: JSONObject? = null
        try {
            waitUntil(description, timeoutMs) {
                val entry = ignoringUnreachable { scheduleEntry(tournamentId, scheduleId) }
                last = entry
                entry != null && predicate(entry)
            }
        } catch (error: AssertionError) {
            throw AssertionError("$description last=${last ?: "null"}", error)
        }
        return requireNotNull(last)
    }

    private fun officeAuthFor(tournamentId: Int): Pair<Int, String> {
        val list = postJsonUnauthedOrGet("/api/office/tournaments")
        val tournaments = list.optJSONArray("tournaments") ?: error("Missing office tournaments list: $list")
        var slot = -1
        for (i in 0 until tournaments.length()) {
            val row = tournaments.getJSONObject(i)
            if (row.optInt("id") == tournamentId) {
                slot = row.getInt("slot")
                break
            }
        }
        check(slot > 0) { "No office slot for tournament $tournamentId" }
        val auth = postJsonUnauthed("/api/office/$slot/auth", JSONObject().put("password", "test"))
        val token = auth.optString("token").takeIf { it.isNotBlank() }
            ?: error("Office auth missing token: $auth")
        return slot to token
    }

    private fun postJsonUnauthedOrGet(path: String): JSONObject {
        val text = execute("GET", path, null, allowFailure = false, withAuth = false)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private fun postOfficeJson(slot: Int, officeToken: String, path: String, body: JSONObject): JSONObject {
        val request = Request.Builder()
            .url("$baseUrl/api/office/$slot$path")
            .header("Authorization", "Bearer $officeToken")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw AssertionError("POST /api/office/$slot$path failed: HTTP ${response.code} $text")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    private fun createCategory(tournamentId: Int, label: String): Int {
        val (slot, officeToken) = officeAuthFor(tournamentId)
        val category = postOfficeJson(
            slot,
            officeToken,
            "/categories",
            JSONObject().put("label", label).put("is_doubles", true)
        )
        return when {
            category.has("id") -> category.getInt("id")
            category.has("category") -> category.getJSONObject("category").getInt("id")
            else -> error("Category create response missing id: $category")
        }
    }

    private fun createTeam(tournamentId: Int, categoryId: Int, player1Id: Int, player2Id: Int): Int {
        val (slot, officeToken) = officeAuthFor(tournamentId)
        val response = postOfficeJson(
            slot,
            officeToken,
            "/teams",
            JSONObject()
                .put("category_id", categoryId)
                .put("player1_id", player1Id)
                .put("player2_id", player2Id)
        )
        return when {
            response.has("id") -> response.getInt("id")
            response.has("team") -> response.getJSONObject("team").getInt("id")
            else -> error("Team create response missing id: $response")
        }
    }

    /** Returns court PIN (default tournament courts use 0000). */
    fun fetchCourtPin(courtId: String): String {
        ensureAdminToken()
        val courts = getJsonArray("/admin/api/courts")
        for (index in 0 until courts.length()) {
            val row = courts.getJSONObject(index)
            if (row.optString("kort_id") == courtId || row.optString("id") == courtId) {
                val pin = row.optString("pin").takeIf { it.isNotBlank() } ?: "0000"
                return pin
            }
        }
        return "0000"
    }

    fun setCourtPin(courtId: String, pin: String) {
        ensureAdminToken()
        putJson("/admin/api/courts/$courtId/pin", JSONObject().put("pin", pin))
    }

    fun authorizeCourt(courtId: String, pin: String): CourtSession {
        val response = postJsonUnauthed(
            "/api/courts/$courtId/authorize",
            JSONObject().put("pin", pin)
        )
        if (!response.optBoolean("authorized", false) && !response.optBoolean("ok", false)) {
            error("Court $courtId was not authorized: $response")
        }
        val token = response.optString("token").takeIf { it.isNotBlank() }
            ?: error("Court $courtId authorize response missing token: $response")
        val expiresRaw = sequenceOf("expires_at", "expiresAt", "expiry")
            .map { response.optString(it) }
            .firstOrNull { it.isNotBlank() }
        return CourtSession(
            courtId = response.optString("court_id").ifBlank {
                response.optString("kort_id")
            }.ifBlank { courtId },
            token = token,
            expiresAtMillis = parseSessionExpiry(expiresRaw)
        )
    }

    /** Court-auth grace ended; MatchActivity sync needs a bearer session. */
    fun seedAppCourtSession(courtId: String, pin: String = "4242") {
        setCourtPin(courtId, pin)
        ApplicationProvider.getApplicationContext<TennisRefereeApp>()
            .container.sessionStore
            .save(authorizeCourt(courtId, pin))
    }

    /**
     * True when this server has no final-state reconcile route yet.
     * A missing route is 404; a present route answers 401 without a court session.
     */
    fun reconcileEndpointMissing(): Boolean {
        val request = Request.Builder()
            .url("$baseUrl/api/umpire/matches/reconcile")
            .post("""{"matches":[]}""".toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            return response.code == 404
        }
    }

    fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        client.cache?.close()
    }

    /** Any HTTP answer means the radio is back. A missing route is not a reason to keep waiting. */
    fun isReachable(): Boolean {
        return try {
            val call = client.newCall(Request.Builder().url(baseUrl).get().build())
            call.timeout().timeout(2, TimeUnit.SECONDS)
            call.execute().use { true }
        } catch (_: IOException) {
            false
        }
    }

    fun waitForInProgressMatch(marker: String, player1Name: String, player2Name: String) {
        waitUntil("server in-progress match for $player1Name vs $player2Name", timeoutMs = 30_000) {
            val artifacts = ignoringUnreachable { fetchArtifacts(marker) } ?: return@waitUntil false
            val match = findMatch(artifacts.getJSONArray("matches"), player1Name, player2Name)
            match?.optString("status") == "in_progress"
        }
    }

    fun waitForMatch(
        marker: String,
        timeoutMs: Long = 30_000,
        description: String = "match",
        predicate: (JSONObject) -> Boolean
    ): JSONObject {
        var found: JSONObject? = null
        waitUntil(description, timeoutMs) {
            val artifacts = ignoringUnreachable { fetchArtifacts(marker) } ?: return@waitUntil false
            val matches = artifacts.getJSONArray("matches")
            for (index in 0 until matches.length()) {
                val match = matches.getJSONObject(index)
                if (predicate(match)) {
                    found = match
                    return@waitUntil true
                }
            }
            false
        }
        return requireNotNull(found)
    }

    fun directorControl(matchId: Int, body: JSONObject): JSONObject {
        ensureAdminToken()
        return postJson("/admin/api/matches/$matchId/control", body)
    }

    fun fetchCourtSnapshot(courtId: String): JSONObject? {
        val text = execute("GET", "/api/snapshot", null, allowFailure = false, withAuth = false)
        val courts = (if (text.isBlank()) JSONObject() else JSONObject(text)).optJSONObject("courts")
        return courts?.optJSONObject(courtId)
    }

    fun waitForCourtSnapshot(
        courtId: String,
        timeoutMs: Long = 20_000,
        description: String = "overlay $courtId",
        predicate: (JSONObject) -> Boolean
    ): JSONObject {
        var last: JSONObject? = null
        try {
            waitUntil(description, timeoutMs) {
                last = ignoringUnreachable { fetchCourtSnapshot(courtId) }
                last != null && predicate(last!!)
            }
        } catch (error: AssertionError) {
            throw AssertionError("$description last=${last ?: "null"}", error)
        }
        return requireNotNull(last)
    }

    fun waitForFinishedArtifacts(marker: String, player1Name: String, player2Name: String): FinishedArtifacts {
        var result: FinishedArtifacts? = null
        waitUntil("finished server artifacts for $player1Name vs $player2Name", timeoutMs = 60_000) {
            val artifacts = ignoringUnreachable { fetchArtifacts(marker) } ?: return@waitUntil false
            val match = findMatch(artifacts.getJSONArray("matches"), player1Name, player2Name)
            if (match?.optString("status") != "finished") return@waitUntil false
            val matchId = match.getInt("id")
            val history = findByMatchId(artifacts.getJSONArray("history"), matchId) ?: return@waitUntil false
            val statistics = findByMatchId(artifacts.getJSONArray("statistics"), matchId) ?: return@waitUntil false
            result = FinishedArtifacts(match, history, statistics)
            true
        }
        return requireNotNull(result)
    }

    /** A down radio is "not yet" for a poll. A real HTTP error still fails the call. */
    private inline fun <T> ignoringUnreachable(block: () -> T): T? {
        return try {
            block()
        } catch (_: IOException) {
            null
        }
    }

    private fun ensureAdminToken(allowFailure: Boolean = false) {
        if (!adminToken.isNullOrBlank()) return
        instrumentationArg("e2e.adminToken")?.let { preissued ->
            adminToken = preissued
            return
        }
        val password = resolveAdminPassword()
        try {
            val response = postJsonUnauthed(
                "/admin/api/auth",
                JSONObject().put("password", password)
            )
            adminToken = response.optString("token").takeIf { it.isNotBlank() }
                ?: error("Admin auth missing token")
        } catch (error: Throwable) {
            if (!allowFailure) throw error
        }
    }

    private fun createPlayers(marker: String, tournamentId: Int): List<E2EPlayer> {
        val definitions = listOf(
            Triple("Ana", "F", "PL"),
            Triple("Bartosz", "M", "PL"),
            Triple("Celina", "F", "CZ"),
            Triple("Dominik", "M", "DE"),
            Triple("Elena", "F", "ES"),
            Triple("Filip", "M", "FR"),
            Triple("Gaja", "F", "IT"),
            Triple("Hubert", "M", "GB")
        )
        return definitions.mapIndexed { index, definition ->
            val firstName = definition.first
            val lastName = "$marker-P${index + 1}"
            val response = postJson(
                "/admin/api/tournaments/$tournamentId/players",
                JSONObject()
                    .put("first_name", firstName)
                    .put("last_name", lastName)
                    .put("name", "$firstName $lastName")
                    .put("gender", definition.second)
                    .put("country", definition.third)
                    .put("category", "E2E")
            )
            E2EPlayer(response.getInt("id"), firstName, lastName, definition.second, definition.third)
        }
    }

    private fun fetchArtifacts(marker: String): JSONObject {
        ensureAdminToken()
        return getJson("/admin/api/e2e/artifacts?marker=${URLEncoder.encode(marker, "UTF-8")}")
    }

    private fun findMatch(matches: JSONArray, player1Name: String, player2Name: String): JSONObject? {
        for (index in 0 until matches.length()) {
            val match = matches.getJSONObject(index)
            if (match.optString("player1_name") == player1Name && match.optString("player2_name") == player2Name) {
                return match
            }
        }
        return null
    }

    private fun findByMatchId(items: JSONArray, matchId: Int): JSONObject? {
        for (index in 0 until items.length()) {
            val item = items.getJSONObject(index)
            if (item.optInt("match_id") == matchId) {
                return item
            }
        }
        return null
    }

    private fun getJson(path: String): JSONObject = requestObject("GET", path, null)
    private fun getJsonArray(path: String): JSONArray = requestArray("GET", path)
    private fun postJson(path: String, body: JSONObject, allowFailure: Boolean = false): JSONObject =
        requestObject("POST", path, body, allowFailure)
    private fun putJson(path: String, body: JSONObject): JSONObject = requestObject("PUT", path, body)

    private fun postJsonUnauthed(path: String, body: JSONObject): JSONObject {
        val text = execute("POST", path, body, allowFailure = false, withAuth = false)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private fun requestObject(
        method: String,
        path: String,
        body: JSONObject?,
        allowFailure: Boolean = false
    ): JSONObject {
        val text = execute(method, path, body, allowFailure, withAuth = true)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private fun requestArray(method: String, path: String): JSONArray {
        val text = execute(method, path, null, allowFailure = false, withAuth = true)
        return if (text.isBlank()) JSONArray() else JSONArray(text)
    }

    private fun execute(
        method: String,
        path: String,
        body: JSONObject?,
        allowFailure: Boolean,
        withAuth: Boolean
    ): String {
        val builder = Request.Builder().url("$baseUrl$path")
        if (withAuth) {
            val token = adminToken
            if (!token.isNullOrBlank()) {
                builder.header("Authorization", "Bearer $token")
            }
        }
        val request = builder
            .method(method, if (method == "GET") null else (body ?: JSONObject()).toString().toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!allowFailure && !response.isSuccessful) {
                throw AssertionError("$method $path failed: HTTP ${response.code} $text (baseUrl=$baseUrl)")
            }
            return text
        }
    }

    companion object {
        fun resolveBaseUrl(): String {
            val args = runCatching { InstrumentationRegistry.getArguments() }.getOrNull()
            val fromArg = args?.getString("e2e.baseUrl")?.trim()?.takeIf { it.isNotEmpty() }
            if (fromArg != null) return fromArg.trimEnd('/')

            val fromEnv = sequenceOf("E2E_BASE_URL", "e2e.baseUrl")
                .mapNotNull { key -> System.getenv(key)?.trim()?.takeIf { it.isNotEmpty() } }
                .firstOrNull()
            if (fromEnv != null) return fromEnv.trimEnd('/')

            return "http://10.0.2.2:18087"
        }

        fun resolveAdminPassword(): String {
            val fromArg = instrumentationArg("e2e.adminPassword")
            if (fromArg != null) return fromArg
            val fromEnv = System.getenv("E2E_ADMIN_PASSWORD")?.trim()?.takeIf { it.isNotEmpty() }
            if (fromEnv != null) return fromEnv
            return "e2e-admin"
        }

        fun instrumentationArg(name: String): String? =
            runCatching { InstrumentationRegistry.getArguments().getString(name) }
                .getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

        private fun playerOrdinal(lastName: String): Int {
            val match = Regex("""-P(\d+)$""").find(lastName)
            return match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE
        }
    }
}
