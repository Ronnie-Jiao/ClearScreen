package com.clearscreen.prototype.backend

import org.json.JSONObject
import java.util.UUID

/** A user-confirmed pair of strings from one creative, scoped to the selected app. */
internal data class AdScreenshotRule(val key: String, val title: String, val subtitle: String) {
  private val titleKey = AdSemanticRules.normalize(title)
  private val subtitleKey = AdSemanticRules.normalize(subtitle)

  fun matches(copy: Set<String>): Boolean = titleKey in copy && subtitleKey in copy

  companion object {
    const val VERSION = 6
    const val MAX_COPY_LENGTH = 100

    fun create(packageName: String, title: String, subtitle: String): JSONObject {
      val cleanTitle = displayCopy(title)
      val cleanSubtitle = displayCopy(subtitle)
      require(validPair(cleanTitle, cleanSubtitle)) { "请输入两条不同且有辨识度的广告文案" }
      val copyKey = listOf(cleanTitle, cleanSubtitle).map(AdSemanticRules::normalize).sorted().joinToString("\n")
      return JSONObject()
        .put("key", UUID.randomUUID().toString())
        .put("pkg", packageName)
        .put("created", System.currentTimeMillis())
        .put("selector", JSONObject().put("version", VERSION).put("title", cleanTitle).put("subtitle", cleanSubtitle)
          .put("copyKey", copyKey))
    }

    fun read(record: JSONObject): AdScreenshotRule? {
      val selector = record.optJSONObject("selector") ?: return null
      if (selector.optInt("version") != VERSION) return null
      val key = record.optString("key")
      val title = selector.optString("title")
      val subtitle = selector.optString("subtitle")
      return if (key.isNotBlank() && validPair(title, subtitle)) AdScreenshotRule(key, title, subtitle) else null
    }

    fun suggest(lines: List<AdCreativeRules.Text>, screen: AdGeometryRules.Box): Pair<String, String> {
      val centered = lines.asSequence().filter {
        val box = it.bounds
        box.centerY.toDouble() in (screen.height * 0.09)..(screen.height * 0.96) &&
          box.width >= screen.width * 0.09 && box.height >= screen.height * 0.009 &&
          isDistinctCopy(displayCopy(it.value))
      }.take(100).toList()
      val title = centered.maxByOrNull {
        val centerWeight = 1 - kotlin.math.abs(it.bounds.centerY / screen.height - 0.53) * 0.6
        it.bounds.height * centerWeight
      } ?: return "" to ""
      val subtitle = centered.asSequence().filter {
        it != title && validPair(displayCopy(title.value), displayCopy(it.value)) &&
          kotlin.math.abs(it.bounds.centerY - title.bounds.centerY) <= screen.height * 0.23
      }.maxByOrNull {
        val distance = kotlin.math.abs(it.bounds.centerY - title.bounds.centerY) / screen.height
        it.bounds.height * (1 - distance * 2) * if (it.bounds.centerY >= title.bounds.centerY) 1.2 else 1.0
      }
      return displayCopy(title.value) to displayCopy(subtitle?.value.orEmpty())
    }

    /** Include wrapped lines from the same bounded region, never a whole-page substring. */
    fun copyIn(lines: List<AdCreativeRules.Text>, region: AdGeometryRules.Box): Set<String> {
      val local = lines.asSequence().filter {
        AdControlEvidenceRules.contains(region, it.bounds)
      }.distinctBy { it.value to it.bounds }
        .sortedWith(compareBy<AdCreativeRules.Text> { it.bounds.top }.thenBy { it.bounds.left })
        .take(100).toList()
      val result = linkedSetOf<String>()
      for ((index, line) in local.withIndex()) {
        var key = AdSemanticRules.normalize(line.value)
        if (key.isNotBlank()) result += key
        var previous = line.bounds
        for (nextIndex in index + 1..minOf(index + 2, local.lastIndex)) {
          val next = local[nextIndex]
          val box = next.bounds
          if (box.top < previous.bottom - previous.height * 0.25 ||
            box.top - previous.bottom > maxOf(previous.height, box.height) * 1.25 ||
            kotlin.math.abs(box.left - previous.left) > region.width * 0.15
          ) break
          key += AdSemanticRules.normalize(next.value)
          result += key
          previous = box
        }
      }
      return result
    }

    private fun validPair(title: String, subtitle: String): Boolean {
      if (!isDistinctCopy(title) || !isDistinctCopy(subtitle)) return false
      val titleKey = AdSemanticRules.normalize(title)
      val subtitleKey = AdSemanticRules.normalize(subtitle)
      return titleKey !in subtitleKey && subtitleKey !in titleKey
    }

    private fun isDistinctCopy(value: String): Boolean {
      if (value.length !in 4..MAX_COPY_LENGTH || AdSemanticRules.isSensitiveUiContext(value) ||
        AdSemanticRules.controlLabel(listOf(value)) != null || AdControlEvidenceRules.isAdBadge(value) ||
        AdControlEvidenceRules.isDownloadAction(value)
      ) return false
      val key = AdSemanticRules.normalize(value)
      return key.count(Char::isLetter) >= 4 && key.toSet().size >= 4 &&
        key !in genericCopy
    }

    private val genericCopy = setOf("立即领取", "立即开通", "领取并使用", "查看详情", "了解更多",
      "广告推广", "恭喜获得", "欢迎使用", "learnmore", "claimnow", "continuereading")

    private fun displayCopy(value: String): String = value.trim().replace(Regex("\\s+"), " ")
  }
}
