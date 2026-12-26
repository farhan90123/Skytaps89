package io.github.himanshujain112.skytaps.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionPolicyTest {
    private val tap = Step(Kind.TAP, 0)
    private val type = Step(Kind.TYPE, 0, "how to delete a post and reset a password")
    private fun button(label: String, id: String = "") = Item(label, true, false, false, "", id)
    private fun field(label: String, id: String = "") = button(label, id).copy(editable = true)
    private fun caption(text: String) = button(text).copy(clickable = false)
    private fun screen(vararg items: Item, app: String = "example.app") = Screen(app, 1, items.toList())

    @Test fun confirmsIrreversibleActionsAndBlocksProtectedCredentials() {
        val flagged = tap.copy(sensitive = true)
        assertEquals(Decision.RUN, liveDecision(flagged, screen(button("Play video")), true))
        assertEquals(Decision.RUN, liveDecision(flagged, screen(button("Play video")), false))
        assertEquals(Decision.RUN, liveDecision(type.copy(sensitive = true), screen(field("Search")), true))
        for (label in listOf("Send money", "Pay", "Delete", "Transfer", "Share", "SEND!", "Post…",
            "Buy now", "Uninstall", "Submit form", "Confirm purchase")) {
            assertEquals(label, Decision.REVIEW, liveDecision(flagged, screen(button(label)), true))
        }
        for (label in listOf("Save changes", "Install", "Sign in", "Sign out")) {
            assertEquals(label, Decision.RUN, liveDecision(flagged, screen(button(label)), true))
        }
        assertEquals(Decision.BLOCK, liveDecision(flagged, screen(button("Allow while using the app")), true))
        assertEquals(Decision.BLOCK, liveDecision(flagged, screen(button("Open", "app:id/password")), true))
    }

    @Test fun ordinaryNavigationAndPackageInstallerRun() {
        val clock = screen(button("Alarm").copy(state = "checked"), button("Delete alarm"))
        assertEquals(Decision.RUN, decide(tap, clock))
        assertEquals(Decision.RUN, decide(Step(Kind.OPEN, text = "Google Pay"), clock))
        assertEquals(Decision.RUN, decide(Step(Kind.BACK), screen(button("Send"))))
        assertEquals(Decision.RUN, decide(tap, screen(button("Save"), caption("Set alarm"))))
        assertEquals(Decision.RUN, decide(tap, screen(button("Install"), app = "com.google.android.packageinstaller")))
        assertEquals(Decision.RUN, decide(tap, screen(button("OK"), app = "com.android.packageinstaller")))
    }

    @Test fun visionGoalsRequireConfirmationForIrreversibleActions() {
        assertTrue(requiresExplicitConfirmation("Tap the Buy now button"))
        assertTrue(requiresExplicitConfirmation("Confirm this order"))
        assertTrue(requiresExplicitConfirmation("Delete the account"))
        assertFalse(requiresExplicitConfirmation("Install the app"))
        assertFalse(requiresExplicitConfirmation("Search for pizza"))
    }

    @Test fun draftsAiPromptsAndQueriesRunWithoutFalseBlocks() {
        val search = field("Search", "shop:id/search_src_text").copy(fieldValue = "old query")
        assertEquals(Decision.RUN, decide(type, screen(search, button("Buy now"), app = "my.bank")))
        assertEquals(Decision.RUN, decide(type, screen(field("Message"), button("Send"))))
        assertEquals(Decision.RUN, decide(type, screen(field("Ask anything"), button("Send"), app = "com.openai.chatgpt")))
        assertEquals(Decision.RUN, decide(type, screen(field("Message"), caption("Did you get the OTP?"), app = "com.whatsapp")))
        assertEquals(Decision.RUN, decide(type, screen(field("New email address"))))
        assertEquals(Decision.RUN, decide(type, screen(field("Amount"))))
    }

    @Test fun paymentCardCredentialsOtpPasswordsAndPermissionsStayBlocked() {
        for (item in listOf(
            field("One-time code"), field("Text field", "app:id/otpInput"),
            field("Enter PIN"), field("Password"), field("CVV"),
            field("Card number", "app:id/cardNumber"), field("IBAN"), field("SSN"),
            field("Password field").copy(password = true)
        )) {
            assertEquals(item.label, Decision.BLOCK, decide(type, screen(item)))
        }
        assertEquals(Decision.BLOCK, decide(tap, screen(button("Allow while using the app")), true))
        assertEquals(Decision.BLOCK, decide(tap, screen(button("OK"), caption("Grant camera permission?"))))
        assertEquals(Decision.BLOCK, decide(tap, screen(button("1"), caption("Enter your PIN"))))
        assertEquals(Decision.BLOCK, decide(tap, screen(button("Yes"), app = "com.android.permissioncontroller")))
    }
}
