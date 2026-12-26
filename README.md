# MouthPiece（传声筒）

一款免按键的迷你对讲机项目，包含 ESP32-S3 硬件终端固件与 Android 手机客户端，支持设备之间、手机与设备之间实时语音互通。

设备通过端侧语音识别（ESP-SR）自动检测人声并发话，无需按住按键即可讲话；同时支持中文命令词识别、OLED 表情动画与状态栏显示。手机端提供简洁的按住说话对讲、蓝牙配网与传输模式切换。

---

## 目录结构

| 目录 / 文件 | 说明 |
| --- | --- |
| `PCB/` | 硬件设计资料：原理图 `SCH.pdf`、立创 EDA 工程（`.epro` / `.epro2`）、物料清单 `BOM.csv` |
| `外壳/` | 3D 打印外壳模型 `A.stl`、`B.stl` |
| `esp-idf/` | ESP32-S3 固件工程（ESP-IDF 5.5.1，工程根目录为 `esp-idf/src/`） |
| `esp-idf/components/` | 板级硬件驱动（I2S 音频等） |
| `esp-idf/tools/` | PC 端辅助工具：WSS 语音监控/测试客户端 `wss_audio_monitor.py` 等 |
| `android/` | Android 客户端源码（Kotlin + Jetpack Compose，应用名「传声筒」） |
| `app-release.apk` | 已编译的 Android Release 安装包，可直接安装 |

---

## 主要功能

- **免按键语音对讲**：基于 esp-sr AFE（WebRTC NS 降噪 + VADNet 人声检测），检测到本地说话自动编码发送；单工（半双工）收发逻辑，放音时不发话、接收时不放音，避免回声自激与互相抢话。
- **双传输通道（设备端）**：
  - 默认走 **WiFi + MQTT**（支持 WSS 8084 `/mqtt` 与原生 MQTTS 8883），适合跨网络、远距离对讲；
  - WiFi 未连接或 MQTT 长时间不可用时**自动回退 ESP-NOW** 局域网直连，链路恢复后自动切回；
  - 也可在配置中固定使用纯 **ESP-NOW** 模式（此时手机 App 设置页会自动隐藏 WiFi / MQTT 选项）。
- **中文命令词识别**：MultiNet7 中文量化模型，内置 60+ 常用指令词（如「收到」「出发」「集合」「确认」「注意安全」等），触发 OLED 表情动画并广播命令事件；说「**配网模式**」可让设备进入蓝牙配网。
- **分组互通**：MQTT 模式按 `group`（分组名）隔离通信，同组设备与手机互相收发，不同组互不干扰；设备在线心跳与节点数量显示。
- **OLED 表情与状态栏**：SSD1327 128×128 灰度屏，顶部显示信号、在线节点数、说话/接收状态与电量，主区域播放眼神表情动画（待机、说话、接收、命令、开关机等）；进入配网时眼睛区域直接显示「配网模式」文字。
- **电源与按键管理**：单按键操作（单击切换麦克风静音/取消动画，双击切换播放静音，长按 1.5s 关机并进入深睡）；支持电池电量检测、充电状态指示与 USB 充电唤醒显示；板载 WS2812 状态灯。

---

## 硬件说明

### 核心配置

- **主控模组**：ESP32-S3-WROOM-1U-N16R8（16MB Flash + 8MB Octal PSRAM，240MHz），建议选用**外置天线**版本以保证无线通信距离。
  > 注意：必须使用 8MB **Octal PSRAM** 型号，普通 Quad PSRAM 带宽不足会导致 ESP-SR 音频框架运行异常。
- **拾音**：I2S 数字麦克风（ICS-43434，板载贴片），16kHz 采样。
- **放音**：I2S 功放 MAX98357A + 2015 腔体扬声器，带 AGC 自动增益。
- **屏幕**：1.5 寸 OLED 128×128，驱动芯片 SSD1327，SPI 接口（MOSI=14、SCK=13、CS=10、DC=12、RST=11）。
- **电池与充电**：603035 3.7V 700mAh 锂电池，USB Type-C 充电接口；电量检测 GPIO7（ADC1_CH6，1:1 分压），充电状态检测 GPIO4 / GPIO5。
- **其他**：板载按键 GPIO8（低电平有效），WS2812B 状态灯 GPIO15；I2S 音频引脚 WS=1、BCLK=2、DOUT（麦克风）=17、SDIN（功放）=18，功放使能 GPIO3 / GPIO9。

### 结构与打样

- PCB 建议使用 **1.6mm** 板厚打样，可与 3D 打印外壳匹配装配。
- 外壳模型 `A.stl`、`B.stl` 可直接用于 3D 打印。

---

## 固件编译与烧录

### 环境准备

1. 安装 **ESP-IDF v5.5.1**（并配置好 `IDF_PATH` 环境变量）。
2. 确认 `esp-idf/src/CMakeLists.txt` 中通过 `EXTRA_COMPONENT_DIRS ../components` 正确引用外层 `components/` 目录（当前工程已配置）。

### 编译

```bash
cd esp-idf/src
idf.py set-target esp32s3
idf.py build
```

> 提示：若本机用户名包含中文导致构建缓存（ccache）异常，可将 `CCACHE_DIR` 指向纯英文路径，或将整个工程复制到纯英文路径下编译。

### 烧录

使用 USB 连接设备（查看串口号，如 Windows 下的 `COM3`）：

```bash
cd esp-idf/src
idf.py -p <PORT> flash monitor
```

- 分区表（`partitions.csv`）：应用 `factory` 位于 `0x10000`（9600KB），语音模型分区 `model` 为 3500KB（spiffs），`idf.py flash` 会自动写入应用与 `srmodels` 语音模型。
- 退出串口监视器：`Ctrl + ]`。

---

## 蓝牙配网与使用流程

1. **进入配网模式**：
   - 设备首次开机无 WiFi 配置时会自动进入配网；
   - 设备运行中，直接对它说「**配网模式**」，屏幕眼睛区域显示「配网模式」并自动重启进入 BluFi 蓝牙配网（蓝牙设备名 `BLUFI_DEVICE`）。
2. **手机端配置**：
   - 安装并打开 `app-release.apk`（或源码自行构建的 App），授予蓝牙/附近设备与网络权限。
   - 进入右上角「设置」：
     - **MQTT / WiFi 模式**（默认）：填写家庭/现场 WiFi 的 SSID 与密码，以及 MQTT 服务器地址、端口、用户名、密码、分组，选择是否开启 TLS / WebSocket（WSS 默认端口 `8084`、路径 `/mqtt`；MQTTS 默认端口 `8883`）。
     - **ESP-NOW 模式**：打开「ESP-NOW」开关即可，页面会自动隐藏 WiFi 与 MQTT 输入项，设备间无需路由器直连通信。
   - 在「蓝牙配网」区域搜索并连接附近的设备，App 会通过 BluFi 将 WiFi 与 MQTT 配置下发给设备并自动保存（NVS）。
3. **对讲使用**：
   - **设备端**：直接开口说话，VAD 检测到语音后自动发送；屏幕显示说话/接收状态。
   - **手机端**：按住底部对讲按钮说话，松开结束（类似传统对讲机 PTT）。若对方正在讲话，按钮会提示「对方讲话中，请等对方说完再按住说话」，防止打断与串音。
4. **分组说明**：MQTT 模式下，只有**分组名（group）相同**且连接同一 Broker 的设备/手机才能互通；ESP-NOW 模式下需处于同一信道与同一局域网广播域。

---

## 通信协议概要

- **音频编码**：IMA-ADPCM 4bit，16kHz 采样率，每帧 505 个采样点编码为 **256 字节**。
- **MQTT 主题**：
  - 发布前缀：`bbtalkie/<group>/<type>/<sender_id>`
  - 订阅通配：`bbtalkie/<group>/+/+`
  - 消息类型：
    - ADPCM 语音裸帧（固件端会将多帧合并为不超过 1024 字节的批次发送以降低发包频率；接收端按 256 字节步长拆包解码）
    - `PING`：在线心跳
    - `CMD:<id>`：命令词事件（id 对应关键词表编号）
- **ESP-NOW 负载**：与上述协议格式兼容，直接在广播域内收发。

---

## Android 客户端构建

- 技术栈：Kotlin 2.2.20、AGP 8.7.3、Jetpack Compose（BOM 2024.10.01）。
- 环境要求：**JDK 17**、Android SDK 35、Gradle 8.10（或使用 IDE 自带 Gradle）。`local.properties` 中的 `sdk.dir` 请修改为你本机的 Android SDK 路径。
- 版本要求：`minSdk 26`（Android 8.0 及以上），`targetSdk 35`。

构建 Release 包：

```bash
cd android
./gradlew assembleRelease        # Windows 下使用 gradlew.bat assembleRelease
```

产物路径：`android/app/build/outputs/apk/release/app-release.apk`。

> 说明：当前 Release 配置复用了 debug 签名，便于直接覆盖安装并保留 SharedPreferences 中的配置。若用于正式分发，请在 `app/build.gradle.kts` 中替换为你自己的正式签名配置。

---

## PC 端测试工具（可选）

`esp-idf/tools/wss_audio_monitor.py` 是一个**零第三方依赖**（仅用 Python 3 标准库 + Windows `winmm`）的电脑端语音接收与监控客户端，适合排查对讲链路或让电脑加入对讲组：

- 通过 WSS 连接 MQTT 服务器并订阅指定分组的语音主题，实时解码播放收到的语音（支持手机/设备合并包拆包）。
- 持续打印连接/断开原因、重连退避、网络往返延迟（RTT）、收发包速率，并统计与提示**当前在线设备数量**（上线/离线即时通知）。
- 支持将接收到的音频保存为 WAV 文件便于回放分析。

Windows 下可直接双击 `esp-idf/tools/start_wss_monitor.bat`，或用命令行运行：

```bash
python wss_audio_monitor.py --host <MQTT服务器域名或IP> --port 8084 --user <用户名> --pass <密码> --group default
```
