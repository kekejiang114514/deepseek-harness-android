# DeepSeek Harness for Android

[English](README.md) | 中文 | [日本語](README.ja.md)

> **已改名：DShAndroid 更名为 Flint。** 项目已迁移到 **Copfire工作室**（Copfire Studio）组织下的新仓库：[`Copfire-Studio/Flint-agent`](https://github.com/Copfire-Studio/Flint-agent)。
> 旧仓库（本仓库）仅作历史保留，不再更新。
> 自 1.0 起包名为 `com.copfire.flint`，会作为独立应用与旧版并存 —— 旧版数据请先在旧版里用「设置 → 数据管理」导出，再在 Flint 里导入。

把 DeepSeek（以及任何 OpenAI 兼容接口）做成一个**能在手机上真正干活**的 Agent 客户端。

不是又一个聊天套壳。区别在于几件硬事：上下文能自己压缩、多个工具能并发执行、能通过无障碍服务操作手机本身、内置真正的终端、能装第三方插件。

纯 Java + Android 自带 API，**零第三方依赖**，构建链是手写的，不依赖 Gradle。

---

## 功能

### 对话

- 流式输出，Markdown 实时渲染（标题 / 粗斜体 / 代码块 / 列表 / 引用 / 表格）
- **暂停与继续**——回复输出时发送按钮变成暂停键。暂停会保留已经写出的半截文字（包括思考过程），消息列表下方出现 **▸ 继续思考** 胶囊，点它接着写。暂停期间发送按钮始终是“发送”，补充指令会作为新消息正常发出。长按发送键则直接停止。
- 思考过程以折叠块显示（默认收起，点标题行展开）
- 长按消息：复制、重新生成
- 多会话，标题自动取首条消息；抽屉里可多选、删除，删除立即生效
- **报错胶囊**——请求失败时在聊天区显示 `⚠ 请求失败：<原因>`，内容是接口返回的原始信息，点一下复制完整报错
- 附件：每条消息最多 8 个文件（单个 2 MB，总文本 12 万字符），另外还可以发图片（发送前压缩）

### 接口、模型与推理强度

- **添加 AI 服务商向导**（设置 → 接口与密钥 → ＋ 添加 AI 服务商）：预设 DeepSeek、OpenAI / Compatible API、Anthropic / Compatible API、Google Gemini、xAI (Grok)、Kimi（Moonshot）、OpenRouter，也可以自定义。每份配置包含：标签、API Key（可切换显示）、接口地址与“自动追加 /v1”开关，以及 **API FORMAT** 选择：*Chat Completions* 或 *Responses API*（OpenAI `/responses`，支持流式）。
- 可建多份配置，编辑用同一个整页，点一下切换；全新安装**不预设任何接口**，需要自己添加；每份配置都可以删除（可以删光）。
- 模型列表来自接口的 `/models`，按接口分别缓存；聊天页的模型弹层与设置页的模型列表共用同一份缓存，两边始终一致（顶部有刷新按钮）。
- 聊天页标题下方是 `模型 · 推理强度 ▾`，点开是气泡菜单：
  - 推理强度六档：`off / low / medium / high / xhigh / max`，对应不同输出上限与推理力度
  - 滑块拉到 `max` 时填充区转为蓝紫渐变，并有粒子向右流动
- 设置里有账号**余额**（DeepSeek `/user/balance`）和用量统计
- 可自定义 **User-Agent**（设置 → 接口与密钥 → 网络）

### 工具调用

Agent 循环**不设轮数上限**：只要模型还在请求工具就继续跑。防止原地打转靠两条：相同调用返回相同结果时提示模型「没有进展」，连续多次完全相同才判定卡死。

同一步内模型可以并发调用多个只读工具（文件读取、网页抓取、读屏），写入/点击类操作一律串行，结果按模型给出的顺序回写。

| 工具 | 说明 |
|---|---|
| `fs.list` / `fs.read` / `fs.write` / `fs.mkdir` / `fs.delete` / `fs.info` | 文件操作，受「文件作用域」限制（工作区 / 全局） |
| `web.search` / `web.fetch` | 联网搜索与取网页正文（由“联网搜索”开关控制） |
| `ui.ask` | 向用户提选择题，选项卡片直接渲染在聊天流里 |
| `a11y.*` | 读屏幕节点树、点击、滑动、输入、等文字出现（需无障碍权限） |
| `app.open` / `notify` | 打开应用、发通知 |
| `shell.run` | 在内置 Alpine 沙箱终端里执行命令 |
| `memory.read` / `memory.update` | 跨对话保留的长期记忆 |
| `vault.list` / `vault.fill` | 凭据（不进聊天记录） |
| `browser.*` | 读取 / 操作 AI 正在访问的内置浏览器页面 |
| `mcp.*` | 用户配置的 MCP（HTTP）服务器提供的工具 |

### 内置终端

应用内带一个真正的 Linux shell：**Alpine Linux + PRoot 沙箱**，和 Minis 同一套思路。安装包里带 PRoot（`libproot.so` 与 loader，arm64）和 Alpine minirootfs；首次启动会把 rootfs 解压到应用私有目录，PRoot 把 `/dev`、`/proc`、`/sys` 绑进去再起 `/bin/sh`。沙箱里有 `apk`（`apk add python3 git nodejs …`）、bash、coreutils 等 Alpine 用户态，工作目录 `/root`。会话持久 —— `cd`、`export` 的变量在命令之间保留；支持 ↑/↓ 历史、清屏、重置。模型的 `shell.run` 用的是同一个沙箱。rootfs 还没解压好（或没有 PRoot）时退回随包的静态 busybox（378 个 applet）。没有真正的 root：沙箱只是把 uid 伪装成 0，权限仍受 Android 给应用的限制。

### 上下文自动压缩

历史超过模型窗口后服务端会直接拒单。处理分两层：

1. **每一步工具调用前都检查**，而不是只在开头查一次——工具返回的长内容是撑爆上下文的主要来源。
2. 超过阈值先截断超长工具结果，仍不够则把较早的整轮对话折叠成摘要。**摘要会延续上一次的摘要**，多轮压缩不会丢掉更早的内容。

界面会出现 `↻ 已折叠 5 轮 24.1k → 13.8k tokens` 这样的灰字，过程可见。

若仍被拒且错误属于「上下文过长」，会激进压缩后重试一次，不把服务端原文甩给用户。

### 选择题卡片

模型遇到需要拍板的情况会调用 `ui.ask` 给出 2–6 个选项，卡片内联在聊天流里，按真实时序排列：

```
文字 A  →  选项卡片  →  点选  →  文字 B
```

**历史可回放**：卡片不额外存储，直接从对话历史重建（问题与选项在 `tool_calls` 参数里，选择紧跟在 `tool` 消息里）。切会话、重开应用、上下文压缩都不影响。

### 无障碍操作

开启后模型能读屏幕内容、点击、滑动、输入文字。

读取有两个入口：`a11y.screen` 输出紧凑的“一行一个控件”大纲（下标与 `a11y.dump` 一致），通常是模型需要的；`a11y.dump` 返回完整 JSON 树，需要精确属性时用。`a11y.app` 告诉当前前台是哪个应用，`a11y.wait` 会等到某段文字出现，这样点击之后可以“等下一个界面”而不是固定 sleep。

动作是“降级”而非报错：点文字节点会向上找最近的可点击祖先，输入会向上找最近的可编辑控件，找不到可滚动容器时滚动会退化为节点范围内的手势。

无障碍服务声明了名称与说明（系统设置里能看到它是什么而不是光秃秃的包名），标记了 `stopWithTask="false"`，保留系统给的配置，只订阅窗口状态/滚动事件。应用打开时如果发现它没开，聊天区会给出一键去开启的提示。

Android 不允许应用自行授予无障碍权限，必须在系统设置里手动开启（设置页入口直达本应用的详情页）。设备已 root 时可直接写入系统设置，只追加不覆盖。

### 悬浮窗

可选的悬浮窗显示 Agent 正在做什么，而且只在真的跑一轮时出现。

- 贴边的胶囊：状态图标、正在做什么（“思考中 · 12s”，或工具名与耗时），右侧是暂停/继续按钮
- 可以拖到任意位置，松手吸附回最近的边
- 点胶囊回到应用，长按隐藏到下一轮
- 应用本身在前台时不会出现

它以前台服务运行，通知同时让进程保持存活，避免系统把无障碍服务一起回收。另有独立的**后台常驻**开关，跑同一个服务但不显示胶囊。

### 长期记忆、预设、凭据

- **长期记忆** —— 模型跨对话保留的事实，可在 设置 → 长期记忆 查看与编辑，由模型通过 `memory.update` 写入
- **预设** —— 提前交代工作环境与背景（设置 → 预设）
- **凭据** —— 模型通过 `vault.fill` 使用，不会出现在聊天记录里

### 定时任务、MCP、QQ 机器人

- **定时任务** —— 到点自动执行一条提示词（可一次性或重复），列表在 设置 → 定时任务
- **MCP 服务器** —— 通过 HTTP 接入外部工具服务器（设置 → MCP 服务器），工具以 `mcp.*` 暴露
- **QQ 机器人** —— 接入官方 QQ 机器人（WebSocket 协议），绑定与设置在 设置 → QQ 机器人

### 数据、外观、日志

- **数据管理** —— 导入 / 导出对话记录、清空历史；**设置备份**可导出 / 导入
- **外观** —— 深色 / 浅色 / 跟随系统，切换时以圆形扩散过渡；**字体大小**独立页面：预览气泡与两段文字随滑块实时缩放，7 档滑块（支持跟随系统）
- **运行日志** —— 所有操作都有记录（请求、HTTP 状态、响应摘要、工具调用与结果、错误），在 设置 → 关于 → 运行日志 里可查看、清空、导出。崩溃会留下标记，下次启动提示“上次可能遇到了问题”，提供查看日志与导出日志。日志同时镜像到 `Download/DShAndroid/dshandroid-run.log`，应用卡死也能拿到。
- 界面语言：简体中文、English、日本語 等（设置 → 语言）

### 插件

两类插件共用同一目录 `/sdcard/DShAndroid/plugins/`，靠入口文件区分。

#### 声明式 HTTP 插件

放一个 `plugin.json` 即可接入任意 HTTP 接口，不需要写代码：

```json
{
  "id": "weather",
  "name": "天气",
  "version": "1.0.0",
  "baseUrl": "https://api.example.com",
  "headers": { "Authorization": "Bearer ${TOKEN}" },
  "secrets": { "TOKEN": "你的密钥" },
  "tools": [{
    "name": "weather.now",
    "description": "查询城市当前天气",
    "parameters": {
      "type": "object",
      "properties": { "city": { "type": "string" } },
      "required": ["city"]
    },
    "request": { "method": "GET", "url": "/v1/now?city={city}", "resultPath": "data.temperature" }
  }]
}
```

- 占位符：`{参数}` 做 URL 编码、`{参数|raw}` 原样、`{参数|json}` JSON 转义
- 密钥：`${NAME}` 从 `secrets` 取，header 与 url 都可用
- `resultPath` 支持 `a.b` 与 `list[0].name`，只把需要的字段交给模型
- 允许 http/https；响应最多读 512KB、交给模型前截到 2 万字符

#### DSH 兼容插件

支持 DeepSeek Harness 的工具类插件：

```js
import { defineTool } from '@deepseek-ai/dsh-tools'

export function apply(ctx) {
  ctx.tools.register(defineTool({
    name: 'greet',
    description: 'Greet someone by name.',
    parameters: { name: { type: 'string', required: true } },
    async execute(args) { return `Hello, ${args.name}!` },
  }))
}
```

已实现的扩展点：

| 扩展点 | 说明 |
|---|---|
| `ctx.tools.register` | 注册工具 |
| `ctx.on(name, fn)` | 事件订阅：`turn/start`、`tool/call`、`tool/result`、`message` |
| `ctx.command(name, desc, fn)` | 输入框以 `/名字 参数` 触发，支持异步 |
| `ctx.service` / `ctx.get` | 同进程服务注册表，插件间共享 |
| `fs` / `path` / `os` / `process` / `util` / `url` / `crypto` | 兼容层，文件访问限制在插件自身数据目录 |

执行在系统 WebView 中进行，原生支持 `async / await` 与 `fetch`。TypeScript 类型标注与 ESM 语法在装载前自动改写。

未实现的能力不会让插件崩溃：未知模块返回宽松占位对象，`apply()` 中途异常会保留已注册的工具。

**界面类插件（`ctx.slots` / `ctx.client` / `ctx.render`）无法使用**：DSH 的客户端插件是 React 组件，渲染在它的前端里，Android 侧没有对应的组件树可以挂载。

#### 插件市场

设置 → 插件 → 打开插件市场，数据来自 dshmarket 的开源索引，可直接搜索并一键安装：自动下载、解包到插件目录、立即重载。索引会精简后缓存在磁盘并按每页 20 条分页，顶栏 **刷新** 可手动重新拉取。

---

## 安装

从 [Releases](../../releases/latest) 下载 APK。要求 Android 6.0（API 23）及以上。

> 无障碍的手势派发需要 Android 7.0+；更低版本上点击会退化为节点级操作，对部分自定义控件无效。

### 配置

设置 → 接口与密钥 → ＋ 添加 AI 服务商：选一个预设（或自定义），填好 API Key 保存。模型列表会自动从接口读取，之后在聊天页的模型弹层里选择。

---

## 从源码构建

### 为什么不用 Gradle

整个工程约 120 个 Java 文件、零第三方依赖，用不上 Gradle 的依赖解析与增量构建；而 Gradle 需要联网下载发行版、占用数百 MB。这里用 javac + d8 + 自写的 AXML/ARSC 打包器，几十秒出包。

### 依赖

```sh
# 1. android.jar（编译期 API 存根，不参与打包）
#    从 Android SDK 取：$ANDROID_HOME/platforms/android-29/android.jar

# 2. r8.jar（内含 d8，用于 dex 转换）

# 3. apksigner.jar（仅构建签名包时需要）

# 4. org.json（仅跑单元测试时需要）
curl -Lo deps/json.jar https://repo1.maven.org/maven2/org/json/json/20231013/json-20231013.jar
```

### 构建

```sh
# 未签名（调试用）
ANDROID_JAR=/path/to/android.jar sh build.sh

# 签名（自备 keystore）
ANDROID_JAR=/path/to/android.jar \
R8_JAR=deps/r8.jar \
APKSIGNER_JAR=/path/to/apksigner.jar \
KEYSTORE=/path/to/release.p12 KS_ALIAS=youralias \
STORE_PASS_FILE=/path/to/pass.txt \
sh build.sh
```

几样随包文件作为 native 库打进安装包，由系统解包到 lib 目录（清单里设置了 `extractNativeLibs=true`）：`libbusybox.so`（兜底用的 shell）、`libproot.so` 与 `libproot-loader.so` / `libproot-loader32.so`，以及它依赖的 `libtalloc.so` / `libandroid-shmem.so`。Alpine minirootfs 放在 `app/assets/alpine-rootfs.tar.gz`，首次启动时解压到应用私有目录。

### 测试

```sh
sh test/run.sh
```

约 550 项纯 JVM 测试，不需要设备：上下文压缩、版本比较、发布挑选、插件解析与装载、tar.gz 解包、推理等级映射、对话结构、配置档案、密钥存储、模型缓存、历史压缩等。

---

## 项目结构

```
app/src/com/dsh/android/
├── a11y/        无障碍服务、状态检测、权限引导
├── boot/        定时任务的开机 / 定时广播接收器
├── kernel/      常量、会话与档案存储、长期记忆、凭据、定时任务、MCP、QQ 机器人、日志、更新
├── llm/         模型客户端（Chat Completions + Responses API）、Agent 循环、上下文压缩
├── market/      插件市场索引（含磁盘缓存）与安装
├── plugins/     插件模型、扫描、内置 fs/web/a11y 工具、JS 运行时（含 Node 兼容层）
├── service/     前台服务（悬浮窗、自动任务、QQ 机器人）
├── tools/       工具注册表、执行器、shell 引擎（Alpine/PRoot 沙箱，busybox 兜底）
└── ui/          界面：聊天、设置、市场、终端、浏览器、自绘组件
app/assets/      Alpine minirootfs、插件引导脚本
app/libs/        随包的 busybox 与 PRoot 库（arm64）
tools/           手写构建链（AXML / ARSC / 打包）
test/            纯 JVM 测试
```

---

## 已知限制

- 界面类 DSH 插件无法运行（缺前端渲染体系）
- `child_process`、`net`、`dgram`、`worker_threads` 等 Node 能力不可用
- 终端没有真正的 root，也不是 Play 商店那套包 —— 它是 Alpine PRoot 沙箱，包从 `apk` 来
- 无障碍权限必须由用户在系统设置里手动开启一次
- 目标 SDK 29，未适配 Android 12+ 的精确通知权限等新约束

---

## 许可

MIT。见 [LICENSE](LICENSE)。

滑块视觉参数参考了 [dsh-effort-switcher](https://github.com/lemonorangeapple/dsh-effort-switcher)；
并发工具调度、请求重试与压缩重试的思路参考了 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness)（MIT）。
本仓库不包含这两个项目的源代码。
