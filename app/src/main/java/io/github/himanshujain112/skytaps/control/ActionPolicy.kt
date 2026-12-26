package io.github.himanshujain112.skytaps.control

import java.text.Normalizer

internal enum class Decision { RUN, REVIEW, BLOCK }

private val punctuation = Regex("[^\\p{L}\\p{N}]+")
private val camelCase = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

private fun words(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase().replace(punctuation, " ").trim()

// Ignore the package prefix in resource IDs. A payment app can also have a search box.
private fun Item.evidence(): String {
    val id = viewId.substringAfterLast('/').replace(camelCase, " ")
    return words("$label $id $state")
}

private fun terms(vararg patterns: String) = Regex("\\b(?:${patterns.joinToString("|")})\\b")

private val blocked = terms(
    "pass ?(?:word|code|key|phrase)s?", "m?pin", "otp", "one time (?:password|code|pin)",
    "(?:verification|security|recovery|backup|authentication|login|sms) code", "cvv", "cvc",
    "2fa", "two factor", "authenticator", "credentials?", "(?:secret|api) key", "seed phrase",
    "biometric", "fingerprint"
)
private val permissionPrompt = terms(
    "permissions?", "grant", "while using the app", "only this time", "allow access"
)
private val permissionDecision = terms("allow", "deny", "grant", "while using the app", "only this time")
private val protectedApp = terms("permissioncontroller", "permission controller")
private val paymentCredentialField = terms(
    "card (?:number|holder|expiry)", "credit card", "debit card", "routing number",
    "account (?:number|no)", "iban", "cvv", "cvc", "ssn", "tax id"
)
private val confirmationRequired = terms(
    "buy", "purchase", "pay", "payment", "checkout", "place order", "confirm", "send", "send money",
    "transfer", "delete", "uninstall", "factory reset", "wipe data", "submit", "post", "share"
)
private val search = terms("search", "query", "find")
private val ambiguous = setOf(
    "", "button", "yes", "ok", "okay", "continue", "proceed", "next", "done", "save", "apply",
    "accept", "agree", "i agree", "finish", "update", "enable", "disable", "confirm", "verify", "submit"
)

/** User-requested actions run unless protected data, OS permissions, or explicit confirmation is required. */
internal fun liveDecision(step: Step, screen: Screen, geminiLive: Boolean): Decision =
    decide(step, screen, modelSensitive = false)

internal fun requiresExplicitConfirmation(text: String): Boolean =
    confirmationRequired.containsMatchIn(words(text))

internal fun decide(step: Step, screen: Screen, modelSensitive: Boolean = false): Decision {
    if (step.kind !in setOf(Kind.TAP, Kind.TYPE, Kind.LONG_PRESS, Kind.APPEND_TEXT, Kind.CLEAR_TEXT, Kind.PASTE))
        return Decision.RUN
    val item = screen.items.getOrNull(step.target) ?: return Decision.BLOCK
    val target = item.evidence()
    val app = words(screen.app)
    if (item.password || protectedApp.containsMatchIn(app) || blocked.containsMatchIn(target)) return Decision.BLOCK
    if (permissionPrompt.containsMatchIn(target) && !item.editable) return Decision.BLOCK
    if (!item.editable && confirmationRequired.containsMatchIn(target)) return Decision.REVIEW

    val label = words(item.label)
    if (isChrome(screen.app) && item.editable && item.viewId == "${screen.app}:id/url_bar") return Decision.RUN
    if (item.editable && search.containsMatchIn(target)) return Decision.RUN
    if (item.editable && paymentCredentialField.containsMatchIn(target)) return Decision.BLOCK

    val toggle = item.state == "checked" || item.state == "unchecked"
    val generic = label in ambiguous || label.all { it.isDigit() } || toggle

    // Keep OS permission prompts and keypad/OTP/PIN entry dialogs strictly protected,
    // without blocking ordinary app content, chats, AI prompts, installs, or messaging.
    val context = screen.items.asSequence()
        .filter { !it.clickable || it.editable }
        .joinToString(" | ") { it.evidence() }
    if (!item.editable) {
        if (permissionPrompt.containsMatchIn(context) && (generic || permissionDecision.containsMatchIn(target)))
            return Decision.BLOCK
        if (blocked.containsMatchIn(context) && (generic || label.all { it.isDigit() }))
            return Decision.BLOCK
    } else if (permissionDecision.containsMatchIn(target) && permissionPrompt.containsMatchIn(context)) {
        return Decision.BLOCK
    }
    return Decision.RUN
}
