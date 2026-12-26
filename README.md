# 清屏投屏 (ClearCast)

一款**纯局域网、零广告、无需登录**的 Android 开源投屏工具，同时支持 **高码率低延迟整机无损镜像** 与 **标准 DLNA 后台视频投屏**。

专为 **Android 平板/手机（如小米 Pad） → 投影仪 / 智能电视（如极米投影仪、索尼 Bravia Android TV 7.0+）** 打造，覆盖上网课、课件展示与大屏追剧两种高频场景。

## 核心特性

- **单一通用 APK，自动识别设备角色**：
  - 最低兼容 **Android 7.0（API 24）**，目标适配 **Android 15（API 35 / HyperOS）**；
  - 装在平板/手机上默认进入 **发射端**，装在投影仪/电视上自动进入 **接收端**（全遥控器方向键导航 + TV Launcher 横幅），随时可手动切换。
- **模式一：局域网超清低延迟镜像（上网课 / 课件 / 演示）**
  - 硬件零拷贝编码/解码（`MediaProjection -> VirtualDisplay -> Surface -> MediaCodec`），支持 H.264 / H.265，自动适配平板横竖屏切换，严格保持原始宽高比不拉伸。
  - 4 档画质预设：默认「超清网课」（1080P 原比例、20 Mbps、30 fps，PPT/板书文字锐利省电），另提供「原画 60 帧」（30 Mbps）、「2K 极清」（35 Mbps）和「流畅稳连」（10 Mbps）。
  - **真无损立体声传输**：未压缩 **48 kHz / 16-bit 立体声 PCM**（1.536 Mbps）直传，支持「系统内录（默认）」「麦克风采集（互动连麦课热切兜底）」「仅投画面（戴耳机）」。
  - 完整适配 Android 14/15 `MediaProjection` 前台服务与后台电池白名单引导，投屏后切到网课 App 持续稳定生效。
- **模式二：标准 UPnP / DLNA 后台播视频（电视播视频、手机干别的）**
  - 接收端内置标准 UPnP/DLNA MediaRenderer（SSDP + AVTransport / RenderingControl / ConnectionManager + Media3 ExoPlayer，支持 HLS `.m3u8` 与 MP4）。
  - 手机打开腾讯视频、爱奇艺、优酷、B站、芒果TV、百度网盘等，点击「TV 投屏」选择「清屏投屏」，电视/投影仪直接接管播放，**手机可切换应用或直接锁屏**。
  - 遥控器支持左右键快退/快进 15 秒、确认键暂停/继续、连按两次返回键退出。

## 网络端口

| 协议 / 端口 | 用途 |
|---|---|
| `UDP 53514` | 局域网设备自动发现（投屏码 / IP 广播与探测） |
| `TCP 53515` | 高清镜像视频 + 48kHz 无损 PCM 音频 + 控制信令 |
| `UDP 1900` | 标准 UPnP / DLNA SSDP 多播发现（`239.255.255.250`） |
| `TCP 53516` | 标准 UPnP / DLNA 设备描述与 SOAP 播放控制 |

## 本地编译与测试

前置环境：JDK 17、Android SDK 35、Gradle 8.10+。

```bash
# 运行全部单元测试（含二进制封包、TCP 闭环传输、DLNA SOAP 解析测试）
gradle testDebugUnitTest

# 编译 Release APK（默认使用 debug 签名）
gradle assembleRelease

# 如需使用自有签名证书构建正式包：
# 将 keystore 放入 keystore/lancast-release.jks，并传入环境变量：
LANCAST_STORE_PASS="your-store-pass" \
LANCAST_KEY_PASS="your-key-pass" \
LANCAST_KEY_ALIAS="lancast" \
gradle assembleRelease
```

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
