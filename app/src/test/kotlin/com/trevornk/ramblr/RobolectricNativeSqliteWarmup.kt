package com.trevornk.ramblr

import android.database.sqlite.SQLiteDatabase

/**
 * Pays Robolectric's one-time native SQLite cost before a test starts its wall-clock deadline.
 *
 * The first SQLite open in a test JVM makes Robolectric's native runtime loader extract its
 * bundled font set (~190 files, tens of MB) into the system temp dir. DictationRuntime's local
 * path makes synchronous WorkManager queries (VAD download state, model-download state for the
 * "unavailable" message), and WorkManager's Room database is often the first SQLite open in the
 * JVM. That puts the extraction inside the test's 5-15s polling window. It normally takes well
 * under a second, but on a host with slow small-file I/O it took ~20s and the tests timed out
 * with nothing delivered. Opening an in-memory database here moves the cost into setUp, before
 * the deadline starts. It's a no-op once the runtime is loaded.
 */
object RobolectricNativeSqliteWarmup {
    fun ensureLoaded() {
        SQLiteDatabase.create(null).close()
    }
}
