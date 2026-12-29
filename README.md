# X下载器 (XDownloader)

把 X（Twitter）公开帖子里的视频 / GIF 下载到手机相册的安卓小工具。
包名 `com.dayue.xdownloader`，版本 2.1.0（versionCode 4），仅 arm64-v8a，Android 8.0+（minSdk 26）。

## 下载

APK 在 [Releases](https://github.com/mollycami31267-jpg/XDownloader/releases/latest) 页面下载。

注：仓库源码不含二进制文件（`gradle/wrapper/gradle-wrapper.jar` 未随源码上传），
本地构建请用系统 Gradle 或 `manual-build.sh`（见下方构建一节）。

## 功能

- 粘贴链接解析，也支持从 X App / 浏览器「分享 → X下载器」，以及直接用本 App 打开 x.com / twitter.com / t.co 链接。
- 支持 `x.com/<user>/status/<id>`、`/i/status/<id>`、旧版 twitter.com 链接、t.co 短链接（自动跟随跳转）、纯数字帖子 ID。
- 解析后显示封面、作者、正文，以及帖子（含引用帖子）里的全部视频/GIF；每个视频可勾选、可选画质（最高 / 各分辨率 MP4，如 1920×1080、1280×720）。
- 下载带进度、速度、剩余时间，可取消；多个视频排队顺序下载。
- 文件保存到系统相册 `Movies/XDownloader`，文件名形如 `@NASA_2123798314843787300_1_1920x1080.mp4`。
- 主解析走 X 官方 syndication 接口（`cdn.syndication.twimg.com/tweet-result`，含其签名参数算法）；失败（403/网络/无媒体）时自动降级到内置 yt-dlp 备用引擎。

### v2.1.0 新增（动画与液态玻璃加强，与 FitPop 同步）

- 导航药丸按住升透镜更明显、速度拉伸加大、快速甩动可投影落位到下一标签；轻点与任意位置拖拽保留。
- 页面切换弹簧加强，卡片错峰入场；解析结果媒体行、队列行、历史行同样错峰弹入。
- 下载进度平滑推进 + 流光扫过；队列状态变化时完成弹跳、失败抖动、进行中轻弹；状态文案完成弹跳/失败抖动。
- 按钮/卡片/行按压形变加强（压扁 + 弹簧过冲回弹）；玻璃卡新增镜面顶部 rim、青/粉色散边缘与对角流动渐变，底栏折射色散加码。
- 剪贴板横幅弹性滑入/滑出；历史单删滑出、清空淡出动画。
- 掉帧自适应玻璃质量：持续长帧自动降低底栏 blur/lens 强度（最低约 0.45，玻璃不消失），流畅约 3 秒后逐步恢复。
- 功能、权限、签名不变：公开帖 only、syndication + yt-dlp 降级、批量队列、历史管理、画质记忆、剪贴板横幅、五项设置、Movies/XDownloader。

### v2.0 新增

- **液态玻璃 UI**：白底近白 + 彩色光晕，Jetpack Compose + Kyant0 Backdrop 2.0.2 真折射（与 FitPop v2.1.7 同栈）；底部悬浮玻璃导航「下载 / 历史 / 设置」三标签，轻点切换、任意位置拖拽、药丸透镜形变；卡片玻璃化、按钮按压动画、官方 LiquidToggle 液态开关。Compose 壳启动失败时自动回退普通 View 界面，功能不受影响。
- **新图标**：白底线条 X（蓝紫 / 粉橙渐变）+ 声波线 + 金色 Pop 点，含 adaptive / round / themed monochrome 与启动图。
- **批量链接**：输入框多行粘贴多条链接（或分享文本里多条），进入下载队列逐个解析下载，队列卡显示每条状态与汇总进度，失败自动跳过继续下一条，可整队取消、可清除已完成。
- **历史管理**：历史独立成页，每条可重新下载（直接入队）、复制原帖链接、单条删除，也可清空全部（只清记录不删文件），保留最近 100 条。
- **画质记忆**：选过的分辨率档位会被记住，下次解析自动选中最接近的一档，批量下载同样适用；「最高画质优先」开关可切回默认最高。
- **剪贴板自动识别**：打开或回到前台时检测剪贴板里的 X 链接，横幅提示一键解析（多条则提示批量），可忽略、可在设置里关闭。
- **设置页**：剪贴板自动识别、最高画质优先、记住画质选择、批量下载全部媒体、备用引擎自动降级五个液态开关，另有清空历史 / 清除画质记忆与引擎、玻璃状态说明。

## 用法

1. 在 X App 里打开带视频的帖子 → 分享 → 复制链接（或直接分享到「X下载器」）。
2. 打开 X下载器：剪贴板有链接会直接提示一键解析；也可以点「粘贴」或粘贴链接后点「解析」。
3. 勾选要下的视频、选画质，点「下载选中」或「下载全部」。
4. 批量：把多条链接逐行粘贴进输入框，按钮会变成「批量下载（N 条）」，点它入队逐个下载。
5. 到相册 / 文件管理的 `Movies/XDownloader` 里找文件；历史页可重新下载或复制原帖链接。

## 限制

- **仅支持公开帖子**。私密账号、已删除帖子无法下载；不登录、不使用 Cookie、不绕过任何权限。
- GIF 在 X 上实际是 MP4 文件，保存为 `.mp4`。
- 国内使用需开代理/VPN：App 走系统网络，代理需对本 App 生效（全局代理或把本 App 加入代理名单）。
- APK 约 55MB，主要是内置的 yt-dlp + FFmpeg 备用引擎和 Compose 液态玻璃栈。
- X 若再次更改 syndication 接口的校验方式，主解析可能失效，届时会自动尝试备用引擎，仍失败就需要更新 App。

## 构建

- 常规：`./gradlew assembleDebug`（需能访问 Google/Maven 仓库；Compose 1.13 + Kyant0 Backdrop 2.0.2 + yt-dlp）。
- 离线手动构建（与 FitPop v2.1.7 相同工具链，合并 yt-dlp AAR）：

  ```bash
  export JAVA_HOME=<JDK17>
  export ANDROID_HOME=<Android SDK，含 platform 37 + build-tools 37.0.0>
  ./manual-build.sh   # 输出 build/manual/XDownloader-debug.apk
  ```

  Compose 依赖见 `compose-deps.txt`，优先复用 `~/workspace/tools/fitpop-compose-deps` 缓存；
  yt-dlp 依赖优先复用 `~/workspace/tools/deps` 缓存；签名复用 `~/workspace/tools/bili-debug.keystore`
  （与 v1.0 同签名，可覆盖升级）。

## 版本日志

- **v2.1.0**（versionCode 4）：动画与液态玻璃加强版（见上 v2.1.0 新增），同签名覆盖升级，显式 v1+v2+v3 三重签名。

- **v2.0.1**（versionCode 3）：安装修复版。v2.0 在部分荣耀机型经 MT 管理器安装时提示「该安装包未包含任何证书」（v2.0 仅 v2/v3 签名）；本版同证书重新签名，显式启用 v1（JAR）+ v2 + v3 三重签名，功能与 v2.0 相同，可覆盖升级。

- **v2.0**（versionCode 2）：液态玻璃 UI + 下载/历史/设置三标签、白底线条新图标、批量链接队列、历史管理（删除/重新下载/复制）、画质记忆、剪贴板自动识别、设置页五开关；保留 syndication 主解析 + yt-dlp 降级、分享 intent、Movies/XDownloader。
- **v1.0**（versionCode 1）：首版。粘贴/分享解析公开帖子视频/GIF，多画质选择，进度/取消，下载历史，yt-dlp 备用引擎。
