# Kazumi TV · Kotlin

面向 Android TV 的 Kotlin 适配项目，使用原生 Android 视图与 Media3 ExoPlayer，主要通过电视遥控器操作。当前构建限定为 32 位 ARM（`armeabi-v7a`）。

本项目参考 [Predidit/Kazumi](https://github.com/Predidit/Kazumi) 的开源项目与功能设计，属于非官方 TV 适配，与上游 Flutter 应用分开维护。当前版本仍在开发中，弹幕功能暂不可用。

> 目前仅在 **小明 NEW Q5 Pro 投影仪** 上做过实机测试，其他投影仪、电视和电视盒子的兼容性尚未验证。

## 截图

以下截图来自 Pixel 7 Android 模拟器的横屏运行画面。海报和搜索结果来自在线数据，内容会随接口结果变化。截图拍摄于导航调整前，当前顺序为「首页、历史、搜索、时间表、追番、规则、同步」。

### 首页

![Kazumi TV 首页](screenshots/home-tv.png)

### 详情页

![Kazumi TV 详情页](screenshots/detail-tv.png)

详情页展示海报、简介、胶囊标签和观看入口。标签可以进入对应的快速搜索。

### 搜索页

![Kazumi TV 搜索结果](screenshots/search-tv.png)

搜索页保留遥控器输入、系统键盘、扫码输入和搜索记录入口。

### 来源与集数选择

![Kazumi TV 来源与集数选择](screenshots/sources-tv.png)

播放前可以依次选择来源、分类、分季和集数。

### 观看历史

![Kazumi TV 观看历史](screenshots/history-tv.png)

历史页提供继续播放、查看详情和删除记录，继续播放会回到历史记录保存的来源与集数。

### 规则管理

![Kazumi TV 规则管理](screenshots/rules-tv.png)

规则页默认显示已安装规则，并列出可安装或可更新的规则。

### 管理同步

![Kazumi TV 管理同步](screenshots/sync-tv.png)

同步页集中管理 WebDAV、Bangumi 和弹幕相关设置。WebDAV 与 Bangumi 的连接表单支持扫码填写，弹幕服务目前仍不可用。

## 当前功能

- 在线推荐、番剧搜索、详情简介与题材标签
- 按星期和季度浏览番剧时间表
- 从本项目的 GitHub Releases 检查、下载和安装更新
- 规则列表、安装与更新规则
- 按来源、分类和集数选择播放内容
- Media3 ExoPlayer 播放、方向键控制、集数切换
- 观看历史与来源集数续播
- WebDAV 历史同步，以及 Bangumi 追番状态同步
- 搜索、WebDAV 和 Bangumi 表单支持局域网二维码输入

功能依赖网络、规则仓库和第三方服务。不同规则提供的视频格式与站点限制可能影响播放。项目不内置视频内容。

### 时间表

进入时间表默认选中设备日期对应的今天。左右移动到星期按钮，按确定切换，按下进入对应海报，选中海报可打开详情。上方可切换季度、回到今天或刷新。其他季度在季表不可用时按首播日期推算星期，可能与后续实际放送日不同。

### 应用内升级

进入「同步 → 检查更新」读取 `Vainglory2408/Kazumi-TV` 最近 30 条公开发布记录。默认只检查正式版，可在本页开启「包含预发布版」。选中「下载更新」后可查看进度或取消，校验通过后选择「安装更新」，按系统提示授权并确认安装。旧版没有检查入口，需要先手动安装一次带此功能的版本。

发布新版本时请同步递增 `versionName` 和 `versionCode`，沿用原签名。以 `1.0.4-tv` 为例，Release 标签可用 `v1.0.4-tv`，附件建议命名为 `Kazumi-TV-v1.0.4-armeabi-v7a.apk`。预发布版也使用相同的标签格式，并在 GitHub 标记为预发布。客户端按三段数字比较版本，校验下载大小、GitHub 提供的 SHA-256（如有）、包名、版本和签名。不同签名的调试包和正式包无法互相覆盖。

## 安装与兼容性

- Android 6.0（API 23）及以上
- 目标 SDK 36
- 仅打包 `armeabi-v7a`，面向 32 位 ARM Android TV 设备
- 应用 ID：`tv.kazumi.nativeapp`

Flutter 版的本地数据、登录信息和规则不会自动迁移。使用在线规则和播放源前，请确认你有权访问相关服务与内容。

## 本地构建

需要 JDK 17、Android SDK 36 和可用的 Gradle 依赖。Windows 下在项目根目录运行：

```powershell
.\gradlew.bat :app:assembleDebug
```

调试 APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。当前配置使用 Android Gradle Plugin 9.3.1、Gradle 9.5.0 和 Kotlin 2.4.20。

## 许可与来源

上游 [Kazumi](https://github.com/Predidit/Kazumi) 仓库标注 GPL-3.0。本项目按 GPL-3.0 发布，许可文本见 [LICENSE](LICENSE)。这是一个修改中的非官方适配项目，修改说明日期为 2026-12-21。公开分发前请保留上游和许可证信息，并核对源码、图片及第三方依赖的许可要求。

上游项目没有为本适配提供支持或担保。
