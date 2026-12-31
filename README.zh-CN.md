# Codex UI

[English](README.md) · [简体中文](README.zh-CN.md) · [Русский](README.ru.md)

Codex app-server 的网页前端，外加一个沙箱脚本引擎：脚本能读取对话里的实时数值、
按条件分支、再对 app-server 执行动作。不需要 TUI 或无障碍权限。网页端使用
Node 桥，原生 Compose 客户端的直连版正在开发中。

为 Android 上的 Termux 而写，但任何能跑 Node 的地方都能用。

```text
浏览器 ── WebSocket ── server.mjs ── stdio JSON-RPC ── codex app-server
                       （静态文件）                  （PATH 里真正的 codex）
```

## 功能

- 渲染结构化事件流：思考、模型回复、工具调用、审批、增量文本；刷新页面会回放最近事件。
- 模型与推理档位选择器来自 `model/list`，因此发给上游的档位一定是该模型接受的。
- 新建会话、向进行中的回合插话、中断、Token 用量。
- **脚本引擎**（设置 → 脚本引擎）：用 JS 子集写小脚本，读 `ctx.*` 数值、调 `api.*`
  动作，可手动运行，也可由 app-server 事件触发（`turn/completed`、`error`、
  `thread/tokenUsage/updated` 等）。

## 脚本引擎

脚本跑在自写的 AST 解释器里——没有 `eval`、没有 `Function`，读不到 `window`、
`document`、`fetch`，也爬不了原型链。循环上限 2 万次、步数上限 50 万步。异步宿主
调用由生成器驱动器等待，所以 `await api.send(...)` 写起来自然，却不放开真实 JS。

可读取的数值（全部来自真实 app-server 事件）：

| 名称 | 含义 |
|---|---|
| `ctx.window` | 模型上下文总量（`modelContextWindow`） |
| `ctx.used` | 最近一轮输入 token（含缓存） |
| `ctx.free` | `window - used` |
| `ctx.usedPercent` | 已用百分比 |
| `ctx.usedTotal` | 本会话累计 token |
| `ctx.output` / `ctx.cached` | 输出 / 缓存命中 token |
| `ctx.turns` | 本会话已完成轮数 |
| `ctx.threadId` `ctx.turnId` `ctx.model` `ctx.effort` `ctx.cwd` `ctx.busy` | 会话状态 |
| `ctx.lastError` | 最近一次上游错误（`message`、`additionalDetails`） |
| `ctx.lastAgentText` | 最近一条模型回复正文 |
| `ctx.event` | 触发本次脚本的原始事件 |

可用动作：

```js
await api.send(text, opts)      // 在当前/指定会话发一轮
await api.wait(method, ms)      // 等一个事件，如 turn/completed
await api.newThread(opts)     // 新建会话并把视图切过去
await api.archive(id?)        // 归档会话
await api.remove(id)          // 删除会话
await api.list(opts)          // 列会话（id/name/preview/cwd）
await api.read(id?)           // 会话元信息
await api.interrupt()         // 中断当前回合
await api.call(method, params) // 白名单 RPC：thread/*、turn/*、model/list、用量
api.log(msg) / api.toast(msg)  // 运行日志 / 页面提示
api.get(k) / api.set(k, v)     // 脚本多次运行之间共享的值
api.round / min / max / abs / floor / json / now / stop
```

`api.call` 会拒绝任何写配置、动文件系统、跑 shell、改鉴权的方法。

内置脚本：上下文体检、自动交接（默认关闭——它会真的新建会话并归档旧会话）、
429/503/调用上限的错误翻译、轮数统计。

示例——窗口快满时交接到新会话：

```js
var threshold = 30000;
if (ctx.window == null) return null;
if (ctx.free > threshold) return ctx.free;

var old = ctx.threadId;
await api.send("把当前进度、已做的决定、未完成项写成一份简短交接说明。");
await api.wait("turn/completed", 180000);
var summary = ctx.lastAgentText;

var next = await api.newThread({});
await api.archive(old);
await api.send("接手这份交接说明：\n" + summary, { threadId: next });
```

## 运行网页端（Node 桥）

```sh
npm install
npm start            # http://127.0.0.1:8787
```

环境变量：

| 变量 | 默认 | 含义 |
|---|---|---|
| `PORT` | `8787` | HTTP/WS 端口 |
| `HOST` | `127.0.0.1` | 绑定地址 |
| `CODEX_BIN` | `codex` | codex 可执行文件 |
| `CODEX_CWD` | `$HOME` | app-server 的工作目录 |

桥自己拉起 `codex app-server --stdio`，不会附着到正在跑的 TUI。一个 app-server
只接受一次 `initialize`，所以多个独立客户端应共用这个桥，而不是各自再起一个。

## Android APK

**与原版并行安装：** 解压 CI 的 `codex-ui-preview`，先运行 `sha256sum -c SHA256SUMS`，
只安装 `codex-ui-preview.apk`（本分支为 Codex UI Perf，`dev.codexui.preview.perf`）。
原版和之前的 Codex UI Preview、Layout、Settings、Chat 均可保留，各版数据独立。
`codex-ui-preview-test.apk` 仅供仪器测试，必须与应用来自同一次构建。
不同 CI 构建可能使用不同调试签名；不能直接覆盖时不要卸载有数据的应用。

**菜单：** 点左上角打开自适应方格，点遮罩或按返回关闭。小窗或大字会减少列数，入口多时可滚动。插件编辑页可分别勾选「侧栏」「设置首页」，保存并启用后显示同名快捷入口。点入口只打开对应脚本，核对后再点「运行」；取消勾选并保存即可移除。

**聊天试用：** 顶栏显示会话标题、连接状态、模型、推理强度、上下文占用与执行状态。点回复下方左侧摘要展开推理、命令和文件变更，右侧复制整条 Markdown 原文；代码块右上角只复制代码。历史中长按标题开启多选，点返回退出多选。

「命令 ×5 · 1 项失败」表示五条命令中有一条失败，其他命令可能仍在执行。展开可查看每项的最新结果。只有后端明确报告回合失败或中断时，摘要才会另列「回合失败」或「回合已中断」。

展开过程后，点「查看输出」右侧的复制图标可单独复制该条工具输出，不必展开日志。若提示输出过长，显示和复制的都只是保留的末尾部分。

**设置：** 首页可选模型和推理强度、查看会话用量。「显示与布局」可离线切换 Markdown 与原文、调整全局和局部比例，点保存应用。「连接管理」「脚本与插件」分别进入二级页；审批与沙箱尚不能修改。

**先核对版本。** `109d9c5` 的桥接版 APK 仍须按上面的网页端步骤启动 `npm start`，
使用 `http://127.0.0.1:8787`。仅更换地址不能让旧 APK 直连。

`android/` 的**直连开发版**通过 OkHttp WebSocket 连接同机 Termux，无需 `server.mjs`。
CLI `0.178.0` 的隔离握手、JVM 测试及 APK 构建已在 `aaa8199` 通过；
这不是同机真机验收。WebSocket 协议仍属实验性，其他版本须重新验证。

1. 在 Termux 进入目标工作目录，手动启动后端：`codex app-server --listen ws://127.0.0.1:8787`
2. 安装对应提交的 CI 产物 `codex-ui-android.apk`，打开后保持默认
   `ws://127.0.0.1:8787`，点连接。旧 HTTP 或 `/ws` 地址须先确认迁移；握手成功才保存地址。
   如果启用了 capability-token 鉴权，在连接栏输入令牌；它只通过
   `Authorization: Bearer` 握手头发送，不会持久化。
3. 在左上角菜单选择「对话列表」恢复会话，或点「新建对话」。在「设置」选择模型和推理强度。
   回复中发送文本可插话，留空时点停止可中断。命令和文件审批、工具提问会单独弹出。
   按返回收起审批不会提交决定，点待处理提示可重新打开。

上述无鉴权命令仅供联调；其他本机应用也可能访问回环端口。日常使用可在启动命令后添加
`--ws-auth capability-token --ws-token-file /absolute/path/to/token`，在 APK 单独输入
该文件中的令牌，不要放进 URL。鉴权失败不匿名重试；可在「菜单 → 连接管理」断开连接。
若同时使用网页端，另开终端运行 `PORT=8788 npm start`，浏览器打开
`http://127.0.0.1:8788`。APK 仍用 `8787`，不会自动回退到旧桥。
临时断线时，前台最多重试 6 次，只恢复该地址上最近确认的会话；
发送结果未知时，请先核对历史，应用不会自动重发。

APK 的「菜单 → 插件」也提供同一套插件契约：插件保存在应用偏好设置中，可编辑、手动运行，
并按 app-server 事件触发。原生侧使用 Kotlin 数据沙箱解释器，不依赖 WebView，
也没有 `eval`、反射或任意网络/文件系统权限。网页桥启动后可在
`http://127.0.0.1:8787/native-preview.html` 查看早期布局静态示意，实际界面以 APK 为准。

解压 CI 的 `codex-ui-apk` 后，在同一目录执行 `sha256sum -c codex-ui-android.apk.sha256`。
`android-compose-device` 在 Android 14 模拟器内用模拟 WebSocket 运行 `connectedPerformanceAndroidTest`。
真机验收状态及构建记录见[协调文档](docs/NATIVE_REWRITE_COORDINATION.md)。

## 测试

```sh
npm test
```

- `tests/engine.test.mjs` —— 30 条解释器用例，含沙箱拒绝（`eval`、`fetch`、
  原型访问、宿主写入）与死循环保护。
- `tests/ui.smoke.mjs` —— 16 条设置页无头 DOM 用例：渲染、编辑、语法反馈、
  持久化、运行、启用开关、删除、恢复内置。
- `android/app/src/test/.../PluginRuntimeTest.kt` —— 原生插件的分支、循环、
  函数、异步动作和停止保护。

## 发行

推送到 `main`、PR 和 `v*` 标签会触发完整验证，构建网页 ZIP 和 APK，附 SHA-256。
只有标签构建会将产物挂到 Release。

开发分支 `dev` 的手动工作流默认只跑 JVM 单测。勾选 `quick_ui` 可加跑模拟器功能回归，
保留日志折叠、流式完整性和明暗截图检查，略过三项耗时采样，不提供安装包。
`full_validation` 和 `compare_performance` 均优先于快验，需另行确认。

## 安全

桥默认只绑回环。不要在无认证反向代理的情况下暴露到 `0.0.0.0`：能连上 WebSocket
的人就能驱动你的 Codex。脚本有沙箱，但 `api.send` 仍然会花真 token。

## 许可

MIT
