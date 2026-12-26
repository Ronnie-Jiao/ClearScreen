# 净屏 | ClearScreen

<p align="center">
  <img src="assets/logo.png" alt="净屏 / ClearScreen" width="112" />
</p>

<p align="center"><strong>净化屏幕，畅享生活</strong><br />Clean your screen. Enjoy life.</p>

<p align="center"><a href="#简体中文">简体中文</a> · <a href="#english">English</a></p>

## 简体中文

净屏帮助减少常用应用中的广告干扰，并集中管理应用通知和受支持的系统推荐设置。

### 主要功能

- **自动跳过与关闭广告：** 适用于已启用的应用。进入应用时优先处理首个能通过广告 SDK 或明确容器结构确认的开屏广告，等待同一广告的独立关闭控件可用。使用过程中出现的广告可用简体、繁体和英文的广告标识、跳转及促销文案补充判断，点击仍需确认同一区域和独立关闭控件。通用截图路径需在两帧内核对同一广告和按钮。
- **学习关闭：** 可以手动选择广告关闭控件，也可在「广告 → 截图学习」选择图片及所属应用。净屏在本机提取标题与副标题并尝试自动保存，不完整时可补充；同一应用的广告区域再次匹配两条文案时重新定位可用的关闭控件。
- **小型浮动广告：** 仅在可识别的广告容器内处理明确的关闭控件。
- **应用管理：** 自行选择允许净屏处理的应用，也可随时关闭单个应用或全部自动处理。
- **通知与系统推荐管理：** 查看和管理应用通知、营销通知渠道及受支持的系统推荐设置。点击应用图标或名称可打开对应的系统通知设置；若手机系统不接受直接修改，也可在那里调整。可用项目会因手机品牌和系统版本而异。
- **处理记录：** 查看广告处理结果，并管理已学习的关闭规则。
- **中英文界面：** 设置页可在「中文 / English」之间切换；安装后默认中文。切换会同步应用页面、弹窗、原生学习浮层与通知文案，并记住选择。Android 资源另提供英文版本，系统安装/卸载与应用信息页会随系统语言显示对应语言。

### 平台支持

- **Android：** 支持广告处理、学习关闭、应用管理、通知管理和部分系统推荐设置。
- **iOS Safari：** 支持 Safari 网页扩展；仅在用户启用扩展并授权的网站中工作，不读取其他 App 的屏幕。

### 使用与隐私

Android 自动处理需要用户开启系统无障碍权限，并启用希望净屏处理的应用。部分通知渠道或系统设置需要额外授权，具体以应用内提示为准。广告识别受应用界面和手机系统限制，不能保证覆盖所有广告。

开启自动处理后，净屏使用带常驻通知的前台服务维持后台运行，关闭界面不会主动停止服务；暂停净屏或撤销无障碍授权会停止该前台服务。重新打开时会检查连接，已有系统设置写入授权的设备可尝试恢复仍然开启但已断开的无障碍服务。系统强行停止、厂商清理或用户撤销授权仍可能需要手动处理。

应用规则、学习规则和处理记录保存在本机。净屏不会保存截图或完整 OCR 结果。截图学习只保存提取或修改后的标题和副标题，可在规则页删除。Google ML Kit 可能按其说明处理诊断或使用指标。详情见[公开隐私政策](https://clearscreen.lumaforge.cn/)。

### 获取应用

[下载 Android 版本](https://github.com/Ronnie-Jiao/ClearScreen/releases)

## English

ClearScreen helps reduce ad interruptions in supported apps and brings app notifications and supported system recommendations together in one place.

### Features

- **Skip or close ads:** In enabled apps, ClearScreen prioritizes the first startup ad it can verify through a recognized SDK or a dedicated ad container. It also checks ads that appear later using Simplified Chinese, Traditional Chinese, and English ad labels and promotional wording, alongside the local creative and a separate dismiss control. The shared screenshot path requires two matching frames.
- **Learn to close:** Select an ad's dismiss control manually, or choose a screenshot from the Ads page and select its app. ClearScreen extracts the title and subtitle locally and attempts to save them; incomplete text can be edited. The rule looks for both lines in the same ad region and verifies the available dismiss control.
- **Small floating ads:** ClearScreen handles a distinct close control inside a recognized ad container.
- **Choose apps:** Control which apps ClearScreen can handle, individually or all at once.
- **Manage notifications and recommendations:** Review app notifications, marketing notification channels, and supported system recommendation settings. Tap an app icon or name to open its system notification settings; use that page if the device does not accept a direct change. Availability varies by device and Android version.
- **Review activity:** See processing results and manage learned close rules.
- **Chinese / English UI:** Switch between 中文 and English in Settings; new installs default to Chinese. The choice applies to app screens, dialogs, native learning overlays, and notifications, and is remembered. Android resources also include English strings, so system install/uninstall and app info screens follow the system language.

### Platforms

- **Android:** Ad assistance, learned close rules, app selection, notification management, and selected system recommendation settings.
- **iOS Safari:** A web extension that works only on websites where you enable and authorize it. It does not read screens across apps.

### Use and privacy

On Android, automatic ad assistance requires the accessibility permission and the apps you choose to enable. Some notification channels or system settings may require additional authorization. Ad recognition depends on app interfaces and device support, so it cannot cover every ad.

While automatic assistance is enabled, a foreground service with an ongoing notification keeps it running after the app UI closes. Pausing assistance or revoking accessibility stops that foreground service. On reopening, devices with an existing secure-settings write grant can try reconnecting an accessibility service that remains enabled but disconnected. Force-stop, vendor cleanup, or a revoked grant may still require manual intervention.

App rules, learned rules, and activity records stay on your device. ClearScreen does not save screenshot images or full OCR results. Screenshot learning saves the extracted or edited title and subtitle, and you can delete them with the rule. Google ML Kit may process diagnostic or usage metrics as described by Google. See the [public privacy policy](https://clearscreen.lumaforge.cn/).

### Get ClearScreen

[Download the Android app](https://github.com/Ronnie-Jiao/ClearScreen/releases)
