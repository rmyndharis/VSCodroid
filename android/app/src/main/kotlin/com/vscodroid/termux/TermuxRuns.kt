package com.vscodroid.termux

import android.os.SystemClock

/** The process's one [TermuxRunBoard], which the screen and the receiver of Termux's answer share. */
internal object TermuxRuns {
    val board = TermuxRunBoard(firstId = System.currentTimeMillis()) { SystemClock.elapsedRealtime() }

    /**
     * Whether Android has stopped showing its question for Termux's permission,
     * so that the app's settings are the way left to give it. Kept here and not
     * in the screen: a turn of the phone makes a new screen, which offered the
     * question again, and Android then answered no without showing it.
     */
    var permissionOnlyInSettings = false
}
