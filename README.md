# X下载器 (XDownloader)

把 X（Twitter）公开帖子里的视频 / GIF 下载到手机相册的安卓小工具。
包名 `com.dayue.xdownloader`，版本 1.0，仅 arm64-v8a，Android 8.0+（minSdk 26）。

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
- 下载历史（点一条复制原帖链接，可清空）。
- 主解析走 X 官方 syndication 接口（`cdn.syndication.twimg.com/tweet-result`，含其签名参数算法）；失败（403/网络/无媒体）时自动降级到内置 yt-dlp 备用引擎。

## 用法

1. 在 X App 里打开带视频的帖子 → 分享 → 复制链接（或直接分享到「X下载器」）。
2. 打开 X下载器，点「粘贴」或粘贴链接后点「解析」。
3. 勾选要下的视频、选画质，点「下载选中」或「下载全部」。
4. 到相册 / 文件管理的 `Movies/XDownloader` 里找文件。

## 限制

- **仅支持公开帖子**。私密账号、已删除帖子无法下载；不登录、不使用 Cookie、不绕过任何权限。
- GIF 在 X 上实际是 MP4 文件，保存为 `.mp4`。
- 国内使用需开代理/VPN：App 走系统网络，代理需对本 App 生效（全局代理或把本 App 加入代理名单）。
- APK 约 50MB，主要是内置的 yt-dlp + FFmpeg 备用引擎。
- X 若再次更改 syndication 接口的校验方式，主解析可能失效，届时会自动尝试备用引擎，仍失败就需要更新 App。

## 构建

- 常规：`./gradlew assembleDebug`（需能访问 Google/Maven 仓库）。
- 离线手动构建（与 B 站下载器相同工具链）：

  ```bash
  export JAVA_HOME=<JDK17>
  export ANDROID_HOME=<Android SDK，含 platform 35 + build-tools 35.0.0>
  ./manual-build.sh   # 输出 build/manual/XDownloader-debug.apk
  ```

  依赖优先复用 `~/workspace/tools/deps` 缓存，签名复用 `~/workspace/tools/bili-debug.keystore`。
