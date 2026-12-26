package com.clearscreen.prototype.backend

/** Identifies dismiss controls after the service has already verified the ad source. */
internal object StartupControlRules {
  private val splashAdId = Regex(
    """(?:[a-z0-9]+_)*(?:(?:splash|app_open)(?:_ad)?_(?:container|root|layout|view)|(?:splash|app_open)_ad)|(?:splashad|appopenad)(?:container|root|layout|view)?"""
  )
  private val splashAdClasses = setOf(
    "splashadview", "splashadcontainer", "splashadlayout", "appopenadview", "appopenadcontainer",
  )

  fun isSplashAdContainer(resourceId: String, className: String): Boolean =
    splashAdId.matches(resourceId.substringAfter(":id/")) || className.substringAfterLast('.') in splashAdClasses

  fun label(labels: List<String>): AdSemanticRules.ControlLabel? =
    if (AdSemanticRules.hasPendingSkipHint(labels)) null else AdSemanticRules.controlLabel(labels)?.takeUnless {
      AdSemanticRules.isContextualAdDismissal(it.value)
    }

  fun supportsLabel(value: String): Boolean =
    AdSemanticRules.isNeutralControlLabel(value) || AdSemanticRules.isControlCounter(value) ||
      label(listOf(value)) != null
}
