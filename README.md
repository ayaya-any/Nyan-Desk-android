# Nyan-Desk-android

基于 **Kotlin + Jetpack Compose + Material Design 3 (Material You)** 实现的 **Nyan-Desk** Android 远程控制端（当前版本专注远程控制功能，不开启被控端服务）。

## 核心特性

- **与 Windows 端 & Rust 服务端全协议兼容**
  - **ECDH-P256 + HKDF-SHA256 + AES-256-GCM** 端到端加密通信（完全对齐 Windows CNG `Crypto.cpp` 与 `SecureConnection` 帧格式），支持临时密码与无人值守密码鉴权。
  - **双模式连接**：
    - **局域网直连（TCP `19527`）** + **局域网 UDP `45819` 自动发现**（自动列出同 Wi-Fi 下开启被控的 Windows 主机）。
    - **9 位设备码穿透 / 中继**：对接 `Nyan-Desk-Service`（`host_enabled = false` 纯控制端注册、双端口 UDP STUN 探测、优先 P2P UDP 打洞 + 选择性重传 `ReliableUdpChannel`，失败时自动无缝切换加密 TCP 中继）。
- **低延迟音视频解码**
  - **H.264 硬件解码**：基于 Android `MediaCodec` (`video/avc`) 零拷贝直出 `SurfaceView`，硬解异常时自动回落至 **Tile-Delta** 解码器（支持 JPEG 与 Qt `qCompress` zlib BGRA 脏块）。
  - **立体声 IMA-ADPCM 音频解码**：48 kHz 立体声低延迟 `AudioTrack` 播放与一键静音。
- **专为手机/平板优化的触控与键鼠体验**
  - **触控板模式（默认）**：虚拟光标叠加，单指滑控、单击左键、双指单击右键、双指上下滚轮、长按拖动；同时支持 **直接触控模式** 与双指 1×–4× 缩放平移。
  - **虚拟快捷键栏与文本输入**：粘滞 `Ctrl`/`Alt`/`Shift`、`Win`、`Esc`、`Tab`、方向键、`Ctrl+C/V/Z`、`Alt+Tab`、`显示桌面`、`任务管理器`、`锁屏`、`Ctrl+Alt+Del`，支持英文直敲及中文经剪贴板自动粘贴，并支持外接蓝牙/OTG 物理键盘直接透传。
  - **多显示器切换、双向剪贴板同步与远程文件传输**（浏览 Windows 盘符/目录、新建文件夹、上传手机文件、下载文件至 `Downloads/Nyan-Desk/` 并校验 SHA-256）。

## 编译与测试

环境要求：JDK 17+、Android SDK (API 36)。

```powershell
# 运行 JVM 单元测试（加密握手、QDataStream 协议、IMA-ADPCM、Tile-Delta、P2P UDP 与端到端加密回环）
.\gradlew.bat testDebugUnitTest

# 构建 Debug APK（输出路径：app/build/outputs/apk/debug/app-debug.apk）
.\gradlew.bat assembleDebug
```

## 自动发布（GitHub Actions）

项目已配置 [.github/workflows/release.yml](.github/workflows/release.yml)，推送 `v*` 标签（如 `v0.1.0`）时会自动运行单元测试并构建 Android Release 包发布至 GitHub Releases（附带 `SHA256SUMS.txt`）：

- 配置以下 4 个 GitHub Repository Secrets 后自动启用正式签名并同时产出 `release.apk` 与 `release.aab`：
  - `ANDROID_KEYSTORE_BASE64`（Keystore 文件 Base64 编码）
  - `ANDROID_KEYSTORE_PASSWORD`
  - `ANDROID_KEY_ALIAS`
  - `ANDROID_KEY_PASSWORD`
- 未配置 Secrets 时，会自动回退产出可直接安装体验的 `release-debugsigned.apk`。

```powershell
git tag v0.1.0
git push origin v0.1.0
```
