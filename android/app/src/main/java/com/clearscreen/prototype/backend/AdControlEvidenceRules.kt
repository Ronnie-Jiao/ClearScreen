package com.clearscreen.prototype.backend

import kotlin.math.max
import kotlin.math.min

/** Position is a hint, never an authorization or a veto in this policy. */
internal object AdControlEvidenceRules {
  data class Evidence(
    val visual: Boolean,
    val badge: Boolean,
    val redirect: Boolean,
    val callToAction: Boolean,
    val adContainer: Boolean,
    val fullScreen: Boolean,
    val readyCountdown: Boolean = false,
    /** A marked ad root owns both the visible creative and the candidate control. */
    val structuralAdContainer: Boolean = false,
    val downloadSplash: Boolean = false,
    val promotionalOverlay: Boolean = false,
  ) {
    fun permits(label: AdSemanticRules.ControlLabel): Boolean {
      if (!visual) return false
      if (promotionalOverlay && label.kind != AdSemanticRules.ControlKind.SKIP) return true
      if (label.kind == AdSemanticRules.ControlKind.GLYPH) {
        // A full-screen X needs the same ad ownership/disclosure as a labelled
        // close. Its screen corner cannot supply or veto that evidence.
        return structuralAdContainer || (badge && (!fullScreen || redirect || adContainer))
      }
      if (label.explicitAd) return structuralAdContainer || badge || adContainer || redirect
      if (!fullScreen) return structuralAdContainer || badge
      return (badge && (redirect || adContainer)) || (adContainer && redirect) ||
        (label.kind == AdSemanticRules.ControlKind.SKIP && readyCountdown && redirect) ||
        (label.kind == AdSemanticRules.ControlKind.SKIP && badge) ||
        structuralAdContainer
    }

    fun permitsVisualTouch(label: AdSemanticRules.ControlLabel): Boolean =
      fullScreen && permits(label) &&
        ((badge && redirect) || (adContainer && (badge || redirect)) ||
          (downloadSplash && badge && label.kind == AdSemanticRules.ControlKind.SKIP))
  }

  private val brandedInteractionBadge = Regex("""(?:互动广告|互動廣告)[\u3400-\u9fffa-z0-9]{1,12}""")

  fun isExplicitAdBadge(value: String): Boolean = AdSemanticRules.normalize(value) in AdCopyCatalog.badges

  fun isAdBadge(value: String): Boolean {
    val text = AdSemanticRules.normalize(value)
    if (text in AdCopyCatalog.badges || text in AdCopyCatalog.genericBadges) return true
    return brandedInteractionBadge.matches(text) && AdCopyCatalog.nonBadgeCopy.none(text::contains)
  }

  fun isAdContainer(resourceId: String): Boolean = Regex(
    """(?:^|[/_.-])(?:adview|adcontainer|ad_container|ad_layout|ad_content|ad_root|ad_view|splashad|splash_ad|interstitial|gdt_ad|ksad|tt_ad)(?:$|[/_.\d-])"""
  ).containsMatchIn(resourceId.lowercase())

  /** Structural markers can identify an ad even when OCR cannot read its creative. */
  fun isAdStructureNode(resourceId: String, className: String): Boolean {
    if (isAdContainer(resourceId)) return true
    val classId = className.lowercase()
    return listOf(
      "adview", "adcontainer", "adlayout", "adroot", "adcontent", "adframe", "adslot",
      "bannerad", "nativead", "interstitialad", "splashad", "rewardedad",
    ).any(classId::contains)
  }

  fun hasRedirectDisclosure(value: String): Boolean {
    val text = AdSemanticRules.normalize(value)
    val motion = AdCopyCatalog.motionActions.any(text::contains)
    return AdCopyCatalog.redirectDestinations.any(text::contains) &&
      (AdCopyCatalog.redirectActions.any(text::contains) || motion) ||
      motion && AdCopyCatalog.motionDestinations.any(text::contains)
  }

  fun hasCallToAction(value: String): Boolean {
    val text = AdSemanticRules.normalize(value)
    return AdCopyCatalog.downloadActions.any(text::contains) || AdCopyCatalog.promotionalActions.any(text::contains)
  }

  fun isDownloadAction(value: String): Boolean = AdSemanticRules.normalize(value) in AdCopyCatalog.downloadActions

  private val promotionOverlayId = Regex(
    """(?:[a-z0-9]+_)*(?:promo|promotion|marketing|campaign|upsell)_(?:overlay|popup|dialog|float|floating|pendant)(?:_(?:root|container|layout|view))?"""
  )
  private val promotionOverlayClasses = setOf(
    "promotionpopup", "promotionoverlay", "marketingpopup", "marketingoverlay", "campaignpopup", "campaignoverlay",
  )

  fun isPromotionOverlay(resourceId: String, className: String): Boolean =
    promotionOverlayId.matches(resourceId.substringAfter(":id/")) ||
      className.substringAfterLast('.') in promotionOverlayClasses

  /** Independent touch area, adapted to density and its own scope; no corner checks. */
  fun isIndependentControl(
    target: AdGeometryRules.Box,
    label: AdGeometryRules.Box,
    scope: AdGeometryRules.Box,
    screen: AdGeometryRules.Box,
    density: Double,
    glyph: Boolean,
  ): Boolean {
    if (density <= 0 || screen.width <= 0 || screen.height <= 0 ||
      target.width <= 0 || target.height <= 0 || label.width <= 0 || label.height <= 0 ||
      !contains(screen, target) || !contains(scope, target) || !contains(target, label)
    ) return false
    val screenArea = screen.width.toLong() * screen.height
    val targetArea = target.width.toLong() * target.height
    val maxWidth = min(screen.width * 0.52, max(180 * density, screen.width * 0.34))
    val maxHeight = min(screen.height * 0.20, max(64 * density, screen.height * 0.11))
    if (target.width > maxWidth || target.height > maxHeight || targetArea > screenArea * 0.065 ||
      target.width > scope.width * 0.80 || label.height > max(64 * density, screen.height * 0.07)
    ) return false
    if (glyph && (target.width > max(64 * density, screen.width * 0.16) ||
        label.width > max(40 * density, screen.width * 0.08))) return false
    // A padded touch area can occupy most of a thin ad row's height.
    return target.width <= scope.width * 0.24 ||
      targetArea <= scope.width.toLong() * scope.height * 0.30
  }

  fun contains(outer: AdGeometryRules.Box, inner: AdGeometryRules.Box): Boolean =
    inner.width > 0 && inner.height > 0 && inner.left >= outer.left && inner.top >= outer.top &&
      inner.right <= outer.right && inner.bottom <= outer.bottom
}
