package com.aovisual.tether

import android.os.SystemClock

/** Mémorise le dernier déverrouillage pour que l'écran Remote reste protégé lui aussi. */
object Lock {
    private const val VALID_MS = 10 * 60_000L

    @Volatile
    private var unlockedAt = 0L

    fun touch() {
        unlockedAt = SystemClock.elapsedRealtime()
    }

    fun valid(): Boolean =
        unlockedAt != 0L && SystemClock.elapsedRealtime() - unlockedAt < VALID_MS
}
