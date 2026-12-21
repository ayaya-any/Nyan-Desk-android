# Nyan-Desk-android

基于 **Kotlin + Jetpack Compose + Material Design 3 (Material You)** 实现的 **Nyan-Desk** Android 远程控制端（支持 Android 8.0+ / API 26+，当前版本专注远程控制功能，不开启被控端服务）。

## 核心特性

- **与 Windows 端（`Nyan-Desk`）、核心库（`Nyan-Desk-Core`）及服务端（`Nyan-Desk-Service`）全协议兼容**
  - **NyanWire v2 二进制协议与端到端加密**：采用 **ECDH-P256 + HKDF-SHA256 + AES-256-GCM** 全帧认证加密与强制 **ECDSA-P256** 预期目标绑定 **TOFU** 防劫持，与 `Nyan-Desk-Core` 比特级一致（支持通过 `NativeCore` 可选加载 `libnyan_android_ffi.so` 桥接 Rust 核心，未打包 `.so` 时自动无缝使用纯 Kotlin 实现）；支持临时密码、无人值守固定密码与同账号免密鉴权，以及 45s 握手与 20s TCP 活性超时保护。
  - **双模式连接与多策略 NAT 穿透**：
    - **局域网直连（TCP `19527`）** + **局域网 UDP `45819` 自动发现**（自动列出同 Wi-Fi 下开启被控的 Windows 主机）。
    - **跨网 9 位设备码互联**：对接 `Nyan-Desk-Service`（`host_enabled = false` 纯控制端注册），支持 3 端口 + 备选 IP UDP STUN NAT 画像探测、`PortPredict` / `BirthdaySpray` / 双对称 NAT 保留 Global IPv6 多策略打洞，以及 1 MB 缓冲区秒连加密 TCP 中继 + `"NYUP"` HMAC-SHA256 双向鉴权 + 500ms Make-Before-Break 旧通道排空无感热升级至 P2P 直连；P2P UDP 信道内置选择性重传 `ReliableUdpChannel` 与 **GF(256) Cauchy RS-FEC** 零队头阻塞媒体数据报。
- **高帧率低延迟音视频解码与动态画质调节**
  - **多编码器硬件解码（最高 120 FPS）**：支持 **自动优选** 或手动锁定 **AV1（`video/av01`）/ H.265（`video/hevc`）/ H.264（`video/avc`）** 低延迟零拷贝直出 `SurfaceView`，搭配无闪烁 **4:4:4 静止画面无损补帧覆盖（`StillFrame`）**；硬解失败时自动剥离失败能力位动态协商降级，并支持安全无回收竞态的 **Tile-Delta** 解码器（兼容 JPEG 与 zlib BGRA 脏块）。
  - **动态画质模式与闭环遥测**：内置均衡 / 低延迟优先 / 关闭动态画质调节模式与配置持久化，周期回报 `NetworkFeedback` 遥测并实时展示动态缩放状态徽标。
  - **双模式低延迟音频**：Android 10+（API 29+）使用原生 `MediaCodec` 解码 48 kHz 立体声 **Opus** 音频流，低版本或运行期硬解异常时自动降级立体声 **IMA-ADPCM**，通过低延迟 `AudioTrack` 播放并支持一键静音。
- **专为手机/平板优化的触控与键鼠体验**
  - **触控板模式（默认）**：虚拟光标叠加，单指滑控、单击左键、双指单击右键、双指上下滚轮、长按拖动（DRS 分辨率切换不中断拖拽）；同时支持 **直接触控模式** 与双指 1×–4× 缩放平移，全链路走单消费 `Dispatchers.IO` FIFO 队列保证按下/抬起严格有序。
  - **虚拟快捷键栏与文本输入**：粘滞 `Ctrl`/`Alt`/`Shift`（退出自动释放防卡键）、`Win`、`Esc`、`Tab`、方向键、`Ctrl+C/V/Z`、`Alt+Tab`、`显示桌面`、`任务管理器`、`锁屏`、`Ctrl+Alt+Del`，支持英文直敲及中文经剪贴板自动粘贴，外接蓝牙/OTG 物理键盘在远控画面直接透传且不劫持本地输入弹窗。
  - **多显示器切换、双向剪贴板同步与远程文件传输**（浏览 Windows 盘符/目录、新建文件夹、异步 256 KB 背压上传手机文件防 OOM、下载文件至 `Downloads/Nyan-Desk/` 并完成 SHA-256 与落盘确认 ACK 校验）。

## 编译与测试

环境要求：JDK 17+、Android SDK（`compileSdk` / `targetSdk` 36，`minSdk` 26）。

```powershell
# 运行 JVM 单元测试（加密握手、NyanWire v2 协议编解码、IMA-ADPCM、Tile-Delta、RS-FEC / P2P UDP 与端到端加密回环）
.\gradlew.bat testDebugUnitTest

# 构建 Debug APK（输出路径：app/build/outputs/apk/debug/app-debug.apk）
.\gradlew.bat assembleDebug
```

## 自动发布（GitHub Actions）

项目已配置 [.github/workflows/release.yml](.github/workflows/release.yml)，推送 `v*` 标签（如 `v0.2.2`）时会自动运行单元测试并构建 Android Release 包发布至 GitHub Releases（附带 `SHA256SUMS.txt`）：

- 配置以下 4 个 GitHub Repository Secrets 后自动启用正式签名并同时产出 `release.apk` 与 `release.aab`：
  - `ANDROID_KEYSTORE_BASE64`（Keystore 文件 Base64 编码）
  - `ANDROID_KEYSTORE_PASSWORD`
  - `ANDROID_KEY_ALIAS`
  - `ANDROID_KEY_PASSWORD`
- 未配置 Secrets 时，会自动回退产出可直接安装体验的 `release-debugsigned.apk`。

```powershell
git tag -a v0.2.2 -m "Release v0.2.2"
git push origin master v0.2.2
```
