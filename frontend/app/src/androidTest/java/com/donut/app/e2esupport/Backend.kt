package com.donut.app.e2esupport

import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.platform.app.InstrumentationRegistry
import com.donut.app.BuildConfig
import com.donut.app.core.auth.UserStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.fail
import java.util.concurrent.TimeUnit

/**
 * The real backend at API_BASE_URL, called directly by the end-to-end tests: to act as the second player, who has no
 * phone of their own, and to check what the app did, without mocks.
 *
 * The second player (the partner) is a test user made on the host by `backend/tests/e2e/partner.ts`. Its access token
 * reaches the test as the instrumentation argument `partnerToken`; `scripts/run-frontend-e2e-tests.sh` (or `.ps1` on
 * Windows) creates the partner, passes the token and deletes the partner afterwards.
 */
object Backend {
    const val PARTNER_TOKEN_ARG = "partnerToken"
    private const val TOKEN_TIMEOUT_MS = 15_000L
    private const val POLL_MS = 500L

    internal val baseUrl: HttpUrl by lazy {
        BuildConfig.API_BASE_URL.let { if (it.endsWith("/")) it else "$it/" }.toHttpUrl()
    }

    internal val client: OkHttpClient by lazy {
        OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).build()
    }

    /**
     * @return the second player, signed in with the token given as the `partnerToken` instrumentation argument
     */
    fun partner(): BackendUser {
        val token = InstrumentationRegistry.getArguments().getString(PARTNER_TOKEN_ARG)
        if (token.isNullOrBlank()) {
            fail(
                "No second player: run ./scripts/run-frontend-e2e-tests.sh (.ps1 on Windows), or create one with " +
                    "`npx tsx tests/e2e/partner.ts create` in backend/ and pass its token with " +
                    "-Pandroid.testInstrumentationRunnerArguments.$PARTNER_TOKEN_ARG=<token>"
            )
        }
        val partner = BackendUser(token!!)
        if (partner.call("GET", "user/me").status != 200) {
            fail("The second player's token was refused: it lasts an hour, create a new partner")
        }
        return partner
    }

    /**
     * The account the app is signed in with, using the app's own saved access token. Call it once the app shows its
     * signed-in screens: the app refreshes an expired token on its first request, so this waits for a token the
     * backend accepts rather than refreshing it itself, which would sign the app out.
     */
    fun deviceUser(composeRule: ComposeTestRule): BackendUser {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var accepted: BackendUser? = null
        composeRule.waitUntil(TOKEN_TIMEOUT_MS) {
            val token = UserStore(context).load()?.accessToken
            val user = token?.let(::BackendUser)
            if (user != null && user.call("GET", "user/me").status == 200) {
                accepted = user
                true
            } else {
                Thread.sleep(POLL_MS)
                false
            }
        }
        return accepted!!
    }
}

/** A response from the backend: its HTTP status and its body, as text */
class ApiResponse(val status: Int, val body: String) {
    fun json(): JSONObject = JSONObject(body)

    /** Fails the test unless the status is [expected] */
    fun expect(expected: Int): ApiResponse {
        if (status != expected) {
            fail("Expected HTTP $expected from the backend, got $status: $body")
        }
        return this
    }
}

/**
 * One user of the backend, calling the routes the app calls, with their access token.
 */
class BackendUser internal constructor(private val accessToken: String) {
    private val profile: JSONObject by lazy { call("GET", "user/me").expect(200).json().getJSONObject("user") }

    val id: String get() = profile.getString("id")

    /** The real name the app shows for this user */
    val name: String get() = profile.getString("name")

    val rating: Double get() = profile.getDouble("rating")

    // Matchmaking

    /** @return the user's queue entry (format, latitude, longitude), or null if they are not in the queue */
    fun queueEntry(): JSONObject? {
        val response = call("GET", "matchmaking")
        return if (response.status == 404) null else response.expect(200).json().getJSONObject("request")
    }

    fun joinQueue(format: String, latitude: Double, longitude: Double) {
        val body = JSONObject().put("format", format).put("latitude", latitude).put("longitude", longitude)
        call("POST", "matchmaking", body).expect(201)
    }

    /** Leaving when not in the queue is not an error */
    fun leaveQueue() {
        call("DELETE", "matchmaking").expect(204)
    }

    // Games

    /** @return the user's upcoming and in-progress games, as GET /games/me returns them */
    fun myGames(): List<JSONObject> =
        call("GET", "games/me").expect(200).json().getJSONArray("games").objects()

    /** @return the user's matched game that is waiting for answers or booked, or null if they have none */
    fun activeMatch(): JSONObject? =
        myGames().firstOrNull { it.getString("gameSource") == "MATCHED" && it.getString("status") in ACTIVE_STATUSES }

    fun game(gameId: String): JSONObject =
        call("GET", "games?gameId=$gameId").expect(200).json().getJSONObject("game")

    fun acceptMatch(gameId: String) {
        call("POST", "games/accept", JSONObject().put("gameId", gameId)).expect(204)
    }

    fun cancelGame(gameId: String) {
        call("DELETE", "games?gameId=$gameId").expect(204)
    }

    // Friends

    /** @return the ids of the user's friends */
    fun friendIds(): List<String> =
        call("GET", "friends").expect(200).json().getJSONArray("friends").objects().map { it.getString("id") }

    /** @return the ids of the users whose friend requests this user has not answered */
    fun incomingRequestIds(): List<String> =
        call("GET", "friends/requests").expect(200).json().getJSONArray("incoming").objects()
            .map { it.getString("id") }

    fun sendFriendRequest(userId: String) {
        call("POST", "friends/requests", JSONObject().put("userId", userId)).expect(201)
    }

    fun acceptFriendRequest(userId: String) {
        call("POST", "friends/requests/accept", JSONObject().put("userId", userId)).expect(204)
    }

    /** @return the ids of the users this user sent friend requests to that are not answered yet */
    fun outgoingRequestIds(): List<String> =
        call("GET", "friends/requests").expect(200).json().getJSONArray("outgoing").objects()
            .map { it.getString("id") }

    /**
     * Removes a friend, or withdraws or declines a request, in either direction
     * @return 204 if there was one, 404 if not
     */
    fun removeFriend(userId: String): Int = call("DELETE", "friends?userId=$userId").status

    internal fun call(method: String, path: String, body: JSONObject? = null): ApiResponse {
        val requestBody = body?.toString()?.toRequestBody(JSON)
        val request = Request.Builder()
            .url(Backend.baseUrl.resolve(path) ?: error("Bad path $path"))
            .header("Authorization", "Bearer $accessToken")
            .method(method, requestBody)
            .build()
        Backend.client.newCall(request).execute().use { response ->
            return ApiResponse(response.code, response.body?.string().orEmpty())
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        val ACTIVE_STATUSES = setOf("OPEN", "BOOKED")
    }
}

internal fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
