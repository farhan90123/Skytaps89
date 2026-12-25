package io.github.himanshujain112.skytaps.control

import io.github.himanshujain112.skytaps.chat.UserNotice
import org.json.JSONObject
import org.json.JSONArray

/**
 * Tracks the active spoken turn with unlimited goal-driven steps and smart non-blocking
 * loop hints (never hard-blocks repeated drawing, scrolling, taps, edits, or device actions).
 */
internal class PhoneTurn(private val clock: () -> Long) {
    private var revision = 0
    private var snapshot: Screen? = null
    private var expires = 0L
    private var count = 0
    private var refreshes = 0
    private var terminal: String? = null
    private var completedAction: String? = null
    private var terminalUntil = 0L
    private var startingWindow: Pair<String, Int>? = null
    private val recentActions = ArrayDeque<String>()
    val active get() = expires > clock()
    val hasActed get() = count > 0
    val stepCount get() = count
    var epoch = 0
        private set

    fun begin(app: String? = null, window: Int? = null) {
        end()
        expires = clock() + 300_000
        if (app != null && window != null) startingWindow = app to window
    }

    fun end() {
        epoch++
        count = 0
        refreshes = 0
        expires = 0
        snapshot = null
        terminal = null
        completedAction = null
        terminalUntil = 0
        startingWindow = null
        recentActions.clear()
    }

    /**
     * Tracks repeated identical action signatures without ever aborting the agent.
     * Repeatable actions (drawing, swiping, scrolling, coordinate taps, edits, device controls)
     * run freely with zero warnings. For other actions, returns a gentle advisory hint after
     * 4 identical consecutive attempts so the model can intelligently adapt its strategy.
     */
    fun checkStagnation(signature: String, repeatable: Boolean = false): String? {
        if (repeatable) {
            recentActions.clear()
            return null
        }
        recentActions.addLast(signature)
        if (recentActions.size > 10) recentActions.removeFirst()
        val tailCount = recentActions.takeLastWhile { it == signature }.size
        return if (tailCount >= 4) {
            "This exact action ran $tailCount times in a row. If the screen did not progress, try vision_tap, tap_xy, scroll, or a different control."
        } else null
    }

    fun extend() {
        if (active) expires = clock() + 300_000
    }

    // Gemini can ask to observe and then send the very action already performed on the phone.
    // Answer that duplicate with the original outcome without authorizing a second dispatch.
    fun finish(result: String, expected: Int, kind: Kind? = null): String {
        check(expected)
        end()
        terminal = result
        completedAction = when (kind) {
            Kind.OPEN -> "launch"
            Kind.SCROLL_TO -> "scroll_until"
            else -> kind?.name?.lowercase()
        }
        terminalUntil = clock() + 12_000
        return result
    }

    fun finishedResult(action: String? = null): String? = terminal.takeIf {
        clock() < terminalUntil && (action == null || action == completedAction)
    }

    fun newSpeech() {
        terminal = null
        completedAction = null
    }

    /** The first navigation or scroll can use a fresh local view in the original window.
     * Never reuse an unobserved model target ID for a tap or text entry. */
    fun initialNavigation(arguments: JSONObject, screen: Screen, expected: Int): Step? {
        check(expected)
        if (hasActed || snapshot != null || startingWindow != (screen.app to screen.window)) return null
        val step = when (arguments.optString("action")) {
            "home" -> Step(Kind.HOME)
            "back" -> Step(Kind.BACK)
            "recents" -> Step(Kind.RECENTS)
            "new_tab" -> if (isChrome(screen.app)) Step(Kind.NEW_TAB) else return null
            "up", "down" -> {
                val direction = if (arguments.getString("action") == "down") Kind.DOWN else Kind.UP
                val id = screen.verticalTarget(direction) ?: return null
                Step(direction, id)
            }
            "scroll_until" -> {
                val anchor = (arguments.opt("text") as? String)?.let(::canonical) ?: return null
                if (anchor.length !in 1..72) return null
                Step(Kind.SCROLL_TO, text = anchor)
            }
            else -> return null
        }
        count++
        return step
    }

    fun check(expected: Int) {
        if (expected != epoch || expires <= clock())
            throw UserNotice("Task stopped. Wait for a new voice request.")
    }

    fun launched(expected: Int) {
        check(expected)
        snapshot = null
        count++
        recentActions.clear()
        extend()
    }

    fun recordAction(expected: Int) {
        check(expected)
        count++
        refreshes = 0
        extend()
    }

    fun continueFrom(screen: Screen, expected: Int, completed: Int, remaining: List<String>, history: List<String>): String {
        check(expected)
        check(!hasActed && completed >= 0 && remaining.isNotEmpty())
        count = completed
        extend()
        return JSONObject(observe(screen, expected, history))
            .put("completed", false)
            .put("stepsCompleted", completed)
            .put("remaining", JSONArray(remaining))
            .put("next", "Continue the user's request from this screen. Do not repeat completed steps.")
            .toString()
    }

    fun observe(screen: Screen, expected: Int, history: List<String> = emptyList()): String {
        check(expected)
        snapshot = screen
        extend()
        return screen.observation().put("revision", ++revision).put("stepCount", count).apply {
            if (history.isNotEmpty()) put("recentActions", JSONArray(history))
        }.toString()
    }

    fun requiresObservation(arguments: JSONObject, screen: Screen): Boolean {
        check(epoch)
        val last = snapshot
        if (last != null && (screen.app != last.app || screen.window != last.window))
            throw UserNotice("The active window changed. Observe again to continue.")
        return last != screen || arguments.index("revision") != revision
    }

    fun refresh(screen: Screen, expected: Int, history: List<String> = emptyList()): String {
        if (++refreshes > 15) throw UserNotice("The screen keeps changing rapidly. Waiting for it to settle.")
        return JSONObject(observe(screen, expected, history))
            .put("retry", "No action was taken. Reconsider the target using these updated controls and revision.").toString()
    }

    fun consume(arguments: JSONObject, screen: Screen): Step {
        check(epoch)
        val last = snapshot
        snapshot = null
        if (last == null || last != screen || arguments.index("revision") != revision)
            throw UserNotice("This view changed or was already used. Observe again.")
        val step = decodeStep(arguments.toString(), last)
        if (step.kind == Kind.DONE || step.kind == Kind.STOP) throw UserNotice("Unexpected action.")
        count++
        refreshes = 0
        extend()
        return step
    }
}
