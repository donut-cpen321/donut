package com.donut.app.e2e

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.donut.app.MainActivity
import com.donut.app.core.ui.formatStartTime
import com.donut.app.core.ui.formatStartsAt
import com.donut.app.e2esupport.AppDriver
import com.donut.app.e2esupport.AppDriver.Companion.button
import com.donut.app.e2esupport.Backend
import com.donut.app.e2esupport.BackendUser
import com.donut.app.e2esupport.courts
import com.donut.app.e2esupport.joinGame
import com.donut.app.e2esupport.scheduleGame
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.random.Random

/**
 * End-to-end tests of the Schedule match use cases that need a second player: Use Cases 10 (browse scheduled
 * matches), 12 (join), 13 (leave), 14 (invite a friend), 15 (change the time), 16 (change the court) and 18 (start a
 * scheduled match). Use Cases 11 and 17 (create and cancel) are in [ScheduleGameE2ETest]. They run the whole app
 * against the real backend at API_BASE_URL, with no mocks.
 *
 * The second player (the partner) acts through the backend's API, like [InstantMatchE2ETest]. Its games start
 * tomorrow at an odd minute, so their cards are easy to tell apart from the account's other games.
 *
 * Every test cancels the game it made, and the invite test removes the friendship it made, so a passing run leaves
 * nothing behind. Run them with ./scripts/run-frontend-e2e-tests.sh (.ps1 on Windows), which passes the partner.
 */
@RunWith(AndroidJUnit4::class)
class ScheduledGamePlayersE2ETest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app = AppDriver(composeRule)
    private lateinit var me: BackendUser
    private lateinit var partner: BackendUser
    private var gameId: String? = null

    @Before
    fun setUp() {
        app.signIn()
        me = Backend.deviceUser(composeRule)
        partner = Backend.partner()
        partner.removeFriend(me.id) // Not friends, e.g. after an earlier run that failed half way
    }

    @After
    fun tearDown() {
        // Runs after a failure too
        if (::partner.isInitialized && ::me.isInitialized) {
            gameId?.let { id -> runCatching { partner.cancelGame(id) }.onFailure { runCatching { me.cancelGame(id) } } }
            runCatching { partner.removeFriend(me.id) }
        }
    }

    // Use Cases 10, 12 and 13: the user finds the partner's game in the feed, joins it, then leaves it
    @Test
    fun joinAGameFromTheFeed_thenLeaveIt() {
        val startsAt = tomorrowAt(hour = 11)
        val game = partner.scheduleGame("SINGLES", startsAt, partner.courts().first().getInt("id"))
        gameId = game.getString("id")

        // Use Case 10: the open game is in the feed, under its start time
        app.showGamesList("Feed")
        app.scrollToAndTap(formatStartTime(startsAt))
        app.waitForText(formatStartsAt(startsAt))
        app.waitForText(partner.name, substring = true)

        // Use Case 12: the user takes the free spot on team 2, which books the game
        composeRule.onNode(button("Join team 2")).performScrollTo().performClick()
        app.waitFor(button("Leave game"))
        val joined = me.game(gameId!!)
        assertEquals(2, teamOf(joined, me.id))
        assertEquals("BOOKED", joined.getString("status"))

        // Use Case 13: the user leaves, and the spot opens again
        composeRule.onNode(button("Leave game")).performScrollTo().performClick()
        app.waitForText("Leave this game?")
        app.tapInDialog("Leave")
        app.waitFor(button("Join team 2"))
        val left = partner.game(gameId!!)
        assertFalse("Still a player after leaving", playerIds(left).contains(me.id))
        assertEquals("OPEN", left.getString("status"))
    }

    // Use Cases 15, 16, 14 and 18: the user moves their game, invites the partner, who joins, and starts it
    @Test
    fun changeTimeAndCourt_inviteAFriend_thenStartTheGame() {
        becomeFriends()
        val startsAt = tomorrowAt(hour = 10)
        val firstCourt = me.courts().first()
        gameId = me.scheduleGame("SINGLES", startsAt, firstCourt.getInt("id")).getString("id")

        app.showGamesList("My games")
        app.scrollToAndTap(formatStartTime(startsAt))
        app.waitForText(formatStartsAt(startsAt))

        // Use Case 15: from 10 AM to 2 PM the same day. The picker opens on the game's day and keeps its minutes
        composeRule.onNode(button("Change time")).performScrollTo().performClick()
        composeRule.onNode(button("Next")).performClick()
        app.pickHour(NEW_HOUR)
        app.tapInDialog("OK")
        val movedTo = startsAt.atZone(ZoneId.systemDefault()).withHour(NEW_HOUR).toInstant()
        app.waitForText(formatStartsAt(movedTo))
        assertEquals(movedTo, Instant.parse(me.game(gameId!!).getString("startsAt")))

        // Use Case 16: another court
        val newCourt = pickAnotherCourt()
        assertNotEquals(firstCourt.getString("name"), newCourt)
        assertEquals(newCourt, me.game(gameId!!).getJSONObject("court").getString("name"))

        // Use Case 14: the partner is the newest friend, so first in the list. They have no device, so the app says
        // to tell them yourself
        composeRule.onNode(button("Invite friends")).performScrollTo().performClick()
        app.waitForText(partner.name)
        assertEquals(partner.id, me.friendIds().first())
        composeRule.onAllNodes(button("Invite") and hasAnyAncestor(isDialog())).onFirst().performClick()
        app.waitForText("Invited")
        app.waitForText("They have notifications off, so let them know yourself.")
        app.tapInDialog("Done")

        // The partner joins from the invite. The open game screen shows it live, booked, with "Start now"
        partner.joinGame(gameId!!, team = 2)
        app.waitFor(button("Start now"))

        // Use Case 18: the user starts it, and it can be scored
        composeRule.onNode(button("Start now")).performScrollTo().performClick()
        app.waitForText("Start this game now?")
        app.tapInDialog("Start now")
        app.waitFor(button("Report final score"))
        assertEquals("IN_PROGRESS", partner.game(gameId!!).getString("status"))
    }

    private fun becomeFriends() {
        partner.sendFriendRequest(me.id)
        me.acceptFriendRequest(partner.id)
        assertTrue(partner.id in me.friendIds())
    }

    // Opens the court picker, picks the first court that isn't the game's, and returns its name
    private fun pickAnotherCourt(): String {
        composeRule.onNode(button("Change court")).performScrollTo().performClick()
        val otherCourt = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton) and
            isNotSelected() and hasAnyAncestor(isDialog())
        app.waitFor(otherCourt)
        val name = composeRule.onAllNodes(otherCourt).onFirst().fetchSemanticsNode()
            .config[SemanticsProperties.Text].first().text
        composeRule.onAllNodes(otherCourt).onFirst().performClick()
        val selectCourt = hasText("Select court") and hasClickAction() and isEnabled()
        app.waitFor(selectCourt)
        composeRule.onNode(selectCourt).performClick()
        app.waitForText(name)
        return name
    }

    private fun playerIds(game: JSONObject): List<String> {
        val players = game.getJSONArray("players")
        return List(players.length()) { players.getJSONObject(it).getString("id") }
    }

    private fun teamOf(game: JSONObject, userId: String): Int {
        val players = game.getJSONArray("players")
        val player = List(players.length()) { players.getJSONObject(it) }.first { it.getString("id") == userId }
        return player.getInt("team")
    }

    private companion object {
        const val NEW_HOUR = 14

        // Tomorrow at this hour, at a random odd minute, in the phone's time zone
        fun tomorrowAt(hour: Int): Instant {
            val minute = Random.nextInt(from = 0, until = 30) * 2 + 1
            return LocalDate.now().plusDays(1).atTime(LocalTime.of(hour, minute))
                .atZone(ZoneId.systemDefault()).toInstant()
        }
    }
}
