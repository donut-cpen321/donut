package com.donut.app.e2e

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.donut.app.MainActivity
import com.donut.app.e2esupport.AppDriver
import com.donut.app.e2esupport.AppDriver.Companion.button
import com.donut.app.e2esupport.Backend
import com.donut.app.e2esupport.BackendUser
import com.donut.app.e2esupport.confirmScore
import com.donut.app.e2esupport.courts
import com.donut.app.e2esupport.joinGame
import com.donut.app.e2esupport.reportScore
import com.donut.app.e2esupport.scheduleGame
import com.donut.app.e2esupport.startGame
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant

/**
 * End-to-end test of every Friends use case: 29 (send a friend request), 30 (accept one), 31 (decline one), 32 (remove
 * a friend) and 33 (view friends). It runs the whole app against the real backend at API_BASE_URL, with no mocks.
 *
 * The other side of a friendship needs a second player, and the device has one, so a test user (the partner) acts
 * through the backend's API. See [Backend] for how the partner is made. The app only sends requests from a finished
 * game's summary, so the send test first plays two games against the partner through the API.
 *
 * Before running it:
 * - start the backend and its database (`docker compose up -d` in the repository root)
 * - add a Google account to the device (Settings → Passwords & accounts); the test signs in with it
 * - run it with ./scripts/run-frontend-e2e-tests.sh (.ps1 on Windows), which creates the partner and passes its token
 *
 * Each test ends with the two users not friends and no request between them, so it leaves nothing behind.
 */
@RunWith(AndroidJUnit4::class)
class FriendsE2ETest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app = AppDriver(composeRule)
    private lateinit var me: BackendUser
    private lateinit var partner: BackendUser

    @Before
    fun setUp() {
        app.signIn()
        me = Backend.deviceUser(composeRule)
        partner = Backend.partner()
        // Not friends and no request either way, e.g. after an earlier run that failed half way
        partner.removeFriend(me.id)
    }

    @After
    fun tearDown() {
        if (::partner.isInitialized && ::me.isInitialized) {
            runCatching { partner.removeFriend(me.id) }
        }
    }

    @Test
    fun acceptFriendRequest_thenRemoveTheFriend() {
        openFriendsTab()
        assertEquals("The partner is already listed", 0, app.countText(partner.name))

        // The partner sends a request. The open Friends tab shows it live, without a refresh. Not its "Requests"
        // header: the request is added above the list's first visible row, so the list keeps that row in place and
        // the header lands just out of view
        partner.sendFriendRequest(me.id)
        app.waitForText(partner.name)
        app.waitForText("Wants to be your friend")
        assertTrue(partner.id in me.incomingRequestIds())

        // Use Case 30: the user accepts it, and the partner moves from the requests to the friends list
        composeRule.onNode(button("Accept")).performClick()
        val remove = removeButtonFor(partner.name)
        app.waitFor(remove)
        app.waitForTextGone("Wants to be your friend")
        assertTrue("The backend has no friendship for the user", partner.id in me.friendIds())
        assertTrue("The backend has no friendship for the partner", me.id in partner.friendIds())

        // Use Case 32: the user removes the friend, and they leave the list for both of them
        composeRule.onNode(remove).performScrollTo().performClick()
        app.waitForGone(remove)
        app.waitForTextGone(partner.name)
        assertFalse("Still friends for the user", partner.id in me.friendIds())
        assertFalse("Still friends for the partner", me.id in partner.friendIds())
        assertFalse(partner.id in me.incomingRequestIds())
    }

    // Use Case 31: the user declines a request, and no friendship is made for either of them
    @Test
    fun declineFriendRequest_removesItWithoutAddingAFriend() {
        openFriendsTab()
        partner.sendFriendRequest(me.id)
        app.waitForText("Wants to be your friend")

        composeRule.onNode(hasContentDescription("Decline ${partner.name}")).performScrollTo().performClick()

        app.waitForTextGone(partner.name)
        assertFalse(partner.id in me.incomingRequestIds())
        assertFalse(me.id in partner.outgoingRequestIds())
        assertFalse(partner.id in me.friendIds())
    }

    // Use Case 29: after playing the partner, the user sends them a request from the match summary. The app only
    // sends requests from there. The two play twice, once won by each, so their ratings end about where they started
    @Test
    fun sendFriendRequest_fromAMatchSummary() {
        playGameAgainstPartner(partnerWins = true)
        playGameAgainstPartner(partnerWins = false)

        // Profile, then History, then the most recent game against the partner
        app.openTab("Profile")
        app.waitFor(historyTab)
        composeRule.onNode(historyTab).performClick()
        // Reloads the history, with the header's refresh button, or the empty list's if it loaded before the games
        val refresh = hasContentDescription("Refresh Match History") or button("Refresh")
        app.waitFor(refresh)
        composeRule.onAllNodes(refresh).onFirst().performClick()
        app.scrollToAndTap("vs ${partner.name}")
        app.waitForText("Match summary")

        composeRule.onNode(button("Add friend")).performScrollTo().performClick()
        app.waitForText("Requested")
        assertTrue("The partner got no request", me.id in partner.incomingRequestIds())
    }

    // Plays a singles game through the API: the partner schedules it, the user joins, the partner starts it and
    // reports a 6-3 set, and the user confirms it, which completes it
    private fun playGameAgainstPartner(partnerWins: Boolean) {
        val startsAt = Instant.now().plus(Duration.ofHours(2))
        val gameId = partner.scheduleGame("SINGLES", startsAt, partner.courts().first().getInt("id")).getString("id")
        me.joinGame(gameId, team = 2)
        partner.startGame(gameId)
        // The partner is on team 1
        val sets = listOf(if (partnerWins) WON_SET else WON_SET.second to WON_SET.first)
        partner.reportScore(gameId, sets)
        me.confirmScore(gameId, sets)
        assertEquals("COMPLETED", me.game(gameId).getString("status"))
    }

    // The partner withdraws the request before the user answers: it leaves the list and no friendship is made
    @Test
    fun withdrawnFriendRequest_disappearsWithoutAddingAFriend() {
        openFriendsTab()
        partner.sendFriendRequest(me.id)
        app.waitForText(partner.name)
        app.waitForText("Wants to be your friend")

        assertEquals(NO_CONTENT, partner.removeFriend(me.id))

        app.waitForTextGone(partner.name)
        assertEquals(0, app.count(removeButtonFor(partner.name)))
        assertFalse(partner.id in me.incomingRequestIds())
        assertFalse(partner.id in me.friendIds())
    }

    // Opens Profile, then its Friends tab, and waits for the friends list to load
    private fun openFriendsTab() {
        app.openTab("Profile")
        app.waitFor(friendsTab)
        composeRule.onNode(friendsTab).performClick()
        app.waitForText("FRIENDS · ", substring = true) // Section labels are shown in capitals
    }

    private companion object {
        const val NO_CONTENT = 204
        val WON_SET = 6 to 3

        val historyTab = hasText("History") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        // The Friends tab under the profile header, not the friend count next to it
        val friendsTab = hasText("Friends") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        // A friend's Remove button, which is labelled with their name
        fun removeButtonFor(name: String): SemanticsMatcher = hasContentDescription("Remove $name")
    }
}
