package com.clearscreen.prototype.backend

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AppRuleState(
  val skipEnabled: Boolean = true,
  val networkBlockEnabled: Boolean = false,
  val whitelist: Boolean = false,
)

data class StoredEvent(
  val type: String,
  val packageName: String?,
  val ruleId: String?,
  val result: String,
  val timestamp: Long,
  val duration: Long,
  val text: String,
)

class ClearScreenStore internal constructor(private val preferences: SharedPreferences) {
  constructor(context: Context) : this(openPreferences(context))

  private val lock = Any()
  private var cachedScreenshotRulesJson: String? = null
  private var cachedScreenshotRules: Map<String, List<AdScreenshotRule>> = emptyMap()

  /**
   * SharedPreferences survives an in-place APK update as long as the package name and
   * signing key stay the same. Keep migrations additive: never call clear() and never
   * replace the preference file, so existing rules, settings, and event history remain.
   */
  private fun migrateStorageIfNeeded() = synchronized(lock) {
    val storedVersion = preferences.getInt(KEY_STORAGE_VERSION, 0)
    val hasOnboardingState = preferences.contains(KEY_ONBOARDING_COMPLETED)
    if (storedVersion >= CURRENT_STORAGE_VERSION && hasOnboardingState) return@synchronized

    val editor = preferences.edit()
    if (storedVersion < CURRENT_STORAGE_VERSION) {
      if (!preferences.contains(KEY_APP_RULES)) editor.putString(KEY_APP_RULES, "{}")
      if (!preferences.contains(KEY_EVENTS)) editor.putString(KEY_EVENTS, "[]")
      editor.putInt(KEY_STORAGE_VERSION, CURRENT_STORAGE_VERSION)
    }
    if (!hasOnboardingState) {
      val hasLegacyUserData = LEGACY_DATA_KEYS.any(preferences::contains)
      editor.putBoolean(
        KEY_ONBOARDING_COMPLETED,
        storedVersion >= CURRENT_STORAGE_VERSION || hasLegacyUserData,
      )
    }
    editor.apply()
  }

  /** Called only after the user has accepted the current privacy policy. */
  fun prepareAfterConsent() {
    migrateStorageIfNeeded()
  }

  /** Clear all app-owned local data after an explicit withdrawal request. */
  fun clearUserData(): Boolean = synchronized(lock) {
    preferences.edit().clear().commit()
  }

  fun getLearnedAdRules(): JSONArray = synchronized(learnedRulesLock) {
    runCatching { JSONArray(preferences.getString("learnedAdRules", "[]")) }.getOrElse { JSONArray() }
  }

  internal fun getScreenshotAdRules(packageName: String): List<AdScreenshotRule> = synchronized(learnedRulesLock) {
    val json = preferences.getString("learnedAdRules", "[]").orEmpty()
    if (cachedScreenshotRulesJson != json) {
      val rules = runCatching { JSONArray(json) }.getOrElse { JSONArray() }
      cachedScreenshotRules = (0 until rules.length()).mapNotNull { index ->
        val rule = rules.optJSONObject(index) ?: return@mapNotNull null
        val screenshot = AdScreenshotRule.read(rule) ?: return@mapNotNull null
        rule.optString("pkg") to screenshot
      }.groupBy({ it.first }, { it.second })
      cachedScreenshotRulesJson = json
    }
    cachedScreenshotRules[packageName].orEmpty()
  }

  fun saveLearnedAdRule(rule: JSONObject): Boolean = synchronized(learnedRulesLock) {
    val rules = getLearnedAdRules()
    val retained = mutableListOf<JSONObject>()
    for (i in 0 until rules.length()) {
      val old = rules.optJSONObject(i) ?: continue
      val selector = rule.optJSONObject("selector")
      val oldSelector = old.optJSONObject("selector")
      val identityFields = when {
        selector?.optInt("version") == AdScreenshotRule.VERSION && oldSelector?.optInt("version") == AdScreenshotRule.VERSION ->
          listOf("version", "copyKey")
        selector?.optInt("version") == 5 && oldSelector?.optInt("version") == 5 ->
          listOf("version", "id", "kind", "label", "meaning", "anchorId", "anchorKind", "branch", "witness")
        selector?.optInt("version") == 4 && oldSelector?.optInt("version") == 4 ->
          listOf("version", "id", "kind", "label", "anchorId", "anchorKind", "branch", "peers")
        else -> listOf("version", "id", "kind", "label", "anchorId", "anchorKind", "route", "context")
      }
      val sameTarget = selector != null && old.optLong("updated") == rule.optLong("updated") &&
        oldSelector != null && identityFields.all { oldSelector.optString(it) == selector.optString(it) }
      if (old.optString("pkg") != rule.optString("pkg") || !sameTarget) retained.add(old)
    }
    val saved = JSONArray()
    retained.takeLast(79).forEach { saved.put(it) }
    saved.put(rule)
    preferences.edit().putString("learnedAdRules", saved.toString()).commit()
  }

  fun clearLearnedAdRules(): Boolean = synchronized(learnedRulesLock) {
    preferences.edit().remove("learnedAdRules").commit()
  }

  fun deleteLearnedAdRule(key: String): Boolean = synchronized(learnedRulesLock) {
    if (key.isBlank()) return@synchronized false
    val rules = getLearnedAdRules()
    val retained = JSONArray()
    var found = false
    for (i in 0 until rules.length()) {
      val rule = rules.optJSONObject(i) ?: continue
      if (rule.optString("key") == key) found = true else retained.put(rule)
    }
    found && preferences.edit().putString("learnedAdRules", retained.toString()).commit()
  }

  /** Write-ahead backup for user-approved system changes; never overwrite an earlier original. */
  fun cleanupBackup(id: String): String? = synchronized(lock) {
    JSONObject(preferences.getString("system_cleanup_backups", "{}") ?: "{}").optString(id, "").ifBlank { null }
  }

  fun saveCleanupBackup(id: String, original: String) = synchronized(lock) {
    val backups = JSONObject(preferences.getString("system_cleanup_backups", "{}") ?: "{}")
    if (!backups.has(id)) {
      backups.put(id, original)
      check(preferences.edit().putString("system_cleanup_backups", backups.toString()).commit()) { "保存恢复记录失败" }
    }
  }

  fun removeCleanupBackup(id: String) = synchronized(lock) {
    val backups = JSONObject(preferences.getString("system_cleanup_backups", "{}") ?: "{}")
    backups.remove(id)
    check(preferences.edit().putString("system_cleanup_backups", backups.toString()).commit()) { "更新恢复记录失败" }
  }

  /** Confirmed state of a user-approved system switch: "on" or "off". */
  fun cleanupState(id: String): String? = synchronized(lock) {
    JSONObject(preferences.getString("system_cleanup_states", "{}") ?: "{}").optString(id, "").ifBlank { null }
  }

  fun saveCleanupState(id: String, state: String) = synchronized(lock) {
    val states = JSONObject(preferences.getString("system_cleanup_states", "{}") ?: "{}")
    states.put(id, state)
    check(preferences.edit().putString("system_cleanup_states", states.toString()).commit()) { "保存开关状态失败" }
  }

  fun isOnboardingCompleted(): Boolean =
    preferences.getBoolean(KEY_ONBOARDING_COMPLETED, false)

  fun setOnboardingCompleted(completed: Boolean) {
    preferences.edit().putBoolean(KEY_ONBOARDING_COMPLETED, completed).apply()
  }

  fun isMasterEnabled(): Boolean = preferences.getBoolean(KEY_MASTER_ENABLED, false)

  fun setMasterEnabled(enabled: Boolean) {
    preferences.edit().putBoolean(KEY_MASTER_ENABLED, enabled).apply()
  }

  /** Retain the callback until unsubscribed; SharedPreferences holds listeners weakly. */
  internal fun observeMasterEnabled(changed: () -> Unit): () -> Unit {
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
      if (key == null || key == KEY_MASTER_ENABLED) changed()
    }
    preferences.registerOnSharedPreferenceChangeListener(listener)
    return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
  }

  fun getAppRule(packageName: String): AppRuleState = synchronized(lock) {
    val rules = JSONObject(preferences.getString(KEY_APP_RULES, "{}") ?: "{}")
    // Unconfigured apps are enabled, including apps installed later. Persisted
    // opt-outs take priority and are never reset by an upgrade or a refresh.
    val value = rules.optJSONObject(packageName) ?: return@synchronized AppRuleState()
    val enabled = value.optBoolean("skipEnabled", true) && !value.optBoolean("whitelist", false)
    AppRuleState(
      skipEnabled = enabled,
      networkBlockEnabled = enabled && value.optBoolean("networkBlockEnabled", false),
      whitelist = !enabled,
    )
  }

  fun setAppRule(packageName: String, rule: AppRuleState) {
    setAppRules(mapOf(packageName to rule))
  }

  fun setAppRules(updates: Map<String, AppRuleState>) = synchronized(lock) {
    if (updates.isEmpty()) return@synchronized
    require(updates.keys.all { it.isNotBlank() }) { "App package name is required" }
    val rules = JSONObject(preferences.getString(KEY_APP_RULES, "{}") ?: "{}")
    updates.forEach { (packageName, rule) ->
      val enabled = rule.skipEnabled && !rule.whitelist
      rules.put(packageName, JSONObject().apply {
        put("skipEnabled", enabled)
        put("networkBlockEnabled", enabled && rule.networkBlockEnabled)
        put("whitelist", !enabled)
      })
    }
    // One durable write makes a bulk update visible as a whole and lets the
    // bridge report a save failure instead of silently acknowledging it.
    check(preferences.edit().putString(KEY_APP_RULES, rules.toString()).commit()) {
      "Unable to save app rules"
    }
  }

  fun isSettingEnabled(key: String, defaultValue: Boolean): Boolean =
    preferences.getBoolean(key, defaultValue)

  fun setSettingEnabled(key: String, enabled: Boolean) {
    preferences.edit().putBoolean(key, enabled).apply()
  }

  /** Restore behavior preferences while preserving app rules, history, consent, retention, and language. */
  fun restoreDefaultPreferences() = synchronized(lock) {
    check(preferences.edit()
      .putBoolean(KEY_MASTER_ENABLED, false)
      .putBoolean(KEY_STARTUP, true)
      .putBoolean(KEY_AUTO_UPDATE, true)
      .putBoolean(KEY_DEBUG, false)
      .putBoolean(KEY_SKIP_SPLASH_VIDEO, true)
      .putBoolean(KEY_CLOSE_POPUP_ADS, true)
      .putBoolean(KEY_CLOSE_FEED_ADS, true)
      .putInt(KEY_LOG_RETENTION_DAYS, DEFAULT_LOG_RETENTION_DAYS)
      .commit()) {
      "Unable to restore default preferences"
    }
  }

  fun getLogRetentionDays(): Int =
    preferences.getInt(KEY_LOG_RETENTION_DAYS, DEFAULT_LOG_RETENTION_DAYS)
      .takeIf { it in LOG_RETENTION_OPTIONS }
      ?: DEFAULT_LOG_RETENTION_DAYS

  fun setLogRetentionDays(days: Int) = synchronized(lock) {
    require(days in LOG_RETENTION_OPTIONS) { "Unsupported log retention: $days" }
    preferences.edit().putInt(KEY_LOG_RETENTION_DAYS, days).apply()
    pruneExpiredEventsLocked(readEventsLocked())
  }

  fun getAppLanguage(): String =
    preferences.getString(KEY_APP_LANGUAGE, LANGUAGE_ZH)
      ?.takeIf { it == LANGUAGE_EN }
      ?: LANGUAGE_ZH

  fun setAppLanguage(language: String) = synchronized(lock) {
    preferences.edit()
      .putString(KEY_APP_LANGUAGE, if (language == LANGUAGE_EN) LANGUAGE_EN else LANGUAGE_ZH)
      .apply()
  }

  /**
   * One-time explanation for the component switches: shown the first time a
   * user sees the checked list, then remembered here so it never nags again.
   * Cleared together with the rest of the app data.
   */
  fun isQuickComponentsGuideSeen(): Boolean =
    preferences.getBoolean(KEY_QUICK_COMPONENTS_GUIDE_SEEN, false)

  fun setQuickComponentsGuideSeen() {
    preferences.edit().putBoolean(KEY_QUICK_COMPONENTS_GUIDE_SEEN, true).apply()
  }

  /**
   * One-time explanations on the ADB access page. Each key is a feature the
   * user already reached, so the page can stay free of standing help text and
   * only explain something the first time it is actually needed.
   */
  fun readAdbGuideSeen(): Set<String> =
    preferences.getStringSet(KEY_ADB_GUIDE_SEEN, emptySet())?.toSet() ?: emptySet()

  fun markAdbGuideSeen(key: String) {
    val next = readAdbGuideSeen() + key
    preferences.edit().putStringSet(KEY_ADB_GUIDE_SEEN, next).apply()
  }

  /**
   * vivo/iQOO expose their startup protection in a vendor-owned settings page.
   * Android does not provide a public API to read that switch, so this only
   * records that the user completed the guided check. It is deliberately not
   * used as proof that the system has granted any permission.
   */
  fun isVendorStartupGuideConfirmed(): Boolean =
    preferences.getBoolean(KEY_VENDOR_STARTUP_GUIDE_CONFIRMED, false)

  fun setVendorStartupGuideConfirmed(confirmed: Boolean) {
    preferences.edit().putBoolean(KEY_VENDOR_STARTUP_GUIDE_CONFIRMED, confirmed).apply()
  }

  fun getRecentEvents(
    limit: Int = 100,
    excludedPackageName: String? = null,
  ): List<StoredEvent> = synchronized(lock) {
    val events = pruneExpiredEventsLocked(readEventsLocked())
    val result = mutableListOf<StoredEvent>()
    val start = maxOf(0, events.length() - limit)
    for (index in events.length() - 1 downTo start) {
      val event = events.optJSONObject(index) ?: continue
      if (excludedPackageName != null &&
        event.optString("packageName", "") == excludedPackageName
      ) continue
      result += StoredEvent(
        type = event.optString("type", "fail"),
        packageName = event.optString("packageName", "").ifBlank { null },
        ruleId = event.optString("ruleId", "").ifBlank { null },
        result = event.optString("result", "failed"),
        timestamp = event.optLong("timestamp", 0L),
        duration = event.optLong("duration", 0L),
        text = event.optString("text", "处理失败"),
      )
    }
    result
  }

  fun appendEvent(
    type: String,
    packageName: String?,
    ruleId: String?,
    result: String,
    text: String,
    duration: Long = 0L,
  ) = synchronized(lock) {
    if (getLogRetentionDays() == 0) return@synchronized
    val events = pruneExpiredEventsLocked(readEventsLocked())
    events.put(JSONObject().apply {
      put("type", type)
      put("packageName", packageName ?: "")
      put("ruleId", ruleId ?: "")
      put("result", result)
      put("timestamp", System.currentTimeMillis())
      put("duration", duration)
      put("text", text)
    })
    val first = maxOf(0, events.length() - MAX_EVENTS)
    val trimmed = JSONArray()
    for (index in first until events.length()) trimmed.put(events.opt(index))
    preferences.edit().putString(KEY_EVENTS, trimmed.toString()).apply()
  }

  fun clearEvents() = synchronized(lock) {
    preferences.edit().putString(KEY_EVENTS, "[]").apply()
  }

  private fun readEventsLocked(): JSONArray =
    JSONArray(preferences.getString(KEY_EVENTS, "[]") ?: "[]")

  private fun pruneExpiredEventsLocked(events: JSONArray): JSONArray {
    val retentionDays = getLogRetentionDays()
    val cutoff = if (retentionDays == 0) {
      Long.MAX_VALUE
    } else {
      System.currentTimeMillis() - retentionDays * MILLIS_PER_DAY
    }
    val retained = JSONArray()
    for (index in 0 until events.length()) {
      val event = events.optJSONObject(index) ?: continue
      if (retentionDays > 0 && event.optLong("timestamp", 0L) >= cutoff) {
        retained.put(event)
      }
    }
    if (retained.length() != events.length()) {
      preferences.edit().putString(KEY_EVENTS, retained.toString()).apply()
    }
    return retained
  }

  fun countToday(type: String, excludedPackageName: String? = null): Int {
    val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    return getRecentEvents(MAX_EVENTS, excludedPackageName).count { event ->
      event.type == type &&
        event.result == "success" &&
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(event.timestamp)) == day
    }
  }

  fun shouldBlockDomain(domain: String): Boolean {
    val normalized = domain.trim().lowercase(Locale.US).trimEnd('.')
    if (normalized.isBlank()) return false
    return DEFAULT_NETWORK_DOMAINS.any { normalized == it || normalized.endsWith(".$it") }
  }

  companion object {
    private val learnedRulesLock = Any()
    // Preserve the existing file and compatibility with old service processes.
    @Suppress("DEPRECATION")
    private fun openPreferences(context: Context): SharedPreferences = context.getSharedPreferences(
      PREFERENCES,
      Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS,
    )

    private const val PREFERENCES = "clearscreen_backend"
    private const val KEY_STORAGE_VERSION = "storageSchemaVersion"
    private const val KEY_ONBOARDING_COMPLETED = "onboardingCompleted"
    private const val KEY_MASTER_ENABLED = "masterEnabled"
    private const val KEY_APP_RULES = "appRules"
    private const val KEY_EVENTS = "events"
    private const val CURRENT_STORAGE_VERSION = 1
    const val KEY_STARTUP = "startupEnabled"
    const val KEY_AUTO_UPDATE = "autoUpdateEnabled"
    const val KEY_DEBUG = "debugEnabled"
    const val KEY_SKIP_SPLASH_VIDEO = "skipSplashVideoEnabled"
    const val KEY_CLOSE_POPUP_ADS = "closePopupAdsEnabled"
    const val KEY_CLOSE_FEED_ADS = "closeFeedAdsEnabled"
    private const val KEY_LOG_RETENTION_DAYS = "logRetentionDays"
    private const val KEY_VENDOR_STARTUP_GUIDE_CONFIRMED = "vendorStartupGuideConfirmed"
    private const val KEY_QUICK_COMPONENTS_GUIDE_SEEN = "quickComponentsGuideSeen"
    private const val KEY_ADB_GUIDE_SEEN = "adbGuideSeen"
    private const val KEY_APP_LANGUAGE = "appLanguage"
    const val LANGUAGE_ZH = "zh"
    const val LANGUAGE_EN = "en"
    const val DEFAULT_LOG_RETENTION_DAYS = 7
    private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
    private const val MAX_EVENTS = 5000
    private val LOG_RETENTION_OPTIONS = setOf(0, 1, 7, 30)
    private val LEGACY_DATA_KEYS = setOf(
      KEY_MASTER_ENABLED,
      KEY_APP_RULES,
      KEY_EVENTS,
      KEY_STARTUP,
      KEY_AUTO_UPDATE,
      KEY_DEBUG,
    )

    // These are conservative seed rules for the first local PoC. They are data rules,
    // not UI decoration, and can be replaced by a local rules file later.
    private val DEFAULT_NETWORK_DOMAINS = setOf(
      "doubleclick.net",
      "googlesyndication.com",
      "adnxs.com",
      "adsrvr.org",
      "adservice.google.com",
    )

    /** Reads the saved UI language without constructing a full store. */
    fun readAppLanguage(context: Context): String =
      openPreferences(context).getString(KEY_APP_LANGUAGE, LANGUAGE_ZH)
        ?.takeIf { it == LANGUAGE_EN }
        ?: LANGUAGE_ZH
  }
}
