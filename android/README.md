# 兔U安卓版 0.2.1

面向触屏与读屏用户的极简原生 Android 音频客户端，复用电脑版接口，支持 Android 8.0 及以上。正式签名 APK 通过仓库 `android-v版本号` Releases 发布。

## 功能与交互

- **推荐 / 分类**：启动直接加载推荐栏目并支持内存缓存；二级列表自动隐藏底栏，浏览到底部自动分页加载，返回时恢复父列表原位置及焦点。
- **搜索**：顶栏直接输入关键词搜索，同页展示作品结果并支持自动翻页。
- **播放**：点击章节立即播放（试听章节自动按试听时长截断）。未播放时隐藏播放栏；播放中底部显示单行迷你播放条，点击标题展开播放面板（进度条、快退/快进 15 秒、倍速、定时关闭、下载）。支持后台播放、锁屏与耳机控制。
- **下载**：在章节列表长按（或展开播放面板点击“下载”）即可下载有完整权限的直链章节；在“我的 → 我的下载”点击离线播放，长按移除。
- **我的**：仅保留登录/退出账号、最近播放、我的下载、检查更新四项单行入口。
- **自动更新与权限**：首次启动直接调用系统通知权限与安装未知来源引导；每次启动后台静默检查独立更新通道，有新版时优先通过 GitHub 代理最多 8 线程下载，经 ECDSA 清单签名、SHA-256 与 APK 签名校验后调用系统安装器。

完整设计说明见 [DESIGN.md](DESIGN.md)。

## 构建与测试

需要 JDK 17 与 Android SDK Platform 36，设置 `ANDROID_HOME` 后在 `android` 目录运行：

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
.\gradlew.bat :app:connectedDebugAndroidTest
python tools/ui-smoke.py
```

## 发布更新

递增 `app/build.gradle` 中的 `versionCode` 和 `versionName` 后运行：

```powershell
.\gradlew.bat :app:assembleRelease :app:testDebugUnitTest :app:lintDebug
python tools/release.py --apk app/build/outputs/apk/release/app-release.apk --output android-update.json
```

将 `BunnyU-Android-版本号.apk` 与签名后的 `android-update.json` 上传至 `android-v版本号` Release（使用 `--latest=false` 保持电脑版 Latest Release 不变），并同步更新 `android-update` Release 中的 `android-update.json`。
