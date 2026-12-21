package org.siloserver.silo.android.ui.screens.player

internal enum class ScrubSpeed(val rate: Double) {
    Full(1.0), Half(0.5), Quarter(0.25), Fine(0.1);

    companion object {
        fun atHeight(dp: Float): ScrubSpeed = when {
            dp >= 150f -> Fine
            dp >= 100f -> Quarter
            dp >= 50f -> Half
            else -> Full
        }
    }
}

/**
 * The phone slider follows a finger at full speed. Every 50dp above the
 * starting touch slows it one step, matching MobileScrubDrag on iOS.
 */
internal class MobileScrubDrag(startX: Float, width: Float) {
    private val barWidth = width.coerceAtLeast(1f)
    var speed = ScrubSpeed.Full
        private set
    var fraction = (startX.toDouble() / barWidth).coerceIn(0.0, 1.0)
        private set
    private var anchorX = startX
    private var anchorFraction = fraction

    fun move(x: Float, heightDp: Float) {
        val nextSpeed = ScrubSpeed.atHeight(heightDp)
        if (speed != nextSpeed) {
            speed = nextSpeed
            // Changing gears must not move the playhead.
            anchorX = x
            anchorFraction = fraction
        }
        val target = anchorFraction + (x - anchorX).toDouble() / barWidth * speed.rate
        fraction = target.coerceIn(0.0, 1.0)
        if (speed != ScrubSpeed.Full && fraction != target) {
            // Travel beyond an end must not delay movement back into the bar.
            anchorX = x
            anchorFraction = fraction
        }
    }
}
