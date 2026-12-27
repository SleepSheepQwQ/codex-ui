# Codex UI 原生 Android 重写：会话池协作指南

> 这是本项目的唯一协作入口。任何新的总控会话、独立 Worker 会话或接手本项目的模型，都必须先阅读本文件，再开始工作。

## 目标

把现有 `codex-ui` 从 WebView 壳逐步重写为原生 Android 应用，同时保留现有 `server.mjs` 桥接协议，确保网页端仍然可用。

第一阶段的边界：

```text
Android 原生 UI
        ↓ OkHttp WebSocket
现有 server.mjs
        ↓ stdio JSON-RPC
codex app-server
```

第一阶段不把 Codex 进程直接塞进 APK，也不重写 Node 桥。这样可以先替换 UI，再单独评估是否需要原生化桥接层。

## 强制协作规则

1. 每个 Worker 必须使用独立会话，等价于 `/new`，不能作为当前总控会话的上下文分支。
2. Worker 不得继续创建 Worker；禁止嵌套代理树。
3. 每个 Worker 只负责一个任务 ID，并使用独立 Git 分支或 worktree。
4. Worker 只能修改自己任务声明的文件范围。
5. 每个 Worker 按 15 轮工作协议执行，最后一轮必须写入交接信息。
6. 所有状态必须写回本文件；不要只把进度留在聊天记录里。
7. 任务完成后，将自己的任务标记为 `[x]`，并在“变更日志”中追加一行。
8. 如果任务未完成，必须保持 `[ ]`，在“当前阻塞”中写清楚原因和下一步。
9. 新会话接手时，先读本文件，再读对应任务的 `handoff.md`、测试日志和 Git 状态。
10. 不要为了满足轮次制造无意义改动；每一轮必须产生检查、实现、测试或交接结果。

## 会话模型

```text
Supervisor（总控会话）
├── Session A：transport / domain / state
├── Session B：Compose conversation UI
├── Session C：composer / approval / settings
└── Session D：scripting / tests / release
```

这些会话是平级、独立、可替换的。它们通过仓库文件、Git 分支和交接文档通信，不通过复制完整上下文通信。

如果平台的 `spawn_agent` 会继承父上下文或共用轮次配额，则不得把它作为最终协作机制；应改为独立的会话 ID、独立 `/new` 或独立 `thread/start`。

## 任务总表

状态值：

- `[ ]` 未开始
- `[~]` 进行中
- `[x]` 已完成并通过验收
- `[!]` 被阻塞，需要总控决策

| ID | 模块 | 依赖 | 负责会话 | 状态 | 主要交付物 |
|---|---|---|---|---|---|
| N0 | 架构、库选型、开源项目调研 | 无 | Supervisor / Research | [x] | `docs/native-architecture.md` |
| N1 | Android 原生 Compose 工程壳 | N0 | Session-A | [ ] | 原生 `MainActivity`、主题、构建 |
| N2 | WebSocket + JSON-RPC 客户端 | N0 | Session-B | [ ] | `transport/*`、重连、超时 |
| N3 | 事件模型与状态 Reducer | N2 | Session-B | [ ] | `domain/*`、`state/*` |
| N4 | 高性能会话列表 | N1、N3 | Session-C | [ ] | `ui/conversation/*` |
| N5 | 输入框与回合控制 | N2、N3 | Session-C | [ ] | `ui/composer/*` |
| N6 | 审批与用户输入 | N2、N3 | Session-C | [ ] | `ui/approval/*` |
| N7 | 模型、设置、Token 用量 | N2、N3 | Session-D | [ ] | `ui/settings/*`、`ui/model/*` |
| N8 | 脚本引擎迁移 | N2、N3、N7 | Session-D | [ ] | `scripting/*` 或 RPC 方案 |
| N9 | 测试与性能基准 | N1–N8 | Session-E | [ ] | 单测、仪器测试、benchmark |
| N10 | CI、APK 发布、文档 | N1–N9 | Session-E | [ ] | GitHub Actions、APK、README |

### N0：架构和选型

完成内容：

- 确定 Kotlin + Jetpack Compose + Material 3。
- 网络层暂定 OkHttp WebSocket。
- JSON 暂定 `kotlinx.serialization`，对未知 app-server 字段保留 `JsonElement`。
- 列表必须使用稳定 item ID；默认评估 Compose `LazyColumn`，必要时再切换 RecyclerView/Epoxy。
- 调研至少三个开源 AI 会话项目，记录流式渲染、工具卡片、审批、消息列表和状态管理方案。

验收：

- 形成架构文档。
- 写出包结构和依赖版本。
- 明确哪些接口保持与现有 `server.mjs` 兼容。

### N1：Android 原生工程壳

负责范围：

```text
android/build.gradle.kts
android/settings.gradle.kts
android/app/build.gradle.kts
android/app/src/main/java/dev/codexui/MainActivity.kt
android/app/src/main/java/dev/codexui/ui/App.kt
android/app/src/main/java/dev/codexui/ui/theme/*
```

验收：

```sh
cd android
gradle assembleDebug
```

APK 必须能显示原生 Compose 首屏、连接状态和桥地址设置入口，不得依赖 WebView。

### N2：WebSocket 与 JSON-RPC

建议包：

```text
dev.codexui.transport
```

必须支持：

```text
initialize
model/list
thread/start
turn/start
turn/steer
turn/interrupt
thread/archive
thread/delete
```

必须包含请求 ID、超时、断线重连、健康检查和连接状态流。

### N3：事件模型与 Reducer

建议类型：

```text
ConversationState
ThreadState
TurnState
MessageItem
ReasoningItem
ToolCallItem
ApprovalRequest
TokenUsage
ConnectionState
```

增量文本只能更新受影响的 item，不能每次 delta 都重建整棵消息树。

### N4：高性能会话列表

必须支持：

- 用户消息
- Agent 消息
- reasoning 折叠卡片
- command/file/MCP/web search 工具卡片
- 流式增量
- 长输出折叠
- 自动滚动到底部
- 用户上滑后暂停自动滚动
- 稳定 `key`
- 可观察的重组和滚动性能

### N5：输入框与回合控制

必须支持：

- 多行输入
- Enter 发送
- Shift+Enter 换行
- 运行中发送走 `turn/steer`
- 停止按钮调用 `turn/interrupt`
- 新建会话
- 发送错误提示

### N6：审批和用户输入

必须支持：

- 命令执行审批
- 文件修改审批
- `requestUserInput`
- 选项输入、文本输入、密码输入
- 允许、拒绝、提交
- 防止同一 request 重复响应

### N7：模型、设置和 Token

必须支持：

- `model/list`
- 模型选择
- 推理强度选择
- Token 用量
- 当前工作目录
- 当前会话状态
- 桥地址配置
- 重新连接和新建会话

### N8：脚本引擎

优先评估以下顺序：

1. 让脚本引擎继续运行在 Node bridge 中，Android 通过 RPC 调用。
2. 如果确实需要离线脚本，再评估 QuickJS Android。
3. 最后才考虑 Kotlin 重写解释器。

必须保持现有 `ctx.*` 和 `api.*` 行为兼容，不能绕过脚本白名单。

### N9：测试和性能

至少覆盖：

- JSON-RPC 请求和响应
- WebSocket 断线重连
- 事件 Reducer
- 增量消息合并
- 审批响应
- 1000 条消息滚动
- 每秒 20 次 delta
- 长文本持续流式 5 分钟
- 内存和掉帧

### N10：CI 和发布

必须提供：

- Debug APK
- Release APK
- 单元测试
- Android instrumentation test
- 性能测试结果
- APK artifact
- SHA256
- Termux 启动和连接说明

## 15 轮 Worker 协议

每个 Worker 都按以下顺序推进：

1. 确认任务和验收标准
2. 检查当前代码
3. 梳理依赖和边界
4. 提出实现方案
5. 锁定公开接口
6. 实现核心路径
7. 实现边界情况
8. 编写测试
9. 运行测试
10. 修复测试失败
11. 安全检查
12. 性能检查
13. 集成检查
14. 写入 `handoff.md`
15. 更新本文件并输出最终状态

每完成 5、10、14 轮，必须写一次 checkpoint。

## Worker 任务目录

推荐结构：

```text
.tasks/
  <task-id>/
    spec.md
    state.json
    handoff.md
    test.log
```

`state.json` 至少包含：

```json
{
  "task": "N2",
  "status": "in_progress",
  "session": "Session-B",
  "round": 7,
  "branch": "worker/n2-transport",
  "lastCheckpoint": "2026-12-27T00:00:00Z",
  "nextAction": "完成重连测试"
}
```

## 任务完成标记规则

任务完成后，Worker 必须：

1. 在本文件任务总表把自己的状态从 `[ ]` 或 `[~]` 改为 `[x]`。
2. 在“变更日志”追加一行。
3. 写入 `.tasks/<task-id>/handoff.md`。
4. 记录测试命令和结果。
5. 提交自己的分支，不直接覆盖别人的分支。

如果存在未解决问题，状态必须写成 `[!]`，不能假装完成。

## 新会话接手流程

任何新总控会话开始时，按以下顺序执行：

1. 阅读本文件。
2. 查看任务总表中 `[~]`、`[!]` 和最近修改的 `[x]`。
3. 读取对应 `.tasks/*/state.json` 和 `handoff.md`。
4. 检查 Git 分支和未提交改动。
5. 只恢复当前阻塞任务，不重新做已经标记为 `[x]` 的任务。
6. 先更新本文件的“当前总控状态”，再开始修改代码。

新会话必须能够仅依赖本文件和交接文件继续工作，不能要求恢复旧聊天上下文。

## 当前总控状态

- 当前阶段：规划完成，等待创建独立 Worker 会话
- 当前总控：待填写
- 下一步：先完成 N0 文档，再启动 N1、N2、N3
- 当前阻塞：无
- 最后更新：2026-12-27

## 变更日志

- 2026-12-27：建立原生重写任务拆解、独立会话池、15 轮交接协议和统一状态标记。

## 总控启动模板

启动 Worker 时，必须提供以下信息：

```text
你是独立 Worker，不是父会话的上下文分支。
任务 ID：N?
工作分支：worker/...
只允许修改：...
必须阅读：本文件、.tasks/<task-id>/spec.md
必须在第 14 轮写 handoff.md，第 15 轮更新本文件状态。
不得创建新的 Worker。
验收标准：...
```

