package com.donut.app.e2e

import android.Manifest
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.donut.app.MainActivity
import com.donut.app.e2esupport.AppDriver
import com.donut.app.e2esupport.AppDriver.Companion.button
import com.donut.app.e2esupport.Backend
import com.donut.app.e2esupport.BackendUser
import com.donut.app.e2esupport.GrantRuntimePermissions
import com.donut.app.e2esupport.nearbyPlayerCount
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * End-to-end test of Use Case 1, Initiate live match (instant matching), with Use Case 7 (view nearby players), Use
 * Case 8 (accept a match), Use Case 9 (decline a match) and failure scenario 4b (leave the queue first). It runs the
 * whole app against the real backend at API_BASE_URL and its real matchmaking job, with no mocks.
 *
 * Matching needs two players, and the device has one, so a second player (the partner) joins the queue through the
 * backend's API at the same spot as the device user. See [Backend] for how the partner is made.
 *
 * Before running it:
 * - start the backend and its database (`docker compose up -d` in the repository root)
 * - add a Google account to the device (Settings → Passwords & accounts); the test signs in with it
 * - give the emulator a location (Extended controls → Location); the test searches from the current location
 * - run it with ./scripts/run-frontend-e2e-tests.sh (.ps1 on Windows), which creates the partner and passes its token
 *
 * The signed-in account must not already have a match waiting for answers or booked with another player. Every test
 * cancels the match it makes and leaves the queue, so it leaves no match or queue entry behind when it passes.
 */
@RunWith(AndroidJUnit4::class)
class InstantMatchE2ETest {
    @get:Rule(order = 0)
    val permissions = GrantRuntimePermissions(*appPermissions())

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app = AppDriver(composeRule)
    private lateinit var me: BackendUser
    private lateinit var partner: BackendUser

    @Before
    fun setUp() {
        app.signIn()
        me = Backend.deviceUser(composeRule)
        partner = Backend.partner()

        // Neither player is searching or matched, e.g. after an earlier run that failed half way
        partner.leaveQueue()
        partner.activeMatch()?.let { partner.cancelGame(it.getString("id")) }
        me.leaveQueue()
        me.activeMatch()?.let {
            fail("The signed-in account already has a match (game ${it.getString("id")}): cancel it in the app first")
        }
        assertTrue(
            "The partner's rating (${partner.rating}) must be within $SINGLES_RATING_SPREAD of the signed-in " +
                "account's (${me.rating}) to be matched: create the partner again, without a rating",
            abs(partner.rating - me.rating) <= SINGLES_RATING_SPREAD,
        )
    }

    @After
    fun tearDown() {
        // Runs after a failure too, so a failed run doesn't leave either player in the queue or matched
        if (::partner.isInitialized) {
            runCatching { partner.leaveQueue() }
            runCatching { partner.activeMatch()?.let { partner.cancelGame(it.getString("id")) } }
        }
        if (::me.isInitialized) {
            runCatching { me.leaveQueue() }
        }
    }

    @Test
    fun findMatch_acceptIt_thenCancelTheBookedGame() {
        val spot = startSinglesSearchFromCurrentLocationAndGetQueueSpot()

        // The partner joins the queue at the same spot, and the next matchmaking run (every 10 s) matches the two
        partner.joinQueue("SINGLES", spot.latitude, spot.longitude)
        val match = waitForMatchSheetShowingBackendMatch()
        val gameId = match.getString("id")

        // Use Case 8: the user accepts. The match waits for the partner
        composeRule.onNode(button("Accept")).performClick()
        app.waitForText("Waiting for ${partner.name} to accept.")
        assertFalse("The user's answer was not saved", playerIn(me.game(gameId), me.id).isNull("acceptedAt"))

        // The partner accepts too: the game is booked, and the open sheet shows it without a refresh
        partner.acceptMatch(gameId)
        app.waitForText("Everyone accepted. See you on court.")
        app.waitForText("GAME ON") // The sheet's title is shown in capitals
        assertEquals("BOOKED", me.game(gameId).getString("status"))

        // A booked game is cancelled from its own screen
        composeRule.onNode(button("Go to game")).performClick()
        cancelOpenGame()
        waitForGameStatus(gameId, "CANCELLED")
        assertNull("The match is still active for the partner", partner.activeMatch())
    }

    // Use Case 9: the user declines the match, and it is cancelled for both players
    @Test
    fun findMatch_thenDeclineIt_cancelsItForBothPlayers() {
        val spot = startSinglesSearchFromCurrentLocationAndGetQueueSpot()
        partner.joinQueue("SINGLES", spot.latitude, spot.longitude)
        val gameId = waitForMatchSheetShowingBackendMatch().getString("id")

        composeRule.onNode(button("Decline")).performClick()

        app.waitForGone(button("Decline"))
        waitForGameStatus(gameId, "CANCELLED")
        assertNull("The match is still active for the partner", partner.activeMatch())
        // Back on the Play tab, ready to search again, and no longer in the queue
        app.waitFor(button("Find a match"))
        assertNull("Still in the queue after the match", me.queueEntry())
    }

    // Failure scenario 4b: the user leaves the queue before a match is found, so no game is proposed
    @Test
    fun leaveQueue_beforeAMatch_isNotMatched() {
        val spot = startSinglesSearchFromCurrentLocationAndGetQueueSpot()

        composeRule.onNode(button("Leave queue")).performClick()
        app.waitFor(button("Find a match"))
        assertNull("Still in the queue after leaving it", me.queueEntry())

        // A compatible player joins at the same spot, and a matchmaking run goes by without a match
        partner.joinQueue("SINGLES", spot.latitude, spot.longitude)
        Thread.sleep(MATCHMAKING_INTERVAL_MS + MATCHMAKING_SLACK_MS)

        assertNotNull("The partner was taken out of the queue", partner.queueEntry())
        assertNull("A match was made after the user left the queue", partner.activeMatch())
        assertNull("A match was made after the user left the queue", me.activeMatch())
        assertEquals("The match sheet opened", 0, app.count(button("Decline")))
    }

    // Use Case 7: another player starts searching about 500 m away, and the queue card counts them, then stops
    // counting them once they leave. They search for doubles, which a singles search is never matched with
    @Test
    fun viewNearbyPlayers_whileSearching() {
        val spot = startSinglesSearchFromCurrentLocationAndGetQueueSpot()
        val before = me.nearbyPlayerCount()
        app.waitForText(nearbyText(before), MATCH_TIMEOUT_MS)

        partner.joinQueue("DOUBLES", spot.latitude + NEARBY_OFFSET_DEGREES, spot.longitude)
        app.waitForText(nearbyText(before + 1))
        assertEquals(before + 1, me.nearbyPlayerCount())

        partner.leaveQueue()
        app.waitForText(nearbyText(before))
        assertNull("The partner was matched", partner.activeMatch())
    }

    private fun startSinglesSearchFromCurrentLocationAndGetQueueSpot(): Spot {
        // Steps 1-3 of Use Case 1: opens the Play tab, picks the current location and Singles, and taps Find a match.
        // Returns where the backend has the user searching from, the spot the partner joins at
        app.openTab("Play")
        app.waitFor(button("Find a match"))

        composeRule.onNode(button("Use my current location")).performClick()
        composeRule.waitUntil(LOCATION_TIMEOUT_MS) {
            app.countText("Using my current location") > 0 || app.countText(LOCATION_FAILED, substring = true) > 0
        }
        if (app.countText(LOCATION_FAILED, substring = true) > 0) {
            fail("The device has no location: set one in the emulator's Extended controls → Location")
        }

        composeRule.onNode(button("Singles")).performClick()
        composeRule.onNode(button("Find a match")).performClick()

        // Searching: the queue card replaces the button, and the backend has the user in the queue
        app.waitForText("Finding a match near you")
        app.waitFor(button("Leave queue"))
        val entry = me.queueEntry()
        assertNotNull("The app shows a search, but the user is not in the queue", entry)
        assertEquals("SINGLES", entry!!.getString("format"))
        return Spot(entry.getDouble("latitude"), entry.getDouble("longitude"))
    }

    private fun waitForMatchSheetShowingBackendMatch(): JSONObject {
        // Steps 4-7 of Use Case 1: waits for the matchmaking job to match the user with the partner, checks the sheet
        // shows the game the backend made (the format, the court and the opponent), and returns that game.
        // The sheet is a bottom sheet over whichever tab is open
        app.waitFor(button("Accept"), MATCH_TIMEOUT_MS)

        val match = me.activeMatch()
        assertNotNull("The app shows a match, but the backend has none", match)
        assertEquals("OPEN", match!!.getString("status"))
        assertEquals("SINGLES", match.getString("format"))
        val playerIds = players(match).map { it.getString("id") }.toSet()
        assertEquals(setOf(me.id, partner.id), playerIds)
        assertEquals(match.getString("id"), partner.activeMatch()?.getString("id"))
        // Both players were taken out of the queue
        assertNull(me.queueEntry())
        assertNull(partner.queueEntry())

        app.waitForText("Singles · ", substring = true)
        composeRule.onAllNodesWithText(match.getJSONObject("court").getString("name"), useUnmergedTree = true)
            .onFirst().assertIsDisplayed()
        composeRule.onAllNodesWithText(partner.name, substring = true, useUnmergedTree = true)
            .onFirst().assertIsDisplayed()
        composeRule.onNode(button("Decline")).assertIsDisplayed()
        return match
    }

    // On the game's screen: Cancel game, then confirm it in the dialog
    private fun cancelOpenGame() {
        app.waitFor(button("Cancel game"))
        composeRule.onNode(button("Cancel game")).performScrollTo().performClick()
        app.waitForText("Cancel this game?")
        composeRule.onNode(hasText("Cancel game") and hasAnyAncestor(isDialog())).performClick()
        app.waitForTextGone("Cancel this game?")
    }

    private fun waitForGameStatus(gameId: String, status: String) {
        composeRule.waitUntil(AppDriver.TIMEOUT_MS) { partner.game(gameId).getString("status") == status }
    }

    private fun players(game: JSONObject): List<JSONObject> {
        val players = game.getJSONArray("players")
        return List(players.length()) { players.getJSONObject(it) }
    }

    private fun playerIn(game: JSONObject, userId: String): JSONObject =
        players(game).first { it.getString("id") == userId }

    private data class Spot(val latitude: Double, val longitude: Double)

    private companion object {
        // Matchmaking runs every 10 s; a match can take two runs if the partner joins just after one starts
        const val MATCHMAKING_INTERVAL_MS = 10_000L
        const val MATCHMAKING_SLACK_MS = 3_000L
        const val MATCH_TIMEOUT_MS = 2 * MATCHMAKING_INTERVAL_MS + 15_000L
        const val LOCATION_TIMEOUT_MS = 20_000L
        const val SINGLES_RATING_SPREAD = 200.0
        const val LOCATION_FAILED = "Could not get your location"

        // About 550 m north: near enough to be counted (10 km), far enough not to share the user's spot
        const val NEARBY_OFFSET_DEGREES = 0.005

        // The line under the queue card's map, as the app words it for this many other searching players
        fun nearbyText(count: Int): String = when (count) {
            0 -> "No one else is searching nearby yet"
            1 -> "1 other player is searching nearby"
            else -> "$count other players are searching nearby"
        }

        fun appPermissions(): Array<String> = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            // Find a match asks for it on Android 13 and up
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()
    }
}
