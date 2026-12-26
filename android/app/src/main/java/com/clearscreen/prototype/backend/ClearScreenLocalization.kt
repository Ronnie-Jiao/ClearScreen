package com.clearscreen.prototype.backend

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * Native-side UI localization. The JS layer keeps canonical Chinese strings as
 * keys; Kotlin surfaces that users see directly (overlays, Toasts, notification
 * channels) pick their text from the saved app language instead.
 */
internal object ClearScreenLocalization {
  fun isEnglish(context: Context): Boolean =
    ClearScreenStore.readAppLanguage(context) == ClearScreenStore.LANGUAGE_EN

  fun t(context: Context, zh: String, en: String): String = if (isEnglish(context)) en else zh

  fun localizedContext(context: Context): Context {
    if (!isEnglish(context)) return context
    val configuration = Configuration(context.resources.configuration)
    configuration.setLocale(Locale.ENGLISH)
    return context.createConfigurationContext(configuration)
  }

  fun pageTitle(context: Context, title: String): String =
    if (isEnglish(context)) PAGE_TITLES[title] ?: title else title

  /** Exact-match dictionary for native strings that surface outside the JS Text wrapper. */
  fun localize(context: Context, zh: String): String =
    if (!isEnglish(context)) zh else NATIVE_TEXT[zh] ?: zh

  private val PAGE_TITLES = mapOf(
    "休眠管理" to "Sleeping apps",
    "开机自启动" to "Auto-start",
    "后台运行" to "Background running",
    "电池优化" to "Battery optimization",
  )

  private val NATIVE_TEXT = mapOf(
    "已打开系统的广告服务页" to "Opened the system ad services page",
    "系统没有开放广告服务页，已打开隐私设置，请进「更多安全设置 → 广告服务」" to
      "The ad services page isn't available. Opened Privacy settings; go to More security settings → Ad services",
    "已打开系统的广告与隐私页" to "Opened the system Ads and privacy page",
    "已打开隐私设置，请点「广告与隐私」" to "Privacy settings opened; tap Ads and privacy",
    "已打开隐私设置，请找「设备标识与广告」" to "Privacy settings opened; find Device identifiers and ads",
    "已打开隐私设置，请找广告或个人化服务开关" to "Privacy settings opened; find the ads or personalization switch",
    "已打开系统隐私设置" to "Opened system privacy settings",
    "已打开浏览器设置，点「主页设置」可关掉「宫格位推送」" to
      "Browser settings opened; tap Homepage settings to turn off Grid promotions",
    "已打开桌面设置，关掉「智能助理」可停用负一屏资讯推荐" to
      "Home screen settings opened; turn off Smart assistant to stop negative-screen news recommendations",
    "已打开负一屏设置，点「推荐卡片」「热门活动」「智能置顶」" to
      "Negative screen settings opened; tap Recommended cards, Popular events, and Smart pinning",
    "已打开内容中心，点「设置」进入个性化推荐" to
      "Content center opened; tap Settings to open personalized recommendations",
    "系统没有开放推荐设置页，已打开设置首页，请搜索「推荐」" to
      "The recommendations page isn't available. Opened Settings; search for Recommendations",
    "系统没有开放推荐设置页，已打开设置首页，请在负一屏或搜索设置里关闭推荐" to
      "The recommendations page isn't available. Opened Settings; turn off recommendations in negative-screen or search settings",
    "已打开应用商店的个人化推荐设置页" to "Opened the app store's personalized recommendations page",
    "已打开应用商店，请进「我的 → 设置」关闭推荐" to
      "App store opened; go to Me → Settings to turn off recommendations",
    "已打开全局搜索设置，点「首页展示模块」，再关掉对应开关" to
      "Global search settings opened; tap Home display modules and turn off the matching switch",
    "已打开桌面设置" to "Home screen settings opened",
    "已打开浏览器设置，点「主页设置」关闭「宫格位推送」" to
      "Browser settings opened; tap Homepage settings to turn off Grid promotions",
    "已打开负一屏设置" to "Negative screen settings opened",
    "已回到桌面，右滑进入负一屏设置" to
      "Returned to home screen; swipe right to open negative-screen settings",
    "没找到应用商店设置，只打开了净屏的应用信息页；请从桌面打开应用商店，再进「我的 → 设置」关闭推荐" to
      "App store settings not found; opened ClearScreen's app info instead. Open the app store from the home screen, then go to Me → Settings to turn off recommendations.",
    "系统没有开放推荐设置页，只打开了净屏的应用信息页；请在全局搜索的「搜索设置」里关闭搜索推荐" to
      "The system didn't expose the recommendations page; opened ClearScreen's app info instead. Turn off search recommendations in Global search → Search settings.",
    "系统没有开放这个设置页，只打开了净屏的应用信息页，请回到系统设置手动查找" to
      "The system didn't expose this settings page; opened ClearScreen's app info instead. Go back to system settings and look manually.",
    "还没开启「开发者选项」：请连点「版本号」7 次开启，再回到净屏继续。" to
      "Developer options isn't on yet: tap Build number 7 times, then return to ClearScreen to continue.",
    "请先到「设置 → 关于手机」连点「版本号」7 次开启开发者选项，再回到净屏继续。" to
      "Go to Settings → About phone, tap Build number 7 times to enable Developer options, then return to ClearScreen to continue.",
    "已打开系统设置，请前往「更多设置 → 开发者选项 → 无线调试」" to
      "System settings opened; go to More settings → Developer options → Wireless debugging",
    "已打开系统设置，请搜索「开发者选项」并进入「无线调试」" to
      "System settings opened; search for Developer options and open Wireless debugging",
    "当前设备不支持此入口" to "This device doesn't support this entry",
    "未找到 vivo 浏览器" to "vivo Browser not found",
    "未找到此品牌的应用商店入口" to "App store entry not found for this brand",
    "未找到可打开的应用商店" to "No launchable app store found",
    "未找到该应用的通知设置页，已打开该应用的信息页；请点「通知」进入通知管理" to
      "App notification settings page not found. Opened app info; tap Notifications to open notification management.",
  )
}