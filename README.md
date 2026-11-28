# 飞羽下载 · Feiyu Downloader

开源桌面视频下载工具，提供视频下载、本地语音识别、翻译和字幕导出。

## 平台

| 版本 | 技术 | 系统要求 | 说明 |
| --- | --- | --- | --- |
| [macOS 0.5.9](MacDownloader/README.md) | SwiftUI / Foundation | Apple Silicon，macOS 13+，字幕需要 macOS 26+ | build 21，下载视频、翻译与字幕导出 |
| [Windows 0.4.5](WindowsDownloader/README.md) | Electron / Node.js | Windows 10/11 x64 | 使用本地语音识别与翻译模型 |
| [Android 0.1.0-alpha06](AndroidDownloader/README.md) | Kotlin / Jetpack Compose | Android 10+，ARM64 | versionCode 6，下载功能内测版 |

- 支持粘贴视频链接或完整分享文案，选择画质和保存位置。Mac 版支持微信公众号文章中首段可用的原生视频及页面提供的清晰度。从微信视频号的分享菜单复制作品链接，在飞羽中粘贴并添加下载。微信页面只返回封面时，飞羽会将公开短链接提交给求原图（ynvan.com）解析，再从腾讯媒体地址下载。
- 下载任务、进度、取消与重试；完成时核对实际输出文件。
- 生成 SRT、可开关字幕轨或直接显示在画面中的字幕。
- 可调整字幕字号、颜色与位置。
- 粘贴链接后，飞羽按每条链接识别网站，预览和下载自动使用该网站已授权的账号。没有授权时先尝试公开访问。遇到登录要求，或 X 对游客隐藏了整条帖子的内容时，飞羽会打开对应网站，完成登录后继续原任务。同一批链接可以来自不同网站。

各网站能否下载取决于内容权限、网站变化和网络环境，不保证所有链接可用。请仅下载自己拥有或已获得许可的内容，并遵守网站条款。

## 安装包

本地交付目录 `outputs` 每个平台保留一份已验收安装包和对应源码包。可用目录中的 `SHA256SUMS.txt` 核对文件。

- **macOS** `releases/v0.5.9/FeiyuDownload-0.5.9-macOS-arm64.dmg`
- **Windows** `Windows/FeiyuDownload-0.4.5-Windows-x64-Setup.exe`
- **Android** `android/FeiyuDownload-0.1.0-alpha06-Android-arm64.apk`

GitHub 上的安装包、对应源码和校验清单按平台发布。打开 [macOS 0.5.9](https://github.com/Chatblanccc/feiyu-downloader/releases/tag/v0.5.9)、[Windows 0.4.5](https://github.com/Chatblanccc/feiyu-downloader/releases/tag/v0.4.5) 或 [Android 0.1.0-alpha06](https://github.com/Chatblanccc/feiyu-downloader/releases/tag/android-v0.1.0-alpha06)，在页面的 Assets 中选择安装包。

## 检查更新

0.4.0 新增用户主动检查 GitHub Releases 更新，确认下载后重启覆盖升级，保留原数据。Mac 使用 Sparkle 签名更新；Windows 使用 electron-updater / NSIS。发布流程和签名边界见 [更新说明](docs/UPDATES.md)。Mac 的签名更新源独立指向已发布的 Mac 版本；GitHub 的稳定版 Latest 保留给 Windows，Mac 测试版不会改变 Windows 更新入口。

## 从源码构建

克隆本仓库后，在仓库根目录执行 macOS 构建：

```sh
python3 MacDownloader/scripts/fetch-tools.py
python3 MacDownloader/scripts/build-ffmpeg.py
python3 MacDownloader/scripts/build-app.py
```

`build-app.py` 生成 `outputs/飞羽下载.app`。制作安装包和签名更新归档见 [更新说明](docs/UPDATES.md)。

macOS 构建需要 Apple Silicon Mac、Xcode Command Line Tools 和 Python 3；字幕开发需要提供相关系统框架的 macOS 26 SDK。

Windows 构建需要 Node.js 24/26 和 Python 3：

```sh
cd WindowsDownloader
npm ci --ignore-scripts
node node_modules/electron/install.js
node scripts/fetch-windows-node-deps.cjs
python scripts/fetch-tools.py
npm test
npm run dist:win
```

构建依赖需从上游下载并通过校验，具体说明见各平台 README。仓库保留字幕字体和第三方许可，不提交依赖缓存、二进制工具、模型、安装包、用户视频或本机验证报告。

## 测试与已知限制

Windows 单元测试：在 `WindowsDownloader` 内运行 `npm test`。macOS 核心测试见 [MacDownloader/README.md](MacDownloader/README.md)。

Windows 0.3.2 已有 Windows 实机下载验证；0.4.0 更新功能的 Windows 真实覆盖升级仍需验收。macOS 安装包使用本地 ad-hoc 签名，尚未进行 Developer ID 签名与公证。测试包和源码不代表已经提供经平台签名的正式安装版本。

## 许可

macOS、Windows 原创代码采用 [MIT License](LICENSE)；Android 模块采用 [GPL-3.0](AndroidDownloader/LICENSE)。第三方工具、运行时、字体和模型遵循各自许可；项目许可不替代这些许可。来源与声明见 [Mac 第三方组件说明](THIRD_PARTY_NOTICES.md)、[Android 第三方说明](AndroidDownloader/docs/THIRD_PARTY.md)、[Windows 第三方说明](WindowsDownloader/docs/third-party/组件来源.md)、[字体许可](WindowsDownloader/docs/fonts-notices/README.md)和各平台依赖获取脚本。

欢迎通过 Issues 报告问题，或提交 Pull Request。报告问题时请注明系统版本、软件版本、复现步骤及已去除个人信息的错误提示；请勿提交 Cookie、账号凭据或私人媒体。
