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
| N1 | Android 原生 Compose 工程壳 | N0 | [~] | 原生入口、主题、构建 |
| N2 | WebSocket + JSON-RPC 客户端 | N0 | [~] | `transport/*` |
| N3 | 事件模型与状态 Reducer | N2 | [~] | `domain/*`、`state/*` |
| N4 | 高性能会话列表 | N1、N3 | [~] | `ui/conversation/*` |
| N5 | 输入框和回合控制 | N2、N3 | [~] | `ui/composer/*` |
| N6 | 审批和用户输入 | N2、N3 | [~] | `ui/approval/*` |
| N7 | 模型、设置、Token 用量 | N2、N3 | [~] | `ui/settings/*` |
| N8 | 原生插件系统 | N2、N3、N7 | [~] | `plugin/*`、编辑器、存储、事件触发 |
| N9 | 插件与会话测试 | N1–N8 | [~] | 会话、请求和插件 JVM 单测已写；仪器与性能测试待补 |
| N10 | CI、APK 发布、文档 | N1–N9 | [~] | 已更新 CI 与三语 README，APK 待构建验收 |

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
本项目不在本地执行 Android/Node 重任务；Gradle、APK、仪器测试和集成实验统一交给 CI。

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

- 当前阶段：原生插件系统待 CI 验收
- N0：已完成
- N1–N7：工作区已有原生对话、历史恢复、审批/用户提问、模型设置和用量显示。静态预览仅保留早期布局，不代表当前 APK。
- N8：已实现工作区版本：Kotlin 数据沙箱解释器、SharedPreferences 插件存储、
  设置页编辑/运行/停止/删除/恢复、手动与 app-server 事件触发，以及会话/回合/
  模型/用量白名单动作。仍待 CI 编译和真机验收，网页端测试不替代原生验收。
- N9、N10：已新增回归用例并接入 CI，尚未执行。工作区含未跟踪的 Kotlin 源码和 `tests/fixtures/app-server`，提交时需一同纳入。
- 下一步：通过 PR 或获授权的推送触发 CI；检查 `android-native-apk` 与 `test-and-package`。通过后在 CI 验证连接、会话切换、流式回复、插话/中断、表单和模型选择，按模块验收后再标 `[x]`。
- 当前阻塞：本环境无 JDK、Gradle、Node、npm；`gh run list` 查询返回 EOF，未取得本轮 CI 结果。

### 本轮检查（2026-12-27）

- `git diff --check` 通过。用 Python `ElementTree`、`yaml.safe_load` 和 `json.loads` 解析清单、主题、工作流与测试 JSON，均通过；Kotlin 源码的括号、字符串边界和项目内导入名称静态检查通过。这些检查不替代编译。
- 本轮补强桥接 JSON-RPC 数字/字符串请求 ID 的统一匹配、原生 `thread/list` 直接数组响应兼容，以及 `ctx.models`/事件 JSON 的嵌套只读保护；桥接回归夹具新增数字 ID 响应路径。编译与运行结果仍待 CI。
- 待 CI：在 `android/` 运行 `gradle testDebugUnitTest assembleDebug --no-daemon`（当前 15 个 JVM 测试），仓库根目录运行 `node --test tests/bridge.test.mjs`（模拟 stdio，无真实模型调用）及原有网页测试。

## 变更日志

- 2026-12-27：建立原生 APK 功能规格和模块任务表。
- 2026-12-27：明确插件能力是核心需求；移除固定轮次和会话编排要求，改由用户插件脚本自行控制。
- 2026-12-27：开始 N1–N3：替换 WebView 为 Compose 原生入口；加入 OkHttp WebSocket/桥接 JSON-RPC；加入事件模型、ConversationState、PluginContext 和纯 reducer；补充无圆角、无阴影的扁平主题与 JVM 单测。
- 2026-12-27：开始 N4：加入 `thread/list`、`thread/resume` 和稳定 ID 的 `LazyColumn` 会话列表。
- 2026-12-27：推进 N5–N7：原生 Composer 支持发送/插话/中断；审批请求显示允许/拒绝；模型、推理强度和 Token 用量接入真实 app-server 数据。
- 2026-12-27：新增 `public/native-preview.html`，用静态网页 1:1 展示原生界面的扁平方形布局，便于在 CI 产物或桥服务中做视觉检查。
- 2026-12-27：推进 N1–N7：修正 Compose 形状类型与序列化库版本；桥按进程共享初始化、只回放待处理请求；原生客户端隔离旧连接和后台会话，支持按消息 ID 合并增量、恢复历史、工具输出、用户输入表单和设置页。
- 2026-12-27：启动 N9、N10 的会话测试与构建验证部分，新增 7 个 JVM 用例和 1 个桥接集成用例，更新 CI 与三语 README；结果待 CI。
- 2026-12-27：推进 N8：加入原生插件定义与偏好设置存储、受限 Kotlin 脚本解释器、
  `ctx.*`/`api.*` 契约、事件触发和设置页编辑器；新增原生插件运行时单测。待 CI 编译与真机验收。
- 2026-12-27：收紧 reducer 的回合完成边界，避免无活动回合的回放事件虚增轮数；
  原生模型列表兼容数组与 `data`/`models` 包装，并处理桥的 `pending` 状态；
  新增无作用域完成事件回归测试；桥地址现在持久化在应用偏好设置中。
  静态检查通过，仍待 CI 编译。
- 2026-12-27：补强桥接请求 ID 的数字/字符串兼容；原生会话列表兼容直接数组响应；
  插件上下文的模型列表和事件 JSON 改为嵌套只读；桥接夹具新增数字 ID 响应回归路径。

