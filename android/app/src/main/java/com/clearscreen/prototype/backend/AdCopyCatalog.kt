package com.clearscreen.prototype.backend

/** Text signals shared by node and OCR recognition. A signal alone never authorizes a tap. */
internal object AdCopyCatalog {
  val badges = phrases(
    "广告", "推荐广告", "互动广告", "广告推广", "商业广告", "商业推广", "付费推广", "付费广告",
    "赞助内容", "赞助广告", "付费合作", "推广内容", "推广信息", "广告内容",
    "廣告", "推薦廣告", "互動廣告", "廣告推廣", "商業廣告", "商業推廣", "付費推廣", "付費廣告",
    "贊助內容", "贊助廣告", "付費合作", "推廣內容", "推廣資訊", "廣告內容",
    "Ad", "Ads", "Advertisement", "Advertisements", "Sponsored", "Sponsored content",
    "Sponsored post", "Sponsored ad", "Promoted", "Promoted post", "Promoted content",
    "Paid promotion", "Paid partnership", "Paid advertisement", "Paid ad", "Advertorial",
  )

  val genericBadges = phrases("推广", "推廣", "赞助", "贊助")

  val nonBadgeCopy = phrases(
    "免广告", "去广告", "无广告", "广告设置", "广告反馈", "广告偏好", "广告投诉", "广告说明",
    "关闭广告", "跳过广告", "举报广告", "为什么看到", "广告权益", "看广告解锁", "不感兴趣", "不再展示",
    "免廣告", "去廣告", "無廣告", "廣告設定", "廣告設置", "廣告回饋", "廣告偏好", "廣告說明",
    "關閉廣告", "跳過廣告", "檢舉廣告", "為什麼看到", "廣告權益", "看廣告解鎖",
    "ad free", "no ads", "remove ads", "hide ads", "ad settings", "ad preferences",
    "report ad", "why this ad", "close ad", "skip ad",
  )

  val downloadActions = phrases(
    "开始下载", "立即下载", "马上下载", "安全下载", "高速下载", "免费下载", "一键下载",
    "点击下载", "下载安装", "下载并安装", "立即安装", "马上安装", "一键安装", "获取应用",
    "立即获取", "下载应用", "下载游戏", "安装应用", "安装游戏",
    "開始下載", "立即下載", "馬上下載", "安全下載", "高速下載", "免費下載", "一鍵下載",
    "點擊下載", "下載安裝", "下載並安裝", "立即安裝", "馬上安裝", "一鍵安裝", "取得應用程式",
    "下載應用程式", "下載遊戲", "安裝應用程式", "安裝遊戲",
    "Download now", "Start download", "Free download", "Download app", "Download the app",
    "Download and install", "Install now", "Install app", "Install the app", "Get the app",
  )

  val promotionalActions = phrases(
    "立即打开", "马上打开", "查看详情", "了解更多", "立即前往", "前往查看",
    "立即体验", "马上体验", "免费试用", "开始试用", "立即试玩", "点击试玩",
    "立即领取", "限时领取", "一键领取", "领取福利", "领券购买", "领取并使用",
    "立即抢购", "马上抢购", "立即购买", "马上购买", "立即开通", "立即订购",
    "立即開啟", "馬上開啟", "查看詳情", "了解更多", "立即前往", "立即體驗", "免費試用",
    "開始試用", "立即試玩", "立即領取", "立即搶購", "領券購買", "領取並使用", "立即購買",
    "Open now", "Open app", "Learn more", "See details", "View offer", "Shop now", "Buy now",
    "Claim now", "Claim offer", "Get offer", "Play now", "Try now", "Start free trial",
    "Subscribe now", "Sign up now", "Book now",
  )

  val redirectDestinations = phrases(
    "详情页", "详情页面", "第三方应用", "第三方APP", "第三方页面", "第三方平台", "落地页",
    "詳情頁", "詳情頁面", "第三方應用", "第三方應用程式", "第三方頁面", "第三方平台", "落地頁",
    "third-party app", "third-party site", "third-party website", "external app",
    "external website", "landing page", "product detail page", "app store page",
  )

  val redirectActions = phrases(
    "跳转", "前往", "打开", "开启", "点击", "轻触", "滑动", "互动", "摇一摇", "扭动手机",
    "跳轉", "前往", "打開", "開啟", "點擊", "輕觸", "滑動", "互動", "搖一搖", "扭動手機",
    "tap to", "click to", "swipe to", "opens", "will open", "redirect", "takes you to",
  )

  val motionActions = phrases(
    "翻转手机", "扭转手机", "扭动手机", "转动手机", "摇一摇", "扭一扭",
    "翻轉手機", "扭轉手機", "扭動手機", "轉動手機", "搖一搖", "扭一扭",
    "shake your phone", "tilt your phone", "rotate your phone",
  )

  val motionDestinations = phrases("前往淘宝", "前往淘寶", "开启详情", "開啟詳情")

  val offerBenefits = phrases(
    "签到赚现金", "签到领奖", "签到领现金", "签到奖励", "现金奖励", "新人红包", "新人礼包",
    "专享红包", "专属红包", "购物红包",
    "会员红包", "会员专享", "限时福利", "限时优惠", "专享福利", "首单立减", "首月特惠",
    "开通立减", "新人专享", "加赠权益", "优惠券", "低价试用", "免费试用",
    "簽到賺現金", "簽到領獎", "簽到領現金", "簽到獎勵", "現金獎勵", "新人禮包",
    "專享紅包", "專屬紅包", "購物紅包",
    "会员价", "限时秒杀", "专属礼包", "购物返现", "邀请奖励", "优惠券包", "开通送", "领取福利",
    "限时免费", "免费领券", "新人补贴", "满减券", "领现金", "赠送好礼",
    "會員紅包", "會員專享", "限時福利", "限時優惠", "首單立減", "免費試用", "優惠券",
    "會員價", "專屬禮包", "購物返現", "邀請獎勵", "領取福利", "限時免費",
    "cash reward", "cash back", "welcome bonus", "welcome offer", "sign-up bonus",
    "limited-time offer", "exclusive offer", "discount code", "coupon", "free trial",
  )

  val offerActions = phrases(
    "签到", "领取", "抢购", "下单", "开通", "兑换", "抽奖", "购买", "订购", "试用", "领券",
    "簽到", "領取", "搶購", "下單", "開通", "兌換", "抽獎", "購買", "訂購", "試用", "領券",
    "点击礼盒", "点我领取", "邀请好友", "簽到領取", "點擊禮盒", "邀請好友",
    "claim", "redeem", "check in", "buy now", "shop now", "subscribe", "start trial", "try free",
  )

  private val offerPrice = Regex("""(?:\d{1,5}元|\$\d{1,5})""")
  private val priceDisclosures = phrases("优惠后", "原价", "優惠後", "原價", "sale price", "regular price")

  fun hasPromotionCopy(value: String): Boolean {
    val text = AdSemanticRules.normalize(value)
    return offerBenefits.any(text::contains) && (offerActions.any(text::contains) ||
      offerPrice.containsMatchIn(text) && priceDisclosures.any(text::contains))
  }

  private fun phrases(vararg values: String): Set<String> = values.mapTo(linkedSetOf(), AdSemanticRules::normalize)
}
