# HTTPFS

运行在安卓手机上的**局域网 HTTP 文件服务器**：同一 Wi-Fi 下用浏览器即可管理手机文件，支持 WebDAV 映射网盘，并对视频做 MediaCodec 硬解转 HLS 在线播放（720p / 480p / 原画切换）。

纯 Kotlin 自写 ServerSocket 实现，无第三方 Web 框架。

## 功能

- **网页文件管理** `/files/`：浏览、上传、下载、新建文件夹、删除、打包 zip 下载；手机目录可自定义（默认外部存储根）。
- **WebDAV** `/webdav/`：可被 Windows「映射网络驱动器」、RaiDrive、ES 文件管理器等直接挂载。
- **媒体在线播放**：视频经 MediaCodec 硬解 → GL 缩放 → 硬编 H.264 → 自写 MPEG-TS 分片 → m3u8，网页端用 hls.js 播放，可切 720p / 480p / 原文件；音频 AAC 直接复制不重编码。
- **访问地址与二维码**：首页展示局域网地址，自动生成二维码，扫码即开。
- **mDNS 广播**：设备名可通过 mDNS 在局域网被发现。
- **可选 Basic 认证**：设置用户名密码；可设只读模式、关闭上传。
- **开机自启**：勾选项后开机由 `BootReceiver` 拉起前台服务（`specialUse` 类型，兼容 Android 14+）。
- **设置项**：端口（默认 8080）、根目录、设备名、WebDAV 开关、文件页开关、上传开关、mDNS、开机自启。

## 应用页面

- 首页（地址 / 二维码 / 运行状态）、设置、信息（存储与传输统计）、日志。

## 网络端点

| 路径 | 说明 |
|---|---|
| `/` | 302 跳转到文件页或 WebDAV |
| `/files/` | 网页文件管理界面 |
| `/files/api/list` `/api/media` `/api/put` `/api/mkdir` `/api/del` `/api/zip` | 文件操作接口 |
| `/files/hls.m3u8` `/files/hls.ts` | 硬解转码 HLS 播放列表与分片 |
| `/webdav/` | WebDAV 挂载点 |

## 构建

- Android Studio 或命令行 Gradle；minSdk 29，targetSdk 36，JDK 17，Kotlin 2.2。
- 依赖：`com.google.zxing:core:3.5.3`（二维码）。
- 首次构建时 Android Studio 会自动生成本地 `local.properties`（SDK 路径），无需提交。

### 签名说明

仓库**不包含**签名密钥与 `keystore.properties`。缺失该文件时工程自动回退为 Android 默认 debug 签名，可直接编译运行；需要正式发布签名时，在工程根目录放置 `keystore.properties`：

```
storeFile=/path/to/your.jks
storePassword=your-store-pass
keyAlias=your-alias
keyPassword=your-key-pass
```

## 目录结构

```
HTTPFS/
├── settings.gradle / build.gradle / gradle.properties
├── app/
│   ├── build.gradle
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/web/          # 文件管理网页（index.html / player.html / app.js / style.css / hls.min.js）
│       ├── java/com/yaa3327/httpfs/
│       │   ├── MainActivity.kt  # 界面与四个页面
│       │   ├── HttpServer.kt    # HTTP / WebDAV / HLS 路由
│       │   ├── HlsTranscoder.kt / GlPipeline.kt / HlsManager.kt / TsWriter.kt  # 硬解转码
│       │   ├── ServerService.kt / BootReceiver.kt
│       │   ├── Config.kt / MdnsAdvertiser.kt / NetUtil.kt / RingView.kt
│       └── res/
└── 需求记录.md                  # 功能演进需求笔记
```

## 许可

仅供个人/学习使用，按现状提供。
