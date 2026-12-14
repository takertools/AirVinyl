# AirVinyl 桌面版（Windows / macOS）

手机 AirVinyl App 作为控制器，通过局域网控制电脑端转盘上的音乐。Electron 一套代码同时打包 Windows 与 macOS，界面采用 Mixxx 式炭灰深色专业 DJ 风格（黑胶转盘、青蓝强调色、等宽读数）。

## 当前第一版范围

- **本地服务端**（无需任何第三方软件，全部走系统自带网络能力）
  - UDP `9000`：接收手机 DVS 控制报文 JSON
  - TCP `8078`：连通自检状态页（手机 probeAsync 只判断可达性）
  - mDNS：局域网广播 `_airvinyl._tcp`，为后续手机端自动发现电脑铺路
- **转盘界面**：黑胶盘 Canvas、33⅓ / 45 基准切换、倍率 / 转速 / 方向读数、波形进度条（Mixxx 深色单 deck 布局，无多皮肤切换）
- **本地播放**：经主进程 `avfile://` 自定义协议流式读取本机音频（绕开 file:// 媒体限制），转速倍率映射到播放速率；手机播放 / 暂停脉冲可遥控
- **低延迟控制**：服务端平滑时间常数约 25ms，控制包只推数据不逐包广播全量状态；渲染层 rAF 批量应用速率、读数 DOM 节流
- **连接面板**：本机局域网地址（优先物理网卡）、已连接手机、报文计数、mDNS 状态

## 手机如何连接（第一版复用现有 DVS 填 IP）

1. 电脑和手机连同一 Wi-Fi。
2. 打开 AirVinyl 桌面版，底部面板看本机局域网地址（例如 `192.168.3.23`）。
3. 手机 AirVinyl → DVS 模式 → Mixxx，电脑 IP 填上面的地址，端口 `9000`，连接即可。
4. 转动手机（陀螺仪）把转速发到电脑；电脑转盘与倍率跟随变化。

## 协议报文（对齐手机 App `DvsSender`）

控制包（UDP 9000）：

```json
{ "x": 0.01, "y": 0.0, "z": 3.49, "touch": 1, "deck": 1, "s": 1.0 }
```

播放脉冲：

```json
{ "play": 1, "deck": 1 }
```

倍率口径：基准 33⅓ RPM = 1.0×，Ω33 = 2π·33.3333/60 rad/s，`rate = ω·s / Ω33`，死区 0.05，限幅 ±4；顺时针（正放）为正，逆时针（倒放）为负。

## 目录结构

```
AirVinyl-Desktop/
├── main.js              # 主进程：窗口、服务端接线、选曲对话框
├── preload.js           # 受控桥接：状态 / 数据 / 播放脉冲 / 选曲
├── src/server.js        # UDP 9000 + TCP 8078 + mDNS + 倍率映射
├── renderer/
│   ├── index.html
│   ├── styles.css       # Mixxx 深色主题变量与布局
│   └── app.js           # 转盘绘制、rAF 音频联动、面板渲染
└── resources/logo.png    # TakeBtools 标识
```

## 开发与打包

```bash
npm install
npm start            # 开发模式启动
npm run dist:win     # 打包 Windows 绿色目录（dist/win-unpacked）
npm run dist:mac     # 打包 macOS（dmg，需在 macOS 上构建）
```

### 当前 Windows 产物形态

- `dist/AirVinyl/`：绿色免安装目录，双击 `AirVinyl.exe` 即可运行，整个目录可整体拷贝。
- `dist/AirVinyl-Desktop-Windows.zip`：上述目录的压缩包，用于分发/归档。

> 单文件 portable exe 与 NSIS 安装包需要解压 winCodeSign 工具包，其中包含两个 macOS 符号链接；非提权的 Windows 账号无法创建符号链接，该步骤会报错。当前默认只出 `dir` 绿色目录。在「开发者模式」开启或管理员终端下，把 `package.json` 里 `win.target` 改回 `nsis` / `portable` 再打包即可产出安装包。

## 待办（后续迭代）

- 手机端自动发现电脑（浏览 mDNS 服务，一键连接，免去手填 IP）
- 蓝牙直连通道（不依赖 Wi-Fi，跨 iOS / 安卓 / PC 适配）
- 负速率真倒放引擎（当前 HTMLAudio 不支持负速率，倒放先停住并标识方向；后续接 Web Audio 负速率回放）
- 45 基准下的倍率口径联动、hotcue 实操、频谱实时可视化
- macOS 真机构建与签名
