package com.clearscreen.prototype.backend

/**
 * One primary action and at most one verified touch fallback per observed control.
 *
 * Startup sessions are the exception: splash SDKs routinely ignore taps sent
 * while their countdown is still on screen, so the same startup control may be
 * re-tapped at a bounded cadence until the ad closes or the budget runs out.
 */
internal class AdActionAttemptGuard(
  private val quietPeriodMs: Long = 30_000L,
  private val maxTargets: Int = 80,
  private val startupRepeatIntervalMs: Long = 800L,
  private val startupMaxAttempts: Int = 6,
) {
  private data class Attempt(
    var lastSeenAt: Long,
    var lastAttemptAt: Long,
    var attempts: Int = 1,
    var ineffective: Boolean = false,
    var touchAttempted: Boolean = false,
    val startup: Boolean = false,
  )

  private val attempts = LinkedHashMap<String, Attempt>()

  /** Reserve before dispatch, including requests that Android subsequently rejects. */
  fun tryBegin(key: String, now: Long, startup: Boolean = false): Boolean {
    removeExpired(now)
    attempts[key]?.let { attempt ->
      attempt.lastSeenAt = now
      // A splash SDK often swallows the taps sent while its countdown is still
      // on screen, and the button only starts responding later. Startup
      // sessions may therefore re-tap the same control at a bounded cadence;
      // the key carries the session start, so a new launch starts fresh.
      if (startup && attempt.startup && attempt.attempts < startupMaxAttempts &&
        now - attempt.lastAttemptAt >= startupRepeatIntervalMs
      ) {
        attempt.lastAttemptAt = now
        attempt.attempts++
        attempt.ineffective = false
        return true
      }
      return false
    }
    attempts[key] = Attempt(now, now, startup = startup)
    while (attempts.size > maxTargets) attempts.remove(attempts.entries.first().key)
    return true
  }

  fun markIneffective(key: String) {
    attempts[key]?.ineffective = true
  }

  /** The caller must independently revalidate the current window, OCR and real node. */
  fun tryBeginTouchFallback(key: String, now: Long): Boolean {
    removeExpired(now)
    val attempt = attempts[key] ?: return false
    attempt.lastSeenAt = now
    if (!attempt.ineffective || attempt.touchAttempted) return false
    attempt.touchAttempted = true
    return true
  }

  fun clear() = attempts.clear()

  /** Reopening an app starts a new opportunity for its startup controls only. */
  fun clearStartupForPackage(packageName: String) {
    val prefix = "$packageName|"
    attempts.entries.removeAll { it.value.startup && it.key.startsWith(prefix) }
  }

  private fun removeExpired(now: Long) {
    attempts.entries.removeAll { now - it.value.lastSeenAt >= quietPeriodMs }
  }
}
