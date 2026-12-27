# Codex UI 原生 Android 应用：功能规格与开发任务

> 本文件是原生 APK 的唯一产品规格和任务状态文件。新的开发会话先阅读本文件，再继续工作。

## 产品边界

目标是把 `codex-ui` 改造成原生 Android 应用，但应用只负责提供稳定的聊天界面和通用插件能力：

```text
原生 Android UI
        ↓ WebSocket / JSON-RPC
现有 server.mjs
        ↓ stdio JSON-RPC
codex app-server
```

第一阶段继续使用现有 `server.mjs`，不把 Codex 进程直接打进 APK。

应用**不应该硬编码**以下工作流：

- 每个代理必须运行多少轮
- 什么时候创建新会话
- 助手和子代理如何分组
- 什么时候归档或切换会话
- 如何处理某个具体渠道的轮次限制

这些都应由用户编写的插件脚本通过条件判断和动作 API 自由控制。

## 插件能力是核心需求

插件系统必须能读取实时上下文，并调用受控动作。用户可以据此自己实现自动交接、轮数统计、错误处理、会话轮换、Token 预警或任意其他逻辑。

### 可读取的上下文

```text
ctx.threadId
ctx.turnId
ctx.model
ctx.effort
ctx.cwd
ctx.busy

ctx.window
ctx.used
ctx.free
ctx.usedPercent
ctx.usedTotal
ctx.output
ctx.cached
ctx.turns

ctx.lastError
ctx.lastAgentText
ctx.models
ctx.event
```

所有上下文都必须来自真实 app-server 状态，不得由 UI 猜测。

### 可调用的动作

```js
await api.send(text, opts)
await api.wait(method, timeoutMs)
await api.newThread(opts)
await api.archive(threadId)
await api.remove(threadId)
await api.interrupt()
await api.list(opts)
await api.read(threadId)
await api.call(method, params)

api.log(message)
api.toast(message)
await api.sleep(ms)
api.get(key)
api.set(key, value)
api.stop()
api.round(n, digits)
api.min(...)
api.max(...)
api.abs(n)
api.floor(n)
api.json(value)
api.now()
```

`api.call` 必须使用白名单，只允许会话、回合、模型、用量等必要方法。不得开放任意 shell、文件系统、鉴权或配置写入。

### 插件触发器

至少支持：

```text
manual
turn/started
turn/completed
thread/started
thread/tokenUsage/updated
item/completed
error
```

插件可启用、停用、编辑、手动运行、停止、删除和恢复内置示例。

### 插件运行安全

- 不使用 `eval`、`Function` 或任意网页对象访问
- 禁止访问 `window`、`document`、`fetch`、原型链
- 限制循环次数、解释步骤、执行时间
- 禁止未声明的异步调用
- 一个插件失败不能破坏事件流
- `api.send` 等真实动作必须明确记录日志

## 推荐实现结构

```text
android/app/src/main/java/dev/codexui/
  transport/
    CodexWebSocketClient.kt
    JsonRpc.kt
  domain/
    CodexEvent.kt
    ConversationState.kt
    PluginContext.kt
  state/
    CodexReducer.kt
    CodexViewModel.kt
  plugin/
    PluginDefinition.kt
    PluginRuntime.kt
    PluginStore.kt
  ui/
    conversation/
    composer/
    approval/
    settings/
    plugin/
```

推荐技术：

- Kotlin
- Jetpack Compose + Material 3
- OkHttp WebSocket
- `kotlinx.serialization`
- `StateFlow` + reducer
- 对话列表使用稳定 item ID；优先评估 `LazyColumn`

## 任务总表

状态值：

- `[ ]` 未开始
- `[~]` 进行中
- `[x]` 已完成并通过验收
- `[!]` 被阻塞

| ID | 模块 | 依赖 | 状态 | 交付物 |
|---|---|---|---|---|
| N0 | 原生架构和库选型 | 无 | [x] | 架构说明 |
| N1 | Android 原生 Compose 工程壳 | N0 | [ ] | 原生入口、主题、构建 |
| N2 | WebSocket + JSON-RPC 客户端 | N0 | [ ] | `transport/*` |
| N3 | 事件模型与状态 Reducer | N2 | [ ] | `domain/*`、`state/*` |
| N4 | 高性能会话列表 | N1、N3 | [ ] | `ui/conversation/*` |
| N5 | 输入框和回合控制 | N2、N3 | [ ] | `ui/composer/*` |
| N6 | 审批和用户输入 | N2、N3 | [ ] | `ui/approval/*` |
| N7 | 模型、设置、Token 用量 | N2、N3 | [ ] | `ui/settings/*` |
| N8 | 原生插件系统 | N2、N3、N7 | [ ] | `plugin/*`、编辑器、存储 |
| N9 | 插件与会话测试 | N1–N8 | [ ] | 单测、仪器测试、性能测试 |
| N10 | CI、APK 发布、文档 | N1–N9 | [ ] | GitHub Actions、APK、README |

## 任务验收重点

### N1–N7：基础应用

- APK 不依赖 WebView
- 可以连接 `http://127.0.0.1:8787`
- 能显示流式回复、reasoning、工具调用和审批
- 能发送、插话、中断和新建会话
- 能选择模型和推理强度

### N8：插件系统

- 可编辑和保存插件代码
- 可手动运行插件
- 可按 app-server 事件触发插件
- 可读取上面的 `ctx.*`
- 可调用上面的 `api.*`
- 插件可以实现条件分支、循环、函数和异步动作
- 插件可以自行决定何时 `api.newThread()`
- 插件可以自行实现轮数限制、会话交接和错误策略
- 插件沙箱和白名单测试通过

下面的逻辑应该由插件实现，而不是写死在 APK：

```js
if (ctx.turns >= 90 || ctx.free < 30000) {
  var old = ctx.threadId;
  await api.send("总结当前进度，供下一个会话接手");
  await api.wait("turn/completed", 180000);
  var next = await api.newThread({});
  await api.archive(old);
  await api.send("接手上一会话的总结", { threadId: next });
}
```

## 开发协作规则

开发过程不要求固定两轮、十五轮或任何其他轮数。开发者可以按实际复杂度工作，任务完成即可。

每个完成任务的模型只需要：

1. 把本文件任务总表中的状态改为 `[x]`。
2. 在“变更日志”追加一行。
3. 记录测试命令和结果。
4. 如果任务未完成，保留 `[~]` 或 `[!]`，并写明下一步。

推荐每个任务使用独立分支或 worktree，但这属于开发流程，不是 APK 功能要求。

## 交接状态

如果总控会话被替换，新的会话只需：

1. 阅读本文件。
2. 查看任务总表。
3. 查看 Git 状态和最近提交。
4. 继续第一个未完成或被阻塞的任务。

不需要恢复旧聊天记录，也不需要维持旧会话在线。

## 当前状态

- 当前阶段：原生应用规格已确定
- N0：已完成
- N1–N10：待开发
- 下一步：开始 N1、N2、N3
- 当前阻塞：无

## 变更日志

- 2026-12-27：建立原生 APK 功能规格和模块任务表。
- 2026-12-27：明确插件能力是核心需求；移除固定轮次和会话编排要求，改由用户插件脚本自行控制。

