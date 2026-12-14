# AirVinyl

手机 AirVinyl App 作为控制器，经局域网（Wi-Fi）控制电脑端转盘上的音乐。跨三端：Windows/macOS 桌面（Electron）、Android、iOS（UIKit）。

> 作者：TakeRtools　版本：0.1.0　License：UNLICENSED（私有，勿外传）

## 目录结构

```
AirVinyl/
├── desktop/   # Electron 桌面版（Windows / macOS），本地服务端 + 转盘界面
├── ios/       # iOS 工程（UIKit，Xcode 打开 AirVinyl-iOS）
└── android/   # Android 工程（待旧机开机后补齐最新冻结版）
```

## 各端说明

### desktop（Electron / Windows / macOS）
- 本地服务端：UDP `9000` 收 DVS 控制报文；TCP `8078` 连通自检；mDNS 广播 `_airvinyl._tcp`。
- 黑胶转盘 Canvas、33⅓/45 基准切换、倍率/转速/方向读数、波形进度条，Mixxx 式炭灰深色 DJ 风格。
- 主进程 `avfile://` 自定义协议流式读取本机音频，转速倍率映射播放速率。
- 构建：`npm install` 后 `npm run dist:win` / `npm run dist:mac`。

### ios（UIKit / Xcode）
- Xcode 打开 `ios/` 下工程，含陀螺驱动 `GyroDriver.swift`、DVS 发送 `DvsSender.swift`。
- 陀螺零偏校准后冻结，静止不漂移；慢转/满速均稳定。

### android
- 最新零偏冻结版 APK 与源码暂存于旧开发机，开机后补入本仓库。

## 连接方式
1. 电脑与手机连同一 Wi-Fi。
2. 打开桌面版，底部面板查看本机局域网地址。
3. 手机 AirVinyl → DVS 模式 → 填电脑 IP，端口 `9000`，连接即可。

## 状态
- 桌面 / iOS：定稿收货。
- Android：算法定稿，残留走位为老机型 MEMS 陀螺硬件老化，非软件问题。
