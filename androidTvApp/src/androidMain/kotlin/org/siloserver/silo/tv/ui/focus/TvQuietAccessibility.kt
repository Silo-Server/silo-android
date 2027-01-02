package org.siloserver.silo.tv.ui.focus

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.node.invalidateSemantics
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Stops describing the screen to accessibility services while the remote moves
 * through it, when no service that is on reads the description.
 *
 * With any service on, Compose rebuilds and compares its whole description of
 * the screen several times per move. On a Shield that is most of a frame each
 * time. TalkBack needs it. A launcher or a button mapper that only asks which
 * window is open, or for the remote's keys, never sees it, and those are the
 * services TVs commonly run. For those, the description goes away with the
 * first move and comes back once the remote has rested, so anything that looks
 * at the screen then still finds it. It isn't told which card has focus, though:
 * Compose sends no event for a move made meanwhile.
 *
 * Goes on the element that holds the whole app.
 */
fun Modifier.quietAccessibilityWhileMoving(): Modifier = this then QuietAccessibilityElement

private data object QuietAccessibilityElement : ModifierNodeElement<QuietAccessibilityNode>() {
    override fun create() = QuietAccessibilityNode()

    override fun update(node: QuietAccessibilityNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "quietAccessibilityWhileMoving"
    }
}

private class QuietAccessibilityNode :
    Modifier.Node(),
    SemanticsModifierNode,
    KeyInputModifierNode,
    TraversableNode,
    CompositionLocalConsumerModifierNode {

    var quiet = false
        private set

    /** The elements that go away while [quiet]. */
    val elements = mutableSetOf<QuietSemanticsNode>()

    override val traverseKey: Any
        get() = QuietAccessibilityKey

    private var rest: Job? = null
    private var askedAtMillis = 0L

    /** The last answer: a service is on that reads the description, or none at all. */
    private var isNeeded = false

    override val shouldClearDescendantSemantics: Boolean
        get() = quiet

    override fun SemanticsPropertyReceiver.applySemantics() = Unit

    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        if (event.type == KeyEventType.KeyDown && event.key in MoveKeys) onMove()
        return false
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    override fun onDetach() {
        if (quiet) setQuiet(false)
        rest = null
    }

    private fun onMove() {
        if (quiet) {
            askAgain()
        } else {
            val now = SystemClock.uptimeMillis()
            if (isNeeded && now - askedAtMillis < AskAgainMillis) return
            askedAtMillis = now
            isNeeded = !currentValueOf(LocalView).onlyWindowWatchersAreListening()
            if (isNeeded) return
            setQuiet(true)
        }
        rest?.cancel()
        rest = coroutineScope.launch {
            delay(RestMillis)
            setQuiet(false)
        }
    }

    /** Notices a screen reader turned on while the remote keeps moving. The system answers off the main thread. */
    private fun askAgain() {
        val now = SystemClock.uptimeMillis()
        if (now - askedAtMillis < AskAgainMillis) return
        askedAtMillis = now
        val view = currentValueOf(LocalView)
        coroutineScope.launch {
            if (withContext(Dispatchers.Default) { view.onlyWindowWatchersAreListening() } || !quiet) return@launch
            isNeeded = true
            rest?.cancel()
            setQuiet(false)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun setQuiet(value: Boolean) {
        quiet = value
        (currentValueOf(LocalView) as? RootForTest)
            ?.setAccessibilityEventBatchIntervalMillis(if (value) QuietBatchMillis else ComposeBatchMillis)
        elements.forEach { it.update() }
        invalidateSemantics()
    }
}

/**
 * [androidx.compose.ui.semantics.semantics] for something a screen has dozens
 * of, such as a card. It goes away with [quietAccessibilityWhileMoving]: even
 * then Compose visits every element that has any, each time one comes or goes.
 * With [clearsDescendants] it stands in for everything inside it.
 */
internal fun Modifier.quietSemantics(
    mergeDescendants: Boolean = false,
    clearsDescendants: Boolean = false,
    properties: SemanticsPropertyReceiver.() -> Unit,
): Modifier = this then QuietSemanticsElement(mergeDescendants, clearsDescendants, properties)

private data class QuietSemanticsElement(
    val mergeDescendants: Boolean,
    val clearsDescendants: Boolean,
    val properties: SemanticsPropertyReceiver.() -> Unit,
) : ModifierNodeElement<QuietSemanticsNode>() {
    override fun create() = QuietSemanticsNode(mergeDescendants, clearsDescendants, properties)

    override fun update(node: QuietSemanticsNode) = node.describe(mergeDescendants, clearsDescendants, properties)

    override fun InspectorInfo.inspectableProperties() {
        name = "quietSemantics"
        properties["mergeDescendants"] = mergeDescendants
        properties["clearsDescendants"] = clearsDescendants
    }
}

internal class QuietSemanticsNode(
    mergeDescendants: Boolean,
    clearsDescendants: Boolean,
    properties: SemanticsPropertyReceiver.() -> Unit,
) : DelegatingNode() {
    private val description = DescriptionNode(mergeDescendants, clearsDescendants, properties)
    private var described = false
    private var screen: QuietAccessibilityNode? = null

    override fun onAttach() {
        screen = (findNearestAncestor(QuietAccessibilityKey) as? QuietAccessibilityNode)?.also { it.elements += this }
        // Compose reads an element's description by itself once all of it is attached.
        show()
    }

    override fun onDetach() {
        screen?.let { it.elements -= this }
        screen = null
    }

    fun describe(mergeDescendants: Boolean, clearsDescendants: Boolean, properties: SemanticsPropertyReceiver.() -> Unit) {
        description.shouldMergeDescendantSemantics = mergeDescendants
        description.shouldClearDescendantSemantics = clearsDescendants
        description.properties = properties
        if (described) description.invalidateSemantics()
    }

    fun update() {
        if (show() && described) description.invalidateSemantics()
    }

    /** Puts the description where it belongs now, and says whether that moved it. */
    private fun show(): Boolean {
        val describes = screen?.quiet != true
        if (describes == described) return false
        described = describes
        if (describes) delegate(description) else undelegate(description)
        return true
    }
}

private class DescriptionNode(
    override var shouldMergeDescendantSemantics: Boolean,
    override var shouldClearDescendantSemantics: Boolean,
    var properties: SemanticsPropertyReceiver.() -> Unit,
) : Modifier.Node(), SemanticsModifierNode {
    override fun SemanticsPropertyReceiver.applySemantics() = properties()
}

/** Whether an accessibility service is on that reads what is on the screen. */
internal fun View.isReadByAService(): Boolean =
    context.getSystemService(AccessibilityManager::class.java)?.isEnabled == true && !onlyWindowWatchersAreListening()

/** True when services are on and none of them would notice the screen's content going quiet. */
private fun View.onlyWindowWatchersAreListening(): Boolean {
    val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
    // With nothing on, Compose does none of this work to begin with.
    if (!manager.isEnabled || manager.isTouchExplorationEnabled) return false
    val services = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
    return services.isNotEmpty() && services.all { service ->
        val filtersKeys = service.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS != 0
        watchesWindowsOnly(service.eventTypes, service.feedbackType, filtersKeys)
    }
}

/**
 * Whether a service asking for [eventTypes] and answering with [feedbackType]
 * can do without the screen's content. One that also asks where focus is and
 * what is clicked may do something with it, such as filling in a password. A
 * launcher or a button mapper, such as Projectivy, [filtersKeys] as well, and
 * only wants to know that something happened. Vibrating says nothing about what
 * a service reads: Projectivy says it does that.
 */
internal fun watchesWindowsOnly(eventTypes: Int, feedbackType: Int, filtersKeys: Boolean): Boolean {
    val harmless = if (filtersKeys) WindowEvents or FocusEvents else WindowEvents
    return eventTypes and harmless.inv() == 0 && feedbackType and TellsTheViewer == 0
}

private const val WindowEvents = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
    AccessibilityEvent.TYPE_WINDOWS_CHANGED or
    AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED

private const val FocusEvents = AccessibilityEvent.TYPE_VIEW_FOCUSED or AccessibilityEvent.TYPE_VIEW_CLICKED

private const val TellsTheViewer = AccessibilityServiceInfo.FEEDBACK_SPOKEN or
    AccessibilityServiceInfo.FEEDBACK_BRAILLE or
    AccessibilityServiceInfo.FEEDBACK_AUDIBLE or
    AccessibilityServiceInfo.FEEDBACK_VISUAL

private val MoveKeys = setOf(Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown)

/** How often a long run of moves asks which services are on. */
private const val AskAgainMillis = 2_000L

/** Longer than the pause between two moves while browsing, so the description comes back to a still screen. */
private const val RestMillis = 1_500L

private const val QuietAccessibilityKey = "org.siloserver.silo.tv.ui.focus.QuietAccessibility"

private const val QuietBatchMillis = 1_000L

/** Compose's own default. */
private const val ComposeBatchMillis = 100L
