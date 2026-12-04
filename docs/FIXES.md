# Tether 修复记录（v1.1.0）

本轮针对仓库做了一次完整走查，按「构建阻断 → 功能失效 → 数据丢失 → 安全与体验」四层修复。
下表为全部变更点，Android 端已通过 `./gradlew assembleDebug` 实际编译验证。

---

## 一、构建阻断类

| # | 文件 | 问题 | 处理 |
| :-- | :--- | :--- | :--- |
| 1 | `app/src/main/AndroidManifest.xml` | 保留 `package="com.tether.controller"`，AGP 8 起该属性与 `namespace` 冲突，配置阶段直接报错 | 删除 `package`，仅保留 `namespace` |
| 2 | 同上 | 声明了并不存在的 `.UserService`（`exported=true` + 系统级权限），一旦被系统拉起即崩溃 | 删除该 service 声明 |
| 3 | 仓库根目录 | **没有 Gradle Wrapper**，CI 里裸跑 `gradle` 依赖 Runner 预装版本 | 补齐 `gradlew`、`gradlew.bat`、`gradle/wrapper/*`，锁定 8.9 |
| 4 | `agent/MainWindow.xaml` | 使用了 `WindowChrome.WindowChrome` 却没有 `xmlns:shell`，且内部写了 `WindowChrome` 而非 `shell:WindowChrome`，XAML 编译失败 | 补命名空间并改为 `shell:WindowChrome` |
| 5 | `agent/App.xaml` | 同时合并 Dark/Light 两套主题，键重复；并引用了 MDIX 5 中已移除的 `MaterialDesignColor.*.xaml` 推荐色板，启动即 `XamlParseException` | 只合并自定义 `DarkTheme.xaml` |
| 6 | `agent/App.xaml` | 有 `Startup="Application_Startup"` 但缺少 `StartupUri`，也没有任何窗口被创建，进程起来是“空跑” | 补 `StartupUri="MainWindow.xaml"` |
| 7 | `agent/TetherAgent.csproj` | `None Include="build\**\*"` 与自定义 targets 里再写一遍 `*.ttf`，触发 NETSDK1022 重复项 | 删除自定义 targets 与重复 Include，改为显式 Link |
| 8 | 同上 | 使用 `NotifyIcon` 却只加了 `FrameworkReference`，未开 `UseWindowsForms` | 增加 `<UseWindowsForms>true</UseWindowsForms>`，移除重复引用 |
| 9 | `app/build.gradle.kts` | `abiFilters` 对纯 Kotlin 工程无意义（无 native 代码），README 却据此宣称“4 架构支持” | 移除，改为单一通用 APK |

## 二、功能失效类（核心）

### Android

| # | 位置 | 问题 | 处理 |
| :-- | :--- | :--- | :--- |
| 10 | `ShizukuManager` | 反射 `getSystemService("shell")` 取 binder —— Shizuku 根本没有该服务，所以**永远拿不到**，`executeCommand` 全部空转 | 改用官方 `Shizuku.newProcess()` 以 shell 身份起子进程 |
| 11 | `ShizukuManager` | 主线程同步 `waitFor`，命令卡死会 ANR | stdout/stderr 并发读取 + 5 秒超时 + destroy |
| 12 | `DhizukuManager` | 先读 stdout 到 EOF 再读 stderr，管道写满即死锁 | 两路并发读取线程 + 超时 |
| 13 | `TetherViewModel` / `IdentityManager` / `UdpDiscoveryManager` | 三处同时 `bind(5555)`：IdentityManager 已占用后，ViewModel 的监听必然 `SocketException`，发现流程整体失效 | 统一为 IdentityManager 单点监听，删除死代码 `UdpDiscoveryManager` |
| 14 | `IdentityManager` | 握手成功后 `return`，socket 既不读也不关，心跳永远不更新 → 设备 60 秒后被判离线，且指令无通道 | 改为常驻会话循环，双向 PING/PONG，超时自动清理 |
| 15 | `IdentityManager.stop()` | 协程作用域在构造时创建，`stop()` 里 `cancel()` 后无法再次 `start()` | 作用域随 start/stop 创建销毁，`stop` 关闭 socket 释放端口 |
| 16 | `IdentityManager` | `reuseAddress` 在 `bind` 之后设置，无效；`Enumeration.toList()` 在部分 Kotlin 版本不可用 | 先 `DatagramSocket(null)` 再 setOption 再 bind；改用 `Collections.list` |
| 17 | `TetherViewModel` | 扫描用 `nc` 命令与 `/dev/tcp`，Android 上都不存在，扫描恒为空 | 改为纯 Java Socket 探测（32 并发、400ms 超时） |
| 18 | 端到端协议 | 手机发 `PING`，PC 回 `pong|name|ip`（3 段），手机却按 4 段解析设备码 → 设备码恒为空，后续指令必失败 | 两端口径统一为 `PONG|name|ip|machineCode` |
| 19 | PC `TcpServer` | `HandleTcpClient` 是空实现，`SendCommand` 空实现，握手 TODO 从未落地 | 完整实现 SYN / SYN-ACK / ACK / CONNECTED 与指令通道 |
| 20 | PC `MainWindow` | 从未启动 `IdentityService` / `ScreenStreamService`，`DeviceList` 也没有数据源，界面永远 0 台设备 | 启动服务、绑定 `ObservableCollection`、托盘常驻 |
| 21 | PC `ScreenStreamService` | 手机连上 5557 后 PC 不发尺寸头、不校验身份；5558 画质端口根本没有监听 | 补 HELLO 鉴权、`OK|w|h` 头、画质等级映射与 5558 监听 |
| 22 | `ScreenActivity` | `read()` 返回 -1 时 `read += -1` 死循环；读到脏长度 `continue` 造成流永久错位 | 改 `DataInputStream.readFully`，非法长度直接断开 |
| 23 | `ScreenActivity` | 每帧新 Bitmap 不回收，长时间观看 OOM | 切换后回收上一帧，退出时释放 |
| 24 | `ScreenActivity` | `Int.toChar()` 已废弃 + 逐字节 `read()` 无超时 | 改为按行读取 + 10 秒读超时 |
| 25 | `activity_screen.xml` | `scaleType="matrix"` 但从未设置 ImageMatrix，图像按 0,0 原尺寸绘制 | 改 `fitCenter` |

### PC Agent

| # | 位置 | 问题 | 处理 |
| :-- | :--- | :--- | :--- |
| 26 | `ScreenStreamService` | `_isRunning` 非 `volatile`，跨线程可见性无保证；每帧新建 Bitmap/Graphics | `volatile` + 复用缓冲与 Graphics |
| 27 | `IdentityService` | 仅解析 UDP 不回应，且无去重，广播风暴下重复握手 | 设备码去重 + 每设备握手信号量 |
| 28 | `CommandService` | `shutdown` 用 `Start-Process` 之类外部依赖 / 无参数 | 直接 `shutdown.exe /s /t 5`，并提供 `/a` 取消 |
| 29 | `MachineCodeGenerator` | 兜底分支每次启动生成随机 GUID，同机每次都变，信任关系全废 | 16 位码落盘缓存（`%AppData%\Tether\machine.id`） |

## 三、数据丢失类

| # | 位置 | 问题 | 处理 |
| :-- | :--- | :--- | :--- |
| 30 | `TetherViewModel.init()` | 启动时 `prefs.edit().clear()`，把用户保存的设备、备注、画质全部清空 | 删除该调用，改为按需读写 |
| 31 | `TetherViewModel` | 设备名/备注用 `|`、`;;;` 拼接存储，名称含分隔符即解析错乱 | 统一改 JSON |
| 32 | `IdentityManager` | 信任列表同样用 `|` 拼接 | 改 JSON（`verified_devices_v2`），旧格式自动忽略不崩溃 |
| 33 | `TetherViewModel` | UDP 缓存超时用 `hashCode()` 当时间戳，缓存永不过期/立即过期随机发生 | 单独维护 `receivedAt` 时间戳 |

## 四、安全与体验

| # | 位置 | 问题 | 处理 |
| :-- | :--- | :--- | :--- |
| 34 | 全链路 | 5556 / 5557 无任何鉴权，同一局域网任意主机可关机、可看屏幕 | 指令与画面都必须携带已握手设备码，PC 端校验信任列表 |
| 35 | `IdentityManager` | 任意主机可直接 TCP 连上来握手（无发现校验） | 只接受 60 秒内广播发现过、或已在信任列表的设备 |
| 36 | `IdentityManager` | 每次 UDP 广播都 new 一个 `DatagramSocket` 应答，端口耗尽风险 | 复用单一 socket 发送 |
| 37 | `IdentityManager` | 广播目标恒为 `255.255.255.255`，多网卡/VPN 下经常发不出去 | 按本机地址推算定向广播 + 全局广播 |
| 38 | `MainActivity` | `IdentityManager` 建在 Activity 上，旋转屏幕即断开监听 | 提升到 `Application` 单例 |
| 39 | 设备选择 | 用 `device == selectedDevice` 比较 data class，在线状态一变高亮就丢 | 改为比较 `id` |
| 40 | `Dockerfile`/CI | 签名相关步骤在无 Secret 时直接失败，Fork 无法构建 | Secrets 缺失时自动降级为 Debug 构建 |

## 五、文档

- README 的「4 架构」「Resend 邮件通知」「mDNS 自动发现」与实际代码不符，已按真实实现改写，并新增协议表与故障排查表。
- 新增 `docs/FIXES.md`（本文件）。

---

## 验证情况

- ✅ Android：`./gradlew :app:assembleDebug` 实际编译通过（JDK 17 / AGP 8.5.2 / Gradle 8.9 / compileSdk 34），产出 9.8 MB APK。
- ✅ PC Agent：`dotnet build TetherAgent.csproj -c Release` 通过，0 error 0 warning（XAML 标记编译一并校验）；
  `dotnet publish -r win-x64` 产出单文件 `TetherAgent.exe`。
- 说明：PC 端是在 Linux 上以 `EnableWindowsTargeting=true` 交叉编译验证的（.NET 8 SDK 8.0.428），
  逻辑与 API 均已通过编译器检查，仍需在真机 Windows 上跑一次端到端联调（防火墙 → 广播 → 握手 → 推流）。

## 仍待完成（不在本次范围）

- 触控反向控制（PC 端需要注入鼠标/键盘，涉及 `SendInput` 与权限模型）。
- 多显示器选择、H.264 硬编、自适应码率。
- PC 端信任列表的“删除设备”UI。
