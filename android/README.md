# 兔U安卓版 0.1.0

面向读屏与触屏用户的原生 Android 音频客户端，使用电脑版现有接口。支持 Android 8.0 及以上。正式签名 APK 通过仓库的 `android-v版本号` Releases 发布；真实账号登录和真机读屏仍待验收。

## 安装与使用

正式构建的安装包位于 `app/build/outputs/apk/release/app-release.apk`。使用 Android 系统安装器打开，或连接测试设备后运行：

```powershell
adb install -r app/build/outputs/apk/release/app-release.apk
```

- **发现**：推荐 → 栏目 → 作品 → 章节，或分类 → 作品 → 章节。启动不自动加载内容；点击入口才请求接口。
- **搜索**：填写关键词后明确点击“搜索作品”或输入法搜索。分页使用“加载下一页”，不会因读屏焦点移动自动请求。
- **播放**：点击章节，选择“播放”；底部提供暂停、快进/快退 15 秒、进度查询、倍速和定时关闭。支持后台、媒体通知、耳机与锁屏控制。试听使用播放器时间轴截断；无完整权限时不提供下载。
- **我的**：验证码登录、退出、最近播放的作品、下载管理。只有点击获取验证码才发送短信，成功后等待 60 秒才能重发。
- **下载**：章节菜单下载单章，使用系统 DownloadManager 执行；下载列表显式刷新，可离线播放，删除前确认。文件保存在应用专属目录，卸载应用会一并删除。
- **返回**：逐级回到父页面，恢复列表位置及原条目焦点。后台播放不会因为返回首页或离开 Activity 而停止。
- **首次权限设置**：Android 13 及以上申请通知权限，并引导设置“允许来自此来源的应用”以安装后续更新。可稍后设置，不申请通讯录、定位、麦克风或所有文件权限。
- **自动更新**：每次启动检查独立 Android 更新通道，发现新版自动下载。优先 `gh-proxy.org`，然后 `ghfast.top`，最后直连。最多 8 线程，分段不支持或错误时回退单线程；下载失败保留重试入口。清单 ECDSA 签名、APK SHA-256/长度/包名/版本/发布签名均通过校验后才允许安装。安装仍需用户在 Android 系统确认。

完整设计取舍见 [安卓版设计说明](DESIGN.md)。

## 构建

需要 JDK 17、Android SDK Platform 36，Gradle Wrapper 已包含。将 `ANDROID_HOME` 指向本机 SDK；也可以在未纳入 Git 的 `local.properties` 设置 `sdk.dir`。

```powershell
# 在 android 目录运行
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug

# 启动测试模拟器后运行；会安装、测试并清理测试应用
.\gradlew.bat :app:connectedDebugAndroidTest

# 仪器测试结束后，重新安装 APK 再进行真实接口界面检查
adb install -r app/build/outputs/apk/debug/app-debug.apk
$env:ANDROID_SERIAL = 'emulator-5554'
python tools/ui-smoke.py
```

`tools/ui-smoke.py` 会访问推荐和章节接口、播放一个可播放章节并暂停、验证返回和表单输入；不发送短信。仅在指定测试模拟器上运行。仪器测试会读写测试应用的账号存储，不应在日常使用的安装实例上执行。

## 验证与限制

2026-11-29 在 Android 14 / API 34 模拟器验证：

- 15 项 JVM 测试覆盖权限判断、试听时长、HLS 下载限制、嵌套登录响应校验、去重、地址解析、8 线程分段拼接、单线程回退、错误分段、篡改清单与错误哈希拒绝。
- 2 项仪器测试覆盖 Android Keystore 存取清理，以及真实 Media3 播放服务的本地音频播放、1 秒试听截断、无 Activity 时定时暂停。
- Lint 无错误；仍有国际化、主动返回焦点、导出媒体服务等提示。焦点恢复只由用户返回或关闭对话框触发；媒体服务拒绝非本应用且不受系统信任的控制器。
- 真实接口已验证推荐、栏目、作品和章节加载、在线播放及暂停、返回、空搜索校验、空手机号校验。
- 发布后的真实升级验证：同一发布签名的模拟旧版 `0.0.9 / versionCode=0` 启动后自动下载仓库 `0.1.0`，通过清单与 APK 校验，经过未知来源权限页及系统安装确认，安装后包管理器报告 `versionName=0.1.0 / versionCode=1`。首次通知权限也已实际触发。

未验收：真实手机号验证码登录、会员账号实际权限、下载服务器行为、实体设备耳机/锁屏操作、TalkBack 及其他读屏完整流程、Android 8 与 Android 16 真机兼容性。测试通过不代表这些场景已完成验收。

首版暂不包含电脑版的批量下载、全部章节预加载、播放队列/自动下一章、跨进程断点续播和可选下载目录。最近播放记录定位到作品；重新播放章节从开头开始。音频下载失败需移除后从章节入口重新下载；HLS 流不提供下载。

发布 APK 使用固定发布签名。发布证书与更新清单私钥保存在维护者本机 `~/.bunnyu/android-release/`，不提交仓库，必须独立备份；后续版本必须使用同一套密钥。仓库不包含验证码、用户 token 或发布私钥。调试包与正式包签名不同，不能互相覆盖安装。

## 发布后续更新

先递增 `app/build.gradle` 中的 `versionCode` 和 `versionName`，提交并推送源码，再运行：

```powershell
.\gradlew.bat :app:assembleRelease :app:testDebugUnitTest :app:lintDebug
python tools/release.py --apk app/build/outputs/apk/release/app-release.apk --output android-update.json
```

`tools/release.py` 需要 Python 的 `cryptography` 包。首次初始化会建立本机密钥；迁移维护电脑必须恢复原密钥，不可重新生成替换现有发布身份。

发布脚本还会读取 APK 的实际包名和版本，拒绝调试 APK 或与源码版本不匹配的包。`tools/upgrade-baseline.gradle` 仅用于模拟器升级验证，可用 `--init-script tools/upgrade-baseline.gradle` 构建模拟旧版；其产物绝不可发布，测试后应正常重新构建正式 APK。

把 APK 命名为 `BunnyU-Android-版本号.apk`，与签名后的 `android-update.json` 一起上传到 `android-v版本号` Release。确认 APK 可下载后，再用新清单替换固定 `android-update` Release 中的同名资产。发布 Android Release 时使用 `--latest=false`，不要改变电脑版依赖的 Latest 发布。

固定通道为 `https://github.com/longtianyu123/BunnyU-Windows/releases/download/android-update/android-update.json`。客户端只信任内置公钥签名且指向本仓库版本资产的清单。单独上传 APK 不会推进更新通道，必须同时发布对应签名清单。

## 源码入口

- `MainActivity.java`：原生界面、浏览导航、下载及登录交互。
- `Api.java`：HTTPS 接口、既有协议请求头、multipart 表单、错误处理与大小限制。
- `Protocol.java`：从 `BunnyU.Core` 移植的解析、媒体地址及权限规则。
- `PlaybackService.java`：Media3 播放、音频焦点、媒体会话、定时关闭。
- `SessionStore.java`：Android Keystore AES-GCM 加密凭据；禁用凭据备份及设备迁移。
- `UpdateService.java` / `UpdateTransfer.java` / `UpdateManifest.java`：启动更新、代理回退、8 线程下载及完整性校验。
- `UpdateUi.java`：首次权限说明、安装权限与系统安装器交接。

播放地址允许服务端提供的 HTTP/HTTPS，以兼容现有音频来源；登录和内容 API 固定使用 HTTPS。协议中的 `version=2.9.7` 沿用电脑版服务端兼容值，不代表本客户端版本。
