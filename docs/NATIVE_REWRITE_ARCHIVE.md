# Codex UI 原生 Android：实现基线与验收归档

> [返回当前开发计划](NATIVE_REWRITE_COORDINATION.md)。这里保留产品契约、已验收任务、各次构建和变更日志。记录中的“待 CI”“下一步”描述当时状态；自动化记录不代表真机通过。旧桥接版 `109d9c5` 不能只换地址就直连。

## M1/M2：多会话隔离与交接基础（2027-01-02 北京时间）

代码基线 `fcdd399`，包含 `686d488` 的网页/原生多会话改造和 `13f6d88` 的实时上下文修复。[CI #53171469916](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53171469916) 的协议、网页、原生 APK 和 Android 模拟器四项全部通过。

- **网页离线回归：** `node --test tests/session-events.test.mjs tests/ui.smoke.mjs tests/engine.test.mjs tests/bridge.test.mjs` 本地通过；CI 同提交分别运行这四组，覆盖会话/交接 10 项、桥接夹具 1 项、页面 30 项、引擎 30 项。
- **原生 JVM：** `gradle testDebugUnitTest assembleDebug --no-daemon` 在 CI 通过，合计 138/138；其中连接会话 12/12、插件会话表 9/9、事件等待 6/6、解释器 9/9。未在 Termux 安装 JDK/SDK 或执行本地 Android 构建。
- **模拟器回归：** 下载并复核 [Android 14 仪器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53171469916/artifacts/18414603844) 的两份 XML，功能 38/38（216.189 秒）、独立 Perf 2/2（45.772 秒），均无失败、错误或跳过；浮层逐帧检查和预览包校验步骤通过。这是既有设备回归，新多会话交接的定向覆盖仍以本轮 JVM/网页夹具为主，不代表真机或真实 Pirten 验收。
- **两条新增回归：** `ctx` 及其别名在等待后读取绑定会话的最新状态，`ctx.event` 固定；无开始通知时，回复、RPC 确认、完成通知的不同交错顺序均保留同回合摘要，不继承旧回合正文。初次提交的两项交接测试失败后修复，失败轮次和中间轮次由最终提交替代并取消，未算入最终验收。
- **范围与未测项：** 原有 UI、插件编辑器、D25 性能及相应文档的未提交改动未混入提交。未连接真实后端或 Pirten，未安装、打标签、发布新版本或分发本轮 APK。后台独立执行、事务持久化、完整重复去重、跨重连重建及供应商能力仍未验收，M1/M2 保持 `[~]`。

## M3 第一批与 M4 离线恢复规则（2027-01-02 北京时间）

用户要求不等待 CI、派子代理继续其他计划。三位 keyruo 子代理分别实现网页存储、原生存储和恢复规则，主代理接入宿主并复核。M1/M2 的真实后端边界未解除；这一批只实现可离线验证的基础，不启用真实后台调度。

- **数据契约：** 稳定插件 ID + 可选任务 ID 隔离，快照含 `revision/values`；成功事务含空事务均增加版本，多键更新及删键一次提交，旧版本冲突不覆盖。缺失或重复插件标识拒绝运行；改名不改变身份。JSON 深拷贝、危险键/路径、有限数值、深度/节点与容量检查阻止别名和损坏扩散。默认单值 64 KiB、空间 256 KiB、总量 1 MiB、每空间 256 键、最多 256 空间、深度 32、节点 10,000。不自动逐出进度。
- **持久化范围：** 网页一个版本化 localStorage 文档，仅单页面单实例串行，不提供跨标签 CAS。Android 应用私有文件，进程内同规范化路径共用 Store，IO 线程写临时兄弟文件并同步，再原子替换；不支持原子移动就失败，不降级。损坏/未来版本保留原文；构造宿主不读存储，不影响普通聊天。删除或重置插件定义保留数据，无隐式清除接口，旧内存值不迁移。
- **恢复与取消：** M4 薄规则把重启/断线的在途任务转待核对，所有结果 `schedulable:false`；授权、预算、停止、租约代次仅用于阻断，不据超时判定旧执行者已停止。未接入服务或派发。Android IO 取消可能晚于已成功提交的原子替换，恢复须先读版本，不能按异常重放写入。两个客户端的数据层尚未共用权威任务存储、真实 fencing 或发送意图日志。
- **本地证据：** 使用既有 Hermes 附带 Node 与运行库，`node --test tests/plugin-data.test.mjs tests/plugin-host-data.test.mjs tests/task-recovery.test.mjs tests/session-events.test.mjs tests/ui.smoke.mjs tests/engine.test.mjs tests/bridge.test.mjs` 全通过：顶层 52/52，含数据 20、宿主集成 8、恢复 11、会话 10、桥接 1，以及页面 33 项和引擎 30 项内部断言。新增原生数据测试 20 项、解释器集成 4 项尚待同提交 CI；未在本机构建 Android，不将源码或前轮 CI 算作本轮通过。
- **复核修正：** 拒绝缺失/重复脚本 ID 防止共用空间；修正假 Storage 的返回约定并检查实际脚本成功结果，避免「值已写入但操作报错」假绿；Android 存储使用 IO 线程，保留前台动作保护与单插件同会话运行锁。未启动/重启真实服务、未连接真实模型、未安装或发布 APK，用户其他未提交改动不带入本批。

**M3 同提交 CI 补记：** `039bbea` 的 CI #53178379277，网页打包、协议检查和 APK 构建通过，JVM 日志列出的 16 个测试类共 162/162，含 `PluginDataStoreTest` 20/20。Android 14 模拟器功能 37/38，故障仍在定位，后续 Perf 与预览打包未执行；不将本批记作四项全过。

## M4 与手动任务栏第一批（2027-01-02 北京时间）

按用户要求不空等 CI，keyruo 子代理分别负责生命周期、任务核心、Node 服务、执行策略、检查点及交叉复核，主代理负责手动网页、客户端、全链路测试和集成。仅假后端与本地夹具，未向真实模型发送工作。

- **M4：** 监听成功后才创建后端，端口冲突不生成第二实例；最多五次重启且退避有界，旧代次输出/错误隔离，在途 RPC 失败不重放。停止取消重拉、关闭慢 HTTP 请求、等待自己创建的后端退出。单行 stdio 按 UTF-8 字节限 4 MiB。任务服务延迟取得文件独占锁，遗留锁不自动抢回；临时文件同步后原子替换，不承诺目录元数据断电耐久性。
- **手动闭环：** 根任务与子任务、依赖/优先级、默认两次拆解及第三次理由、CAS 领取、清单/进度/证据、待验收、独立子树验收、三次有限返工、暂停→待核对→人工解锁；根任务必须单独验收。网页任务页与 Node 持久化服务已接通，默认关闭。填入身份不是认证，HTTP 只供可信用户手动控制，不作为 M10 的工人接口。
- **策略与检查点：** 身份、三级预算/70%预警、撤权、停止/审批门槛、依赖/并发/范围锁候选、有限失败停滞、角色 allowlist 和交接状态机均为离线规则；阶段检查点 CAS 和交接上下文保留权威原要求，超限不截断，始终不代表转权或可执行。未自动压缩、未自动新会话、未测 Pirten 限额。
- **交叉复核修正：** 防止遗漏运行记录导致漏锁/漏槽；拒绝稀疏数组、继承授权与访问器；固定真实监听 Origin 防伪造 Host；HTTP 正文绝对超时；旧执行者未核清不能自动领取；UI 收到坏快照或提交版本异常后保持禁写，先刷新核对；原生存储补齐 256 项删键上限。新增全链路夹具实际启动桥、使用真实 HTTP 与文件并正常重启三次，验证领取序号、待验收、归档与原始记录，不使用真实后端。
- **证据分层：** `node --test tests/*.test.mjs tests/ui.smoke.mjs` 本地顶层 179/179，无失败或跳过；另含网页 33 项、引擎 30 项内部断言。新一批同提交 CI 单独记录，不沿用 M3 或 M1/M2 的通过结果。Android 仅 CI 构建，原生任务页另批集成。当前实现与未完成门槛见 [TASK_BOARD.md](TASK_BOARD.md)，M1–M27 未整体验收。

## 目标与启动方式

在同一部手机上，Termux 运行 Codex，APK 负责原生聊天、审批、设置和通用插件。用户不用为 APK 启动 `server.mjs`、执行 `npm start` 或安装额外的桥接服务。

```text
Android APK（Compose + OkHttp）
        ↕ WebSocket / 双向 JSON-RPC
Termux（codex app-server → 会话、模型、工作目录、工具执行）
```

直连版的首次使用流程：

1. 在 Termux 配好 Codex，进入目标工作目录。确认端口未被旧桥占用，启动后端：

   ```sh
   codex app-server --listen ws://127.0.0.1:8787
   ```

2. 在 APK 中确认同一地址，点击「连接」。握手成功后加载模型和会话，不自动新建回合。
3. 只要后端仍在运行，重开 APK 即可重连。后端退出时提示如何重新启动；直连不等于 APK 能自动拉起 Termux，也不等于接管已运行的 TUI。

上面的命令用于本机无鉴权联调。日常使用推荐开启 WebSocket 鉴权（见 D3）；回环地址不等于只有本 APK 能访问。首版只面向同机回环，不开放公网监听。Codex 登录、配置、文件和命令执行仍由 Termux 管理，APK 不复制 Codex 账号凭据，不内置 Codex 进程。

`server.mjs` 和 `public/` 保留给网页端，继续单独测试。两端同时运行时使用不同端口；不承诺两个独立后端共享实时回合。APK 不自动回退到旧桥。**一键启动 Termux 是后续可选功能**，需另行确认用户授权和生命周期方案，不阻塞直连版。

## 直连协议与迁移边界

以 [Codex App Server 官方协议](https://developers.openai.com/codex/app-server/) 和目标版本生成的 schema 为准。WebSocket 传输仍属实验性；本机 `codex-cli 0.178.0` 的 `--help` 确认存在监听和鉴权参数，不代表 APK 已联通。升级 CLI 时重跑 D1。

| 旧桥提供的行为 | 直连版要做的事 |
|---|---|
| HTTP 地址自动拼 `/ws` | 默认使用 `ws://127.0.0.1:8787`，不拼路径。识别旧偏好设置，提示迁移并让用户确认；不静默覆盖自定义地址。 |
| `type: bridge`、`state: started`、PID、共享初始化 | 每条新连接建立后只发一次 `initialize`，收到成功响应再发无 ID 的 `initialized`，之后才允许业务请求。握手失败不能显示已连接。 |
| `type: call/result/note/request/respond` | 每个文本帧一条原生消息，省略 `jsonrpc` 字段。以 `method` 和 `id` 是否存在区分请求、通知及响应，保留 `result` 或 `error` 的结构。 |
| 桥中转回复与超时 | 客户端待响应表与服务端审批队列分开。原样回复请求 ID，区分数字 `1`、字符串 `"1"`，接受 `0`。超时、取消或断线清理等待项。 |
| 最近事件及未决请求回放 | 不假定可回放。用会话恢复和历史查询重建画面；待审批仅依据新连接上的有效请求显示，不伪造、重放或自动批准。 |

## 插件契约（直连后继续保留）

插件必须能读取实时上下文，并调用受控动作。轮数上限、会话轮换、交接、归档时机、代理分组和渠道错误策略均由用户脚本决定，不写死在 APK。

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

上下文来自服务端状态与已确认的会话选择，缺失值保持未知。`ctx.event` 固定为本次触发源，其余字段在 `await` 后读取最新状态。恢复历史不能冒充实时事件，分页未读完时不能把已加载页的轮数当成会话总数。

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
- 插件与 UI 共用同一已初始化的客户端，但插件只能通过受控宿主调用。方法和参数都要检查，禁止通过嵌套参数改写权限、审批或配置。不得向脚本暴露连接令牌或原始套接字。
- `api.wait` 按连接、会话及目标回合匹配，覆盖快速完成先于等待注册的情况。断线时取消等待和未完成的插件任务，不在新连接上自动续跑有副作用的动作。

## 直连版已验收任务

`[x]` 表示通过对应任务规定的验收。真机项在当前开发计划中单独追踪。

| ID | 任务 | 依赖 | 状态 | 交付与验收 |
|---|---|---|---|---|
| D1 | 核对目标 CLI 与协议 | 无 | [x] | `9c88141` 的 [隔离 CI](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52222705398/job/161492152521) 已通过：CLI `0.178.0`、8 份生成的 schema、回环握手及空 `thread/list`，已核验脱敏产物。 |
| D2 | Kotlin 原生传输 | D1 | [x] | `9c88141` [JVM 传输测试](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52222705398/job/161492152232) 16/16：初始化屏障、双向同号、乱序、超时、取消、畸形帧和断线等通过。 |
| D3 | 连接、鉴权与地址迁移 | D2 | [x] | 同批测试通过回环限制、迁移建议、无令牌及 Bearer 握手、401/403、重定向与旧桥识别。Compose 编译通过；设备端交互和真实鉴权联调留到 D8。 |
| D4 | 会话、模型与流式聊天 | D3 | [x] | `80993de` [JVM 38/38 和 Debug APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52244337401/job/161560801263) 通过。模拟直连与状态测试覆盖切换、预览、分页、发送、插话、中断、流式终态、推理、工具、模型和用量。设备联调留到 D8。 |
| D5 | 审批与工具提问 | D3 | [x] | `16ee94d` [JVM 49/49 和 Debug APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52252537512/job/161586996696) 通过。模拟覆盖命令与文件单次审批、补丁更新、原 ID 多题回复、跨客户端解决、防重和未知请求拒绝。设备交互留到 D8。 |
| D6 | 自动重连与状态恢复 | D4、D5 | [x] | `aaa8199` 的 CI 已通过断线、前后台、后端重启、鉴权失败、恢复失败和未确认发送测试；设备验收留到 D8。 |
| D7 | 插件迁移与沙箱 | D6 | [x] | `aaa8199` 的 CI 已通过连接/会话/回合作用域等待、快速完成回放、断线隔离、动作白名单和停止保护相关 JVM 测试；设备验收留到 D8。 |
| D11 | 新建会话可见性与列表分区 | D4、D10 列表实现 | [x] | `52cf048` [CI #52483525490](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52483525490) 四项通过，JVM 74/74、模拟器 10/10。仅验收模拟场景。 |

## 直连版功能规格与验证记录

### D25 真实帧驱动与首轮对照复算（2027-01-01 UTC）

**先复算 `8ac14c6` 的四对结果。** [CI #53080333956](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53080333956) 四项通过，Android 14 模拟器功能 38/38、Perf 1/1，无失败或跳过。下载[原始证据](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53080333956/artifacts/18377863868)，核对归档 SHA-256、ZIP CRC 和两份 XML；重新汇总 `long-chat.txt`，18 行 D23、D25 和诊断结果与 `stream-metrics.txt` 完全一致。

下表每格都是 `inline → viewport`，四对按原、候选／候选、原交替。两者使用同一构建、同一负载，30 份日志始终展开。时间单位为 ms，分配量和堆采样单位为字节。

| 配对 | 第 13 批到空闲检查 | P95 = P99 | 分配量 | GC | 采样最大托管堆 |
|---|---:|---:|---:|---:|---:|
| 1 | 130.096 → 33.089 | 98.053 → 33.530 | 45,866,528 → 34,652,160 | 6 → 5 | 18,734,080 → 16,100,288 |
| 2 | 82.196 → 33.513 | 70.930 → 49.362 | 45,760,512 → 34,717,696 | 4 → 5 | 18,908,888 → 15,164,080 |
| 3 | 125.170 → 34.020 | 100.111 → 34.027 | 46,383,120 → 34,668,544 | 5 → 4 | 18,607,656 → 17,474,200 |
| 4 | 72.805 → 33.946 | 66.792 → 37.016 | 45,219,928 → 34,635,776 | 4 → 4 | 20,083,560 → 18,280,256 |

八次报告丢失均为 0；仅第 3 对原布局有一帧超过 100 ms。每次只有 17–18 帧，最近秩 P95、P99 都落在最大值，不能当作大量样本的尾延迟结论。此组由 Compose 测试时钟推进，第 13 批计时还包含通知处理与空闲等待；不是用户点击到上屏时间。逐份核对 30 条输出及等长换行修正已过，尚未验证真实手势选词、复制或一般会话布局，不切换正式渲染器。

**已独立验证系统帧时钟。** `main` 的 `f06f3fabf09cdcc88a440a0476c9dcce383ccab3` 通过 `git push origin f06f3fa:refs/heads/main` 触发 [CI #53094345513](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53094345513)，四项通过。新增 `LongChatRealClockTest`，只用 `ActivityScenarioRule`，不创建 Compose 测试规则或测试时钟，不调用 `runOnIdle`。与原基线共用 `LongChatWorkload` 的 1,000 条回复、30 份日志和 600 条通知，另跑四对交替回看；候选仍只在 Perf 仪器测试里。

- 每批从主线程请求前记时，到本次内容的 `drawContent()` 返回且实际锚点键、索引和偏移匹配时结束。`requestDrawP95Us` 和 `returnDrawUs` 是请求到 CPU 内容绘制完成的耗时，不含触摸分发，也不代表 GPU 完成或屏幕呈现。
- 每批绘制后检查通知顺序、500 条事件保留上限与 30 份展开状态，最后逐条核对全文。断言与堆采样放在这次请求到绘制的计时之外；分配量仍覆盖整次回放的驱动和检查开销。两种时钟的结果不混合，也不直接比较其数值。
- 原始 `real-clock.txt` 与窗口帧各阶段一起归档，[汇总脚本](../tests/native/real_clock.py)要求四对完整、先后顺序正确、锚点对应同一回复、每批绘制完成且帧时间线有效。`D25Real` 单独输出，不设提速门槛。现有基线脚本在本轮 CI 还要求两个 Perf 用例都通过，不能用旧结果代替新驱动。
- 本地 `python3 -B -m unittest discover -s tests/native` 25/25，`bash -n tests/native/connected.sh`、`git diff --check` 通过。未在手机编译 Android、安装应用、操作真实后端或发布；试用仍用 `930b0a8` 的 Instant 1.1.29-preview（30）。工作区原有插件编辑和其他文档修改未纳入本轮代码提交。

**同一台 Android 14 模拟器，约 60 Hz，四对结果如下。** 每格仍是 `inline → viewport`，耗时单位 ms；这里的回到底部耗时与上表的空闲检查不是同一指标，不能纵向比较两张表。

| 配对 | 回到底部 CPU 内容绘制 | 窗口帧数 | 帧 P95 | 帧 P99 | 分配字节 | GC |
|---|---:|---:|---:|---:|---:|---:|
| 1 | 88.315 → 40.284 | 28 → 25 | 100.337 → 73.741 | 150.338 → 83.963 | 45,645,824 → 34,258,944 | 4 → 2 |
| 2 | 111.324 → 31.703 | 27 → 25 | 116.787 → 79.165 | 116.832 → 83.634 | 45,369,888 → 34,127,872 | 4 → 3 |
| 3 | 89.249 → 36.321 | 28 → 25 | 101.838 → 84.345 | 117.450 → 100.468 | 45,238,816 → 34,062,336 | 4 → 3 |
| 4 | 64.764 → 20.668 | 25 → 25 | 83.502 → 83.685 | 85.341 → 103.802 | 45,172,496 → 34,013,184 | 3 → 2 |

八次报告丢失均为 0，超过 100 ms 的帧依次为 `2→0`、`2→0`、`2→1`、`0→1`。采样最大托管堆分别为 `25,276,720→23,740,568`、`26,522,544→23,790,232`、`22,804,160→19,594,880`、`27,422,016→28,425,296` 字节，不是进程峰值或 RSS。

**结论只到局部路径。** 四对回到底部的 CPU 内容绘制均更快，分配量均约少 25%；但第 4 对候选 P99 和采样堆更高，不能认定全局尾延迟、峰值内存或整个应用稳定改善。保持候选在 Perf：下一步覆盖一般会话中的多回合、独立工具行、分段开合、跨页恢复及选词复制，并保留原、候选对照定位第 4 对的慢帧。未完成这些检查前，不替换正式聊天渲染器，也不作真机提速承诺。

**同提交验证与复算。**

- `app-server-contract`：CLI `0.178.0`，12 份定义、24 条构造样例、5 条脱敏帧。网页引擎 30/30、设置冒烟通过、模拟桥接 1/1；核对网页 ZIP 的 SHA-256、CRC，30 个文件与 `f06f3fa` 的 Git 源码逐一一致。
- `android-native-apk`：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 110/110，其中直连传输 40/40。CI 日志记录 `codex-ui-android.apk` 的 SHA-256 为 `54bc00fcb1b5380bda1189142bad35e674327367aaf6bad6df0f23738d94e4fd`；本轮未提取或交付这个应用包。应用源码与 Gradle 构建配置相对 `8ac14c6` 无变化，不增加依赖或调整版本。
- `bash tests/native/connected.sh`：[功能 38/38、Perf 2/2](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53094345513/artifacts/18383377756)，分别用时 183.743、37.759 秒，无失败、异常或跳过。两个 Perf 用例分别为 26.005、10.510 秒。核对证据归档 SHA-256 `f98f102c5d8d60fc43831067b2ed355b9621afb07a11506e5f2f42107a6af85e`、104 个 ZIP 条目的 CRC 和两份 XML。对 `long-chat.txt`、`real-clock.txt` 独立复算，27 行 D23、D25、诊断与 D25Real 结果和 CI 报告完全一致；原 `8ac14c6` 的 18 行也仍可复算。
- 正常 1× 动画倍率；200 行、600 条增量用时 2,188 ms，缺失、重复、无效均为 0。历史 29 帧 P95 150,116 μs、报告丢失 0；长代码 120 条增量，解析 2 次共 8,559 μs、更新 333 ms。这些 Debug 回归值不与 Perf 对照混用，也不代替真机验收。

### D23 回到底部的主线程采样（2027-01-01 UTC）

`main` 的 `276653844c3a852c75cbe1cfd7953fc26df4e22c`，`git push origin 276653844c3a852c75cbe1cfd7953fc26df4e22c:refs/heads/main` 触发 [CI #53075355976](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53075355976)。只改 Perf 测试和报告分析，不改应用、构建配置或版本。

- `python3 -B -m unittest discover -s tests/native` 19/19，`bash -n tests/native/connected.sh`、`git diff --check` 通过。用新脚本复算 [1.1.29 的报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53033029153/artifacts/18357847314)，六轮基线与原报告逐行一致。三轮回看最慢帧的等待为 105,356,346、69,798,066、77,318,614 ns，与通知更新的交集均为 0 ns。
- `app-server-contract`：CLI `0.178.0`，12 份协议定义、24 条构造样例和 5 条脱敏帧。`test-and-package`：引擎 30/30、设置冒烟及模拟桥接 1/1。复核两份归档摘要和 CRC，网页 ZIP 内 28 个文件与提交一致。
- `android-native-apk`：`gradle testDebugUnitTest assembleDebug --no-daemon`，[JVM 110/110](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53075355976/job/164352304999)。内存核对归档、CRC 和 `codex-ui-android.apk` 的 SHA-256：`7c5d2b1df7691acbfd389a622091b3cb64dcd4050061df121c15fe781d873805`。
- `android-compose-device`：`bash tests/native/connected.sh`，[Android 14 功能 38/38、Perf 1/1](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53075355976/artifacts/18376460185)，四项必需任务均通过。复核报告摘要、CRC 和两份 XML，无重复、失败或跳过。动画倍率 1×，23 张采样图的五个状态首见于第 1、5、14、16、20 帧。200 行、600 条增量用时 2,122 ms，缺失、重复、无效均为 0。历史 30 帧 P95 166,886 μs，无丢失报告；长代码 120 个增量，解析 2 次共 4,887 μs，更新 338 ms。`bash tests/native/package-preview.sh` 记录的 `codex-ui-preview.apk` SHA-256 为 `4c0e6bed8904ff18ec0236619c036260dcb8aba46ebfc15edf6780a0382d4dff`，不另行交付。
- 试用沿用 [`930b0a8` 的 Instant 包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53033029153/artifacts/18358720413)。复核归档摘要、CRC 和两份 APK 的清单摘要，`codex-ui-1.1.29-preview-930b0a8.apk` 落盘 SHA-256 为 `c9ec7f6d9415b6ec421ff322f7ec3718ed5b5096669c420ac5ae72bb2f7322d0`。未安装、未连接真实后端、未发布。

**基线和诊断分开。** 约 60 Hz，每轮 1,000 条回复、30 份展开日志、600 条增量。原始 `long-chat.txt` 重算与 `stream-metrics.txt` 一致。前六轮没有超过 100 ms 的帧或丢失报告。跟读三轮 P95 / P99 分别为 66.829 / 83.471、50.135 / 50.171、34.038 / 50.121 ms。回看三轮只有 17、18、17 帧，P95 和 P99 均为最大值，分别为 83.521、83.460、66.827 ms。最慢帧分别是第 10、11、10 帧，均与第 13 批相交。

后面三轮只做诊断。第 12–14 批共采到 186 个主线程栈，按第 13 批与帧启动等待的最大交集统计，不按帧号猜测。各类命中可重叠。

| 轮次 | 交集 ms | 窗内有效 / 不确定 | 列表测量 | 文字排版 | 工具明细 | 测试时钟 |
|---|---:|---:|---:|---:|---:|---:|
| 1 | 26.207 | 12 / 0 | 9 | 6 | 0 | 12 |
| 2 | 41.623 | 18 / 1 | 13 | 7 | 2 | 18 |
| 3 | 31.505 | 14 / 0 | 11 | 6 | 2 | 14 |

**下一步优先做 D25 对照。** 44 个窗内有效栈都有 `AbstractMainTestClock.advanceTimeByFrame`，其中 40 个含 `measureAndLayoutForTest`，33 个含 `measureLazyList`。19 个含 `MultiParagraphLayoutCache.layoutText` 的栈都落在列表测量内，8 个栈顶为 `LineBreaker.nComputeLineBreaks`。未命中 `conversationRows` 不能排除其开销。不能把样本数当成 CPU 时间，也不能据此认定具体哪条文本最慢。先按相同负载对照整段与可见区域排版，核对日志全文、跨块选词复制、修正与锚点，再用不抓栈的基线复测，并单独验证不由测试时钟驱动的阅读操作。

### D23 底部跟读与跳转回看分组计时（2026-12-31 UTC）

`main` 的 `befb01be02f98b40ade4fb6ce89907446f5a2d33` 只改 Perf 用例、报告汇总和校验。`git push origin befb01be02f98b40ade4fb6ce89907446f5a2d33:refs/heads/main` 触发 [CI #53031566202](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53031566202)。应用源码与构建配置同 `54fc545`，沿用其 1.1.28-preview，不另交付安装包。

- `python3 -B -m unittest discover -s tests/native` 16/16，`git diff --check`、`bash -n tests/native/connected.sh` 通过。另用固定种子 23 构造 300 条时间线，逐纳秒集合交集与区间算法在 3,000 帧上结果一致。这部分只验证汇总算法。
- `app-server-contract`：CLI `0.178.0`、12 份定义、24 条构造样例和 5 条脱敏帧。`test-and-package`：引擎 30/30、设置冒烟、模拟桥接 1/1。复核两份归档的摘要和 CRC，`codex-ui.zip` 内 28 个文件与提交一致，SHA-256 `58a52579160cfedcc5897673b7f908330f0d5de2f93be3206e777fde466c8744`。
- `android-native-apk`：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 13 个套件 107/107。CI 记录的 `codex-ui-android.apk` SHA-256 为 `1b34fd321a1d13d6dc888ac5cf7b71160f2f4656a649ea7d5e726b2ee347665f`。
- `android-compose-device`：`bash tests/native/connected.sh`，[Android 14 模拟器](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53031566202/artifacts/18358001553) 功能 37/37、Perf 1/1，四项 CI 全过。复核报告 SHA-256、CRC、两份 XML，重算六次采样与 `stream-metrics.txt` 逐行一致。动画 1×，复核 24 张浮层采样图，五个状态首次出现于第 1、4、13、14、20 帧。200 行 600 个增量 2,106 ms，缺失、重复、无效均为 0；历史 29 帧 P95 150,153 μs，报告丢失 0；长代码 120 个增量，解析 2 次共 18,526 μs，更新 311 ms。`bash tests/native/package-preview.sh` 记录的 `codex-ui-preview.apk` SHA-256 为 `8a52ef1dc1f58117c7afc3f64c1ca96593c9ea7e9c02ddd9b0b8d3b656fe6fe6`。

约 60 Hz，交替跟读与回看，各三轮，每次 1,000 条回复、30 份展开日志、600 条增量，事件、锚点、内容和顺序均通过，均未丢失帧报告。下表时间单位 ms，内存单位字节；样本仅 17–20 帧，回看组 P95、P99 同为最大值。

| 轮次 | 帧数 / >100 ms | 帧 P95 / P99 | 最慢帧序号 / 等待 | 更新总计 / 单批 P95 | 分配 / GC | 采样最大托管堆 |
|---|---:|---:|---:|---:|---:|---:|
| 1 跟读 | 20 / 0 | 70.168 / 83.473 | 1 / 56.568 | 77.638 / 8.262 | 44,433,408 / 1 | 49,917,072 |
| 1 回看 | 17 / 1 | 100.150 / 100.150 | 10 / 68.468 | 59.498 / 5.691 | 45,449,248 / 6 | 17,534,704 |
| 2 跟读 | 20 / 0 | 50.125 / 50.130 | 17 / 24.183 | 73.316 / 6.303 | 51,091,704 / 6 | 19,558,504 |
| 2 回看 | 17 / 0 | 66.768 / 66.768 | 10 / 44.830 | 60.711 / 5.848 | 45,219,840 / 5 | 19,674,472 |
| 3 跟读 | 20 / 0 | 50.130 / 66.789 | 15 / 45.872 | 73.778 / 7.464 | 44,778,608 / 5 | 18,910,688 |
| 3 回看 | 17 / 0 | 66.799 / 66.799 | 10 / 39.301 | 59.231 / 6.063 | 45,301,760 / 5 | 19,158,608 |

**两个方向的耗时不同。** 跳到第 500 条时，第 9 帧与第 9 批相交，布局分别耗时 25.699、23.028、26.170 ms。回到底部时，最慢的第 10 帧分别与第 13–14、13、13–14 批相交，自第 13 批开始后 10.600、15.449、15.715 ms 才到计划帧起点。该帧布局仅 0.135、0.095、0.078 ms；等待区间与通知更新区间的交集按原始纳秒复算均为 0。下一步优先取回到底部的主线程轨迹，分开检查列表重组、展开日志重新进入视口和测试调度。不能把等待直接归因于任何一项，也不据此推断版本提速或真机表现。

### D23 主线程更新和窗口阶段分开计时（2026-12-31 UTC）

`5c0c68b3fa09cae69b7324ffac71bdce82488c47` 只改性能测试、汇总和说明，交付沿用下方 `54fc545`。`git push origin HEAD:refs/heads/main` 触发 [CI #53029365047](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53029365047)，四项通过。协议 CLI `0.178.0`、12 份定义、24 条构造样例和 5 条脱敏帧；网页引擎 30/30、设置冒烟和模拟桥接通过。`gradle testDebugUnitTest assembleDebug --no-daemon` JVM 107/107。普通包 SHA-256 `20fee32d5ffc32f27e918b000a02947607f8e3ab8546c66cf8961dd44153140b`，本次 CI 的 `codex-ui-preview.apk` SHA-256 `078809339e87371de369a18ba54d914b4c041eadd52932dec8145c3016bf3900`，未另行交付。

`bash tests/native/connected.sh`：[Android 14 模拟器](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53029365047/artifacts/18355613677) 功能 37/37、Perf 1/1。动画 1×，25 帧浮层回归通过。200 行、600 个增量 2,589 ms，缺失、重复、无效均为 0；历史 29 帧，P95 186,395 μs，报告丢失 0；长代码 120 个增量，解析 2 次共 15,867 μs，更新 299 ms。本地 `python3 -B -m unittest discover -s tests/native` 13/13，复核归档 SHA-256、CRC、两份 XML 和 `long-chat.txt`，重新汇总与 `stream-metrics.txt` 一致。

约 60 Hz，负载同下。每批 30 条通知，逐批核对新增事件，每轮结束另核对保留的 500 条。时长单位 ms，批次与帧不一一对应，各阶段分位数不可相加。

| 轮次 | 更新总计 / 单批 P95 / 最大 | 帧数 / >100 ms | 帧 P95 / P99 | 等待 / 布局 / 绘制 P95 | 分配（字节） / GC | 最大采样堆（字节） |
|---|---:|---:|---:|---:|---:|---:|
| 1 | 88.419 / 7.588 / 8.339 | 17 / 3 | 150.241 / 150.241 | 123.823 / 42.888 / 13.209 | 44,941,312 / 1 | 48,295,032 |
| 2 | 88.581 / 8.398 / 10.240 | 17 / 2 | 133.508 / 133.508 | 109.356 / 0.208 / 9.528 | 52,160,056 / 5 | 23,472,776 |
| 3 | 91.013 / 10.879 / 13.054 | 16 / 1 | 100.164 / 100.164 | 76.846 / 28.598 / 7.601 | 45,252,608 / 5 | 22,184,600 |

三轮丢失报告均为 0。每轮最慢帧在第 9 或第 10 个报告，启动延迟均超过 75 ms。下一步分开采样持续读底部和跳转回看，核对帧时间线；当前数据不能把延迟归因于某次跳转或状态更新，也不与上次运行直接比较速度。

### D14 分段过程条与 D23 首组三轮基线（2026-12-31 UTC）

`main` 的 `54fc5454e57754237f613f6a689085d3af13bb50`，1.1.28（29）。[CI #53027947995](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53027947995) 四项通过。此前 `93b9062` 的[首跑](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53026954487) 36/37，「推理」首段在 `ThemeUiTest.kt:185` 的 `hasVisualOverflow` 断言失败。本轮逐行检查实际行边界、末行可见字符、裁剪和省略，保留标签位置、数量变化、蓝红拆合与点击验证。

- 协议 CLI `0.178.0`，12 份定义、24 条构造样例、5 条脱敏帧。网页引擎 30/30、设置冒烟与模拟桥接通过；网页 ZIP 校验通过，28 个文件与提交一致。`gradle testDebugUnitTest assembleDebug --no-daemon`：JVM 107/107，普通包 SHA-256 `767cef3efec42791b9a7b7b5c4cd197d974e3c6d03244a862fa53fced3a48d65`。
- `bash tests/native/connected.sh`：[Android 14 报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53027947995/artifacts/18356446974) Instant 37/37，无跳过。三项动画倍率 1×，复核 25 张连续采样图，设置、编辑器、子菜单、编辑器、设置首见于第 1、5、16、17、21 帧。200 行、600 个增量用时 2,577 ms，缺失、重复、无效均为 0。历史 29 帧，P95 150,272 μs，报告丢失 0；长代码 120 个增量，解析 2 次共 12,431 μs，更新 314 ms。
- `gradle -PcodexPreview=perf connectedPerformanceAndroidTest --no-daemon -Pandroid.testInstrumentationRunnerArguments.class=dev.codexui.LongChatBaselineTest`：独立 Perf 1/1，约 60 Hz，不可调试、未开启 R8。每轮 1,000 条回复、30 份展开日志、600 个增量，中途阅读第 500 条再回底部。按原始帧重算如下。每轮不足 20 帧，最近秩 P95 和 P99 都是该轮最大值；不能据此判定提速或推断真机体验。

| 轮次 | 帧数 | P95 / P99（ms） | >100 ms | 分配（字节） | GC | 采样最大托管堆（字节） | 丢失报告 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 1 | 17 | 150.342 / 150.342 | 6 | 45,512,680 | 1 | 48,800,688 | 0 |
| 2 | 16 | 100.164 / 100.164 | 1 | 52,271,384 | 6 | 18,915,184 | 0 |
| 3 | 17 | 100.527 / 100.527 | 1 | 45,294,848 | 5 | 17,308,768 | 0 |

`bash tests/native/package-preview.sh`：[Instant 应用和测试包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53027947995/artifacts/18356815453) 证书 SHA-256 `4549740eada7535c807329bf4c4bf0e39427f8eaeb1d057b9f497c482e682f6e`。分段下载，内存核对归档摘要、CRC、两包清单和应用版本。原包 `codex-ui-1.1.28-preview-54fc545.apk` 的落盘 SHA-256 为 `4a6b4c015737f0b943614231cda5c6446f7e6affedc17dac680a26820726ee4d`，与 CI 一致，不能覆盖异签的旧 Instant。

**本机并行副本。** 经授权用 `rish` 安装 `codex-ui-1.1.28-preview-54fc545-segment.apk`（`dev.codexui.preview.segment`，Codex UI Segment）。这是已验 CI 原包的本地改名副本，独立签名，未重新编译。155 个 ZIP 条目仅清单和资源表变化，复核 v2 签名、CRC、原生库对齐和安装入口，安装前后 SHA-256 均为 `dda9976487af9d077ebfc45e4efb8388bb3a0f33b50c4df53d62371f433e7f83`。保留异签的 Instant；未启动应用、联调、发布或做真机交互验收。模拟器结果仅对应原构建。

### D35 正常倍率下的浮层窗口检查（2026-12-31 UTC）

`main` 的 `ff74284209047c052161d1bbfede7cf97172383f`，1.1.26（27）。Git HTTPS 握手中断后，经 `gh api` 核对相同的文件树、父提交与提交哈希，非强制快进 `main` 触发 [CI #53010511045](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53010511045)。只改仪器测试、模拟器配置与验收脚本，不改应用逻辑。

- [窗口断言](../android/app/src/androidTest/java/dev/codexui/OverlayWindow.kt)按实际根视图检查弹窗是独立窗口、已挂载、未配置窗口动画；关闭后检查原窗口已移除。覆盖显示编辑器及其下拉菜单、命令帮助、只读预览、会话配置、删除确认、审批、提问和外链确认。审批只发送一次系统返回键，分别记录发送前后的弹窗和主窗口焦点。
- 由 `google_apis` 换成 Android 14 AOSP `default` 镜像，不再让启动器关闭动画。`bash tests/native/connected.sh` 检查窗口管理器的全局禁用标志与三项倍率。两项环境变化同时发生，不据此定位旧环境的焦点原因或推断性能收益。
- 本地 `git diff --cached --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。必跑清单对应 18 项直连、13 项主题与布局、3 项 Markdown；完整模拟报告通过，136 份逐项缺失、跳过、失败或异常的报告及 12 种异常倍率记录被拒绝。
- [协议](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53010511045/artifacts/18349070637) CLI `0.178.0`、12 份定义、5 条脱敏帧，构造样例与提交一致。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53010511045/artifacts/18348930740) 引擎 30/30、设置冒烟、桥接 1/1，24 个文件与提交一致，`codex-ui.zip` SHA-256 `ae222d069f8a9d9d8cfd40f2848c3a95da562a634079a206a722734540de1f32`。
- [普通 APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53010511045/artifacts/18348506693) `gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 105/105。11 个 DEX 未发现模拟服务，未打包协议样例。`codex-ui-android.apk` SHA-256 `f38a6186e03b67bb523b972d8fd1b1af47a9bee137108c4114f8918f7b3f59fe`。
- `gradle -PcodexPreview=instant connectedDebugAndroidTest --no-daemon`：[Android 14 模拟器 34/34](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53010511045/artifacts/18348563752)，154.204 秒，无跳过。`disabled=false window=1.0 transition=1.0 animator=1.0`。系统返回前弹窗已挂载且获焦，主窗口失焦；返回后弹窗移除、主窗口获焦、审批仍待处理。只读预览、浮层、连续点击和内容切换通过。此处不含系统合成画面逐帧或真机验收。
- 流式 200 行、600 个增量耗时 1,785 ms，缺失、重复、无效均为 0；历史 29 帧，P95 133,479 μs，丢失报告 0；长代码 120 个增量，解析 2 次共 4,372 μs，更新 379 ms。
- 四项通过。`bash tests/native/package-preview.sh` 检查 [Instant 预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53010511045/artifacts/18348288093) 的包名、标签、入口、仪器目标与签名。证书 SHA-256 `54dbabd70d704b9f2ac713f8bfa9c5e5476a0929353e2810c76e0aa0ba6dc94e`。内存复核归档、清单、CRC 和版本，仅保存 `codex-ui-1.1.26-preview-ff74284.apk` 到公共下载目录，落盘 `sha256sum` 与 `codex-ui-preview.apk` 一致：`fcde9444c4fcf7a1d8e3a21f66ee6ca72e7b1a67b9e39dcf191a11e410afceef`。`codex-ui-preview-test.apk` SHA-256 `3e6e5832c1d4c3c730ba1b919abf35a409c4eb410b52b31b04d68f887e50f963`。未安装、未发布。

### D35 预览首帧与审批焦点复测（2026-12-31 UTC）

`main` 的 `ac401f5344a329b9ef2e64d05546d0d355554a96`，1.1.26（27）。[CI #53008580427](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53008580427) 前三项通过，模拟器仍失败，未生成预览包。

- [Android 14 报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53008580427/artifacts/18346409924) 33/34，无跳过。先等列表可点再暂停 Compose 时钟，只读预览首帧、关闭和迟到结果通过。审批在 `DirectUiTest.kt:615` 等待弹窗获焦时超时，尚未发送返回键。报告内应用的 55 次输入法显示请求均报 `PHASE_CLIENT_REQUEST_IME_SHOW` 失败，无法从日志确认焦点归属。启动器将三项动画倍率都改为 0，不能作正常倍率的窗口验收。
- 流式 200 行、600 个增量耗时 4,163 ms，缺失、重复、无效均为 0；历史 28 帧，P95 251,264 μs，报告丢失 0；长代码 120 个增量，解析 2 次共 26,472 μs，更新 364 ms。只记录失败现场。
- [协议](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53008580427/artifacts/18348271282) CLI `0.178.0`、12 份协议定义、5 条脱敏帧。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53008580427/artifacts/18348196341) 的 24 个文件与提交一致，SHA-256 `099503b2dabd0db72ead120e5211de81f065fcddef4ba40111f83d3d5644ef30`。[普通 APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/53008580427/artifacts/18346164535) JVM 105/105，`codex-ui-android.apk` SHA-256 `a940b8edaf0ad5abc7b842f5d78b8b84df5bc62211aca00d88122a091d928efd`。

### D9 视觉验收规则

- 明暗模式跟随系统，深色背景与弹窗使用分层石板色。两种模式下用户消息均为浅灰底深字，模型回复为深灰底浅字。
- 错误使用低饱和红色，警告用柔和琥珀色，恢复提示与工具输出用青灰色。颜色集中于 Material 3 `ColorScheme`，不在消息组件中硬编码。
- 同一提交须通过四项 CI。真机上分别检查浅色、夜间模式下的系统栏、长回复换行、工具输出展开、输入框与操作按钮可读性；不向真实模型发消息。

### D10 验收范围

- 保留分页和预览只读语义，预览操作放在每行最右侧。下拉菜单提供刷新、全选、取消全选、批量归档及删除。
- 批量请求防重复；成功后刷新，并仅在当前会话处理成功后清除选择和恢复指针。失败项保留选择和可操作提示。
- 从会话菜单独立保存模型和推理强度，更新当前发送参数，切换时恢复，新建时沿用编辑中的选择。补状态、API 和 UI 回归。

### D11 新建对话与已就绪对话分区

**问题与判定。** 用户反馈前端新建的对话有时找不到。原生端 `startThread()` 选中会话后刷新 `thread/list`，列表只绘制 `state.threads`，刷新时仅额外保留已勾选行。若列表暂未返回新 ID，当前对话就可能不在列表中。先用模拟后端复现，不把原因归结为服务端丢失数据。

- 同一会话列表上方是「新建对话」，下方是「已就绪」。这里的“就绪”指已被后端会话列表收录，不表示模型空闲或回合结束。各区显示数量；只有两区都为空且加载结束时才显示全局空状态。
- **复用一个 `LazyColumn`，保留一个滚动位置。** 状态层先合并、去重并分区；用 `item` 放区标题、空态和分页入口，两次 `items` 分别渲染两区。标题与会话行使用不同 `contentType` 和键前缀。会话行的稳定 `key` 不含分区名或行号，移区时不变。不在同一滚动方向嵌套两张列表。
- 手动新建、首条发送触发的新建和插件新建走同一逻辑。`thread/start` 返回有效 ID 后立即加入新建区并高亮，未发送消息也能找回；可连续保留多个新会话，按创建时间倒序。无标题时显示「新对话」及可区分的时间或短 ID。创建中显示进度，失败不留下假会话；不为使其可见而发送消息。
- 用规范化后端地址和 `threadId` 标识同一对话。首次在 `thread/list` 任一页出现时，合并标题、预览和目录并移到已就绪区，沿用后端排序和分页。保留当前选中、草稿、模型和勾选状态；迟到的创建通知不得把它移回新建区。刷新为空、失败、列表延迟或重连时，不因某一页缺少该 ID 就丢弃新建项或重复创建。
- 点击新建项回到对应会话，不重复 `thread/start`；暂不可恢复时明确提示并保留草稿。已确认归档或删除后从两区清除，旧响应不能让它重新出现。D10 的右侧只读预览、配置及批量操作保留，操作只针对可用的已确认 ID。
- **验收：** 模拟连续创建 A、B，列表仅返回旧会话 C；应看到「新建：B、A / 已就绪：C」。刷新、切换和重连后仍能找回 A、B。下一页返回 A 时仅 A 移区，重复页不重复显示；覆盖创建失败、乱序通知、删除和切换后端。用 JVM 状态测试及 Compose 点击验证；长列表滚动中移区，不跳回顶部、不把勾选转给其他行。

### D12 侧边抽屉与回归（2026-12-31 UTC）

**范围：** 从 `main` 的 `8ac637e` 和已有抽屉分支 `native/d12-drawer-20261231` 继续验证。本次检查的是 Layout，不包含其他开发分支的改动，不替代 D8 或任何真机验收。

- `e8b6f8c` [CI #52928642229](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52928642229)：项目使用的 `NavigationDrawerItem` 不支持 `enabled` 参数，两个 Android 任务均编译失败。`c812d2f` 改为禁用语义、淡化和点击守卫。
- `c812d2f` [CI #52929932068](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52929932068)：契约、网页、普通 APK 通过，模拟器的流式用例按滚动能力同时匹配了抽屉和聊天两个列表。
- `8639132` [CI #52931133462](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52931133462)：前三项通过，模拟器 17/20。除列表定位外，抽屉用例误找仅工具提问提供的「稍后」，另一次拒绝审批后等待 `turn/interrupt` 超时。上述构建均无可交付的预览包。

分支 `native/d12-drawer-checks`，`47ab413d193209a02fa73d376f9f54c35b6349bc` [CI #52934265015](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52934265015)。执行 `git push -u origin native/d12-drawer-checks`、`gh workflow run ci.yml --ref native/d12-drawer-checks`，核对 `headSha`。

- 限制抽屉宽度，保留遮罩；聊天滚动状态按会话持有，预览仍用独立列表。流式用例直接定位聊天列表并检查从设置返回后的第 100 行位置。审批用例用系统返回暂收弹窗，抽屉打开期间接收增量，切页后重新核对命令，检查没有提交决定。协议用例通过按钮语义触发中断，独立的窄屏用例保留实际触控和回合 ID 校验。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。CI 要求 16 项直连、5 项主题与布局用例；在内存中逐项构造缺失、跳过、失败和异常，84 份不合格报告均被拒绝。
- `app-server-contract` 通过：[隔离契约报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52934265015/artifacts/18316638515) 中 CLI `0.178.0`、12 份 schema、5 条脱敏帧及空 `thread/list`，构造样例与提交一致。
- `test-and-package` 通过：引擎 30/30、设置页 smoke、模拟桥接 1/1。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52934265015/artifacts/18316043156) 的 24 个文件与提交逐字节一致。`codex-ui.zip` SHA-256 `4eee37bf8f01641d65ca62fc5bfde7c3b796657f770ef25b218e0a52012b18ec`。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 82/82，含传输 40/40。[普通 APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52934265015/artifacts/18317541617) 的 11 个 DEX 不含仪器测试类和模拟服务，未打包协议样例。`codex-ui-android.apk` SHA-256 `0203e48d2931747c0b23d7fb38376b48646546067235d9444987a51909359ee7`。普通 APK 与网页 ZIP 复核 SHA-256、CRC 通过。
- `android-compose-device` 失败：[Android 14 模拟器 20/21](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52934265015/artifacts/18316784889)，无跳过。明暗离线菜单、窄屏大字滚到插件、聊天定位和中断均通过；审批用例发出返回键后仍能找到命令详情，未生成预览包。流式 200 行、600 个增量，4,057 ms，缺失、重复、无效均为 0；历史滚动 29 帧，P95 196,899 μs，丢失报告 0。

同分支 `3bbe43206fd311942243c25fab4ce09e14ce4ec0` [CI #52935399092](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52935399092)。`git push origin native/d12-drawer-checks` 后再次执行 `gh workflow run ci.yml --ref native/d12-drawer-checks`，核对 `headSha`。只调整审批用例和中文使用说明：等主窗口失焦后发一次返回键，等焦点回到主窗口再断言命令详情消失、待处理提示存在且没有额外客户端帧。

- `app-server-contract` 通过：[隔离报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52935399092/artifacts/18315994382) 与 `47ab413` 逐字节一致，CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`。
- `test-and-package` 通过：引擎 30/30、设置页 smoke、模拟桥接 1/1；[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52935399092/artifacts/18317856517) 内 24 个文件与提交逐字节一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 82/82，含传输 40/40。[普通 APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52935399092/artifacts/18316673012) 与上一轮的 ZIP 条目内容一致，11 个 DEX 和资源未混入模拟服务、仪器测试类或协议样例。两次构建的 APK 整包校验值不同，不可混用。已复核普通 APK 与网页 ZIP 的 SHA-256 及 CRC。
- `android-compose-device` 失败：[Android 14 模拟器 20/21](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52935399092/artifacts/18317474634)，无跳过。在发出遮罩点击前，`onRoot()` 同时找到主窗口和 57 × 69 px 的浮层，未执行到审批返回。流式 200 行、600 个增量，3,309 ms，缺失、重复、无效均为 0；历史滚动 29 帧，P95 101,395 μs，丢失报告 0。无预览包。`codex-ui-android.apk` SHA-256 `9ed2cb7587f446c3c8c225175eb33eb122f259c9e927347937947517fcff648c`，`codex-ui.zip` SHA-256 `caef5b9ac62f5f727111d75380373b99e8882fbb49f477f35869622547d35a46`。

同分支 `1d1bcc5ff3b184bdcab1a8b1e7a1340983736645` [CI #52940396438](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52940396438)。`git push origin 1d1bcc5ff3b184bdcab1a8b1e7a1340983736645:refs/heads/native/d12-drawer-checks`，`gh workflow run ci.yml --ref native/d12-drawer-checks`。仅将遮罩触控限定在包含抽屉的根节点，保留实际点击与焦点断言。核对 `headSha`，四项均通过：

- [协议契约](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52940396438/artifacts/18320045589) 与 `3bbe432` 相同。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52940396438/artifacts/18320220079) 的 24 个文件与提交一致。[普通 APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52940396438/artifacts/18319921950) JVM 82/82，含传输 40/40。
- [Android 14 模拟器](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52940396438/artifacts/18320271477) 21/21，121.795 秒，无跳过。抽屉开合与审批返回用例 9.991 秒。流式 200 行、600 个增量，2,665 ms，缺失、重复、无效均为 0；历史滚动 30 帧，P95 284,740 μs，丢失报告 0。
- [Layout 预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52940396438/artifacts/18318794155) 包名、桌面入口、测试目标及签名检查通过，证书 SHA-256 `7f3cadd5ede1a458adf74080afd54a2c899e3882b005cd4fa70496eb33597ea3`。四个文件均已复核 SHA-256 和 CRC。

| `1d1bcc5` 产物 | SHA-256 |
|---|---|
| `codex-ui-android.apk` | `0fc5d79ddb0d4833c883449300de9fe3ae1c29ad7038cb216a6a6ab669688c3a` |
| `codex-ui-preview.apk` | `a7afcd174297ac9ea50b17356cc121ca23f86632217d1b348d34cdae8360812f` |
| `codex-ui-preview-test.apk` | `360bbec69a85d60ea51d05364622c4babe19e62cefa04b3987e933bbbef54a0e` |
| `codex-ui.zip` | `ac41a15eb8d244bdd6f8d74473bc67deb9c9eed45211377cd29a68110437ac65` |

### D14–D16 原生 Markdown 与示例列表（2026-12-31 UTC）

`main` 的 `4356ee3d2e86e17ecde4237ee5cad36c5a775a06`，1.1.25（26）。`git push origin HEAD:refs/heads/main` 触发 [CI #52957500447](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52957500447)，已核对 `headSha`。未合并 `dev`，未安装、连接真实后端或发布。

- 只读核对：设备上的 Demo 与 `631bbfa` 预览应用 SHA-256 一致，该版本直接显示回复原文。新包单独使用 `dev.codexui.preview.markdown`，不覆盖 Demo。
- 从 `dev` 的 `e9e87ad` 复用 CommonMark 解析、纯文本短句直显、逐会话有界缓存、链接确认与复制逻辑，适配 `main` 的消息字段和阅读状态。增加 GFM 表格，列宽随字号调整，整表横滑。单表超过 256 格或整条超过 65,536 个 UTF-16 单元时显示原文。原文开关随本机显示设置保存。
- 离线回放增加标题、列表、强调与行内代码。复用 `ThreadList`，按需预览当前回放、代码与表格、失败回合和计时样例。200 项数据不进入真实会话列表，不传入真实后端、配置或批处理回调。
- 本地 `git diff --cached --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。必测清单覆盖直连 17 项、主题与布局 8 项、Markdown 3 项。内存构造的完整报告通过，单项缺失、跳过、失败或异常的 112 份报告均被拒绝。
- `app-server-contract` 通过：[隔离报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52957500447/artifacts/18326887729) 的 CLI `0.178.0`、12 份协议定义、5 条脱敏帧；构造样例与代码一致。
- `test-and-package` 通过：引擎 30/30、设置页冒烟检查、模拟桥接 1/1。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52957500447/artifacts/18327171562) 的 24 个文件与提交逐字节一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 99/99，含 Markdown 13/13、传输 40/40。[普通 APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52957500447/artifacts/18326127757) 的 11 个 DEX 含解析器、表格扩展与渲染器，不含模拟服务，未打包协议样例。归档摘要、APK 版本、SHA-256 与 CRC 复核通过。
- `android-compose-device` 通过：`gradle -PcodexPreview=markdown connectedDebugAndroidTest --no-daemon`，[Android 14 模拟器 28/28](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52957500447/artifacts/18326083229)，116.734 秒，无跳过。覆盖窄屏大字明暗主题、代码与原文复制、链接确认和取消、宽表横滑与原文切换、预览与历史分页、正文终态修正、示例列表跨区勾选与返回。流式 200 行、600 个增量，3,069 ms，缺失、重复、无效均为 0；历史滚动 29 帧，P95 133,494 μs，丢失报告 0。长代码 120 个增量，完整解析 2 次，解析累计 4,130 μs、用例内更新耗时 303 ms。只作模拟器回归参考，不代替真机验收。
- `bash tests/native/package-preview.sh` 复核 [Markdown 预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52957500447/artifacts/18327036560) 的包名、标签、桌面入口和仪器目标。两包签名证书 SHA-256 均为 `fdaf2b7ffb72939aacc2b2770e38d14dcb7ba4206be7659bb902963bd7f26c8f`。分段下载后在内存中核对归档摘要、APK 清单、CRC、版本及协议样例隔离。仅将应用 `codex-ui-1.1.25-preview-4356ee3.apk` 存到公共下载目录，`sha256sum` 复核与 CI 相同，原 Demo 文件不变。

| `4356ee3` 产物 | SHA-256 |
|---|---|
| `codex-ui-android.apk` | `dfca9a6e8c62f4aed657fa8a63ba1f4c94f7abefb3ccfbf2556d11c64a806c48` |
| `codex-ui-preview.apk` | `8ec4dd2e6280d2a4b10e3a2dc6f66a736e6987716bdddf3bd9eeaa507e2d4a3d` |
| `codex-ui-preview-test.apk` | `e4b4a4f02c9f565e2d7c2a0e1890b746a2698cfc06b940a702198ce57d0098e6` |
| `codex-ui.zip` | `3606425ae62042c7f59d0ba83b5c3764a84e5fa74b6da294d238252fa0f66511` |

### D13–D14 离线体验（2026-12-31 UTC）

`main` 的 `631bbfa1288b3eed4cf0b5466f74442cd5858e32`，[CI #52953102244](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52953102244)，1.1.24（25）。`git push` 超时后，核对远端父提交 `d333ffb`，用 `gh api` 上传同一棵文件树、同一提交并快进主线。由 `push` 触发构建，未启用 `dev` 的手动验证、性能对照或发布。

- 从未连接的首页进入独立回放。`DemoConversation` 按帧提供本地数据，`OfflineDemo` 复用聊天的 `Conversation`、过程条、输出和显示设置。模拟数据不进入连接、插件或历史路径。中断保留当前输出和已有正文，退出回到原草稿。
- 本地 `git diff --cached --check`、`bash -n tests/native/connected.sh` 和 `python3 -B tests/native/test_verify_preview.py`（6/6）通过。必测清单与源码一致：直连 17 项、主题与布局 7 项。内存构造的完整报告通过，单项缺失、跳过、失败或异常的 96 份报告均被拒绝。
- `app-server-contract` 通过：[隔离报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52953102244/artifacts/18323728785)校验通过，CLI `0.178.0`，12 份协议定义。
- `test-and-package` 通过：引擎 30/30、设置页冒烟检查、模拟桥接 1/1。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52953102244/artifacts/18325190858) 校验通过，24 个文件与提交一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 84/84，含传输 40/40、离线体验 2/2。[普通 APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52953102244/artifacts/18324028724) 在内存中核对归档、SHA-256 与 CRC。
- `android-compose-device` 通过：`gradle -PcodexPreview=demo connectedDebugAndroidTest --no-daemon`，[Android 14 模拟器 24/24](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52953102244/artifacts/18325980273)，148.569 秒，无跳过。`offlineDemoKeepsOutputAndRestoresDraft` 用时 4.695 秒。流式 200 行、600 个增量，2,657 ms，缺失、重复、无效均为 0。历史滚动 29 帧，P95 169,073 μs，丢失报告 0，仅作模拟器回归参考。
- `bash tests/native/package-preview.sh` 核对 [Demo 预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52953102244/artifacts/18325775587) 的包名 `dev.codexui.preview.demo`、标签、入口及仪器目标。两包的签名证书 SHA-256 同为 `0e7f7196b69486e1db91fae63d2a6f229deaf49050a892325148f6368b151782`。内存核对下载归档摘要、APK 清单、版本、CRC 和测试样例隔离。仅交付应用 `codex-ui-1.1.24-preview-631bbfa.apk`，`sha256sum` 复核一致，旧版 Layout 保留。

| `631bbfa` 产物 | SHA-256 |
|---|---|
| `codex-ui-android.apk` | `49bc0303d97eb0705f2abc79079963e3894b774817109e7d90a0d0b600f8c67a` |
| `codex-ui-preview.apk` | `28c1b7a3558177b1e262e6d447c58a71b55f580e4c35cf97c7da38292faeb7a9` |
| `codex-ui-preview-test.apk` | `4bd2159bae7a658839e1a480e63f4d2e5364bc9973e4ef16fa8a98795f3c13c1` |
| `codex-ui.zip` | `993fc55273a38c15483a56c58107e675944dfd2ca0fc48e87be20c052cc68954` |

### D12–D14 抽屉提示、单项缩放与阅读状态（2026-12-31 UTC）

分支 `native/d12-drawer-checks`，`839d34a3c7f6a85c2e9f6c11084032e0019f3656` [CI #52941813222](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52941813222)。`git push` 遇到 TLS 断连，改用 `gh api` 按原父提交、树和提交号快进分支；执行 `gh workflow run ci.yml --ref native/d12-drawer-checks`，核对 `headSha`。

- 抽屉显示连接状态和离线提示，顶栏色点补充朗读名称。新建对话是动作，不再显示为选中的页面。五个菜单入口分别应用局部缩放，保留已保存的新建、历史和设置偏好键。
- 同一后端和会话在切页时保留滚动位置、已展开的过程及输出。只读预览即使与聊天的会话、回合和条目 ID 全部相同，展开状态也不互通。不落盘保存输出。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh` 和 `python3 -B tests/native/test_verify_preview.py`（6/6）通过。必测清单与源码一致：直连 17 项、主题与布局 6 项。内存构造的完整报告通过，逐项模拟缺失、跳过、失败和异常的 92 份报告均被拒绝。
- `app-server-contract` 通过：[隔离报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52941813222/artifacts/18319749529) 与 `1d1bcc5` 相同，CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`。
- `test-and-package` 通过：引擎 30/30、设置页 smoke、模拟桥接 1/1。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52941813222/artifacts/18318599961) 的 24 个文件与提交一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 82/82，含传输 40/40。[普通 APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52941813222/artifacts/18318669306) 和网页 ZIP 下载后 SHA-256、CRC 均通过。
- `android-compose-device` 通过：`gradle -PcodexPreview=layout connectedDebugAndroidTest --no-daemon`，[Android 14 模拟器 23/23](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52941813222/artifacts/18319867698)，104.403 秒，无跳过。含遮罩焦点、审批收起后切页、抽屉独立缩放和触控、切页期间收到正文与输出、同会话预览隔离。流式 200 行、600 个增量，2,218 ms，缺失、重复、无效均为 0。历史滚动 28 帧，P95 133,532 μs，丢失报告 0；仅作回归记录。
- `bash tests/native/package-preview.sh` 核对 [Layout 预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52941813222/artifacts/18319787887) 的包名 `dev.codexui.preview.layout`、标签、入口及仪器目标。验签证书 SHA-256 同为 `a4b2db4029e522bc3fc9acb1e8cf64289a4eebe1b64764c07f6b373a1ef8d7bd`，与 `1d1bcc5`、`10e806e` 同包名异签，不覆盖安装。内存中校验归档摘要、APK 校验清单和 CRC，协议样例仅在测试 APK 中。仅将应用 APK 以 `codex-ui-1.1.1-preview-839d34a.apk` 保存到公共下载目录，`sha256sum` 复核一致。

| `839d34a` 产物 | SHA-256 |
|---|---|
| `codex-ui-android.apk` | `19b4eebde6760e0fc424de0e977bbf32ef33fba6aed19c23acfbc34ff44edb18` |
| `codex-ui-preview.apk` | `c41d34891080f006bdd6dd64ae4717d4fd90d488a686ad830f941fa8fa7fb56e` |
| `codex-ui-preview-test.apk` | `d71d7fad261782c589b48fc2a0800a7727436ec24b15ea6aad8a1d3c7e77cbf7` |
| `codex-ui.zip` | `dfc512b2da4804c6061afbef4965fb24729c6ee1874229aac6a51601b74bedcb` |

### D13–D15 Layout 复验（2026-12-29 UTC）

分支 `ci/native-direct-compact-activity-20261229`，`400e1c990c77a284d21576ef70d00d8216f2e340` [CI #52495287395](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52495287395)。修正 `eb6138d` 仪器测试的正文预期和滑动起止点后，四项均通过。

- `app-server-contract`：隔离 CLI `0.178.0`，12 份 schema、5 条脱敏帧、空 `thread/list`；构造样例与仓库一致。`test-and-package`：网页回归与打包通过。
- `android-native-apk`：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 82/82，含 WebSocket 40/40。
- `android-compose-device`：`gradle -PcodexPreview=layout connectedDebugAndroidTest --no-daemon`，Android 14 模拟器 [17/17](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52495287395/artifacts/18133399494)，68.68 秒，无跳过。200 行、600 个增量，1,642 ms，缺失、重复、无效均为 0。200 行列表滚动采到 29 帧，P95 168,386 μs，丢失报告 0；不能据此判定真机流畅度。
- CI 校验了 [Layout 应用和仪器包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52495287395/artifacts/18134835453) 的包名、入口和仪器目标，两个签名证书 SHA-256 均为 `14980e3ef338ed4c778cea2ce716351d6a7684fa4bb730745c3fa8e4b77a0513`。下载后 `sha256sum -c` 与 CRC 检查通过，协议样例仅在仪器包中。

| `400e1c9` 产物 | SHA-256 |
|---|---|
| `codex-ui-android.apk` | `0cc029ccaeccd1ce2aeb663531d44e941d0ffafa0f76668026e6e8b5fd154933` |
| `codex-ui-preview.apk` | `e17f7c15abe7e52538834f4e1a88d1167010e488a0a6a6aa9a509d164251906d` |
| `codex-ui-preview-test.apk` | `1a6f9e7163cb84441ca9ba802b78ebda40ccd10802ab8236d65d493f94089700` |
| `codex-ui.zip` | `9f81a3730d648bd7ee95d4dc7092a88afe43a8bd990b90eab25503dab7ab13ff` |

### D13、D15 窄屏多选（2026-12-29 UTC）

同分支 `cd0f9461bd9f73137d2a713cb336e98ac16fc7de` [CI #52497931823](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52497931823)。`git push` 超时后通过 GitHub Git 数据接口核对文件树及完整提交号，快进工作分支，执行 `gh workflow run ci.yml --ref ci/native-direct-compact-activity-20261229`。

- 列表按可用宽度、字号和触控空间统一决定两区布局。宽度不足时将右侧「预览」切换为带同名无障碍标签的图标；切换多选不改变布局模式，也不在普通浏览时为勾选框留空。
- 新增必测项 `narrowHistoryKeepsTitleAndPreviewUsableDuringSelection`，用合成会话模拟 280 dp 窗口、160% 系统字号、130% 全局和局部倍率，检查长按、目标大小、边界、只读预览及取消后的宽度恢复。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过，核对源码和必测清单均为 18 项。XML 检查器拒绝旧版 17 项报告，以及逐项模拟缺失、跳过、失败、异常的 72 种报告。
- `app-server-contract` 通过：隔离 CLI `0.178.0`、12 份 schema、5 条脱敏帧和空 `thread/list`，构造样例与提交一致。`test-and-package` 通过：`codex-ui.zip` 的 24 个文件逐一与提交相符，SHA-256 `8ced029d424e6737c7e6b31242ca99ff3b133cdf588169503b013d5b4527863e`。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 82/82（含 WebSocket 40/40）。[普通包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52497931823/artifacts/18134149826) `codex-ui-android.apk` SHA-256 `ba26796110271806fbc55c9aa220badbafc238e1d040dc4b50f1b4bb95109aa5`。网页 ZIP 和普通包均已下载验证 SHA-256 与 CRC。
- `android-compose-device` 失败：`gradle -PcodexPreview=layout connectedDebugAndroidTest --no-daemon` [17/18](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52497931823/artifacts/18135522032)。新用例测到勾选框节点 132 × 111 px，未达到要求的 132 × 132 px。200 行、600 个增量，3,112 ms，缺失、重复、无效均为 0；滚动 29 帧，P95 150,340 μs，丢失报告 0。此提交没有生成试用包。

### D13、D15 勾选热区复验（2026-12-29 UTC）

同分支 `405ea08fab028cb6a6070c0d6974e8426cd44dd5` [CI #52499189083](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52499189083)。改为由整个单元格提供唯一的勾选操作，保留图形的局部缩放；测试保留 48 dp 边界断言，并点击距单元格上缘 2 px 的留白。核对文件树与提交号后通过 GitHub Git 数据接口快进，重跑 `gh workflow run ci.yml --ref ci/native-direct-compact-activity-20261229`。

- `app-server-contract` 通过：隔离 CLI `0.178.0`，12 份 schema、5 条脱敏实测帧、空 `thread/list`；构造样例与仓库一致。
- `test-and-package` 通过：引擎 30/30、设置页 smoke、模拟桥接 1/1。`codex-ui.zip` 的 24 个文件与提交一致，SHA-256 `0f2e26f15afe0186ea952d902e0685c05edf3ed09822200b09fdcc5abeb1c2a3`。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon` JVM 82/82，含传输 40/40。[普通包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52499189083/artifacts/18135796109) `codex-ui-android.apk` SHA-256 `b65e79952290149871acde6a77314f844fbb761e6125217e944c2c37390dc58e`。网页 ZIP 和普通 APK 的 `sha256sum -c` 与 CRC 均通过。
- `android-compose-device` 失败：`gradle -PcodexPreview=layout connectedDebugAndroidTest --no-daemon` [17/18](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52499189083/artifacts/18135608223)。窄屏触控用例通过；`newThreadsRemainVisibleBeforeIndexing` 在 `DirectUiTest.kt:153` 按文字查找「加载更多会话」时，Compose 遍历语义树触发 `SnapshotStateObserver` 跨线程访问异常。流式 200 行、600 个增量，2,600 ms，缺失、重复、无效均为 0；滚动 29 帧，P95 150,145 μs，丢失报告 0。未生成试用包。

### D11、D13、D15 分页与窄屏联合复验（2026-12-29 UTC）

分支 `ci/native-direct-compact-activity-20261229`，`c4686be0750154d767256df4e4de1d6682e69b97` [CI #52500414095](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52500414095)。核对提交与文件树后快进工作分支，执行 `gh workflow run ci.yml --ref ci/native-direct-compact-activity-20261229`。

- 仅改仪器测试：等待首批 60 行加载完成，按 `more`、`thread:A` 两个稳定键定位，检查分页入口可用、列表没有跳回顶部、移区后服务端标题可见且保留原勾选。应用源码与 `405ea08` 一致。
- `app-server-contract` 通过：隔离 CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`，构造样例与提交一致。`test-and-package` 通过：引擎 30/30、设置页 smoke、模拟桥接 1/1；网页 ZIP 中的 24 个文件与提交逐字节一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 82/82，含传输 40/40。[普通包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52500414095/artifacts/18134653733)和网页 ZIP 的 SHA-256、CRC 均通过。
- `android-compose-device` 通过：`gradle -PcodexPreview=layout connectedDebugAndroidTest --no-daemon`，Android 14 模拟器 [18/18](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52500414095/artifacts/18136760373)，110.614 秒，无跳过。分页移区和窄屏勾选边缘点击均通过。200 行、600 个增量，3,798 ms，缺失、重复、无效均为 0。200 行滚动采到 30 帧，P95 216,945 μs，丢失报告 0。
- [Layout 应用和仪器包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52500414095/artifacts/18134179979)的包名、标签、入口和仪器目标经 CI 核验，签名证书 SHA-256 均为 `e7c21593409e71a7b44e659c247793a2d41dc3d7fbf9d25d66818322e487f8c8`。下载后 `sha256sum -c SHA256SUMS` 和 CRC 通过，协议样例仅在仪器包中且与提交一致。

| `c4686be` 产物 | SHA-256 |
|---|---|
| `codex-ui-android.apk` | `17cc89f84ddda3592a9060978b99b7b0365f0307f35686c682ce3d0503b6743f` |
| `codex-ui-preview.apk` | `6dc15be9c0ad94d5b338342ecdb4ae23238570ae3702f70d867c05254279cc44` |
| `codex-ui-preview-test.apk` | `836538f5759f3bba3462e0b723075dd058681eb595a1a32e6c44b43127848a30` |
| `codex-ui.zip` | `c53fc7b1fab189265c7c957f22fa2e769c996243a98997ead42890e631984f0b` |

### D13 窄屏输入区触控（2026-12-29 UTC）

分支 `ci/native-direct-compact-activity-20261229`，`10e806eed8500c6d48bba21558d7c1c5abc5593f` [CI #52531587922](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52531587922)。`git push` 后核对远端提交，执行 `gh workflow run ci.yml --ref ci/native-direct-compact-activity-20261229`。

- 输入框按系统密度保留至少 48 dp 高度，图标按钮保留至少 48 × 48 dp 的触控区域。`compactComposerKeepsInputAndTurnActionsReachable` 在 280 dp 宽、全局和局部均为 80% 时检查输入、发送、插话和中断的尺寸与边界；通过模拟回环发送消息，点击按钮左缘并核对中断的回合 ID。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。源码与 CI 必测清单均为 19 项。旧版 `c4686be` 的 18 项报告被判缺项，逐项模拟缺失、跳过、失败和异常的 76 份报告均被拒绝。
- `app-server-contract` 通过：[隔离契约报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52531587922/artifacts/18149930007) 中 CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`，构造样例与提交一致。
- `test-and-package` 通过：引擎 30/30、设置页 smoke、模拟桥接 1/1。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52531587922/artifacts/18147608967) 的 24 个文件与提交逐字节一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 82/82，含传输 40/40。[普通包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52531587922/artifacts/18149475917) 的 11 个 DEX 不含仪器测试类和模拟服务，未打包协议样例。普通包和网页 ZIP 的 SHA-256、CRC 均通过。
- `android-compose-device` 通过：`gradle -PcodexPreview=layout connectedDebugAndroidTest --no-daemon`，Android 14 模拟器 [19/19](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52531587922/artifacts/18147434959)，102.046 秒，无跳过，窄屏输入区用例 8.438 秒。流式 200 行、600 个增量，2,890 ms，缺失、重复、无效均为 0。200 行列表滚动采到 29 帧，P95 152,069 μs，丢失报告 0；不作真机性能结论。
- `bash tests/native/package-preview.sh` 验证 [Layout 预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52531587922/artifacts/18149955519) 的包名 `dev.codexui.preview.layout`、标签、桌面入口及仪器目标，两个 APK 均通过验签，证书 SHA-256 同为 `246f3b10d3ed5a3c39eb63f9176dc6a62625c96bf1c928790ca1d8410ba23600`。下载后 `sha256sum -c SHA256SUMS` 和 CRC 通过，测试类、模拟服务和协议样例只出现在仪器包。与 `c4686be` 同包名异签，不覆盖旧版。

| `10e806e` 产物 | SHA-256 |
|---|---|
| `codex-ui-android.apk` | `fe235619aab3dc7de7f2674678a37e64b23ac09683bb941caad97f9b71589b2a` |
| `codex-ui-preview.apk` | `509d2edf6fd1948c1652e0878b77cd5ab174975cc3c302fba5c9c6f6e2bc9abe` |
| `codex-ui-preview-test.apk` | `b0da0f6d71459b3226de437654750c065137d0e3525cd2296777bec7d1d168f0` |
| `codex-ui.zip` | `26baa1c4adc978241b759612eeebaf58066d907295d83fb7a54fdfe83e5a3636` |

### D11 缺项复现与修复（2026-12-29 UTC）

- `945b434` [CI #52482423405](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52482423405)：协议、网页和普通包通过，JVM 70/70，普通 APK SHA-256 `a71004ff5ffbda185d341b4c158ef9b46682db8ceca2ef24da442ba9001a23c2`。`android-compose-device` 8/9；下载 XML 核对 `DirectUiTest.kt:106`，连续创建 A、B 后旧会话可见，`threadCheck:B` 不可见。仅模拟列表延迟，不能推断服务端丢失数据。
- 修复：以 `thread/start` 的有效返回值为准，按规范化端点在内存暂存未收录项。列表索引到对应 ID 后合并、移区；不向后端补发消息。手动断开时清除勾选，自动重连保留；不跨进程缓存会话内容。新增分页中移区、重连、模拟插件、创建失败和移除竞态回归。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。内存模拟验证 `connected.sh` 的 XML 检查器接受完整 10 项报告，拒绝 40 种单项缺失、跳过、失败或异常的报告。

### D11 修复版验证（2026-12-29 UTC）

分支 `ci/native-direct-d11-20261229`，提交 `52cf048c64c19e8b6ded4a9925022c66335e23b5`，[CI #52483525490](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52483525490)。

- `app-server-contract` 通过。核对 `contract.json`：隔离 CLI `0.178.0`、12 份 schema、5 条脱敏实测帧、空 `thread/list`，构造样例与提交一致。
- `test-and-package` 通过。引擎 30/30、设置页 smoke、模拟桥接 1/1，网页 ZIP 通过 SHA-256、CRC 校验，24 个文件逐一对照提交一致。
- `android-native-apk` 通过。`gradle testDebugUnitTest assembleDebug --no-daemon` JVM **74/74**，含 reducer 8/8、WebSocket 40/40。下载[普通包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52483525490/artifacts/18128751631) `codex-ui-android.apk`，17,286,968 字节，SHA-256 `fd0ed74420e878fa74f72f4e894c7a81737ad620eb868a96cf471c7d66dd201f`，与 CI 日志及 `sha256sum -c` 一致。CRC、清单、资源、11 个 DEX 及测试类和样例隔离检查通过。
- `android-compose-device` 通过。`gradle -PcodexPreview=true connectedDebugAndroidTest --no-daemon`，核对[仪器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52483525490/artifacts/18128672199) XML：Android 14 模拟器 **10/10**，61.939 秒，无跳过。连续创建、恢复失败重试、重连、60 行列表移区与勾选 11.275 秒；首条发送、插件新建及空页和刷新失败 4.022 秒。流式 200 条、600 个增量，2,610 ms，缺失、重复、错误均为 0。
- `bash tests/native/package-preview.sh` 在 CI 验证[预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52483525490/artifacts/18128866876)的清单、入口、仪器目标与签名。两包证书 SHA-256 同为 `5ae4523465d0722590f9db7ed21e0408405f872dcd0fdb8528246bcfa026be2f`。应用包 `codex-ui-preview.apk` SHA-256 `7f0d973b501d0d79bee237c8a4787308b7044b59d9ed010095c1e1e347bc9458`，仪器包 `codex-ui-preview-test.apk` SHA-256 `b90477ef2575832a6a67f99dd331540cd89a7b12a08ffc5f2cf822192c2dca38`。

下载同批预览包后 `sha256sum -c SHA256SUMS`、CRC 检查通过，D11 仪器用例和协议样例只在测试包中。本次使用模拟数据，未安装到真机、连接个人后端、合并或发布。

### D10 工作区推进（2026-12-29 UTC）

- 接入 `thread/archive`、`thread/delete` 的固定 `threadId` 请求，批量操作在连接会话内串行执行并锁定选择，失败项保留勾选和错误提示。
- 会话状态新增每会话模型/思考档位持久化；切换或恢复时校验模型能力，显式选择“服务端默认”不会被改写成模型默认档位。
- 历史列表已接入右侧预览、会话菜单配置、多选框和下拉批量菜单；删除有确认弹窗，刷新和分页不会丢弃需要复核的勾选项。
- 新增 ChatApi、reducer、传输固定 ID 和 Compose 回归覆盖。当前环境无 JDK/Android SDK，尚未声称本地编译通过；下一步提交同一分支并运行完整 CI，设备验收仍按 D8 授权要求执行。

### D10 CI 与并发移除复验（2026-12-29 UTC）

- `ci/native-direct-d10-20261229` 的 `9cf21699de0730839b6cfbb4534acec6722c52f7` [四项 CI](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52459477661) 通过。`gradle testDebugUnitTest assembleDebug --no-daemon` JVM 66/66；`gradle -PcodexPreview=true connectedDebugAndroidTest --no-daemon` Android 14 模拟器 7/7（48.872 秒），流式 200 条、600 个增量、3,657 ms，缺失、重复、错误均为 0。CLI `0.178.0` 契约 12 份 schema，隔离列表为空；构造样例与提交一致。
- 下载核对普通 APK、[预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52459477661/artifacts/18119482060)和网页 ZIP，`sha256sum -c` 与 CRC 通过。`codex-ui-android.apk` SHA-256 `37136c165f549b39ddea9dd8e8c2574d3db981b9d97fe42ab62724283e752791`，`codex-ui-preview.apk` `bb14c88494d4e9fba1247cb2491927520bae8365fdc63d66723d9a0218f7e253`，`codex-ui-preview-test.apk` `f8d5bb9c0360661f9a2b664868258909db309e591ae9910c0434892bbc4aa437`。本次预览证书不同于 D9，不覆盖或卸载已安装的包。
- 从上述提交创建 `ci/native-direct-d10-validation-20261229`。归档/删除通知使目标会话的在途恢复、列表旧记录和待审批失效；删除弹窗固定待确认 ID，选择变化后须重新确认；逐行展示失败信息，保留勾选。补充 MockWebServer 和 Compose 回归，`connected.sh` 要求两个 D10 用例均通过。`git diff --check`、`bash -n tests/native/connected.sh`、Python AST 和 JSON 解析通过；待同提交四项 CI，不执行本地真实操作。

### D10 并发移除 CI 记录（2026-12-29 UTC）

分支 `ci/native-direct-d10-validation-20261229`，提交 `fdee4b6c78a85ad7f86ceab9c79fe8ddd997f0e3`，[GitHub Actions #52462539307](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52462539307)。

- `app-server-contract` 通过。下载核对隔离报告：CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`。新增的 `thread/archived`、`thread/deleted` 属构造通知，未实际操作会话。
- `test-and-package` 通过。引擎 30/30、设置页 smoke 和模拟桥接 1/1；网页 ZIP 的 SHA-256、CRC 和 24 个文件内容均通过核对。
- `android-native-apk` 通过。`gradle testDebugUnitTest assembleDebug --no-daemon` JVM 70/70，含传输 38/38。下载[普通包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52462539307/artifacts/18120850421) `codex-ui-android.apk`，17,270,584 字节，SHA-256 `834e53a212a2e3626f06a78d769d6983ee8d2463a1ccf6990218718138ad992b`。`sha256sum -c`、CRC、清单、资源及 11 个 DEX 检查通过。
- 本地 `python3 -B tests/native/test_verify_preview.py` 6/6。内存模拟 `connected.sh` 的报告检查：接受完整 8 项，拒绝上一版 7 项报告及 24 种单项跳过、失败、异常情况。
- `android-compose-device` 通过。`gradle -PcodexPreview=true connectedDebugAndroidTest --no-daemon` 在 Android 14 模拟器 8/8，[仪器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52462539307/artifacts/18119563373) 73.911 秒，无跳过。删除确认、部分失败和重试 18.673 秒；预览、配置、模拟发送与归档 9.387 秒。流式阶段 3,843 ms，200 条消息、600 个增量，缺失、重复和错误均为 0。
- `bash tests/native/package-preview.sh` 验证[预览应用与仪器包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52462539307/artifacts/18121110523)的清单和签名，证书 SHA-256 均为 `e664ac17fc3cf15348caa757ce59e14c6bcb38e9da28c762d708eb1856b9a492`。下载后 `sha256sum -c SHA256SUMS`、CRC、测试代码和样例隔离检查通过。APK 本体 SHA-256：
  - `codex-ui-preview.apk`：`3c0accf89731f95fe3045555df5938dacb4143d5957bfda54fdf0c1da5917f03`
  - `codex-ui-preview-test.apk`：`a47110b53cc5ecb61f0dbf8c2f3f535a5b560a7caf95ccf90ba5670a49bfeade`

未合并、发布或安装。下一步在允许安装且无签名冲突的设备用同一批预览包和模拟数据复核 D9 明暗模式、D10 长列表和失败项可读性。D8 同机真实消息、重启后端及其他真实动作仍需明确授权，不用个人历史做删除测试。

### 第一项可交付结果：D1

在隔离的 CI 环境记录 `codex --version`、`codex app-server --help` 和 `codex app-server generate-json-schema --out ./schemas` 的结果。启动仅监听回环的实际 `app-server`，由测试客户端执行握手及 `thread/list`，验证响应可解析后关闭进程。无需启动旧桥，不使用个人会话、账号凭据或真实模型请求。按用户安全约束不在本地运行真实后端，不发送模型请求，不打开新会话。升级时明确指定版本后重跑，不静默换成最新版。

将握手、错误、流式增量和服务端请求整理成可复用的测试样例；实测帧与按 schema 构造的样例分开标注。**D1 只验证服务端契约；D2–D3 才验证 APK 客户端。**

CI 的 `app-server-contract` 在安装依赖后以普通用户运行一次性 Docker 容器，`--network none` 仅保留回环。不挂载宿主的账号目录、项目或凭据，只读挂载探针和构造样例。请求只允许 `initialize`、`initialized`、`thread/list`，会话列表必须为空。检查同名产物 `contract.json` 的 `version`、`help`、`validatedSchemas`、`observedRedacted` 和 `constructed`；后两者分别为脱敏实测帧和构造样例。不得把后者当作模型或审批的实测结果。

## 直连版验收场景

### D2–D3：能建立可信连接

- 无 `server.mjs` 时，APK 能从「未连接 → 连接中 → 初始化中 → 就绪」进入可用状态。主动断开后停止重试。旧桥占用端口、后端未启动、鉴权失败、协议不兼容和超时分别给出可操作的提示。
- 鉴权模式先支持 `--ws-auth capability-token --ws-token-file <绝对路径>`。令牌在 WebSocket 握手时通过 `Authorization: Bearer …` 提交，与 Codex 账号登录分离。默认不保存令牌；不得放进 URL、普通偏好设置、日志、插件或 CI 产物。鉴权失败不降级为匿名重试。
- 自动化覆盖：一次连接只初始化一次、响应乱序、同号双向请求、服务器拒绝、格式异常、迟到的响应，以及握手完成前点击发送。

### D4–D6：聊天、审批和恢复

- 使用 `thread/list`、`thread/start`、`thread/resume` 管理会话。按目标版本的分页接口补齐历史；只读预览与恢复实时订阅分开。工作目录来自后端或用户明确选择，不沿用桥进程的 PID 或猜测路径。
- `model/list` 驱动模型及推理强度。用 `turn/start` 发送、`turn/steer` 插话、`turn/interrupt` 中断，验证成功、失败及中断三种终态。`LazyColumn` 使用稳定 ID；增量与终态合并，保留推理、工具输出及真实 Token 用量。
- 审批展示来源会话和具体动作，敏感答案不写入日志或持久化状态。回复后防止重复提交，处理 `serverRequest/resolved`，并测试在另一客户端解决请求的情况。
- 意外断线采用有上限、带随机抖动的退避重连；每次重新握手。隔离旧连接回调，按后端地址保存最近会话 ID。仅对原会话尝试 `thread/resume`，恢复失败保留草稿并允许手动选择，不自动新建。
- 历史同步期间按会话、回合和条目 ID 合并实时事件；不假定断线期间所有增量都可找回。发送结果不确定时先同步并提示用户核对，不自动重发消息、审批、归档或删除。

### D7：插件可用且不误触发

验证脚本保存、重开、手动运行、事件触发、分支、循环、函数、异步动作和停止。用模拟服务端覆盖白名单允许与拒绝、并发会话、快速完成、断线取消和重复通知。下例只作为交接测试脚本，默认关闭。测试要求 `api.wait` 返回所等回合的事件，`ctx.lastAgentText` 在新回合开始时清空，不得把旧回复当总结。任一步失败、中断或缺少总结时不得归档原会话。

```js
if (ctx.threadId && !ctx.busy && (ctx.turns >= 90 || (ctx.free != null && ctx.free < 30000))) {
  var old = ctx.threadId;
  var turn = await api.send("总结当前进度，供下一个会话接手");
  var done = await api.wait("turn/completed", 180000);
  if (ctx.threadId != old || done.params.turn.id != turn || done.params.turn.status != "completed") return null;
  var summary = ctx.lastAgentText;
  if (!summary) return null;
  var next = await api.newThread({});
  if (!next || next == old) return null;
  var handoff = await api.send("接手上一会话：\n" + summary, { threadId: next });
  var ack = await api.wait("turn/completed", 90000);
  if (ctx.threadId != next || ack.params.turn.id != handoff || ack.params.turn.status != "completed") return null;
  await api.archive(old);
}
```

### D8：交付条件

1. 每个任务随代码提交回归测试。GitHub Actions 在 `android/` 运行 `gradle testDebugUnitTest assembleDebug --no-daemon`，另跑真实 CLI 握手和模拟 WebSocket 服务端测试。网页端保留 `test-and-package`，不作为 APK 直连证明。
2. 在 CI 模拟器运行 `gradle connectedDebugAndroidTest`，覆盖连接、长列表持续增量、回合控制、表单、模型和插件；记录测试规模、耗时及丢失或重复条目数。模拟器内的回环服务须运行在设备侧，或显式转发到测试服务。
3. 对同一提交的 APK 单独记录同机 Termux 验收：不开 Node 桥，完成连接、消息往返、断线恢复。涉及真实模型或真实动作须先取得用户授权；未验证的项目保留 `[~]`，不以构建成功替代。
4. 三语 README 分开说明新 APK、旧桥接版和网页端启动方法、端口冲突、鉴权与版本限制。记录提交、CI 链接、APK 文件名和校验值；合并、打标签与发布另行授权。

## 桥接版基线（历史状态，不用于直连验收）

分支 `ci/native-android-20261227` 的 `109d9c5` 已通过 [GitHub Actions 构建](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52140552800)，记录时未合并到 `main`。该 APK 无 WebView，但仍需 `server.mjs`。旧版运行和回退使用这份 APK 及配套桥，不把其测试结果计入 D 系列。

| ID | 旧版状态 | 已有实现或结果 |
|---|---|---|
| N0 | [x] | Kotlin、Compose + Material 3、OkHttp、`kotlinx.serialization`、StateFlow + reducer |
| N1 | [x] | 原生入口、主题、Debug APK 构建通过 |
| N2 | [~] | 桥接 WebSocket 客户端，待 D2 替换 |
| N3 | [~] | 事件模型、历史恢复与 reducer |
| N4 | [~] | 稳定 ID 的会话列表，性能待测 |
| N5 | [~] | 输入框、发送、插话与中断 |
| N6 | [~] | 审批与工具提问表单 |
| N7 | [~] | 模型、推理强度、设置和 Token 用量 |
| N8 | [~] | Kotlin 沙箱、SharedPreferences 存储、编辑器及事件触发，白名单边界与真机待验 |
| N9 | [~] | JVM 单测及模拟桥接测试通过；仪器与性能测试待补 |
| N10 | [~] | CI 已生成 Debug APK 和发行 ZIP，未发布 Release |

### 桥接版检查（2026-12-27）

- `git diff --check` 通过。用 Python `ElementTree`、`yaml.safe_load` 和 `json.loads` 解析清单、主题、工作流与测试 JSON，均通过；Kotlin 源码的括号、字符串边界和项目内导入名称静态检查通过。这些检查不替代编译。
- `android-native-apk`：在 `android/` 执行 `gradle testDebugUnitTest assembleDebug --no-daemon` 成功。下载 `codex-ui-apk` 后验证 APK 的 ZIP CRC、清单、资源及 DEX 中的原生入口、插件运行时和 ViewModel 均通过。
- `test-and-package`：`node tests/engine.test.mjs`（30/30）、`node tests/ui.smoke.mjs`、`node --test tests/bridge.test.mjs`（模拟 stdio）全部通过。下载 `codex-ui-dist` 后运行 `sha256sum -c codex-ui.zip.sha256` 通过。

### 直连工作区检查（2026-12-28，提交 CI 前）

- 已通过 `git diff --check` 和变更 Kotlin 文件的 UTF-8 检查；新增 MockWebServer 用例覆盖原生帧、单次握手、服务端请求、ID 类型隔离和未初始化拒绝。
- 本环境没有 JDK/Gradle/Node，未在本地执行 Android 编译或测试；不把静态检查当成 D2 验收，待 CI 运行 `gradle testDebugUnitTest assembleDebug --no-daemon`。
- 按用户安全约束没有启动或连接真实 app-server，没有发送模型请求，也没有创建新会话。
- D3 离线检查覆盖 capability-token 仅进 `Authorization` 头、URL 不含令牌、旧地址迁移建议和超时后初始化状态清理；仍待 CI 编译/运行单测。
- `python -B` 调用 `tests/native/contract.py` 的 `validate_samples`，用 `jsonschema.Draft7Validator` 对照 [rust-v0.178.0 官方 schema](https://github.com/openai/codex/tree/rust-v0.178.0/codex-rs/app-server-protocol/schema/json) 检查 `android/app/src/test/resources/app-server-0.178.0.json`：8 份 schema、10 项校验通过。`validate_response` 拒绝 6 个错误信封。未在本地运行探针入口。
- `git diff --check`、`yaml.safe_load`、`bash -n`（新增工作流脚本）、Python AST、XML 和 JSON 解析通过。未在本机执行 Gradle。

### 直连 CI 结果（2026-12-28 UTC）

分支 `ci/native-direct-d1-d3-20261228`，构建提交 `9c88141ccef86ce246988f67ab42a172fe69447d`，[GitHub Actions #52222705398](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52222705398) 成功。非标签构建，跳过发布。

- `app-server-contract`：容器禁用外网，`codex --version` 为 `codex-cli 0.178.0`。已下载并核对 `contract.json`：`--help` 含 `--listen`、`--ws-auth` 和 `--ws-token-file`；使用 CLI 生成的 8 份 schema 验证样例和实测响应，真实回环 `initialize` → `initialized` → `thread/list` 返回空列表。未创建会话、未请求模型。
- `android-native-apk`：`gradle testDebugUnitTest assembleDebug --no-daemon` 成功，JVM 29/29（传输 16、插件 4、reducer 2、历史 4、提问 3）。`codex-ui-apk` 中的 `codex-ui-android.apk` 为 17,172,020 字节，SHA-256 `9b7779e7c4d03b5e50fef32970d23b2aea8301a8f2b895b3bb0d63916a492084`。ZIP CRC、清单、资源及 11 个 DEX 检查通过；本机副本 `codex-ui-direct-9c88141.apk` 校验一致。
- `test-and-package`：`node tests/engine.test.mjs` 30/30，`node tests/ui.smoke.mjs` 通过，`node --test tests/bridge.test.mjs` 1/1；`sha256sum -c codex-ui.zip.sha256` 通过。
- 两条验证链独立：真实 CLI 对接隔离探针，Android 传输对接 MockWebServer。尚未实际安装 APK、运行仪器测试或在同机 Termux 联调。下一步 D4 先用模拟服务验证会话切换、分页与流式终态；真实模型调用仍须另行授权。

### D4 工作区检查（2026-12-28 UTC）

分支 `ci/native-direct-d4-20261228`，基于 `a8542d7`。预览只读最近 3 个回合；恢复后从 `turnsBackwardsCursor` 开始，每页请求 20 个回合。列表和历史分开翻页，未读完时 `ctx.turns` 为 `null`。同步只合并目标会话的实时通知，不将历史转发给插件。完整终态以服务端为准；没有条目起始事件时，增量和快照之间没有可证明的文本分界，不按相同后缀猜测去重。

- `git diff --check` 通过；`python -B` 检查 26 个 Kotlin 文件的 UTF-8、括号和项目内导入，解析 `tests/native/contract.py` 的 AST 和 JSON 样例，均通过。
- `python -B` 调用 `tests/native/contract.py` 的 `validate_samples`，以 `jsonschema.Draft7Validator` 对照 `rust-v0.178.0` 离线 schema，9 份 schema、24 项校验通过。新增 12 个请求样例均在模拟 WebSocket 测试中引用。D4 样例只做结构验证，不发给真实 CLI。
- 新增 9 个 JVM 用例（含 2 个 MockWebServer 用例），交给 CI 执行。未在本机启动后端、创建会话或请求模型。

### D4 CI 结果（2026-12-28 UTC）

分支 `ci/native-direct-d4-20261228`，提交 `80993de959e4ce5c91d9945be25c109671b285d5`，[GitHub Actions #52244337401](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52244337401) 成功。非标签构建，跳过发布。

- `app-server-contract`：下载核对 `contract.json`，CLI `0.178.0`，9 份 schema，12 条 D4 构造请求与仓库一致。隔离的真实 CLI 仅执行握手和空 `thread/list`，D4 聊天流程用模拟服务验证。
- `android-native-apk`：在 `android/` 执行 `gradle testDebugUnitTest assembleDebug --no-daemon` 成功。JVM 38/38（传输 18、ChatApi 3、reducer 4、历史 6、插件 4、提问 3）。`codex-ui-apk` 下 `codex-ui-android.apk` 为 17,204,788 字节，SHA-256 `884349a59efad481932a8c0565622a7c54d78b592705e6416015370ac3802ee7`。检查 ZIP CRC、清单、资源和 11 个 DEX，确认包含 `ChatApi`、`ThreadSync` 和直连客户端。本机副本 `codex-ui-direct-80993de.apk` 哈希一致。
- `test-and-package`：`node tests/engine.test.mjs` 30/30，`node tests/ui.smoke.mjs` 通过，`node --test tests/bridge.test.mjs` 1/1；下载网页 ZIP 后 `sha256sum -c codex-ui.zip.sha256` 和 ZIP CRC 检查通过。
- 下一步 D5：补齐审批与多题表单的模拟双向请求回归。尚未安装 APK、执行仪器测试或同机 Termux 联调，真实模型与真实动作仍须另行授权。

### D5 工作区检查（2026-12-28 UTC）

分支 `ci/native-direct-d5-20261228`，基于 `d77e0ba`。按连接和有类型的请求 ID 维护待处理队列，文件审批只展示同会话、回合、条目的最新完整变更。无补丁、扩大写入范围及不支持的动作只能拒绝。其他客户端解决、条目或回合结束、连接替换都会使旧操作失效。阻塞请求优先，可切换待处理项；回答仅在弹窗内暂存，不写偏好、插件事件或日志。

- `git diff --check` 通过。`python -B` 调用 `tests/native/contract.py` 的 `validate_samples`，使用离线 `0.178.0` schema 和 `Draft7Validator`，12 份 schema、39 项校验通过；`validate_response` 拒绝 6 个错误 ID。
- 新增 8 个模拟 WebSocket 用例和 3 个表单、队列及权限边界用例。下一步由 CI 执行 `gradle testDebugUnitTest assembleDebug --no-daemon` 和隔离契约任务。审批与回答均为构造样例；未在本地启动后端或执行真实动作。

### D5 CI 结果（2026-12-28 UTC）

分支 `ci/native-direct-d5-20261228`，提交 `16ee94d50924d1679c4aa09b195b5f24d9be42b0`，[GitHub Actions #52252537512](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52252537512) 成功。非标签构建，跳过发布。

- `app-server-contract`：从 `gh run view 52252537512 --log` 解析报告，CLI `0.178.0`、12 份 schema，`constructed` 与仓库样例一致。隔离实测仅握手与空 `thread/list`；审批和工具提问由模拟服务验证。
- `android-native-apk`：`gradle testDebugUnitTest assembleDebug --no-daemon` 成功。JVM 49/49（传输 26、表单与审批 6、ChatApi 3、reducer 4、历史 6、插件 4）。[codex-ui-apk](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52252537512/artifacts/18032975971) 已上传。日志与 API 一致：**外层 ZIP** 的 SHA-256 为 `e0ebbde54f279f37bafa83173a889ac4470fa951b6ce60cb200152280b40e52e`，不是 APK 哈希。
- `test-and-package`：`node tests/engine.test.mjs` 30/30，`node tests/ui.smoke.mjs` 通过，`node --test tests/bridge.test.mjs` 1/1。
- `gh run download` 在产物存储端 TLS 握手时返回 EOF，未核验 APK 文件、DEX 和网页 ZIP。网络恢复后可重试下载。未安装 APK 或进行真机联调。下一步 D6 先模拟断线、重新握手、原会话恢复和禁止自动重发。

### D6 工作区检查（2026-12-28 UTC）

分支 `ci/native-direct-d6-20261228`，基于 `a7e5b3e`。临时故障最多重试 6 次，各次退避上限为 1、2、4、8、16、30 秒，在上限的一半至上限间随机取值，握手成功且持续 30 秒后重置。后台保留健康连接、暂停重试，回前台重新安排。主动断开、鉴权失败或协议不兼容时停止；令牌只供当前连接及其重试在内存中使用。

按规范化地址保存最近确认的会话 ID。握手后只恢复原会话并合并历史同步期间的实时通知。恢复失败保留草稿并允许手动选择或新建。发送或插话确认丢失时不重发，提示核对后才能继续发送。不会重放审批、恢复旧插件任务或从历史触发插件。

- `git diff --check` 通过。`python -B` 调用 `tests/native/contract.py` 的 `validate_samples`，对照离线 `0.178.0` schema：12 份 schema、39 项校验通过。
- 新增 7 个使用实际连接管理逻辑的 MockWebServer 用例，待 CI 执行 `gradle testDebugUnitTest assembleDebug --no-daemon`。前后台为模拟生命周期信号；系统级切换与同机 Termux 联调留到 D8。

### D7 工作区检查（2026-12-28 UTC）

插件等待改为连接作用域的有界事件日志：`api.wait` 按连接、会话和目标回合匹配，并能消费注册前已快速完成的事件；重连会清空旧连接事件和等待项。插件仍只在前台、就绪、已确认会话上由实时事件触发，历史同步不转发给插件。`api.call` 收紧为只读方法及逐方法参数白名单，拒绝归档、删除、回合启动和嵌套 `config`/权限字段；插件数据按插件 ID 隔离。

- 新增 `PluginEventHubTest`（快速完成回放、连接边界、历史上限）和 `PluginCallPolicyTest`（只读白名单与嵌套参数拒绝）。
- `git diff --check` 通过；本环境没有 JDK/Gradle/Node，未在本地执行 JVM 测试或 APK 构建。CI 编译和 JVM 回归已由 #52280571851 完成；设备验收仍待 D8，未启动真实 app-server、发送模型请求或执行真实插件动作。

### D6/D7 CI 结果（2026-12-28 UTC）

分支 `ci/native-direct-d6-20261228`，提交 `aaa819996a5b63968b526d31fd9806752e0256ff`，[GitHub Actions #52280571851](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52280571851) 成功。`test-and-package`、`android-native-apk`、`app-server-contract` 均成功；非标签构建的 `attach-release-assets` 按设计跳过。

- `android-native-apk`：执行 `gradle testDebugUnitTest assembleDebug --no-daemon`。JVM **61/61**：`PluginCallPolicyTest` 2/2、`PluginEventHubTest` 3/3、`PluginRuntimeTest` 4/4、`ChatApiTest` 3/3、`CodexReducerTest` 4/4、`ThreadHistoryTest` 6/6、`UserInputTest` 6/6、`CodexWebSocketClientTest` 33/33。APK 产物 `codex-ui-android.apk`（artifact `18042234524`，外层 ZIP 17,237,710 字节）；已提取 APK 17,237,556 字节，SHA-256 `37ce78b7e00ac45f198321b718b41e851706dbe91ff0793a88ad951d0e4573dc`。
- `app-server-contract`：artifact `18044216310`，报告中的 CLI 为 `codex-cli 0.178.0`，12 份 schema 校验通过，实测脱敏帧 5 条；隔离探针只执行握手和空 `thread/list`，未创建会话或请求模型。
- `test-and-package`：引擎 30/30，设置页 smoke 全部通过，桥接测试 1/1；网页 ZIP artifact `18044705586`，57,132 字节。
- 本次 CI 仍不等于设备验收：尚未安装 APK、切换真实 Termux 前后台或执行真实模型/插件动作；这些项目保留在 D8。

### D8 工作区检查（2026-12-28 UTC）

基于 `84cbcbb`，分支 `ci/native-direct-d8-20261228`。`android-compose-device` 在 API 34 模拟器中执行 `gradle connectedDebugAndroidTest --no-daemon`，由测试 APK 在 `127.0.0.1` 随机端口提供模拟 WebSocket。测试使用 `MainActivity`、真实 ViewModel 和传输客户端；命令只做拒绝，插件只读上下文。用例覆盖连接、模型与推理强度、插件保存运行、多题回答、插话、中断、重连恢复草稿及长列表滚动。流式测试分 10 批交错发送 200 条消息的 600 个增量，检查所有条目的顺序、内容和终态，并抽查界面。要求四项 JUnit 报告通过及 `stream-metrics.txt` 的缺失、重复和内容错误计数均为 0。

`git diff --check`、`bash -n tests/native/connected.sh`、工作流 YAML 解析通过。用内存 XML 测试报告检查器：接受四项通过，拒绝空报告、缺项、跳过、错误和失败。静态检查不替代 CI。

### D8 CI 记录（2026-12-28 UTC）

`ci/native-direct-d8-20261228` 的 `c57c7d88127a5d0a8a3c9e83c9a98a2104dac774`，[GitHub Actions #52305715928](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52305715928)：

- `app-server-contract` 通过。已下载 `contract.json`，确认 `codex-cli 0.178.0`、12 份 schema、5 条脱敏实测帧，构造样例与仓库一致。隔离 CLI 仅执行握手及空 `thread/list`。
- `test-and-package` 通过。引擎 30/30、设置页 smoke 通过、模拟桥接 1/1；`sha256sum -c codex-ui.zip.sha256` 和 ZIP CRC 均通过。
- `android-native-apk` 通过。`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM **61/61**（含 WebSocket 33/33）。已下载 [codex-ui-apk](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52305715928/artifacts/18054133854)，`codex-ui-android.apk` 本体 17,237,556 字节，SHA-256 `7b233dcea007f7ba464535fcafd920cc571a64664e2f6bede7ad2aa9109ba6fd`，与日志和 `sha256sum -c codex-ui-android.apk.sha256` 一致。CRC、清单、资源和 11 个 DEX 检查通过；未打包仪器测试、模拟服务和测试样例。

- `android-compose-device` **失败**。`gradle connectedDebugAndroidTest --no-daemon` 的 XML 记录 4/4 在清理时因服务端 `RealWebSocket.cancel()` 空指针失败；设备日志另显示插件结果等待超时。流式计数 200 条、600 增量、2,964 ms，缺失/重复/内容错误均为 0，但不作为通过证据。改为由 `MockWebServer.shutdown()` 关闭模拟服务；修正解释器把引号内 `"-"` 当成一元负号的问题并补 JVM 用例。需在修复提交重跑全部 CI。未安装真机或调用真实模型。

### D8 修复后复验（2026-12-28 UTC）

分支 `ci/native-direct-d8-20261228`，提交 `fd4ce725b9e903c2706c29558126d0f084ac77e1`，[GitHub Actions #52307282404](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52307282404)。

- `app-server-contract` 通过；`contract.json` 为 CLI `0.178.0`，12 份 schema，5 条脱敏实测帧，空 `thread/list`，构造样例与仓库一致。
- `test-and-package` 通过；引擎 30/30、设置页 smoke 通过、模拟桥接 1/1。下载网页 ZIP 后 SHA-256 和 CRC 均通过，三语 README 与该提交逐字节一致。
- `android-native-apk` 通过。`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM **62/62**（插件运行时 5/5，直连 WebSocket 33/33）。已下载 [codex-ui-apk](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52307282404/artifacts/18053434580)，`codex-ui-android.apk` 本体 17,237,556 字节，SHA-256 `0f4197638b95041b0ba9de3e8b3c2d23fcd98d0e0addb9403abcd0fefd980579`，与构建日志及校验文件一致。CRC、清单、资源、11 个 DEX 及测试代码与样例隔离检查通过。
- `android-compose-device` 通过。`gradle connectedDebugAndroidTest --no-daemon`，已下载[仪器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52307282404/artifacts/18053594492)并核对 XML 和 `stream-metrics.txt`。Android 14 x86_64 模拟器 **4/4**，无跳过，套件耗时 23.721 秒。插话/表单/拒绝审批/中断 8.749 秒，长列表 4.709 秒，重连恢复 3.612 秒，模型/插件 5.019 秒。长列表中流式阶段 2,180 ms，200 条消息、600 个增量，缺失 0、重复 0、内容或终态错误 0。该计时含批间 UI 等待与滚动，不代表真机性能。
- 非标签构建，`attach-release-assets` 跳过。模拟器使用模拟服务，真实 CLI 仅与隔离探针对接；两者均不代表 APK 已直连真实 Termux。不在本机启动后端、执行插件动作或请求模型。

**同机 Termux 验收：待明确授权。** 使用上面复验提交对应的 APK，先核对文件 SHA-256。记录 Android 版本、CLI 版本、鉴权模式和各项结果，禁止记录令牌、真实会话内容或个人路径。

1. 不运行 Node 桥。在同机 Termux 的测试目录启动仅监听回环的后端；确认 APK 能加载模型和历史，连接本身不创建新回合。
2. 仅在获准的测试会话发送一条约定的无工具消息，核对一次发送、一次回复和正确终态；不启用会发起真实动作的插件。
3. 输入未发送的草稿，切换前后台、重启测试后端，核对自动恢复原会话、历史不重复、草稿保留且未发出。主动断开后检查不再重试。

### D9 工作区检查（2026-12-28 UTC）

基于 D8 `6b61879` 的独立分支 `ci/native-direct-d9-20261228`。D8 真机消息往返和重启测试后端仍待明确授权，本轮仅使用合成会话测试主题。

- `git diff --check`、`bash -n tests/native/connected.sh` 通过。`python -B` 使用 `ElementTree` 解析清单及两套主题 XML；按 sRGB 相对亮度检查每套主题 19 组前景/背景，最小对比度分别为 5.73:1 和 6.91:1。
- `python -B` 对 `connected.sh` 内的报告检查器做内存模拟，接受五项全部通过的报告，拒绝空报告、缺主题、缺聊天、错误测试类、跳过、失败和异常。新增 `ThemeUiTest.conversationFollowsSystemTheme` 切换系统明暗配置，采样渲染像素并检查长回复换行、展开工具输出。

### D9 CI 记录（2026-12-28 UTC）

分支 `ci/native-direct-d9-20261228`，提交 `99013230469d01f5a26794f18b28f4f1b1ebe846`，[GitHub Actions #52328572417](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52328572417)。

- `app-server-contract` 通过。已下载报告：CLI `0.178.0`，12 份 schema，5 条脱敏帧，隔离 `thread/list` 返回空列表，构造样例与仓库完全一致。
- `test-and-package` 通过。引擎 30/30、设置页 smoke 通过、模拟桥接 1/1。下载网页产物后，`sha256sum -c codex-ui.zip.sha256`、ZIP CRC 通过；包内 21 个文件逐个对照提交内容一致。
- `android-native-apk` 通过。`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 62/62。[APK 产物](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52328572417/artifacts/18064496173) 中的 `codex-ui-android.apk` 本体 17,237,816 字节，SHA-256 `17fe592804df69a7b0259e7ff4f2df4775fc8adadaa5ea6de82a01747b947511`。`sha256sum -c codex-ui-android.apk.sha256` 通过，匹配构建日志。CRC、清单、资源、11 个 DEX 检查通过，含主题及提示组件，未发现仪器测试类、模拟服务或协议样例。

- `android-compose-device` 通过。`gradle connectedDebugAndroidTest --no-daemon`，已下载[仪器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52328572417/artifacts/18062978446)并核对 XML 和 `stream-metrics.txt`。Android 14 模拟器 5/5，失败、异常、跳过均为 0，合计 27.032 秒。`conversationFollowsSystemTheme` 2.760 秒；长列表流式阶段 2,250 ms，200 条消息、600 个增量，缺失、重复、内容或终态错误均为 0。非标签构建，未发布。

**安装限制与下一步**：对照两个 CI APK 的 v2 签名块，签名证书 SHA-256 前缀分别为 `77f8e8fdde0e32e9`（D8 `fd4ce72`）和 `010de1d80e5bccba`（D9 `9901323`）。包名相同、证书不同，无法直接覆盖安装。保留旧版和应用数据，不自动卸载。真机视觉验收请用未安装旧版的测试设备，或经确认后使用独立包名构建测试版。尚未在真机上安装 D9 或执行任何真实模型、插件动作。

### D9 并行安装（2026-12-28 UTC）

基于 `940e6d9`，分支 `ci/native-direct-d9-preview-20261228`。仅 `-PcodexPreview=true` 的 Debug 使用 `dev.codexui.preview`（桌面名 Codex UI Preview），普通构建仍为 `dev.codexui`。CI 模拟器执行 `gradle -PcodexPreview=true connectedDebugAndroidTest --no-daemon`，校验包名、入口类、仪器目标与签名后上传同一对 APK 到独立产物 `codex-ui-preview`，不进入发布附件。

同机先检查包名是否空闲并核验 `SHA256SUMS`，仅在新预览版上运行 `dev.codexui.ThemeUiTest`。系统栏测试仅覆盖应用自身的模式，结束后恢复跟随系统。不得卸载原版或覆盖其他签名。模拟测试不连接用户后端，不能替代 D8。

### D9 预览版首次 CI（2026-12-28 UTC）

`214c30b` [CI #52333051414](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52333051414)：`app-server-contract`、`test-and-package`、`android-native-apk` 通过（JVM 62/62）。`android-compose-device` 失败，`gradle -PcodexPreview=true connectedDebugAndroidTest --no-daemon` 报告 5/6，未生成预览包。普通 APK 的 `sha256sum -c codex-ui-android.apk.sha256` 通过，不能作为预览包安装。

`previewWindowAndControlsFollowNightMode` 在 Android 14 下读到浅色系统栏标志 `0`（预期 `24`）。[AOSP 的变更说明](https://android.googlesource.com/platform/frameworks/base/+/07cc5b73b870fb96896d95a67a036ff88362ba20) 解释了仅用窗口主题设置标志时的读取差异。仪器测试在 API 31–34 查看 DecorView，API 35 起查看 InsetsController，分别断言两条系统栏，保留背景和像素对比度检查。未改应用主题。`git diff --check`、对 `tests/native/connected.sh` 和 `tests/native/package-preview.sh` 分别执行 `bash -n` 通过；下一步重跑四项 CI。

### D9 预览版打包排障（2026-12-28 UTC）

`1e14741` [CI #52336749457](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52336749457)：契约、网页、普通 APK 通过，JVM 62/62。普通 APK SHA-256 `f9bcbc722b9fd5aa37e966a404fa275517d431c18b511d39be4b96989629ec12`。Android 14 模拟器 6/6（30.258 秒），两项主题测试通过，200 条消息、600 个增量，2,994 ms，缺失、重复、错误均为 0。后续 `aapt dump badging` 无法解析系统图标 `0x01080093`，`android-compose-device` 整体失败。

改用 `apkanalyzer manifest print` 解析成品，检查包名、标签、同一过滤器内的启动动作和类别、导出状态及唯一仪器目标；保留 `apksigner verify`。`bash -n tests/native/package-preview.sh`、`git diff --check` 及模拟清单检查（1 个正例、10 个反例）通过。需用同一提交重跑四项 CI。

`f31ae43` [CI #52338417495](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52338417495)：契约、网页、普通 APK 通过，JVM 62/62。普通 APK SHA-256 `b329661cc5053383965ea0167d3b8eaf44403f6281cbfb4c55176bc357c10947`。模拟器 6/6（35.121 秒，流式 2,896 ms，三项错误计数均为 0），预览清单检查通过，`android-compose-device` 在比较签名时失败，未上传预览包。旧脚本只识别 `Signer #1`，日志不能区分提取失败与证书不一致。改用 `apksigner verify --print-certs-pem`，要求每包恰好一个不同的证书值、两包证书逐字节一致并记录指纹。

将清单和证书检查提取到 `tests/native/verify_preview.py`，在模拟器任务启动前先执行 `python3 -B tests/native/test_verify_preview.py`。本地 6/6 通过，覆盖签名标签变化、重复报告、异常或缺失证书、异签、验签失败、错误包名和入口、错误仪器目标。`bash -n tests/native/package-preview.sh`、工作流 YAML 解析和 `git diff --check` 通过。模拟报告只验证检查逻辑，实际打包仍需 SDK 对两份 APK 分别验签。

### D9 预览版复验（2026-12-28 UTC）

分支 `ci/native-direct-d9-preview-20261228`，提交 `b1ae0fd376d3c52d5ebfc0963e9ea2c7306947b3`，[GitHub Actions #52341480925](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52341480925)。

- `app-server-contract` 通过。下载核对 `contract.json`：CLI `0.178.0`、12 份 schema、5 条脱敏帧，隔离环境中的 `thread/list` 为空，构造样例与提交一致。
- `test-and-package` 通过。引擎 30/30、设置页 smoke 和模拟桥接 1/1 通过。网页 ZIP 通过 `sha256sum -c codex-ui.zip.sha256`、CRC 检查，24 个文件与提交逐字节一致。
- `android-native-apk` 通过。`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 62/62。普通包 `codex-ui-android.apk` 为 17,237,816 字节，SHA-256 `08f02bd59d212306751c0ae4e13ad2778552c5196a3e9c67b59d6eacfa47e6c0`，与 CI 日志和校验文件一致。CRC、清单、资源及 11 个 DEX 检查通过。
- `android-compose-device` 通过。打包检查 6/6；`gradle -PcodexPreview=true connectedDebugAndroidTest --no-daemon` 在 Android 14 模拟器 6/6。核对[仪器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52341480925/artifacts/18071050147)，共 37.183 秒，无失败、错误或跳过。流式阶段 3,441 ms，200 条消息、600 个增量，缺失、重复和错误均为 0。
- `bash tests/native/package-preview.sh` 确认预览包名、标签、入口及仪器目标；两个 APK 均通过 `apksigner verify`，证书 SHA-256 均为 `ef81fcbc690c8d1f0b04c8cb08c2e1071b34d6dbbb6cbf57207db212c0020135`。下载同一任务上传的[预览包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52341480925/artifacts/18068609926)，`sha256sum -c SHA256SUMS` 及 CRC 通过，仪器用例和样例只在测试包中。以下为 APK 本体 SHA-256，不能用于其他构建：
  - `codex-ui-preview.apk`：`540cb89554e45c1d36af5ea7d32e2a76b63bfd859e3991d635fa14a051d352be`
  - `codex-ui-preview-test.apk`：`d9b94523cc2ca3156e825b14ad6a9a81238b0493bfe422c9d592a30cf479f2b4`

非标签构建，未发布。未安装预览版，未在真机连接后端、发送消息或测试插件。后续使用同一次构建的预览包按上文 D9 视觉规则验收；D8 真实消息测试仍须明确授权。

### D13–D15 试用反馈与构建（2026-12-29 UTC）

分支 `ci/native-direct-compact-activity-20261229` 从 `e2f5e78` 派生。`997833e` [首版 CI](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52489457513) 沿用 D11 包名；以 `9791e85b746b84920b0763ef09b28a6f325252d4` [独立 Layout 包 CI](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52490497491) 为本轮验收对象。`gh workflow run ci.yml --ref ci/native-direct-compact-activity-20261229` 已触发。

- D13：设置中可调整全局和 40 类界面元素，本机保存、不写入后端；默认 100%。局部比例以全局为基准，嵌套的控件不重复乘父元素的局部比例。
- D14：仅在显示层归组，同回合的过程条附在最后一条正文后，插话另起一段。使用同一组件展示历史、实时回复和只读预览。
- D15：普通浏览省去行内勾选框和未打开的菜单；历史列表不订阅聊天增量内容。模拟 200 行上下滑动时记录帧样本数、P95 耗时和丢失的统计报告数；不把模拟器数据当作真机帧率或对比结论。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。内存模拟报告验证 CI 检查器要求全部 14 个 Compose 用例，逐项缺失、跳过、失败、异常共 56 种报告均被拒绝。静态核对 40 个局部比例键均被引用。
- `9791e85` 四项通过：`app-server-contract` 为隔离 CLI `0.178.0`，12 份 schema、5 条脱敏帧、空 `thread/list`，构造样例与仓库一致；`test-and-package` 的网页 ZIP 校验通过。`android-native-apk` 运行 `gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 81/81；`android-compose-device` 运行 `gradle -PcodexPreview=layout connectedDebugAndroidTest --no-daemon`，Android 14 模拟器 14/14。流式 200 行、600 个增量、3249 ms，缺失、重复、无效均为 0。**滚动指标无效**：仅一次往返，`frames=0 p95Us=-1 droppedReports=0`，未得到可用耗时。
- [Layout 产物](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52490497491/artifacts/18133076078) 已由 CI 核对包名、桌面入口、仪器目标并验签，应用和仪器包的签名证书 SHA-256 均为 `c24827f1213913a351ab9a875bea54f43fe6089701d19169c74162c0ddf71d8a`。下载后 `sha256sum -c` 与 ZIP/APK CRC 均通过，协议样例只在仪器包中。

| `9791e85` 产物 | SHA-256 |
|---|---|
| `codex-ui-android.apk` | `a1389b0752a5950e89397d8495697da63078e64f43212a09469419b59745936b` |
| `codex-ui-preview.apk` | `c43c5b5051ef1bb62935a6a2a8e51ee3456b283a811055c0dbdc48bf08da63b5` |
| `codex-ui-preview-test.apk` | `2157c4ac0310bb3b6b127d2d66ac6737f8aed43ca3e834d6da3043d86b37db0e` |
| `codex-ui.zip` | `dc756c943c708c4c86c23fe689560417735ba9ca26066460b7abcf7adbd3f38e` |

### D13–D15 过程条、触控与滚动复验（2026-12-29 UTC）

分支 `ci/native-direct-compact-activity-20261229`，`eb6138d40cf88f6e4940344d4604cb4575b6b035` [CI #52493958080](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52493958080)。Git HTTPS 连接中断后通过 GitHub Git 数据接口核对提交与文件树并快进工作分支，执行 `gh workflow run ci.yml --ref ci/native-direct-compact-activity-20261229`。

- D13：会话标题和过程条在全局与局部缩小时保留至少 48 设备 dp 触控高度，测试覆盖 80% × 80% 的过程条。
- D14：将回合终态与工具状态分开。实时、历史分页和只读预览保留各自回合的失败或中断提示；工具输出先展开再收到正文时保持可见，预览展开状态不传到正式会话。
- D15：补跨分区多选期间接收 30 个增量的回归。200 行列表上下滑动六次往返，确认首行确实移出视口并等待异步帧报告；样本不足或无有效 P95 时不能通过，不以具体耗时判断真机流畅度。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。用内存报告验证全部 17 个仪器用例均为必需：逐项缺失、跳过、失败、异常共 68 种情况均被拒绝。滚动检查拒绝了 `9791e85` 的实测空报告及零样本、负 P95 的构造报告。
- `app-server-contract` 通过，核对隔离 CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list` 及仓库构造样例。`test-and-package` 通过，网页 ZIP 校验通过。`android-native-apk` 通过 `gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 82/82（含传输测试 40/40）。
- `eb6138d` 的 `android-compose-device` 失败，`gradle -PcodexPreview=layout connectedDebugAndroidTest --no-daemon` 实际通过 15/17。`openOutputFollowsStreamingReplyAndShowsTurnInterruption` 等待 `hel`，而 `delta` 样例发出 `hello`；`longPressSelectsWithoutOpeningAndScrollingKeepsTheSameIds` 从带外留白的列表边缘起手，首次上滑后首行仍可见，采样提前结束（0 帧）。流式 200 行、600 个增量、3300 ms，缺失、重复、无效均为 0。未生成预览包，不作为试用构建。
- 已核对该次 `codex-ui-android.apk` SHA-256 `85cf6bfabfc2c7d9c3daf473ff3c928dc69486dc71e82b1d074e38fbf1379d41`、`codex-ui.zip` SHA-256 `c6cd059922780d9dd3bb73b320f373b20433b412fdd4e1b8c6dfd587f88decbd`。
- 同分支 `400e1c990c77a284d21576ef70d00d8216f2e340` [CI #52495287395](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52495287395) 仅修正仪器用例：核对实际 `hello` 正文和工具输出，滑动在列表高度 20%–80% 之间往返，仍检查首行移出视口。`git push` 后重跑 `gh workflow run ci.yml --ref ci/native-direct-compact-activity-20261229`。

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
- 2026-12-27：修正插件点号访问与 JSON 序列化；CI #52140552800 通过原生单测、APK 构建、网页及桥接测试，已核验两份构建产物。非标签构建，发布步骤按设计跳过。
- 2026-12-27：将下一版改为 APK 直连 Termux `codex app-server`，新增 D1–D8。`codex --version` 返回 `0.178.0`，`codex app-server --help` 确认支持 `--listen ws://IP:PORT` 和 `--ws-auth`；尚未执行直连测试。
- 2026-12-27：按安全约束暂停 D1 的真实 app-server 探测；未发送模型请求、未创建新会话。推进 D2 离线实现：原生 WebSocket 帧、单次 initialize/initialized 握手屏障、请求/通知/服务端请求解析、ID 类型隔离、超时与断线清理，以及 MockWebServer 回归用例；待 CI 编译验收。
- 2026-12-28：离线推进 D3：令牌仅以内存值通过 `Authorization: Bearer` 发送，不写入偏好设置、状态、日志或插件；旧 HTTP/`/ws` 地址只显示迁移建议，由用户确认后替换；新增模拟握手和迁移单测。待 CI 编译验收。
- 2026-12-28：推进 D1–D3：新增隔离 CLI 契约任务和 JVM 共用样例，修正 MockWebServer 监听器导入，收紧握手、错误帧、断线及地址鉴权边界，补充乱序和取消回归、取消连接与主动断开 UI，并同步三语启动说明。公开 schema 校验通过，真实回环及 APK 待 CI。
- 2026-12-28：`9c88141` 通过 CI #52222705398，完成 D1–D3 的隔离协议、模拟传输和构建验收。已核对契约报告、APK 和网页 ZIP，真机验收未做。
- 2026-12-28：推进 D4，接入分页、预览、会话恢复与回合控制，按回合和条目合并流式内容；补充模拟直连和状态回归测试，离线契约校验通过，待 CI。
- 2026-12-28：`80993de` 通过 CI #52244337401，D4 的模拟直连、JVM 38/38 和 Debug APK 验收完成；核对了契约报告、网页 ZIP 和 APK，下一项 D5。
- 2026-12-28：推进 D5，加入单次审批、补丁核对、敏感多题表单和过期请求保护；离线协议检查通过，待 CI 验收。
- 2026-12-28：`16ee94d` 通过 CI #52252537512，完成 D5 模拟审批、JVM 49/49 和 Debug APK 构建验收；产物下载受阻，下一项 D6。
- 2026-12-28：推进 D6，接入限次重连、原会话同步、未确认发送保护和前后台控制；补充模拟后端重启、鉴权和失败恢复测试，待 CI。
- 2026-12-28：推进 D7，加入连接/会话/回合作用域的插件等待日志、快速完成回放、重连隔离、只读调用参数白名单和按插件隔离的存储；新增插件事件与策略单测。
- 2026-12-28：`aaa8199` 通过 CI #52280571851，D6/D7 的 JVM 61/61、Debug APK 构建、隔离 app-server 契约和网页回归全部通过；记录 APK SHA-256，设备验收留到 D8。
- 2026-12-28：推进 D8：新增设备侧模拟 WebSocket 与 4 个 Compose 仪器用例，接入 CI 报告与 APK 校验文件，更新三语启动和恢复说明。
- 2026-12-28：记录 D8 首次 CI #52305715928 的三项成功与模拟器失败；修正服务端测试连接清理和插件字符串解析，保留原仪器测试脚本。
- 2026-12-28：`fd4ce72` 通过 D8 CI #52307282404，JVM 62/62、模拟器 4/4；核验 APK SHA-256 和仪器报告，D8 余同机 Termux 真机验收。
- 2026-12-28：推进 D9，加入明暗配色、系统栏与启动背景、对话和审批语义色，以及 Compose 明暗切换回归；保留 D8 真机验收和 D10 需求。
- 2026-12-28：`9901323` 通过 CI #52328572417，JVM 62/62、模拟器 5/5，核对四项产物。记录 D8 与 D9 调试签名不一致，D9 保留 `[~]` 待真机验收。
- 2026-12-28：推进 D9 并行安装，新增独立包名预览构建、同签名仪器包、窗口和输入控件明暗回归，待 CI 与真机验收。
- 2026-12-28：记录 D9 预览版首次 CI 的单项失败，修正 Android 14 上对 XML 主题系统栏标志的读取，待 CI 复验。
- 2026-12-28：D9 模拟器两次 6/6；依次修正预览清单检查及证书提取，保留同签名门槛，待 CI 复验。
- 2026-12-28：`b1ae0fd` 通过四项 CI，首次生成同签名预览应用和仪器包并核验下载产物。D8、D9 的真机项仍未验收。
- 2026-12-29：推进 D10 会话列表和配置：加入固定 ID 的归档/删除、批量选择与失败保留、会话级模型/思考档位持久化、右侧只读预览和 Compose/JVM 回归；待 CI 和设备验收。
- 2026-12-29：核对 D10 `9cf2169` 的四项 CI 和产物；补强并发移除、批量删除确认与失败复核，增加模拟测试。D8、D9 真机项仍待验收。
- 2026-12-29：`fdee4b6` 通过 CI #52462539307，JVM 70/70、模拟器 8/8；核对契约、网页、仪器报告、普通包及成对预览 APK，D8–D10 保留 `[~]` 待设备验收。
- 2026-12-29：登记 D11 新建/已就绪双分区、D12 同风格侧边抽屉、D13 全局自适应和独立缩放。仅更新计划，三项均未开始实现。
- 2026-12-29：在 `ci/native-direct-d11-20261229` 增加 `newThreadsRemainVisibleBeforeIndexing`，用设备内模拟后端检查已创建但尚未收录的对话，不发消息。
- 2026-12-29：D11 由 `945b434` 复现、`52cf048` 修复并通过四项 CI。将 D1–D7、D11 及历史验证记录移入本归档；D8–D10 真机项保留在当前计划，后续方向等用户试用反馈。
- 2026-12-29：按试用反馈推进 D13 全局与逐元素缩放、D14 回复下方的过程条、D15 历史列表滑动与长按多选；修复重连等待模型列表时可能提前使用其他模型发送的问题。分支 `ci/native-direct-compact-activity-20261229`，待 CI 和试用。仅做设备只读预检：Android 14、CLI `0.178.0`，已安装的普通包与 D8 `fd4ce72`、预览包与 D11 `52cf048` 各自 SHA-256 一致。未安装、启动后端或发送消息，不能视为 D8–D10 真机验收。
- 2026-12-29：`9791e85` 首次生成独立 Layout 包；`eb6138d` 保留中断状态和已展开输出，`400e1c9` 修正模拟正文和滑动范围，模拟器 17/17，取得有效滚动帧样本。
- 2026-12-29：`cd0f946` 的窄屏用例发现勾选热区不足，`405ea08` 改为整格点击；`c4686be` 改用稳定键定位分页行，四项 CI 均通过，JVM 82/82、模拟器 18/18。仅记录模拟器结果，未在真机安装或操作后端。
- 2026-12-29：`10e806e` 补足缩小后的输入框和图标按钮触控尺寸，四项 CI 通过，JVM 82/82、模拟器 19/19。已核对契约、网页、普通 APK、Layout 包对和仪器报告。D13–D15 保留 `[~]` 待真机复核；未安装、未启动真实后端、未发起真实请求。
- 2026-12-31：在分支 `native/d12-drawer-20261231` 推进 D12：用统一 `ModalNavigationDrawer` 收纳新建对话、对话列表、连接管理、设置和插件入口；设置与插件拆成独立页面，保留草稿、流式回合、审批和列表状态。更新 Compose 仪器用例覆盖抽屉导航、系统返回、页面切换期间的草稿与审批。当前已通过静态检查和原生脚本检查，待四项 CI；未安装 APK、未连接真实后端。
- 2026-12-31：`native/d12-drawer-checks` 的 `1d1bcc5` 通过首次抽屉回归（21/21）。`839d34a` 补齐菜单独立缩放、连接提示与切页阅读状态，四项 CI 通过，JVM 82/82、模拟器 23/23。已交付 Layout 应用 APK，D12–D15 待真机复核。插件编译与模组管理仅登记设计方向；未安装、未连接真实后端、未发布。
- 2026-12-31：`main` 的 `631bbfa` 加入 D13–D14 离线体验；四项 CI 通过，JVM 84/84、模拟器 24/24。交付独立 Demo 应用 APK。未安装、未连接真实后端、未发布；离线回放不替代真机或直连验收。
- 2026-12-31：`main` 的 `4356ee3` 默认排版 Codex 回复，支持横滑代码与表格、复制原文及切换显示；离线体验增加 200 项示例与失败预览。四项 CI 通过，JVM 99/99、模拟器 28/28。已交付独立 Markdown 预览应用，D14–D16 保留 `[~]` 待真机复核。
