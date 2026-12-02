package com.donut.app.e2esupport

import android.text.format.DateFormat
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.fail
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.util.regex.Pattern

/**
 * Drives the whole app the way a user does, for the end-to-end tests: signs in with the device's Google account,
 * opens tabs and waits for what the screen shows.
 */
class AppDriver(private val composeRule: ComposeTestRule) {

    /**
     * Waits for the signed-in app, signing in with the device's Google account if it shows the sign-in screen.
     * Running the tests reinstalls the app, which clears any saved session.
     */
    fun signIn() {
        val signedIn = bottomTab("Games")
        val signedOut = hasText("Sign in with Google")
        composeRule.waitUntil(TIMEOUT_MS) { count(signedIn) > 0 || count(signedOut) > 0 }
        if (count(signedOut) == 0) {
            return
        }
        composeRule.onNodeWithText("Sign in with Google").performClick()
        // Google signs in on its own when the device has one account that used the app before.
        // Otherwise it shows its account sheet, outside the app, where UiAutomator taps the first account.
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val deadline = System.currentTimeMillis() + SIGN_IN_TIMEOUT_MS
        while (countWhileCovered(signedIn) == 0) {
            if (System.currentTimeMillis() > deadline) {
                fail("Not signed in after 30 s: add a Google account to the device (Settings → Passwords & accounts)")
            }
            val account = device.findObject(By.textContains("@").pkg(Pattern.compile("^(?!$APP_PACKAGE$).*")))
                ?: device.findObject(By.text(Pattern.compile("Continue|Continue as .*")))
            account?.click()
            Thread.sleep(POLL_MS)
        }
    }

    /** Opens a tab of the bottom bar: "Play", "Games", "Leaderboard" or "Profile" */
    fun openTab(label: String) {
        composeRule.onNode(bottomTab(label)).performClick()
    }

    /** On the Games tab: opens "Feed" or "My games" and reloads it, so it shows what the backend has now */
    fun showGamesList(label: String) {
        openTab("Games")
        waitFor(button(label))
        composeRule.onNode(button(label)).performClick()
        val refresh = hasContentDescription("Refresh") and isEnabled()
        waitFor(refresh)
        composeRule.onNode(refresh).performClick()
    }

    /** Scrolls the open list to the first row showing [text] and taps it, e.g. a game's card by its start time */
    fun scrollToAndTap(text: String) {
        val row = hasText(text, substring = true)
        // Retried until the list has loaded the row
        composeRule.waitUntil(TIMEOUT_MS) {
            runCatching { composeRule.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(row) }
                .isSuccess
        }
        composeRule.onAllNodes(hasText(text), useUnmergedTree = true).onFirst().performClick()
    }

    /**
     * Picks an hour (0-23) on the time picker's clock, and AM or PM when the phone uses a 12-hour clock.
     * The picker keeps the minutes it opened with
     */
    fun pickHour(hour: Int) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dialHour = if (DateFormat.is24HourFormat(context)) {
            hour
        } else {
            composeRule.onNodeWithText(if (hour < NOON) "AM" else "PM").performClick()
            if (hour % NOON == 0) NOON else hour % NOON
        }
        composeRule.onNode(hasContentDescription("$dialHour o'clock")).performClick()
    }

    /** Taps the button showing [text] in the open dialog, not one with the same text behind it */
    fun tapInDialog(text: String) {
        composeRule.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
    }

    fun waitForText(text: String, timeoutMs: Long = TIMEOUT_MS, substring: Boolean = false) {
        try {
            composeRule.waitUntil(timeoutMs) { countText(text, substring) > 0 }
        } catch (e: AssertionError) {
            throw AssertionError("\"$text\" not shown after ${timeoutMs / 1000} s", e)
        }
    }

    fun waitForTextGone(text: String, timeoutMs: Long = TIMEOUT_MS, substring: Boolean = false) {
        try {
            composeRule.waitUntil(timeoutMs) { countText(text, substring) == 0 }
        } catch (e: AssertionError) {
            throw AssertionError("\"$text\" still shown after ${timeoutMs / 1000} s", e)
        }
    }

    fun waitFor(matcher: SemanticsMatcher, timeoutMs: Long = TIMEOUT_MS) {
        try {
            composeRule.waitUntil(timeoutMs) { count(matcher) > 0 }
        } catch (e: AssertionError) {
            throw AssertionError("No node ${matcher.description} after ${timeoutMs / 1000} s", e)
        }
    }

    fun waitForGone(matcher: SemanticsMatcher, timeoutMs: Long = TIMEOUT_MS) {
        try {
            composeRule.waitUntil(timeoutMs) { count(matcher) == 0 }
        } catch (e: AssertionError) {
            throw AssertionError("Node ${matcher.description} still shown after ${timeoutMs / 1000} s", e)
        }
    }

    /** Text is matched in the unmerged tree, where each Text is its own node */
    fun countText(text: String, substring: Boolean = false): Int =
        count(hasText(text, substring = substring), useUnmergedTree = true)

    fun count(matcher: SemanticsMatcher, useUnmergedTree: Boolean = false): Int =
        composeRule.onAllNodes(matcher, useUnmergedTree).fetchSemanticsNodes().size

    // Like count, but 0 while Google's sheet covers the app, when the app has no screen to search
    private fun countWhileCovered(matcher: SemanticsMatcher): Int =
        try {
            count(matcher)
        } catch (_: IllegalStateException) {
            0
        }

    companion object {
        const val TIMEOUT_MS = 10_000L
        private const val SIGN_IN_TIMEOUT_MS = 30_000L
        private const val POLL_MS = 500L
        private const val APP_PACKAGE = "com.donut.app"
        private const val NOON = 12

        fun bottomTab(label: String): SemanticsMatcher = hasText(label) and hasClickAction()

        /** A button, or anything else tappable, showing exactly this text */
        fun button(text: String): SemanticsMatcher = hasText(text) and hasClickAction()
    }
}

/**
 * Grants runtime permissions before the app starts, so no system permission dialog covers it: the app asks for them
 * the first time they are needed. Put it before the compose rule, e.g. `@get:Rule(order = 0)`.
 */
class GrantRuntimePermissions(private vararg val permissions: String) : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val packageName = instrumentation.targetContext.packageName
            permissions.forEach { instrumentation.uiAutomation.grantRuntimePermission(packageName, it) }
            base.evaluate()
        }
    }
}
