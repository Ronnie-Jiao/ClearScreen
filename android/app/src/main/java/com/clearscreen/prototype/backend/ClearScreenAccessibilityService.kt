package com.clearscreen.prototype.backend

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.clearscreen.prototype.BuildConfig
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.ArrayDeque
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Accessibility-based ad action detector.
 *
 * The detector deliberately uses a layered approach: explicit action labels and
 * resource ids first, then the surrounding screen/ancestor context, and finally
 * the target geometry. This borrows the useful ideas behind open-source helpers
 * without copying a third-party rules engine or its licensed rule data.
 */
class ClearScreenAccessibilityService : AccessibilityService() {
  private lateinit var store: ClearScreenStore
  private val privacyConsentStore by lazy { ClearScreenPrivacyConsentStore(this) }
  private val handler = Handler(Looper.getMainLooper())
  // ML Kit may dispatch completion callbacks after the service is destroyed.
  // Keep this daemon worker alive long enough to drain them, then let it time out.
  private val ocrExecutor = ThreadPoolExecutor(
    0,
    1,
    OCR_EXECUTOR_KEEP_ALIVE_SECONDS,
    TimeUnit.SECONDS,
    LinkedBlockingQueue(),
    { task -> Thread(task, "clearscreen-ocr").apply { isDaemon = true } },
  ).apply { allowCoreThreadTimeOut(true) }
  private val recognizerLock = Any()
  private var textRecognizer: TextRecognizer? = null
  private var releaseRecognizerWhenIdle = false
  private val ocrRequests = OcrRequestGate()
  private val releaseIdleRecognizer = Runnable { releaseOcrRecognizer() }
  private var screenReceiverRegistered = false
  private val screenReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      when (intent?.action) {
        Intent.ACTION_SCREEN_OFF -> suspendProcessing("screen-off")
        Intent.ACTION_USER_PRESENT -> {
          processingSuspended = false
          handler.removeCallbacks(resumeForegroundScan)
          handler.postDelayed(resumeForegroundScan, INITIAL_FOREGROUND_SCAN_DELAY_MS)
        }
      }
    }
  }
  private val resumeForegroundScan = Runnable { scanCurrentForegroundPackage() }
  private var processingSuspended = false
  private var lastResetReason = "created"
  private var lastEventAt = 0L
  private val actionAttempts = AdActionAttemptGuard()
  private val visualAttempts = AdVisualAttemptGuard()
  private val floatingCloseAttempts = AdVisualAttemptGuard()
  private val adScans = AdScanCoordinator()
  private val eventScans = AdEventCoalescer()
  private var eventScanPosted = false
  private var lastSnapshot: AccessibilitySnapshot? = null
  private var lastSnapshotAt = 0L
  private var lastScanReason = "not-scanned"
  private var lastScanDuration = 0L
  private var scanCount = 0L
  private var lastScanLogAt = 0L
  private val eventScanTick = Runnable {
    eventScanPosted = false
    eventScans.take(SystemClock.uptimeMillis())?.let { event ->
      guardServiceTask("event-scan") { processAccessibilityEvent(event) }
    }
  }
  private var mediaWatch: MediaWatch? = null
  private var observedPlayerPackage: String? = null
  private var observedPlayerVisible = false
  private var lastMediaOcrAt = 0L
  private val mediaWatchTick = object : Runnable {
    override fun run() = guardServiceTask("media-watch") { pollMediaWatch() }
  }
  private var lastActionAt = 0L
  private var adGesturePending = false
  private var lastOcrRequestAt = 0L
  private var pendingStartupOcrPackage: String? = null
  private var lateVisualProbe: LateVisualProbe? = null
  // A failed visual startup tap may have one freshly verified retry.
  private val startupOcrRetries = mutableMapOf<String, StartupOcrRetry>()
  private val startupOcrTick = Runnable {
    val packageName = pendingStartupOcrPackage
    pendingStartupOcrPackage = null
    if (packageName != null && (adScans.isStartup(packageName, SystemClock.uptimeMillis()) || isAppStartup(packageName))) {
      guardServiceTask("startup-ocr") { requestOcrScan(packageName, prioritizeTransientSplash = true) }
    }
  }
  private var pendingSplashSkipRetry: String? = null
  private var lastWifiOcrDiagnosticAt = 0L
  // Bounded stage summaries for every opted-in host; no nodes, images or OCR text.
  private data class WifiDiagnostic(val at: Long, val summary: String)
  private val wifiDiagnostics = linkedMapOf<String, WifiDiagnostic>()
  private val controlRejections = linkedMapOf<String, Int>()
  private var observedForegroundPackage: String? = null
  private var foregroundEntryAt = 0L
  private var startupControlsArmed = false
  private var firstStartupSplash: StartupSplash? = null
  private var visualConfirmationPending = false
  private var visualGeneration = 0L
  private var pendingVisualAction: PendingVisualAction? = null
  @Volatile private var adSdkWindow: AdSdkWindow? = null
  private var calendarWindowClass = ""
  private var calendarWindowId = -1
  private val ocrScreenshotPending: Boolean get() = ocrRequests.busy()
  private var ocrSignatureRetryPending = false
  @Volatile private var serviceDestroyed = false
  internal var adLearning: ClearScreenAdLearning? = null
    private set
  private var privacyPaused = false
  private val permissionProfile by lazy { ClearScreenOemProfile.current() }
  private var settingsPermissionPackage = ""
  private var settingsPermissionWindow = -1
  private var cleanupWindow = -1
  private val cleanupScan: Runnable = Runnable {
    synchronized(ClearScreenPrivacyConsentStore.operationLock) {
      if (serviceDestroyed || !privacyConsentStore.hasCurrentConsent() || !::store.isInitialized) {
        ClearScreenUiCleanup.clear()
      } else if ((getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == false) {
        val root = rootInActiveWindow
        try {
          if (root != null && root.windowId == cleanupWindow &&
            runCatching { windows.none { (it.isActive || it.isFocused) && it.id != root.windowId } }.getOrDefault(false)) {
            ClearScreenUiCleanup.observe(root, store) { bounds -> visualWindowUnobstructed(root, bounds) }
          } else ClearScreenUiCleanup.rejectSample()
        } finally {
          @Suppress("DEPRECATION")
          root?.recycle()
        }
      } else ClearScreenUiCleanup.rejectSample()
    }
    // Keep observing while the user navigates multi-page settings, even when the
    // destination emits no further accessibility events after the first sample.
    if (!serviceDestroyed && ClearScreenUiCleanup.isActive()) {
      handler.removeCallbacks(cleanupScan)
      handler.postDelayed(cleanupScan, 400L)
    }
  }
  private val adbPairingScan: Runnable = Runnable {
    if (serviceDestroyed || !ClearScreenAdbPairingHelper.isActive()) return@Runnable
    // Enforce the per-stage deadline even while the settings page stays silent.
    ClearScreenAdbPairingHelper.tick()
    if (!ClearScreenAdbPairingHelper.isActive()) return@Runnable
    val root = runCatching { rootInActiveWindow }.getOrNull()
    try {
      if (root != null && root.packageName?.toString() == "com.android.settings") {
        ClearScreenAdbPairingHelper.onSettingsWindow(root)
      }
    } finally {
      @Suppress("DEPRECATION")
      root?.recycle()
    }
    // The pairing dialog and the connection endpoint can appear without any new
    // accessibility event, so keep sampling until the attempt ends.
    if (!serviceDestroyed && ClearScreenAdbPairingHelper.isActive()) {
      handler.removeCallbacks(adbPairingScan)
      handler.postDelayed(adbPairingScan, 700L)
    }
  }
  private fun isInputMethodWindow(windowId: Int): Boolean = windowId >= 0 && runCatching {
    windows.any { it.id == windowId && it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
  }.getOrDefault(false)

  private fun settingsPermissionRoot(): AccessibilityNodeInfo? {
    val active = runCatching { rootInActiveWindow }.getOrNull()
    if (active != null && active.windowId == settingsPermissionWindow &&
      active.packageName?.toString() == settingsPermissionPackage) return active
    val activeId = active?.windowId ?: -1
    @Suppress("DEPRECATION")
    active?.recycle()

    // When the keyboard owns the active window, only inspect the original
    // settings application window if no other focused window is in front.
    return runCatching {
      val visible = windows
      if (visible.none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
          (it.id == activeId || it.isActive || it.isFocused) }) return@runCatching null
      val target = visible.singleOrNull {
        it.id == settingsPermissionWindow && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
      } ?: return@runCatching null
      if (visible.any { (it.isActive || it.isFocused) && it.id != target.id &&
          it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return@runCatching null
      val root = target.root ?: return@runCatching null
      if (root.windowId == settingsPermissionWindow && root.packageName?.toString() == settingsPermissionPackage) {
        root
      } else {
        @Suppress("DEPRECATION")
        root.recycle()
        null
      }
    }.getOrNull()
  }

  private val settingsPermissionScan = Runnable {
    if (serviceDestroyed || !privacyConsentStore.hasCurrentConsent()) {
      ClearScreenSettingsObserver.clear()
    } else if (ClearScreenSettingsObserver.isWatching(settingsPermissionPackage)) {
      val root = settingsPermissionRoot()
      try {
        if (root != null) {
          ClearScreenSettingsObserver.observe(root)
        } else ClearScreenSettingsObserver.rejectSample()
      } finally {
        @Suppress("DEPRECATION")
        root?.recycle()
      }
    }
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    serviceDestroyed = false
    processingSuspended = false
    ocrRequests.cancel()
    running = true
    learningService = this
    ClearScreenAccessibilityHealth.connected(this)
    ClearScreenAccessibilityRecovery.onConnected()
    ClearScreenRuntimeService.sync(this)
    if (!screenReceiverRegistered) {
      val filter = IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_USER_PRESENT)
      }
      if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
      else { @Suppress("DEPRECATION") registerReceiver(screenReceiver, filter) }
      screenReceiverRegistered = true
    }
    Log.i(
      TAG,
      "onServiceConnected component=${ComponentName(this, ClearScreenAccessibilityService::class.java).flattenToString()} " +
        "pid=${Process.myPid()}",
    )
    if (ensureConsentAndStore()) {
      handler.postDelayed(resumeForegroundScan, INITIAL_FOREGROUND_SCAN_DELAY_MS)
    }
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null || !ensureConsentAndStore()) return
    lastEventAt = SystemClock.uptimeMillis()
    if (!isScreenReady()) { suspendProcessing("screen-not-ready"); return }
    processingSuspended = false
    adLearning?.onEvent(event)
    ClearScreenAccessibilityHealth.onEvent(this, event)
    val packageName = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
    if (packageName == "com.android.settings" && ClearScreenAdbPairingHelper.isActive()) {
      // The pairing dialog keeps its server alive only while visible, so read
      // the code and port here instead of asking the user to switch apps.
      handler.removeCallbacks(adbPairingScan)
      handler.postDelayed(adbPairingScan, 60L)
      handler.postDelayed(adbPairingScan, 300L)
      handler.postDelayed(adbPairingScan, 900L)
    }
    val windowChanged = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    if (windowChanged && (packageName != applicationContext.packageName ||
        event.className?.toString() == "com.clearscreen.prototype.MainActivity")) {
      val foreground = foregroundRoot()
      try {
        if (foreground?.packageName?.toString() == packageName) {
          observeForeground(packageName)
          if (event.windowId == foreground.windowId) {
            val component = event.className?.toString()?.lowercase(Locale.ROOT)
            adSdkWindow = if (component != null && isAdSplashActivity(component)) {
              AdSdkWindow(packageName, event.windowId)
            } else null
          }
        }
      } finally { @Suppress("DEPRECATION") foreground?.recycle() }
    }
    if (windowChanged && ClearScreenSettingsObserver.hasActiveSession()) {
      ClearScreenSettingsObserver.onForegroundWindow(
        packageName, event.windowId, event.className?.toString().orEmpty(), isInputMethodWindow(event.windowId),
      )
    }
    if (ClearScreenUiCleanup.onForeground(packageName, windowChanged)) {
      adScans.cancel()
      stopMediaWatch()
      clearVisualState()
      handler.removeCallbacks(eventScanTick)
      eventScans.clear()
      eventScanPosted = false
      cleanupWindow = event.windowId
      handler.removeCallbacks(cleanupScan)
      handler.postDelayed(cleanupScan, 80L)
      handler.postDelayed(cleanupScan, 260L)
      handler.postDelayed(cleanupScan, 650L)
      handler.postDelayed(cleanupScan, 1200L)
      return
    }
    if (packageName in permissionProfile.readableSettingsPackages) {
      // Normal ad actions never run in settings. The separately armed cleanup
      // path above handles only one explicitly selected, exact switch.
      if (ClearScreenSettingsObserver.isWatching(packageName) && event.eventType in setOf(
          AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
          AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
          AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
        )) {
        settingsPermissionPackage = packageName
        settingsPermissionWindow = event.windowId
        handler.removeCallbacks(settingsPermissionScan)
        handler.postDelayed(settingsPermissionScan, 80L)
        handler.postDelayed(settingsPermissionScan, 240L)
      }
      return
    }
    if (!isDynamicAdEvent(event.eventType) || packageName == applicationContext.packageName ||
      AdDecisionPolicy.isProtectedPackage(packageName) || ProtectedUiPolicy.isProtectedPackage(packageName)
    ) return
    if (packageName == WifiPromotionRules.CALENDAR_PACKAGE_NAME &&
      event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    ) {
      calendarWindowClass = event.className?.toString().orEmpty()
      calendarWindowId = event.windowId
    }
    val subtreeChanged = event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
      (event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE) != 0
    eventScans.offer(packageName, windowChanged, event.windowId.takeIf { windowChanged || subtreeChanged })
    val urgentWindowTransition = windowChanged && store.isMasterEnabled() &&
      store.getAppRule(packageName).let { it.skipEnabled && !it.whitelist }
    val urgentLearnedTransition = windowChanged && store.getLearnedAdRules().let { rules ->
      (0 until rules.length()).any { rules.optJSONObject(it)?.optString("pkg") == packageName }
    }
    if (urgentWindowTransition || urgentLearnedTransition) {
      handler.removeCallbacks(eventScanTick)
      eventScanPosted = true
      handler.post(eventScanTick)
    } else if (!eventScanPosted) {
      eventScanPosted = true
      val now = SystemClock.uptimeMillis()
      handler.postDelayed(eventScanTick, eventScans.delay(now,
        startup = adScans.isStartup(packageName, now) || isAppStartup(packageName)))
    }
  }

  private fun processAccessibilityEvent(event: AdEventCoalescer.Event) {
    if (!ensureConsentAndStore()) return
    if (adLearning?.blocksReplay == true) { adScans.cancel(); stopMediaWatch(); return }
    if (ClearScreenUiCleanup.isActive()) { adScans.cancel(); return }
    if (!store.isMasterEnabled()) {
      adScans.cancel()
      stopMediaWatch()
      return
    }
    val packageName = event.packageName
    if (mediaWatch != null && !isCurrentForegroundPackage(mediaWatch!!.packageName)) {
      stopMediaWatch()
      observedPlayerVisible = false
    }
    if (!isEligibleForegroundPackage(packageName)) {
      if (isCurrentForegroundPackage(packageName)) adScans.cancel()
      return
    }

    val rule = store.getAppRule(packageName)
    if (!rule.skipEnabled || rule.whitelist) {
      adScans.cancel()
      return
    }

    val now = SystemClock.uptimeMillis()
    observeForeground(packageName)
    if (now - lastActionAt < ACTION_COOLDOWN_MS) return

    val handled = tryHandlePackage(packageName)
    if (handled && adLearning?.replayPending != true) {
      adScans.cancel()
    } else {
      scheduleDynamicAdRetries(packageName, event.windowChanged, startup = event.windowChanged)
      if (!handled) {
        armLateVisualProbe(event, now)
        requestOcrScan(
          packageName,
          prioritizeTransientSplash = event.windowChanged,
        )
        maybeStartMediaWatch(packageName, if (event.windowChanged) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else
          AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
      }
    }
  }

  override fun onInterrupt() {
    adLearning?.stop()
    ClearScreenAccessibilityHealth.invalidate()
    suspendProcessing("interrupted")
  }

  override fun onUnbind(intent: Intent?): Boolean {
    suspendProcessing("unbound")
    adLearning?.stop()
    if (learningService === this) learningService = null
    ClearScreenAccessibilityHealth.disconnected(this)
    handler.removeCallbacks(settingsPermissionScan)
    handler.removeCallbacks(cleanupScan)
    handler.removeCallbacks(adbPairingScan)
    ClearScreenUiCleanup.stop()
    ClearScreenSettingsObserver.clear()
    handler.removeCallbacks(eventScanTick)
    eventScans.clear()
    eventScanPosted = false
    lastSnapshot = null
    wifiDiagnostics.clear()
    clearVisualState()
    calendarWindowClass = ""
    calendarWindowId = -1
    adScans.cancel()
    stopMediaWatch()
    observedPlayerVisible = false
    running = false
    Log.w(TAG, "onUnbind pid=${Process.myPid()}")
    ClearScreenRuntimeService.sync(this)
    return super.onUnbind(intent)
  }

  /** Standard Android shell diagnostics; screen text is opt-in and never written by the app. */
  override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
    writer.println("running=$running consent=${privacyConsentStore.hasCurrentConsent()} scans=$scanCount reason=$lastScanReason scanMs=$lastScanDuration")
    writer.flush()
    if (!privacyConsentStore.hasCurrentConsent() || !::store.isInitialized) return
    writer.println("master=${store.isMasterEnabled()} screenshotPending=$ocrScreenshotPending")
    writer.println("screenReady=${isScreenReady()} suspended=$processingSuspended reset=$lastResetReason " +
      "eventAgeMs=${if (lastEventAt == 0L) -1 else SystemClock.uptimeMillis() - lastEventAt} ocrStalled=${isOcrStalled()}")
    writer.println("learning=${adLearning?.replayDiagnostics().orEmpty()}")
    wifiDiagnostics.forEach { (stage, diagnostic) ->
      writer.println("$stage ageMs=${SystemClock.uptimeMillis() - diagnostic.at} ${diagnostic.summary}")
    }
    val snapshot = lastSnapshot ?: run { writer.println("snapshot=unavailable"); return }
    val packageName = snapshot.packageName
    val rule = store.getAppRule(packageName)
    writer.println("snapshotPackage=$packageName window=${snapshot.windowId} skip=${rule.skipEnabled} excluded=${rule.whitelist} ageMs=${SystemClock.uptimeMillis() - lastSnapshotAt}")
    if (!args.contains("--ad-tree") || packageName != "com.nowcasting.activity") return
    writer.println("nodes=${snapshot.nodes.size} visible=${snapshot.nodes.count { it.isVisible }} signature=${snapshot.signature}")
    snapshot.nodes.filter { it.isVisible }.forEach { node ->
      writer.println("${node.path} id=${node.resourceId} class=${node.className} bounds=${node.bounds} click=${node.node.isClickable} scroll=${node.isScrollable} enabled=${node.isEnabled} label=${node.label.replace('\n', ' ').take(180)}")
    }
  }

  override fun onDestroy() {
    adLearning?.stop()
    if (learningService === this) learningService = null
    serviceDestroyed = true
    ocrRequests.cancel()
    if (screenReceiverRegistered) {
      runCatching { unregisterReceiver(screenReceiver) }
      screenReceiverRegistered = false
    }
    ClearScreenAccessibilityHealth.disconnected(this)
    ClearScreenUiCleanup.stop()
    ClearScreenSettingsObserver.clear()
    Log.w(TAG, "onDestroy pid=${Process.myPid()}")
    handler.removeCallbacksAndMessages(null)
    eventScans.clear()
    lastSnapshot = null
    wifiDiagnostics.clear()
    clearVisualState()
    calendarWindowClass = ""
    calendarWindowId = -1
    actionAttempts.clear()
    adScans.cancel()
    stopMediaWatch()
    observedPlayerVisible = false
    releaseOcrRecognizer()
    // Do not shut down ocrExecutor here: pending ML Kit task listeners are
    // dispatched on it, and rejecting those callbacks can crash the service.
    running = false
    ClearScreenRuntimeService.sync(this)
    super.onDestroy()
  }

  private fun scanCurrentForegroundPackage() {
    guardServiceTask("foreground-scan") { scanCurrentForegroundPackageInternal() }
  }

  private fun scanCurrentForegroundPackageInternal(allowRetryWindow: Boolean = true) {
    if (serviceDestroyed || !isScreenReady() || !ensureConsentAndStore() || !store.isMasterEnabled()) return
    val foreground = foregroundRoot() ?: return
    val packageName = try { foreground.packageName?.toString() }
      finally { @Suppress("DEPRECATION") foreground.recycle() }
    if (packageName == null || !isEligibleForegroundPackage(packageName)) return
    val rule = store.getAppRule(packageName)
    if (!rule.skipEnabled || rule.whitelist) return
    observeForeground(packageName)
    val handled = tryHandlePackage(packageName)
    if (allowRetryWindow && (!handled || adLearning?.replayPending == true)) {
      scheduleDynamicAdRetries(packageName, waitForLateControls = true, startup = true)
    }
    if (!handled) {
      requestOcrScan(packageName, prioritizeTransientSplash = true)
      maybeStartMediaWatch(packageName, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
    }
  }

  private fun tryHandlePackage(
    packageName: String,
    ocrFrame: OcrFrame? = null,
    followUpDepth: Int = 0,
  ): Boolean {
    val startedAt = SystemClock.uptimeMillis()
    scanCount++
    lastScanReason = "checking"
    return try { tryHandlePackageInternal(packageName, ocrFrame, followUpDepth) } finally {
      lastScanDuration = SystemClock.uptimeMillis() - startedAt
      recordWifiDiagnostic(packageName, "scan",
        "reason=$lastScanReason ocr=${ocrFrame != null} ms=$lastScanDuration " +
          "nodes=${lastSnapshot?.takeIf { it.packageName == packageName }?.nodes?.size ?: 0}")
      if (startedAt - lastScanLogAt >= 3_000L) {
        lastScanLogAt = startedAt
        Log.d(TAG, "scan package=$packageName reason=$lastScanReason nodes=${lastSnapshot?.nodes?.size ?: 0} ms=$lastScanDuration")
      }
    }
  }

  private fun rejectScan(reason: String): Boolean { lastScanReason = reason; return false }

  private fun observeForeground(packageName: String) {
    if (observedForegroundPackage == packageName) return
    actionAttempts.clearStartupForPackage(packageName)
    clearVisualState()
    observedForegroundPackage = packageName
    foregroundEntryAt = SystemClock.uptimeMillis()
    val homePackage = runCatching {
      packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
        android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    }.getOrNull()
    startupControlsArmed = packageName != applicationContext.packageName && packageName != homePackage &&
      packageName !in permissionProfile.readableSettingsPackages &&
      !AdDecisionPolicy.isProtectedPackage(packageName) && !ProtectedUiPolicy.isProtectedPackage(packageName)
  }

  private fun isAppStartup(packageName: String): Boolean = startupControlsArmed &&
    observedForegroundPackage == packageName &&
    SystemClock.uptimeMillis() - foregroundEntryAt in 0L..STARTUP_CONTROL_WINDOW_MS

  private fun isAdSplashActivity(component: String): Boolean =
    component in AD_SDK_ACTIVITY_CLASSES ||
      component.contains("splashadactivity") || component.contains("appopenadactivity") ||
      component.contains(".splashad.")

  private fun clearVisualState() {
    adSdkWindow = null
    lateVisualProbe = null
    pendingStartupOcrPackage = null
    startupOcrRetries.clear()
    handler.removeCallbacks(startupOcrTick)
    visualGeneration++
    visualAttempts.clear()
    floatingCloseAttempts.clear()
    visualConfirmationPending = false
    pendingVisualAction = null
    observedForegroundPackage = null
    foregroundEntryAt = 0L
    startupControlsArmed = false
    firstStartupSplash = null
    controlRejections.clear()
  }

  private fun rejectControl(reason: String) {
    controlRejections[reason] = (controlRejections[reason] ?: 0) + 1
  }

  private fun recordWifiDiagnostic(packageName: String, stage: String, summary: String) {
    val prefix = when (packageName) {
      WifiPromotionRules.PACKAGE_NAME -> "wifi"
      WifiPromotionRules.CALENDAR_PACKAGE_NAME -> "calendar"
      else -> "ad." + packageName
    }
    if (!serviceDestroyed &&
      privacyConsentStore.hasCurrentConsent()
    ) {
      val key = "$prefix.$stage"
      wifiDiagnostics.remove(key)
      wifiDiagnostics[key] = WifiDiagnostic(SystemClock.uptimeMillis(), summary)
      while (wifiDiagnostics.size > 80) wifiDiagnostics.remove(wifiDiagnostics.keys.first())
    }
  }

  private fun isUnsafeCaiyunRedirectClickNode(
    node: ScreenNode,
    snapshot: AccessibilitySnapshot,
  ): Boolean {
    if (snapshot.packageName != KNOWN_CAIYUN_INTERSTITIAL_PACKAGE) return false
    val resourceIds = mutableListOf(node.resourceId)
    node.ancestorRegions.mapTo(resourceIds) { it.resourceId }
    clickableTarget(node, snapshot)?.viewIdResourceName?.let(resourceIds::add)
    return resourceIds.any { resourceId ->
      AdCreativeRules.isUnsafeCaiyunInterstitialClickId(snapshot.packageName, resourceId)
    }
  }

  private fun isUnsafeCaiyunRedirectClickTarget(
    target: AccessibilityNodeInfo,
    packageName: String,
  ): Boolean = AdCreativeRules.isUnsafeCaiyunInterstitialClickId(
    packageName, target.viewIdResourceName.orEmpty())

  private fun tryHandlePackageInternal(packageName: String, ocrFrame: OcrFrame?, followUpDepth: Int): Boolean {
    if (serviceDestroyed || !ensureConsentAndStore() || !store.isMasterEnabled()) return rejectScan("disabled")
    if (adLearning?.blocksReplay == true) return rejectScan("learning-selection")
    if (!isEligibleForegroundPackage(packageName)) return rejectScan("foreground-changed")
    val rule = store.getAppRule(packageName)
    if (!rule.skipEnabled || rule.whitelist) return rejectScan("app-excluded")
    if (adGesturePending) return rejectScan("gesture-pending")
    // Keep the overlay's timeout/cancel callbacks responsive while its reader
    // owns the initial capture.
    if (adLearning?.preparingSelection == true) return rejectScan("learning-read")
    pendingVisualAction?.takeIf { it.packageName == packageName }?.let {
      if (SystemClock.uptimeMillis() - it.at <= 4_000L) return rejectScan("visual-action-pending")
      pendingVisualAction = null
      recordWifiDiagnostic(packageName, "result", "mode=visual result=unconfirmed reason=verification-expired")
    }

    val now = SystemClock.uptimeMillis()
    if (now - lastActionAt < ACTION_COOLDOWN_MS) return rejectScan("cooldown")
    val root = findRootForPackage(packageName) ?: return rejectScan("root-unavailable")
    val snapshot = AccessibilitySnapshot.capture(root)
    lastSnapshot = snapshot
    lastSnapshotAt = SystemClock.uptimeMillis()
    if (isProtectedTimeSensitiveSnapshot(root, snapshot)) {
      firstStartupSplash?.ended = true
      return rejectScan("protected-screen")
    }
    observeStartupSplash(snapshot)
    if (hasConfirmedAdSource(snapshot) && adLearning?.tryReplay(packageName) == true) return true
    var action = findAdAction(root, ocrFrame, snapshot) ?: run {
      recordWifiDiagnostic(packageName, "controls", "rejections=" + controlRejections.entries.joinToString(",") { it.key + ":" + it.value })
      return rejectScan("no-candidate")
    }
    if (isUnsafeCaiyunRedirectClickTarget(action.target, packageName)) {
      return rejectScan("unsafe-caiyun-redirect-target")
    }
    if (!action.target.isVisibleToUser || !action.target.isEnabled || !action.target.isClickable ||
      action.target.packageName?.toString() != packageName
    ) return rejectScan("target-unavailable")
    // Re-check the live foreground window before acting on a node collected
    // earlier: a timer, alarm or reminder can interrupt an advertisement.
    val liveRoot = findRootForPackage(packageName) ?: return false
    val liveSnapshot = AccessibilitySnapshot.capture(liveRoot)
    if (isProtectedTimeSensitiveSnapshot(liveRoot, liveSnapshot)) return rejectScan("protected-screen")
    // Unified candidates can be proven entirely by the live accessibility tree.
    // Reclassify their evidence rather than requiring an OCR frame for every
    // native button (which used to veto even a correctly identified control).
    if (action.ruleId == UNIFIED_CONTROL_RULE || action.ruleId == STARTUP_CONTROL_RULE ||
      action.ruleId == CAIYUN_POSTER_CLOSE_RULE ||
      action.ruleId == FLOATING_STRUCTURE_CONTROL_RULE ||
      liveSnapshot.signature != action.screenSignature) {
      val refreshed = findAdAction(liveRoot, ocrFrame, liveSnapshot) ?: return rejectScan("screen-changed")
      if (refreshed.target != action.target || refreshed.targetBounds != action.targetBounds ||
        refreshed.category != action.category || refreshed.ruleId != action.ruleId ||
        refreshed.screenshotRuleKey != action.screenshotRuleKey
      ) return rejectScan("target-changed")
      action = refreshed
    }
    if (!action.target.refresh()) return rejectScan("target-unavailable")
    val refreshedBounds = Rect().also(action.target::getBoundsInScreen)
    if (!action.target.isVisibleToUser || !action.target.isEnabled || !action.target.isClickable ||
      action.target.packageName?.toString() != packageName || action.target.windowId != action.targetWindowId ||
      action.target.viewIdResourceName.orEmpty() != action.targetResourceId ||
      action.target.className?.toString().orEmpty() != action.targetClassName || refreshedBounds != action.targetBounds ||
      readNodeLabels(action.target).map {
        AdSemanticRules.ocrEvidenceLabel(it, action.category == DetectionCategory.SPLASH_VIDEO)
      } != action.targetLabels ||
      isUnsafeCaiyunRedirectClickTarget(action.target, packageName)
    ) return rejectScan("target-changed")
    // Unified actions have already had their local evidence evaluated again on
    // liveSnapshot above. The other rules still require a recognized source.
    val sourceCurrent = when (action.ruleId) {
      UNIFIED_CONTROL_RULE -> true
      STARTUP_CONTROL_RULE -> liveSnapshot.nodes.firstOrNull { it.node == action.target }?.let { owner ->
        startupAdScopes(liveSnapshot, ocrFrame).any { ownsStartupControl(liveSnapshot, it, action.targetBounds, owner) }
      } == true
      else -> hasConfirmedAdSource(liveSnapshot, action.targetBounds, action.target, ocrFrame)
    }
    if (!sourceCurrent) {
      return rejectScan("ad-source-changed")
    }
    if (!isAppProcessingEnabled(packageName) || !isEligibleForegroundPackage(packageName) ||
      !visualWindowUnobstructed(liveRoot, action.targetBounds)) return false
    val fingerprint = action.targetFingerprint(packageName)
    val actionNow = SystemClock.uptimeMillis()
    if (!actionAttempts.tryBegin(fingerprint, actionNow, startup = action.ruleId == STARTUP_CONTROL_RULE)) {
      if (action.allowVerifiedTouchFallback && ocrFrame != null) {
        return tryDispatchVerifiedControlTouch(packageName, action, ocrFrame, followUpDepth)
      }
      return rejectScan("repeat-guard")
    }
    lastActionAt = actionNow
    if (action.ruleId == STARTUP_CONTROL_RULE) {
      action = action.copy(startupTouchDeadlineAt = actionNow + STARTUP_NATIVE_TOUCH_LEASE_MS)
    }
    visualGeneration++
    visualAttempts.clear()
    visualConfirmationPending = false
    // Only click a deliberately identified control. ACTION_DISMISS is exposed by
    // many ordinary dialogs and would close user-required popups even when no ad
    // close button was found.
    adLearning?.onAutomaticAction()
    val clicked = action.target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    lastScanReason = if (clicked) "click-accepted" else "click-rejected"
    recordWifiDiagnostic(packageName, "action",
      "mode=node-click window=${root.windowId} accepted=$clicked touchEvidence=${action.allowVerifiedTouchFallback} rule=${action.ruleId}")
    Log.i(TAG, "ad-action package=$packageName rule=${action.ruleId} window=${root.windowId} bounds=${action.targetBounds} accepted=$clicked")

    if (BuildConfig.DEBUG) {
      Log.d(
        TAG,
        "action=${action.ruleId} score=${action.score} package=$packageName " +
          "label=${action.label} clicked=$clicked",
      )
    }

    if (!clicked) {
      actionAttempts.markIneffective(fingerprint)
      appendActionEvent(packageName, action, "failed", "处理失败")
      if (scheduleStartupNativeTouch(packageName, action, followUpDepth)) return true
      return false
    }

    scheduleActionVerification(packageName, action, ocrFrame, fingerprint, followUpDepth,
      primaryClick = true)
    return true
  }

  /** Keep the selector visible while routing one automatic gesture underneath it. */
  private fun dispatchAdGesture(
    gesture: GestureDescription,
    callback: GestureResultCallback? = null,
    callbackHandler: Handler? = null,
    current: () -> Boolean = { true },
    sourceCurrent: () -> Boolean,
  ): Boolean {
    if (Looper.myLooper() != handler.looper) {
      val finished = java.util.concurrent.CountDownLatch(1)
      val expired = java.util.concurrent.atomic.AtomicBoolean(false)
      var accepted = false
      handler.post {
        try {
          if (!expired.get() && current()) accepted = dispatchAdGesture(
            gesture, callback, callbackHandler, current = { !expired.get() && current() },
            sourceCurrent = sourceCurrent,
          )
        } finally { finished.countDown() }
      }
      val ready = try { finished.await(1_000L, TimeUnit.MILLISECONDS) }
        finally { if (finished.count > 0L) expired.set(true) }
      if (!ready) return false
      return accepted
    }
    if (!current() || adGesturePending || serviceDestroyed || !sourceCurrent()) return false
    val restore = runCatching { adLearning?.passThroughSelectionGesture() }.getOrElse { return false }
    adGesturePending = true
    var restored = false
    fun finish() {
      if (restored) return
      restored = true
      adGesturePending = false
      restore?.invoke()
    }
    val bridge = object : GestureResultCallback() {
      override fun onCompleted(gestureDescription: GestureDescription?) {
        finish()
        if (callbackHandler != null) callbackHandler.post { callback?.onCompleted(gestureDescription) }
        else callback?.onCompleted(gestureDescription)
      }
      override fun onCancelled(gestureDescription: GestureDescription?) {
        finish()
        if (callbackHandler != null) callbackHandler.post { callback?.onCancelled(gestureDescription) }
        else callback?.onCancelled(gestureDescription)
      }
    }
    val accepted = runCatching {
      synchronized(ClearScreenPrivacyConsentStore.operationLock) {
        if (!current() || serviceDestroyed) false else {
          if (adLearning?.blocksReplay != true) adLearning?.onAutomaticAction()
          super.dispatchGesture(gesture, bridge, handler)
        }
      }
    }.getOrDefault(false)
    if (!accepted) finish() else handler.postDelayed({ finish() }, 3_000L)
    return accepted
  }

  /** Touch only the freshly re-identified accessible control, never an OCR-only location. */
  private fun tryDispatchVerifiedControlTouch(
    packageName: String,
    previousAction: DetectionAction,
    frame: OcrFrame,
    followUpDepth: Int,
  ): Boolean {
    val root = findRootForPackage(packageName) ?: return rejectScan("touch-root-unavailable")
    if (!isAppProcessingEnabled(packageName) || !isEligibleForegroundPackage(packageName) ||
      root.packageName?.toString() != packageName || root.windowId != previousAction.targetWindowId ||
      screenshotDisplayBounds() != frame.displayBounds
    ) return rejectScan("touch-window-changed")
    val snapshot = AccessibilitySnapshot.capture(root)
    val currentEvidence = if (previousAction.ruleId == STARTUP_CONTROL_RULE) {
      isAppStartup(packageName) && isOcrWindowCurrent(frame, snapshot) &&
        startupTargetMatchesFrame(frame, snapshot, previousAction.touchEvidenceScope)
    } else isOcrScopeCurrent(frame, snapshot, previousAction.touchEvidenceScope)
    if (!currentEvidence ||
      snapshot.nodes.any { it.isVisible && (it.isPassword || (it.isEditable && it.isFocused)) }
    ) return rejectScan("touch-evidence-stale")
    val action = findAdAction(root, frame, snapshot) ?: return rejectScan("touch-candidate-changed")
    val fingerprint = action.targetFingerprint(packageName)
    if (!action.allowVerifiedTouchFallback || action.target != previousAction.target ||
      fingerprint != previousAction.targetFingerprint(packageName) ||
      !frame.displayBounds.contains(action.targetBounds)
    ) return rejectScan("touch-target-changed")
    val now = SystemClock.uptimeMillis()
    if (!actionAttempts.tryBeginTouchFallback(fingerprint, now)) return rejectScan("repeat-guard")

    return dispatchVerifiedControlTouch(packageName, action, fingerprint, followUpDepth, ocrFrame = frame)
  }

  /** One short-lived continuation of a native startup control that did not respond. */
  private fun ownsStartupNativeTouch(packageName: String, action: DetectionAction): Boolean =
    action.ruleId == STARTUP_CONTROL_RULE && action.startupSessionAt == foregroundEntryAt &&
      observedForegroundPackage == packageName && startupControlsArmed &&
      SystemClock.uptimeMillis() <= action.startupTouchDeadlineAt

  private fun scheduleStartupNativeTouch(
    packageName: String, action: DetectionAction, followUpDepth: Int,
  ): Boolean {
    if (!ownsStartupNativeTouch(packageName, action) || followUpDepth >= MAX_ACTION_FOLLOW_UPS) return false
    val delay = (ACTION_COOLDOWN_MS - (SystemClock.uptimeMillis() - lastActionAt)).coerceAtLeast(0L)
    handler.postDelayed({
      guardServiceTask("startup-native-touch") {
        if (!ownsStartupNativeTouch(packageName, action) || !isAppProcessingEnabled(packageName) ||
          !isEligibleForegroundPackage(packageName)) {
          recordWifiDiagnostic(packageName, "startup-touch", "state=cancelled reason=session-unavailable")
          return@guardServiceTask
        }
        if (!tryDispatchStartupNativeTouch(packageName, action, followUpDepth + 1)) {
          recordWifiDiagnostic(packageName, "startup-touch", "state=stopped reason=$lastScanReason")
          if (isAppStartup(packageName)) {
            requestOcrScan(packageName, followUpDepth = followUpDepth + 1, prioritizeTransientSplash = true)
          }
        }
      }
    }, delay)
    recordWifiDiagnostic(packageName, "startup-touch", "state=queued delayMs=$delay")
    return true
  }

  private fun tryDispatchStartupNativeTouch(
    packageName: String, previousAction: DetectionAction, followUpDepth: Int,
  ): Boolean {
    if (!ownsStartupNativeTouch(packageName, previousAction) || !isAppProcessingEnabled(packageName) ||
      !isEligibleForegroundPackage(packageName) || adGesturePending) return false
    val root = findRootForPackage(packageName) ?: return false
    if (root.windowId != previousAction.targetWindowId) return rejectScan("startup-touch-window-changed")
    val snapshot = AccessibilitySnapshot.capture(root)
    if (isProtectedTimeSensitiveSnapshot(root, snapshot)) return rejectScan("protected-screen")
    val action = findStartupControl(snapshot, null, ownedAction = previousAction)
      ?: return rejectScan("startup-touch-control-changed")
    if (!action.target.refresh()) return rejectScan("target-unavailable")
    val bounds = Rect().also(action.target::getBoundsInScreen)
    if (!action.target.isVisibleToUser || !action.target.isEnabled || !action.target.isClickable ||
      action.target.isCheckable || action.target.isEditable || action.target.isPassword ||
      action.target.windowId != previousAction.targetWindowId || bounds != action.targetBounds ||
      action.target.packageName?.toString() != packageName ||
      action.target.viewIdResourceName.orEmpty() != previousAction.targetResourceId ||
      action.target.className?.toString().orEmpty() != previousAction.targetClassName ||
      readNodeLabels(action.target).map { AdSemanticRules.ocrEvidenceLabel(it, true) } != previousAction.targetLabels ||
      !visualWindowUnobstructed(root, bounds) || !ownsStartupNativeTouch(packageName, previousAction)
    ) return rejectScan("startup-touch-control-changed")
    val fingerprint = action.targetFingerprint(packageName)
    if (!actionAttempts.tryBeginTouchFallback(fingerprint, SystemClock.uptimeMillis())) return rejectScan("repeat-guard")
    recordWifiDiagnostic(packageName, "startup-touch", "state=revalidated source=native")
    return dispatchVerifiedControlTouch(packageName, action, fingerprint, followUpDepth,
      current = { ownsStartupNativeTouch(packageName, previousAction) })
  }

  private fun dispatchVerifiedControlTouch(
    packageName: String, action: DetectionAction, fingerprint: String, followUpDepth: Int,
    ocrFrame: OcrFrame? = null,
    current: () -> Boolean = { true },
  ): Boolean {
    // Some SDK controls accept ACTION_CLICK but only dismiss on a touch event.
    // This fallback has a separate one-shot budget and is a short tap, not a swipe/long press.
    lastActionAt = SystemClock.uptimeMillis()
    val path = Path().apply {
      moveTo(action.targetBounds.exactCenterX(), action.targetBounds.exactCenterY())
      lineTo(action.targetBounds.exactCenterX() + 1f, action.targetBounds.exactCenterY())
    }
    val gesture = GestureDescription.Builder()
      .addStroke(GestureDescription.StrokeDescription(path, 0L, OCR_SKIP_GESTURE_DURATION_MS))
      .build()
    val dispatched = runCatching {
      dispatchAdGesture(gesture, object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
          if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName)) return
          scheduleActionVerification(packageName, action, ocrFrame, fingerprint, followUpDepth,
            primaryClick = false)
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
          if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName)) return
          recordWifiDiagnostic(packageName, "result", "mode=verified-touch result=cancelled")
          appendActionEvent(packageName, action, "failed", "控件触摸未完成")
        }
      }, current = {
        current() && isAppProcessingEnabled(packageName) && isEligibleForegroundPackage(packageName) &&
          currentForegroundWindowId() == action.targetWindowId
      }, sourceCurrent = {
        if (action.ruleId == STARTUP_CONTROL_RULE) {
          canActOnAdSource(packageName, action.targetWindowId, action.targetBounds, action.target) { _, snapshot ->
            val liveAction = findStartupControl(snapshot, ocrFrame, ownedAction = action)
            liveAction != null && liveAction.target == action.target && liveAction.targetBounds == action.targetBounds
          }
        } else if (action.ruleId == UNIFIED_CONTROL_RULE) {
          canActOnAdSource(packageName, action.targetWindowId, action.targetBounds, action.target, ocrFrame) { root, snapshot ->
            val liveAction = findAdAction(root, ocrFrame, snapshot)
            liveAction?.ruleId == UNIFIED_CONTROL_RULE && liveAction.target == action.target &&
              liveAction.targetBounds == action.targetBounds && liveAction.allowVerifiedTouchFallback &&
              liveAction.screenshotRuleKey == action.screenshotRuleKey
          }
        } else {
          canActOnAdSource(packageName, action.targetWindowId, action.targetBounds, action.target, ocrFrame)
        }
      })
    }.getOrDefault(false)
    lastScanReason = if (dispatched) "verified-touch-dispatched" else "verified-touch-rejected"
    recordWifiDiagnostic(packageName, "action",
      "mode=verified-touch window=${action.targetWindowId} accepted=$dispatched rule=${action.ruleId}")
    Log.i(TAG, "ad-action package=$packageName rule=${action.ruleId} window=${action.targetWindowId} " +
      "bounds=${action.targetBounds} mode=verified-touch-fallback accepted=$dispatched")
    if (!dispatched) appendActionEvent(packageName, action, "failed", "控件触摸未能发送")
    return dispatched
  }

  private fun scheduleActionVerification(
    packageName: String,
    action: DetectionAction,
    ocrFrame: OcrFrame?,
    fingerprint: String,
    followUpDepth: Int,
    primaryClick: Boolean,
  ) {
    // performAction(true) only means that Android accepted the request. Verify
    // the same target shortly afterwards so a stale/non-operational node does
    // not inflate the success counter.
    handler.postDelayed({
      if (!ensureConsentAndStore() || !store.isMasterEnabled()) return@postDelayed
      if (action.ruleId == STARTUP_CONTROL_RULE && action.startupSessionAt != foregroundEntryAt) {
        appendActionEvent(packageName, action, "pending", "前台已变化，关闭结果未确认")
        return@postDelayed
      }
      if (adLearning?.preparingSelection == true) {
        appendActionEvent(packageName, action, "pending", "关闭结果未确认")
        return@postDelayed
      }
      if (!isEligibleForegroundPackage(packageName)) {
        appendActionEvent(packageName, action, "failed", "前台已切换，关闭结果未确认")
        return@postDelayed
      }
      val currentRoot = findRootForPackage(packageName)
      if (currentRoot == null) {
        appendActionEvent(packageName, action, "failed", "页面不可读取，关闭结果未确认")
        return@postDelayed
      }
      if (currentRoot.windowId != action.targetWindowId) {
        recordWifiDiagnostic(packageName, "result", "result=unconfirmed reason=window-changed")
        appendActionEvent(packageName, action, "pending", "窗口已变化，关闭结果未确认")
        return@postDelayed
      }
      val currentSnapshot = AccessibilitySnapshot.capture(currentRoot)
      val currentAction = findAdAction(currentRoot, ocrFrame, currentSnapshot)
      // OCR evidence expires quickly. Its absence is not proof that the target
      // disappeared: refresh the actual node as well before counting success.
      val targetStillVisible = runCatching {
        action.target.refresh() && action.target.isVisibleToUser &&
          action.target.packageName?.toString() == packageName &&
          action.target.windowId == currentRoot.windowId
      }.getOrDefault(false)
      // SDKs can replace an accessible node without removing its visual control.
      // A new node at the same control identity is not proof that the ad closed.
      val replacementStillVisible = currentSnapshot.nodes.any { node ->
        node.isVisible && node.node.isClickable && node.bounds == action.targetBounds &&
          node.resourceId == action.targetResourceId.lowercase(Locale.ROOT) &&
          node.className == action.targetClassName.lowercase(Locale.ROOT)
      }
      val stillPresent = targetStillVisible || replacementStillVisible ||
        currentAction?.targetFingerprint(packageName) == fingerprint
      recordWifiDiagnostic(packageName, "result",
        "mode=${if (primaryClick) "node-click" else "verified-touch"} window=${currentRoot.windowId} targetStillPresent=$stillPresent")
      if (stillPresent) {
        // Failure belongs to the attempted control, not to the OCR evidence that
        // happened to exist at dispatch. Fresh OCR may authorize the fallback later.
        actionAttempts.markIneffective(fingerprint)
        appendActionEvent(packageName, action, "failed", "动作未生效")
        if (primaryClick && scheduleStartupNativeTouch(packageName, action, followUpDepth)) return@postDelayed
      } else if (action.ruleId == UNIFIED_CONTROL_RULE && currentSnapshot.nodes.any { peer ->
          peer.isVisible && (peer.path == action.touchEvidenceScope ||
            AdDecisionPolicy.isDescendantOf(peer.path, action.touchEvidenceScope)) &&
            (AdControlEvidenceRules.isAdContainer(peer.resourceId) ||
              peer.controlLabels.any(AdControlEvidenceRules::isAdBadge) ||
              (isVisualCreativeNode(peer) && ocrFrame?.nodeStates?.get(peer.path)?.bounds == peer.bounds.toBox()))
        }) {
        appendActionEvent(packageName, action, "pending", "关闭结果未确认")
      } else {
        appendActionEvent(packageName, action, "success", action.successText)
      }
      // Popups can expose an end card or another inline ad without a new event.
      // A stuck control stays reserved. Only a freshly OCR-verified control may
      // consume its single touch fallback on a later scan.
      if (followUpDepth < MAX_ACTION_FOLLOW_UPS) {
        val needsFreshSkipFrame = stillPresent && primaryClick && (
          action.allowVerifiedTouchFallback ||
            action.category == DetectionCategory.SPLASH_VIDEO
          )
        val followUpDelay = if (needsFreshSkipFrame) {
          // Do not spend another fixed delay rescanning without the OCR needed
          // for the fallback; request a fresh frame as soon as the throttle permits.
          val interval = if (action.ruleId == STARTUP_CONTROL_RULE && isAppStartup(packageName)) {
            STARTUP_OCR_MIN_INTERVAL_MS
          } else OCR_MIN_INTERVAL_MS
          (interval - (SystemClock.uptimeMillis() - lastOcrRequestAt)).coerceAtLeast(0L)
        } else POST_ACTION_RESCAN_DELAY_MS
        handler.postDelayed(followUp@{
          if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName) ||
            !isCurrentForegroundPackage(packageName)
          ) return@followUp
          if (needsFreshSkipFrame || !tryHandlePackage(packageName, followUpDepth = followUpDepth + 1)) {
            requestOcrScan(packageName, followUpDepth = followUpDepth + 1)
          }
        }, followUpDelay)
      }
    }, if (action.ruleId == STARTUP_CONTROL_RULE) 250L else ACTION_VERIFY_DELAY_MS)
  }

  private fun scheduleDynamicAdRetries(
    packageName: String, waitForLateControls: Boolean = false, startup: Boolean = false,
  ) {
    val root = findRootForPackage(packageName) ?: return
    val extend = waitForLateControls || adLearning?.replayPending == true || adLearning?.preparingSelection == true ||
      snapshotForHints(root).let { trackedStartupSplash(it) != null || hasPendingAdUi(it) }
    val ticket = adScans.begin(
      packageName, root.windowId, SystemClock.uptimeMillis(),
      // A replay already owns a fresh, guarded tree read. Do not make its
      // completion wait behind another full snapshot on the handler thread.
      waitForLateControls = extend,
      startup = startup,
    ) ?: return
    postNextAdScan(ticket)
  }

  private fun postNextAdScan(ticket: AdScanCoordinator.Ticket) {
    val delay = adScans.nextDelay(ticket, SystemClock.uptimeMillis()) ?: return
    handler.postDelayed({ guardServiceTask("retry-scan") { runDynamicAdRetry(ticket) } }, delay)
  }

  private fun hasPendingAdUi(snapshot: AccessibilitySnapshot): Boolean =
    snapshot.nodes.any { node ->
      node.isVisible && (AdSemanticRules.selectSkipLabel(node.controlLabels) != null ||
        AdSemanticRules.selectCloseLabel(node.controlLabels) != null ||
        hasGenericCloseResourceId(node.resourceId) || isExplicitAdBadge(node.compactLabel) ||
        (node.node.isClickable && node.controlLabels.all(AdSemanticRules::isNeutralControlLabel) &&
          isIndependentCloseTarget(node.bounds, snapshot.rootBounds) &&
          node.ancestorRegions.any { region ->
            (isPotentialFeedCard(region, node.bounds, node.bounds, snapshot.rootBounds) &&
              (isCloseAtCardEdge(node, node.bounds, region.bounds, adSpecificClose = false) ||
                node.bounds.centerX() >= region.bounds.left + region.bounds.width() * 0.82)) ||
              isPotentialOcrAdBanner(region, snapshot.rootBounds, node.bounds)
          }))
    } || hasLargeSplashCreative(snapshot) || structuredFloatingLayers(snapshot).isNotEmpty()

  /** One discovery frame for a late surface change, plus the regular confirmation if a candidate is found. */
  private fun armLateVisualProbe(event: AdEventCoalescer.Event, scanStartedAt: Long) {
    val windowId = event.visualChangeWindowId ?: return
    val packageName = event.packageName
    if (!startupControlsArmed || isAppStartup(packageName)) return
    val snapshot = lastSnapshot?.takeIf {
      lastSnapshotAt >= scanStartedAt && it.packageName == packageName && it.windowId == windowId
    } ?: return
    val now = SystemClock.uptimeMillis()
    if (lateVisualProbe?.let {
        it.packageName == packageName && it.windowId == windowId && now - it.startedAt < LATE_VISUAL_PROBE_INTERVAL_MS
      } == true
    ) return
    if (!event.windowChanged && snapshot.nodes.none { node ->
        node.isVisible && (isOverlayLayer(node) || node.className.contains("webview") ||
          node.className.contains("surfaceview") || node.className.contains("textureview")) &&
          node.bounds.width() >= snapshot.rootBounds.width() * 0.28 &&
          node.bounds.height() >= snapshot.rootBounds.height() * 0.12
      }
    ) return
    lateVisualProbe = LateVisualProbe(packageName, windowId, now)
  }

  private fun availableLateVisualProbe(packageName: String, windowId: Int): LateVisualProbe? =
    lateVisualProbe?.takeIf {
      it.packageName == packageName && it.windowId == windowId && !it.captured &&
        SystemClock.uptimeMillis() - it.startedAt in 0L..LATE_VISUAL_PROBE_WINDOW_MS
    }

  private fun snapshotForHints(root: AccessibilityNodeInfo): AccessibilitySnapshot =
    lastSnapshot?.takeIf { it.packageName == root.packageName?.toString() && it.windowId == root.windowId &&
      SystemClock.uptimeMillis() - lastSnapshotAt <= 500L
    } ?: AccessibilitySnapshot.capture(root)

  private fun isEligibleAdPackage(packageName: String): Boolean =
    isScreenReady() && !ClearScreenUiCleanup.isActive() && packageName.isNotBlank() && packageName != applicationContext.packageName &&
      packageName !in permissionProfile.readableSettingsPackages &&
      !AdDecisionPolicy.isProtectedPackage(packageName) &&
      !ProtectedUiPolicy.isProtectedPackage(packageName)

  private fun isEligibleForegroundPackage(packageName: String): Boolean =
    isEligibleAdPackage(packageName) && isCurrentForegroundPackage(packageName)

  private fun maybeStartMediaWatch(packageName: String, eventType: Int) {
    if (adLearning?.preparingSelection == true) return
    if (!ensureConsentAndStore() || !store.isSettingEnabled(ClearScreenStore.KEY_SKIP_SPLASH_VIDEO, true) ||
      !isEligibleForegroundPackage(packageName) || mediaWatch?.packageName == packageName
    ) return
    val root = findRootForPackage(packageName) ?: return
    val snapshot = snapshotForHints(root)
    val playerVisible = hasPlayerSurface(snapshot)
    val playerEntry = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
      (playerVisible && (observedPlayerPackage != packageName || !observedPlayerVisible))
    observedPlayerPackage = packageName
    observedPlayerVisible = playerVisible
    if (!AdDecisionPolicy.shouldMonitorMedia(
        hasVideoAdCue = hasVideoAdCue(snapshot),
        hasPlayerSurface = playerVisible,
        playerEntry = playerEntry,
      )
    ) return
    val now = SystemClock.uptimeMillis()
    mediaWatch = MediaWatch(packageName, now + MEDIA_WATCH_MAX_MS)
    lastMediaOcrAt = now
    handler.removeCallbacks(mediaWatchTick)
    handler.postDelayed(mediaWatchTick, MEDIA_WATCH_INTERVAL_MS)
  }

  private fun pollMediaWatch() {
    val watch = mediaWatch ?: return
    val now = SystemClock.uptimeMillis()
    if (serviceDestroyed || !ensureConsentAndStore() || !store.isMasterEnabled() ||
      !store.isSettingEnabled(ClearScreenStore.KEY_SKIP_SPLASH_VIDEO, true) ||
      !isEligibleForegroundPackage(watch.packageName) ||
      !store.getAppRule(watch.packageName).let { it.skipEnabled && !it.whitelist } ||
      now >= watch.deadlineAt
    ) {
      stopMediaWatch()
      return
    }
    if (adLearning?.preparingSelection == true) {
      if (mediaWatch === watch) handler.postDelayed(mediaWatchTick, MEDIA_WATCH_INTERVAL_MS)
      return
    }
    val root = findRootForPackage(watch.packageName) ?: run { stopMediaWatch(); return }
    val snapshot = AccessibilitySnapshot.capture(root)
    val playerVisible = hasPlayerSurface(snapshot)
    observedPlayerVisible = playerVisible
    if (!hasVideoAdCue(snapshot) && !playerVisible) {
      stopMediaWatch()
      return
    }
    val handled = tryHandlePackage(watch.packageName)
    if (!handled && now - lastMediaOcrAt >= MEDIA_WATCH_OCR_INTERVAL_MS) {
      lastMediaOcrAt = now
      requestOcrScan(watch.packageName)
    }
    if (mediaWatch === watch) handler.postDelayed(mediaWatchTick, MEDIA_WATCH_INTERVAL_MS)
  }

  private fun stopMediaWatch() {
    mediaWatch = null
    handler.removeCallbacks(mediaWatchTick)
  }

  private fun hasVideoAdCue(snapshot: AccessibilitySnapshot): Boolean =
    snapshot.nodes.any { node ->
      node.isVisible && (
        hasVideoAdSignal(node.label) || isCountdownSkipLabel(node.compactLabel) ||
          VIDEO_AD_RESOURCE_MARKERS.any(node.resourceId::contains)
        )
    }

  private fun hasPlayerSurface(snapshot: AccessibilitySnapshot): Boolean =
    snapshot.nodes.any { node ->
      node.isVisible && node.ancestorRegions.none { region ->
        isScrollingRegion(region)
      } && (node.className.contains("surfaceview") || node.className.contains("textureview") ||
        PLAYER_RESOURCE_MARKERS.any(node.resourceId::contains))
    }

  private fun isAppProcessingEnabled(packageName: String, allowPendingReplay: Boolean = false): Boolean =
    adLearning?.blocksReplay != true && (allowPendingReplay || adLearning?.replayPending != true) &&
      (allowPendingReplay || adLearning?.preparingSelection != true) &&
      !ClearScreenUiCleanup.isActive() && !serviceDestroyed && ::store.isInitialized && store.isMasterEnabled() &&
      store.getAppRule(packageName).let { it.skipEnabled && !it.whitelist }

  private fun isOcrWindowCurrent(frame: OcrFrame, snapshot: AccessibilitySnapshot): Boolean =
    frame.packageName == snapshot.packageName && frame.windowId == snapshot.windowId &&
      frame.rootBounds == snapshot.rootBounds &&
      SystemClock.uptimeMillis() - frame.capturedAt <= OCR_FRAME_MAX_AGE_MS

  /**
   * The confirmed China Mobile splash countdown mutates nodes while screenshot
   * content remains on the same window. Keep strict window identity and a short
   * image age; the complete campaign/skip evidence is checked before any gesture.
   */
  private fun isMobileSplashOcrCurrent(frame: OcrFrame, snapshot: AccessibilitySnapshot): Boolean =
    frame.packageName == MOBILE_TRAFFIC_CARD_PACKAGE && isOcrWindowCurrent(frame, snapshot) &&
      SystemClock.uptimeMillis() - frame.capturedAt <= MOBILE_OCR_MAX_ACTION_AGE_MS

  /**
   * Ready countdowns and the page beneath a motion ad can update during OCR.
   * A complete, very fresh motion-ad scene or a bounded skip on a disclosed
   * splash can supply scene evidence; other pages keep the scoped tree match.
   */
  private fun isSkipOcrEvidenceCurrent(frame: OcrFrame, snapshot: AccessibilitySnapshot): Boolean =
    isOcrScopeCurrent(frame, snapshot, "0") ||
      (snapshot.packageName == MOBILE_TRAFFIC_CARD_PACKAGE && isMobileSplashOcrCurrent(frame, snapshot)) ||
      hasCurrentMotionSplashEvidence(frame, snapshot)

  private fun hasCurrentMotionSplashEvidence(frame: OcrFrame, snapshot: AccessibilitySnapshot): Boolean {
    val age = SystemClock.uptimeMillis() - frame.capturedAt
    if (!isOcrWindowCurrent(frame, snapshot) || age !in 0L..MOTION_SPLASH_OCR_MAX_ACTION_AGE_MS) return false
    return frame.controlText.any { line ->
        val remaining = AdSemanticRules.readySkipCountdownMillis(line.text)
        // Never loosen tree matching using a countdown that could already have
        // expired. Without a counter, only a sub-second scene is eligible.
        val beforeExpiry = if (remaining != null) age + 150L < remaining else age <= 500L
        beforeExpiry &&
        isSkipOcrLabel(line.compactText) && !AdSemanticRules.hasPendingSkipHint(listOf(line.text)) &&
          AdCreativeRules.hasMotionRedirectSplashComposition(
            frame.compositionText, line.screenBounds.toBox(), snapshot.rootBounds.toBox(),
          )
      }
  }

  private fun isOcrScopeCurrent(frame: OcrFrame, snapshot: AccessibilitySnapshot, path: String): Boolean {
    if (!isOcrWindowCurrent(frame, snapshot)) return false
    fun inScope(nodePath: String): Boolean = nodePath == path || AdDecisionPolicy.isDescendantOf(nodePath, path)
    val captured = frame.nodeStates.filterKeys(::inScope)
    return captured.isNotEmpty() && captured == snapshot.ocrNodeStates.filterKeys(::inScope)
  }

  private fun visualCloseTargets(snapshot: AccessibilitySnapshot): List<Rect> = snapshot.nodes.asSequence()
    .filter { node ->
      node.isVisible && node.isEnabled && node.node.isClickable &&
        AdControlEvidenceRules.isIndependentControl(node.bounds.toBox(), node.bounds.toBox(),
          snapshot.rootBounds.toBox(), snapshot.rootBounds.toBox(), resources.displayMetrics.density.toDouble(), false) &&
        node.bounds.width() <= 96 * resources.displayMetrics.density &&
        node.bounds.height() <= 96 * resources.displayMetrics.density &&
        (node.controlLabels.all(AdSemanticRules::isNeutralControlLabel) ||
          AdSemanticRules.selectCloseLabel(node.controlLabels) != null || hasGenericCloseResourceId(node.resourceId))
    }
    .filterNot { isUnsafeCaiyunRedirectClickNode(it, snapshot) }
    .sortedWith(compareByDescending<ScreenNode> { hasGenericCloseResourceId(it.resourceId) }
      .thenByDescending { isNearPopupEdge(it.bounds, snapshot.rootBounds) })
    .map { Rect(it.bounds) }
    .distinct()
    .take(40)
    .toList()

  private fun findVisualCloseGlyphs(bitmap: Bitmap, targets: List<Rect>, display: Rect): List<OcrLine> =
    targets.mapNotNull { target ->
      if (!display.contains(target)) return@mapNotNull null
      val pixelBounds = Rect(
        ((target.left - display.left).toLong() * bitmap.width / display.width()).toInt(),
        ((target.top - display.top).toLong() * bitmap.height / display.height()).toInt(),
        ((target.right - display.left).toLong() * bitmap.width / display.width()).toInt(),
        ((target.bottom - display.top).toLong() * bitmap.height / display.height()).toInt(),
      )
      val glyph = AdCloseIconDetector.findX(bitmap, pixelBounds) ?: return@mapNotNull null
      val bounds = mapOcrBounds(glyph, bitmap.width, bitmap.height, display) ?: return@mapNotNull null
      OcrLine("×", "×", bounds)
    }

  private fun findOcrCloseGlyphs(
    bitmap: Bitmap, controls: List<OcrLine>, display: Rect, root: Rect,
  ): List<OcrLine> = controls.asSequence().filter {
    StartupControlRules.label(listOf(it.text))?.kind == AdSemanticRules.ControlKind.GLYPH &&
      AdControlEvidenceRules.isIndependentControl(it.screenBounds.toBox(), it.screenBounds.toBox(),
        root.toBox(), root.toBox(), resources.displayMetrics.density.toDouble(), true)
  }.distinctBy { it.screenBounds }.take(12).mapNotNull { line ->
    val pixels = Rect(
      ((line.screenBounds.left - display.left).toLong() * bitmap.width / display.width()).toInt(),
      ((line.screenBounds.top - display.top).toLong() * bitmap.height / display.height()).toInt(),
      ((line.screenBounds.right - display.left).toLong() * bitmap.width / display.width()).toInt(),
      ((line.screenBounds.bottom - display.top).toLong() * bitmap.height / display.height()).toInt(),
    )
    val padding = maxOf(pixels.width(), pixels.height()) / 2
    pixels.inset(-padding, -padding)
    if (!pixels.intersect(0, 0, bitmap.width, bitmap.height)) return@mapNotNull null
    val glyph = AdCloseIconDetector.findX(bitmap, pixels) ?: return@mapNotNull null
    val bounds = mapOcrBounds(glyph, bitmap.width, bitmap.height, display) ?: return@mapNotNull null
    OcrLine("×", "×", bounds)
  }.toList()

  private fun scheduleOcrIdentityRetry(packageName: String, followUpDepth: Int) {
    if (ocrSignatureRetryPending) return
    ocrSignatureRetryPending = true
    handler.postDelayed({
      ocrSignatureRetryPending = false
      if (ensureConsentAndStore() && isCurrentForegroundPackage(packageName)) {
        requestOcrScan(packageName, retryOnSignatureMismatch = false, followUpDepth = followUpDepth,
          prioritizeTransientSplash = true)
      }
    }, OCR_SIGNATURE_RETRY_DELAY_MS)
  }

  private fun requestOcrScan(
    packageName: String,
    retryOnSignatureMismatch: Boolean = true,
    followUpDepth: Int = 0,
    prioritizeTransientSplash: Boolean = false,
    confirmVisualTarget: Boolean = false,
  ) {
    ocrRequests.expire(SystemClock.uptimeMillis())
    if (serviceDestroyed || !ensureConsentAndStore() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
    if (!isAppProcessingEnabled(packageName)) return
    if (!isEligibleForegroundPackage(packageName)) return
    if (ocrSignatureRetryPending && retryOnSignatureMismatch && !prioritizeTransientSplash) return
    if (!store.isSettingEnabled(ClearScreenStore.KEY_SKIP_SPLASH_VIDEO, true) &&
      !store.isSettingEnabled(ClearScreenStore.KEY_CLOSE_POPUP_ADS, true) &&
      !store.isSettingEnabled(ClearScreenStore.KEY_CLOSE_FEED_ADS, true)
    ) return

    val now = SystemClock.uptimeMillis()
    val startup = adScans.isStartup(packageName, now) || isAppStartup(packageName)
    val urgentTransientSplash = prioritizeTransientSplash || startup
    if (ocrScreenshotPending) {
      // Keep only the newest eligible startup request. The in-flight task owns
      // its bitmap until completion; it must not make a new foreground wait for
      // the next unrelated accessibility event.
      if (startup) queueStartupOcr(packageName)
      return
    }
    val minimumInterval = when {
      confirmVisualTarget -> 650L
      urgentTransientSplash -> STARTUP_OCR_MIN_INTERVAL_MS
      else -> OCR_MIN_INTERVAL_MS
    }
    val throttleRemaining = minimumInterval - (now - lastOcrRequestAt)
    if (throttleRemaining > 0L) {
      if (startup) queueStartupOcr(packageName, throttleRemaining)
      return
    }
    val beforeCapture = captureOcrEvidence(packageName, confirmVisualTarget) ?: return
    val rootBounds = beforeCapture.rootBounds
    val displayBounds = screenshotDisplayBounds() ?: return
    if (!hasUsableBounds(rootBounds)) return
    val closeTargets = beforeCapture.closeTargets

    // Tree capture can itself take time. Throttle from the screenshot request,
    // not the earlier decision to read its evidence.
    lastOcrRequestAt = SystemClock.uptimeMillis()
    val request = ocrRequests.begin(SystemClock.uptimeMillis()) ?: return
    handler.removeCallbacks(releaseIdleRecognizer)
    recordWifiDiagnostic(packageName, "ocr-request",
      "window=${beforeCapture.windowId} nodes=${beforeCapture.nodeCount} smallTargets=${closeTargets.size} " +
        "startup=$startup minIntervalMs=$minimumInterval")
    val ocrRequestStartedAt = SystemClock.uptimeMillis()
    handler.postDelayed({
      if (ocrRequests.expire(SystemClock.uptimeMillis())) {
        ClearScreenAccessibilityHealth.invalidate()
        releaseOcrRecognizer()
        recordWifiDiagnostic(packageName, "ocr-result", "reason=timeout")
      }
    }, 8_100L)
    try {
      takeScreenshot(
        Display.DEFAULT_DISPLAY,
        ocrExecutor,
        object : TakeScreenshotCallback {
          override fun onSuccess(screenshot: ScreenshotResult) {
            val capturedAt = SystemClock.uptimeMillis()
            val capturedUptime = SystemClock.uptimeMillis()
            val hardwareBuffer = screenshot.hardwareBuffer
            if (!ocrRequests.accepts(request, SystemClock.uptimeMillis()) || !isScreenReady()) {
              hardwareBuffer.close()
              finishOcrRequest(request)
              return
            }
            if (!privacyConsentStore.hasCurrentConsent()) {
              hardwareBuffer.close()
              finishOcrRequest(request)
              handler.post { pauseForMissingConsent() }
              return
            }
            // A per-app opt-out can arrive while the screenshot is pending.
            // Discard it before starting OCR rather than only blocking the click.
            if (!isAppProcessingEnabled(packageName)) {
              hardwareBuffer.close()
              finishOcrRequest(request)
              return
            }
            val hardwareBitmap = runCatching {
              Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
            }.getOrNull()
            hardwareBuffer.close()
            if (serviceDestroyed) {
              hardwareBitmap?.let { runCatching { it.recycle() } }
              finishOcrRequest(request)
              return
            }
            val bitmap = hardwareBitmap?.let { wrapped ->
              try { boundedScreenshot(wrapped) } finally { runCatching { wrapped.recycle() } }
            }
            if (bitmap == null) {
              finishOcrRequest(request)
              return
            }
            val textMaxEdge = when {
              urgentTransientSplash -> STARTUP_OCR_MAX_LONG_EDGE
              packageName == MOBILE_TRAFFIC_CARD_PACKAGE -> MOBILE_OCR_MAX_LONG_EDGE
              else -> maxOf(bitmap.width, bitmap.height)
            }
            val textBitmap = if (maxOf(bitmap.width, bitmap.height) > textMaxEdge) {
              val scale = textMaxEdge.toFloat() / maxOf(bitmap.width, bitmap.height)
              runCatching {
                Bitmap.createScaledBitmap(
                  bitmap,
                  (bitmap.width * scale).toInt().coerceAtLeast(1),
                  (bitmap.height * scale).toInt().coerceAtLeast(1),
                  true,
                )
              }.getOrNull() ?: bitmap
            } else bitmap

            val recognitionInputSize = "${textBitmap.width}x${textBitmap.height}"
            val recognitionTask = try {
              synchronized(recognizerLock) {
                check(ocrRequests.recognizing(request, SystemClock.uptimeMillis())) { "OCR request expired" }
                val recognizer = textRecognizer ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                  .also { textRecognizer = it }
                recognizer.process(InputImage.fromBitmap(textBitmap, 0))
              }
            } catch (error: Exception) {
              if (textBitmap !== bitmap) runCatching { textBitmap.recycle() }
              runCatching { bitmap.recycle() }
              finishOcrRequest(request)
              if (packageName == MOBILE_TRAFFIC_CARD_PACKAGE) {
                Log.i(TAG, "mobile-ocr-result failed=process code=${error.javaClass.simpleName} " +
                  "elapsedMs=${SystemClock.uptimeMillis() - ocrRequestStartedAt}")
              } else if (BuildConfig.DEBUG) {
                Log.d(TAG, "on-device OCR unavailable code=${error.javaClass.simpleName}")
              }
              return
            }
            // Start ML Kit before checking bitmap X shapes so those reads can
            // overlap recognition instead of delaying the first text result.
            val visualCloseGlyphs = runCatching { findVisualCloseGlyphs(bitmap, closeTargets, displayBounds) }
              .getOrDefault(emptyList())
            recognitionTask
              .addOnSuccessListener(ocrExecutor) { recognized ->
                try {
                if (!ocrRequests.accepts(request, SystemClock.uptimeMillis()) || !isScreenReady()) return@addOnSuccessListener
                if (!privacyConsentStore.hasCurrentConsent()) {
                  handler.post {
                    pauseForMissingConsent()
                  }
                  return@addOnSuccessListener
                }
                if (!isAppProcessingEnabled(packageName)) {
                  return@addOnSuccessListener
                }
                val lines = recognized.textBlocks.flatMap { block ->
                  block.lines.mapNotNull { line ->
                    val bounds = line.boundingBox ?: return@mapNotNull null
                    val screenBounds = mapOcrBounds(bounds, textBitmap.width, textBitmap.height, displayBounds)
                      ?: return@mapNotNull null
                    if (!rootBounds.contains(screenBounds)) return@mapNotNull null
                    OcrLine(
                      text = line.text,
                      compactText = normalizeLabel(line.text),
                      screenBounds = screenBounds,
                    )
                  }
                }
                val elements = recognized.textBlocks.asSequence()
                  .flatMap { block -> block.lines.asSequence() }
                  .flatMap { line -> line.elements.asSequence() }
                  .mapNotNull { element ->
                    val bounds = element.boundingBox ?: return@mapNotNull null
                    val screenBounds = mapOcrBounds(bounds, textBitmap.width, textBitmap.height, displayBounds)
                      ?: return@mapNotNull null
                    if (!rootBounds.contains(screenBounds)) return@mapNotNull null
                    OcrLine(
                      text = element.text,
                      compactText = normalizeLabel(element.text),
                      screenBounds = screenBounds,
                    )
                  }
                  .take(MAX_OCR_TEXT_ELEMENTS)
                  .toList()
                val controlText = ocrControlText(lines, elements)
                val verifiedCloseGlyphs = visualCloseGlyphs + findOcrCloseGlyphs(bitmap, controlText, displayBounds, rootBounds)
                val visualButtons = (verifiedCloseGlyphs + controlText)
                  .distinctBy { it.compactText to it.screenBounds }.asSequence()
                  .filter { AdControlEvidenceRules.isIndependentControl(it.screenBounds.toBox(), it.screenBounds.toBox(),
                    rootBounds.toBox(), rootBounds.toBox(), resources.displayMetrics.density.toDouble(),
                    AdSemanticRules.controlLabel(listOf(it.text))?.kind == AdSemanticRules.ControlKind.GLYPH) }
                  .take(16).mapNotNull { line ->
                    val pixels = Rect(
                      ((line.screenBounds.left - displayBounds.left).toLong() * bitmap.width / displayBounds.width()).toInt(),
                      ((line.screenBounds.top - displayBounds.top).toLong() * bitmap.height / displayBounds.height()).toInt(),
                      ((line.screenBounds.right - displayBounds.left).toLong() * bitmap.width / displayBounds.width()).toInt(),
                      ((line.screenBounds.bottom - displayBounds.top).toLong() * bitmap.height / displayBounds.height()).toInt(),
                    )
                    val button = runCatching { AdVisualButtonDetector.findTextButton(bitmap, pixels) }.getOrNull()
                      ?: return@mapNotNull null
                    // OCR can read a multiplication sign or letter as X. Only a
                    // bounded button with four real diagonal strokes qualifies.
                    if (AdSemanticRules.controlLabel(listOf(line.text))?.kind == AdSemanticRules.ControlKind.GLYPH &&
                      AdCloseIconDetector.findX(bitmap, button) == null
                    ) return@mapNotNull null
                    val mapped = mapOcrBounds(button, bitmap.width, bitmap.height, displayBounds) ?: return@mapNotNull null
                    if (!rootBounds.contains(mapped)) return@mapNotNull null
                    OcrVisualButton(line, mapped)
                  }.distinctBy { AdSemanticRules.controlLabel(listOf(it.label.text))?.kind to it.bounds }.toList()
                val rasterCreative = if (controlText.isEmpty() && visualCloseGlyphs.isEmpty()) false else runCatching {
                  AdVisualButtonDetector.hasLargeCreative(bitmap, Rect(
                    (rootBounds.left.toLong() * bitmap.width / displayBounds.width()).toInt(),
                    (rootBounds.top.toLong() * bitmap.height / displayBounds.height()).toInt(),
                    (rootBounds.right.toLong() * bitmap.width / displayBounds.width()).toInt(),
                    (rootBounds.bottom.toLong() * bitmap.height / displayBounds.height()).toInt(),
                  ))
                }.getOrDefault(false)
                handler.post {
                  guardServiceTask("ocr-decision") {
                  if (!ocrRequests.accepts(request, SystemClock.uptimeMillis()) || !isScreenReady()) return@post
                  if (serviceDestroyed || !ensureConsentAndStore() || !isAppProcessingEnabled(packageName)) return@post
                  recordWifiDiagnostic(packageName, "ocr-result",
                      "lines=${lines.size} elements=${elements.size} xGlyphs=${verifiedCloseGlyphs.size} " +
                      "textControls=${controlText.size} visualButtons=${visualButtons.size} rasterCreative=$rasterCreative " +
                      "elapsedMs=${SystemClock.uptimeMillis() - ocrRequestStartedAt} " +
                      "input=$recognitionInputSize")
                  if (packageName == MOBILE_TRAFFIC_CARD_PACKAGE) {
                    Log.i(TAG, "mobile-ocr-result lines=${lines.size} elements=${elements.size} " +
                      "elapsedMs=${SystemClock.uptimeMillis() - ocrRequestStartedAt}")
                  }
                  var handled = false
                  if (isCurrentForegroundPackage(packageName) && (lines.isNotEmpty() || visualCloseGlyphs.isNotEmpty())) {
                    val currentRoot = findRootForPackage(packageName)
                    val currentSnapshot = currentRoot?.let { AccessibilitySnapshot.capture(it) }
                    if (currentSnapshot == null || currentSnapshot.windowId != beforeCapture.windowId ||
                      currentSnapshot.rootBounds != rootBounds || screenshotDisplayBounds() != displayBounds
                    ) {
                      recordWifiDiagnostic(packageName, "ocr-decision", "reason=window-changed " +
                        "capturedWindow=${beforeCapture.windowId} currentWindow=${currentSnapshot?.windowId ?: -1} " +
                        "rootSame=${currentSnapshot?.rootBounds == rootBounds} displaySame=${screenshotDisplayBounds() == displayBounds}")
                      if (packageName == MOBILE_TRAFFIC_CARD_PACKAGE) {
                        Log.i(TAG, "mobile-ocr-rejected reason=window-changed " +
                          "capturedWindow=${beforeCapture.windowId} currentWindow=${currentSnapshot?.windowId ?: -1} " +
                          "elapsedMs=${SystemClock.uptimeMillis() - ocrRequestStartedAt}")
                      } else {
                        Log.d(TAG, "ocr-rejected package=$packageName reason=window-changed")
                      }
                      if (retryOnSignatureMismatch) scheduleOcrIdentityRetry(packageName, followUpDepth)
                      return@post
                    }
                    val frame = OcrFrame(
                      packageName = packageName,
                      capturedAt = capturedAt,
                      windowId = beforeCapture.windowId,
                      rootBounds = Rect(rootBounds),
                      displayBounds = Rect(displayBounds),
                      nodeStates = beforeCapture.ocrNodeStates,
                      lines = lines,
                      elements = elements,
                      visualCloseGlyphs = verifiedCloseGlyphs,
                      capturedUptime = capturedUptime,
                      visualButtons = visualButtons,
                      rasterCreative = rasterCreative,
                    )
                    // Evidence is validated against the actual candidate's local
                    // subtree. An unrelated weather value or a ready skip ticking
                    // from 2 to 1 must not discard every ad on the screen.
                    handled = verifyPendingVisualAction(frame, currentSnapshot) ||
                      tryHandlePackage(packageName, frame, followUpDepth) ||
                      tryHandleStartupOcrControl(packageName, frame, currentRoot, currentSnapshot, followUpDepth) ||
                      ((!isAppStartup(packageName) || startupOcrRetries.values.none { it.windowId == currentSnapshot.windowId }) &&
                        tryHandleOcrOnlySplashSkip(packageName, frame, currentRoot, currentSnapshot, followUpDepth)) ||
                      tryHandleOcrFloatingClose(packageName, frame, currentRoot, currentSnapshot) ||
                      tryHandleVisualAdControl(packageName, frame, currentRoot, currentSnapshot)
                    if (handled && adLearning?.replayPending != true) {
                      adScans.cancel()
                      pendingStartupOcrPackage = null
                      handler.removeCallbacks(startupOcrTick)
                    }
                    recordWifiDiagnostic(packageName, "ocr-decision",
                      "handled=$handled window=${frame.windowId} windowStable=${isOcrScopeCurrent(frame, currentSnapshot, "0")} " +
                        "reason=$lastScanReason rejections=" + controlRejections.entries.joinToString(",") { it.key + ":" + it.value })
                    if (!handled && packageName == WifiPromotionRules.PACKAGE_NAME &&
                      SystemClock.uptimeMillis() - lastWifiOcrDiagnosticAt >= 3_000L
                    ) {
                      lastWifiOcrDiagnosticAt = SystemClock.uptimeMillis()
                      // Numeric diagnostics survive a transient ad without saving any screen text/image.
                      Log.i(TAG, "wifi-ocr-no-action window=${frame.windowId} nodes=${currentSnapshot.nodes.size} " +
                        "smallTargets=${closeTargets.size} xGlyphs=${frame.closeGlyphText.size} " +
                        "visualCreatives=${currentSnapshot.nodes.count { it.isVisible && isVisualCreativeNode(it) }} " +
                        "windowStable=${isOcrScopeCurrent(frame, currentSnapshot, "0")} reason=$lastScanReason")
                    }
                    if (!handled && retryOnSignatureMismatch && currentSnapshot.signature != beforeCapture.signature) {
                      scheduleOcrIdentityRetry(packageName, followUpDepth)
                    }
                  }
                  // A blank first frame or a canvas-only ad may expose no node
                  // hint and send no further content events. Keep probing only
                  // inside the original, finite startup budget.
                  if (!handled && (adScans.isStartup(packageName, SystemClock.uptimeMillis(), beforeCapture.windowId) ||
                      isAppStartup(packageName))) {
                    queueStartupOcr(packageName,
                      (STARTUP_OCR_MIN_INTERVAL_MS - (SystemClock.uptimeMillis() - lastOcrRequestAt)).coerceAtLeast(0L))
                  }
                  }
                }
                } catch (error: Exception) {
                  handler.post { recordWifiDiagnostic(packageName, "ocr-result", "reason=callback-failed") }
                  Log.w(TAG, "OCR result discarded: ${error.javaClass.simpleName}")
                }
              }
              .addOnFailureListener(ocrExecutor) { error ->
                if (BuildConfig.DEBUG) Log.d(TAG, "on-device OCR failed code=${error.javaClass.simpleName}")
                handler.post {
                  recordWifiDiagnostic(packageName, "ocr-result", "reason=recognition-failed")
                }
              }
              .addOnCompleteListener(ocrExecutor) {
                if (textBitmap !== bitmap) runCatching { textBitmap.recycle() }
                runCatching { bitmap.recycle() }
                finishOcrRequest(request)
              }
          }

          override fun onFailure(errorCode: Int) {
            finishOcrRequest(request)
            if (packageName == MOBILE_TRAFFIC_CARD_PACKAGE) {
              Log.i(TAG, "mobile-ocr-result failed=screenshot code=$errorCode")
            } else if (BuildConfig.DEBUG) {
              Log.d(TAG, "screenshot capture unavailable code=$errorCode")
            }
            handler.post {
              recordWifiDiagnostic(packageName, "ocr-result", "reason=screenshot-failed code=$errorCode")
            }
          }
        },
      )
    } catch (error: Exception) {
      finishOcrRequest(request)
      recordWifiDiagnostic(packageName, "ocr-result", "reason=capture-failed")
      if (packageName == MOBILE_TRAFFIC_CARD_PACKAGE) {
        Log.i(TAG, "mobile-ocr-result failed=capture code=${error.javaClass.simpleName}")
      } else if (BuildConfig.DEBUG) {
        Log.d(TAG, "screenshot capture unavailable code=${error.javaClass.simpleName}")
      }
    }
  }

  /** Only our verified selector can substitute the top application beneath it. */
  private fun foregroundRoot(): AccessibilityNodeInfo? {
    val observed = rootInActiveWindow
    if (adLearning?.selectionWindowId == null ||
      observed != null && !adLearning!!.ownsSelectionOverlay(observed.windowId)) return observed
    val available = runCatching { windows }.getOrDefault(emptyList())
    return try {
      val own = available.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
        adLearning?.ownsSelectionOverlay(it.id) == true &&
        (observed?.windowId == it.id || observed == null && (it.isFocused || it.isActive)) }
      if (own == null) observed else {
        @Suppress("DEPRECATION") observed?.recycle()
        available.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.layer < own.layer }
          .maxByOrNull { it.layer }?.root
      }
    } finally { @Suppress("DEPRECATION") available.forEach { it.recycle() } }
  }

  private fun isCurrentForegroundPackage(packageName: String): Boolean {
    val root = foregroundRoot() ?: return false
    return try { root.packageName?.toString() == packageName }
    finally { @Suppress("DEPRECATION") root.recycle() }
  }

  private fun currentForegroundWindowId(): Int? {
    val root = foregroundRoot() ?: return null
    return try { root.windowId } finally { @Suppress("DEPRECATION") root.recycle() }
  }

  private fun visualWindowUnobstructed(root: AccessibilityNodeInfo, bounds: Rect): Boolean {
    val available = runCatching { windows }.getOrDefault(emptyList())
    return try {
      val selecting = available.any { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
        adLearning?.ownsSelectionOverlay(it.id) == true }
      val active = available.firstOrNull { it.id == root.windowId && (it.isActive || selecting) } ?: return false
      available.none { window ->
        val other = Rect().also(window::getBoundsInScreen)
        val ownSelector = window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
          adLearning?.ownsSelectionOverlay(window.id) == true
        window.id != active.id && !ownSelector && window.layer > active.layer &&
          (window.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
            window.type == AccessibilityWindowInfo.TYPE_SYSTEM ||
            window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
            window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) &&
          other.contains(bounds.centerX(), bounds.centerY())
      }
    } finally { @Suppress("DEPRECATION") available.forEach { it.recycle() } }
  }

  private fun queueVisualConfirmation(packageName: String, windowId: Int) {
    if (visualConfirmationPending) return
    visualConfirmationPending = true
    val generation = visualGeneration
    val delay = maxOf(250L, 650L - (SystemClock.uptimeMillis() - lastOcrRequestAt))
    handler.postDelayed({
      if (generation != visualGeneration) return@postDelayed
      visualConfirmationPending = false
      if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName) ||
        !isEligibleForegroundPackage(packageName) || currentForegroundWindowId() != windowId
      ) { visualAttempts.clear(); return@postDelayed }
      requestOcrScan(packageName, retryOnSignatureMismatch = false, confirmVisualTarget = true)
    }, delay)
  }

  /**
   * Some compact ad tiles rasterize their X and expose no clickable accessibility node.
   * Permit one bounded tap only after the same local ad copy and X survive two fresh OCR frames.
   */
  private fun tryHandleOcrFloatingClose(
    packageName: String,
    frame: OcrFrame,
    root: AccessibilityNodeInfo,
    snapshot: AccessibilitySnapshot,
  ): Boolean {
    val now = SystemClock.uptimeMillis()
    if (!isAppProcessingEnabled(packageName) || !isEligibleForegroundPackage(packageName) ||
      packageName != snapshot.packageName || root.windowId != frame.windowId ||
      !isOcrWindowCurrent(frame, snapshot) || now - frame.capturedUptime > 1_600L ||
      screenshotDisplayBounds() != frame.displayBounds ||
      (!store.isSettingEnabled(ClearScreenStore.KEY_CLOSE_POPUP_ADS, true) &&
        !store.isSettingEnabled(ClearScreenStore.KEY_CLOSE_FEED_ADS, true)) ||
      isProtectedTimeSensitiveSnapshot(root, snapshot) ||
      AdDecisionPolicy.isProtectedConfirmation(snapshot.nodes.filter { it.isVisible }.map { it.compactLabel }) ||
      snapshot.nodes.any { it.isVisible && (it.isPassword || it.isEditable && it.isFocused) }
    ) {
      floatingCloseAttempts.clear()
      return rejectScan("floating-close-evidence-unavailable")
    }

    val candidates = findOcrFloatingCloseCandidates(packageName, frame, snapshot)
    if (candidates.size != 1) {
      floatingCloseAttempts.clear()
      if (candidates.size > 1) rejectControl("floating-close-ambiguous")
      return rejectScan(if (candidates.isEmpty()) "no-floating-close-candidate" else "floating-close-ambiguous")
    }
    val candidate = candidates.single()
    if (!hasConfirmedAdSource(snapshot, candidate.closeBounds)) return rejectScan("ad-source-unavailable")
    if (candidate.structurePath == null && snapshot.nodes.any { it.isVisible && it.isEditable }) {
      return rejectScan("floating-close-editable-page")
    }
    if (hasAccessibleFloatingCloseOwner(snapshot, candidate.closeBounds, candidate.structurePath)) {
      floatingCloseAttempts.clear()
      rejectControl("floating-close-accessible-owner")
      return rejectScan("floating-close-accessible-owner")
    }

    val key = "$OCR_FLOATING_CLOSE_RULE|$packageName|${frame.windowId}|" +
      "${candidate.closeBounds.left},${candidate.closeBounds.top},${candidate.semanticStamp}"
    if (!floatingCloseAttempts.observe(key, candidate.closeBounds.toBox(), candidate.semanticStamp,
        frame.capturedUptime, now)
    ) {
      queueVisualConfirmation(packageName, frame.windowId)
      recordWifiDiagnostic(packageName, "controls", "reason=floating-close-waiting-second-frame candidates=1")
      return rejectScan("floating-close-waiting-second-frame")
    }

    val liveRoot = findRootForPackage(packageName) ?: return rejectScan("floating-close-root-unavailable")
    val liveSnapshot = AccessibilitySnapshot.capture(liveRoot)
    val liveCandidate = findOcrFloatingCloseCandidates(packageName, frame, liveSnapshot).singleOrNull()
      ?: return rejectScan("floating-close-target-changed")
    if (!isOcrWindowCurrent(frame, liveSnapshot) || liveRoot.windowId != frame.windowId ||
      liveCandidate != candidate || screenshotDisplayBounds() != frame.displayBounds ||
      SystemClock.uptimeMillis() - frame.capturedUptime > 1_600L || isProtectedTimeSensitiveSnapshot(liveRoot, liveSnapshot) ||
      AdDecisionPolicy.isProtectedConfirmation(liveSnapshot.nodes.filter { it.isVisible }.map { it.compactLabel }) ||
      liveSnapshot.nodes.any { it.isVisible && (it.isPassword || it.isEditable &&
        (it.isFocused || candidate.structurePath == null)) } ||
      hasAccessibleFloatingCloseOwner(liveSnapshot, candidate.closeBounds, candidate.structurePath) ||
      !visualWindowUnobstructed(liveRoot, candidate.closeBounds) ||
      !isAppProcessingEnabled(packageName) || !isEligibleForegroundPackage(packageName)
    ) return rejectScan("floating-close-target-changed")

    val actionNow = SystemClock.uptimeMillis()
    if (actionNow - lastActionAt < ACTION_COOLDOWN_MS || !actionAttempts.tryBegin(key, actionNow)) {
      return rejectScan("floating-close-repeat-guard")
    }
    lastActionAt = actionNow
    visualAttempts.clear()
    floatingCloseAttempts.clear()
    pendingVisualAction = PendingVisualAction(
      packageName = packageName,
      windowId = liveSnapshot.windowId,
      rootBounds = Rect(liveSnapshot.rootBounds),
      displayBounds = Rect(frame.displayBounds),
      button = Rect(candidate.closeBounds),
      scope = Rect(candidate.creativeBounds),
      signature = liveSnapshot.signature,
      at = actionNow,
      ruleId = OCR_FLOATING_CLOSE_RULE,
      structurePath = candidate.structurePath,
    )
    val path = Path().apply { moveTo(candidate.closeBounds.exactCenterX(), candidate.closeBounds.exactCenterY()) }
    val gesture = GestureDescription.Builder()
      .addStroke(GestureDescription.StrokeDescription(path, 0L, OCR_SKIP_GESTURE_DURATION_MS))
      .build()
    val dispatched = runCatching { dispatchAdGesture(gesture, object : GestureResultCallback() {
      override fun onCompleted(gestureDescription: GestureDescription?) {
        if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName)) return
        store.appendEvent(type = "skip", packageName = packageName, ruleId = OCR_FLOATING_CLOSE_RULE,
          result = "pending", text = "已触摸广告关闭按钮，结果待确认")
        recordWifiDiagnostic(packageName, "result", "mode=ocr-floating-close result=pending")
        handler.postDelayed({
          if (ensureConsentAndStore() && isAppProcessingEnabled(packageName) &&
            isCurrentForegroundPackage(packageName)
          ) requestOcrScan(packageName, retryOnSignatureMismatch = false, confirmVisualTarget = true)
        }, 850L)
      }

      override fun onCancelled(gestureDescription: GestureDescription?) {
        pendingVisualAction = null
        if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName)) return
        recordWifiDiagnostic(packageName, "result", "mode=ocr-floating-close result=cancelled")
        store.appendEvent(type = "skip", packageName = packageName, ruleId = OCR_FLOATING_CLOSE_RULE,
          result = "failed", text = "广告关闭按钮触摸未完成")
      }
    }, sourceCurrent = { canActOnAdSource(packageName, frame.windowId, candidate.closeBounds) }) }.getOrDefault(false)
    if (!dispatched) {
      pendingVisualAction = null
      store.appendEvent(type = "skip", packageName = packageName, ruleId = OCR_FLOATING_CLOSE_RULE,
        result = "failed", text = "广告关闭按钮触摸未能发送")
    }
    recordWifiDiagnostic(packageName, "action", "mode=ocr-floating-close accepted=$dispatched window=${frame.windowId}")
    return if (dispatched) {
      lastScanReason = "ocr-floating-close-dispatched"
      true
    } else rejectScan("ocr-floating-close-rejected")
  }

  private fun findOcrFloatingCloseCandidates(
    packageName: String,
    frame: OcrFrame,
    snapshot: AccessibilitySnapshot,
  ): List<OcrFloatingCloseCandidate> {
    val structural = findStructuredFloatingOcrCandidates(frame, snapshot)
    if (structural.isNotEmpty()) return structural
    return frame.closeGlyphText.flatMap { glyph ->
      val glyphBounds = Rect(glyph.screenBounds)
      if (!isCompactOcrCloseGlyph(glyph, glyphBounds, snapshot.rootBounds)) return@flatMap emptyList()
      AdCreativeRules.findOcrFloatingCloseEvidence(
        packageName, frame.compositionText, glyphBounds.toBox(), snapshot.rootBounds.toBox(),
      ).map { evidence ->
        val creativeBounds = Rect(evidence.creative.left, evidence.creative.top,
          evidence.creative.right, evidence.creative.bottom)
        OcrFloatingCloseCandidate(glyphBounds, creativeBounds,
          evidence.semanticStamp xor evidence.creative.hashCode())
      }
    }.distinctBy { Triple(it.closeBounds, it.creativeBounds, it.semanticStamp) }
  }

  private fun findStructuredFloatingOcrCandidates(frame: OcrFrame, snapshot: AccessibilitySnapshot): List<OcrFloatingCloseCandidate> {
    val layers = structuredFloatingLayers(snapshot).filter { floatingScopeMatchesFrame(frame, snapshot, it) }
    return frame.visualButtons.asSequence().filter { button ->
      StartupControlRules.label(listOf(button.label.text))?.kind == AdSemanticRules.ControlKind.GLYPH &&
        frame.visualCloseGlyphs.any { Rect.intersects(it.screenBounds, button.label.screenBounds) }
    }.mapNotNull { button ->
      val scope = layers.firstOrNull { layer ->
        floatingScopeContains(layer, button.bounds) && snapshot.nodes.any { image ->
          image.isVisible && (image.path == layer.path || AdDecisionPolicy.isDescendantOf(image.path, layer.path)) &&
            isVisualCreativeNode(image) && FloatingControlRules.supportsCreative(layer.resourceId, layer.className, image.className) &&
            FloatingControlRules.ownsCreative(layer.bounds.toBox(), image.bounds.toBox()) &&
            image.bounds.width().toLong() * image.bounds.height() > button.bounds.width().toLong() * button.bounds.height() * 4
        }
      } ?: return@mapNotNull null
      val creative = Rect(scope.bounds).apply { union(button.bounds) }
      val stamp = (scope.path + "|" + scope.resourceId + "|" + scope.className + "|" + creative).hashCode()
      OcrFloatingCloseCandidate(Rect(button.bounds), creative, stamp, scope.path)
    }.distinctBy { it.closeBounds to it.structurePath }.toList()
  }

  private fun hasAccessibleFloatingCloseOwner(
    snapshot: AccessibilitySnapshot,
    closeBounds: Rect,
    structurePath: String? = null,
  ): Boolean = snapshot.nodes.any { node ->
    if (!node.isVisible || !node.bounds.contains(closeBounds.centerX(), closeBounds.centerY())) return@any false
    if (!node.isEnabled || node.isEditable || node.isPassword || node.node.isCheckable ||
      isUnsafeCaiyunRedirectClickNode(node, snapshot) || AdSemanticRules.isBusinessControlResource(node.resourceId) ||
      node.controlLabels.any(AdSemanticRules::isBlockedControlLabel)) return@any true
    if (!node.node.isClickable) return@any false
    if (structurePath == null) return@any true
    // A proven floating creative can expose its whole body as clickable while
    // drawing its own X. Do not reinterpret an independent native close/button.
    if (node.path == structurePath || AdDecisionPolicy.isDescendantOf(structurePath, node.path)) return@any false
    val scope = snapshot.nodesByPath[structurePath] ?: return@any true
    val creativeBody = isVisualCreativeNode(node) && AdDecisionPolicy.isDescendantOf(node.path, structurePath) &&
      FloatingControlRules.ownsCreative(scope.bounds.toBox(), node.bounds.toBox()) &&
      node.bounds.width().toLong() * node.bounds.height() > closeBounds.width().toLong() * closeBounds.height() * 4 &&
      !hasGenericCloseResourceId(node.resourceId) && StartupControlRules.label(node.controlLabels) == null
    !creativeBody
  }

  private fun hasStartupAccessibleOwner(
    snapshot: AccessibilitySnapshot, bounds: Rect, label: AdSemanticRules.ControlLabel,
  ): Boolean = snapshot.nodes.any { node ->
    node.isVisible && node.bounds.contains(bounds.centerX(), bounds.centerY()) &&
      (isUnsafeCaiyunRedirectClickNode(node, snapshot) ||
        AdControlEvidenceRules.isIndependentControl(node.bounds.toBox(), node.bounds.toBox(),
          snapshot.rootBounds.toBox(), snapshot.rootBounds.toBox(), resources.displayMetrics.density.toDouble(),
          label.kind == AdSemanticRules.ControlKind.GLYPH) &&
          (node.node.isClickable || !node.isEnabled || node.isEditable || node.isPassword ||
            node.node.isCheckable || AdSemanticRules.isBusinessControlResource(node.resourceId)))
  }

  /** Direct startup OCR uses only the action label / X shape and current control state. */
  private fun tryHandleStartupOcrControl(
    packageName: String, frame: OcrFrame, root: AccessibilityNodeInfo,
    snapshot: AccessibilitySnapshot, followUpDepth: Int,
  ): Boolean {
    if (!isAppProcessingEnabled(packageName) ||
      !isEligibleForegroundPackage(packageName) || screenshotDisplayBounds() != frame.displayBounds ||
      isProtectedTimeSensitiveSnapshot(root, snapshot) || adGesturePending || pendingVisualAction != null ||
      adLearning?.blocksReplay == true || adLearning?.preparingSelection == true
    ) return false
    val adScopes = startupAdScopes(snapshot, frame)
    if (adScopes.isEmpty()) return false
    val candidates = frame.controlText.mapNotNull { line ->
      val label = StartupControlRules.label(listOf(line.text)) ?: return@mapNotNull null
      // An OCR word box can contain only “跳过” even when the enclosing line
      // also contains a countdown. Use the whole label for freshness and retry
      // decisions instead of treating that word as a separate ready control.
      if (label.kind == AdSemanticRules.ControlKind.SKIP &&
        AdSemanticRules.readySkipCountdownMillis(label.value) == null &&
        frame.controlText.any { other ->
          other !== line && other.screenBounds.contains(line.screenBounds) &&
            AdSemanticRules.readySkipCountdownMillis(other.text) != null
        }
      ) return@mapNotNull null
      if (!startupOcrCurrent(frame, snapshot, label.value)) return@mapNotNull null
      val glyph = if (label.kind == AdSemanticRules.ControlKind.GLYPH) {
        frame.visualCloseGlyphs.firstOrNull { Rect.intersects(it.screenBounds, line.screenBounds) }
          ?: return@mapNotNull null
      } else null
      val visualButtonBounds = frame.visualButtons.firstOrNull {
        it.bounds.contains(line.screenBounds) && StartupControlRules.label(listOf(it.label.text))?.kind == label.kind
      }?.bounds
      val labelBounds = line.screenBounds
      val bounds = visualButtonBounds
        ?: glyph?.screenBounds?.takeIf { hasConfirmedAdSource(snapshot, it) }
        ?: labelBounds.takeIf { candidate ->
          adScopes.any { startupOcrOwnsControl(frame, snapshot, it, candidate) } &&
            AdControlEvidenceRules.isIndependentControl(candidate.toBox(), labelBounds.toBox(),
              snapshot.rootBounds.toBox(), snapshot.rootBounds.toBox(), resources.displayMetrics.density.toDouble(),
              label.kind == AdSemanticRules.ControlKind.GLYPH)
        }
        ?: return@mapNotNull null
      if (adScopes.none { startupOcrOwnsControl(frame, snapshot, it, bounds) } || !frame.displayBounds.contains(bounds) ||
        !AdControlEvidenceRules.isIndependentControl(bounds.toBox(), line.screenBounds.toBox(),
          snapshot.rootBounds.toBox(), snapshot.rootBounds.toBox(), resources.displayMetrics.density.toDouble(),
          label.kind == AdSemanticRules.ControlKind.GLYPH) ||
        hasStartupAccessibleOwner(snapshot, bounds, label) ||
        frame.lines.any { Rect.intersects(it.screenBounds, bounds) &&
          (AdSemanticRules.isBlockedControlLabel(it.text) || AdSemanticRules.hasPendingSkipHint(listOf(it.text))) }
      ) return@mapNotNull null
      label to Rect(bounds)
    }.distinctBy { it.first.kind to it.second }
    val candidate = candidates.singleOrNull { it.first.kind == AdSemanticRules.ControlKind.SKIP }
      ?: candidates.singleOrNull() ?: return false
    val (label, bounds) = candidate
    val liveRoot = findRootForPackage(packageName) ?: return false
    val live = AccessibilitySnapshot.capture(liveRoot)
    if (startupAdScopes(live, frame).none { startupOcrOwnsControl(frame, live, it, bounds) } ||
      !startupOcrCurrent(frame, live, label.value) ||
      isProtectedTimeSensitiveSnapshot(liveRoot, live) || hasStartupAccessibleOwner(live, bounds, label) ||
      !visualWindowUnobstructed(liveRoot, bounds) || !isEligibleForegroundPackage(packageName)
    ) return rejectScan("startup-control-changed")
    val now = SystemClock.uptimeMillis()
    val quantum = (24 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
    val newKey = "startup-ocr|$packageName|${live.windowId}|$foregroundEntryAt|${label.kind}|" +
      "${bounds.centerX() / quantum},${bounds.centerY() / quantum}"
    if (now - lastActionAt < ACTION_COOLDOWN_MS) return false
    val countdown = AdSemanticRules.readySkipCountdownMillis(label.value)
    val retry = startupOcrRetries.entries.firstOrNull {
      it.value.windowId == live.windowId && it.value.kind == label.kind && Rect.intersects(it.value.bounds, bounds)
    }
    val key = retry?.key ?: newKey
    if (!actionAttempts.tryBegin(key, now, startup = true)) {
      val previous = retry?.value ?: return false
      val initialCountdown = previous.initialCountdownMs
      if (initialCountdown != null && initialCountdown > 0L) {
        val countdownChanged = countdown != null && countdown < initialCountdown
        val countdownNoLongerVisible = countdown == null &&
          now - previous.attemptedAt >= STARTUP_COUNTDOWN_RETRY_MIN_DELAY_MS
        if (!countdownChanged && !countdownNoLongerVisible) return false
      }
      if (!actionAttempts.tryBeginTouchFallback(key, now)) return false
      startupOcrRetries.remove(key)
    }
    lastActionAt = now
    pendingVisualAction = PendingVisualAction(packageName, live.windowId, Rect(live.rootBounds),
      Rect(frame.displayBounds), Rect(bounds), Rect(live.rootBounds), live.signature, now,
      ruleId = STARTUP_OCR_CONTROL_RULE, startupAttemptKey = key,
      startupCountdownMs = countdown, startupControlKind = label.kind)
    val path = Path().apply { moveTo(bounds.exactCenterX(), bounds.exactCenterY()) }
    val gesture = GestureDescription.Builder()
      .addStroke(GestureDescription.StrokeDescription(path, 0L, OCR_SKIP_GESTURE_DURATION_MS)).build()
    val dispatched = runCatching {
      dispatchAdGesture(gesture, object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
          if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName)) return
          store.appendEvent(type = "skip", packageName = packageName, ruleId = STARTUP_OCR_CONTROL_RULE,
            result = "pending", text = "已尝试关闭启动页面，结果待确认")
          if (followUpDepth < MAX_ACTION_FOLLOW_UPS) handler.postDelayed({
            if (isAppProcessingEnabled(packageName) && isCurrentForegroundPackage(packageName)) {
              requestOcrScan(packageName, retryOnSignatureMismatch = false, followUpDepth = followUpDepth + 1,
                prioritizeTransientSplash = true, confirmVisualTarget = true)
            }
          }, ACTION_COOLDOWN_MS)
        }
        override fun onCancelled(gestureDescription: GestureDescription?) {
          pendingVisualAction = null
          if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName)) return
          store.appendEvent(type = "skip", packageName = packageName, ruleId = STARTUP_OCR_CONTROL_RULE,
            result = "failed", text = "启动关闭手势未完成")
        }
      }, current = {
        isAppProcessingEnabled(packageName) &&
          isEligibleForegroundPackage(packageName) && currentForegroundWindowId() == live.windowId
      }, sourceCurrent = {
        canActOnAdSource(packageName, live.windowId, bounds, frame = frame) { _, latest ->
          startupOcrCurrent(frame, latest, label.value) && !hasStartupAccessibleOwner(latest, bounds, label) &&
            startupAdScopes(latest, frame).any { startupOcrOwnsControl(frame, latest, it, bounds) }
        }
      })
    }.getOrDefault(false)
    if (!dispatched) pendingVisualAction = null
    recordWifiDiagnostic(packageName, "startup-control", "mode=ocr kind=${label.kind} " +
      "retry=${retry != null} accepted=$dispatched ageMs=${now - frame.capturedAt}")
    lastScanReason = if (dispatched) "startup-control-dispatched" else "startup-control-rejected"
    return dispatched
  }

  private fun visualControlBlocked(snapshot: AccessibilitySnapshot, button: OcrVisualButton): Boolean {
    val label = button.label.screenBounds
    return snapshot.nodes.any { node ->
      if (!node.isVisible || !node.bounds.contains(button.bounds.centerX(), button.bounds.centerY()) &&
        !node.bounds.contains(label.centerX(), label.centerY())
      ) return@any false
      if (isUnsafeCaiyunRedirectClickNode(node, snapshot) || node.isEditable || node.isPassword) return@any true
      node.bounds.width() <= snapshot.rootBounds.width() * 0.52 &&
        node.bounds.height() <= snapshot.rootBounds.height() * 0.20 &&
        (!node.isEnabled || node.node.isClickable || node.node.isCheckable ||
          AdSemanticRules.controlLabel(node.controlLabels) != null ||
          AdSemanticRules.isBusinessControlResource(node.resourceId) ||
          node.controlLabels.any(AdSemanticRules::isBlockedControlLabel))
    }
  }

  /** Screenshot-only controls must keep the same ad evidence across two frames. */
  private fun tryHandleVisualAdControl(
    packageName: String,
    frame: OcrFrame,
    root: AccessibilityNodeInfo,
    snapshot: AccessibilitySnapshot,
  ): Boolean {
    if (!isAppProcessingEnabled(packageName) || !isEligibleForegroundPackage(packageName) ||
      !isOcrWindowCurrent(frame, snapshot) || screenshotDisplayBounds() != frame.displayBounds ||
      SystemClock.uptimeMillis() - frame.capturedUptime > 1_600L ||
      isProtectedTimeSensitiveSnapshot(root, snapshot) ||
      AdDecisionPolicy.isProtectedConfirmation(snapshot.nodes.filter { it.isVisible }.map { it.compactLabel }) ||
      snapshot.nodes.any { it.isVisible && (it.isEditable || it.isPassword) }
    ) { visualAttempts.clear(); return rejectScan("visual-evidence-unavailable") }
    if (pendingVisualAction != null) return false
    val screenshotRules = store.getScreenshotAdRules(packageName)
    val candidates = frame.visualButtons.mapNotNull { button ->
      val label = AdSemanticRules.controlLabel(listOf(button.label.text)) ?: return@mapNotNull null
      if (label.kind == AdSemanticRules.ControlKind.SKIP &&
        !startupOcrCurrent(frame, snapshot, label.value)
      ) return@mapNotNull null
      // A real small control (including a disabled one) belongs to the node path.
      // Never use visual coordinates to get around its state or business meaning.
      if (visualControlBlocked(snapshot, button)) {
        rejectControl("visual-has-node-or-blocked")
        return@mapNotNull null
      }
      if (frame.lines.any { Rect.intersects(it.screenBounds, button.bounds) &&
          (AdSemanticRules.isBlockedControlLabel(it.text) || AdSemanticRules.hasPendingSkipHint(listOf(it.text))) }
      ) return@mapNotNull null
      val scope = findUnifiedAdScope(snapshot, frame, button.bounds, label, forVisualTouch = true,
        screenshotRules = screenshotRules) ?: return@mapNotNull null
      if (!visualWindowUnobstructed(root, button.bounds)) return@mapNotNull null
      Triple(button, label, scope)
    }.distinctBy { it.second.kind to it.first.bounds }
    if (candidates.size != 1) {
      visualAttempts.clear()
      return rejectScan(if (frame.controlText.isEmpty()) "visual-no-action-text" else
        if (frame.visualButtons.isEmpty()) "visual-no-button-boundary" else "visual-ambiguous-or-insufficient")
    }
    val (button, label, scope) = candidates.single()
    val key = if (packageName == MOBILE_TRAFFIC_CARD_PACKAGE) "ocr-mobile-skip|$packageName|" + frame.windowId else
      "visual-ad|$packageName|${frame.windowId}"
    if (!visualAttempts.observe(key, button.bounds.toBox(), scope.stamp xor label.kind.ordinal,
        frame.capturedUptime, SystemClock.uptimeMillis())) {
      queueVisualConfirmation(packageName, frame.windowId)
      recordWifiDiagnostic(packageName, "controls", "reason=visual-waiting-second-frame candidates=1")
      return rejectScan("visual-waiting-second-frame")
    }
    // Re-read the window and scoped tree after classification, immediately before dispatch.
    val liveRoot = findRootForPackage(packageName) ?: return false
    val live = AccessibilitySnapshot.capture(liveRoot)
    if (!isOcrScopeCurrent(frame, live, scope.path) || live.windowId != frame.windowId ||
      live.rootBounds != frame.rootBounds || screenshotDisplayBounds() != frame.displayBounds ||
      SystemClock.uptimeMillis() - frame.capturedUptime > 1_600L ||
      isProtectedTimeSensitiveSnapshot(liveRoot, live) || !visualWindowUnobstructed(liveRoot, button.bounds) ||
      !isAppProcessingEnabled(packageName) || visualControlBlocked(live, button) ||
      findUnifiedAdScope(live, frame, button.bounds, label, forVisualTouch = true,
        screenshotRules = store.getScreenshotAdRules(packageName))?.stamp != scope.stamp
    ) return rejectScan("visual-target-changed")
    val now = SystemClock.uptimeMillis()
    if (now - lastActionAt < ACTION_COOLDOWN_MS || !actionAttempts.tryBegin(key, now)) return rejectScan("repeat-guard")
    lastActionAt = now
    visualAttempts.clear()
    pendingVisualAction = PendingVisualAction(packageName, live.windowId, Rect(live.rootBounds),
      Rect(frame.displayBounds), Rect(button.bounds), Rect(scope.bounds), live.signature, now,
      screenshotRuleKey = scope.screenshotRuleKey)
    val path = Path().apply { moveTo(button.bounds.exactCenterX(), button.bounds.exactCenterY()) }
    val gesture = GestureDescription.Builder()
      .addStroke(GestureDescription.StrokeDescription(path, 0L, OCR_SKIP_GESTURE_DURATION_MS)).build()
    val dispatched = runCatching { dispatchAdGesture(gesture, object : GestureResultCallback() {
      override fun onCompleted(gestureDescription: GestureDescription?) {
        if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName)) return
        store.appendEvent(type = "skip", packageName = packageName, ruleId = VISUAL_CONTROL_RULE,
          result = "pending", text = "已触摸广告关闭按钮，结果待确认")
        recordWifiDiagnostic(packageName, "result", "mode=visual result=pending")
        handler.postDelayed({
          if (ensureConsentAndStore() && isAppProcessingEnabled(packageName) && isCurrentForegroundPackage(packageName)) {
            requestOcrScan(packageName, retryOnSignatureMismatch = false, confirmVisualTarget = true)
          }
        }, 850L)
      }
      override fun onCancelled(gestureDescription: GestureDescription?) {
        pendingVisualAction = null
        if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName)) return
        recordWifiDiagnostic(packageName, "result", "mode=visual result=cancelled")
        store.appendEvent(type = "skip", packageName = packageName, ruleId = VISUAL_CONTROL_RULE,
          result = "failed", text = "广告控件触摸未完成")
      }
    }, sourceCurrent = {
      canActOnAdSource(packageName, frame.windowId, button.bounds, frame = frame) { _, latest ->
        isOcrScopeCurrent(frame, latest, scope.path) &&
          screenshotDisplayBounds() == frame.displayBounds &&
          SystemClock.uptimeMillis() - frame.capturedUptime in 0L..1_600L &&
          (label.kind != AdSemanticRules.ControlKind.SKIP || startupOcrCurrent(frame, latest, label.value)) &&
          !visualControlBlocked(latest, button) &&
          findUnifiedAdScope(latest, frame, button.bounds, label, forVisualTouch = true,
            screenshotRules = store.getScreenshotAdRules(packageName))?.stamp == scope.stamp
      }
    }) }.getOrDefault(false)
    if (!dispatched) pendingVisualAction = null
    recordWifiDiagnostic(packageName, "action", "mode=visual accepted=$dispatched window=" + frame.windowId)
    lastScanReason = if (dispatched) "visual-touch-dispatched" else "visual-touch-rejected"
    return dispatched
  }

  private fun verifyPendingVisualAction(frame: OcrFrame, snapshot: AccessibilitySnapshot): Boolean {
    val pending = pendingVisualAction ?: return false
    if (pending.packageName != frame.packageName) { pendingVisualAction = null; return false }
    val startup = pending.ruleId == STARTUP_OCR_CONTROL_RULE
    val elapsed = frame.capturedUptime - pending.at
    if (elapsed < 500L) {
      if (startup && isAppStartup(frame.packageName)) handler.postDelayed({
        queueStartupOcr(frame.packageName)
      }, (500L - elapsed).coerceAtLeast(100L))
      return true
    }
    val sameWindow = pending.windowId == frame.windowId && pending.rootBounds == frame.rootBounds &&
      pending.displayBounds == frame.displayBounds &&
      (pending.ruleId == OCR_FLOATING_CLOSE_RULE || startup && isOcrWindowCurrent(frame, snapshot) ||
        isOcrScopeCurrent(frame, snapshot, "0"))
    val stillPresent = (if (pending.ruleId == OCR_FLOATING_CLOSE_RULE) frame.closeGlyphText else frame.controlText)
      .any { Rect.intersects(pending.button, it.screenBounds) &&
        (!startup || StartupControlRules.label(listOf(it.text)) != null) }
    val readableContent = snapshot.signature != pending.signature && snapshot.nodes.count { it.isVisible &&
      it.controlLabels.any { value -> value.length >= 2 && AdSemanticRules.controlLabel(listOf(value)) == null } } >= 4 &&
      snapshot.nodes.any { it.isVisible && it.isScrollable }
    val scopedTexts = frame.compositionText.filter { pending.scope.contains(it.bounds.centerX.toInt(), it.bounds.centerY.toInt()) }
    val structuralFloating = pending.ruleId == OCR_FLOATING_CLOSE_RULE && pending.structurePath != null
    val learnedCopyRemains = pending.screenshotRuleKey?.let { key ->
      store.getScreenshotAdRules(frame.packageName).firstOrNull { it.key == key }?.matches(
        AdScreenshotRule.copyIn(frame.lines.map { AdCreativeRules.Text(it.text, it.screenBounds.toBox()) },
          pending.scope.toBox()),
      )
    } == true
    val adEvidenceRemains = if (structuralFloating) {
      structuredFloatingLayers(snapshot).any { Rect.intersects(it.bounds, pending.scope) }
    } else if (startup) false else if (pending.ruleId == OCR_FLOATING_CLOSE_RULE) {
      AdCreativeRules.hasOcrFloatingPromoEvidence(frame.packageName, scopedTexts)
    } else (frame.elements + frame.lines).any { pending.scope.contains(it.screenBounds) &&
      (AdControlEvidenceRules.isAdBadge(it.text) || AdControlEvidenceRules.hasRedirectDisclosure(it.text)) }
    val result = when {
      !sameWindow -> "pending"
      stillPresent || learnedCopyRemains -> "failed"
      startup && startupAdScopes(snapshot, frame).none { it.bounds.contains(pending.button) } &&
        (snapshot.signature != pending.signature || frame.lines.size >= 4) -> "success"
      pending.ruleId == OCR_FLOATING_CLOSE_RULE && adEvidenceRemains -> "failed"
      structuralFloating && (snapshot.signature != pending.signature || frame.lines.size >= 2) -> "success"
      readableContent && !adEvidenceRemains -> "success"
      else -> "pending"
    }
    val verificationMode = when {
      startup -> "startup-control"
      structuralFloating -> "floating-structure"
      pending.ruleId == OCR_FLOATING_CLOSE_RULE -> "ocr-floating-close"
      else -> "visual"
    }
    recordWifiDiagnostic(frame.packageName, "result", "mode=$verificationMode result=$result targetStillPresent=$stillPresent")
    store.appendEvent(type = "skip", packageName = frame.packageName, ruleId = pending.ruleId, result = result,
      text = when (result) { "success" -> "已关闭广告"; "failed" -> "动作未生效"; else -> "关闭结果未确认" })
    pendingVisualAction = null
    if (startup && result == "failed" && pending.startupAttemptKey != null && pending.startupControlKind != null) {
      actionAttempts.markIneffective(pending.startupAttemptKey)
      startupOcrRetries[pending.startupAttemptKey] = StartupOcrRetry(pending.windowId,
        pending.startupControlKind, Rect(pending.button), pending.startupCountdownMs, pending.at)
    }
    if (startup && isAppStartup(frame.packageName)) {
      scheduleDynamicAdRetries(frame.packageName, waitForLateControls = true, startup = true)
    }
    // Re-evaluate a freshly read, still-visible startup target in this frame.
    // The guard allows at most one fallback after a displayed countdown changes.
    return !(startup && result == "failed")
  }

  /**
   * A splash may render its skip/countdown only in the screenshot. Try that
   * visible control as soon as the current full-screen ad and its ready skip
   * semantics are proven. Neither the button nor the ad badge needs a corner.
   */
  private fun tryHandleOcrOnlySplashSkip(
    packageName: String,
    frame: OcrFrame,
    root: AccessibilityNodeInfo,
    snapshot: AccessibilitySnapshot,
    followUpDepth: Int,
  ): Boolean {
    val rejection = when {
      !store.isSettingEnabled(ClearScreenStore.KEY_SKIP_SPLASH_VIDEO, true) -> "splash-disabled"
      !isAppProcessingEnabled(packageName) -> "app-disabled"
      !isEligibleForegroundPackage(packageName) -> "foreground-changed"
      !isOcrWindowCurrent(frame, snapshot) -> "ocr-window-stale"
      screenshotDisplayBounds() != frame.displayBounds -> "display-changed"
      isProtectedTimeSensitiveSnapshot(root, snapshot) -> "protected-screen"
      snapshot.nodes.any { it.isVisible && (it.isPassword || (it.isEditable && it.isFocused)) } -> "editable-screen"
      AdDecisionPolicy.isProtectedConfirmation(snapshot.nodes.filter { it.isVisible }.map { it.compactLabel }) -> "protected-screen"
      !isSemanticSplashPage(snapshot, frame) -> "not-splash-screen"
      else -> null
    }
    if (rejection != null) {
      recordWifiDiagnostic(packageName, "splash-skip", "reason=$rejection " +
        "ageMs=${SystemClock.uptimeMillis() - frame.capturedAt} " +
        "scrollNodes=${snapshot.nodes.count { it.isVisible && it.isScrollable }}")
      val sameSplashWindow = frame.packageName == packageName && snapshot.packageName == packageName &&
        frame.windowId == snapshot.windowId && frame.rootBounds == snapshot.rootBounds &&
        screenshotDisplayBounds() == frame.displayBounds
      val staleSplashHint = sameSplashWindow && isSemanticSplashPage(snapshot, frame) &&
        frame.controlText.any { line ->
          val bounds = line.screenBounds
          !AdSemanticRules.isBlockedSkipLabel(line.text) &&
            isSkipOcrLabel(line.compactText) &&
            hasUsableBounds(bounds) && snapshot.rootBounds.contains(bounds) && frame.displayBounds.contains(bounds) &&
            isCompactControl(bounds, snapshot.rootBounds) &&
            hasCompactSkipTarget(bounds, bounds, snapshot.rootBounds) &&
            AdCreativeRules.hasRedirectSplashComposition(
              frame.compositionText, bounds.toBox(), frame.displayBounds.toBox(),
            )
        }
      val retryStaleFrame = rejection == "ocr-window-stale" && sameSplashWindow &&
        staleSplashHint &&
        !isProtectedTimeSensitiveSnapshot(root, snapshot) &&
        snapshot.nodes.none { it.isVisible && (it.isPassword || (it.isEditable && it.isFocused)) }
      val retryScheduled = retryStaleFrame && scheduleSplashSkipRetry(
        packageName, frame.windowId, frame, followUpDepth, retryDelayMs = SPLASH_OCR_STALE_RETRY_DELAY_MS,
      )
      Log.i(TAG, "splash-ocr-skip rejected=$rejection window=${frame.windowId} " +
        "ageMs=${SystemClock.uptimeMillis() - frame.capturedAt} retry=$retryScheduled")
      return false
    }

    val rootBounds = snapshot.rootBounds
    val skipCandidates = frame.controlText
      .distinctBy { it.compactText to it.screenBounds }
      .asSequence()
      .filter { line ->
        !AdSemanticRules.isBlockedSkipLabel(line.text) &&
          isSkipOcrLabel(line.compactText)
      }
      .filter { line ->
        val bounds = line.screenBounds
        hasUsableBounds(bounds) && rootBounds.contains(bounds) && frame.displayBounds.contains(bounds) &&
          isCompactControl(bounds, rootBounds) &&
          hasCompactSkipTarget(bounds, bounds, rootBounds)
      }
      .toList()
    val campaignCandidates = skipCandidates.filter { line ->
      val controlBounds = frame.visualButtons.firstOrNull { it.bounds.contains(line.screenBounds) }?.bounds
        ?: line.screenBounds
      hasOcrBackedSplashAdContext(line.text, controlBounds, line.screenBounds, snapshot, frame)
    }
    if (campaignCandidates.isEmpty()) {
      recordWifiDiagnostic(packageName, "splash-skip", "reason=insufficient-splash-evidence " +
        "skip=${skipCandidates.size} treeStable=${isOcrScopeCurrent(frame, snapshot, "0")} " +
        "motionCurrent=${hasCurrentMotionSplashEvidence(frame, snapshot)}")
      Log.i(TAG, "splash-ocr-skip no-match skip=${skipCandidates.size} " +
        "lines=${frame.lines.size} ageMs=${SystemClock.uptimeMillis() - frame.capturedAt}")
      return false
    }
    val skipLine = campaignCandidates.minWithOrNull(
      compareBy<OcrLine> { if (isCountdownSkipLabel(it.compactText)) 0 else 1 }
        .thenBy { it.screenBounds.width().toLong() * it.screenBounds.height().toLong() },
    ) ?: return false

    val actionRuleId = SPLASH_OCR_SEMANTIC_SKIP_RULE

    // A real accessible control belongs to the node path. OCR must never bypass
    // its disabled state or reinterpret a broad click-through parent as Skip.
    val hasAccessibleSkipTarget = snapshot.nodes.any { node ->
        val hasSkipIdentity = node.controlLabels.any { label -> isSkipOcrLabel(normalizeLabel(label)) } ||
          isSkipOcrLabel(normalizeLabel(node.resourceId)) || hasSkipResourceId(node.resourceId)
        val ownsLabel = node.isVisible && node.bounds.contains(skipLine.screenBounds.centerX(), skipLine.screenBounds.centerY())
        val scopedNeutralOwner = ownsLabel && node.controlLabels.all { AdSemanticRules.isNeutralControlLabel(it) ||
          AdSemanticRules.isControlCounter(it) } && isOcrScopeCurrent(frame, snapshot, node.path)
        if (ownsLabel && AdControlEvidenceRules.isIndependentControl(
            node.bounds.toBox(), skipLine.screenBounds.toBox(), rootBounds.toBox(), rootBounds.toBox(),
            resources.displayMetrics.density.toDouble(), false) &&
          (AdSemanticRules.isBusinessControlResource(node.resourceId) ||
            node.controlLabels.any(AdSemanticRules::isBlockedControlLabel) ||
            ((hasSkipIdentity || scopedNeutralOwner) && (!node.isEnabled || node.node.isClickable)))
        ) return@any true
        val target = if (node.isVisible && hasSkipIdentity) clickableTarget(node, snapshot) else null
        if (target == null || !target.isVisibleToUser || !target.isClickable) return@any false
        val targetBounds = Rect().also(target::getBoundsInScreen)
        targetBounds.contains(skipLine.screenBounds.centerX(), skipLine.screenBounds.centerY()) ||
          skipLine.screenBounds.contains(targetBounds.centerX(), targetBounds.centerY())
      }
    if (hasAccessibleSkipTarget) {
      recordWifiDiagnostic(packageName, "splash-skip", "reason=accessible-owner skip=${skipCandidates.size}")
      scheduleSplashSkipRetry(packageName, frame.windowId, frame, followUpDepth)
      return false
    }

    val now = SystemClock.uptimeMillis()
    val actionNow = SystemClock.uptimeMillis()
    if (!visualWindowUnobstructed(root, skipLine.screenBounds)) return rejectScan("splash-control-obscured")
    if (actionNow - lastActionAt < ACTION_COOLDOWN_MS) return false
    val countdownPending = AdSemanticRules.isCountdownSkip(skipLine.compactText) &&
      !AdSemanticRules.isZeroCountdownSkip(skipLine.compactText)
    val attemptStage = if (countdownPending) "countdown" else "ready"
    // Permit one immediate countdown tap and one ready-state retry, without
    // sending repeated touches on every countdown frame. A startup session uses
    // one shared, bounded budget so a swallowed countdown tap is retried later.
    // The China Mobile splash keeps its own single-tap-per-window budget.
    val startupSession = isAppStartup(packageName) && packageName != MOBILE_TRAFFIC_CARD_PACKAGE
    val fingerprint = if (startupSession) {
      "ocr-splash-skip|$packageName|${frame.windowId}|$foregroundEntryAt"
    } else {
      "ocr-splash-skip|$packageName|${frame.windowId}|$attemptStage"
    }
    if (!actionAttempts.tryBegin(fingerprint, actionNow, startup = startupSession)) {
      if (countdownPending) scheduleSplashSkipRetry(packageName, frame.windowId, frame, followUpDepth)
      return false
    }
    lastActionAt = actionNow
    recordWifiDiagnostic(packageName, "splash-skip", "reason=dispatch stage=$attemptStage " +
      "ageMs=${actionNow - frame.capturedAt}")

    if (countdownPending) scheduleSplashSkipRetry(packageName, frame.windowId, frame, followUpDepth)

    Log.i(TAG, "splash-ocr-skip candidate window=${frame.windowId} label=${skipLine.compactText} " +
      "stage=$attemptStage ageMs=${now - frame.capturedAt}")

    val controlBounds = frame.visualButtons.firstOrNull { it.bounds.contains(skipLine.screenBounds) }?.bounds
      ?: skipLine.screenBounds
    val centerX = controlBounds.exactCenterX()
    val centerY = controlBounds.exactCenterY()
    val path = Path().apply {
      moveTo(centerX, centerY)
      lineTo(centerX + 1f, centerY)
    }
    val gesture = GestureDescription.Builder()
      .addStroke(GestureDescription.StrokeDescription(path, 0L, OCR_SKIP_GESTURE_DURATION_MS))
      .build()
    val dispatched = runCatching {
      dispatchAdGesture(gesture, object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
          if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName) ||
            !isEligibleForegroundPackage(packageName)
          ) return
          Log.i(TAG, "ad-action package=$packageName rule=$actionRuleId window=${frame.windowId} " +
            "bounds=$controlBounds gesture=completed result=unconfirmed")
          store.appendEvent(
            type = "skip",
            packageName = packageName,
            ruleId = actionRuleId,
            result = "pending",
            text = "已识别并尝试点击跳过，关闭结果待确认",
          )
          handler.postDelayed({
            if (ensureConsentAndStore() && isAppProcessingEnabled(packageName) &&
              isCurrentForegroundPackage(packageName)
            ) requestOcrScan(packageName, retryOnSignatureMismatch = false, followUpDepth = followUpDepth + 1)
          }, POST_ACTION_RESCAN_DELAY_MS)
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
          if (!ensureConsentAndStore() || !::store.isInitialized) return
          Log.i(TAG, "ad-action package=$packageName rule=$actionRuleId " +
            "window=${frame.windowId} bounds=$controlBounds gesture=cancelled")
          store.appendEvent(
            type = "skip",
            packageName = packageName,
            ruleId = actionRuleId,
            result = "failed",
            text = "跳过手势未完成",
          )
        }
      }, sourceCurrent = {
        canActOnAdSource(packageName, frame.windowId, controlBounds, frame = frame) { _, latest ->
          isOcrWindowCurrent(frame, latest) && isOcrScopeCurrent(frame, latest, "0") &&
            isSemanticSplashPage(latest, frame) &&
            hasOcrBackedSplashAdContext(skipLine.text, controlBounds, skipLine.screenBounds, latest, frame)
        }
      })
    }.getOrDefault(false)
    if (!dispatched) {
      lastScanReason = "ocr-gesture-rejected"
      Log.i(TAG, "ad-action package=$packageName rule=$actionRuleId " +
        "window=${frame.windowId} bounds=$controlBounds gesture=not-dispatched")
      store.appendEvent(
        type = "skip",
        packageName = packageName,
        ruleId = actionRuleId,
        result = "failed",
        text = "跳过手势未能发送",
      )
      return false
    }

    lastScanReason = "ocr-gesture-dispatched"
    if (BuildConfig.DEBUG) {
      Log.d(TAG, "action=$actionRuleId package=$packageName label=${skipLine.text.take(MAX_LOG_LABEL_LENGTH)}")
    }
    return true
  }

  private fun scheduleSplashSkipRetry(
    packageName: String,
    windowId: Int,
    frame: OcrFrame,
    followUpDepth: Int,
    retryDelayMs: Long = SPLASH_OCR_COUNTDOWN_RETRY_DELAY_MS,
  ): Boolean {
    if (followUpDepth >= MAX_ACTION_FOLLOW_UPS) return false
    val key = "$packageName|$windowId"
    if (pendingSplashSkipRetry == key) return false
    pendingSplashSkipRetry = key
    handler.postDelayed({
      if (pendingSplashSkipRetry == key) pendingSplashSkipRetry = null
      if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName) ||
        !isEligibleForegroundPackage(packageName) ||
        !store.isSettingEnabled(ClearScreenStore.KEY_SKIP_SPLASH_VIDEO, true)
      ) return@postDelayed
      val liveRoot = findRootForPackage(packageName) ?: return@postDelayed
      if (liveRoot.windowId != windowId) return@postDelayed
      if (ocrScreenshotPending) {
        scheduleSplashSkipRetry(
          packageName, windowId, frame, followUpDepth + 1, retryDelayMs = retryDelayMs,
        )
        return@postDelayed
      }
      requestOcrScan(
        packageName,
        retryOnSignatureMismatch = false,
        followUpDepth = followUpDepth + 1,
        prioritizeTransientSplash = true,
      )
    }, retryDelayMs)
    return true
  }

  /**
   * The system may bind this service before consent, or keep it bound after
   * consent is withdrawn. Read only the isolated consent record until the
   * user agrees; do not open the rules/log store or inspect another app's UI.
   */
  private fun ensureConsentAndStore(): Boolean {
    if (!privacyConsentStore.hasCurrentConsent()) {
      pauseForMissingConsent()
      return false
    }
    privacyPaused = false
    if (!::store.isInitialized) {
      store = ClearScreenStore(this).apply { prepareAfterConsent() }
    }
    if (adLearning == null) adLearning = ClearScreenAdLearning(this, handler, store, ::learningRoot,
      ::validateLearningPage, { pkg, window, bounds ->
      // The frame already checked protected UI. Rechecking identity and windows
      // here avoids another complete tree read immediately before the action.
      val root = foregroundRoot()
      try { root != null && root.packageName?.toString() == pkg && root.windowId == window &&
        visualWindowUnobstructed(root, bounds) }
      finally { @Suppress("DEPRECATION") root?.recycle() }
    }, { pkg, window, bounds, target -> canActOnAdSource(pkg, window, bounds, target) }, ::scanCurrentForegroundPackage, {
      // A miss continues normal recognition without creating another retry
      // window. The original finite window stays armed while replay reads.
      guardServiceTask("learning-replay-miss") { scanCurrentForegroundPackageInternal(allowRetryWindow = false) }
    }, { gesture, current, sourceCurrent ->
      dispatchAdGesture(gesture, current = current, sourceCurrent = sourceCurrent)
    })
    return true
  }

  private fun canReadLearningPage(): Boolean =
    !serviceDestroyed && privacyConsentStore.hasCurrentConsent() && ::store.isInitialized &&
      store.isMasterEnabled() && !ClearScreenUiCleanup.isActive() &&
      (getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == false

  private fun learningRoot(): AccessibilityNodeInfo? = if (canReadLearningPage()) foregroundRoot() else null

  /** Reuse the learning tree's safety evidence; do not build another OCR snapshot. */
  private fun validateLearningPage(root: AccessibilityNodeInfo, safety: ClearScreenAdLearning.PageSafety): Boolean {
    if (!canReadLearningPage()) return false
    val pkg = root.packageName?.toString().orEmpty()
    val bounds = Rect().also(root::getBoundsInScreen)
    val rule = store.getAppRule(pkg)
    val learningActive = adLearning?.active == true && adLearning?.replayPending != true
    val eligibleWindow = isEligibleAdPackage(pkg)
    val rejected = when {
      !eligibleWindow -> "window"
      !learningActive && (!rule.skipEnabled || rule.whitelist) -> "app-excluded"
      ProtectedUiPolicy.isProtectedScreen(
        packageName = pkg,
        windowClassName = if (pkg == WifiPromotionRules.CALENDAR_PACKAGE_NAME &&
          calendarWindowClass.isNotEmpty() && root.windowId == calendarWindowId
        ) calendarWindowClass else root.className?.toString().orEmpty(),
        visibleLabels = safety.visibleLabels,
        visibleResourceIds = safety.visibleResourceIds,
      ) -> "protected-screen"
      AdDecisionPolicy.isProtectedConfirmation(safety.visibleLabels.map(AdSemanticRules::normalize)) ->
        "confirmation"
      // Password screens stay blocked; a focused editable no longer blanks the
      // whole page during manual selection. Inputs are never candidates (unsafe)
      // and their text never enters learning fingerprints.
      safety.hasVisiblePassword ||
        (safety.hasVisibleFocusedInput &&
          adLearning?.selectionWindowId == null && adLearning?.preparingSelection != true) -> "input"
      !learningActive && !visualWindowUnobstructed(root, bounds) -> "obscured"
      else -> null
    }
    if (rejected != null) {
      if (adLearning?.preparingSelection == true) Log.i("ClearScreenLearning", "entry-rejected=$rejected")
      if (adLearning?.selectionWindowId != null) Log.i("ClearScreenLearning", "selection-rejected=$rejected")
    }
    return rejected == null
  }

  internal fun beginAdLearning() {
    adLearning?.start()
  }

  private fun pauseForMissingConsent() {
    adLearning?.stop()
    if (privacyPaused) return
    privacyPaused = true
    ClearScreenAccessibilityHealth.invalidate()
    ClearScreenSettingsObserver.clear()
    handler.removeCallbacksAndMessages(null)
    eventScans.clear()
    eventScanPosted = false
    lastSnapshot = null
    wifiDiagnostics.clear()
    clearVisualState()
    calendarWindowClass = ""
    calendarWindowId = -1
    adScans.cancel()
    actionAttempts.clear()
    stopMediaWatch()
    observedPlayerPackage = null
    observedPlayerVisible = false
    ocrRequests.cancel()
    releaseOcrRecognizer()
    ocrSignatureRetryPending = false
  }

  private fun isScreenReady(): Boolean =
    (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true &&
      (getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == false

  /** Cancel old evidence and work without changing the user's grant or rules. */
  private fun suspendProcessing(reason: String) {
    if (processingSuspended) return
    processingSuspended = true
    lastResetReason = reason
    adLearning?.stop()
    ClearScreenUiCleanup.stop()
    ClearScreenSettingsObserver.clear()
    handler.removeCallbacksAndMessages(null)
    eventScans.clear()
    eventScanPosted = false
    adScans.cancel()
    stopMediaWatch()
    clearVisualState()
    lastSnapshot = null
    observedPlayerPackage = null
    observedPlayerVisible = false
    ocrSignatureRetryPending = false
    ocrRequests.cancel()
    releaseOcrRecognizer()
    if (Build.VERSION.SDK_INT >= 33) runCatching { clearCache() }
  }

  private inline fun guardServiceTask(stage: String, action: () -> Unit) {
    try { action() } catch (error: RuntimeException) {
      adScans.cancel()
      stopMediaWatch()
      clearVisualState()
      lastSnapshot = null
      lastScanReason = "transient-error"
      Log.w(TAG, "$stage discarded: ${error.javaClass.simpleName}")
    }
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    lastSnapshot = null
    wifiDiagnostics.clear()
    releaseOcrRecognizer()
    if (Build.VERSION.SDK_INT >= 33) runCatching { clearCache() }
  }

  private fun releaseOcrRecognizer() = synchronized(recognizerLock) {
    if (ocrRequests.busy()) releaseRecognizerWhenIdle = true
    else {
      textRecognizer?.let { runCatching { it.close() } }
      textRecognizer = null
      releaseRecognizerWhenIdle = false
    }
  }

  private fun finishOcrRequest(request: OcrRequestGate.Request) {
    ocrRequests.finish(request)
    synchronized(recognizerLock) {
      if (serviceDestroyed || releaseRecognizerWhenIdle) releaseOcrRecognizer()
    }
    if (!serviceDestroyed) handler.post {
      handler.removeCallbacks(releaseIdleRecognizer)
      handler.postDelayed(releaseIdleRecognizer, 60_000L)
      if (!ocrScreenshotPending && pendingStartupOcrPackage != null) {
        handler.removeCallbacks(startupOcrTick)
        handler.post(startupOcrTick)
      }
    }
  }

  private fun queueStartupOcr(packageName: String, delayMs: Long = 0L) {
    if (!adScans.isStartup(packageName, SystemClock.uptimeMillis()) && !isAppStartup(packageName)) return
    pendingStartupOcrPackage = packageName
    handler.removeCallbacks(startupOcrTick)
    if (!ocrScreenshotPending) handler.postDelayed(startupOcrTick, delayMs)
  }

  internal fun isOcrStalled(): Boolean = ocrRequests.stalled(SystemClock.uptimeMillis())

  private fun boundedScreenshot(source: Bitmap): Bitmap? {
    val software = runCatching { source.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
    val edge = maxOf(software.width, software.height)
    if (edge <= 1_920) return software
    val scale = 1_920f / edge
    return try {
      runCatching { Bitmap.createScaledBitmap(software, (software.width * scale).toInt().coerceAtLeast(1),
        (software.height * scale).toInt().coerceAtLeast(1), true) }.getOrNull()
    } finally { software.recycle() }
  }

  private data class OcrCapture(
    val rootBounds: Rect, val windowId: Int, val signature: String,
    val ocrNodeStates: Map<String, OcrNodeIdentity>, val nodeCount: Int, val closeTargets: List<Rect>,
  )

  private fun captureOcrEvidence(packageName: String, confirmVisualTarget: Boolean): OcrCapture? {
    val root = findRootForPackage(packageName) ?: return null
    val snapshot = AccessibilitySnapshot.capture(root)
    return try {
      if (isProtectedTimeSensitiveSnapshot(root, snapshot) ||
        AdDecisionPolicy.isProtectedConfirmation(snapshot.nodes.filter { it.isVisible }.map { it.compactLabel }) ||
        snapshot.nodes.any { it.isVisible && (it.isPassword || (it.isEditable && it.isFocused)) }) {
        recordWifiDiagnostic(packageName, "ocr-request", "reason=protected-screen")
        null
      } else {
        val probe = availableLateVisualProbe(packageName, snapshot.windowId)
        if (!isAppStartup(packageName) && !hasConfirmedAdSource(snapshot) && startupAdScopes(snapshot).isEmpty() &&
          !hasPendingAdUi(snapshot) &&
          pendingVisualAction?.windowId != snapshot.windowId && !confirmVisualTarget && probe == null &&
          !(snapshot.nodes.any { it.isVisible && isOverlayLayer(it) } && store.getScreenshotAdRules(packageName).isNotEmpty())
        ) return null
        probe?.captured = true
        OcrCapture(Rect(snapshot.rootBounds), snapshot.windowId, snapshot.signature,
          snapshot.ocrNodeStates, snapshot.nodes.size,
          (visualCloseTargets(snapshot) + floatingShapeSearchTargets(snapshot)).distinct())
      }
    } finally {
      // Async OCR retains only identities and geometry, never live UI nodes.
      snapshot.nodes.forEach { @Suppress("DEPRECATION") it.node.recycle() }
    }
  }

  @Suppress("DEPRECATION")
  private fun screenshotDisplayBounds(): Rect? {
    val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
    val size = Point().also(display::getRealSize)
    return Rect(0, 0, size.x, size.y).takeIf(::hasUsableBounds)
  }

  private fun mapOcrBounds(bounds: Rect, imageWidth: Int, imageHeight: Int, displayBounds: Rect): Rect? =
    AdGeometryRules.mapScreenshotBox(
      bounds.toBox(), imageWidth, imageHeight, displayBounds.width(), displayBounds.height(),
    )?.let { Rect(it.left, it.top, it.right, it.bottom) }

  /** Uses local ownership and independent evidence, with no screen-corner gate. */
  private fun findUnifiedAdScope(
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
    targetBounds: Rect,
    label: AdSemanticRules.ControlLabel,
    owner: ScreenNode? = null,
    forVisualTouch: Boolean = false,
    screenshotRules: List<AdScreenshotRule> = emptyList(),
  ): UnifiedAdScope? {
    val density = resources.displayMetrics.density.toDouble()
    val rootArea = snapshot.rootBounds.width().toLong() * snapshot.rootBounds.height()
    if (rootArea <= 0) return null
    if (!isSafeAdTarget(snapshot, targetBounds, owner)) return null
    if (owner != null && owner.path == snapshot.caiyunPoster?.close?.path) return null
    val currentFrame = frame?.takeIf { isOcrWindowCurrent(it, snapshot) &&
      screenshotDisplayBounds() == it.displayBounds }
    val needsIndependentEvidence = !hasConfirmedAdSource(snapshot, targetBounds, owner?.node, currentFrame)
    if (needsIndependentEvidence &&
      snapshot.nodes.any { it.isVisible && (it.isPassword || it.isEditable && it.isFocused) }
    ) return null
    val scopes = snapshot.nodes.asSequence().filter { scope ->
      scope.isVisible && !scope.isScrollable && scope.bounds.contains(targetBounds) &&
        scope.bounds.width().toLong() * scope.bounds.height() > targetBounds.width().toLong() * targetBounds.height() * 2 &&
        (owner == null || owner.path == scope.path || AdDecisionPolicy.isDescendantOf(owner.path, scope.path))
    }.sortedBy { it.bounds.width().toLong() * it.bounds.height() }
    for (scope in scopes) {
      // OCR is optional for a structurally marked ad subtree. A stale frame
      // loses its text evidence, while the fresh accessibility tree can still
      // prove that an ad container owns both the creative and control.
      val scopedFrame = currentFrame?.takeIf { isOcrScopeCurrent(it, snapshot, scope.path) }
      if (forVisualTouch && scopedFrame == null) continue
      val local = snapshot.nodes.filter { it.isVisible &&
        (it.path == scope.path || AdDecisionPolicy.isDescendantOf(it.path, scope.path)) }
      if (local.any { it.isScrollable || SCROLL_CONTAINER_CLASSES.any(it.className::contains) ||
          it.isEditable || it.isPassword || it.controlLabels.any(AdSemanticRules::isSensitiveUiContext) }
      ) continue
      val areaRatio = scope.bounds.width().toLong() * scope.bounds.height() / rootArea.toDouble()
      val fullScreen = areaRatio >= 0.82
      if (fullScreen && VideoAdRules.isSupported(snapshot.packageName) && hasPlayerSurface(snapshot) &&
        label.kind != AdSemanticRules.ControlKind.SKIP && !label.explicitAd &&
        (owner == null || owner.ancestorRegions.none { it.path != "0" &&
          AdControlEvidenceRules.isAdStructureNode(it.resourceId, it.className) })
      ) continue
      if (fullScreen && local.any { it.isVisible &&
          (it.isScrollable || SCROLL_CONTAINER_CLASSES.any(it.className::contains) ||
            it.controlLabels.any { value -> normalizeLabel(value) in setOf(
              "倍速", "选集", "弹幕", "退出全屏", "退出播放", "登录", "注册", "支付", "同意", "不同意") }) }
      ) continue
      val visuals = local.filter { it.node != owner?.node && isVisualCreativeNode(it) &&
        it.bounds.width().toLong() * it.bounds.height() >= rootArea * (if (fullScreen) 0.36 else 0.008) }
      val structuralAd = hasStructuralAdCreative(local, visuals, owner?.path, targetBounds)
      val rasterCreative = fullScreen && scopedFrame?.rasterCreative == true &&
        scopedFrame.visualButtons.any { it.bounds == targetBounds }
      val texts = scopedFrame?.let { current ->
        (current.lines + current.elements).filter { scope.bounds.contains(it.screenBounds) }
      }.orEmpty()
      if (texts.any { AdSemanticRules.isBlockedControlLabel(it.text) || ProtectedUiPolicy.isProtectedText(it.text) ||
          normalizeLabel(it.text) in setOf("新手引导", "操作教程", "支付确认", "身份验证", "权限请求") }
        || AdDecisionPolicy.isProtectedConfirmation(texts.map { it.compactText })
      ) continue
      val nativeCopy = local.flatMap { node -> node.controlLabels.map { AdCreativeRules.Text(it, node.bounds.toBox()) } }
      val composition = texts.map { AdCreativeRules.Text(it.text, it.screenBounds.toBox()) } + nativeCopy
      val semanticSplash = fullScreen && AdCreativeRules.hasRedirectSplashComposition(
        composition, targetBounds.toBox(), snapshot.rootBounds.toBox(),
      )
      val screenshotRule = matchScreenshotAdRule(snapshot, scope, visuals, scopedFrame, nativeCopy,
        targetBounds, label, screenshotRules, fullScreen, rasterCreative)
      if (visuals.isEmpty() && !rasterCreative && !semanticSplash && screenshotRule == null) continue
      val badge = if (fullScreen) composition.any {
        isScopeAdBadge(it.value, needsIndependentEvidence) &&
          it.bounds.width <= snapshot.rootBounds.width() * 0.25 &&
          it.bounds.height <= snapshot.rootBounds.height() * 0.08
      } else hasAdBadgeNearCreative(local, texts, visuals, targetBounds, snapshot.rootBounds, density,
        explicitOnly = needsIndependentEvidence)
      val redirectTexts = texts.filter { AdControlEvidenceRules.hasRedirectDisclosure(it.text) }
      val redirect = redirectTexts.isNotEmpty() || local.any { peer -> peer.node != owner?.node &&
        peer.controlLabels.any(AdControlEvidenceRules::hasRedirectDisclosure) }
      val sdk = local.any { it.node != owner?.node && AdControlEvidenceRules.isAdContainer(it.resourceId) }
      val promotionalOverlay = !forVisualTouch && owner != null && scope.depth > 0 &&
        label.kind != AdSemanticRules.ControlKind.SKIP && !AdSemanticRules.isContextualAdDismissal(label.value) &&
        AdControlEvidenceRules.isPromotionOverlay(scope.resourceId, scope.className) &&
        visuals.any { creative ->
          val bounds = creative.bounds
          scope.bounds.contains(bounds) && !Rect.intersects(bounds, targetBounds) &&
            (AdCopyCatalog.hasPromotionCopy(joinOcrLineText(scopedFrame?.lines.orEmpty().filter {
              bounds.contains(it.screenBounds)
            })) || AdCopyCatalog.hasPromotionCopy(local.asSequence().filter {
              it.node != owner.node && bounds.contains(it.bounds)
            }.sortedWith(compareBy<ScreenNode> { it.bounds.top }.thenBy { it.bounds.left })
              .flatMap { it.controlLabels.asSequence() }.distinct().joinToString(" ")))
        }
      val readyCountdown = label.kind == AdSemanticRules.ControlKind.SKIP &&
        AdSemanticRules.isCountdownSkip(label.value) &&
        SystemClock.uptimeMillis() - foregroundEntryAt in 0L..STARTUP_CONTROL_WINDOW_MS
      val downloadSplash = fullScreen && isAppStartup(snapshot.packageName) &&
        label.kind == AdSemanticRules.ControlKind.SKIP &&
        composition.any { isExplicitAdBadge(normalizeLabel(it.value)) &&
          it.bounds.width <= snapshot.rootBounds.width() * 0.25 &&
          it.bounds.height <= snapshot.rootBounds.height() * 0.08 } &&
        composition.any { text -> AdControlEvidenceRules.isDownloadAction(text.value) &&
          text.bounds.top > targetBounds.bottom &&
          text.bounds.centerY >= scope.bounds.top + scope.bounds.height() * 0.60 }
      val evidence = AdControlEvidenceRules.Evidence(
        visual = visuals.isNotEmpty() || rasterCreative || semanticSplash, badge = badge, redirect = redirect,
        callToAction = texts.any { AdControlEvidenceRules.hasCallToAction(it.text) } ||
          local.any { it.controlLabels.any(AdControlEvidenceRules::hasCallToAction) },
        adContainer = sdk, fullScreen = fullScreen, readyCountdown = readyCountdown,
        structuralAdContainer = structuralAd, downloadSplash = downloadSplash, promotionalOverlay = promotionalOverlay,
      )
      if (screenshotRule == null && (!evidence.permits(label) ||
        needsIndependentEvidence && !structuralAd && !promotionalOverlay && (!badge || fullScreen && !redirect && !downloadSplash)
      )) { rejectControl("insufficient-ad-evidence"); continue }
      // Even a fully evidenced ad does not authorize a broad parent click area.
      if (!AdControlEvidenceRules.isIndependentControl(targetBounds.toBox(), targetBounds.toBox(),
          scope.bounds.toBox(), snapshot.rootBounds.toBox(), density,
          label.kind == AdSemanticRules.ControlKind.GLYPH)
      ) { rejectControl("oversize-target"); continue }
      val learnedPopup = screenshotRule != null && (!fullScreen || isScreenshotPopupScope(scope, scopedFrame))
      val overlay = promotionalOverlay || learnedPopup ||
        !fullScreen && isOverlayLayer(scope) && areaRatio >= 0.12
      if (forVisualTouch) {
        val enabledSetting = if (learnedPopup || !fullScreen) ClearScreenStore.KEY_CLOSE_POPUP_ADS
          else ClearScreenStore.KEY_SKIP_SPLASH_VIDEO
        if (!store.isSettingEnabled(enabledSetting, true)) continue
        if (screenshotRule == null && !evidence.permitsVisualTouch(label) &&
          (!overlay || scope.depth == 0 || label.kind == AdSemanticRules.ControlKind.SKIP ||
            !hasVisualPopupEvidence(visuals, texts, targetBounds, snapshot.rootBounds))
        ) continue
      }
      return UnifiedAdScope(scope.path, Rect(scope.bounds), evidence, overlay,
        (scope.path + "|" + scope.resourceId + "|" + scope.bounds + "|" + evidence +
          "|" + visuals.map { it.bounds }.distinct() +
          "|" + redirectTexts.map { it.compactText }.distinct().sorted() +
          "|structural=$structuralAd|${screenshotRule?.key}").hashCode(), screenshotRule?.key)
    }
    rejectControl("unowned-ad-control")
    return null
  }

  private fun matchScreenshotAdRule(
    snapshot: AccessibilitySnapshot,
    scope: ScreenNode,
    visuals: List<ScreenNode>,
    frame: OcrFrame?,
    nativeCopy: List<AdCreativeRules.Text>,
    targetBounds: Rect,
    label: AdSemanticRules.ControlLabel,
    rules: List<AdScreenshotRule>,
    fullScreen: Boolean,
    rasterCreative: Boolean,
  ): AdScreenshotRule? {
    if (rules.isEmpty() || AdSemanticRules.isContextualAdDismissal(label.value)) return null
    val ocrCopy = frame?.lines.orEmpty().map { AdCreativeRules.Text(it.text, it.screenBounds.toBox()) }
    // The root of an ordinary app is never a popup. A splash-sized scene needs a real creative.
    val regions = when {
      isScreenshotPopupScope(scope, frame) -> listOf(scope.bounds)
      fullScreen && isAppStartup(snapshot.packageName) && rasterCreative -> listOf(scope.bounds)
      fullScreen && isAppStartup(snapshot.packageName) -> visuals.map { it.bounds }.filter(scope.bounds::contains)
      !fullScreen && scope.depth > 0 -> visuals.map { it.bounds }.filter { bounds ->
        scope.bounds.contains(bounds) && !Rect.intersects(bounds, targetBounds) &&
          Rect(bounds).apply {
            inset(-(snapshot.rootBounds.width() * 0.05).toInt(), -(snapshot.rootBounds.height() * 0.08).toInt())
          }.contains(targetBounds)
      }
      else -> emptyList()
    }
    return regions.asSequence().mapNotNull { region ->
      val bounds = region.toBox()
      val copy = AdScreenshotRule.copyIn(nativeCopy, bounds) + AdScreenshotRule.copyIn(ocrCopy, bounds)
      rules.singleOrNull { it.matches(copy) }
    }.firstOrNull()
  }

  private fun isScreenshotPopupScope(scope: ScreenNode, frame: OcrFrame?): Boolean =
    if (scope.depth > 0) isOverlayLayer(scope) || AdControlEvidenceRules.isPromotionOverlay(scope.resourceId, scope.className)
    else frame?.displayBounds?.let {
      scope.bounds.height() < it.height() * 0.78 && scope.bounds.width() >= it.width() * 0.30
    } == true

  /** The small close button must be separate from the poster and its download or redirect action. */
  private fun hasVisualPopupEvidence(
    visuals: List<ScreenNode>, texts: List<OcrLine>, targetBounds: Rect, screenBounds: Rect,
  ): Boolean = visuals.any { visual ->
    val creative = visual.bounds
    if (Rect.intersects(creative, targetBounds) ||
      creative.width() < screenBounds.width() * 0.32 || creative.height() < screenBounds.height() * 0.16
    ) return@any false
    val adjacent = Rect(creative).apply {
      inset(-(screenBounds.width() * 0.04).toInt(), -(screenBounds.height() * 0.08).toInt())
    }
    if (!adjacent.contains(targetBounds)) return@any false
    val posterTexts = texts.filter { creative.contains(it.screenBounds) }
    posterTexts.any { it.screenBounds.width() <= creative.width() * 0.25 &&
      it.screenBounds.height() <= creative.height() * 0.13 && isExplicitAdBadge(it.compactText) } &&
      posterTexts.any { AdControlEvidenceRules.isDownloadAction(it.text) ||
        AdControlEvidenceRules.hasRedirectDisclosure(it.text) }
  }

  /** Requires one marked ad root to own both the visual creative and close target. */
  private fun hasStructuralAdCreative(
    local: List<ScreenNode>,
    visuals: List<ScreenNode>,
    ownerPath: String?,
    candidateBounds: Rect? = null,
  ): Boolean {
    if (visuals.isEmpty()) return false
    return local.any { root ->
      AdControlEvidenceRules.isAdStructureNode(root.resourceId, root.className) &&
        (ownerPath == null || ownerPath == root.path ||
          AdDecisionPolicy.isDescendantOf(ownerPath, root.path)) &&
        (candidateBounds == null || root.bounds.contains(candidateBounds)) &&
        visuals.any { creative ->
          creative.path == root.path || AdDecisionPolicy.isDescendantOf(creative.path, root.path)
        }
    }
  }

  private fun isScopeAdBadge(value: String, explicitOnly: Boolean): Boolean =
    if (explicitOnly) isExplicitAdBadge(normalizeLabel(value)) else AdControlEvidenceRules.isAdBadge(value)

  /** Bind an explicit ad disclosure and the candidate to the same visual creative. */
  private fun hasAdBadgeNearCreative(
    local: List<ScreenNode>,
    texts: List<OcrLine>,
    visuals: List<ScreenNode>,
    targetBounds: Rect?,
    screenBounds: Rect,
    density: Double,
    explicitOnly: Boolean = false,
  ): Boolean {
    if (visuals.isEmpty() || !hasUsableBounds(screenBounds)) return false
    val maxBadgeHeight = (64 * density).toInt()
    val badgeBounds = texts.filter { it.screenBounds.height() <= maxBadgeHeight &&
      isScopeAdBadge(it.text, explicitOnly) }.map { it.screenBounds } +
      local.filter { it.bounds.height() <= maxBadgeHeight &&
        it.controlLabels.any { value -> isScopeAdBadge(value, explicitOnly) } }.map { it.bounds }
    if (badgeBounds.isEmpty()) return false

    for (visual in visuals) {
      val paddingX = maxOf((screenBounds.width() * 0.06f).toInt(), (24 * density).toInt())
      val paddingY = maxOf((screenBounds.height() * 0.04f).toInt(), (24 * density).toInt())
      val creative = visual.bounds
      val nearby = Rect(
        (creative.left - paddingX).coerceAtLeast(screenBounds.left),
        (creative.top - paddingY).coerceAtLeast(screenBounds.top),
        (creative.right + paddingX).coerceAtMost(screenBounds.right),
        (creative.bottom + paddingY).coerceAtMost(screenBounds.bottom),
      )
      if (badgeBounds.any { nearby.contains(it.centerX(), it.centerY()) } &&
        (targetBounds == null || nearby.contains(targetBounds.centerX(), targetBounds.centerY()))
      ) return true
    }
    return false
  }

  private fun findUnifiedControlCandidate(
    node: ScreenNode,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
    screenshotRules: List<AdScreenshotRule>,
  ): DetectionAction? {
    if (!node.isVisible || !node.isEnabled) return null
    val currentFrame = frame?.takeIf {
      isOcrWindowCurrent(it, snapshot) && isOcrScopeCurrent(it, snapshot, node.path)
    }
    val nativeLabel = AdSemanticRules.controlLabel(node.controlLabels)
    val ocrLabels = currentFrame?.controlText?.filter { node.bounds.contains(it.screenBounds) }.orEmpty()
    val target = clickableTarget(node, snapshot) ?: run { rejectControl("no-accessible-target"); return null }
    val bounds = Rect().also(target::getBoundsInScreen)
    val targetNode = snapshot.nodes.firstOrNull { it.node == target } ?: return null
    val structuralCloseResource = hasAdCloseResourceId(node.resourceId) ||
      hasAdCloseResourceId(target.viewIdResourceName.orEmpty().lowercase(Locale.ROOT))
    if (nativeLabel == null && ocrLabels.isEmpty() && !structuralCloseResource) return null
    if (!target.isVisibleToUser || !target.isEnabled || targetNode.isScrollable ||
      isUnsafeCaiyunRedirectClickTarget(target, snapshot.packageName)
    ) { rejectControl("target-unavailable"); return null }
    val texts = currentFrame?.controlText?.filter { bounds.contains(it.screenBounds) }.orEmpty()
    val label = nativeLabel ?: texts.mapNotNull { AdSemanticRules.controlLabel(listOf(it.text)) }
      .distinctBy { it.kind }.singleOrNull() ?: if (structuralCloseResource) {
        AdSemanticRules.ControlLabel("关闭广告", AdSemanticRules.ControlKind.CLOSE, true)
      } else return null
    val controlNodes = snapshot.nodes.filter { it.isVisible &&
      (it.path == targetNode.path || AdDecisionPolicy.isDescendantOf(it.path, targetNode.path)) }
    if (controlNodes.any { it.isScrollable || it.isEditable || it.isPassword ||
        it.controlLabels.any { value ->
          !AdSemanticRules.isNeutralControlLabel(value) && !AdSemanticRules.isControlCounter(value) &&
            AdSemanticRules.controlLabel(listOf(value))?.kind != label.kind
        } } || currentFrame?.lines.orEmpty().any { bounds.contains(it.screenBounds.centerX(), it.screenBounds.centerY()) &&
          (AdSemanticRules.isBlockedControlLabel(it.text) || AdSemanticRules.hasPendingSkipHint(listOf(it.text))) }
    ) { rejectControl("business-or-waiting-control"); return null }
    val labelBounds = texts.firstOrNull {
      AdSemanticRules.controlLabel(listOf(it.text))?.kind == label.kind
    }?.screenBounds ?: node.bounds
    if (!AdControlEvidenceRules.isIndependentControl(bounds.toBox(), labelBounds.toBox(),
        snapshot.rootBounds.toBox(), snapshot.rootBounds.toBox(), resources.displayMetrics.density.toDouble(),
        label.kind == AdSemanticRules.ControlKind.GLYPH)
    ) { rejectControl("oversize-target"); return null }
    val scope = findUnifiedAdScope(snapshot, currentFrame, bounds, label, targetNode,
      screenshotRules = screenshotRules) ?: return null
    val category = when {
      scope.evidence.promotionalOverlay -> DetectionCategory.POPUP
      scope.screenshotRuleKey != null && scope.overlay -> DetectionCategory.POPUP
      scope.evidence.fullScreen || label.kind == AdSemanticRules.ControlKind.SKIP -> DetectionCategory.SPLASH_VIDEO
      scope.overlay -> DetectionCategory.POPUP
      else -> DetectionCategory.FEED
    }
    val setting = when (category) {
      DetectionCategory.SPLASH_VIDEO -> ClearScreenStore.KEY_SKIP_SPLASH_VIDEO
      DetectionCategory.POPUP -> ClearScreenStore.KEY_CLOSE_POPUP_ADS
      DetectionCategory.FEED -> ClearScreenStore.KEY_CLOSE_FEED_ADS
    }
    if (!store.isSettingEnabled(setting, true)) return null
    return DetectionAction(
      target, bounds, score = if (scope.overlay) 188 else 160, minimumScore = 150,
      actionPriority = if (scope.overlay) 0 else 2, ruleId = UNIFIED_CONTROL_RULE,
      label = "广告关闭控件", successText = "已关闭广告", category = category,
      allowVerifiedTouchFallback = texts.any { AdSemanticRules.controlLabel(listOf(it.text))?.kind == label.kind },
      touchEvidenceScope = scope.path, foregroundOverlay = scope.overlay,
      screenshotRuleKey = scope.screenshotRuleKey,
    )
  }

  private fun runDynamicAdRetry(ticket: AdScanCoordinator.Ticket) {
    if (!adScans.isCurrent(ticket)) return
    val packageName = ticket.packageName
    if (!ensureConsentAndStore() || !isAppProcessingEnabled(packageName, allowPendingReplay = true) ||
      !isEligibleForegroundPackage(packageName)
    ) {
      adScans.cancel(ticket)
      return
    }
    val root = findRootForPackage(packageName)
    if (root == null || root.windowId != ticket.windowId) {
      adScans.cancel(ticket)
      return
    }
    if (adLearning?.replayPending == true || adLearning?.preparingSelection == true) {
      // The replay's worker checks protected UI on both reads. Keep this
      // finite retry ticket alive without competing for the same tree.
      postNextAdScan(ticket)
      return
    }
    if (isProtectedTimeSensitiveWindow(root, packageName)) {
      adScans.cancel(ticket)
      return
    }
    if (tryHandlePackage(packageName)) {
      if (adLearning?.replayPending == true) postNextAdScan(ticket) else adScans.cancel(ticket)
      return
    }
    // A splash drawn after the first frame may expose no accessibility nodes.
    // The finite startup session must also re-read its pixels without a node hint.
    val snapshot = snapshotForHints(root)
    val waitingForSplash = trackedStartupSplash(snapshot) != null
    if (waitingForSplash) ticket.extended = true
    val startup = waitingForSplash || adScans.isStartup(packageName, SystemClock.uptimeMillis(), ticket.windowId)
    if (startup || availableLateVisualProbe(packageName, root.windowId) != null || hasPendingAdUi(snapshot)) {
      requestOcrScan(packageName, prioritizeTransientSplash = startup)
    }
    postNextAdScan(ticket)
  }

  private fun verifiedStartupAdScopes(snapshot: AccessibilitySnapshot): List<ScreenNode> {
    if (adSdkWindow == AdSdkWindow(snapshot.packageName, snapshot.windowId)) {
      return listOfNotNull(snapshot.nodesByPath["0"])
    }
    val known = (snapshot.splashAdContainers + snapshot.adSourceContainers).distinctBy { it.path }
    if (known.isNotEmpty()) return known
    // Many app-open ads render inside a plain root layout without a known SDK
    // id or class. Inside the startup window, a full-screen non-scrollable page
    // with a large visual creative is a safe generic scope; the control itself
    // still has to pass the compact independent skip/close checks.
    if (isAppStartup(snapshot.packageName) && startupScreenAllowed(snapshot) &&
      isSemanticSplashPage(snapshot) && hasLargeSplashCreative(snapshot)) {
      return listOfNotNull(snapshot.nodesByPath["0"])
    }
    return emptyList()
  }

  private fun observeStartupSplash(snapshot: AccessibilitySnapshot) {
    val first = firstStartupSplash
    if (first != null) {
      if (!first.ended && (trackedStartupSplash(snapshot) == null || !startupScreenAllowed(snapshot))) first.ended = true
      return
    }
    if (!isAppStartup(snapshot.packageName) || !startupScreenAllowed(snapshot)) return
    val rootArea = snapshot.rootBounds.width().toLong() * snapshot.rootBounds.height()
    val scope = verifiedStartupAdScopes(snapshot).firstOrNull {
      it.bounds.width().toLong() * it.bounds.height() >= rootArea * 0.75 &&
        it.bounds.contains(snapshot.rootBounds.centerX(), snapshot.rootBounds.centerY())
    } ?: return
    firstStartupSplash = StartupSplash(snapshot.packageName, snapshot.windowId, scope.path,
      scope.resourceId, scope.className, Rect(scope.bounds))
  }

  private fun trackedStartupSplash(snapshot: AccessibilitySnapshot): ScreenNode? {
    val first = firstStartupSplash ?: return null
    if (first.ended || first.packageName != snapshot.packageName || first.windowId != snapshot.windowId ||
      SystemClock.uptimeMillis() - foregroundEntryAt !in 0L..STARTUP_SPLASH_WAIT_MS
    ) return null
    verifiedStartupAdScopes(snapshot).singleOrNull {
      it.path == first.path && it.resourceId == first.resourceId &&
        it.className == first.className && it.bounds == first.bounds
    }?.let { return it }
    if (first.path == "0") {
      val root = snapshot.nodesByPath["0"] ?: return null
      return root.takeIf {
        it.resourceId == first.resourceId && it.className == first.className && it.bounds == first.bounds &&
          startupScreenAllowed(snapshot) && isSemanticSplashPage(snapshot) && hasLargeSplashCreative(snapshot)
      }
    }
    return null
  }

  private fun startupScreenAllowed(snapshot: AccessibilitySnapshot): Boolean =
    store.isSettingEnabled(ClearScreenStore.KEY_SKIP_SPLASH_VIDEO, true) &&
      snapshot.nodes.none { it.isVisible && (it.isPassword || it.isEditable && it.isFocused) } &&
      !AdDecisionPolicy.isProtectedConfirmation(snapshot.nodes.filter { it.isVisible }.map { it.compactLabel })

  private fun startupAdScopes(
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame? = null,
    ownedAction: DetectionAction? = null,
  ): List<ScreenNode> {
    val scopes = if (isAppStartup(snapshot.packageName)) {
      val verified = verifiedStartupAdScopes(snapshot)
      if (verified.isNotEmpty()) verified
      else if (frame != null && startupScreenAllowed(snapshot) &&
        isSemanticSplashPage(snapshot, frame) && frame.rasterCreative
      ) listOfNotNull(snapshot.nodesByPath["0"]) else emptyList()
    } else if (ownedAction?.let { ownsStartupNativeTouch(snapshot.packageName, it) } == true) {
      verifiedStartupAdScopes(snapshot).ifEmpty { listOfNotNull(trackedStartupSplash(snapshot)) }
    } else listOfNotNull(trackedStartupSplash(snapshot))
    return if (scopes.isNotEmpty() && startupScreenAllowed(snapshot)) scopes else emptyList()
  }

  private fun ownsStartupControl(snapshot: AccessibilitySnapshot, scope: ScreenNode, bounds: Rect, owner: ScreenNode? = null): Boolean =
    isSafeAdTarget(snapshot, bounds, owner) && scope.bounds.contains(bounds) &&
      (owner == null || owner.path != snapshot.caiyunPoster?.close?.path &&
        AdDecisionPolicy.isDescendantOf(owner.path, scope.path))

  private fun startupOcrOwnsControl(frame: OcrFrame, snapshot: AccessibilitySnapshot, scope: ScreenNode, bounds: Rect): Boolean =
    ownsStartupControl(snapshot, scope, bounds) && startupTargetMatchesFrame(frame, snapshot, scope.path)

  private fun startupOcrCurrent(frame: OcrFrame, snapshot: AccessibilitySnapshot, label: String): Boolean {
    val age = SystemClock.uptimeMillis() - frame.capturedAt
    if (!isOcrWindowCurrent(frame, snapshot) || age !in 0L..STARTUP_OCR_ACTION_MAX_AGE_MS) return false
    val remaining = AdSemanticRules.readySkipCountdownMillis(label) ?: return true
    return if (remaining == 0L) age <= 350L else age + 100L < remaining
  }

  private fun startupTargetMatchesFrame(frame: OcrFrame, snapshot: AccessibilitySnapshot, path: String): Boolean {
    val before = frame.nodeStates[path] ?: return false
    val live = snapshot.ocrNodeStates[path] ?: return false
    // SDKs can rebuild a node while its role, bounds and state stay the same.
    return before.copy(sourceIdentity = live.sourceIdentity) == live
  }

  /** Startup uses the current ad source first, then identifies its dismiss control. */
  private fun findStartupControl(
    snapshot: AccessibilitySnapshot, frame: OcrFrame?, ownedAction: DetectionAction? = null,
  ): DetectionAction? {
    val adScopes = startupAdScopes(snapshot, frame, ownedAction)
    if (adScopes.isEmpty()) return null
    val candidates = snapshot.nodes.asSequence().filter {
      it.isVisible && it.isEnabled && !it.isEditable && !it.isPassword && !it.isScrollable &&
        !it.node.isCheckable && !isUnsafeCaiyunRedirectClickNode(it, snapshot) &&
        !AdSemanticRules.isBusinessControlResource(it.resourceId)
    }.mapNotNull { node ->
      val target = clickableTarget(node, snapshot) ?: return@mapNotNull null
      val owner = snapshot.nodes.firstOrNull { it.node == target } ?: return@mapNotNull null
      if (!owner.isEnabled || owner.isScrollable || target.isCheckable ||
        adScopes.none { ownsStartupControl(snapshot, it, owner.bounds, owner) } ||
        isUnsafeCaiyunRedirectClickTarget(target, snapshot.packageName)) return@mapNotNull null
      val ocrLabels = frame?.controlText?.filter { line ->
        node.bounds.contains(line.screenBounds) && startupOcrCurrent(frame, snapshot, line.text)
      }.orEmpty()
      val nativeLabel = StartupControlRules.label(node.controlLabels)
      val resourceLabel = if (node.controlLabels.all {
          AdSemanticRules.isNeutralControlLabel(it) || AdSemanticRules.isControlCounter(it)
        }) {
          when {
            isSourceSpecificClose(snapshot.packageName, node.resourceId) ||
              hasAdCloseResourceId(node.resourceId) || hasGenericCloseResourceId(node.resourceId) ->
              AdSemanticRules.ControlLabel("关闭", AdSemanticRules.ControlKind.CLOSE, false)
            AdSemanticRules.isSkipResource(node.resourceId) ->
              AdSemanticRules.ControlLabel("跳过", AdSemanticRules.ControlKind.SKIP, false)
            else -> null
          }
        } else null
      val label = nativeLabel ?: resourceLabel ?:
        ocrLabels.firstNotNullOfOrNull { StartupControlRules.label(listOf(it.text)) }
      if (label == null) return@mapNotNull null
      val local = snapshot.nodes.filter { it.isVisible &&
        (it.path == owner.path || AdDecisionPolicy.isDescendantOf(it.path, owner.path)) }
      if (local.any { it.isScrollable || it.isEditable || it.isPassword || it.node.isCheckable ||
          AdSemanticRules.isBusinessControlResource(it.resourceId) ||
          it.controlLabels.any { value -> AdSemanticRules.isBlockedControlLabel(value) ||
            AdSemanticRules.isSensitiveUiContext(value) }
        } || frame?.takeIf { isOcrWindowCurrent(it, snapshot) }?.lines.orEmpty().any {
          owner.bounds.contains(it.screenBounds.centerX(), it.screenBounds.centerY()) &&
            (AdSemanticRules.isBlockedControlLabel(it.text) || AdSemanticRules.hasPendingSkipHint(listOf(it.text)))
        }) return@mapNotNull null
      val labelBounds = ocrLabels.firstOrNull {
        StartupControlRules.label(listOf(it.text))?.kind == label.kind
      }?.screenBounds ?: node.bounds
      if (!AdControlEvidenceRules.isIndependentControl(owner.bounds.toBox(), labelBounds.toBox(),
          snapshot.rootBounds.toBox(), snapshot.rootBounds.toBox(), resources.displayMetrics.density.toDouble(),
          label.kind == AdSemanticRules.ControlKind.GLYPH)) return@mapNotNull null
      if (nativeLabel == null && resourceLabel == null && ocrLabels.isNotEmpty() &&
        (frame == null || !startupTargetMatchesFrame(frame, snapshot, owner.path))) return@mapNotNull null
      if (label.kind == AdSemanticRules.ControlKind.GLYPH && nativeLabel == null && resourceLabel == null &&
        frame?.visualCloseGlyphs.orEmpty().none { owner.bounds.contains(it.screenBounds) }) return@mapNotNull null
      label.kind to DetectionAction(target, Rect(owner.bounds), score = 200, minimumScore = 200, actionPriority = 0,
        ruleId = STARTUP_CONTROL_RULE, label = "开屏广告关闭控件", successText = "已关闭开屏广告",
        category = DetectionCategory.SPLASH_VIDEO,
        allowVerifiedTouchFallback = frame != null && ocrLabels.any {
          StartupControlRules.label(listOf(it.text)) != null
        }, touchEvidenceScope = owner.path, startupSessionAt = foregroundEntryAt)
    }.distinctBy { it.second.target }.filter { (_, action) ->
      ownedAction == null || action.targetFingerprint(snapshot.packageName) == ownedAction.targetFingerprint(snapshot.packageName) &&
        action.targetLabels == ownedAction.targetLabels
    }.toList()
    return (candidates.singleOrNull { it.first == AdSemanticRules.ControlKind.SKIP } ?: candidates.singleOrNull())?.second
  }

  private fun structuredFloatingLayers(snapshot: AccessibilitySnapshot): List<ScreenNode> =
    snapshot.nodes.asSequence().filter { scope ->
      scope.isVisible && scope.isEnabled && scope.depth > 0 && !scope.isScrollable &&
        FloatingControlRules.isFloatingLayer(scope.resourceId, scope.className) &&
        FloatingControlRules.isCompactLayer(scope.bounds.toBox(), snapshot.rootBounds.toBox())
    }.filter { scope ->
      val local = snapshot.nodes.filter { it.isVisible &&
        (it.path == scope.path || AdDecisionPolicy.isDescendantOf(it.path, scope.path)) }
      local.none { it.isScrollable || it.isEditable || it.isPassword } && local.any {
        isVisualCreativeNode(it) && FloatingControlRules.supportsCreative(scope.resourceId, scope.className, it.className) &&
          FloatingControlRules.ownsCreative(scope.bounds.toBox(), it.bounds.toBox())
      }
    }.sortedBy { it.bounds.width().toLong() * it.bounds.height() }
      .distinctBy { it.bounds }.take(4).toList()

  /** Bounded shape search inside structural layers, with no preferred corner. */
  private fun floatingShapeSearchTargets(snapshot: AccessibilitySnapshot): List<Rect> {
    val result = linkedSetOf<Rect>()
    val density = resources.displayMetrics.density
    for (layer in structuredFloatingLayers(snapshot).take(2)) {
      val region = Rect(layer.bounds)
      val margin = (16 * density).toInt()
      region.inset(-margin, -margin)
      if (!region.intersect(snapshot.rootBounds)) continue
      val side = (minOf(layer.bounds.width(), layer.bounds.height()) * 0.60f).toInt()
        .coerceIn((20 * density).toInt().coerceAtLeast(14), (48 * density).toInt().coerceAtLeast(14))
        .coerceAtMost(minOf(region.width(), region.height()))
      if (side < 14) continue
      val step = (side / 2).coerceAtLeast(1)
      var y = region.top
      while (y < region.bottom) {
        var x = region.left
        while (x < region.right) {
          val left = x.coerceAtMost(region.right - side)
          val top = y.coerceAtMost(region.bottom - side)
          result += Rect(left, top, left + side, top + side)
          if (result.size >= 48) return result.toList()
          x += step
        }
        y += step
      }
    }
    return result.toList()
  }

  private fun floatingScopeMatchesFrame(frame: OcrFrame, snapshot: AccessibilitySnapshot, scope: ScreenNode): Boolean {
    if (!isOcrWindowCurrent(frame, snapshot) || SystemClock.uptimeMillis() - frame.capturedUptime > 1_600L) return false
    val before = frame.nodeStates[scope.path] ?: return false
    val live = snapshot.ocrNodeStates[scope.path] ?: return false
    // Copy changes are irrelevant to a structural card. State, role and current
    // bounds still have to match the screenshot that supplied the X shape.
    return before.copy(sourceIdentity = live.sourceIdentity, labels = live.labels) == live
  }

  private fun floatingScopeContains(scope: ScreenNode, bounds: Rect): Boolean {
    val padded = Rect(scope.bounds)
    val padding = (16 * resources.displayMetrics.density).toInt()
    padded.inset(-padding, -padding)
    return padded.contains(bounds)
  }

  /** An independently owned floating card and its close control, without OCR copy. */
  private fun findStructuredFloatingControl(
    node: ScreenNode, snapshot: AccessibilitySnapshot, frame: OcrFrame?, layers: List<ScreenNode>,
  ): DetectionAction? {
    if (!store.isSettingEnabled(ClearScreenStore.KEY_CLOSE_POPUP_ADS, true) ||
      !node.isVisible || !node.isEnabled || node.isScrollable || node.isEditable || node.isPassword ||
      node.node.isCheckable || isUnsafeCaiyunRedirectClickNode(node, snapshot) ||
      AdSemanticRules.isBusinessControlResource(node.resourceId)
    ) return null
    val target = clickableTarget(node, snapshot) ?: return null
    val owner = snapshot.nodes.firstOrNull { it.node == target } ?: return null
    if (owner.isScrollable || owner.isEditable || owner.isPassword || target.isCheckable ||
      isUnsafeCaiyunRedirectClickTarget(target, snapshot.packageName)) return null
    val scope = layers.firstOrNull {
      owner.path != it.path && AdDecisionPolicy.isDescendantOf(owner.path, it.path) &&
        floatingScopeContains(it, owner.bounds)
    } ?: return null
    val ownLabels = snapshot.nodes.asSequence().filter { it.isVisible &&
      (it.path == owner.path || AdDecisionPolicy.isDescendantOf(it.path, owner.path)) }
      .flatMap { it.controlLabels.asSequence() }.toList()
    if (ownLabels.any(AdSemanticRules::isBlockedControlLabel)) return null
    val nativeLabel = StartupControlRules.label(node.controlLabels)
    val closeResource = hasGenericCloseResourceId(node.resourceId) || hasAdCloseResourceId(node.resourceId)
    val glyph = frame?.takeIf { floatingScopeMatchesFrame(it, snapshot, scope) }?.visualCloseGlyphs
      ?.firstOrNull { owner.bounds.contains(it.screenBounds) }
    if (ownLabels.any { !StartupControlRules.supportsLabel(it) } && !(closeResource && glyph != null)) return null
    if (nativeLabel == null && !closeResource && glyph != null &&
      FloatingControlRules.ownsCreative(scope.bounds.toBox(), owner.bounds.toBox()) &&
      owner.bounds.width().toLong() * owner.bounds.height() > glyph.screenBounds.width().toLong() * glyph.screenBounds.height() * 4
    ) return null
    val label = nativeLabel ?: if (closeResource) {
      AdSemanticRules.ControlLabel("关闭", AdSemanticRules.ControlKind.CLOSE, false)
    } else if (glyph != null) {
      AdSemanticRules.ControlLabel("×", AdSemanticRules.ControlKind.GLYPH, false)
    } else return null
    val bounds = Rect(owner.bounds)
    val scopeBounds = Rect(scope.bounds).apply { union(bounds) }
    val labelBounds = glyph?.screenBounds ?: node.bounds
    if (!AdControlEvidenceRules.isIndependentControl(bounds.toBox(), labelBounds.toBox(), scopeBounds.toBox(),
        snapshot.rootBounds.toBox(), resources.displayMetrics.density.toDouble(),
        label.kind == AdSemanticRules.ControlKind.GLYPH)) return null
    return DetectionAction(target, bounds, score = 194, minimumScore = 194, actionPriority = 0,
      ruleId = FLOATING_STRUCTURE_CONTROL_RULE, label = "浮动关闭控件", successText = "已关闭浮动内容",
      category = DetectionCategory.POPUP, foregroundOverlay = true, touchEvidenceScope = scope.path,
      allowVerifiedTouchFallback = frame != null && isOcrScopeCurrent(frame, snapshot, scope.path) &&
        frame.controlText.any { bounds.contains(it.screenBounds) && StartupControlRules.label(listOf(it.text)) != null })
  }

  private fun findAdAction(
    root: AccessibilityNodeInfo,
    ocrFrame: OcrFrame? = null,
    capturedSnapshot: AccessibilitySnapshot? = null,
  ): DetectionAction? {
    controlRejections.clear()
    val snapshot = capturedSnapshot ?: AccessibilitySnapshot.capture(root)
    if (isProtectedTimeSensitiveSnapshot(root, snapshot)) return null
    if (AdDecisionPolicy.isProtectedConfirmation(
        snapshot.nodes.asSequence().filter { it.isVisible }.map { it.compactLabel }.toList()
      )
    ) return null
    val currentOcrFrame = ocrFrame?.takeIf { frame ->
      isOcrWindowCurrent(frame, snapshot)
    }
    findCaiyunPosterClose(snapshot, currentOcrFrame)?.let { return it }
    findStartupControl(snapshot, currentOcrFrame)?.let {
      return it.copy(screenSignature = snapshot.signature)
    }
    // Caiyun's cll_close_click is an ad click-through despite looking like an X.
    // Exclude it, its descendants, and candidates whose clickable target is that
    // view before any node, OCR, feed, splash, or video path can score them.
    val candidateNodes = snapshot.nodes.filterNot {
      isUnsafeCaiyunRedirectClickNode(it, snapshot) || AdSemanticRules.isBusinessControlResource(it.resourceId) ||
        clickableTarget(it, snapshot)?.viewIdResourceName?.let(AdSemanticRules::isBusinessControlResource) == true
    }
    val foregroundAdPaths = foregroundAdScopes(snapshot, currentOcrFrame)

    // Prefer the stricter video-player classifier. If it finds no safe action,
    // still allow the package-independent rules to recognize ad UI such as a
    // top-right "关闭" control, while retaining their local evidence gates.
    val recognizedSource = hasConfirmedAdSource(snapshot)
    val videoPlayerContext = recognizedSource && VideoAdRules.isSupported(snapshot.packageName) &&
      hasPlayerSurface(snapshot)
    val videoCandidates = if (videoPlayerContext) {
      candidateNodes.mapNotNull { node -> findVideoAdControl(node, snapshot) }
    } else emptyList()
    val candidates = if (recognizedSource && AdDecisionPolicy.shouldEvaluateGenericAdCandidates(
        videoPlayerContext, videoCandidates.isNotEmpty())
    ) {
      videoCandidates + candidateNodes.mapNotNull { node ->
        findSkipCandidate(node, snapshot, currentOcrFrame)
      } + candidateNodes.mapNotNull { node ->
        findPopupCloseCandidate(node, snapshot, currentOcrFrame)
      } + candidateNodes.mapNotNull { node ->
        findEmbeddedAdCloseCandidate(node, snapshot, currentOcrFrame)
      } + candidateNodes.mapNotNull { node ->
        findFeedCloseCandidate(node, snapshot, currentOcrFrame)
      }
    } else videoCandidates

    val screenshotRules = store.getScreenshotAdRules(snapshot.packageName)
    val allUnifiedCandidates = candidateNodes.mapNotNull { node ->
      findUnifiedControlCandidate(node, snapshot, currentOcrFrame, screenshotRules)
    }
    val unifiedCandidates = allUnifiedCandidates.filter { it.screenshotRuleKey == null } +
      allUnifiedCandidates.filter { it.screenshotRuleKey != null }.groupBy { it.screenshotRuleKey }
        .values.mapNotNull { choices -> choices.distinctBy { it.target }.singleOrNull() }
    val floatingLayers = if (recognizedSource) structuredFloatingLayers(snapshot) else emptyList()
    val floatingCandidates = if (floatingLayers.isEmpty()) emptyList() else candidateNodes.mapNotNull {
      findStructuredFloatingControl(it, snapshot, currentOcrFrame, floatingLayers)
    }
    return ((candidates + floatingCandidates)
      .filter { hasConfirmedAdSource(snapshot, it.targetBounds, it.target, currentOcrFrame) } + unifiedCandidates)
      .filter { action ->
        val blocked = currentOcrFrame?.lines?.any { line ->
          action.targetBounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY()) &&
            (AdSemanticRules.isBlockedControlLabel(line.text) ||
              AdSemanticRules.hasPendingSkipHint(listOf(line.text)))
        } == true
        if (blocked) rejectControl("business-or-waiting-control")
        !blocked
      }
      .filter { action ->
        if (foregroundAdPaths.isEmpty()) true else {
          val targetPath = snapshot.nodes.firstOrNull { it.node == action.target }?.path
          val inForeground = targetPath != null && foregroundAdPaths.any {
            targetPath == it || AdDecisionPolicy.isDescendantOf(targetPath, it) }
          if (!inForeground) rejectControl("behind-foreground-ad")
          inForeground
        }
      }
      .filter { it.score >= it.minimumScore }
      .map { action ->
        val touchScope = if (!action.allowVerifiedTouchFallback && currentOcrFrame != null) {
          findVerifiedAdControlTouchScope(action, snapshot, currentOcrFrame)
        } else null
        val evidenceScope = touchScope ?: action.touchEvidenceScope
        val modalBounds = snapshot.nodes.firstOrNull { it.path == evidenceScope }?.bounds
        val verifiedModal = action.category == DetectionCategory.POPUP && evidenceScope != "0" &&
          (action.allowVerifiedTouchFallback || touchScope != null) && modalBounds != null &&
          AdGeometryRules.isModalCorner(action.targetBounds.toBox(), modalBounds.toBox(), snapshot.rootBounds.toBox())
        action.copy(
          score = if (verifiedModal) maxOf(action.score, 180) else action.score,
          allowVerifiedTouchFallback = action.allowVerifiedTouchFallback || touchScope != null,
          touchEvidenceScope = evidenceScope,
          foregroundOverlay = action.foregroundOverlay || verifiedModal,
        )
      }
      .maxWithOrNull(
        compareBy<DetectionAction> { it.foregroundOverlay }
          .thenBy { it.score }
          .thenByDescending { it.actionPriority }
          .thenBy { it.targetBounds.top },
      )?.copy(screenSignature = snapshot.signature)
  }

  /** Identify the front ad layer even when it exposes no accessible close button. */
  private fun foregroundAdScopes(snapshot: AccessibilitySnapshot, frame: OcrFrame?): Set<String> {
    val rootArea = snapshot.rootBounds.width().toLong() * snapshot.rootBounds.height()
    if (rootArea <= 0) return emptySet()
    return snapshot.nodes.asSequence().filter { scope ->
      scope.isVisible && scope.depth > 0 && scope.node.childCount >= 2 &&
        isOverlayLayer(scope) && !isVisualCreativeNode(scope) &&
        scope.ancestorRegions.none(::isScrollingRegion) &&
        scope.bounds.width().toLong() * scope.bounds.height() >= rootArea * 0.12
    }.filter { scope ->
      val local = snapshot.nodes.filter { it.isVisible &&
        (it.path == scope.path || AdDecisionPolicy.isDescendantOf(it.path, scope.path)) }
      val ocrLines = frame?.takeIf { isOcrScopeCurrent(it, snapshot, scope.path) }
        ?.let { current -> (current.lines + current.elements).filter {
          scope.bounds.contains(it.screenBounds)
        } }.orEmpty()
      val visualNodes = local.filter(::isVisualCreativeNode)
      val structuralAd = hasStructuralAdCreative(
        local, visualNodes, ownerPath = null,
      )
      val localAdBadge = hasAdBadgeNearCreative(
        local, ocrLines, visualNodes, null, snapshot.rootBounds,
        resources.displayMetrics.density.toDouble(),
      )
      local.none { it.isScrollable || it.isEditable || it.isPassword } &&
        visualNodes.isNotEmpty() && (structuralAd || localAdBadge)
    }.map { it.path }.toSet()
  }

  /** Same-control retry only for the two observed hosts, never a page-level X or an OCR-only point. */
  private fun findVerifiedAdControlTouchScope(
    action: DetectionAction,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame,
  ): String? {
    if (snapshot.packageName !in setOf(WifiPromotionRules.PACKAGE_NAME, KNOWN_CAIYUN_INTERSTITIAL_PACKAGE) ||
      action.category == DetectionCategory.SPLASH_VIDEO ||
      !isIndependentCloseTarget(action.targetBounds, snapshot.rootBounds) ||
      frame.closeGlyphText.none { isCompactOcrCloseGlyph(it, action.targetBounds, snapshot.rootBounds) }
    ) return null
    val node = snapshot.nodes.firstOrNull { it.node == action.target } ?: return null
    if (!node.node.isClickable || node.isScrollable || !node.controlLabels.all {
        AdSemanticRules.isNeutralControlLabel(it) || AdSemanticRules.selectCloseLabel(listOf(it)) != null
      }
    ) return null
    for (region in node.ancestorRegions.sortedBy { it.bounds.width().toLong() * it.bounds.height() }) {
      if ((!isPotentialOcrAdContainer(region, snapshot.rootBounds) &&
          !isPotentialOcrAdBanner(region, snapshot.rootBounds, action.targetBounds)) ||
        !region.bounds.contains(action.targetBounds) ||
        !isOcrScopeCurrent(frame, snapshot, region.path)
      ) continue
      if (!isUninterruptedAdCardScope(region, snapshot)) continue
      val evidence = findFeedAdEvidence(region, snapshot, frame) ?: continue
      if (evidence.explicitAdMarker && evidence.hasCallToAction) return region.path
    }
    return null
  }

  /**
   * Runtime guard shared by all node and OCR recognition paths.
   * A real alarm or countdown must always win over a putative ad action.
   */
  private fun isProtectedTimeSensitiveWindow(
    root: AccessibilityNodeInfo,
    packageName: String,
  ): Boolean =
    isProtectedTimeSensitiveSnapshot(root, AccessibilitySnapshot.capture(root)) ||
      ProtectedUiPolicy.isProtectedPackage(packageName)

  private fun isProtectedTimeSensitiveSnapshot(
    root: AccessibilityNodeInfo,
    snapshot: AccessibilitySnapshot,
  ): Boolean =
    ProtectedUiPolicy.isProtectedScreen(
      packageName = snapshot.packageName,
      windowClassName = if (snapshot.packageName == WifiPromotionRules.CALENDAR_PACKAGE_NAME &&
        calendarWindowClass.isNotEmpty() && snapshot.windowId == calendarWindowId
      ) calendarWindowClass else root.className?.toString().orEmpty(),
      visibleLabels = snapshot.nodes.asSequence().filter { it.isVisible }
        .map { it.label }.asIterable(),
      visibleResourceIds = snapshot.nodes.asSequence().filter { it.isVisible }
        .map { it.resourceId }.asIterable(),
    )

  private fun findVideoAdControl(
    node: ScreenNode,
    snapshot: AccessibilitySnapshot,
  ): DetectionAction? {
    if (!store.isSettingEnabled(ClearScreenStore.KEY_SKIP_SPLASH_VIDEO, true) ||
      !node.isVisible || !node.isEnabled ||
      node.ancestorLabels.any(AdSemanticRules::isSensitiveUiContext)
    ) return null
    val target = clickableTarget(node, snapshot) ?: return null
    val bounds = Rect().also(target::getBoundsInScreen)
    if (!hasUsableBounds(bounds) ||
      !AdGeometryRules.isCompactControl(
        AdGeometryRules.Box(bounds.left, bounds.top, bounds.right, bounds.bottom),
        AdGeometryRules.Box(snapshot.rootBounds.left, snapshot.rootBounds.top,
          snapshot.rootBounds.right, snapshot.rootBounds.bottom),
      )
    ) return null
    val w = snapshot.rootBounds.width().coerceAtLeast(1)
    val h = snapshot.rootBounds.height().coerceAtLeast(1)
    val localAdContext = snapshot.nodes.any { peer ->
      peer.isVisible && peer.path != node.path &&
        VideoAdRules.hasAdEvidence(peer.label, peer.resourceId) &&
        kotlin.math.abs(peer.bounds.centerX() - bounds.centerX()) <= w * 0.42f &&
        kotlin.math.abs(peer.bounds.centerY() - bounds.centerY()) <= h * 0.18f
    }
    val classifier = VideoAdRules.classify(
      labels = listOfNotNull(
        node.node.text?.toString(),
        node.node.contentDescription?.toString(),
      ).ifEmpty { listOf(node.label) },
      resourceId = node.resourceId,
      nearbyAdEvidence = localAdContext,
      atRightEdge = bounds.centerX() >= snapshot.rootBounds.left + w * 0.65f,
    )
    if (classifier == VideoAdRules.Action.NONE) return null
    val explicit = classifier == VideoAdRules.Action.EXPLICIT_SKIP ||
      classifier == VideoAdRules.Action.EXPLICIT_CLOSE
    return DetectionAction(
      target = target,
      targetBounds = bounds,
      score = if (explicit) 175 else 128,
      minimumScore = if (explicit) 140 else 116,
      actionPriority = 2,
      ruleId = when (classifier) {
        VideoAdRules.Action.EXPLICIT_SKIP -> "builtin.video.ad-skip"
        VideoAdRules.Action.EXPLICIT_CLOSE -> "builtin.video.ad-close"
        VideoAdRules.Action.CONTEXTUAL_SKIP -> "builtin.video.contextual-skip"
        else -> return null
      },
      label = node.label.take(MAX_LOG_LABEL_LENGTH),
      successText = "已执行视频广告操作",
      category = DetectionCategory.SPLASH_VIDEO,
    )
  }

  private fun findSkipCandidate(
    node: ScreenNode,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): DetectionAction? {
    if (!store.isSettingEnabled(ClearScreenStore.KEY_SKIP_SPLASH_VIDEO, true)) return null
    if (!node.isVisible || !node.isEnabled || node.isEditable || node.isPassword) return null
    val ocrFrame = frame?.takeIf { isSkipOcrEvidenceCurrent(it, snapshot) }
    if (node.controlLabels.any(AdSemanticRules::isBlockedSkipLabel)) return null
    val compact = AdSemanticRules.selectSkipLabel(node.controlLabels) ?: node.compactLabel
    val resourceId = node.resourceId
    val ocrAtNode = ocrFrame?.skipText?.firstOrNull { line ->
      node.bounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY())
    }
    if (!isStrongSkipLabel(compact) && !isCountdownSkipLabel(compact) &&
      compact != "跳过" && compact != "skip" && !hasSkipResourceId(resourceId) &&
      ocrAtNode == null
    ) return null
    val target = clickableTarget(node, snapshot) ?: return null
    if (!target.isVisibleToUser || !target.isEnabled) return null

    val targetBounds = Rect().also(target::getBoundsInScreen)
    if (ocrFrame?.lines?.any { line ->
        targetBounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY()) &&
          AdSemanticRules.isBlockedSkipLabel(line.text)
      } == true
    ) return null
    val ocrSkipLine = ocrAtNode?.takeIf { line ->
      targetBounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY())
    }
    val candidateText = ocrSkipLine?.compactText ?: compact
    val strongLabel = isStrongSkipLabel(candidateText)
    val countdownLabel = isCountdownSkipLabel(candidateText)
    val plainLabel = candidateText == "跳过" || candidateText == "skip"
    val explicitResource = hasSkipResourceId(resourceId)
    if (!strongLabel && !countdownLabel && !plainLabel && !explicitResource) return null

    val labelBounds = ocrSkipLine?.screenBounds ?: node.bounds
    if (!hasUsableBounds(labelBounds)) return null
    if (!hasUsableBounds(targetBounds)) return null
    if (!hasCompactSkipTarget(targetBounds, labelBounds, snapshot.rootBounds)) return null
    val targetNode = snapshot.nodes.firstOrNull { it.node == target }
    if (targetNode == null || targetNode.isScrollable || snapshot.nodes.any {
        (it.path == targetNode.path || AdDecisionPolicy.isDescendantOf(it.path, targetNode.path)) &&
          (it.isEditable || it.isPassword || it.isScrollable ||
            AdSemanticRules.isBusinessControlResource(it.resourceId) ||
            it.controlLabels.any(AdSemanticRules::isBlockedControlLabel))
      }) return null
    val targetControlLabels = snapshot.nodes.asSequence()
      .filter { it.path == targetNode.path || AdDecisionPolicy.isDescendantOf(it.path, targetNode.path) }
      .flatMap { it.controlLabels.asSequence() }.toList()
    // OCR on a foreground canvas must not relabel a background "message" or
    // "open" node as Skip merely because their rectangles overlap.
    if (ocrSkipLine != null && targetControlLabels.any { value ->
        !AdSemanticRules.isNeutralControlLabel(value) && !AdSemanticRules.isControlCounter(value) &&
          AdSemanticRules.selectSkipLabel(listOf(value)) == null
      }) return null
    val nativeSkipIdentity = AdSemanticRules.selectSkipLabel(node.controlLabels) != null || explicitResource
    if (ocrSkipLine != null && !nativeSkipIdentity && !isOcrScopeCurrent(ocrFrame, snapshot, targetNode.path)) return null
    if (AdSemanticRules.hasPendingSkipHint(snapshot.nodes.asSequence()
        .filter { it.path == targetNode.path || AdDecisionPolicy.isDescendantOf(it.path, targetNode.path) }
        .flatMap { it.controlLabels.asSequence() }.toList())
    ) return null
    val labelCompactControl = isCompactControl(labelBounds, snapshot.rootBounds)
    val targetCompactControl = isCompactControl(targetBounds, snapshot.rootBounds)
    val compactControl = labelCompactControl || targetCompactControl
    val nodeSplashTexts = snapshot.nodes.filter { it.isVisible }.flatMap { visibleNode ->
      visibleNode.controlLabels.map { AdCreativeRules.Text(it, visibleNode.bounds.toBox()) }
    }
    val nodeMobileTrafficSplash = AdCreativeRules.hasMobileTrafficCardSplashComposition(
      snapshot.packageName, nodeSplashTexts, targetBounds.toBox(), snapshot.rootBounds.toBox())
    val nodeMobileBroadbandSplash = snapshot.nodes.none { it.isVisible && it.isScrollable } &&
      AdCreativeRules.hasMobileBroadbandSplashComposition(
        snapshot.packageName, nodeSplashTexts, targetBounds.toBox(), snapshot.rootBounds.toBox())
    val chinaTelecomSplashTexts = nodeSplashTexts + ocrFrame?.compositionText.orEmpty()
    val chinaTelecomSplashContext = snapshot.nodes.none { it.isVisible && it.isScrollable } &&
      AdCreativeRules.hasChinaTelecomBrandedSplash(
        snapshot.packageName, candidateText, targetBounds.toBox(), snapshot.rootBounds.toBox(),
        chinaTelecomSplashTexts,
      )
    val nodeSplashAdContext = nodeMobileTrafficSplash || nodeMobileBroadbandSplash || (
      snapshot.nodes.none { it.isVisible && it.isScrollable } &&
        AdCreativeRules.hasRedirectSplashComposition(
          nodeSplashTexts, targetBounds.toBox(), snapshot.rootBounds.toBox())
      )
    val caiyunRedirectSplashContext = node.ancestorRegions.any { region ->
      region.resourceId == AdCreativeRules.CAIYUN_SPLASH_CONTAINER_ID &&
        !region.isScrollable &&
        snapshot.nodes.none { it.isVisible && it.isScrollable && AdDecisionPolicy.isDescendantOf(it.path, region.path) } &&
        AdCreativeRules.hasCaiyunRedirectSplash(
          snapshot.packageName, region.resourceId, region.bounds.toBox(), snapshot.rootBounds.toBox(),
          candidateText, targetBounds.toBox(),
          snapshot.nodes.filter { it.isVisible && AdDecisionPolicy.isDescendantOf(it.path, region.path) }
            .flatMap { visibleNode -> visibleNode.controlLabels.map { AdCreativeRules.Text(it, visibleNode.bounds.toBox()) } },
          snapshot.nodes.filter { it.isVisible && it.className.endsWith("imageview") &&
            AdDecisionPolicy.isDescendantOf(it.path, region.path) }.map { it.bounds.toBox() },
        )
    }
    val ocrMotionSplash = ocrFrame != null &&
      snapshot.nodes.none { it.isVisible && it.isScrollable } &&
      AdCreativeRules.hasMotionRedirectSplashComposition(
        ocrFrame.compositionText,
        targetBounds.toBox(), snapshot.rootBounds.toBox(),
      )
    val ocrSplashAdContext = hasOcrBackedSplashAdContext(
      candidateText = candidateText,
      targetBounds = targetBounds,
      labelBounds = labelBounds,
      snapshot = snapshot,
      frame = ocrFrame,
    ) || ocrMotionSplash
    val verifiedSplashAdContext = nodeSplashAdContext || caiyunRedirectSplashContext ||
      ocrSplashAdContext || chinaTelecomSplashContext
    val thirdPartyInterstitialContext = plainLabel && hasThirdPartyInterstitialContext(
      targetBounds = targetBounds,
      labelBounds = labelBounds,
      snapshot = snapshot,
      frame = ocrFrame,
    )
    val ancestorHasAdSignal = node.ancestorRegions.any { region ->
      isLocalAdRegion(region, snapshot.rootBounds) &&
        hasStrongAdSignal(region.label, region.resourceId)
    }
    val localStrongAdContext = hasStrongAdSignal(node.label, resourceId) || ancestorHasAdSignal
    val videoAdContext = node.ancestorRegions.any { region ->
      isLocalAdRegion(region, snapshot.rootBounds) &&
        (hasVideoAdSignal(region.label) ||
          VIDEO_AD_RESOURCE_MARKERS.any(region.resourceId::contains))
    } || hasVideoAdSignal(node.label) || hasLocalVideoAdEvidence(node, snapshot, ocrFrame)
    val strongSkipResource = resourceId.contains("ad_skip") || resourceId.contains("skip_ad") ||
      resourceId.contains("skipad") || (hasAdResourceId(resourceId) && resourceId.contains("skip"))
    // A resource id is the weakest signal on its own: ordinary navigation
    // containers are commonly named "xxx_jump", "skip_*" or "countdown_*".
    // Only an ad-specific id can supply ad evidence; position never can.
    val resourceOnly = explicitResource && !strongLabel && !countdownLabel && !plainLabel

    var score = when {
      countdownLabel -> 116
      strongLabel -> 112
      explicitResource -> 96
      else -> 82
    }
    var ruleId = when {
      countdownLabel -> "builtin.skip.countdown"
      strongLabel -> "builtin.skip.strong-label"
      explicitResource -> "builtin.skip.resource-id"
      else -> "builtin.skip.short-label"
    }

    if (explicitResource) score += 28
    if (compactControl) score += 8
    if (thirdPartyInterstitialContext) score += 32
    if (ancestorHasAdSignal) score += 18
    if (localStrongAdContext) score += 24
    if (videoAdContext) score += 18
    if (verifiedSplashAdContext) score += 30

    if (plainLabel && !strongSkipResource && !videoAdContext &&
      !ancestorHasAdSignal && !localStrongAdContext && !thirdPartyInterstitialContext &&
      !verifiedSplashAdContext
    ) return null
    if (strongLabel && !candidateText.contains("广告") && !candidateText.contains("ad") &&
      !videoAdContext && !localStrongAdContext && !ancestorHasAdSignal && !verifiedSplashAdContext
    ) return null
    if (countdownLabel && !verifiedSplashAdContext && !AdDecisionPolicy.allowCountdownSkip(
        hasAdWord = candidateText.contains("广告") || candidateText.contains("ad"),
        hasAdSkipResource = strongSkipResource,
        localAdContext = localStrongAdContext || ancestorHasAdSignal,
        videoAdContext = videoAdContext,
        verifiedSplashAd = thirdPartyInterstitialContext,
      )
    ) return null
    // A plain jump/skip/countdown id is common in ordinary navigation. Only an
    // ad-specific id or local ad evidence may authorize an otherwise unlabelled node.
    if (resourceOnly &&
      !strongSkipResource && !ancestorHasAdSignal && !localStrongAdContext && !videoAdContext &&
      !verifiedSplashAdContext
    ) return null

    if (localStrongAdContext || videoAdContext) {
      ruleId += ".ad-context"
    }
    if (thirdPartyInterstitialContext) {
      ruleId = "builtin.skip.splash.third-party-semantic"
    }
    if (verifiedSplashAdContext && !thirdPartyInterstitialContext) {
      ruleId = when {
        caiyunRedirectSplashContext -> "builtin.skip.splash.caiyun-redirect"
        nodeSplashAdContext -> "builtin.skip.splash.labelled-redirect"
        chinaTelecomSplashContext -> "builtin.skip.splash.china-telecom-branded"
        else -> "builtin.skip.splash.ocr-creative"
      }
    }
    return DetectionAction(
      target = target,
      targetBounds = targetBounds,
      score = score,
      minimumScore = if (plainLabel && !thirdPartyInterstitialContext) 102 else 96,
      actionPriority = 2,
      ruleId = ruleId,
      label = (ocrSkipLine?.text ?: node.label).take(MAX_LOG_LABEL_LENGTH),
      successText = "已跳过开屏广告",
      category = DetectionCategory.SPLASH_VIDEO,
      allowVerifiedTouchFallback = ocrSplashAdContext &&
        ocrSkipLine != null && targetBounds.contains(ocrSkipLine.screenBounds) &&
        !targetNode.isScrollable &&
        targetNode.controlLabels.all { label ->
          AdSemanticRules.isNeutralControlLabel(label) || isSkipOcrLabel(normalizeLabel(label))
        },
    )
  }

  /**
   * Generic OCR fallback for splash pages whose UI tree exposes only a plain
   * skip/countdown control. Verify the whole non-scrolling ad page and current
   * independent control, without assuming a corner for either the label or badge.
   */
  private fun hasOcrBackedSplashAdContext(
    candidateText: String,
    targetBounds: Rect,
    labelBounds: Rect,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): Boolean {
    val currentFrame = frame ?: return false
    val root = snapshot.rootBounds
    if (!isSkipOcrEvidenceCurrent(currentFrame, snapshot) ||
      !isSkipOcrLabel(normalizeLabel(candidateText)) ||
      !isCompactControl(targetBounds, root) ||
      !hasCompactSkipTarget(targetBounds, labelBounds, root) ||
      !isSemanticSplashPage(snapshot, currentFrame)
    ) return false
    val splashTexts = currentFrame.compositionText + snapshot.nodes.filter { it.isVisible }.flatMap { node ->
      node.controlLabels.map { AdCreativeRules.Text(it, node.bounds.toBox()) }
    }
    val mobileTrafficCardSplash = AdCreativeRules.hasMobileTrafficCardSplashComposition(
      snapshot.packageName, splashTexts, targetBounds.toBox(), snapshot.rootBounds.toBox())
    val mobileBroadbandSplash = AdCreativeRules.hasMobileBroadbandSplashComposition(
        snapshot.packageName, splashTexts, targetBounds.toBox(), snapshot.rootBounds.toBox())
    val telecomSplash = AdCreativeRules.hasChinaTelecomBrandedSplash(
      snapshot.packageName, candidateText, targetBounds.toBox(), root.toBox(), splashTexts,
    )
    val redirectSplash = mobileTrafficCardSplash || mobileBroadbandSplash || telecomSplash ||
      AdCreativeRules.hasRedirectSplashComposition(splashTexts, targetBounds.toBox(), root.toBox())
    if (redirectSplash) return true
    val largeCreative = hasLargeSplashCreative(snapshot) || currentFrame.rasterCreative
    val explicitAdMarker = mobileTrafficCardSplash || mobileBroadbandSplash ||
      splashTexts.any { AdControlEvidenceRules.isAdBadge(it.value) }
    val offerSignals = countDistinctOcrMarkers(currentFrame.lines, SPLASH_OFFER_MARKERS)
    val hasPromotionalAction = hasOcrPromotionalAction(currentFrame.lines, includeSplashActions = true)
    return AdDecisionPolicy.allowOcrBackedSplashSkip(
      hasSkipLabel = true,
      compactControl = true,
      hasLargeCreative = largeCreative,
      hasExplicitAdMarker = explicitAdMarker,
      promotionalSignalCount = offerSignals,
      hasPromotionalAction = hasPromotionalAction,
    )
  }

  /** Only a fully evidenced motion overlay may mask passive background UI. */
  private fun isSemanticSplashPage(snapshot: AccessibilitySnapshot, frame: OcrFrame? = null): Boolean {
    val motionOverlay = frame != null && hasCurrentMotionSplashEvidence(frame, snapshot)
    return snapshot.nodes.none { it.isVisible && (
      it.isPassword || (it.isEditable && it.isFocused) ||
        it.controlLabels.any(AdSemanticRules::isSensitiveUiContext) ||
        (!motionOverlay && (it.isScrollable || SCROLL_CONTAINER_CLASSES.any(it.className::contains) ||
          it.isEditable || it.controlLabels.any { value -> normalizeLabel(value) in setOf(
            "倍速", "选集", "弹幕", "退出全屏", "退出播放", "登录", "注册", "支付", "同意", "不同意") }))
      ) }
  }

  private fun hasLargeSplashCreative(snapshot: AccessibilitySnapshot): Boolean {
    return snapshot.nodes.any { isLargeSplashCreative(it, snapshot.rootBounds) }
  }

  private fun isLargeSplashCreative(node: ScreenNode, root: Rect): Boolean {
    if (!node.isVisible || node.depth == 0) return false
    if (!isVisualCreativeNode(node)) return false
    val rootArea = root.width().toLong().coerceAtLeast(1L) * root.height().toLong().coerceAtLeast(1L)
    val area = node.bounds.width().toLong().coerceAtLeast(0L) * node.bounds.height().toLong().coerceAtLeast(0L)
    return node.bounds.width() >= root.width() * MIN_SPLASH_CREATIVE_WIDTH_RATIO &&
      node.bounds.height() >= root.height() * MIN_SPLASH_CREATIVE_HEIGHT_RATIO &&
      area.toDouble() / rootArea >= MIN_SPLASH_CREATIVE_AREA_RATIO
  }

  private fun hasOcrBackedFloatingCreativeCloseContext(
    node: ScreenNode,
    targetBounds: Rect,
    hasCloseSemantic: Boolean,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): Boolean {
    val currentFrame = frame ?: return false
    val root = snapshot.rootBounds
    if (!hasCloseSemantic || !isOcrScopeCurrent(currentFrame, snapshot, "0") ||
      !isNearOcrPopupScreenEdge(targetBounds, root)
    ) return false

    val rootBox = root.toBox()
    val visualCreatives = snapshot.nodes.asSequence()
      .filter { it.isVisible && isVisualCreativeNode(it) }
      .map { it.bounds }
    val overlayCreatives = node.ancestorRegions.asSequence()
      .filter { region ->
        !isScrollingRegion(region) &&
          (isOverlayLayer(region) || isPotentialOcrAdContainer(region, root))
      }
      .map { it.bounds }
    val promoMarkers = (COMMERCIAL_AD_MARKERS + OCR_PROMOTIONAL_OFFER_MARKERS + POPUP_MARKERS).distinct()

    return (visualCreatives + overlayCreatives).distinct().any { creativeBounds ->
      if (!AdGeometryRules.isOcrFloatingCreative(creativeBounds.toBox(), rootBox) ||
        !AdGeometryRules.isCompactFloatingCreativeClose(
          targetBounds.toBox(), creativeBounds.toBox(), rootBox,
        )
      ) return@any false

      val creativeLines = currentFrame.lines.filter { line ->
        creativeBounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY())
      }
      val explicitAdMarker = creativeLines.any { hasStrongAdSignal(it.text) } ||
        hasStrongAdSignal(joinOcrLineText(creativeLines))
      val promotionalCluster = countDistinctOcrMarkers(creativeLines, promoMarkers) >= 2 &&
        hasOcrPromotionalAction(creativeLines, includeSplashActions = true)
      AdDecisionPolicy.allowOcrBackedFloatingCreativeClose(
        hasCloseSemantic = true,
        compactCreativeEdgeTarget = true,
        currentWindowEvidence = true,
        sameCreativeEvidence = creativeLines.isNotEmpty(),
        hasAdMarkerOrPromoCluster = explicitAdMarker || promotionalCluster,
      )
    }
  }

  /** China Mobile home gift offer has no ad badge; bind its exact local copy to a real OCR X and click target. */
  private fun hasOcrBackedMobileGiftPromoCloseContext(
    targetBounds: Rect,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): Boolean {
    if (snapshot.packageName != MOBILE_TRAFFIC_CARD_PACKAGE) return false
    val currentFrame = frame ?: return false
    if (!isOcrScopeCurrent(currentFrame, snapshot, "0") ||
      !isNearOcrPopupScreenEdge(targetBounds, snapshot.rootBounds) ||
      currentFrame.closeGlyphText.none { isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds) }
    ) return false

    return AdCreativeRules.hasMobileGiftPromoFloatingClose(
      snapshot.packageName,
      currentFrame.compositionText,
      targetBounds.toBox(),
      snapshot.rootBounds.toBox(),
    )
  }

  /** Bind Tencent Video's lower-right free-viewing bubble to its local OCR X and copy. */
  private fun hasOcrBackedTencentFreeViewingPromoCloseContext(
    targetBounds: Rect,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): Boolean {
    if (snapshot.packageName != "com.tencent.qqlive") return false
    val currentFrame = frame ?: return false
    if (!isOcrWindowCurrent(currentFrame, snapshot) ||
      !isOcrScopeCurrent(currentFrame, snapshot, "0") ||
      !isNearOcrPopupScreenEdge(targetBounds, snapshot.rootBounds) ||
      currentFrame.closeGlyphText.none {
        isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds)
      }
    ) return false

    return AdCreativeRules.hasTencentFreeViewingPromoClose(
      snapshot.packageName,
      currentFrame.compositionText,
      targetBounds.toBox(),
      snapshot.rootBounds.toBox(),
    )
  }

  private fun hasOcrBackedFullScreenAdCloseContext(
    targetBounds: Rect,
    closeSemantic: Boolean,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): Boolean {
    val currentFrame = frame ?: return false
    if (!isOcrScopeCurrent(currentFrame, snapshot, "0")) return false
    val root = snapshot.rootBounds
    if (!isSemanticSplashPage(snapshot) ||
      !AdGeometryRules.isCompactFullScreenAdClose(targetBounds.toBox(), root.toBox())
    ) return false

    val creative = snapshot.nodes.asSequence()
      .filter { isLargeSplashCreative(it, root) && it.bounds.contains(targetBounds.centerX(), targetBounds.centerY()) }
      .maxByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
      ?: return false
    val creativeLines = currentFrame.lines.filter {
      creative.bounds.contains(it.screenBounds.centerX(), it.screenBounds.centerY())
    }
    val hasAdMarker = creativeLines.any { hasStrongAdSignal(it.text) }
    return AdDecisionPolicy.allowOcrBackedFullScreenAdClose(
      hasCloseSemantic = closeSemantic,
      compactControl = true,
      currentWindowEvidence = true,
      controlBelongsToLargeCreative = true,
      hasExplicitAdMarker = hasAdMarker,
    )
  }

  private fun hasThirdPartyInterstitialContext(
    targetBounds: Rect,
    labelBounds: Rect,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): Boolean {
    if (frame == null || !isOcrScopeCurrent(frame, snapshot, "0") ||
      !isSemanticSplashPage(snapshot) ||
      !hasCompactSkipTarget(targetBounds, labelBounds, snapshot.rootBounds)
    ) return false

    val hasThirdPartyRedirectBanner = frame.lines.any { line ->
      TOP_CENTER_THIRD_PARTY_HINTS.any(line.compactText::contains)
    }
    if (!hasThirdPartyRedirectBanner) return false

    // The whole non-scrolling ad window owns this copy, regardless of layout.
    val posterText = frame.lines
      .sortedWith(compareBy<OcrLine> { it.screenBounds.centerY() }.thenBy { it.screenBounds.left })
      .joinToString(separator = "") { it.compactText }
    val browserVideoPitch = posterText.contains("浏览器") &&
      (posterText.contains("看剧") || posterText.contains("追剧"))
    val rewardOffer = TOP_CENTER_INTERSTITIAL_REWARD_MARKERS.any(posterText::contains)
    val promotionalAction = TOP_CENTER_INTERSTITIAL_ACTION_MARKERS.any(posterText::contains)
    return browserVideoPitch && rewardOffer && promotionalAction
  }

  private fun hasLocalVideoAdEvidence(
    node: ScreenNode,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): Boolean {
    val rootArea = snapshot.rootBounds.width().toLong().coerceAtLeast(1L) *
      snapshot.rootBounds.height().toLong().coerceAtLeast(1L)
    return node.ancestorRegions.asSequence()
      .filter { region ->
        region.path != "0" && hasUsableBounds(region.bounds) &&
          region.bounds.width().toLong() * region.bounds.height().toLong() <= rootArea * 0.85 &&
          !isScrollingRegion(region)
      }
      .any { region ->
        snapshot.nodes.any { candidate ->
          candidate.isVisible && candidate.path != node.path &&
            AdDecisionPolicy.isDescendantOf(candidate.path, region.path) &&
            (hasVideoAdSignal(candidate.label) ||
              VIDEO_AD_RESOURCE_MARKERS.any(candidate.resourceId::contains))
        } || frame?.takeIf { isOcrScopeCurrent(it, snapshot, region.path) }?.lines?.any { line ->
          region.bounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY()) &&
            hasVideoAdSignal(line.text)
        } == true
      }
  }

  private fun findPopupCloseCandidate(
    node: ScreenNode,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): DetectionAction? {
    if (!store.isSettingEnabled(ClearScreenStore.KEY_CLOSE_POPUP_ADS, true)) return null
    if (!node.isVisible || !node.isEnabled) return null
    val ocrFrame = frame?.takeIf { isOcrScopeCurrent(it, snapshot, node.path) }
    val oppeinDismissLabel = node.controlLabels.firstOrNull { normalizeLabel(it) == "残忍离开" }
      ?: ocrFrame?.compositionText?.firstOrNull { text ->
        normalizeLabel(text.value) == "残忍离开" &&
          node.bounds.contains(text.bounds.centerX, text.bounds.centerY)
      }?.value
    val oppeinPopupCopy = oppeinDismissLabel != null && ocrFrame != null &&
      isOcrWindowCurrent(ocrFrame, snapshot) &&
      AdCreativeRules.hasOppeinRecommendedPopupCopy(
        ocrFrame.compositionText, snapshot.rootBounds.toBox(),
      )
    if (AdSemanticRules.selectCloseLabel(node.controlLabels) == null &&
      !hasGenericCloseResourceId(node.resourceId) &&
      ocrFrame?.closeGlyphText?.none { node.bounds.contains(it.screenBounds.centerX(), it.screenBounds.centerY()) } != false &&
      !oppeinPopupCopy
    ) return null
    val target = clickableTarget(node, snapshot) ?: return null
    if (!target.isVisibleToUser || !target.isEnabled) return null

    val compact = AdSemanticRules.selectCloseLabel(node.controlLabels) ?: node.compactLabel
    val resourceId = node.resourceId
    val closeLabel = isPopupCloseLabel(compact)
    val targetResourceId = target.viewIdResourceName.orEmpty().lowercase(Locale.ROOT)
    val explicitAdResource = hasAdCloseResourceId(resourceId) ||
      hasAdCloseResourceId(targetResourceId)

    val targetBounds = Rect().also(target::getBoundsInScreen)
    if (!hasUsableBounds(targetBounds)) return null
    val oppeinDismissEvidence = if (oppeinPopupCopy && targetBounds.contains(node.bounds) &&
      AdCreativeRules.hasOppeinRecommendedPopupDismiss(
        oppeinDismissLabel.orEmpty(), ocrFrame!!.compositionText,
        targetBounds.toBox(), snapshot.rootBounds.toBox(),
      )
    ) "${node.path}|oppein-recommended-reward-popup" else null
    val independentCloseControl = isIndependentCloseTarget(targetBounds, snapshot.rootBounds)
    val possibleFullScreenCloseControl = isVeryNearTopRight(targetBounds, snapshot.rootBounds) &&
      AdGeometryRules.isCompactFullScreenAdClose(targetBounds.toBox(), snapshot.rootBounds.toBox())
    if (!independentCloseControl && !possibleFullScreenCloseControl && oppeinDismissEvidence == null) return null
    findKnownWifiPromotionCloseCandidate(node, target, targetBounds, snapshot, ocrFrame)?.let { return it }
    val caiyunInterstitialEvidence = findKnownCaiyunInterstitialAdEvidence(
      node = node,
      target = target,
      targetBounds = targetBounds,
      targetResourceId = targetResourceId,
      snapshot = snapshot,
    )
    val mobilePosterEvidence = findKnownMobilePosterAdEvidence(node, target, snapshot, ocrFrame)
    val kplFinalsPosterEvidence = findKnownKplFinalsPosterAdEvidence(
      node, target, targetBounds, snapshot, ocrFrame,
    )
    val mobilePlanUpgradeEvidence = findKnownMobilePlanUpgradeAdEvidence(
      node, target, targetBounds, snapshot, ocrFrame,
    )
    val nearTopRight = isNearTopRight(targetBounds, snapshot.rootBounds)
    val nearPopupEdge = isNearPopupEdge(targetBounds, snapshot.rootBounds)
    val compactControl = isIndependentCloseTarget(targetBounds, snapshot.rootBounds)
    val unlabeledEdgeClose = isLikelyUnlabeledEdgeClose(
      node = node,
      target = target,
      targetResourceId = targetResourceId,
      nearPopupEdge = nearPopupEdge,
      compactControl = compactControl,
      ocrCloseGlyph = ocrFrame?.closeGlyphText?.any {
        isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds)
      } == true,
    )
    val localStrongAdContext = explicitAdResource ||
      hasStrongAdSignal(node.label, resourceId) ||
      node.ancestorRegions.any { region ->
        isLocalAdRegion(region, snapshot.rootBounds) &&
          hasStrongAdSignal(region.label, region.resourceId)
      }
    val fullScreenAdContext = hasFullScreenAdEvidenceWithinOverlay(node, snapshot)
    val ocrOverlayContext = hasOcrOverlayEvidence(node, targetBounds, snapshot, ocrFrame)
    val ocrFullScreenAdContext = hasOcrBackedFullScreenAdCloseContext(
      targetBounds, closeLabel || explicitAdResource || unlabeledEdgeClose, snapshot, ocrFrame,
    )
    val ocrGlyphCloseSemantic = ocrFrame?.closeGlyphText?.any {
      isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds)
    } == true
    val mobileGiftPromoContext = hasOcrBackedMobileGiftPromoCloseContext(
      targetBounds = targetBounds,
      snapshot = snapshot,
      frame = ocrFrame,
    )
    val tencentFreeViewingPromoContext = hasOcrBackedTencentFreeViewingPromoCloseContext(
      targetBounds = targetBounds,
      snapshot = snapshot,
      frame = ocrFrame,
    )
    val ocrFloatingCreativeContext = mobileGiftPromoContext || tencentFreeViewingPromoContext ||
      hasOcrBackedFloatingCreativeCloseContext(
        node = node,
        targetBounds = targetBounds,
        hasCloseSemantic = closeLabel || explicitAdResource || unlabeledEdgeClose || ocrGlyphCloseSemantic,
        snapshot = snapshot,
        frame = ocrFrame,
      )
    val belongsToAdOverlay = node.ancestorRegions.any { region ->
      region.path != "0" && isLocalAdRegion(region, snapshot.rootBounds) && isOverlayLayer(region)
    }
    if (!closeLabel && !explicitAdResource && !unlabeledEdgeClose && !mobileGiftPromoContext &&
      !tencentFreeViewingPromoContext &&
      caiyunInterstitialEvidence == null && mobilePosterEvidence == null &&
      kplFinalsPosterEvidence == null && mobilePlanUpgradeEvidence == null && oppeinDismissEvidence == null
    ) return null
    val genericCloseLabel = isGenericPopupCloseLabel(compact)

    // Do not use the whole screen's commercial/benefit text as evidence. A
    // normal dialog can contain words such as "会员" or "福利" elsewhere.
    // Require an ad marker on this control, its ancestors, or a separately
    // verified full-screen ad context. The latter is deliberately stricter:
    // it needs a large overlay/panel plus a cluster of ad/commercial labels.
    if (!localStrongAdContext && !fullScreenAdContext && !ocrOverlayContext && !ocrFullScreenAdContext &&
      !ocrFloatingCreativeContext &&
      caiyunInterstitialEvidence == null && mobilePosterEvidence == null &&
      kplFinalsPosterEvidence == null && mobilePlanUpgradeEvidence == null && oppeinDismissEvidence == null
    ) return null
    if (!belongsToAdOverlay && !fullScreenAdContext && !ocrOverlayContext && !ocrFullScreenAdContext &&
      !ocrFloatingCreativeContext &&
      !explicitAdResource && caiyunInterstitialEvidence == null &&
      mobilePosterEvidence == null && kplFinalsPosterEvidence == null && mobilePlanUpgradeEvidence == null &&
      oppeinDismissEvidence == null
    ) return null
    if (((!nearPopupEdge && !ocrFloatingCreativeContext) ||
      (!compactControl && !ocrFullScreenAdContext && !ocrFloatingCreativeContext)) &&
      kplFinalsPosterEvidence == null && mobilePlanUpgradeEvidence == null && oppeinDismissEvidence == null
    ) return null

    // Generic "关闭"/X controls are only safe in the conventional ad position.
    // Ad-specific labels such as "关闭广告" may also appear on the popup edge.
    if (genericCloseLabel && !nearTopRight && !explicitAdResource && !ocrOverlayContext &&
      !ocrFloatingCreativeContext && kplFinalsPosterEvidence == null && mobilePlanUpgradeEvidence == null
    ) return null
    if (unlabeledEdgeClose && !nearPopupEdge &&
      caiyunInterstitialEvidence == null && !mobileGiftPromoContext && kplFinalsPosterEvidence == null &&
      oppeinDismissEvidence == null && !tencentFreeViewingPromoContext
    ) return null

    var score = when {
      oppeinDismissEvidence != null -> 148
      tencentFreeViewingPromoContext -> 130
      mobilePosterEvidence != null -> 142
      mobilePlanUpgradeEvidence != null -> 136
      kplFinalsPosterEvidence != null -> 134
      mobileGiftPromoContext -> 122
      explicitAdResource -> 124
      caiyunInterstitialEvidence != null -> 122
      isAdSpecificCloseLabel(compact) -> 114
      ocrFloatingCreativeContext -> 112
      ocrFullScreenAdContext -> 112
      ocrOverlayContext -> 110
      fullScreenAdContext -> 108
      else -> 100
    }
    if (explicitAdResource) score += 30
    if (nearTopRight) score += 18
    if (nearPopupEdge) score += 18
    if (compactControl) score += 8
    if (localStrongAdContext) score += 26
    if (fullScreenAdContext) score += 24

    return DetectionAction(
      target = target,
      targetBounds = targetBounds,
      score = score,
      minimumScore = if (explicitAdResource || ocrFullScreenAdContext ||
        ocrFloatingCreativeContext ||
        caiyunInterstitialEvidence != null || mobilePosterEvidence != null || kplFinalsPosterEvidence != null ||
        mobilePlanUpgradeEvidence != null || oppeinDismissEvidence != null
      ) 120 else 112,
      actionPriority = 1,
      ruleId = when {
        oppeinDismissEvidence != null -> "builtin.popup.close.oppein-recommended-reward"
        tencentFreeViewingPromoContext -> "builtin.popup.close.tencent-free-viewing-promo"
        mobilePosterEvidence != null -> "builtin.popup.close.mobile-campaign-carousel"
        mobilePlanUpgradeEvidence != null -> "builtin.popup.close.mobile-plan-upgrade-modal"
        kplFinalsPosterEvidence != null -> "builtin.popup.close.kpl-finals-poster"
        mobileGiftPromoContext -> "builtin.popup.close.mobile-gift-promo"
        explicitAdResource -> "builtin.popup.close.resource-id"
        caiyunInterstitialEvidence != null -> "builtin.popup.close.caiyun-interstitial.bottom-center"
        ocrFloatingCreativeContext -> "builtin.popup.close.ocr-floating-creative"
        ocrFullScreenAdContext -> "builtin.popup.close.ocr-fullscreen-creative"
        ocrOverlayContext -> "builtin.popup.close.ocr-overlay"
        fullScreenAdContext -> "builtin.popup.close.fullscreen-ad"
        else -> "builtin.popup.close.context"
      },
      label = node.label.ifBlank { node.className }.take(MAX_LOG_LABEL_LENGTH),
      successText = "已关闭弹窗广告",
      category = DetectionCategory.POPUP,
      evidenceFingerprint = when {
        oppeinDismissEvidence != null -> oppeinDismissEvidence
        tencentFreeViewingPromoContext -> "tencent-free-viewing-promo"
        kplFinalsPosterEvidence != null -> kplFinalsPosterEvidence
        mobilePosterEvidence != null -> mobilePosterEvidence
        mobilePlanUpgradeEvidence != null -> mobilePlanUpgradeEvidence
        caiyunInterstitialEvidence != null -> caiyunInterstitialEvidence
        else -> ocrFrame?.lines?.filter { isAdRelatedOcrText(it.text) }
          ?.joinToString("|") { it.compactText }?.take(240).orEmpty()
      },
    )
  }

  /** Match observed WiFi SDK creatives in their own stable overlay subtree. */
  private fun findKnownWifiPromotionCloseCandidate(
    node: ScreenNode,
    target: AccessibilityNodeInfo,
    targetBounds: Rect,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): DetectionAction? {
    // Some SDKs expose the X as a non-clickable image inside its own small
    // clickable parent. `target` is the nearest such ancestor; the classifier
    // below still bounds that actual tap target and ties it to the same visual X.
    if (!WifiPromotionRules.isSupportedHost(snapshot.packageName) ||
      !target.isClickable || !target.isVisibleToUser || !target.isEnabled ||
      !node.isVisible || !node.isEnabled || node.isScrollable ||
      !node.controlLabels.all {
        AdSemanticRules.isNeutralControlLabel(it) || AdSemanticRules.selectCloseLabel(listOf(it)) != null
      }
    ) return null
    val currentFrame = frame ?: return null
    if (!isOcrWindowCurrent(currentFrame, snapshot)) return null
    // An ID, the screen corner or a circle does not prove that this is an X.
    if (currentFrame.closeGlyphText.none {
        isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds)
      }
    ) return null

    for (region in node.ancestorRegions.sortedBy { it.bounds.width().toLong() * it.bounds.height() }) {
      if (isScrollingRegion(region) || !region.bounds.contains(targetBounds) ||
        !isOcrScopeCurrent(currentFrame, snapshot, region.path)
      ) continue
      val localNodes = snapshot.nodes.filter {
        it.isVisible && (it.path == region.path || AdDecisionPolicy.isDescendantOf(it.path, region.path))
      }
      if (localNodes.any { it.isScrollable || it.isEditable || it.isPassword } ||
        localNodes.any { it.controlLabels.any(AdSemanticRules::isSensitiveUiContext) }
      ) continue
      val texts = (currentFrame.lines + currentFrame.elements.filter { isExplicitAdBadge(it.compactText) })
        .distinctBy { it.compactText to it.screenBounds }
        .map { AdCreativeRules.Text(it.text, it.screenBounds.toBox()) }
      val creatives = localNodes.asSequence()
        .filter { candidate ->
          candidate.node != target && hasUsableBounds(candidate.bounds) &&
            (isVisualCreativeNode(candidate) || (
              candidate.path != region.path &&
                localNodes.any { child -> isVisualCreativeNode(child) &&
                  AdDecisionPolicy.isDescendantOf(child.path, candidate.path) }
              ))
        }
        .distinctBy { it.bounds }
      for (creative in creatives) {
        val kind = WifiPromotionRules.classify(
          snapshot.packageName, snapshot.rootBounds.toBox(), region.bounds.toBox(),
          creative.bounds.toBox(), targetBounds.toBox(), texts,
        ) ?: continue
        // The SDK's caption may be a sibling just below the banner. In that
        // case validate the whole window as well, not only the button subtree.
        val evidenceScope = if (kind == WifiPromotionRules.Kind.EXTERNAL_FLOATING_BANNER) "0" else region.path
        if (!isOcrScopeCurrent(currentFrame, snapshot, evidenceScope)) continue
        return DetectionAction(
          target = target,
          targetBounds = targetBounds,
          score = if (kind == WifiPromotionRules.Kind.VIDEO_POSTER) 184 else 164,
          minimumScore = 150,
          actionPriority = 1,
          ruleId = kind.ruleId,
          label = "关闭促销浮层",
          successText = "已关闭促销浮层",
          category = if (kind == WifiPromotionRules.Kind.CALENDAR_DOWNLOAD_CARD) DetectionCategory.FEED else DetectionCategory.POPUP,
          evidenceFingerprint = "${region.path}|${kind.name}",
          allowVerifiedTouchFallback = true,
          touchEvidenceScope = evidenceScope,
        )
      }
    }
    return null
  }

  private fun findFeedCloseCandidate(
    node: ScreenNode,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): DetectionAction? {
    if (!store.isSettingEnabled(ClearScreenStore.KEY_CLOSE_FEED_ADS, true)) return null
    val ocrFrame = frame?.takeIf { isOcrScopeCurrent(it, snapshot, node.path) }
    if (ocrFrame == null || !node.isEnabled || !node.isVisible) return null
    val target = clickableTarget(node, snapshot) ?: return null
    if (!target.isVisibleToUser || !target.isEnabled) return null

    val targetBounds = Rect().also(target::getBoundsInScreen)
    if (!hasUsableBounds(targetBounds)) return null
    val compact = AdSemanticRules.selectCloseLabel(node.controlLabels) ?: node.compactLabel
    val ocrCloseLine = ocrFrame?.closeGlyphText?.firstOrNull { line ->
      isCompactOcrCloseGlyph(line, targetBounds, snapshot.rootBounds)
    }
    val adSpecificClose = isAdSpecificCloseLabel(compact) ||
      hasAdCloseResourceId(node.resourceId) ||
      hasAdCloseResourceId(target.viewIdResourceName.orEmpty().lowercase(Locale.ROOT))
    val genericClose = isGenericPopupCloseLabel(compact) ||
      isLikelyUnlabeledCloseIcon(node, target) ||
      (node.controlLabels.all(AdSemanticRules::isNeutralControlLabel) && ocrCloseLine != null)
    findKnownCaiyunSwipeRedirectCardClose(
      node, target, targetBounds, snapshot, ocrFrame,
    )?.let { return it }
    if (!adSpecificClose && !genericClose) return null

    val card = node.ancestorRegions.asSequence()
      .filter { region ->
        isPotentialFeedCard(region, node.bounds, targetBounds, snapshot.rootBounds) ||
          isPotentialOcrAdBanner(region, snapshot.rootBounds, targetBounds)
      }
      .mapNotNull { region ->
        val evidence = findFeedAdEvidence(region, snapshot, ocrFrame) ?: return@mapNotNull null
        val horizontalBanner = isPotentialOcrAdBanner(region, snapshot.rootBounds, targetBounds)
        if (horizontalBanner && (!evidence.explicitAdMarker || !evidence.hasCallToAction ||
            target != node.node || !isUninterruptedAdCardScope(region, snapshot) || ocrCloseLine == null ||
            !AdGeometryRules.isBannerCloseTarget(
              targetBounds.toBox(), ocrCloseLine.screenBounds.toBox(), region.bounds.toBox(),
              snapshot.rootBounds.toBox(),
            )
          )
        ) return@mapNotNull null
        if (ocrCloseLine != null && (!(evidence.explicitAdMarker || evidence.downloadDisclosure) ||
            !region.bounds.contains(ocrCloseLine.screenBounds.centerX(), ocrCloseLine.screenBounds.centerY())
          )
        ) return@mapNotNull null
        val verifiedSideClose = evidence.explicitAdMarker && evidence.hasCallToAction &&
          target == node.node && !node.isScrollable && ocrCloseLine != null &&
          isUninterruptedAdCardScope(region, snapshot) &&
          AdGeometryRules.isRightEdgeAdCardClose(
            targetBounds.toBox(), ocrCloseLine.screenBounds.toBox(), region.bounds.toBox(),
            snapshot.rootBounds.toBox(),
          )
        if (!horizontalBanner && !verifiedSideClose && !isCloseAtCardEdge(
            node = node,
            targetBounds = targetBounds,
            cardBounds = region.bounds,
            adSpecificClose = adSpecificClose,
            closeVisualBounds = ocrCloseLine?.screenBounds,
          )
        ) return@mapNotNull null
        Pair(region, evidence)
      }
      .minByOrNull { it.first.bounds.width().toLong() * it.first.bounds.height().toLong() }
      ?: return null

    val region = card.first
    val targetArea = targetBounds.width().toLong() * targetBounds.height().toLong()
    val regionArea = region.bounds.width().toLong().coerceAtLeast(1L) *
      region.bounds.height().toLong().coerceAtLeast(1L)
    val horizontalBanner = isPotentialOcrAdBanner(region, snapshot.rootBounds, targetBounds)
    // A row's 48dp touch area can be nearly as tall as the row. Its glyph and
    // screen-relative limits were checked above; a percentage of card height
    // would reject valid controls even on an explicitly marked ad row.
    if (!horizontalBanner) {
      if (targetArea > regionArea * MAX_FEED_CLOSE_TARGET_AREA_RATIO) return null
      if (targetBounds.width() > region.bounds.width() * MAX_FEED_CLOSE_TARGET_WIDTH_RATIO ||
        targetBounds.height() > region.bounds.height() * MAX_FEED_CLOSE_TARGET_HEIGHT_RATIO
      ) return null
    }
    val rightEdgeClose = !isCloseAtCardEdge(node, targetBounds, region.bounds, adSpecificClose,
      ocrCloseLine?.screenBounds)

    return DetectionAction(
      target = target,
      targetBounds = targetBounds,
      score = if (card.second.explicitAdMarker || card.second.downloadDisclosure) 152 else 132,
      minimumScore = 120,
      actionPriority = 1,
      ruleId = when {
        card.second.downloadDisclosure -> "builtin.feed.close.download-disclosure"
        rightEdgeClose -> "builtin.feed.close.ocr-right-edge"
        else -> "builtin.feed.close.ocr-card"
      },
      label = node.label.ifBlank { node.className }.take(MAX_LOG_LABEL_LENGTH),
      successText = "已关闭信息流广告",
      category = DetectionCategory.FEED,
      evidenceFingerprint = "${region.resourceId}|${card.second.fingerprint}".take(300),
    )
  }

  private fun findKnownCaiyunSwipeRedirectCardClose(
    node: ScreenNode,
    target: AccessibilityNodeInfo,
    targetBounds: Rect,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): DetectionAction? {
    if (snapshot.packageName != KNOWN_CAIYUN_INTERSTITIAL_PACKAGE ||
      !node.isVisible || !node.isEnabled || node.isScrollable ||
      !target.isVisibleToUser || !target.isEnabled || !target.isClickable ||
      isUnsafeCaiyunRedirectClickNode(node, snapshot) ||
      isUnsafeCaiyunRedirectClickTarget(target, snapshot.packageName) ||
      !node.controlLabels.all {
        AdSemanticRules.isNeutralControlLabel(it) || AdSemanticRules.selectCloseLabel(listOf(it)) != null
      }
    ) return null

    val currentFrame = frame ?: return null
    if (!isOcrWindowCurrent(currentFrame, snapshot) ||
      !isOcrScopeCurrent(currentFrame, snapshot, node.path) ||
      currentFrame.closeGlyphText.none {
        isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds)
      }
    ) return null

    val texts = currentFrame.compositionText + snapshot.nodes.asSequence()
      .filter { it.isVisible }
      .flatMap { visibleNode ->
        visibleNode.controlLabels.asSequence().map {
          AdCreativeRules.Text(it, visibleNode.bounds.toBox())
        }
      }
      .toList()
    if (!AdCreativeRules.hasCaiyunSwipeRedirectVideoCard(
        snapshot.packageName, texts, targetBounds.toBox(), snapshot.rootBounds.toBox(),
      )
    ) return null

    return DetectionAction(
      target = target,
      targetBounds = targetBounds,
      score = 186,
      minimumScore = 160,
      actionPriority = 1,
      ruleId = "builtin.feed.close.caiyun-swipe-redirect-video-card",
      label = node.label.ifBlank { node.resourceId }.take(MAX_LOG_LABEL_LENGTH),
      successText = "已关闭信息流广告",
      category = DetectionCategory.FEED,
      evidenceFingerprint = "${node.path}|caiyun-swipe-redirect-video-card",
    )
  }

  /** A small, independently clickable X on an explicitly marked ad card.
   * Covers player pause overlays and inline banners when the app exposes both
   * the ad badge and close control in the same accessibility subtree.
   */
  private fun findEmbeddedAdCloseCandidate(
    node: ScreenNode,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): DetectionAction? {
    if (!store.isSettingEnabled(ClearScreenStore.KEY_CLOSE_POPUP_ADS, true) ||
      !node.isVisible || !node.isEnabled || !node.node.isClickable
    ) return null
    val ocrFrame = frame?.takeIf { isOcrScopeCurrent(it, snapshot, node.path) }
    val target = clickableTarget(node, snapshot) ?: return null
    if (target != node.node) return null
    val targetBounds = node.bounds
    if (!hasUsableBounds(targetBounds)) return null
    val closeId = node.resourceId
    val explicitAdClose = isAdSpecificCloseLabel(node.compactLabel) ||
      hasAdCloseResourceId(closeId)
    val closeSemantic = explicitAdClose ||
      isGenericPopupCloseLabel(node.compactLabel) ||
      hasGenericCloseResourceId(closeId) ||
      ocrFrame?.closeGlyphText?.any {
        isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds)
      } == true
    if (!closeSemantic) return null

    val rootArea = snapshot.rootBounds.width().toLong().coerceAtLeast(1L) *
      snapshot.rootBounds.height().toLong().coerceAtLeast(1L)
    val closeArea = targetBounds.width().toLong() * targetBounds.height().toLong()
    val regionWithBadge = node.ancestorRegions.asSequence()
      .filter { region ->
        region.path != "0" && hasUsableBounds(region.bounds) &&
          region.bounds.contains(targetBounds.centerX(), targetBounds.centerY()) &&
          !isScrollingRegion(region)
      }
      .mapNotNull { region ->
        val regionArea = region.bounds.width().toLong() * region.bounds.height().toLong()
        val badge = snapshot.nodes.firstOrNull { candidate ->
          candidate.isVisible && candidate.path != node.path &&
            candidate.ancestorRegions.any { it.path == region.path } &&
            isExplicitAdBadge(candidate.compactLabel) &&
            candidate.bounds.width().toLong() * candidate.bounds.height().toLong() <= regionArea / 10
        } ?: return@mapNotNull null
        val cardWidth = region.bounds.width().coerceAtLeast(1)
        val cardHeight = region.bounds.height().coerceAtLeast(1)
        val x = (targetBounds.centerX() - region.bounds.left).toDouble() / cardWidth
        val y = (targetBounds.centerY() - region.bounds.top).toDouble() / cardHeight
        val glyph = ocrFrame?.closeGlyphText?.firstOrNull {
          isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds)
        }
        val sideClose = if (ocrFrame != null && glyph != null && isUninterruptedAdCardScope(region, snapshot) &&
          AdGeometryRules.isRightEdgeAdCardClose(targetBounds.toBox(), glyph.screenBounds.toBox(),
            region.bounds.toBox(), snapshot.rootBounds.toBox())
        ) {
          findFeedAdEvidence(region, snapshot, ocrFrame)?.let { it.explicitAdMarker && it.hasCallToAction } == true
        } else false
        val allowed = AdDecisionPolicy.allowEmbeddedAdClose(
          directClickable = true,
          sameSubtree = AdDecisionPolicy.isDescendantOf(badge.path, region.path),
          explicitAdBadge = true,
          closeSemantic = closeSemantic,
          atVerifiedCardEdge = AdDecisionPolicy.isVerifiedCardEdge(x, y, explicitAdClose) || sideClose,
          cardAreaRatio = regionArea.toDouble() / rootArea,
          closeAreaRatio = closeArea.toDouble() / regionArea.coerceAtLeast(1L),
          closeWidthRatio = targetBounds.width().toDouble() / cardWidth,
          closeHeightRatio = targetBounds.height().toDouble() / cardHeight,
        )
        if (allowed) Pair(region, badge) else null
      }
      .minByOrNull { (region, _) -> region.bounds.width().toLong() * region.bounds.height().toLong() }
      ?: return null

    return DetectionAction(
      target = target,
      targetBounds = targetBounds,
      score = 168,
      minimumScore = 160,
      actionPriority = 1,
      ruleId = "builtin.popup.close.embedded-ad-card",
      label = node.label.ifBlank { node.resourceId }.take(MAX_LOG_LABEL_LENGTH),
      successText = "已关闭广告卡片",
      category = DetectionCategory.POPUP,
      evidenceFingerprint = "${regionWithBadge.first.path}|${regionWithBadge.second.compactLabel}",
    )
  }

  private fun isExplicitAdBadge(label: String): Boolean = AdControlEvidenceRules.isExplicitAdBadge(label)

  private fun findKnownMobilePosterAdEvidence(
    node: ScreenNode,
    target: AccessibilityNodeInfo,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): String? {
    if (snapshot.packageName != "com.greenpoint.android.mc10086.activity" || frame == null ||
      target != node.node || !node.node.isClickable || !isOcrWindowCurrent(frame, snapshot)
    ) return null
    val regions = node.ancestorRegions.sortedBy { it.bounds.width().toLong() * it.bounds.height() }
    for (region in regions) {
      if (isScrollingRegion(region) || !region.bounds.contains(node.bounds) ||
        !isOcrScopeCurrent(frame, snapshot, region.path)
      ) continue
      val localNodes = snapshot.nodes.filter {
        it.isVisible && (it.path == region.path || AdDecisionPolicy.isDescendantOf(it.path, region.path))
      }
      // Do not borrow the underlying store page's carousel or marketing copy.
      if (localNodes.any { it.isScrollable || it.isEditable }) continue
      val texts = frame.lines.filter { region.bounds.contains(it.screenBounds) }
        .map { AdCreativeRules.Text(it.text, it.screenBounds.toBox()) } +
        localNodes.flatMap { local -> local.controlLabels.map { AdCreativeRules.Text(it, local.bounds.toBox()) } }
      val posters = localNodes.filter {
        it.path != node.path && (it.className.contains("imageview") || it.className.contains("webview"))
      }
      for (poster in posters) {
        val posterTexts = texts.filter { poster.bounds.contains(it.bounds.centerX, it.bounds.centerY) }.map { it.value }
        if (AdCreativeRules.hasMobileCampaignPosterComposition(
            snapshot.packageName, poster.bounds.toBox(), node.bounds.toBox(), snapshot.rootBounds.toBox(),
            posterTexts, texts,
          )
        ) return "${region.path}|${poster.resourceId}|mobile-video-benefit-carousel"
      }
    }
    return null
  }

  private fun findKnownKplFinalsPosterAdEvidence(
    node: ScreenNode,
    target: AccessibilityNodeInfo,
    targetBounds: Rect,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): String? {
    if (!target.isClickable || !target.isVisibleToUser || !target.isEnabled ||
      !node.isVisible || !node.isEnabled || node.isScrollable ||
      !node.controlLabels.all {
        AdSemanticRules.isNeutralControlLabel(it) || AdSemanticRules.selectCloseLabel(listOf(it)) != null
      }
    ) return null

    val currentFrame = frame ?: return null
    if (!isOcrWindowCurrent(currentFrame, snapshot) ||
      !isOcrScopeCurrent(currentFrame, snapshot, node.path) ||
      currentFrame.closeGlyphText.none {
        isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds)
      } ||
      !AdCreativeRules.hasKplFinalsPosterClose(
        currentFrame.compositionText, targetBounds.toBox(), snapshot.rootBounds.toBox(),
      )
    ) return null

    return "${node.path}|kpl-finals-poster"
  }

  private fun findKnownMobilePlanUpgradeAdEvidence(
    node: ScreenNode,
    target: AccessibilityNodeInfo,
    targetBounds: Rect,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): String? {
    if (snapshot.packageName != MOBILE_TRAFFIC_CARD_PACKAGE ||
      target != node.node || !node.node.isClickable || node.isScrollable ||
      !node.controlLabels.all { AdSemanticRules.isNeutralControlLabel(it) || isPopupCloseLabel(it) }
    ) return null

    val currentFrame = frame ?: return null
    val hasCloseGlyph = currentFrame.closeGlyphText.any {
      isCompactOcrCloseGlyph(it, targetBounds, snapshot.rootBounds)
    }
    val targetResourceId = target.viewIdResourceName.orEmpty().lowercase(Locale.ROOT)
    val hasCloseIdentity = AdSemanticRules.selectCloseLabel(node.controlLabels) != null ||
      hasGenericCloseResourceId(node.resourceId) || hasGenericCloseResourceId(targetResourceId)
    if (!isOcrWindowCurrent(currentFrame, snapshot) ||
      !isOcrScopeCurrent(currentFrame, snapshot, node.path) ||
      (!hasCloseGlyph && !hasCloseIdentity)
    ) return null

    val texts = currentFrame.compositionText + snapshot.nodes.asSequence()
      .filter { it.isVisible }
      .flatMap { visibleNode ->
        visibleNode.controlLabels.asSequence().map {
          AdCreativeRules.Text(it, visibleNode.bounds.toBox())
        }
      }
      .toList()
    if (!AdCreativeRules.hasMobilePlanUpgradePopup(
        snapshot.packageName, texts, targetBounds.toBox(), snapshot.rootBounds.toBox(),
      )
    ) return null

    return "${node.path}|mobile-plan-upgrade-modal"
  }

  private fun hasOcrOverlayEvidence(
    node: ScreenNode,
    targetBounds: Rect,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame?,
  ): Boolean {
    if (frame == null || !isOcrWindowCurrent(frame, snapshot)) return false
    if (!isNearOcrPopupScreenEdge(targetBounds, snapshot.rootBounds)) return false

    // OCR may authorize a generic X only from the same overlay subtree. A
    // separate feed banner elsewhere on the page must never authorize this X.
    val overlayRegion = node.ancestorRegions.asSequence()
      .filter { region ->
        (isOverlayLayer(region) || isPotentialOcrAdContainer(region, snapshot.rootBounds)) &&
          region.bounds.contains(targetBounds.centerX(), targetBounds.centerY()) &&
          isOcrScopeCurrent(frame, snapshot, region.path)
      }
      .filter { region ->
        val localLines = frame.lines.filter { line ->
          region.bounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY())
        }
        val promoMarkers = (COMMERCIAL_AD_MARKERS + OCR_PROMOTIONAL_OFFER_MARKERS).distinct()
        localLines.any { hasStrongAdSignal(it.text) } ||
          hasStrongAdSignal(joinOcrLineText(localLines)) ||
          countDistinctOcrMarkers(localLines, COMMERCIAL_AD_MARKERS) >=
          MIN_OCR_OVERLAY_COMMERCIAL_SIGNALS ||
          (countDistinctOcrMarkers(localLines, promoMarkers) >=
            MIN_OCR_OVERLAY_COMMERCIAL_SIGNALS && hasOcrPromotionalAction(localLines))
      }
      .minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
      ?: return false
    val overlayLines = frame.lines.filter { line ->
      overlayRegion.bounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY())
    }
    val root = snapshot.rootBounds
    val rootArea = root.width().toLong().coerceAtLeast(1L) * root.height().toLong().coerceAtLeast(1L)
    val overlayArea = overlayRegion.bounds.width().toLong().coerceAtLeast(0L) *
      overlayRegion.bounds.height().toLong().coerceAtLeast(0L)
    val boundedOverlay = overlayArea.toDouble() / rootArea <= MAX_AD_CONTEXT_REGION_RATIO
    val centralLines = overlayLines.filter { line ->
      val centerX = line.screenBounds.centerX()
      val centerY = line.screenBounds.centerY()
      centerX in (root.left + root.width() * 0.12f).toInt()..(root.left + root.width() * 0.88f).toInt() &&
        centerY in (root.top + root.height() * 0.12f).toInt()..(root.top + root.height() * 0.90f).toInt()
    }
    val adMarker = overlayLines.any { hasStrongAdSignal(it.text) } ||
      hasStrongAdSignal(joinOcrLineText(overlayLines))
    val commercialCount = countDistinctOcrMarkers(centralLines, COMMERCIAL_AD_MARKERS)
    val callToAction = hasOcrPromotionalAction(centralLines)
    val overlayHintCount = overlayLines.count { line -> SCREEN_OVERLAY_HINTS.any(line.compactText::contains) }
    val explicitOverlayCopy = overlayHintCount >= 2 && adMarker &&
      (commercialCount >= 2 || callToAction)
    val densePosterCopy = centralLines.size >= MIN_OCR_OVERLAY_LINES &&
      adMarker && commercialCount >= MIN_OCR_OVERLAY_COMMERCIAL_SIGNALS && callToAction
    val semanticOcrEvidence = (boundedOverlay &&
      (adMarker || commercialCount >= MIN_OCR_OVERLAY_COMMERCIAL_SIGNALS)) ||
      explicitOverlayCopy || densePosterCopy
    if (isOverlayLayer(overlayRegion)) return semanticOcrEvidence

    val localPromoMarkers = (COMMERCIAL_AD_MARKERS + OCR_PROMOTIONAL_OFFER_MARKERS).distinct()
    val localPromoCount = countDistinctOcrMarkers(overlayLines, localPromoMarkers)
    val regionArea = overlayRegion.bounds.width().toLong().coerceAtLeast(0L) *
      overlayRegion.bounds.height().toLong().coerceAtLeast(0L)
    return AdDecisionPolicy.allowOcrBackedPopupClose(
      hasCloseSemantic = isPopupCloseLabel(node.compactLabel) ||
        hasAdCloseResourceId(node.resourceId) ||
        hasGenericCloseResourceId(node.resourceId) ||
        frame.closeGlyphText.any { isCompactOcrCloseGlyph(it, targetBounds, root) },
      isBoundedLocalRegion = regionArea.toDouble() / rootArea in
        MIN_OCR_POPUP_REGION_AREA_RATIO..MAX_AD_CONTEXT_REGION_RATIO,
      hasExplicitAdMarker = overlayLines.any { hasStrongAdSignal(it.text) },
      promotionalSignalCount = localPromoCount,
      hasPromotionalAction = hasOcrPromotionalAction(overlayLines),
      isIndependentClose = isIndependentCloseTarget(targetBounds, root),
      isAtRegionEdge = isNearAdRegionEdge(targetBounds, overlayRegion.bounds),
    )
  }

  private fun isPotentialOcrAdContainer(region: AncestorRegion, rootBounds: Rect): Boolean {
    if (region.path == "0" || isScrollingRegion(region) ||
      !hasUsableBounds(region.bounds)
    ) return false
    val rootArea = rootBounds.width().toLong().coerceAtLeast(1L) *
      rootBounds.height().toLong().coerceAtLeast(1L)
    val regionArea = region.bounds.width().toLong() * region.bounds.height().toLong()
    return regionArea.toDouble() / rootArea in
      MIN_OCR_POPUP_REGION_AREA_RATIO..MAX_AD_CONTEXT_REGION_RATIO &&
      region.bounds.width() >= rootBounds.width() * MIN_OCR_POPUP_REGION_WIDTH_RATIO &&
      region.bounds.height() >= rootBounds.height() * MIN_OCR_POPUP_REGION_HEIGHT_RATIO
  }

  private fun isNearAdRegionEdge(targetBounds: Rect, regionBounds: Rect): Boolean {
    if (!hasUsableBounds(targetBounds) || !hasUsableBounds(regionBounds) ||
      !regionBounds.contains(targetBounds.centerX(), targetBounds.centerY())
    ) return false
    val x = (targetBounds.centerX() - regionBounds.left).toFloat() /
      regionBounds.width().coerceAtLeast(1)
    val y = (targetBounds.centerY() - regionBounds.top).toFloat() /
      regionBounds.height().coerceAtLeast(1)
    return (x >= OCR_POPUP_CLOSE_RIGHT_RATIO && y <= OCR_POPUP_CLOSE_TOP_RATIO) ||
      ((x <= OCR_POPUP_CLOSE_SIDE_RATIO || x >= 1f - OCR_POPUP_CLOSE_SIDE_RATIO) &&
        y in OCR_POPUP_CLOSE_SIDE_Y_MIN..OCR_POPUP_CLOSE_SIDE_Y_MAX)
  }

  private fun isNearOcrPopupScreenEdge(bounds: Rect, rootBounds: Rect): Boolean {
    if (isNearTopRight(bounds, rootBounds)) return true
    val width = rootBounds.width().coerceAtLeast(1)
    val height = rootBounds.height().coerceAtLeast(1)
    val centerX = bounds.centerX()
    val centerY = bounds.centerY()
    val nearSide = (centerX <= rootBounds.left + width * OCR_POPUP_SCREEN_SIDE_RATIO ||
      centerX >= rootBounds.left + width * (1f - OCR_POPUP_SCREEN_SIDE_RATIO)) &&
      centerY in (rootBounds.top + height * OCR_POPUP_CLOSE_SIDE_Y_MIN).toInt()..
        (rootBounds.top + height * OCR_POPUP_CLOSE_SIDE_Y_MAX).toInt()
    return nearSide
  }

  private fun joinOcrLineText(lines: List<OcrLine>): String = lines
    .sortedWith(compareBy<OcrLine> { it.screenBounds.centerY() }.thenBy { it.screenBounds.left })
    .joinToString(separator = "") { it.compactText }

  private fun countDistinctOcrMarkers(lines: List<OcrLine>, markers: List<String>): Int =
    countDistinctMatchingMarkers(
      lines.map { it.compactText } + joinOcrLineText(lines),
      markers,
    )

  private fun hasOcrPromotionalAction(
    lines: List<OcrLine>,
    includeSplashActions: Boolean = false,
  ): Boolean {
    if (lines.any(::hasPromotionalCallToAction)) return true
    val combinedText = joinOcrLineText(lines)
    if (AdControlEvidenceRules.hasCallToAction(combinedText)) return true
    val markers = if (includeSplashActions) {
      PROMOTIONAL_CTA_MARKERS + SPLASH_ACTION_MARKERS
    } else {
      PROMOTIONAL_CTA_MARKERS
    }
    return markers.any { marker -> combinedText.contains(normalizeLabel(marker)) }
  }

  private fun findCaiyunPosterClose(snapshot: AccessibilitySnapshot, frame: OcrFrame?): DetectionAction? {
    if (!store.isSettingEnabled(ClearScreenStore.KEY_CLOSE_POPUP_ADS, true) ||
      snapshot.nodes.any { it.isVisible && (it.isPassword || it.isEditable && it.isFocused) }
    ) return null
    val pair = snapshot.caiyunPoster ?: return null
    if (!hasConfirmedAdSource(snapshot, pair.close.bounds, pair.close.node, frame)) return null
    return DetectionAction(
      target = pair.close.node,
      targetBounds = Rect(pair.close.bounds),
      score = 180,
      minimumScore = 180,
      actionPriority = 0,
      ruleId = CAIYUN_POSTER_CLOSE_RULE,
      label = "海报广告关闭控件",
      successText = "已关闭弹窗广告",
      category = DetectionCategory.POPUP,
      screenSignature = snapshot.signature,
      allowVerifiedTouchFallback = true,
      touchEvidenceScope = pair.parentPath,
      foregroundOverlay = true,
    )
  }

  private fun hasCaiyunPosterAdEvidence(
    snapshot: AccessibilitySnapshot, pair: CaiyunPoster, frame: OcrFrame?,
  ): Boolean {
    if (frame == null || !isOcrScopeCurrent(frame, snapshot, pair.parentPath) ||
      screenshotDisplayBounds() != frame.displayBounds
    ) return false
    val posterBounds = pair.poster.bounds
    val badge = (frame.lines + frame.elements).any { line ->
      line.compactText == "广告" && posterBounds.contains(line.screenBounds) &&
        line.screenBounds.width() <= posterBounds.width() * 0.20 &&
        line.screenBounds.height() <= posterBounds.height() * 0.10
    }
    if (badge) return true

    // The older SVIP poster did not contain a standalone ad badge.
    val posterLines = frame.lines.filter { posterBounds.contains(it.screenBounds) }
    val posterText = posterLines.joinToString("") { it.compactText }
    return posterLines.size >= MIN_CENTERED_POSTER_OCR_LINES &&
      countDistinctMatchingMarkers(posterLines.map { it.compactText }, COMMERCIAL_AD_MARKERS) >=
        MIN_OCR_OVERLAY_COMMERCIAL_SIGNALS &&
      posterText.contains("svip") && posterText.contains("年卡") && posterText.contains("会员") &&
      (posterText.contains("抽奖") || posterText.contains("奖品")) && posterText.contains("立即查看")
  }

  /**
   * Handles the observed Caiyun Weather SDK interstitial layout only when its
   * explicit ad badge, interstitial container, action hint, and bottom-center
   * close ImageView are all present in the same accessibility window.
   */
  private fun findKnownCaiyunInterstitialAdEvidence(
    node: ScreenNode,
    target: AccessibilityNodeInfo,
    targetBounds: Rect,
    targetResourceId: String,
    snapshot: AccessibilitySnapshot,
  ): String? {
    val packageName = node.node.packageName?.toString().orEmpty()
    if (packageName != KNOWN_CAIYUN_INTERSTITIAL_PACKAGE || node.label.isNotBlank() ||
      !node.className.endsWith("imageview") ||
      (!AdCreativeRules.isCaiyunInterstitialCloseId(packageName, node.resourceId) &&
        !AdCreativeRules.isCaiyunInterstitialCloseId(packageName, targetResourceId))
    ) return null
    if (!target.isVisibleToUser || !target.isEnabled || !node.node.isClickable ||
      target != node.node
    ) return null

    val interstitialRegion = node.ancestorRegions.firstOrNull { region ->
      region.resourceId == KNOWN_CAIYUN_INTERSTITIAL_CONTAINER_ID &&
        region.bounds.contains(targetBounds.centerX(), targetBounds.centerY())
    } ?: return null
    if (node.ancestorRegions.none { region ->
        region.resourceId == KNOWN_CAIYUN_INTERSTITIAL_AD_VIEW_ID &&
          region.bounds.contains(targetBounds.centerX(), targetBounds.centerY())
      }
    ) return null

    val rootBounds = interstitialRegion.bounds
    val rootWidth = rootBounds.width().coerceAtLeast(1)
    val rootHeight = rootBounds.height().coerceAtLeast(1)
    val closeArea = targetBounds.width().toLong() * targetBounds.height().toLong()
    val rootArea = rootWidth.toLong() * rootHeight.toLong()
    val closeCenterX = (targetBounds.centerX() - rootBounds.left).toFloat() / rootWidth
    val closeCenterY = (targetBounds.centerY() - rootBounds.top).toFloat() / rootHeight
    val closeBottomGap = (rootBounds.bottom - targetBounds.bottom).toFloat() / rootHeight
    if (targetBounds.width() > rootWidth * CAIYUN_INTERSTITIAL_CLOSE_MAX_WIDTH_RATIO ||
      targetBounds.height() > rootHeight * CAIYUN_INTERSTITIAL_CLOSE_MAX_HEIGHT_RATIO ||
      closeArea.toDouble() / rootArea > CAIYUN_INTERSTITIAL_CLOSE_MAX_AREA_RATIO ||
      closeCenterX !in CAIYUN_INTERSTITIAL_CLOSE_CENTER_X_MIN..CAIYUN_INTERSTITIAL_CLOSE_CENTER_X_MAX ||
      closeCenterY !in CAIYUN_INTERSTITIAL_CLOSE_CENTER_Y_MIN..CAIYUN_INTERSTITIAL_CLOSE_CENTER_Y_MAX ||
      closeBottomGap !in 0f..CAIYUN_INTERSTITIAL_CLOSE_MAX_BOTTOM_GAP_RATIO
    ) return null

    return targetResourceId
  }

  private fun hasFullScreenAdEvidenceWithinOverlay(
    node: ScreenNode,
    snapshot: AccessibilitySnapshot,
  ): Boolean {
    val overlayRegion = node.ancestorRegions.asSequence()
      .filter { region ->
        isOverlayLayer(region) && isLargeOverlayBounds(region.bounds, snapshot.rootBounds) &&
          region.bounds.contains(node.bounds.centerX(), node.bounds.centerY())
      }
      .minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
      ?: return false
    val rootArea = snapshot.rootBounds.width().toLong().coerceAtLeast(1L) *
      snapshot.rootBounds.height().toLong().coerceAtLeast(1L)
    val overlayArea = overlayRegion.bounds.width().toLong().coerceAtLeast(0L) *
      overlayRegion.bounds.height().toLong().coerceAtLeast(0L)
    // A full-screen root can contain unrelated page banners. For this broad
    // fallback, require OCR's denser poster-copy rule instead of mixing all
    // visible page labels into a single ad score.
    if (overlayArea.toDouble() / rootArea > MAX_AD_CONTEXT_REGION_RATIO) return false
    val overlayNodes = snapshot.nodes.filter { candidate ->
      candidate.isVisible && AdDecisionPolicy.isDescendantOf(candidate.path, overlayRegion.path)
    }
    return AdContext.from(overlayNodes, snapshot.rootBounds).hasFullScreenAdEvidence
  }

  private fun isPotentialFeedCard(
    region: AncestorRegion,
    nodeBounds: Rect,
    targetBounds: Rect,
    rootBounds: Rect,
  ): Boolean {
    if (!hasUsableBounds(region.bounds) || !region.bounds.contains(nodeBounds.centerX(), nodeBounds.centerY()) ||
      !region.bounds.contains(targetBounds.centerX(), targetBounds.centerY())
    ) return false
    if (hasPopupSignal(region.compactLabel, region.resourceId, region.className) ||
      region.resourceId.contains("overlay") || region.className.contains("overlay") ||
      isScrollingRegion(region)
    ) return false
    val rootArea = rootBounds.width().toLong().coerceAtLeast(1L) *
      rootBounds.height().toLong().coerceAtLeast(1L)
    val regionArea = region.bounds.width().toLong() * region.bounds.height().toLong()
    val ratio = regionArea.toDouble() / rootArea
    return ratio in MIN_FEED_CARD_AREA_RATIO..MAX_FEED_CARD_AREA_RATIO &&
      region.bounds.width() >= rootBounds.width() * MIN_FEED_CARD_WIDTH_RATIO &&
      region.bounds.height() >= rootBounds.height() * MIN_FEED_CARD_HEIGHT_RATIO
  }

  private fun isPotentialOcrAdBanner(
    region: AncestorRegion,
    rootBounds: Rect,
    targetBounds: Rect,
  ): Boolean =
    region.path != "0" && !isScrollingRegion(region) && hasUsableBounds(region.bounds) &&
      region.bounds.contains(targetBounds.centerX(), targetBounds.centerY()) &&
      AdGeometryRules.isHorizontalAdBanner(region.bounds.toBox(), rootBounds.toBox())

  /** Do not borrow an inline ad's evidence for controls in an enclosing list or form. */
  private fun isUninterruptedAdCardScope(region: AncestorRegion, snapshot: AccessibilitySnapshot): Boolean =
    region.path != "0" && snapshot.nodes.none { local ->
      local.isVisible && (local.path == region.path || AdDecisionPolicy.isDescendantOf(local.path, region.path)) &&
        (local.isScrollable || SCROLL_CONTAINER_CLASSES.any(local.className::contains) ||
          local.isEditable || local.isPassword || local.controlLabels.any(AdSemanticRules::isSensitiveUiContext))
    }

  private fun findFeedAdEvidence(
    region: AncestorRegion,
    snapshot: AccessibilitySnapshot,
    frame: OcrFrame,
  ): FeedAdEvidence? {
    if (!isOcrScopeCurrent(frame, snapshot, region.path)) return null
    val ocrLines = frame.lines.filter { line ->
      region.bounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY())
    }
    val treeLabels = snapshot.nodes.asSequence()
      .filter { it.isVisible && AdDecisionPolicy.isDescendantOf(it.path, region.path) }
      .map { it.label }
      .filter { it.isNotBlank() }
      .toList()
    val explicitAdMarker = ocrLines.any { hasStrongAdSignal(it.text) } ||
      treeLabels.any(::hasStrongAdSignal)
    val commercialSignals = countDistinctMatchingMarkers(
      ocrLines.map { it.compactText } + treeLabels.map(::normalizeLabel),
      COMMERCIAL_AD_MARKERS,
    )
    val hasCallToAction = hasOcrPromotionalAction(ocrLines) ||
      treeLabels.any { hasPromotionalCallToActionText(it) }
    // The supplied Caiyun cards have an app-name/version/developer disclosure
    // and an explicit download CTA, but no standalone ad badge. Keep this
    // exception confined to the observed host and this same bounded card.
    val downloadDisclosure = AdCreativeRules.hasDownloadDisclosure(
      snapshot.packageName, ocrLines.map { it.text } + treeLabels,
    )
    // Prefer an explicit in-card marker (for example the "推荐广告" badge in
    // the weather-page sample). Without it, require three distinct commercial
    // signals plus a call to action, all still inside this same card.
    if (!explicitAdMarker && !downloadDisclosure &&
      (commercialSignals < MIN_FEED_COMMERCIAL_SIGNALS || !hasCallToAction)
    ) return null

    val fingerprint = ocrLines.asSequence().map { it.compactText }
      .filter { it.isNotBlank() }
      .distinct()
      .take(MAX_FEED_FINGERPRINT_LINES)
      .joinToString(";")
    return FeedAdEvidence(explicitAdMarker, downloadDisclosure, hasCallToAction,
      fingerprint.ifBlank { "accessible-ad-marker" })
  }

  private fun isCloseAtCardEdge(
    node: ScreenNode,
    targetBounds: Rect,
    cardBounds: Rect,
    adSpecificClose: Boolean,
    closeVisualBounds: Rect? = null,
  ): Boolean {
    val width = cardBounds.width().coerceAtLeast(1)
    val height = cardBounds.height().coerceAtLeast(1)
    val visualBounds = closeVisualBounds?.takeIf(::hasUsableBounds) ?: targetBounds
    val x = (visualBounds.centerX() - cardBounds.left).toFloat() / width
    val y = (visualBounds.centerY() - cardBounds.top).toFloat() / height
    val nearTopRight = x >= FEED_CLOSE_RIGHT_EDGE_RATIO && y <= FEED_CLOSE_TOP_EDGE_RATIO
    if (nearTopRight) return true
    if (!adSpecificClose) return false
    val nearAnyEdge = x <= FEED_CLOSE_SIDE_EDGE_RATIO || x >= 1f - FEED_CLOSE_SIDE_EDGE_RATIO ||
      y <= FEED_CLOSE_TOP_EDGE_RATIO || y >= 1f - FEED_CLOSE_TOP_EDGE_RATIO
    return nearAnyEdge && (node.compactLabel.contains("关闭") || node.compactLabel.contains("close"))
  }

  private fun isLikelyUnlabeledCloseIcon(node: ScreenNode, target: AccessibilityNodeInfo): Boolean {
    if (node.label.isNotBlank()) return false
    val resourceId = node.resourceId + " " + target.viewIdResourceName.orEmpty().lowercase(Locale.ROOT)
    return AdDecisionPolicy.allowUnlabeledClose(hasGenericCloseResourceId(resourceId), false)
  }

  private fun isCompactOcrCloseGlyph(line: OcrLine, targetBounds: Rect, rootBounds: Rect): Boolean {
    if (!AdSemanticRules.isCloseGlyph(line.compactText) ||
      !targetBounds.contains(line.screenBounds.centerX(), line.screenBounds.centerY())
    ) return false
    val width = line.screenBounds.width()
    val height = line.screenBounds.height()
    if (width <= 0 || height <= 0) return false
    val aspectRatio = width.toFloat() / height
    return width <= rootBounds.width() * MAX_OCR_CLOSE_GLYPH_WIDTH_RATIO &&
      height <= rootBounds.height() * MAX_OCR_CLOSE_GLYPH_HEIGHT_RATIO &&
      aspectRatio in MIN_OCR_CLOSE_GLYPH_ASPECT_RATIO..MAX_OCR_CLOSE_GLYPH_ASPECT_RATIO
  }

  private fun hasPromotionalCallToAction(line: OcrLine): Boolean =
    hasPromotionalCallToActionText(line.compactText)

  private fun hasPromotionalCallToActionText(value: String): Boolean =
    PROMOTIONAL_CTA_MARKERS.any(normalizeLabel(value)::contains)

  private fun countDistinctMatchingMarkers(texts: List<String>, markers: List<String>): Int =
    markers.count { marker -> texts.any { it.contains(marker) } }

  private fun isAdRelatedOcrText(text: String): Boolean {
    val compact = normalizeLabel(text)
    return hasStrongAdSignal(text) || hasCommercialAdSignal(compact) ||
      hasPromotionalCallToActionText(compact)
  }

  private fun isLocalRegion(bounds: Rect, rootBounds: Rect, maxAreaRatio: Double): Boolean {
    if (!hasUsableBounds(bounds) || !hasUsableBounds(rootBounds)) return false
    val rootArea = rootBounds.width().toLong() * rootBounds.height().toLong()
    val regionArea = bounds.width().toLong() * bounds.height().toLong()
    return regionArea.toDouble() / rootArea <= maxAreaRatio
  }

  private fun isLocalAdRegion(region: AncestorRegion, rootBounds: Rect): Boolean =
    isLocalRegion(region.bounds, rootBounds, MAX_AD_CONTEXT_REGION_RATIO) &&
      !isScrollingRegion(region)

  private fun isSourceSpecificClose(packageName: String, resourceId: String): Boolean =
    packageName == KNOWN_CAIYUN_INTERSTITIAL_PACKAGE &&
      (resourceId == CAIYUN_YD_CLOSE_ID || AdCreativeRules.isCaiyunInterstitialCloseId(packageName, resourceId))

  /** The poster pair allows a capture, but only an in-poster ad signal authorizes its close. */
  private fun hasConfirmedAdSource(
    snapshot: AccessibilitySnapshot,
    bounds: Rect? = null,
    target: AccessibilityNodeInfo? = null,
    frame: OcrFrame? = null,
  ): Boolean {
    val isAdActivity = adSdkWindow?.let { it.packageName == snapshot.packageName && it.windowId == snapshot.windowId } == true
    if (bounds == null) return isAdActivity || snapshot.adSourceContainers.isNotEmpty() || snapshot.caiyunPoster != null
    val owner = if (target == null) null else snapshot.nodes.firstOrNull { it.node == target } ?: return false
    if (!isSafeAdTarget(snapshot, bounds, owner)) return false
    val poster = snapshot.caiyunPoster
    if (owner != null && poster != null && owner.path == poster.close.path) {
      return hasCaiyunPosterAdEvidence(snapshot, poster, frame)
    }
    if (isAdActivity) return true
    return snapshot.adSourceContainers.any { scope ->
      scope.bounds.contains(bounds) && (owner == null || AdDecisionPolicy.isDescendantOf(owner.path, scope.path))
    }
  }

  private fun isSafeAdTarget(snapshot: AccessibilitySnapshot, bounds: Rect, owner: ScreenNode?): Boolean {
    if (owner != null && (owner.path == "0" || !owner.isVisible || !owner.isEnabled || owner.isEditable ||
        owner.isPassword || owner.node.isCheckable || owner.bounds != bounds ||
        owner.node.windowId != snapshot.windowId)
    ) return false
    return hasUsableBounds(bounds) && snapshot.rootBounds.contains(bounds) &&
      (snapshot.packageName != KNOWN_CAIYUN_INTERSTITIAL_PACKAGE || snapshot.nodes.none { node ->
        node.isVisible && Rect.intersects(node.bounds, bounds) && isUnsafeCaiyunRedirectClickNode(node, snapshot)
      })
  }

  private fun canActOnAdSource(
    packageName: String, windowId: Int, bounds: Rect, target: AccessibilityNodeInfo? = null,
    frame: OcrFrame? = null,
    recheckLocalEvidence: ((AccessibilityNodeInfo, AccessibilitySnapshot) -> Boolean)? = null,
  ): Boolean {
    val root = findRootForPackage(packageName) ?: return false
    if (root.windowId != windowId) {
      @Suppress("DEPRECATION") root.recycle()
      return false
    }
    val snapshot = AccessibilitySnapshot.capture(root, redactInputs = true)
    return try {
      if (isProtectedTimeSensitiveSnapshot(root, snapshot) || !visualWindowUnobstructed(root, bounds)) return false
      if (recheckLocalEvidence == null) hasConfirmedAdSource(snapshot, bounds, target, frame)
      else {
        val owner = if (target == null) null else snapshot.nodes.firstOrNull { it.node == target } ?: return false
        isSafeAdTarget(snapshot, bounds, owner) &&
          snapshot.nodes.none { it.isVisible && (it.isPassword || it.isEditable && it.isFocused) } &&
          !AdDecisionPolicy.isProtectedConfirmation(snapshot.nodes.filter { it.isVisible }.map { it.compactLabel }) &&
          recheckLocalEvidence(root, snapshot)
      }
    } finally {
      snapshot.nodes.forEach { @Suppress("DEPRECATION") it.node.recycle() }
    }
  }

  private fun findRootForPackage(packageName: String): AccessibilityNodeInfo? {
    val root = foregroundRoot() ?: return null
    if (root.packageName?.toString() == packageName) return root
    @Suppress("DEPRECATION") root.recycle()
    return null
  }

  private fun isIndependentCloseTarget(bounds: Rect, rootBounds: Rect): Boolean {
    if (!hasUsableBounds(bounds) || !hasUsableBounds(rootBounds)) return false
    val rootArea = rootBounds.width().toLong() * rootBounds.height().toLong()
    val targetArea = bounds.width().toLong() * bounds.height().toLong()
    return bounds.width() <= rootBounds.width() * 0.18f &&
      bounds.height() <= rootBounds.height() * 0.12f &&
      targetArea.toDouble() / rootArea <= 0.02
  }

  private fun clickableTarget(node: ScreenNode, snapshot: AccessibilitySnapshot): AccessibilityNodeInfo? {
    var path = node.path
    repeat(MAX_CLICKABLE_ANCESTORS) {
      val current = snapshot.nodesByPath[path] ?: return null
      if (current.isVisible && current.isEnabled && current.node.isClickable) {
        return current.node
      }
      if (path == "0") return null
      // The snapshot already owns these parents. Re-fetching each parent over
      // accessibility IPC for every classifier multiplies the scan latency.
      path = path.substringBeforeLast('.')
    }
    return null
  }

  private fun appendActionEvent(
    packageName: String,
    action: DetectionAction,
    result: String,
    text: String,
  ) {
    Log.i(TAG, "ad-result package=$packageName rule=${action.ruleId} result=$result")
    store.appendEvent(
      type = "skip",
      packageName = packageName,
      ruleId = action.ruleId,
      result = result,
      text = text,
    )
  }

  private data class PendingNode(
    val node: AccessibilityNodeInfo,
    val path: String,
    val depth: Int,
    val ancestorLabels: List<String>,
    val ancestorRegions: List<AncestorRegion>,
  )

  private data class MediaWatch(val packageName: String, val deadlineAt: Long)

  private data class LateVisualProbe(
    val packageName: String, val windowId: Int, val startedAt: Long, var captured: Boolean = false,
  )

  private data class AdSdkWindow(val packageName: String, val windowId: Int)

  private data class StartupSplash(
    val packageName: String, val windowId: Int, val path: String, val resourceId: String,
    val className: String, val bounds: Rect, var ended: Boolean = false,
  )

  private data class CaiyunPoster(val poster: ScreenNode, val close: ScreenNode, val parentPath: String)

  private data class AccessibilitySnapshot(
    val nodes: List<ScreenNode>,
    val rootBounds: Rect,
    val packageName: String,
    val signature: String,
    val windowId: Int,
    val ocrNodeStates: Map<String, OcrNodeIdentity>,
  ) {
    val nodesByPath: Map<String, ScreenNode> by lazy { nodes.associateBy { it.path } }
    val splashAdContainers: List<ScreenNode> by lazy {
      val rootArea = rootBounds.width().toLong() * rootBounds.height()
      if (rootArea <= 0) return@lazy emptyList()
      val visible = nodes.filter { it.isVisible && it.node.windowId == windowId }
      visible.filter { scope ->
        if (!scope.isEnabled || scope.isScrollable || scope.isEditable || scope.isPassword ||
          !rootBounds.contains(scope.bounds) || scope.bounds.width().toLong() * scope.bounds.height() < rootArea * 0.75 ||
          !StartupControlRules.isSplashAdContainer(scope.resourceId, scope.className)
        ) return@filter false
        val local = visible.filter { AdDecisionPolicy.isDescendantOf(it.path, scope.path) }
        local.none { it.isScrollable || it.isEditable || it.isPassword ||
          SCROLL_CONTAINER_CLASSES.any(it.className::contains) ||
          it.controlLabels.any(AdSemanticRules::isSensitiveUiContext) } &&
          local.any { creative -> isVisualCreativeNode(creative) && scope.bounds.contains(creative.bounds) &&
            creative.bounds.width() >= rootBounds.width() * MIN_SPLASH_CREATIVE_WIDTH_RATIO &&
            creative.bounds.height() >= rootBounds.height() * MIN_SPLASH_CREATIVE_HEIGHT_RATIO &&
            creative.bounds.width().toLong() * creative.bounds.height() >= rootArea * MIN_SPLASH_CREATIVE_AREA_RATIO }
      }
    }
    val caiyunPoster: CaiyunPoster? by lazy {
      if (packageName != KNOWN_CAIYUN_INTERSTITIAL_PACKAGE) return@lazy null
      val poster = nodes.singleOrNull {
        it.isVisible && it.className.endsWith("imageview") && it.resourceId == KNOWN_CENTERED_POSTER_IMAGE_ID
      } ?: return@lazy null
      val close = nodes.singleOrNull {
        it.isVisible && it.isEnabled && it.node.isClickable && it.className.endsWith("imageview") &&
          it.resourceId == KNOWN_CENTERED_POSTER_CLOSE_ID && it.controlLabels.all { label ->
            AdSemanticRules.isNeutralControlLabel(label) || AdSemanticRules.selectCloseLabel(listOf(label)) != null
          }
      } ?: return@lazy null
      val parentPath = poster.path.substringBeforeLast('.', "")
      if (parentPath.isEmpty() || close.path.substringBeforeLast('.', "") != parentPath ||
        poster.node.windowId != windowId || close.node.windowId != windowId ||
        !rootBounds.contains(poster.bounds) || !rootBounds.contains(close.bounds) ||
        !isKnownCenteredPosterGeometry(poster.bounds, close.bounds, rootBounds)
      ) return@lazy null
      CaiyunPoster(poster, close, parentPath)
    }
    val adSourceContainers: List<ScreenNode> by lazy {
      val visible = nodes.filter { it.isVisible && it.node.windowId == windowId }
      visible.filter { node ->
        if (node.className in AD_SDK_VIEW_CLASSES ||
          node.resourceId.substringAfter(":id/", "") in PANGLE_SPLASH_CONTAINER_IDS
        ) true else {
          val creativeId = when (node.resourceId) {
            KNOWN_CAIYUN_INTERSTITIAL_CONTAINER_ID -> KNOWN_CAIYUN_INTERSTITIAL_AD_VIEW_ID
            CAIYUN_YD_OVERLAY_ID -> CAIYUN_YD_AD_VIEW_ID
            else -> null
          }
          when {
            packageName != KNOWN_CAIYUN_INTERSTITIAL_PACKAGE -> false
            creativeId != null ->
              visible.any { it.resourceId == creativeId && AdDecisionPolicy.isDescendantOf(it.path, node.path) }
            node.resourceId == AdCreativeRules.CAIYUN_SPLASH_CONTAINER_ID -> {
              val descendants = visible.filter { AdDecisionPolicy.isDescendantOf(it.path, node.path) }
              !node.isScrollable && descendants.none { it.isScrollable || it.isEditable || it.isPassword } &&
                AdCreativeRules.hasCaiyunSplashStructure(packageName, node.resourceId, node.bounds.toBox(),
                  rootBounds.toBox(), descendants.filter { it.className.endsWith("imageview") }.map { it.bounds.toBox() })
            }
            else -> false
          }
        }
      }
    }

    companion object {
      fun capture(root: AccessibilityNodeInfo, redactInputs: Boolean = false): AccessibilitySnapshot {
        val nodes = mutableListOf<ScreenNode>()
        val pending = ArrayDeque<PendingNode>()
        pending.add(PendingNode(root, "0", 0, emptyList(), emptyList()))
        val rootBounds = Rect().also(root::getBoundsInScreen)

        while (pending.isNotEmpty() && nodes.size < MAX_NODES_PER_SNAPSHOT) {
          val current = pending.removeFirst()
          val node = current.node
          // Offscreen forecast charts can expose hundreds of descendants. A
          // hidden subtree cannot provide a currently clickable ad control.
          if (current.depth > 0 && !node.isVisibleToUser) {
            @Suppress("DEPRECATION") node.recycle()
            continue
          }
          val redactNode = redactInputs && (node.isPassword || node.isEditable)
          val controlLabels = if (redactNode) emptyList() else readNodeLabels(node)
          val label = if (redactNode) "" else readNodeLabel(node)
          val resourceId = node.viewIdResourceName.orEmpty().lowercase(Locale.ROOT)
          val className = node.className?.toString().orEmpty().lowercase(Locale.ROOT)
          val bounds = Rect().also(node::getBoundsInScreen)
          val visible = node.isVisibleToUser && hasUsableBounds(bounds)
          nodes += ScreenNode(
            node = node,
            path = current.path,
            label = label,
            compactLabel = normalizeLabel(label),
            controlLabels = controlLabels,
            resourceId = resourceId,
            className = className,
            ancestorLabels = current.ancestorLabels,
            ancestorRegions = current.ancestorRegions,
            bounds = bounds,
            isVisible = visible,
            isEnabled = node.isEnabled,
            isEditable = node.isEditable,
            isPassword = node.isPassword,
            isFocused = node.isFocused,
            isScrollable = node.isScrollable,
            depth = current.depth,
          )

          val nextAncestors = if (label.isBlank()) {
            current.ancestorLabels
          } else {
            (current.ancestorLabels + label).takeLast(MAX_ANCESTOR_LABELS)
          }
          val nextAncestorRegions = (current.ancestorRegions + AncestorRegion(
            path = current.path,
            label = label,
            compactLabel = normalizeLabel(label),
            resourceId = resourceId,
            className = className,
            bounds = bounds,
            isScrollable = node.isScrollable,
          )).takeLast(MAX_ANCESTOR_REGIONS)
          if (current.depth >= MAX_TREE_DEPTH || redactNode) continue
          for (index in 0 until node.childCount) {
            if (nodes.size + pending.size >= MAX_NODES_PER_SNAPSHOT) break
            node.getChild(index)?.let { child ->
              pending.add(PendingNode(child, "${current.path}.$index", current.depth + 1,
                nextAncestors, nextAncestorRegions))
            }
          }
        }

        while (pending.isNotEmpty()) {
          @Suppress("DEPRECATION") pending.removeFirst().node.recycle()
        }

        val countdownSkipPaths = nodes.asSequence().filter { owner ->
          owner.isVisible && owner.node.isClickable && !owner.isScrollable &&
            owner.bounds.width() <= rootBounds.width() * 0.52 &&
            owner.bounds.height() <= rootBounds.height() * 0.20 &&
            owner.bounds.width().toLong() * owner.bounds.height() <=
              rootBounds.width().toLong() * rootBounds.height() * 0.065
        }.filter { owner ->
          val labels = nodes.asSequence()
            .filter { it.path == owner.path || AdDecisionPolicy.isDescendantOf(it.path, owner.path) }
            .flatMap { it.controlLabels.asSequence() }.toList()
          AdSemanticRules.selectSkipLabel(labels) != null && !AdSemanticRules.hasPendingSkipHint(labels)
        }.map { it.path }.toSet()
        return AccessibilitySnapshot(
          nodes = nodes,
          rootBounds = rootBounds,
          packageName = root.packageName?.toString().orEmpty(),
          windowId = root.windowId,
          ocrNodeStates = nodes.asSequence().filter { it.isVisible }.associate { node ->
            node.path to OcrNodeIdentity(
              node.node.hashCode(), node.resourceId, node.className,
              AdGeometryRules.Box(node.bounds.left, node.bounds.top, node.bounds.right, node.bounds.bottom),
              node.controlLabels.map { label -> AdSemanticRules.ocrEvidenceLabel(label,
                countdownSkipPaths.any { node.path == it || AdDecisionPolicy.isDescendantOf(node.path, it) }) },
              node.isEnabled || countdownSkipPaths.any {
                node.path == it || AdDecisionPolicy.isDescendantOf(node.path, it)
              }, node.node.isClickable, node.isEditable, node.isPassword,
              node.isFocused, node.isScrollable,
            )
          },
          signature = ("${root.packageName}:${root.windowId}:$rootBounds|" + nodes.asSequence()
            .filter { it.isVisible }
            .joinToString("|") { node ->
              "${node.path}:${node.compactLabel}:${node.resourceId}:${node.className}:" +
                "${node.isEnabled},${node.node.isClickable},${node.isEditable},${node.isPassword},${node.isFocused}:" +
                "${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}"
            })
            .hashCode()
            .toString(16),
        )
      }
    }
  }

  private data class ScreenNode(
    val node: AccessibilityNodeInfo,
    val path: String,
    val label: String,
    val compactLabel: String,
    val controlLabels: List<String>,
    val resourceId: String,
    val className: String,
    val ancestorLabels: List<String>,
    val ancestorRegions: List<AncestorRegion>,
    val bounds: Rect,
    val isVisible: Boolean,
    val isEnabled: Boolean,
    val isEditable: Boolean,
    val isPassword: Boolean,
    val isFocused: Boolean,
    val isScrollable: Boolean,
    val depth: Int,
  )

  private data class AncestorRegion(
    val path: String,
    val label: String,
    val compactLabel: String,
    val resourceId: String,
    val className: String,
    val bounds: Rect,
    val isScrollable: Boolean,
  )

  private data class FeedAdEvidence(
    val explicitAdMarker: Boolean,
    val downloadDisclosure: Boolean,
    val hasCallToAction: Boolean,
    val fingerprint: String,
  )

  private data class OcrLine(
    val text: String,
    val compactText: String,
    val screenBounds: Rect,
  )

  private data class OcrVisualButton(val label: OcrLine, val bounds: Rect)

  private data class OcrFloatingCloseCandidate(
    val closeBounds: Rect,
    val creativeBounds: Rect,
    val semanticStamp: Int,
    val structurePath: String? = null,
  )

  private data class UnifiedAdScope(
    val path: String,
    val bounds: Rect,
    val evidence: AdControlEvidenceRules.Evidence,
    val overlay: Boolean,
    val stamp: Int,
    val screenshotRuleKey: String? = null,
  )

  private data class StartupOcrRetry(
    val windowId: Int,
    val kind: AdSemanticRules.ControlKind,
    val bounds: Rect,
    val initialCountdownMs: Long?,
    val attemptedAt: Long,
  )

  private data class PendingVisualAction(
    val packageName: String,
    val windowId: Int,
    val rootBounds: Rect,
    val displayBounds: Rect,
    val button: Rect,
    val scope: Rect,
    val signature: String,
    val at: Long,
    val ruleId: String = VISUAL_CONTROL_RULE,
    val structurePath: String? = null,
    val startupAttemptKey: String? = null,
    val startupCountdownMs: Long? = null,
    val startupControlKind: AdSemanticRules.ControlKind? = null,
    val screenshotRuleKey: String? = null,
  )

  private data class OcrNodeIdentity(
    val sourceIdentity: Int,
    val resourceId: String,
    val className: String,
    val bounds: AdGeometryRules.Box,
    val labels: List<String>,
    val enabled: Boolean,
    val clickable: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val focused: Boolean,
    val scrollable: Boolean,
  )

  private data class OcrFrame(
    val packageName: String,
    val capturedAt: Long,
    val windowId: Int,
    val rootBounds: Rect,
    val displayBounds: Rect,
    val nodeStates: Map<String, OcrNodeIdentity>,
    val lines: List<OcrLine>,
    val elements: List<OcrLine>,
    val visualCloseGlyphs: List<OcrLine>,
    val capturedUptime: Long,
    val visualButtons: List<OcrVisualButton> = emptyList(),
    val rasterCreative: Boolean = false,
  ) {
    // A top-right ad badge and countdown can share one OCR line. Preserve the
    // separate word boxes so the badge is not lost as "广告跳过3".
    val compositionText: List<AdCreativeRules.Text> by lazy {
      (elements + lines).distinctBy { it.compactText to it.screenBounds }
        .map { AdCreativeRules.Text(it.text, AdGeometryRules.Box(
          it.screenBounds.left, it.screenBounds.top, it.screenBounds.right, it.screenBounds.bottom,
        )) }
    }
    val skipText: List<OcrLine> by lazy {
      (elements + lines).filter { isSkipOcrLabel(it.compactText) }
    }
    val closeGlyphText: List<OcrLine> by lazy {
      (elements + lines + visualCloseGlyphs).filter { AdSemanticRules.isCloseGlyph(it.compactText) }
        .distinctBy { it.compactText to it.screenBounds }
    }
    val controlText: List<OcrLine> by lazy { ocrControlText(lines, elements) +
      visualCloseGlyphs.filter { glyph -> lines.none {
        Rect.intersects(it.screenBounds, glyph.screenBounds) && AdSemanticRules.isBlockedControlLabel(it.text)
      } }
    }
  }

  private enum class DetectionCategory {
    SPLASH_VIDEO,
    POPUP,
    FEED,
  }

  private data class AdContext(
    val strongSignals: Int,
    val mediumSignals: Int,
    val commercialSignals: Int,
    val popupSignals: Int,
    val largeOverlaySignals: Int,
  ) {
    val hasStrongAdSignal: Boolean get() = strongSignals > 0
    val hasCommercialAdSignal: Boolean get() =
      commercialSignals >= 2 || (commercialSignals > 0 && popupSignals > 0)
    val hasAdSignal: Boolean get() =
      hasStrongAdSignal || mediumSignals >= 2 || hasCommercialAdSignal
    val hasFullScreenAdEvidence: Boolean
      get() {
        // Some ad SDKs expose the marketing copy but omit the literal "广告"
        // node. Four independent commercial markers are a safe fallback only
        // when the same screen also has a medium ad action and a large overlay.
        val hasAdTextCluster =
          (strongSignals > 0 && commercialSignals >= 2) || commercialSignals >= 4
        return hasAdTextCluster && mediumSignals > 0 && largeOverlaySignals > 0
      }
    companion object {
      fun from(nodes: List<ScreenNode>, rootBounds: Rect): AdContext {
        var strong = 0
        var medium = 0
        var commercial = 0
        var popup = 0
        var largeOverlay = 0
        val rootArea = rootBounds.width().toLong().coerceAtLeast(1L) *
          rootBounds.height().toLong().coerceAtLeast(1L)
        nodes.forEach { node ->
          if (!node.isVisible) return@forEach
          if (hasStrongAdSignal(node.label, node.resourceId)) strong++
          medium += countMatchingMarkers(node.compactLabel, MEDIUM_AD_MARKERS)
          commercial += countMatchingMarkers(node.compactLabel, COMMERCIAL_AD_MARKERS)
          if (hasPopupSignal(node.compactLabel, node.resourceId, node.className)) popup++
          val nodeArea = node.bounds.width().toLong().coerceAtLeast(0L) *
            node.bounds.height().toLong().coerceAtLeast(0L)
          if (node.depth > 0 &&
            nodeArea >= rootArea * LARGE_OVERLAY_MIN_AREA_RATIO &&
            node.bounds.width() >= rootBounds.width() * LARGE_OVERLAY_MIN_WIDTH_RATIO &&
            node.bounds.height() >= rootBounds.height() * LARGE_OVERLAY_MIN_HEIGHT_RATIO &&
            isOverlayLayer(node)
          ) {
            largeOverlay++
          }
        }
        return AdContext(
          strongSignals = strong.coerceAtMost(3),
          mediumSignals = medium.coerceAtMost(8),
          commercialSignals = commercial.coerceAtMost(8),
          popupSignals = popup.coerceAtMost(4),
          largeOverlaySignals = largeOverlay.coerceAtMost(4),
        )
      }
    }
  }

  private data class DetectionAction(
    val target: AccessibilityNodeInfo,
    val targetBounds: Rect,
    val score: Int,
    val minimumScore: Int,
    val actionPriority: Int,
    val ruleId: String,
    val label: String,
    val successText: String,
    val category: DetectionCategory,
    val evidenceFingerprint: String = "",
    val screenSignature: String = "",
    val targetWindowId: Int = target.windowId,
    val targetResourceId: String = target.viewIdResourceName.orEmpty(),
    val targetClassName: String = target.className?.toString().orEmpty(),
    val targetLabels: List<String> = readNodeLabels(target).map {
      AdSemanticRules.ocrEvidenceLabel(it, category == DetectionCategory.SPLASH_VIDEO)
    },
    val allowVerifiedTouchFallback: Boolean = false,
    val touchEvidenceScope: String = "0",
    val foregroundOverlay: Boolean = false,
    val startupSessionAt: Long? = null,
    val startupTouchDeadlineAt: Long = 0L,
    val screenshotRuleKey: String? = null,
  ) {
    // Changing countdowns, creative text or classifier rules must not reset a control's budget.
    fun targetFingerprint(packageName: String): String = buildString {
      append(packageName)
      append('|')
      append(targetWindowId)
      append('|')
      append(targetResourceId)
      append('|')
      append(targetClassName)
      append('|')
      append(targetBounds.left)
      append(',')
      append(targetBounds.top)
      append(',')
      append(targetBounds.right)
      append(',')
      append(targetBounds.bottom)
    }
  }

  companion object {
    @Volatile internal var learningService: ClearScreenAccessibilityService? = null
      private set
    @Volatile
    var running: Boolean = false

    private const val TAG = "ClearScreenA11y"
    private const val UNIFIED_CONTROL_RULE = "builtin.ad.close.unified-evidence"
    private const val FLOATING_STRUCTURE_CONTROL_RULE = "builtin.floating.close.structure"
    private const val STARTUP_CONTROL_RULE = "builtin.startup.close.control"
    private const val STARTUP_OCR_CONTROL_RULE = "builtin.startup.close.ocr-control"
    private const val STARTUP_CONTROL_WINDOW_MS = 12_000L
    private const val STARTUP_SPLASH_WAIT_MS = 16_000L
    private const val LATE_VISUAL_PROBE_WINDOW_MS = 2_200L
    private const val LATE_VISUAL_PROBE_INTERVAL_MS = 5_000L
    private const val STARTUP_NATIVE_TOUCH_LEASE_MS = 2_000L
    private const val STARTUP_OCR_ACTION_MAX_AGE_MS = 1_200L
    private const val STARTUP_COUNTDOWN_RETRY_MIN_DELAY_MS = 750L
    private const val VISUAL_CONTROL_RULE = "builtin.ad.close.visual-confirmed"
    private const val OCR_FLOATING_CLOSE_RULE = "builtin.ad.close.ocr-floating-two-frame"

    /** Preserve word boxes and join only adjacent pieces of the same OCR line. */
    private fun ocrControlText(lines: List<OcrLine>, elements: List<OcrLine>): List<OcrLine> {
      val result = mutableListOf<OcrLine>()
      for (line in lines) {
        if (AdSemanticRules.isBlockedControlLabel(line.text)) continue
        if (AdSemanticRules.controlLabel(listOf(line.text)) != null) {
          result += line
          continue
        }
        val words = elements.filter { line.screenBounds.contains(it.screenBounds) }
          .sortedBy { it.screenBounds.left }.take(40)
        for (start in words.indices) {
          val bounds = Rect(words[start].screenBounds)
          var text = ""
          for (end in start..minOf(start + 2, words.lastIndex)) {
            val word = words[end]
            if (end > start && (word.screenBounds.left - words[end - 1].screenBounds.right >
                maxOf(word.screenBounds.height(), words[end - 1].screenBounds.height()) * 0.8 ||
                kotlin.math.abs(word.screenBounds.centerY() - words[start].screenBounds.centerY()) >
                maxOf(word.screenBounds.height(), words[start].screenBounds.height()) * 0.5)
            ) break
            text += word.text
            bounds.union(word.screenBounds)
            if (AdSemanticRules.controlLabel(listOf(text)) != null) {
              result += OcrLine(text, normalizeLabel(text), Rect(bounds))
            }
          }
        }
      }
      return result.distinctBy { it.compactText to it.screenBounds }.take(120)
    }
    private const val MOBILE_TRAFFIC_CARD_PACKAGE = "com.greenpoint.android.mc10086.activity"
    private const val SPLASH_OCR_SEMANTIC_SKIP_RULE = "builtin.skip.splash.semantic-ocr"
    private const val SPLASH_OCR_COUNTDOWN_RETRY_DELAY_MS = 500L
    private const val SPLASH_OCR_STALE_RETRY_DELAY_MS = 120L
    private const val OCR_SKIP_GESTURE_DURATION_MS = 90L
    private const val ACTION_COOLDOWN_MS = 480L
    private const val ACTION_VERIFY_DELAY_MS = 650L
    private const val INITIAL_FOREGROUND_SCAN_DELAY_MS = 600L
    private const val OCR_EXECUTOR_KEEP_ALIVE_SECONDS = 30L
    private const val MAX_CLICKABLE_ANCESTORS = 6
    private const val MAX_NODES_PER_SNAPSHOT = 1_200
    private const val MAX_TREE_DEPTH = 32
    private const val MAX_ANCESTOR_LABELS = 8
    private const val MAX_ANCESTOR_REGIONS = 12
    private const val MAX_LOG_LABEL_LENGTH = 80
    private const val OCR_MIN_INTERVAL_MS = 1_200L
    private const val STARTUP_OCR_MIN_INTERVAL_MS = 350L
    private const val STARTUP_OCR_MAX_LONG_EDGE = 1_600
    private const val OCR_SIGNATURE_RETRY_DELAY_MS = 200L
    private const val OCR_FRAME_MAX_AGE_MS = 2_500L
    private const val MOTION_SPLASH_OCR_MAX_ACTION_AGE_MS = 1_200L
    private const val MOBILE_OCR_MAX_LONG_EDGE = 1_800
    // Mobile splash recognition can take about 2.2 seconds on-device. Keep this
    // path within the global OCR frame limit while avoiding rejection of every
    // otherwise valid frame on slower devices.
    private const val MOBILE_OCR_MAX_ACTION_AGE_MS = 2_500L
    private const val MAX_OCR_TEXT_ELEMENTS = 900
    private const val POST_ACTION_RESCAN_DELAY_MS = 850L
    private const val MAX_ACTION_FOLLOW_UPS = 2
    private const val MEDIA_WATCH_MAX_MS = 45_000L
    private const val MEDIA_WATCH_INTERVAL_MS = 900L
    private const val MEDIA_WATCH_OCR_INTERVAL_MS = 2_400L
    private const val MAX_FEED_CLOSE_TARGET_AREA_RATIO = 0.05
    private const val CAIYUN_POSTER_CLOSE_RULE = "builtin.popup.close.centered-poster"
    private fun Rect.toBox(): AdGeometryRules.Box = AdGeometryRules.Box(left, top, right, bottom)

    private fun isKnownCenteredPosterGeometry(
      posterBounds: Rect,
      closeBounds: Rect,
      rootBounds: Rect,
    ): Boolean {
      if (!hasUsableBounds(posterBounds) || !hasUsableBounds(closeBounds)) return false
      val rootWidth = rootBounds.width().coerceAtLeast(1)
      val rootHeight = rootBounds.height().coerceAtLeast(1)
      val rootArea = rootWidth.toLong() * rootHeight.toLong()
      val posterArea = posterBounds.width().toLong() * posterBounds.height().toLong()
      val posterAreaRatio = posterArea.toDouble() / rootArea
      val posterCenterXRatio = (posterBounds.centerX() - rootBounds.left).toFloat() / rootWidth
      val verticalGapRatio = (closeBounds.top - posterBounds.bottom).toFloat() / rootHeight
      val maxCenterDelta = (rootWidth * CENTERED_POSTER_MAX_CENTER_DELTA_RATIO).toInt()

      val closeCenterXRatio = (closeBounds.centerX() - rootBounds.left).toFloat() / rootWidth
      val closeCenterYRatio = (closeBounds.centerY() - rootBounds.top).toFloat() / rootHeight
      val closeArea = closeBounds.width().toLong() * closeBounds.height()
      return closeBounds.width() <= rootWidth * CENTERED_POSTER_CLOSE_MAX_WIDTH_RATIO &&
        closeBounds.height() <= rootHeight * CENTERED_POSTER_CLOSE_MAX_HEIGHT_RATIO &&
        closeArea.toDouble() / rootArea <= CENTERED_POSTER_CLOSE_MAX_AREA_RATIO &&
        closeCenterXRatio in CENTERED_POSTER_CLOSE_CENTER_X_MIN..CENTERED_POSTER_CLOSE_CENTER_X_MAX &&
        closeCenterYRatio in CENTERED_POSTER_CLOSE_CENTER_Y_MIN..CENTERED_POSTER_CLOSE_CENTER_Y_MAX &&
        posterBounds.width() >= rootWidth * CENTERED_POSTER_MIN_IMAGE_WIDTH_RATIO &&
        posterBounds.height() >= rootHeight * CENTERED_POSTER_MIN_IMAGE_HEIGHT_RATIO &&
        posterAreaRatio in CENTERED_POSTER_MIN_IMAGE_AREA_RATIO..CENTERED_POSTER_MAX_IMAGE_AREA_RATIO &&
        posterCenterXRatio in CENTERED_POSTER_IMAGE_CENTER_X_MIN..CENTERED_POSTER_IMAGE_CENTER_X_MAX &&
        kotlin.math.abs(posterBounds.centerX() - closeBounds.centerX()) <= maxCenterDelta &&
        verticalGapRatio in CENTERED_POSTER_CLOSE_GAP_MIN..CENTERED_POSTER_CLOSE_GAP_MAX
    }

    private const val KNOWN_CENTERED_POSTER_IMAGE_ID = "com.nowcasting.activity:id/entrance_image"
    private const val KNOWN_CENTERED_POSTER_CLOSE_ID = "com.nowcasting.activity:id/close"
    private const val CENTERED_POSTER_CLOSE_MAX_WIDTH_RATIO = 0.12f
    private const val CENTERED_POSTER_CLOSE_MAX_HEIGHT_RATIO = 0.10f
    private const val CENTERED_POSTER_CLOSE_MAX_AREA_RATIO = 0.015
    private const val CENTERED_POSTER_CLOSE_CENTER_X_MIN = 0.44f
    private const val CENTERED_POSTER_CLOSE_CENTER_X_MAX = 0.56f
    private const val CENTERED_POSTER_CLOSE_CENTER_Y_MIN = 0.62f
    private const val CENTERED_POSTER_CLOSE_CENTER_Y_MAX = 0.88f
    private const val CENTERED_POSTER_MIN_IMAGE_WIDTH_RATIO = 0.70f
    private const val CENTERED_POSTER_MIN_IMAGE_HEIGHT_RATIO = 0.30f
    private const val CENTERED_POSTER_MIN_IMAGE_AREA_RATIO = 0.24
    private const val CENTERED_POSTER_MAX_IMAGE_AREA_RATIO = 0.65
    private const val CENTERED_POSTER_IMAGE_CENTER_X_MIN = 0.42f
    private const val CENTERED_POSTER_IMAGE_CENTER_X_MAX = 0.58f
    private const val CENTERED_POSTER_MAX_CENTER_DELTA_RATIO = 0.05f
    private const val CENTERED_POSTER_CLOSE_GAP_MIN = -0.02f
    private const val CENTERED_POSTER_CLOSE_GAP_MAX = 0.09f
    private const val MIN_CENTERED_POSTER_OCR_LINES = 3
    private const val KNOWN_CAIYUN_INTERSTITIAL_PACKAGE = "com.nowcasting.activity"
    private const val KNOWN_CAIYUN_INTERSTITIAL_CONTAINER_ID = "com.nowcasting.activity:id/cll_interstitial_ad_gray"
    private const val KNOWN_CAIYUN_INTERSTITIAL_AD_VIEW_ID = "com.nowcasting.activity:id/cll_gdt_ad_view"
    private const val CAIYUN_YD_OVERLAY_ID = "com.nowcasting.activity:id/yd_saas_interstitial_close_layout"
    private const val CAIYUN_YD_AD_VIEW_ID = "com.nowcasting.activity:id/yd_saas_interstitial_ad_container"
    private const val CAIYUN_YD_CLOSE_ID = "com.nowcasting.activity:id/iv_close"
    private val AD_SDK_ACTIVITY_CLASSES = setOf(
      "com.bytedance.sdk.openadsdk.activity.ttappopenadactivity",
      "com.bytedance.sdk.openadsdk.activity.ttinterstitialactivity",
      "com.bytedance.sdk.openadsdk.activity.ttinterstitialexpressactivity",
      "com.bytedance.sdk.openadsdk.activity.ttfullscreenvideoactivity",
      "com.bytedance.sdk.openadsdk.activity.ttfullscreenexpressvideoactivity",
      "com.google.android.gms.ads.adactivity",
      "com.qq.e.ads.portraitadactivity",
      "com.qq.e.ads.landscapeadactivity",
      "com.kwad.sdk.api.proxy.app.adactivity",
    )
    private val AD_SDK_VIEW_CLASSES = setOf(
      "com.google.android.gms.ads.adview",
      "com.google.android.gms.ads.nativead.nativeadview",
    )
    private val PANGLE_SPLASH_CONTAINER_IDS = setOf("tt_splash_ad_view", "tt_splash_view", "tt_splash_root", "tt_splash_container")
    private const val CAIYUN_INTERSTITIAL_CLOSE_MAX_WIDTH_RATIO = 0.14f
    private const val CAIYUN_INTERSTITIAL_CLOSE_MAX_HEIGHT_RATIO = 0.12f
    private const val CAIYUN_INTERSTITIAL_CLOSE_MAX_AREA_RATIO = 0.02
    private const val CAIYUN_INTERSTITIAL_CLOSE_CENTER_X_MIN = 0.42f
    private const val CAIYUN_INTERSTITIAL_CLOSE_CENTER_X_MAX = 0.58f
    private const val CAIYUN_INTERSTITIAL_CLOSE_CENTER_Y_MIN = 0.90f
    private const val CAIYUN_INTERSTITIAL_CLOSE_CENTER_Y_MAX = 1.03f
    private const val CAIYUN_INTERSTITIAL_CLOSE_MAX_BOTTOM_GAP_RATIO = 0.04f
    private const val MAX_FEED_CLOSE_TARGET_WIDTH_RATIO = 0.28f
    private const val MAX_FEED_CLOSE_TARGET_HEIGHT_RATIO = 0.24f
    private const val MAX_SKIP_TARGET_WIDTH_RATIO = 0.34f
    private const val MAX_SKIP_TARGET_HEIGHT_RATIO = 0.12f
    private const val MAX_SKIP_TARGET_AREA_RATIO = 0.04
    private const val MIN_FEED_CARD_AREA_RATIO = 0.025
    private const val MAX_FEED_CARD_AREA_RATIO = 0.45
    private const val MIN_FEED_CARD_WIDTH_RATIO = 0.24f
    private const val MIN_FEED_CARD_HEIGHT_RATIO = 0.08f
    private const val MIN_FEED_COMMERCIAL_SIGNALS = 3
    private const val MIN_OCR_OVERLAY_LINES = 4
    private const val MIN_OCR_OVERLAY_COMMERCIAL_SIGNALS = 3
    private const val MIN_OCR_POPUP_REGION_AREA_RATIO = 0.025
    private const val MIN_OCR_POPUP_REGION_WIDTH_RATIO = 0.30f
    private const val MIN_OCR_POPUP_REGION_HEIGHT_RATIO = 0.08f
    private const val OCR_POPUP_CLOSE_RIGHT_RATIO = 0.62f
    private const val OCR_POPUP_CLOSE_TOP_RATIO = 0.42f
    private const val OCR_POPUP_CLOSE_SIDE_RATIO = 0.12f
    private const val OCR_POPUP_SCREEN_SIDE_RATIO = 0.18f
    private const val OCR_POPUP_CLOSE_SIDE_Y_MIN = 0.08f
    private const val OCR_POPUP_CLOSE_SIDE_Y_MAX = 0.92f
    private const val MIN_SPLASH_CREATIVE_WIDTH_RATIO = 0.60f
    private const val MIN_SPLASH_CREATIVE_HEIGHT_RATIO = 0.45f
    private const val MIN_SPLASH_CREATIVE_AREA_RATIO = 0.35
    private const val MAX_FEED_FINGERPRINT_LINES = 8
    private const val FEED_CLOSE_RIGHT_EDGE_RATIO = 0.64f
    private const val FEED_CLOSE_TOP_EDGE_RATIO = 0.40f
    private const val FEED_CLOSE_SIDE_EDGE_RATIO = 0.20f
    private const val MAX_OCR_CLOSE_GLYPH_WIDTH_RATIO = 0.08f
    private const val MAX_OCR_CLOSE_GLYPH_HEIGHT_RATIO = 0.06f
    private const val MIN_OCR_CLOSE_GLYPH_ASPECT_RATIO = 0.40f
    private const val MAX_OCR_CLOSE_GLYPH_ASPECT_RATIO = 2.50f
    private const val LARGE_OVERLAY_MIN_AREA_RATIO = 0.24
    private const val MAX_AD_CONTEXT_REGION_RATIO = 0.78
    private const val LARGE_OVERLAY_MIN_WIDTH_RATIO = 0.58f
    private const val LARGE_OVERLAY_MIN_HEIGHT_RATIO = 0.32f
    private val STRONG_AD_MARKERS = listOf(
      "广告",
      "广告位",
      "开屏",
      "推广",
      "赞助",
      "sponsored",
      "advertisement",
      "interstitial",
      "splashad",
    )
    // Negated phrases contain the literal marker but mean the opposite. Treating
    // them as ad evidence made an ordinary profile page ("免广告·铃声·全景声" plus
    // VIP/会员 entries) look like a full-screen ad and let nearby icons be clicked.
    // "关闭广告"/"跳过广告" are deliberately NOT listed here: they are the control's
    // own label and are a legitimate ad signal (for example a popup whose only
    // textual marker is its "关闭广告" button).
    private val NEGATED_AD_MARKERS = listOf(
      "免广告",
      "无广告",
      "去广告",
      "屏蔽广告",
      "拦截广告",
      "noads",
      "noad",
      "adfree",
    )
    // Real overlay layers are popup/ad containers, not the page's own content
    // scroller. Counting a RecyclerView as a "整页遮罩" was enough to satisfy the
    // full-screen ad rule on ordinary pages.
    private val SCROLL_CONTAINER_CLASSES = listOf(
      "recyclerview",
      "listview",
      "scrollview",
      "viewpager",
    )
    private val VIDEO_AD_CONTEXT_MARKERS = listOf(
      "互动广告",
      "视频广告",
      "广告视频",
      "贴片广告",
      "片头广告",
      "片中广告",
      "暂停广告",
      "广告剩余",
      "广告倒计时",
      "wifi预加载",
      "videoad",
      "prerollad",
      "midrollad",
    )
    private val VIDEO_AD_RESOURCE_MARKERS = listOf(
      "video_ad", "ad_video", "preroll", "pre_roll", "midroll", "mid_roll",
      "ad_player", "player_ad", "adplayer",
    )
    private val PLAYER_RESOURCE_MARKERS = listOf(
      "player_view", "playerview", "video_view", "videoview", "exo_content_frame",
      "ijkvideoview", "player_surface", "video_surface",
    )
    private val SCREEN_OVERLAY_HINTS = listOf(
      "翻转手机",
      "跳转详情页",
      "跳转第三方应用",
      "跳转第三方app",
      "关闭后继续",
      "广告倒计时",
    )
    private val TOP_CENTER_THIRD_PARTY_HINTS = listOf(
      "跳转第三方页面",
      "跳转第三方应用",
      "跳转第三方app",
    )
    private val TOP_CENTER_INTERSTITIAL_REWARD_MARKERS = listOf(
      "领金币",
      "金币",
      "有惊喜",
      "惊喜",
    )
    private val TOP_CENTER_INTERSTITIAL_ACTION_MARKERS = listOf(
      "领金币",
      "扭一扭",
      "立即下载",
      "立即打开",
    )
    private val PROMOTIONAL_CTA_MARKERS = listOf(
      "点此领取",
      "点击到落地页",
      "点击卡片跳转",
      "戳我下载",
      "点击立即下载",
      "抢先下载",
      "安全下载",
      "立即办理",
      "立即打开",
      "立即下载",
      "点击跳转",
      "免费领取",
      "立即领取",
      "领券",
      "去使用",
      "立即使用",
      "点击使用",
      "去看看",
      "查看详情",
      "立即购买",
      "马上抢",
      "立即抢购",
      "立即体验",
      "立即前往",
      "开通会员",
      "详情请见",
      "了解详情",
      "了解更多",
    )
    private val OCR_PROMOTIONAL_OFFER_MARKERS = listOf(
      "免单",
      "超1分钟",
      "优惠券",
      "福利",
      "惊喜",
      "限时",
      "补贴",
      "立减",
      "满减",
      "抽奖",
      "红包",
      "礼包",
      "券",
    )
    private val SPLASH_OFFER_MARKERS = listOf(
      "国家补贴",
      "国补",
      "补贴",
      "低至",
      "折起",
      "优惠",
      "限时",
      "焕新",
      "换新",
      "叠券",
      "超级88",
      "热卖中",
      "礼包",
      "福利",
      "活动",
      "直降",
    )
    private val SPLASH_ACTION_MARKERS = listOf(
      "扭动手机开启详情",
      "互动跳转详情页或第三方应用",
      "领国家补贴",
      "立即领取",
      "点击跳转",
      "详情请见",
      "活动与规则",
      "活动规则",
      "查看详情",
      "去使用",
      "点击立即下载",
      "戳我下载",
      "立即购买",
      "立即打开",
    )
    private val MEDIUM_AD_MARKERS = listOf(
      "立即打开",
      "立即下载",
      "点击跳转",
      "详情页面",
      "免费领取",
      "立即办理",
      "办理",
      "福利",
      "优惠",
      "促销",
      "特惠",
      "红包",
      "svip",
    )
    private val COMMERCIAL_AD_MARKERS = listOf(
      "vip",
      "会员",
      "年卡",
      "权益",
      "特权",
      "商城",
      "折扣",
      "促销",
      "特惠",
      "优惠",
      "优惠券",
      "礼包",
      "福利",
      "惊喜",
      "限时",
      "补贴",
      "立减",
      "满减",
      "抽奖",
      "红包",
      "券",
      "开通",
      "充值",
      "流量",
      "云盘",
      "套餐",
      "5g",
      "gb",
      "tb",
      "立即购买",
      "购买",
    )
    private val POPUP_MARKERS = listOf(
      "落地页",
      "第三方app",
      "第三方应用",
      "弹窗",
      "dialog",
      "popup",
      "modal",
      "interstitial",
    )
    private val SKIP_RESOURCE_MARKERS = listOf(
      "skip",
      "jump",
      "countdown",
      "ad_skip",
      "skip_ad",
      "skipad",
    )
    private val AD_CLOSE_RESOURCE_MARKERS = listOf(
      "ad_close",
      "close_ad",
      "closebtn_ad",
      "adclose",
      "interstitial_close",
      "interstitialclose",
      "splash_close",
    )
    private val GENERIC_CLOSE_RESOURCE_MARKERS = listOf(
      "close",
      "dismiss",
      "guanbi",
    )

    fun isEnabled(context: Context): Boolean {
      val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
      ) ?: return false
      val component = ComponentName(context, ClearScreenAccessibilityService::class.java)
      val fullName = component.flattenToString()
      val shortName = component.flattenToShortString()
      return enabled.split(':').any { rawName ->
        val name = rawName.trim()
        if (name.equals(fullName, ignoreCase = true) ||
          name.equals(shortName, ignoreCase = true)
        ) {
          true
        } else {
          // vivo may persist the short form. Let Android expand it before
          // comparing so the app and system agree on the same service.
          ComponentName.unflattenFromString(name)?.let { savedComponent ->
            savedComponent.packageName.equals(component.packageName, ignoreCase = true) &&
              savedComponent.className.equals(component.className, ignoreCase = true)
          } == true
        }
      }
    }

    private fun readNodeLabels(node: AccessibilityNodeInfo): List<String> =
      listOfNotNull(
        node.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() },
      ).distinct()

    private fun readNodeLabel(node: AccessibilityNodeInfo): String = readNodeLabels(node).joinToString(" ")

    private fun normalizeLabel(value: String): String = AdSemanticRules.normalize(value)

    private fun isStrongSkipLabel(compact: String): Boolean =
      AdSemanticRules.isExplicitSkip(compact)

    private fun isCountdownSkipLabel(compact: String): Boolean =
      AdSemanticRules.isCountdownSkip(compact) && !AdSemanticRules.isBlockedSkipLabel(compact)

    private fun hasSkipResourceId(resourceId: String): Boolean =
      SKIP_RESOURCE_MARKERS.any(resourceId::contains)

    private fun hasAdCloseResourceId(resourceId: String): Boolean =
      AD_CLOSE_RESOURCE_MARKERS.any(resourceId::contains)

    private fun isPopupCloseLabel(compact: String): Boolean =
      AdSemanticRules.isClose(compact)

    private fun isAdSpecificCloseLabel(compact: String): Boolean =
      AdSemanticRules.isExplicitAdClose(compact)

    private fun isGenericPopupCloseLabel(compact: String): Boolean =
      compact == "关闭" || compact == "關閉" ||
        compact == "close" ||
        compact == "dismiss" ||
        AdSemanticRules.isCloseGlyph(compact)

    private fun hasStrongAdSignal(label: String): Boolean =
      hasStrongAdSignal(label, "")

    private fun hasStrongAdSignal(label: String, resourceId: String): Boolean {
      val compact = scrubNegatedAdMarkers(normalizeLabel(label))
      return AdControlEvidenceRules.isExplicitAdBadge(compact) || STRONG_AD_MARKERS.any(compact::contains) ||
        hasAdResourceId(resourceId)
    }

    private fun hasAdResourceId(resourceId: String): Boolean {
      if (resourceId.isBlank()) return false
      val tokens = resourceId.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+"))
      return tokens.any { token ->
        token in setOf("ad", "ads", "adview", "adbanner", "adslot", "advertisement", "interstitial", "splashad", "splash")
      }
    }

    private fun scrubNegatedAdMarkers(compactLabel: String): String =
      NEGATED_AD_MARKERS.fold(compactLabel) { text, marker -> text.replace(marker, "") }

    private fun isOverlayLayer(node: ScreenNode): Boolean =
      !node.isScrollable && isOverlayLayer(node.compactLabel, node.resourceId, node.className)

    private fun isOverlayLayer(region: AncestorRegion): Boolean =
      !isScrollingRegion(region) && isOverlayLayer(region.compactLabel, region.resourceId, region.className)

    private fun isScrollingRegion(region: AncestorRegion): Boolean =
      region.isScrollable || SCROLL_CONTAINER_CLASSES.any(region.className::contains)

    private fun isOverlayLayer(compactLabel: String, resourceId: String, className: String): Boolean {
      if (SCROLL_CONTAINER_CLASSES.any(className::contains)) return false
      val adResourceId = hasAdResourceId(resourceId) ||
        resourceId.contains("overlay") ||
        resourceId.contains("popup") ||
        resourceId.contains("dialog")
      if (adResourceId) return true
      val overlayClassName = className.contains("popup") ||
        className.contains("dialog") ||
        className.contains("overlay") ||
        className.contains("float") ||
        className.contains("interstitial") ||
        className.contains("splash")
      return overlayClassName ||
        hasPopupSignal(compactLabel, resourceId, className)
    }

    private fun isLargeOverlayBounds(bounds: Rect, rootBounds: Rect): Boolean {
      val rootArea = rootBounds.width().toLong().coerceAtLeast(1L) *
        rootBounds.height().toLong().coerceAtLeast(1L)
      val area = bounds.width().toLong().coerceAtLeast(0L) *
        bounds.height().toLong().coerceAtLeast(0L)
      return hasUsableBounds(bounds) &&
        area >= rootArea * LARGE_OVERLAY_MIN_AREA_RATIO &&
        bounds.width() >= rootBounds.width() * LARGE_OVERLAY_MIN_WIDTH_RATIO &&
        bounds.height() >= rootBounds.height() * LARGE_OVERLAY_MIN_HEIGHT_RATIO
    }

    private fun hasVideoAdSignal(label: String): Boolean {
      val compact = normalizeLabel(label)
      return VIDEO_AD_CONTEXT_MARKERS.any(compact::contains) ||
        (compact.contains("preload") && STRONG_AD_MARKERS.any(compact::contains))
    }

    private fun isSkipOcrLabel(compact: String): Boolean =
      isStrongSkipLabel(compact) || isCountdownSkipLabel(compact) ||
        compact == "跳过" || compact == "skip"


    private fun isDynamicAdEvent(eventType: Int): Boolean =
      eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
        eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
        eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
        eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED

    private fun hasMediumAdSignal(compactLabel: String): Boolean =
      MEDIUM_AD_MARKERS.any(compactLabel::contains)

    private fun hasCommercialAdSignal(compactLabel: String): Boolean =
      COMMERCIAL_AD_MARKERS.any(compactLabel::contains)

    private fun countMatchingMarkers(compactLabel: String, markers: List<String>): Int =
      markers.count(compactLabel::contains)

    private fun isLikelyUnlabeledEdgeClose(
      node: ScreenNode,
      target: AccessibilityNodeInfo,
      targetResourceId: String,
      nearPopupEdge: Boolean,
      compactControl: Boolean,
      ocrCloseGlyph: Boolean,
    ): Boolean {
      if (!node.controlLabels.all(AdSemanticRules::isNeutralControlLabel) ||
        !nearPopupEdge || !compactControl
      ) return false
      val className = (node.className + " " + target.className?.toString().orEmpty())
        .lowercase(Locale.ROOT)
      val closeResource = hasGenericCloseResourceId(node.resourceId) ||
        hasGenericCloseResourceId(targetResourceId)
      val iconClass = className.contains("imageview") ||
        className.contains("imagebutton") ||
        className.endsWith("button")
      val independentlyExposedGlyph = target == node.node && node.node.isClickable && !node.isScrollable
      return AdDecisionPolicy.allowUnlabeledClose(closeResource, (iconClass || independentlyExposedGlyph) && ocrCloseGlyph)
    }

    private fun hasGenericCloseResourceId(resourceId: String): Boolean =
      GENERIC_CLOSE_RESOURCE_MARKERS.any(resourceId::contains)

    private fun hasPopupSignal(
      compactLabel: String,
      resourceId: String,
      className: String,
    ): Boolean =
      POPUP_MARKERS.any(compactLabel::contains) ||
        POPUP_MARKERS.any(resourceId::contains) ||
        POPUP_MARKERS.any(className::contains)

    private fun hasUsableBounds(bounds: Rect): Boolean =
      bounds.width() > 0 && bounds.height() > 0

    private fun isVisualCreativeNode(node: ScreenNode): Boolean =
      node.className.contains("imageview") || node.className.contains("surfaceview") ||
        node.className.contains("textureview") || node.className.contains("webview")

    private fun isNearTopRight(bounds: Rect, rootBounds: Rect): Boolean {
      val width = rootBounds.width().coerceAtLeast(1)
      val height = rootBounds.height().coerceAtLeast(1)
      return bounds.centerX() >= rootBounds.left + width * 0.55f &&
        bounds.top <= rootBounds.top + height * 0.48f &&
        bounds.right >= rootBounds.left + width * 0.70f
    }

    /**
     * Strict top-edge variant used as the sole positional fallback for weak
     * signals (resource-id only / unlabeled icon). Ad skip and close controls sit
     * on the very top edge, while ordinary page entries can be 40% down and still
     * match the looser [isNearTopRight] geometry.
     */
    private fun isVeryNearTopRight(bounds: Rect, rootBounds: Rect): Boolean {
      val width = rootBounds.width().coerceAtLeast(1)
      val height = rootBounds.height().coerceAtLeast(1)
      return bounds.centerX() >= rootBounds.left + width * 0.60f &&
        bounds.top <= rootBounds.top + height * 0.30f &&
        bounds.right >= rootBounds.left + width * 0.75f
    }

    private fun isNearPopupEdge(bounds: Rect, rootBounds: Rect): Boolean {
      val width = rootBounds.width().coerceAtLeast(1)
      val height = rootBounds.height().coerceAtLeast(1)
      val centerX = bounds.centerX()
      val centerY = bounds.centerY()
      val nearBottomCenter = centerY >= rootBounds.top + height * 0.62f &&
        centerX >= rootBounds.left + width * 0.28f &&
        centerX <= rootBounds.left + width * 0.72f
      val nearSide = (centerX <= rootBounds.left + width * 0.18f ||
        centerX >= rootBounds.left + width * 0.82f) &&
        centerY >= rootBounds.top + height * 0.08f &&
        centerY <= rootBounds.top + height * 0.92f
      return isNearTopRight(bounds, rootBounds) || nearBottomCenter || nearSide
    }

    private fun isCompactControl(bounds: Rect, rootBounds: Rect): Boolean {
      val width = rootBounds.width().coerceAtLeast(1)
      val height = rootBounds.height().coerceAtLeast(1)
      return bounds.width() <= width * 0.36f && bounds.height() <= height * 0.22f
    }

    private fun hasCompactSkipTarget(targetBounds: Rect, labelBounds: Rect, rootBounds: Rect): Boolean {
      if (!targetBounds.contains(labelBounds.centerX(), labelBounds.centerY())) return false
      val rootArea = rootBounds.width().toLong().coerceAtLeast(1L) *
        rootBounds.height().toLong().coerceAtLeast(1L)
      val targetArea = targetBounds.width().toLong() * targetBounds.height().toLong()
      return targetBounds.width() <= rootBounds.width() * MAX_SKIP_TARGET_WIDTH_RATIO &&
        targetBounds.height() <= rootBounds.height() * MAX_SKIP_TARGET_HEIGHT_RATIO &&
        targetArea.toDouble() <= rootArea * MAX_SKIP_TARGET_AREA_RATIO
    }

  }
}
