<div align="center">

# 🔗 Tether

### *Your PC, just a tap away.*

[![Build Status](https://img.shields.io/github/actions/workflow/status/YunLv-L/Tether/build-tether.yml?branch=main&style=for-the-badge&logo=githubactions&logoColor=white)](https://github.com/YunLv-L/Tether/actions)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue?style=for-the-badge&logo=apache)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?style=for-the-badge&logo=android)](https://developer.android.com)

**Pure LAN speed. Zero latency. Total control.**

</div>

---

## 📖 简介

**Tether** 是一款专为**局域网**环境设计的 Android 远程控制工具。手机通过 Wi-Fi 连接电脑，实时查看画面，并执行关机、睡眠、锁定等快捷指令。**PC 端仅需运行一个轻量级被动 Agent**，无需公网 IP，无需云端中转，所有数据走内网。

---

## ✨ 核心功能

| 模块 | 说明 |
| :--- | :--- |
| 📱 **画面传输** | 实时截取 PC 屏幕并以 JPEG 推流到 Android，支持双指缩放与拖动。 |
| ⚡ **快捷指令** | 一键发送 **关机 / 睡眠 / 锁定**，PC 端白名单校验，未信任设备无法触发。 |
| 🔌 **自动发现** | PC 每 5 秒 UDP 广播，手机单播应答；握手成功后建立长连接并心跳保活。 |
| 🔒 **内网直连** | 数据不经过任何外部服务器；画面与指令通道都会校验设备码。 |
| 🖥️ **托盘常驻** | PC Agent 常驻系统托盘，可最小化到托盘后台运行。 |

---

## 🏗️ 架构概览

```mermaid
graph LR
    A[Android 主控端] -->|UDP 5555 发现/应答| B[PC Agent]
    B -->|TCP 5556 握手 + 心跳| A
    A -->|TCP 5556 CMD 指令| B
    B -->|TCP 5557 JPEG 画面流| A
    A -->|TCP 5558 切换画质| B
```

---

## 🔌 通信协议

所有报文为 UTF-8 文本，TCP 以 `\n` 分隔。

| 端口 | 方向 | 报文 |
| :--- | :--- | :--- |
| UDP 5555 | PC → 广播 | `TETHER_AGENT\|name\|ip\|machineCode\|ts` |
| UDP 5555 | 手机 → PC | `TETHER_ACK\|name\|machineCode\|ts` |
| TCP 5556 | PC → 手机 | `SYN\|pcCode\|pcName` |
| TCP 5556 | 手机 → PC | `SYN-ACK\|androidCode\|androidName` |
| TCP 5556 | PC → 手机 | `ACK\|androidCode` |
| TCP 5556 | 手机 → PC | `CONNECTED\|androidName\|androidCode` |
| TCP 5556 | 双向 | `PING` / `PONG`（每 10 秒） |
| TCP 5556 | 手机 → PC | `CMD\|androidCode\|lock\|sleep\|shutdown` → `RESULT\|ok\|msg` |
| TCP 5557 | 手机 → PC | `HELLO\|androidCode\|quality` → `OK\|w\|h`（或 `DENY\|reason`） |
| TCP 5557 | PC → 手机 | `[4 字节小端长度][JPEG]` |
| TCP 5558 | 手机 → PC | `RES\|androidCode\|level(0-2)` → `OK\|level` |

画质等级：`0` 流畅（最长边 1280 / 质量 60）、`1` 标准（1920 / 75）、`2` 原始（85）。

---

## 📦 关于 APK

项目**不含任何 native 代码**，产出的 APK 与 ABI 无关，一个包可在 arm64-v8a / armeabi-v7a / x86 / x86_64 上通用，无需再按架构拆分。

---

## 🚀 快速开始

### 1. 获取 APK
前往 **[Releases](https://github.com/YunLv-L/Tether/releases)** 下载，或在 Actions 构建产物的 Artifacts 中获取。

### 2. 运行 PC Agent
```powershell
dotnet publish .\agent\TetherAgent.csproj -c Release -r win-x64 --self-contained false -o .\publish
.\publish\TetherAgent.exe
```
Agent 启动后会显示本机地址与设备码，并常驻托盘。首次运行 Windows 会弹出防火墙提示，**需要允许专用网络访问**。

### 3. 连接与控制
确保手机与电脑在同一局域网。打开 App → 刷新设备 → 点击在线设备进入画面页或发送指令。

---

## 🤖 自动化构建

- `build-tether.yml`：JDK 17 + Gradle Wrapper 构建 APK；仓库配置了 `KEYSTORE_BASE64` 等 Secrets 时输出已签名 Release，否则输出 Debug 包。
- `build-agent.yml`：.NET 8 Windows Runner 上 `dotnet publish` 单文件 Agent。

首次配对流程：PC 广播 → 手机应答 → PC 反向 TCP 建立长连接，信任关系保存在
`%AppData%\Tether\peers.json`（PC）与手机 SharedPreferences（`tether_identity`）。

---

## 🛠️ 技术栈

- **Android 端**：Kotlin + Jetpack Compose + Coroutines，Shizuku / Dhizuku 提供可选的高权限通道
- **网络通信**：UDP 广播发现 + TCP 长连接（自定义轻量文本协议）
- **PC 端**：C# / .NET 8 / WPF（MaterialDesignThemes）
- **CI/CD**：GitHub Actions

---

## 🗺️ 路线图

- [x] 项目初始化 & 构建流水线
- [x] Android 画面解码显示（JPEG 流）
- [x] PC Agent：截屏推流 + 指令 + 托盘
- [x] UDP 发现 + TCP 握手 + 心跳保活
- [ ] 触控反向控制（鼠标 / 键盘注入）
- [ ] H.264 硬件编码与自适应码率

---

## 🧭 故障排查

| 现象 | 排查方向 |
| :--- | :--- |
| 扫描不到设备 | 确认同一网段、PC 防火墙放行 5555-5558、路由器未开启 AP 隔离 |
| 显示离线但 PC 在线 | 检查是否有其它程序占用 5556，或手机端 App 被系统杀后台 |
| 画面黑屏 | 多显示器环境下目前只推主屏；检查是否被 UAC 安全桌面遮挡 |
| 指令返回 UNAUTHORIZED | 设备未完成握手，先刷新设备并通过画面页建立连接 |

---

## 🤝 贡献指南

1. 代码风格符合 Kotlin 官方规范与 C# 常规约定。
2. 提交前确保 `./gradlew assembleDebug` 与 `dotnet build agent` 通过。
3. 重大变更需在 Issue 中先讨论。

---

## 📄 许可证

Apache License 2.0

```
Copyright 2026 YunLv-L

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0
```

---

<div align="center">

**Made with ❤️ by YunLv-L**

[Report Bug](https://github.com/YunLv-L/Tether/issues) · [Request Feature](https://github.com/YunLv-L/Tether/issues)

</div>