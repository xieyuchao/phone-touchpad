# 手机万能遥控 · Phone Touchpad

把安卓手机变成 **电脑 / 电视的遥控器 + 触摸板**：手机当触摸板、空中鼠标、语音输入、键盘，也能当电视遥控器。

- 网页版：电脑运行 `server.py`，手机**浏览器扫码即用**（免安装 App）
- 安卓 App：原生 APK，支持**蓝牙 HID 免驱直连**（电脑/电视零安装）、USB 网络共享、同一 WiFi 三种通道
- 电脑端：`server.py` 零第三方依赖，**Windows 与 macOS（Intel / Apple 芯片）双后端**
- Windows 另有托盘程序 `PhoneTouchpadServer.exe`（源码在 `pc-launcher/`，自带运行时，双击即用、可设开机自启）
- 旧手机也能用：提供 **Android 6+「旧机网络版」APK**（仅网络模式，可与正常版同时安装）
- 最新版本：**v1.5.18**（换 WiFi / 电脑 IP 变了会自动扫描当前网段并切换重连）

## 目录结构

```
phone-touchpad/                网页版服务端 + 安卓 App
  server.py                    Windows / macOS 双后端（SendInput / CoreGraphics），纯标准库
  static/                      连接页（配对码 + 二维码）与网页触摸板界面
  test_client.py               协议自测脚本（22 项断言）
  run.bat                      Windows 下双击启动（网页版）
  android-app/                 安卓 App 源码（Kotlin）
    app/src/main/              正常版 + 公共代码（蓝牙 HID / 网络 WS 客户端 / 触摸板 / 体感 / 语音 / 电视遥控）
    app/src/legacy/            旧机网络版（Android 6+，无蓝牙 HID）
    app/src/modern/            正常版平台标记
  README.md                    网页版完整说明（手势、参数、macOS、常见问题）
  android-app/README.md        安卓 App 完整说明（三通道、页面、构建、更新日志）
pc-launcher/                   Windows 托盘程序源码（C# / .NET，PhoneTouchpadServer.exe）
```

## 快速开始（网页版，免装 App）

```bash
cd phone-touchpad
python server.py            # Windows 也可双击 run.bat
```

启动后终端会打印 **配对码（PIN）** 和手机要访问的地址（如 `http://192.168.x.x:8765/?pin=1234`），并自动打开电脑端连接页（含二维码）。手机与电脑连同一 WiFi，手机浏览器打开/扫码即可使用。

- 参数：`--port 8780` 换端口、`--pin 1234` 指定配对码、`--no-pin` 关闭配对码（不建议）、`--invert-scroll` 反转滚动方向、`--no-browser` 不自动开浏览器
- macOS：首次需在「系统设置 → 隐私与安全性 → 辅助功能」里给「终端 / Python」授权并重启服务；详见 `phone-touchpad/README.md`「macOS 苹果电脑」章节
- 自测：`python test_client.py`

## 安卓 App（APK）

| 版本 | 适用 | 说明 |
|---|---|---|
| 正常版 `phone-touchpad-v1.5.18.apk` | Android 9+（minSdk 28） | 蓝牙 HID 免驱直连电脑/电视 + USB/局域网 + 电视遥控 + 触摸板/体感/语音/键盘全功能 |
| 旧机网络版 `phone-touchpad-v1.5.18-legacy-android6.apk` | Android 6+（minSdk 23） | 仅网络模式（连 `server.py`），无蓝牙 HID / 电视遥控；包名带 `.legacy`，可与正常版共存 |

- 连接方式：首页「网络」→ 自动扫描或填电脑 IP:8765 + 配对码；或「⚡ 一键连接」走蓝牙 HID
- 换网络环境：v1.5.18 起自动扫描当前网段并切换 IP；也可手动点「自动扫描」
- 二进制（APK / Mac 打包）见本仓库 **Releases** 页；也可以按下文从源码构建

## 从源码构建

### Windows 托盘程序（pc-launcher）

在项目目录 `pc-launcher` 下执行（需 .NET SDK 8）：

```bat
dotnet publish -c Release -r win-x64 --self-contained true /p:PublishSingleFile=true
```

### 安卓 APK（android-app）

用 Android Studio 打开 `phone-touchpad/android-app`，或在命令行（Gradle 8.7+，JDK 17，Android SDK 34）：

```bash
cd phone-touchpad/android-app
gradle assembleModernRelease      # 正常版 -> app/build/outputs/apk/modern/release/
gradle assembleLegacyRelease      # 旧机网络版 -> app/build/outputs/apk/legacy/release/
```

产物为未签名 release APK，使用你自己的密钥 `zipalign` + `apksigner` 签名即可：

```bash
zipalign -f -p 4 app-modern-release-unsigned.apk aligned.apk
apksigner sign --ks your-release.jks --out phone-touchpad-v1.5.18.apk aligned.apk
```

> `local.properties`、签名密钥（`*.jks`）、旧 APK、`.touchpad-pin`、`server.log` 等均已 `.gitignore`，不要提交。

## 功能亮点

- 触摸板：单指移动 / 轻点单击 / 双击 / 双指滚动 / 三指中键 / 长按拖拽，惯性滚动、悬浮中键球
- 体感遥控：手机当空中鼠标（指向模型，可调灵敏度），按住中键上下倾斜滚动
- 语音 / 键盘输入：调起手机输入法（可用输入法自带语音识别），网络通道走服务端 Unicode 注入，中文 / emoji 完美
- 电视遥控：方向键 / OK / 音量 / 换台 / 数字键 / 电源 / 体感指针（蓝牙 HID Consumer 键）
- 中文通道路由：蓝牙 + 网络同时在线时自动选择更合适的通道
- v1.5.18：`LanScan` 局域网扫描 + 断线自动发现新 IP 重连；v1.5.17：底栏文字完整显示、旧机网络版

## 安全与隐私

- 服务端默认仅监听 `0.0.0.0:8765`（局域网），WebSocket 连接需 4 位配对码鉴权；**请勿在公共 WiFi 关闭配对码**
- 配对码持久化在电脑本地的 `.touchpad-pin`，不随仓库分发
- 本仓库不包含签名密钥、本机路径、日志与配对码文件

## 更新日志（最近）

- **v1.5.18**：换网络环境自动找电脑（旧 IP 连不上 2 次后自动扫描当前网段并切换重连，30s 冷却）；「自动扫描」与自动切换共用 `LanScan.kt`
- **v1.5.17**：新增旧机网络版（Android 6+），底栏按钮文字显示完整
- 更早版本与详细说明见 `phone-touchpad/android-app/README.md`、`phone-touchpad/README.md`
