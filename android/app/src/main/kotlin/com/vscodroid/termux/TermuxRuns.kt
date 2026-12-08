package com.vscodroid.termux

import android.os.SystemClock

/** The process's one [TermuxRunBoard], which the screen and the receiver of Termux's answer share. */
internal object TermuxRuns {
    val board = TermuxRunBoard(firstId = System.currentTimeMillis()) { SystemClock.elapsedRealtime() }
}
