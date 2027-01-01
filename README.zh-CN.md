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
await api.wait(method, ms)      // 等待目标会话、回合的事件
await api.newThread(opts)     // 传 {background: true} 可新建而不切页
await api.archive(id?)        // 归档会话
await api.remove(id)          // 删除会话
await api.list(opts)          // 列会话（id/name/preview/cwd）
await api.read(id?)           // 会话元信息
await api.interrupt(id?)      // 中断绑定/指定会话的当前回合
await api.call(method, params) // 白名单 RPC：thread/*、turn/*、model/list、用量
api.log(msg) / api.toast(msg)  // 运行日志 / 页面提示
api.get(k) / api.set(k, v)     // 脚本多次运行之间共享的值
api.round / min / max / abs / floor / json / now / stop
```

`api.call` 会拒绝任何写配置、动文件系统、跑 shell、改鉴权的方法。

网页端和 Android 原生端每次脚本运行独立绑定会话，`api.newThread` 和 `api.send` 会更新该次运行的目标，切页不会重定向它。
`api.wait` 可以接收先于发送结果到达的事件，断线会取消等待。网页端保留最近 512 条实时通知及额外 512 条完成回执；原生端保留最近 512 条通知及其完成文本快照。
原生端只监控本连接内已打开核对或创建的会话，支持按会话并行运行同一插件；发送结果未知时禁止自动重发，须先打开目标会话核对。
原生端普通发送与插件发送共用逐会话锁，发送中或结果未核对时不能通过插件或列表移除该会话。
原生端事件监控不依赖当前页面，但自动触发及改变会话的动作仍要求应用在前台；断线重建和完整重复事件去重尚待验收。
插件的 `api.get/set` 仍按插件共享，按任务隔离和持久化留给 M3。

历史回放不触发脚本。网页端缓存最多 16 个会话的渲染结果，按最近 1,024 个桥接事件 ID 去重；刷新仅收到桥最近 120 条通知，不等于完整历史恢复，旧桥没有事件 ID 时不保证增量幂等。
`background` 只表示不切页，关闭浏览器后脚本不会继续执行，Android 也尚未实现独立后台执行（M4）。已经保存的自定义脚本不会自动改写。

内置脚本：上下文体检、自动交接（默认关闭——它会真的新建会话并归档旧会话）、
429/503/调用上限的错误翻译、轮数统计。

示例——窗口快满时交接到新会话：

```js
var threshold = 30000;
if (ctx.window == null) return null;
if (ctx.free > threshold) return ctx.free;

var old = ctx.threadId;
await api.send("把当前进度、已做的决定、未完成项写成一份简短交接说明。");
var done = await api.wait("turn/completed", 180000);
var terminal = done.params || done; // 原生端返回 {method, params}，网页端返回 params
var summary = ctx.lastAgentText;
if (!summary || terminal.turn.error || terminal.turn.status != "completed") return null;

var next = await api.newThread({});
await api.send("接手这份交接说明：\n" + summary, { threadId: next });
var resumed = await api.wait("turn/completed", 180000);
var takeover = resumed.params || resumed;
if (takeover.turn.status == "completed" && !takeover.turn.error && ctx.lastAgentText) {
  await api.archive(old);
}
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

**与原版并行安装：** [1.1.29-preview 试用包与校验值](docs/NATIVE_REWRITE_COORDINATION.md#当前试用包)。解压 CI 的 `codex-ui-preview`，运行 `sha256sum -c SHA256SUMS`，
只安装 `codex-ui-preview.apk`。本轮为 Codex UI Instant（`dev.codexui.preview.instant`），
可与原版、Codex UI Preview、Layout、Demo 和 Markdown 共存，各自保存数据。
`codex-ui-preview-test.apk` 仅供仪器测试，必须与应用来自同一次构建。
不同 CI 构建可能使用不同调试签名；不能直接覆盖时不要卸载有数据的应用。

**先试一轮，不用配置后端：** 在未连接的首页点「离线体验」。点「暂停」，展开「命令 → 查看输出」，再点「继续」。出现「文件变更」时，它排在「命令」左侧。点「文件变更」只切换这一段，右侧箭头控制全部。按返回退出，首页草稿仍在。示例为本地回放，不发送消息、不执行命令、不调用插件，不写入会话历史。

**试 Markdown：** 点离线体验右上角的列表图标，选「Markdown · 代码与表格」。代码和宽表格可分别横滑，点复制图标可复制整条回复原文或单个代码块。真实对话、历史和只读预览也默认排版 Codex 回复；用户消息和工具输出保留原文。到「显示与布局」取消「渲染 Markdown」并保存即可切回原文。外部网页须确认完整地址才会打开，图片只显示替代文字。

示例列表共 200 项，可长按标题跨区多选。点「失败示例」可检查收起过程条后的失败提示。示例只有预览和选择，不提供真实的删除、归档或会话配置。

**布局试用：** 点左上角菜单打开抽屉。离线时也能进入「设置 → 显示与布局」调整全局比例或单个元素，点保存应用。点遮罩或按返回关闭抽屉，打开菜单本身不会连接或新建对话。回复下的窄条可展开推理、命令和文件变更。在「对话列表」长按标题开启多选，按返回退出多选。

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
`android-compose-device` 在模拟器内用模拟 WebSocket 运行 `connectedDebugAndroidTest`。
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

GitHub Actions 在推送到 `main`、PR、手动触发和 `v*` 标签时构建网页 ZIP 和调试 APK，
附 SHA-256。只有标签构建会将产物挂到 Release。

## 安全

桥默认只绑回环。不要在无认证反向代理的情况下暴露到 `0.0.0.0`：能连上 WebSocket
的人就能驱动你的 Codex。脚本有沙箱，但 `api.send` 仍然会花真 token。

## 许可

MIT
