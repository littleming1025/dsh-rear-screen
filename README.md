# DSH 背屏助手 · 把 DSH 会话投上小米背屏

> 一个安卓**伴生应用**：不修改 DSH 一行代码，通过 DSH 引擎的官方 HTTP/WS 协议取会话数据、回审批，再用 **root** 把进度仪表盘放上小米的**妙享背屏**。
> 翻转手机，背屏上实时显示 AI 正在干什么、思考什么、等你审批什么。

![主面板](dsh_main.png)
*▲ 主面板（配置引擎、校准摄像头、投放背屏）*

---

## ✨ 功能一览

- 📜 **步骤流水**：运行了什么命令、编辑了什么文件、搜索了什么、思考了什么——实时时间线
- 🎨 **三态状态色**：干活中 = DeepSeek 蓝 + 动效；需要审批/回答 = 琥珀色；已完成 = 绿色
- 👆 **滑动切换会话**：背屏卡片左右滑动在会话间切换，默认优先跟随活跃会话
- ✅ **背屏审批 / 提问**：工具审批（允许一次 / 拒绝）与智能体提问（选选项 / 拒绝）直接在背屏上点按钮处理
- ⚡ **实时 token 速度**：从 `usage` 流计算输出速度，显示「⚡ N tok/s」
- 🎥 **镜头挖孔动效**：背屏左侧摄像挖孔旁的双环 `StatusRingView`，按状态旋转 / 呼吸
- 🔀 **引擎一键切换**：主面板与背屏各有一个 📱/🖥 图标按钮，在手机引擎与电脑引擎间互切

## 🧩 工作原理（一段话）

DSH 的对话、思考、审批全部流经 **DSH 引擎的本地 HTTP/WS API**（DSH 官方客户端也走这套协议）。
本应用直接调引擎协议取数据、回审批，再用 **root** 把界面搬上背屏（Android display 1）。
**不 hook、不改 DSH**，所以不怕 DSH 升级。协议细节见 [PROTOCOL.md](PROTOCOL.md)。

---

## 📋 环境要求

| 项目 | 要求 |
|---|---|
| **手机** | 小米带**妙享背屏**的机型（**小米 17 Pro Max 实测**，HyperOS 3 / Android 15）。背屏 = Android display 1，976×596。其它 HyperOS 背屏机型理论可用、未测。 |
| **Root** | 已解 BL + root（KernelSU / Magisk 等）。本应用用 `su` 把 Activity 放上背屏——**没有 root 无法投放背屏**（主屏预览仍可用）。 |
| **Android** | 8.0+（`minSdk 26`） |
| **电脑** | 一台正在运行 **DSH 引擎**（`dsh web`）的电脑，里面要有会话数据 |
| **工具** | [adb（platform-tools）](https://developer.android.com/tools/releases/platform-tools)，用于装机 + 建隧道 |

> ⚠️ **这不是通用安卓背屏方案**：`miui.rear.policy` + display 1 投放是 **HyperOS / 小米特有**机制，非小米手机大概率无法投放背屏。

---

## 🖥️ 电脑端准备（DSH 引擎）

背屏助手连接的是 **DSH 引擎**，所以先确保引擎在跑、并拿到三样东西：**地址、token、secret**。

1. **启动 DSH 引擎**（`dsh web`）。启动时 stdout 会打印一条带 token 的地址，形如：
   ```
   dsh web: http://127.0.0.1:14777/?token=xxxxxxxx
   ```
   记下 **端口**（默认 `14777`）和 **token**。
2. **找到 secret**（用于自签 cookie 鉴权）：在 `$DSH_HOME/.credentials.yaml` 里 `client-connection` / `browser-session` 段下的 `secret`（base64url，32 字节）。
3. **让手机能访问到引擎**（二选一）：
   - **电脑引擎**（推荐，DSH 会话通常在这）：用 adb 反向隧道，把手机的 `14777` 映射到电脑的 `14777`：
     ```
     adb reverse tcp:14777 tcp:14777
     ```
   - **手机本地引擎**：在手机上跑 DSH（端口 `3080`），背屏助手可直接发现。

> 💡 引擎协议（认证、一元 RPC、`$events` 审批/提问 waterfall、`session/follow` 会话流）完整记录在 [PROTOCOL.md](PROTOCOL.md)，已对 DSH 0.3.0-rc 实测验证。

---

## 📱 手机端安装与配置

### 第 1 步 · 安装 APK

直接装仓库里编好的包（`apk/dsh-rear-monitor-debug.apk`），或从源码构建（见下文[「从源码构建」](#-从源码构建)）：

```
adb install -r -g apk/dsh-rear-monitor-debug.apk
```

`-g` 会自动授予运行时权限。

### 第 2 步 · 允许 root

首次投放背屏时，root 授权弹窗（KernelSU / Magisk / Magic Cone 等 su 管理器）会请求 `su` 权限——**允许**。
应用只用 `su` 执行 `am start --display 1` 这类投放命令，不做其它特权操作。

### 第 3 步 · 配置引擎

打开「DSH 背屏助手」主面板，二选一：

- **🔍 自动发现引擎（root）**：一键扫描本机引擎。**注意：root 自动发现只会找到手机本地引擎**；要连电脑引擎请用下面的「已保存引擎」。
- **已保存引擎下拉**：手动添加电脑引擎，填 `http://127.0.0.1:14777` + 上一步的 secret。
  两引擎各成功连接一次后会保存，之后一键互切、无需再填地址。

> 图标说明：🖥 = 电脑引擎（DSH 会话通常在这），📱 = 手机本地引擎。**看板没数据，先确认图标是 🖥**。

### 第 4 步 · 校准摄像头（可选但推荐）⭐

背屏左侧有两个镜头挖孔（物理无显示），但系统只把它报成左侧一整条矩形，导致仪表盘白白空出大半条左边。
校准后内容能从镜头边缘开始排、用满整块屏：

1. 主面板点「🎯 **校准背屏摄像头（避开镜头挖孔）**」。
2. **翻转手机点亮背屏**（背屏熄灭时看不到校准圆圈，点亮后才显示）。
3. 把两个蓝色圆圈分别拖到**上、下两个镜头**上，拖橙色手柄调到和镜头一样大。
4. 点「**保存**」——仪表盘立刻按你摆的圆圈避开镜头。「重置」恢复默认、「取消」不改。
5. 校准结果存在 prefs（`camera_circles`），重启 / 换引擎后依然生效；想重摆再点一次校准即可。

### 第 5 步 · 投放背屏

- 点主面板「📱 **投放背屏**」→ 提示「翻转手机点亮背屏即可看到」。
- 背屏熄屏时任务是移上去但不可见，**点亮背屏才显示**。
- 也可以用 root 命令直接投放（见[「常用调试命令」](#-常用调试命令)）。

> ⚠️ **HyperOS 自启动限制**：应用被系统杀死后，`am start`/`monkey` 等程序化方式无法重新拉起（小米后台启动管理拦截）。
> 请**手动点图标打开**，并在「设置 → 应用管理 → DSH 背屏助手 → 自启动」中**允许自启动**，否则监控进程被杀后不会自动恢复。

---

## 🎛️ 使用

### 主面板（MainActivity）
- 🔍 自动发现引擎 / 已保存引擎下拉（🖥/📱 切换）
- 🎯 校准背屏摄像头
- 📱 投放背屏 / 预览界面（主屏）
- 固定会话、启动 / 停止监控、日志区

### 背屏看板（RearScreenActivity）
- **状态主角**：双环动效 + 大字状态 + 当前动作
- **紧凑参数**：轮次 · 步数 · 任务计数 + ⚡ 速度 + 会话分页（如 `2/12`）
- **步骤流水时间线**：常驻最近 3 步，点击展开详情；最新步骤实时刷新（思考增量、命令进度）
- **左右滑动**切换会话；**左上角 📱/🖥** 切换引擎

### 背屏审批 / 提问
- 工具需要审批时，背屏弹出**审批卡片** → 点「允许一次 / 拒绝」
- 智能体提问时，背屏弹出**提问卡片** → 点选项（单选）或「拒绝」
- 审批「允许一次」是**单次授权**（DSH rc 协议没有永久允许选项，引擎设计如此）

### 状态色含义（`StatusRingView` 双环）
| 状态 | 颜色 | 动效 |
|---|---|---|
| 运行中 | 蓝 `#4D6BFE` | 旋转弧 + 光晕 |
| 待审批 / 待回答 | 琥珀 `#FFB020` | 快速脉冲 |
| 已完成 / 空闲 | 绿 `#00B578` | 缓慢呼吸 |
| 未连接 | 灰 `#546E7A` | 静态淡环 |

---

## 🛠️ 从源码构建

> 最省事：**用 Android Studio 打开 `app/` 这一层**（Gradle 根），直接 Run/Build 即可。

命令行构建（需 JDK 17 + Android SDK，`compileSdk 34`）：

```
cd app                                  # Gradle 根（settings.gradle.kts 在这层）
gradle :app:assembleDebug              # Gradle 8.7+
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

依赖：OkHttp 4.12、kotlinx-coroutines、AndroidX（appcompat / core-ktx / lifecycle）。
`minSdk 26` · `targetSdk 34` · Java 17 · 包名 `dev.dshrear.monitor`。

---

## 🩺 常见问题

| 现象 | 排查 |
|---|---|
| 背屏投放没反应 / 闪一下回主屏 | 确认清单有 `miui.rear.policy=1`（本仓库已带，app + activity 两级）；确认 root 已允许 |
| 看板「没数据」 | 先确认引擎图标是 🖥 电脑（别连到手机引擎 3080）；确认 `adb reverse` 隧道在 |
| 连接报 401 | secret 与地址不匹配；用「已保存引擎」下拉一键切换（别手填地址） |
| 步骤流水不更新 | 是否固定到了一个非运行会话；`session/follow` 需要会话存在 |
| 看日志 | 主面板「日志」区；`/sdcard/Android/data/dev.dshrear.monitor/files/{discover,monitor}.log`；或 `adb logcat -s dsh-rear`（HyperOS logcat 主缓冲区很小，落盘文件更可靠） |

### 常用调试命令

```powershell
# 直接投背屏（验证投放）
adb shell "su -M -c 'am start --display 1 -n dev.dshrear.monitor/.RearScreenActivity -f 0x10000000'"

# 看任务落在哪块屏 / 崩溃日志
adb shell "su -M -c 'am stack list'"
adb shell "logcat -b crash -d"
adb shell "dumpsys window displays"    # 看各屏 mCurrentFocus
```

---

## 📁 目录结构

```
dsh-rear-screen/
├── README.md            本文件（使用教程）
├── PROTOCOL.md          DSH 引擎协议参考（端点/帧/事件/认证，已实测）
├── docs/
│   └── 开发指南.md       开发记录（背屏投放排坑、硬件参数、视觉规范）
├── refs/                协议参考源码（DSH Go dsh_client，AGPL-3.0）
├── apk/                 预编译 APK（开箱即装）
└── app/                 Android 工程（用 Android Studio 打开这一层）
    ├── settings.gradle.kts / build.gradle.kts / gradle.properties
    └── app/src/main/…   Kotlin 源码 + 资源
```

## 🔬 关键机制（给想深究的人）

- **背屏投放**：清单声明 `miui.rear.policy=1`（app + activity 两级），root 执行 `am start --display 1` 直接把 Activity 启动到背屏，无需"主屏启动再移动"。详见 [docs/开发指南.md](docs/开发指南.md)。
- **鉴权**：cookie = `dsh-auth-<b64url(sha256(authority))>`，value 由 secret 做 HMAC-SHA256 签名。详见 [PROTOCOL.md](PROTOCOL.md)。
- **摄像挖孔**：`LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` 铺满整屏 + 按校准圆避开镜头。

## 📌 已知边界

- 审批「允许一次」是单次授权；DSH rc 协议没有永久允许选项。
- 背屏 UI 为横屏设计（`sensorLandscape`），与背屏 976×596 横向形态一致。
- 提问卡片目前按**单选**处理（点一个选项即回答）；多选 / 自定义输入可在 `RearScreenActivity` 扩展。
- 协议基于 DSH 0.3.0-rc 系列；若引擎大版本升级导致字段变化，按 `PROTOCOL.md` 对照 `refs/` 源码调整解析即可。

---

## 📄 许可与致谢

- 本项目代码：随意使用。
- 协议参考 `refs/` 来自 [DSH Go](https://github.com/ccch1mneyyy/dsh-Go)（AGPL-3.0），仅作开发参考。
- 背屏搬运思路参考社区项目：[folia-android](https://github.com/wmqc97/folia-android)、[MiRearScreenSwitcher](https://github.com/xiaoxiaohaozai/MiRearScreenSwitcher)、[mi-back-screen](https://github.com/totallynotkasai/mi-back-screen)。