package io.github.wytlight.buildmedic.core

import java.time.Duration
import java.time.Instant

/** When to suggest a disk cleanup: after a Studio or Xcode update, or every few weeks. */
object Reminder {
    val every: Duration = Duration.ofDays(28)

    /** Only worth a pop-up when this much can go safely (the items ticked by default). */
    const val MIN_SAFE_KB = 1024L * 1024

    enum class Why { STUDIO_UPDATED, XCODE_UPDATED, WEEKS_PASSED }

    /**
     * [lastCheck] null means the first run: start the clock, don't greet a new user with a nag. [xcode] is the
     * version of the Xcode in use, null without one; [lastXcode] the one seen last time.
     */
    fun due(now: Instant, lastCheck: Instant?, lastBuild: String?, build: String, lastXcode: String? = null, xcode: String? = null): Why? = when {
        lastCheck == null -> null
        lastBuild != null && lastBuild != build -> Why.STUDIO_UPDATED
        lastXcode != null && xcode != null && lastXcode != xcode -> Why.XCODE_UPDATED
        Duration.between(lastCheck, now) >= every -> Why.WEEKS_PASSED
        else -> null
    }
}
