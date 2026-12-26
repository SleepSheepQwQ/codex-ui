# Codex UI

[English](README.md) · [简体中文](README.zh-CN.md) · [Русский](README.ru.md)

Codex app-server 的网页前端，外加一个沙箱脚本引擎：脚本能读取对话里的实时数值、
按条件分支、再对 app-server 执行动作。不需要 TUI，不需要无障碍权限，没有原生模块。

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

## 运行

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

`android/` 是一个极薄的 WebView 壳（无 AndroidX、不内置服务端）。它渲染同一部手机
Termux 里运行的桥：

1. Termux 里：`cd ~/codex-ui && npm start`
2. 安装 Release 里的 `codex-ui-android.apk`，打开后保持默认
   `http://127.0.0.1:8787`，点连接。

APK 由 CI 构建（`gradle assembleDebug`），手机上不编译任何 Android 工程。

## 测试

```sh
npm test
```

- `tests/engine.test.mjs` —— 30 条解释器用例，含沙箱拒绝（`eval`、`fetch`、
  原型访问、宿主写入）与死循环保护。
- `tests/ui.smoke.mjs` —— 16 条设置页无头 DOM 用例：渲染、编辑、语法反馈、
  持久化、运行、启用开关、删除、恢复内置。

## 发行

GitHub Actions 每次推送都跑两套测试并打包 `codex-ui.zip`（附 `.sha256`）；
打 `v*` 标签会把它们挂到 Release。

## 安全

桥默认只绑回环。不要在无认证反向代理的情况下暴露到 `0.0.0.0`：能连上 WebSocket
的人就能驱动你的 Codex。脚本有沙箱，但 `api.send` 仍然会花真 token。

## 许可

MIT
