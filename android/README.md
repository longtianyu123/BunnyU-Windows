# 兔U安卓版 0.3.2

面向触屏与读屏用户的原生 Android 音频客户端，完整对齐电脑版全部功能，支持 Android 8.0 及以上。

## 已实现功能

- **浏览与搜索**：推荐、分类、同页搜索；分类与搜索滑至末尾 5 项自动翻页；进入作品连续加载全部章节分页并按作品缓存选中位置；逐级返回恢复父列表焦点。
- **队列连播与音质/音量控制**：
  - 点击章节立即播放，非试听章节自动建立作品连播队列（自动下一章，支持上一章/下一章、锁屏与耳机控制）；试听章节严格按试听时长截断。
  - 会员账号默认使用 **最高音质**，章节列表、批量下载与播放面板直观显示音频格式（如 `FLAC`、`WAV`、`MP3`）；支持三档默认播放音质手动切换。
  - 支持 **播放音量记忆（0%–100%）** 与 **音量调整步进百分比（1%–100%）**，以及快退/快进 15 秒、倍速（0.75x–2.0x）、后台定时关闭。
- **单章与批量勾选下载**：
  - 作品页顶栏一键进入批量勾选下载（支持全选/取消全选），或长按单章下载。
  - 支持三档 **下载音质**（最高音质 FLAC 优先 / 高音质 MP3 / 普通 MP3），通过音频文件头魔数识别真实格式，拒绝非音频响应与不完整流。
  - 支持通过系统目录选择器自定义保存文件夹，按专辑建立同名子文件夹并以章节名命名文件，已存在文件自动跳过。
- **并发下载队列与下载管理**：
  - 支持 **1–5 个同时下载任务** 与 **下载完成提示音**。
  - **正在下载 · 下载失败 · 下载完成** 三分类切换，静默刷新进度不打断读屏焦点；任务详情支持离线播放、复制进度信息、取消本批任务与移除记录。
- **账号与自动更新**：
  - 短信验证码登录（60 秒倒计时），Keystore AES-GCM 加密保存；“账号信息”独立页面逐项单焦点展示昵称、会员信息、有效期、账号 ID、手机号与退出登录。
  - 启动及定期检查更新（可在设置中开关），发现新版弹窗询问是否下载；确认下载后实时展示下载进度与实时速度，经 ECDSA 清单签名、SHA-256 与 APK 签名校验后调用系统安装器升级。

完整设计见 [DESIGN.md](DESIGN.md)。

## 构建与验证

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
