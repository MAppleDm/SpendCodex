package dev.spendcodex.ui

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.spendcodex.data.log.AppLog
import java.util.UUID

/** Local timeline. Use stable event names, IDs, counts and flags. No drafts, search strings or screen objects. */
internal object Usage {
    private var session = "-"
    private var started = 0L
    val isForeground get() = session != "-"

    fun foreground() {
        session = UUID.randomUUID().toString()
        started = SystemClock.elapsedRealtime()
        event("foreground")
    }

    fun background() {
        event("background", "durationMs=${SystemClock.elapsedRealtime() - started}")
        session = "-"
    }

    fun event(name: String, fields: String = "") {
        AppLog.i("Usage", "session=$session event=$name $fields".trimEnd())
    }
}

/** A visible interval ends on pause, even if the same page is still composed when the app returns. */
@Composable
internal fun TrackScreen(name: String, key: String = name) {
    LifecycleResumeEffect(key) {
        val start = SystemClock.elapsedRealtime()
        Usage.event("screen_open", "screen=$name")
        onPauseOrDispose {
            Usage.event("screen_close", "screen=$name durationMs=${SystemClock.elapsedRealtime() - start}")
        }
    }
}
