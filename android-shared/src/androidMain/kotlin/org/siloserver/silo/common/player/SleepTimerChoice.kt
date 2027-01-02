package org.siloserver.silo.common.player

/**
 * Sleep timer choices shared by the phone and TV audiobook players.
 * [Minutes] runs a fixed wall-clock countdown, [EndOfChapter] stops where the
 * current chapter ends, and [Off] cancels any active timer (Apple `SleepTimer.swift`).
 */
sealed class SleepTimerChoice {
    data object Off : SleepTimerChoice()
    data class Minutes(val minutes: Int) : SleepTimerChoice()
    data object EndOfChapter : SleepTimerChoice()
}
