package com.clearscreen.prototype.backend

/** Collapse noisy content events without delaying the already scheduled scan. */
internal class AdEventCoalescer(private val minimumIntervalMs: Long = 350L) {
  data class Event(
    val packageName: String,
    val windowChanged: Boolean,
    val visualChangeWindowId: Int? = null,
  )
  private var pending: Event? = null
  private var lastScanAt = -minimumIntervalMs

  fun offer(packageName: String, windowChanged: Boolean, visualChangeWindowId: Int? = null) {
    val previous = pending?.takeIf { it.packageName == packageName }
    pending = Event(packageName, windowChanged ||
      (previous?.windowChanged == true), visualChangeWindowId ?: previous?.visualChangeWindowId)
  }

  fun delay(now: Long, startup: Boolean = false): Long =
    (lastScanAt + (if (startup) minOf(minimumIntervalMs, 100L) else minimumIntervalMs) - now).coerceAtLeast(0L)

  fun take(now: Long): Event? {
    val event = pending ?: return null
    pending = null
    lastScanAt = now
    return event
  }

  fun clear() { pending = null }
}
