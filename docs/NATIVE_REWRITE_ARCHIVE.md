# Codex UI 原生 Android：实现基线与验收归档

> [返回当前开发计划](NATIVE_REWRITE_COORDINATION.md)。这里保留产品契约、已验收任务、各次构建和变更日志。记录中的“待 CI”“下一步”描述当时状态；自动化记录不代表真机通过。旧桥接版 `109d9c5` 不能只换地址就直连。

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

### D25 / D32 / D34 折叠恢复与插件配置索引（2026-12-31 UTC）

`dev` 的 `a40f33a`（1.1.23，24）基于 `1165776`。此前插件列表每次重新挂载侧栏或设置首页都会生成快捷入口；每次事件分发都筛选整个脚本列表。现在 `PluginCatalog` 把两组入口、启用数和按事件分组的处理器绑定到同一份配置，分别首次访问时生成。保存、停用、删除和恢复默认会随配置一起更新；脚本顺序与原来一致，不缓存通知、执行结果或运行上下文。

- D32 / D34：用 0、4、200 个脚本核对启用数、两个位置、事件匹配和顺序，索引首次读取后重复查询 600 次，检查是否再次访问原始列表。另测原配置保留、改名、换触发器、停用、删除。模拟器用临时脚本核对打开不运行、草稿确认、独立开关和撤销入口。列表访问次数不能代表整机帧耗时、分配量或峰值内存。
- D25：新增 JVM 双日志回归，核对收起时修正、重开后的倒序分块和按钮移位。仪器测试先等待列表提交正确的行数和首块键，验证无需手动滚动就显示修正正文；再滚至相邻日志末块，检查临时追加内容已撤回，按键返回首块复查。不改变日志保留量、分块和滚动实现。
- `gh workflow run ci.yml --ref dev -f quick_ui=true -f full_validation=false -f compare_performance=false` → [界面快验 #52949484355](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52949484355)。快验只排除 `streamAcrossSurfaces`、`expandedLogsAndLongChatFrameSamples` 和 `plainTextScroll`；检查排除项未运行、其余必测项通过、两张截图、流式与存储数据。完整流程仍由 `performance.py` 校验聊天、列表和跨页采样。未做完整验证、同机性能对照或真机操作。

本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（7/7）通过。用上次报告核对 54 项清单和快验排除项，并本地检查工作流触发条件的 19 种组合。[JVM 单测](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52949484355/job/163935279754) 18 个套件 149/149，含 `PluginLinksTest` 4/4、`OutputIndexTest` 14/14、直连传输 45/45。

[Android 14 模拟器](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52949484355/job/163935279247) 51/51，无失败或跳过。已核对[报告归档](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52949484355/artifacts/18323512377)的 SHA-256、CRC 和 XML。折叠恢复、插件入口均通过。200 行、600 个增量耗时 1,743 ms，缺失、重复、无效均为 0；1,000 条回复、30 份日志、600 个增量形成 1,470 块，可见 10 块。历史滚动 29 帧，P95 86,903 μs，丢失报告 0。前后两次运行环境不同，不能用来认定用户端提速或退化。

**快验耗时。** 从 10:38:08 到 10:45:29 UTC 共 441 秒。首段排队和准备 24 秒；并行准备模拟器和编译应用、测试包共约 195 秒（模拟器就绪后仍等编译 51 秒）；进入测试约 14 秒；51 项测试 199.882 秒，其中 29 项 `DirectUiTest` 合计 142.279 秒；尾段约 8 秒。并行的 JVM 任务 104 秒，不另加。依赖缓存命中，但首次组装的 75 个 Gradle 任务全部执行。第二次调用 Gradle 时 68/70 已是最新，无重复全量组装。

这次改动相关的折叠恢复、30 路日志、插件快捷入口、抽屉往返和流式滚动共 31.931 秒。按其余开销不变估算，若单设这五项定向检查，整轮约 273 秒；这不是实测，也不能替代 51 项功能回归。另可独立评估构建输出缓存及等时分组并跑的收益与额外资源消耗。

### D12 / D25 / D31–D34 统一开发基线（2026-12-31 UTC）

`cdcf5a5` 合入 `main` 的 `d333ffb` 与 `dev` 的 `f891089`，保留分层设置、流式分区订阅和独立的聊天/预览阅读状态。`391a0ba` 补入 `e73d990` 的 5,488 条历史多选双击路径，`1165776` 纳入已等价实现的抽屉和索引本地副本。原工作区中未提交的 1.1.22 版本及滚动索引代码已逐文件比对。旧实验记录按 D15、D24 下方相应小节归档。

**日志容量。** `bdfb77b` [基线 143/143](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52925701516) 与本轮的 `thirtyRollingLogsReleaseTheirIndexesAfterCopyFoldAndSwitch` 同样用 30 条满窗日志各滚动追加 20 次。用相对偏移和精确长度的短整数数组记录换行与分块结束位置，单个索引共享两块临时缓冲；收起最后一条后释放。旧快照不持有共享缓冲。普通换行从 153,720 降至 69,864 字节，密集换行从 2,363,760 降至 712,464 字节。仅统计这些基本类型数组的容量，不是进程内存、帧耗时或整机提速。

**界面扩展。** `shortcuts` 为可选字符串集合，当前识别 `drawer` 和 `settings`；旧脚本默认为空。只展示启用项，以 ID 定位，停用或删除后撤销。入口只导航，不执行代码。侧栏关闭时不挂载网格、不订阅脚本列表；`streamAcrossSurfaces` 检查采样期间关闭的网格未提交重组。此项不替代 D34 的有无扩展同机对照。

**验证。** `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（7/7）。`gh workflow run ci.yml --ref dev -f full_validation=true` → [整合验证 #52946351031](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52946351031)，`1165776`，1.1.22（23）。协议、网页和普通 APK 通过；JVM 146/146，含直连 45/45、日志索引 13/13、插件入口 2/2。[普通 APK](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52946351031/artifacts/18322960210) SHA-256 `b8e114643e73c54239e9ea521fb03fc0c40bf89f9e547b911ab4725ddc5fc759`。

**整合版未通过。** [模拟器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52946351031/artifacts/18322119693) 为 53/54，无跳过。`openLogsKeepTheirAnchorAndRefreshAfterFolding` 重开过程后在 `ChatPerformanceTest.kt:257` 查不到 `output:0:1:ta`，尚未执行正文断言，不能据此判定内容丢失。其余检查中，200 行、600 个增量耗时 1,158 ms，缺失、重复、无效均为 0；1,000 条回复、30 份日志、600 个增量形成 1,470 块，可见 10 块。历史滚动 29 帧，P95 67,972 μs，丢失报告 0。未生成预览包。

### D25 长日志滚动截断（2026-12-31 UTC）

分支 `native/d25-rolling-output` 从 `ce75cd6` 分出，代码 `6ab3d5269f47342f2d16e29653e9d4f0a8dfae35`（1.1.21，22）。1.1.20 能跳过没变的日志，但保留末尾 20,000 个 UTF‑16 单元后，窗口向前移动通常不再满足前缀追加条件，分块时须扫描整个保留区。

`RollingOutput` 按不可变存储块记录换行位置，只复用同一字符串、已覆盖当前起点的索引。按 384 个单元或 8 个换行中先到的边界分块，跨存储块时仍避开 CRLF 和代理对。为避免切开表情，保留区可能只有 19,999 个单元。分块终点相同就复用原列表；改变时只保存新的终点数组，读取行时再生成范围。换行索引归各自的展开日志所有，不挂在旧列表快照上。

`OutputIndexTest` 的对照从满 20,000 单元开始，每次追加 1 个单元后立即读取，重复 600 次。三组分别使用 `abcdefghij`、`trace 1234567890123` 加换行、`a` 加换行循环填充。每组逐次对照独立的完整分块结果，检查旧快照及最终全文。

| 输入 | 全量分块扫描单元 | 新建或更新换行索引扫描单元 | 与上次相比边界改变或新增的块 |
|---|---:|---:|---:|
| 无换行 | 12,000,000 | 89,707 | 0 |
| 每 20 单元换行 | 12,000,000 | 89,707 | 75,570 |
| 每 2 单元换行 | 12,000,000 | 89,707 | 750,300 |

扫描量不含首个静态快照，包含第一次滚动建索引和每次改写的尾块；不计前缀比较、边界探测、索引遍历及界面排版。最后一列按相同序号比较范围，并非实际内存分配量。新实现需要保存换行位置，密集换行时仍须重新计算大量终点；未测峰值内存、GC 或帧耗时。

另一项回归让第 51 个宽度边界正好落在两个存储块之间，检查 CRLF、表情、同长度修正、读回旧快照和复制后续写。`git diff --check ce75cd6 6ab3d52` 通过。独立 Python 模型另核对 4,000 组随机边界（种子 2521），与完整分块差异 0。

Git HTTPS 推送超时后，经 GitHub Git 数据接口同步同一提交并核对文件树和工作流。`gh workflow run ci.yml -R SleepSheepQwQ/codex-ui --ref native/d25-rolling-output -f full_validation=false -f compare_performance=false` → [单测 #52920237892](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52920237892)。仅运行 [android-jvm-unit](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52920237892/job/163838319004)，16 个套件共 142/142 通过，含 `OutputIndexTest` 12/12、`ConversationRowsTest` 14/14、直连传输 45/45。未做完整验证、模拟器或真机对照，无新 APK。D25 保留 `[~]`。

### D25 多条日志交替更新（2026-12-31 UTC）

分支 `native/d25-interleaved-logs` 从 `b9301f3` 分出，代码 `474cd46830110ff9b0eb6352140c2634cee06e39`（1.1.20，21）。1.1.19 在两次读取间有多条日志变化时，会查询每个展开项的分块索引，即使变化的日志都已收起。

现在同一条日志的连续写入合为一段，最多保留两组、每组 16 段，只记录键和标识，不持有旧消息或日志正文。每批只查变更过的展开项，同一项只查一次。上次读取可能在一段写入的中途，须包含该段的键。若历史过短、快照来源不同或不能确认其余项未变，按全部展开项核对。只有一个展开项时，多条日志变化直接查这一项。

`OutputIndexTest` 新增两项回归，并扩充分支快照检查：

- 展开 30 条各 18,700 单元的日志，每 8 次追加读取一次，共 75 批。用普通映射强制走全量查询，逐批核对分块范围与列表长度。两条展开日志交替追加时，查询次数从 2,250 降至 150；另两条收起的日志交替追加时，从 2,250 降至 0。混合追加时只核对两条展开项。
- 覆盖连续 600 次写入后跨组读取、旧变更已被淘汰、切回旧快照，以及同哈希不同键从共同起点分支后继续更新。新旧快照分别与完整文本分块结果核对。

`git diff --check b9301f3 474cd46` 通过。独立 Python 模型核对两棵深度 5 的三叉树共 529,984 对快照和 20,000 次混合读取（种子 2520），遗漏变更 0。另按上述 75 批输入对照新旧查询次数。模型不执行 Kotlin，查询次数不等于分块扫描次数或帧耗时。

核对远端提交、文件树及工作流后，`gh workflow run ci.yml -R SleepSheepQwQ/codex-ui --ref native/d25-interleaved-logs -f full_validation=false -f compare_performance=false` → [单测 #52918155386](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52918155386)。仅运行 [android-jvm-unit](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52918155386/job/163831596751)，`gradle testDebugUnitTest --no-daemon` 通过，16 个套件共 140/140，含 `OutputIndexTest` 10/10、`ConversationRowsTest` 14/14、直连传输 45/45。未做完整验证、模拟器或真机对照，未生成新 APK。D25 保留 `[~]`。

补核旧任务：[1.1.16](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52798367283)、[1.1.17](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52802473903)、[1.1.18](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52804819001)、[1.1.19](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52809776990) 均已取消，JVM 任务没有执行步骤，不按通过登记。

### D25 连续追加与按钮定位（2026-12-30 UTC）

分支 `native/d25-log-bursts` 从 `333fc8a` 分出，代码 `3888ea1d2c223bc6ce43182dacdee20d1da3efd8`（1.1.19，20）。1.1.18 只能识别两次读取之间的单次日志变更。现在用连续改动开始前的标识和日志键判断是否只需检查一项，不保留父快照。多条日志交替改变、恢复或更换展开集合时仍重新核对。各项分块数不变时复用行位置，新旧列表各自保留分块范围。按钮预测位置失效时，在消息和工具行中找键，再按整段块数修正位置。

新增四项 JVM 回归（下列数字为断言条件，不是实测帧耗时）：

- `OutputIndexTest`：30 条展开日志中，同一条由 18,700 单元起分 75 批、每批 8 次追加，要求只查该项 75 次、重建位置 2 次；另一条收起的输出连续追加 600 次，不再查询展开项。另测等长替换改换行、相邻工具块数一增一减、同一起点下相同和不同日志键的分支快照。
- `ConversationRowsTest`：30 条输出各模拟 2,500 块，按钮预测越界时核对全部工具、过程条与已消失按钮，禁止读取任何分块。原有并发插入工具和错误提示的定位用例也改用实际列表快照。

`git diff --check 333fc8a 3888ea1` 通过。独立 Python 模型对照两棵深度 5 的三叉更新树共 529,984 对快照，以及 7 项各 0–3 块的 16,384 种布局（319,488 个列表项、147,456 个位置），与全量结果差异 0。该检查不执行 Kotlin。

核对远端提交、文件树及工作流后，`gh workflow run ci.yml -R SleepSheepQwQ/codex-ui --ref native/d25-log-bursts` → [单测 #52809776990](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52809776990)。截至 18:09 UTC，只有 `android-jvm-unit` 入队，尚未分配运行器；1.1.16–1.1.18 的单测也仍在排队。未跑完整验证、模拟器或真机，未生成 APK。D25 保留 `[~]`。

### D25 按日志变更复用展开范围（2026-12-30 UTC）

分支 `native/d25-log-reuse` 从 `d024fec` 分出。`fa3f181ff27f4306249fb1f7ada3a73076158904`（1.1.18，19）在流式快照中标记最后变动的日志和前一版标识，不保留父快照。列表结构和展开集合不变时，正文或状态变化复用范围表，单次日志变化只检查命中的展开项。跳过多次日志变化、历史恢复、分页或展开项改变时重新核对全部可见工具的展开日志。更新范围不覆盖旧列表；正文和复制仍读取最新快照。

`OutputIndexTest` 新增三项：30 条展开日志期间交替更新正文、状态、未展开日志共 600 次，要求分块查询次数为 0，随后一条展开日志改变只访问该项；用同哈希条目核对跳帧、分支快照及历史替换；用不同回合的同名工具检查切换、折叠、提前计算后取消及重新展开。

`git diff --check` 通过。独立 Python 模型（种子 2518）对照 50,000 次范围表更新与全量结果，差异 0；只检查复用规则，不是 Kotlin 单测或性能数据。核对远端提交、文件树和工作流后，`gh workflow run ci.yml --ref native/d25-log-reuse` → [单测 #52804819001](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52804819001)，仅 `android-jvm-unit` 排队，其余任务跳过。未测模拟器、真机和帧耗时，无新 APK。D25 保留 `[~]`。

### D25 多条展开日志的分块与索引（2026-12-30 UTC）

分支 `native/d25-log-index` 从 `3c9f22e` 分出，代码 `d7a24ed4c6dec8dc7e45df8e37056cc03e7de2a0`（1.1.17，18）。上一版在计算已展开日志的分块范围时，即使日志在屏幕外，也会调用 `item.output` 拼出整条文本。本轮改为直接遍历 `StreamText` 的保留区间，惰性列表按范围提取片段。校验前缀时跳过起点相同的共享文本块，确认追加后从上次末块开始重新分块；滚动截断和终态替换若不满足前缀条件，仍须完整扫描。只复用边界相同的范围，显示内容取自当前快照。

新增 `OutputIndexTest` 两项 JVM 回归：

- `thirtyOpenLogsStayChunkedForSixHundredUpdatesAndVisibleReads`：1,000 条回复、30 条 18,700 单元的展开日志，各追加 20 次。用独立快照模拟旧版全文读取（按输入计算共 11,226,300 个 UTF‑16 单元），检查新索引与可见片段读取不会触发全文拼接、未变前块仍共享，最后读取各条原文。这个计数不等于分配字节数或节省的时间。
- `rollingAndReplacedLogsMatchFlatRangesAndReassembleWithoutFlattening`：逐步对照旧版全量分块规则，覆盖密集换行变短、清空、CRLF、代理对、20,000 单元滚动截断、等长替换与随机混合更新，逐块拼回原文。

本地 `git diff --check` 通过。独立 Python 边界模型对照 64 个定点和 4,000 个随机快照（种子 2517），分块差异 0；未执行 Kotlin。Git HTTPS 断连后经 GitHub Git 数据接口核对父提交、文件树及工作流。`gh workflow run ci.yml --ref native/d25-log-index` → [单测 #52802473903](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52802473903)，`android-jvm-unit` 排队中，待核对结果。协议、网页、模拟器、APK 和发布任务均跳过。未测实际帧耗时、剪贴板、连续选词及真机滚动，D25 保留 `[~]`。

### D21 / D25 聊天分组与折叠日志（2026-12-30 UTC）

分支 `native/d21-preview-scroll` 从 `9906f14` 分出。`f4e9ff7eacf9c1eb770993e2dcb992c6cead181e`（1.1.16，17）调整了聊天和只读预览共用的列表。分组判断空白时直接读文本块，正文行复用消息键，无工具的行复用空列表。过程已展开、输出仍收起时，用日志长度判断按钮是否可见，保存展开回调时使用日志快照。点击复制、展开或连续选词时再读取对应原文。日志保留上限、截断提示、事件顺序和界面布局不变。

- `previewGroupingKeepsChunkedRepliesLazyAndReusesTheMessageKey`：用 200 条历史、仅有空白的流式回复和首次可见文字复核分组、键和文本缓存。构建索引不应拼接分块正文。
- `collapsedOutputsStayLazyUntilSelectedAndUseTheLatestSnapshot`：两条长日志分别保留尾部，折叠过程时不读已打开的输出；展开其中一条后另一条仍未拼接。核对保留文本、表情边界和等长终态修正后的分块。

本地 `git diff --check` 通过。解析工作流，对照前一版的四个任务步骤和发布条件。Git HTTPS 断连后经 GitHub Git 数据接口核对提交和树，确认远端工作流与本地一致。用 `gh api --method POST repos/SleepSheepQwQ/codex-ui/actions/workflows/ci.yml/dispatches` 指定该分支，`full_validation=false`、`compare_performance=false` → [单测 #52798367283](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52798367283)。

只有 `android-jvm-unit` 进入队列，待核对 `gradle testDebugUnitTest --no-daemon` 的结果。协议、网页、模拟器、APK 和发布任务均跳过。单测只能确认数据层与列表索引行为，不能代替点击复制、剪贴板、滚动位置和真机流畅度验收。D21 / D25 保留 `[~]`。

### D15 分页与阅读位置（2026-12-30 UTC）

`native/d15-history-anchor` 从 `e575363` 分出。`8b871ece7e929ad7f4b6058e0397b579aec3721c`（1.1.15，16）只为当前页建立有序索引。页内同 ID 以首次出现的位置排序，后来的非空字段优先；跨页重叠的已就绪行原位更新，新建项在后端收录后移区。刷新后仍被勾选但本页未返回的旧行排在末尾，直到后续页面给出位置。单项预览、恢复、配置和勾选查找不再拼接两区。仍需扫描旧行并构造新的结果列表，单次合并不是常数时间。

**验证方法。** `git diff --check e575363 HEAD`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（7/7）。Git HTTPS 推送超时，经 GitHub Git 数据接口写入，核对远端树和提交 SHA 后执行 `gh workflow run ci.yml -R SleepSheepQwQ/codex-ui --ref native/d15-history-anchor` → [CI #52766789779](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52766789779)。

- `app-server-contract` 通过。[隔离 CLI 0.178.0](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52766789779/artifacts/18247057935) 覆盖 12 份 schema、24 条构造样例和 5 条脱敏帧。构造样例与提交一致。
- `test-and-package` 通过。引擎 33/33、设置页冒烟测试、模拟桥接 1/1。[网页包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52766789779/artifacts/18247716685) 校验通过，26 个文件与提交逐字节一致。
- `android-native-apk` 通过。`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 127/127（状态归约 13/13、直连 45/45）。[普通包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52766789779/artifacts/18246374541) `codex-ui-android.apk`，17,658,439 字节，SHA-256 `b8ca0a2d85c3e98ba7d6ef8a51a6f40034231e9600afb83dcf5b7fd48e46ee9e`，与 CI 一致。
- `android-compose-device` 通过。`gradle -PcodexPreview=perf connectedPerformanceAndroidTest --daemon`，[Android 14 模拟器](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52766789779/artifacts/18248122337) 49/49，无跳过。`crossSectionSelectionStaysPutDuringChatDeltas` 在 100 行已就绪列表上核对 60 个正文增量、重叠页改名、重复 ID 移区、末行纵坐标误差不超过 1 px、跨区勾选和返回后的完整回复。独立的 200 条消息、600 个增量用时 1,475 ms，缺失、重复、内容错误均为 0。1,000 条回复、30 处展开、600 个增量后共 1,470 块，可见 10 项。长代码 120 个增量解析 2 次，共 1,575 µs。
- [Perf 1.1.15-preview（16）](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52766789779/artifacts/18247064695) `codex-ui-preview.apk`，11,739,579 字节，SHA-256 `4a5dd0ed071fd0ddf36192e6307d093eea01676eff6d40a54aaaee84b944a925`。应用与仪器包证书 SHA-256 均为 `d897b4f3229690fbd76787d5e61f25410897f48865a18e303ce31fc9db6f45de`，与 1.1.14 异签。核对归档和包内校验值后仅保存应用 `codex-ui-1.1.15-preview-8b871ec.apk`，落盘复核一致。未安装、未连接真实后端。

**对照口径。** `compareHistoryPages` 在同一进程使用预构造的 30 页数据，每页 100 行，相邻页重叠 1 行，共 2,971 个不同 ID。包括新建行移区与已勾选行暂留。预热后交替运行 `e575363` 的算法和当前归约器各 4 轮，保留每页状态，在计时外逐一比对。`history-pages.txt` 记录整组分页的耗时、进程分配和 GC，不含网络、解析、触摸和绘制。

| 30 页合并 | 四轮总耗时（ms） | 耗时中位数（ms） | 分配中位数（字节） | 四轮 GC 合计 |
|---|---|---:|---:|---:|
| 重建全表索引 | 8.413、5.301、5.270、5.250 | 5.286 | 4,620,288 | 0 |
| 只索引本页 | 6.607、2.780、1.847、1.633 | 2.314 | 360,448 | 1 |

每页状态均一致，四轮耗时与分配都下降，中位数分别下降 56.2% 和 92.2%。新版第 2 轮发生一次 GC，不能推断 GC 减少。约 60 Hz 的 `surfaces.txt` 预热后三轮历史滚动：静态 43 帧，P95/P99 均为 66.835 ms，超过 100 ms 的帧为 0；600 个增量时 67 帧，P95/P99 为 66.832/67.361 ms，超过 100 ms 的帧为 1。此处仅有本版帧样本，未做新旧界面同机对照，未测 90/120 Hz 和真机。

### D15 分页对照基线（2026-12-30 UTC）

`ae8f0eb` 把历史多选改成每次按行 ID 在最新状态上切换，解决同一次界面刷新前连续点击会互相覆盖的问题。`e575363` 让只读预览的滑动采样在对话框所属界面线程派发触摸。[1.1.14 CI #52762016953](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52762016953) 四项通过，JVM 126/126、[Android 14 模拟器](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52762016953/artifacts/18246792249) 48/48。200 条消息、600 个增量用时 1,510 ms，缺失、重复和内容错误均为 0。

`history-selection.txt` 的 1,000 行、600 次勾选与取消操作中，4 轮状态更新总耗时中位数从 58.380 降至 4.643 ms，进程分配中位数从 39,542,784 降至 507,904 字节。此项不测分页或界面帧。[Perf 1.1.14-preview（15）](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52762016953/artifacts/18245948019) `codex-ui-preview.apk` SHA-256 `c043af068b689800eba1c63876efda3d2d640ecebc651f3fb804f1668c81625f`，证书 SHA-256 `8c290afa8b24ad8ca785ab8528366e88da221a527d55df5112b5c10d37d6233a`。

### D24 流式文本分块与恢复前缀（2026-12-30 UTC）

`0fc765a` 分块保存流式文本，`43fd515` 按精确长度拼接。[1.1.13 复验](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52759175620)的[模拟器用例](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52759175620/artifacts/18245206578)通过 45/46，`streamAcrossSurfaces` 未通过。`e575363` 调整预览手势后通过。该次 `stream-text.txt` 对照 600 个增量，直接拼接与分块的四轮中位数：每次读取正文 88.444 → 49.200 ms、日志 101.647 → 47.971 ms；每 32 次读取一次并补读末尾，正文 84.020 → 2.225 ms、日志 97.571 → 7.648 ms。仅用于解释数据层成本。

### D24 突发消息与主线程调度（2026-12-30 UTC）

`4bdcb90` 引入有界接收与分批处理。[1.1.12 CI](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52753691738) 四项通过，[模拟器](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52753691738/artifacts/18243400295) 45/45。`stream-dispatch.txt` 的 600 条积压消息中，主线程探针在第 32 条而非第 600 条时获得执行机会。四轮等待中位数从 9.215 降至 0.429 ms，整批处理从 9.089 增至 12.491 ms。200 条消息、600 个增量用时 1,320 ms，缺失、重复和内容错误均为 0。

### D21 / D26 短回复与双向对照（2026-12-30 UTC）

**基线。** `af6d81d` 引入分区订阅、工具与日志惰性布局、Markdown 和脚本缓存。`d81eea5` 改为按可见区读取日志块。[1.1.8 同机对照](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52738703281)中，查看长日志的中位数由 192.643 降至 37.284 ms，但流式预览和静态设置页 P95 上升。旧版先跑，无法排除预热差异。

`8fca27f` 让连续选词沿用工具输出的局部缩放。[首次复验](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52739626167) 41/42，展开后列表已增加 53 块，可见区却从第 200 回合跳到旧回合。`3a1c246` 等新列表生效再按按钮键定位。[Chat 1.1.9（10）](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52741130211) 四项通过，JVM 115/115、Android 14 模拟器 42/42；200 条消息、600 个增量用时 2,670 ms，缺失、重复、错误均为 0。[预览包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52741130211/artifacts/18236038856) `codex-ui-preview.apk` SHA-256 `ef5bfbd9be538e9cd4cbfd2351236deba7c8ee600fa1208443ea3d859fbd0014`。本轮以此提交重新构建基线，不跨运行比较绝对耗时。

**改动。** `native/d21-preview-frames`，`9ba6eee05929f30f10e76f59e610a19aedc18b96`。首字符为字母（含汉字）、不超过 512 个 UTF‑16 单元且其余字符只含字母、数字、空格和限定标点时，直接使用正文样式和可选择文本。每次更新重新判断；可能含 Markdown 时按整条原文解析。JVM 对照完整解析结果；仪器用例按同一个条目键验证纯文本、追加粗体、终态修正和链接，逐次核对复制原文与解析次数。

**验证。** `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。`git -c http.version=HTTP/1.1 push -u origin HEAD:refs/heads/native/d21-preview-frames`，核对远端 SHA 后运行 `gh workflow run ci.yml -R SleepSheepQwQ/codex-ui --ref native/d21-preview-frames -f compare_performance=true`。[CI #52743094002](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52743094002)：

- `app-server-contract` 通过：[CLI 0.178.0](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52743094002/artifacts/18237712492)，12 份 schema、24 条构造样例、5 条脱敏帧。
- `test-and-package` 通过：引擎 33/33、设置 smoke、模拟桥接 1/1。[网页包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52743094002/artifacts/18237591628) 校验通过，26 个文件与提交一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 116/116，含 Markdown 11/11、直连 40/40。[普通包](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52743094002/artifacts/18236439013) `codex-ui-android.apk` SHA-256 `6cce6f7dcc7389026e96fa9a37df694b33fa85876df75db5cdb3e918937a80bd`。
- `android-compose-device` 通过：[Android 14 模拟器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52743094002/artifacts/18238109919)，四次对照各 4/4，全套 43/43，无跳过。200 条消息、600 个增量用时 1,676 ms，缺失、重复、内容错误均为 0。1,000 条回复、30 条长日志、600 个增量后共 1,470 块，采样时可见 10 项。长代码 120 个增量完整解析 2 次，共 3,862 µs，场景耗时 286 ms。明暗主题单行正文均为 66 px。
- [Chat 1.1.10-preview（11）](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52743094002/artifacts/18238357114) `codex-ui-preview.apk`，17,642,059 字节，SHA-256 `169bc82c78e1c85cfbca1dd48ba15da166cacc4ad212ab4f5199ad242b0a4d5e`。应用与仪器包证书 SHA-256 均为 `9598bfc0ee653748bd32ebf275ad2da358c818df3d1ae35f2b648a55291bc9d2`，不同于 1.1.9。仅保存应用包 `codex-ui-1.1.10-preview-9ba6eee.apk`，落盘校验一致。

**对照口径。** `compare_performance=true` 时，两版各跑两次相同的四项仪器用例，顺序为旧、新、新、旧。`perf-pairs/` 的 1 与 2、4 与 3 分别比较，表内均按旧 → 新书写。每次取三轮 P95、P99 和分配量的中位数，帧数、超过 100 ms 的帧和 GC 计数求和。`surfaces.txt` 使用对应页面的窗口，`chat-frames.txt` 使用整屏模拟长对话；分配量是整个测试进程的增量，含模拟服务和测试驱动。最后单独跑新版全套回归，不把它算作第三次对照。

Debug、约 60 Hz，帧报告丢失 0。下列每格依次为**帧数 / P95（ms）/ 超过 100 ms 的比例（%）**。完整 P99、GC 和逐轮样本见上方仪器报告。

| 场景（增量数） | 旧版先跑：1 → 2 | 新版先跑：4 → 3 |
|---|---|---|
| 只读预览（0） | 44 / 150.160 / 20.45 → 43 / 100.165 / 4.65 | 43 / 83.524 / 2.33 → 37 / 83.446 / 0 |
| 只读预览（600） | 63 / 116.793 / 7.94 → 62 / 84.538 / 0 | 62 / 87.793 / 3.23 → 48 / 85.995 / 2.08 |
| 设置（0） | 34 / 70.454 / 0 → 32 / 62.166 / 0 | 31 / 71.426 / 0 → 30 / 70.322 / 0 |
| 设置（600） | 32 / 51.779 / 0 → 31 / 36.001 / 0 | 30 / 46.280 / 0 → 32 / 53.954 / 0 |
| 历史（600） | 86 / 166.797 / 27.91 → 76 / 100.312 / 13.16 | 77 / 100.092 / 7.79 → 78 / 100.500 / 8.97 |
| 聊天全部收起（0） | 112 / 117.943 / 11.61 → 111 / 100.229 / 4.50 | 115 / 116.773 / 10.43 → 110 / 104.032 / 7.27 |
| 聊天全部收起（600） | 127 / 83.671 / 3.15 → 139 / 73.474 / 0 | 127 / 69.913 / 0.79 → 143 / 83.875 / 0.70 |
| 聊天展开 10 处（0） | 113 / 107.085 / 7.96 → 116 / 86.376 / 1.72 | 117 / 88.148 / 2.56 → 114 / 85.269 / 0 |
| 聊天展开 10 处（600） | 128 / 69.125 / 1.56 → 123 / 55.977 / 0 | 125 / 56.123 / 0 → 127 / 53.915 / 0 |

**结论。** 流式预览三轮分配量中位数为 7,088 → 6,608 KiB、7,120 → 6,400 KiB；静态预览为 4,176 → 3,792 KiB、4,176 → 3,712 KiB。两组预览分配量均下降，但交换顺序后 P95 差距缩小。根节点与页面探针在手势期间均未记录重新提交，这不代表列表行没有排版。流式设置、历史和全部收起时的流式滚动未稳定改善。

工具点击至窗口提交的中位数（ms）：首次展开 46.479 → 37.366、43.996 → 47.297；继续展开 53.044 → 34.748、31.228 → 31.922；查看输出 67.149 → 39.884、31.662 → 41.749；收起输出 34.637 → 17.634、26.010 → 27.436；收起过程 46.023 → 36.685、38.026 → 28.303。仍需加长采样并区分预热，D21 不验收。未测 90/120 Hz 和真机。

### D24 流式快照与聊天分组（2026-12-30 UTC）

`native/d24-stream-snapshots` 从 `4dbdae7` 分出。`9391c08dd7c9ce5b3d5d256b758aa137441e134d`，`git -c http.version=HTTP/1.1 push -u origin HEAD:refs/heads/native/d24-stream-snapshots`，核对远端 SHA 后执行 `gh workflow run ci.yml --ref native/d24-stream-snapshots`。[CI #52710407089](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52710407089)。

- 原先每个增量都复制整张消息表，追加事件后还要取末尾 500 条。现在按 `(turnId, itemId)` 更新有序持久化表，事件用 500 槽环形列表；旧快照可独立读取。聊天只缓存行与工具的键，惰性列表按需取当前内容。新增条目、分页、类型修正和回复从空白变为正文时重新分组。未合并协议事件，未改动审批或插件调度。
- 依赖为 [kotlinx.collections.immutable 0.3.7](https://github.com/Kotlin/kotlinx.collections.immutable/releases/tag/v0.3.7)（Apache-2.0，仓库未归档，实验性 API）。该版使用 Kotlin 1.9.21，与项目 1.9.24 同系列；上游 JVM 目标为 1.8，JVM 专用源码仅使用 Kotlin 断言。保留 `minSdk = 26`，API 26 运行时未测。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。9 条存储样本的检查器逐条拒绝缺失、重复、更新数不符、零耗时、零分配和负 GC，共 54 份合成报告。
- `app-server-contract` 通过：[隔离报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52710407089/artifacts/18224336349)，CLI `0.178.0`、12 份 schema、24 条构造样例、5 条脱敏帧。`test-and-package` 通过：引擎 30/30、设置 smoke、模拟桥接 1/1。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52710407089/artifacts/18223187912) CRC 和 SHA-256 通过，24 个文件与提交逐字节一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 105/105。新增 4 项覆盖事件多次绕回和旧快照、分组失效、流中分页和终态修正、哈希冲突与插入顺序。[普通版](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52710407089/artifacts/18224515543) `codex-ui-android.apk`（1.1.6，7）SHA-256 `8adcbf4f346f3476eb588c04a588a1a23a6f33af86f949647ac69c1ef7aac208`，17,609,287 字节，较 `b8f72ad` 同类包增加 98,304 字节（96 KiB，含代码与依赖改动）。SHA-256 和 CRC 通过；11 个 DEX 中存在新快照和行索引，未发现两项性能仪器测试。
- `android-compose-device` 通过：`gradle -PcodexPreview=chat connectedDebugAndroidTest --no-daemon`，[Android 14 模拟器](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52710407089/artifacts/18222699858) 37/37，无跳过，163.451 秒。200 条消息、600 个增量 2,453 ms，缺失、重复、无效均为 0；历史 29 帧，P95 117,481 μs；长代码 120 次追加，5 次解析合计 11,986 μs。
- [Chat 1.1.6-preview（7）](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52710407089/artifacts/18224226584) `codex-ui-preview.apk` SHA-256 `25b5b271ef04a954180dd8e172baea95554ab61057840a82ba1b98762f9d7802`，应用与仪器包证书 SHA-256 `8bc62d591d487468c38909a25a2126f1167c2554feb68f741cce9233426d04ca`，与 `b8f72ad` 异签。

**存储对照口径。** `StreamStorageTest` 在同一次仪器运行中预建 1,000 条回复与 30 条工具记录，轮流替换这 30 条记录共 600 次，检查最终有序内容和最近 500 个事件。旧实现每次复制消息表和事件列表；分块对照复制 32 项块和外层索引数组；有序表使用正式代码。后两者共用事件环。各预热一轮，再轮换顺序测三轮。不计初始建表、文本拼接、解析、网络或 UI，分配和 GC 为进程级计数。分块对照预先知道全部键的位置，未实现动态插入和分页，不能直接替换正式存储。

| 600 次替换 | 中位耗时（ms） | 中位分配（KiB） | 三轮 GC 合计 |
|---|---:|---:|---:|
| 整表复制 | 40.226 | 26,544 | 6 |
| 32 条分块 | 3.175 | 352 | 1 |
| 持久化有序表 | 3.704 | 432 | 0 |

有序表比整表复制的分配量少约 98.4%。分块样例的替换更快，但不包含维护动态索引的成本，暂用能处理插入与分页的有序表。

**D21 同配置复测。** Debug、约 60 Hz，三轮汇总口径同下。首次展开、继续展开、查看输出、收起输出、收起过程的点击至提交中位数依次为 188.933、40.361、149.383、71.988、138.964 ms。帧报告丢失 0。

| 展开数 / 增量 | 帧数 | P95 / P99（ms） | >100 ms | 分配（MiB） | GC |
|---|---:|---:|---:|---:|---:|
| 0 / 0 | 102 | 58.228 / 66.860 | 0 | 1.64 | 0 |
| 0 / 600 | 125 | 50.465 / 83.517 | 3（2.40%） | 4.81 | 1 |
| 10 / 0 | 68 | 34.884 / 40.793 | 0 | 0.94 | 0 |
| 10 / 600 | 94 | 38.656 / 50.195 | 0 | 3.78 | 1 |

与 `b8f72ad` 不同 CI 实例，流式分配量较低，但首次展开和查看输出中位数更高，未证明展开或整机体验已改善。D24 分区订阅、D25 按需渲染与同机对照仍待实施。

### D21 / D23 聊天性能基线与 D22 工具结果（2026-12-30 UTC）

`native/d21-baseline-d22` 从 `native/d14-output` 的 `5b02a1a` 分出。Git HTTPS 中断，逐次用 GitHub Git 数据接口核对树和提交 SHA 后执行 `gh workflow run ci.yml --ref native/d21-baseline-d22`。本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。用合成报告验证 27 条样本都必须存在，逐条缺失、重复、无效的 81 种情况均拒绝。

**采样口径。** `ChatPerformanceTest` 仅在仪器包中构造同一组 200 条回复，含长段落、围栏代码、命令、文件变更和 19,992 个 UTF‑16 单元的输出。每组三轮。首次展开、已有 9 处展开后再展开、查看输出、收起输出与收起过程，分别从语义点击回调计到行高改变后的窗口帧提交回调（API 29+ 硬件渲染），不含触屏分发，不等同于屏幕呈现延迟。滚动分别在 0 / 10 处展开、静态 / 600 个增量下两次按住往返，流式场景每段位移前按序交给 reducer 30 个增量，核对最终文本和输出展开数。另保留通过模拟 WebSocket 的 `streamAndScroll`。

滚动帧取窗口 `TOTAL_DURATION`，不含首绘；P95/P99 取升序第 ⌈样本数 × 分位数⌉ 项。`stream-metrics.txt` 逐轮保留帧数、超过 100 ms 的帧数、丢失报告数、进程内分配和 GC 计数（含测试开销）。样本仅供同构建类型的回归参考，不设绝对速度门槛。D22 是显示修复，不是性能优化；不同 CI 实例的结果不能用于宣称性能变化。

**D22。** 过程条按当前回合与条目 ID 对应的快照计数。活跃历史中已有终态的工具不算进行中；回合收尾时仍无明确工具结果的条目标「已结束」，不推断成功。中性底色保留，失败数和后端明确返回的回合异常独立显示。展开后每个条目使用自己的状态。

- `0e3462c` [CI #52704702791](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52704702791)：只加测试，协议、网页、普通 APK（JVM 99/99）通过。[模拟器 33/34](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52704702791/artifacts/18222416139)；首次展开后，外层 `drawWithContent` 未记录列表内部的重绘，10 秒超时。200/600 用时 3,330 ms，缺失、重复、内容错误均为 0。没有有效的展开基线或可交接预览包。
- `b3165af` [CI #52705333630](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52705333630)：加入 D22，协议、网页、普通 APK（JVM 101/101）通过。[模拟器 35/36](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52705333630/artifacts/18221718348)，仅 `ChatPerformanceTest.toggle` 再次超时。200/600 用时 3,055 ms，缺失、重复、内容错误均为 0。
- `b8f72ad5db6e8d2f44d7b15f91311c33f96d4a71` [CI #52706028599](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52706028599)：改用上述窗口帧提交口径，四项通过。[协议](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52706028599/artifacts/18222720683) CLI `0.178.0`，12 份 schema、5 条脱敏帧；[网页](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52706028599/artifacts/18221049708)引擎 30/30、设置 smoke、模拟桥接 1/1；[普通版](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52706028599/artifacts/18222805633) JVM 101/101，`codex-ui-android.apk`（1.1.5，6）SHA-256 `4a04cb92007baaab955b133d801f45ed5e37d3b80236e0f79a161c4ca13c5a3f`。
- [Android 14 模拟器](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52706028599/artifacts/18222841627) 36/36，无跳过，172.742 秒。D22 核对重复和修正通知、预览与恢复、280 dp 宽度、1.6 倍系统字体、明暗主题下的局部标色与展开语义。200/600 用时 2,365 ms，缺失、重复、内容错误均为 0；历史 200 行 29 帧，P95 133,548 μs；长代码 120 次追加，5 次解析合计 37,381 μs。
- [Chat 1.1.5-preview（6）](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52706028599/artifacts/18221419517) `codex-ui-preview.apk` SHA-256 `4b8874d132a1ef713cc01fb5edf9c8a13922ae188953a9e38b96f18caa894682`。`dev.codexui.preview.chat` 应用与仪器包的证书 SHA-256 同为 `d6e50a0cc63216cc0399f2442e48b6ac854621a4a886421a443701237d7ecb2c`，与 `d405d8e` 异签。

**D21 改前样本。** `b8f72ad`，Debug、约 60 Hz，三轮共 27 条记录，丢失帧报告 0。点击至窗口提交中位数：首次展开 53.824 ms，继续展开 58.674 ms，查看输出 114.935 ms，收起输出 57.622 ms，收起过程 93.932 ms。下表的帧数、慢帧和 GC 为三轮合计，分位数与分配量取各轮结果的中位数。

| 展开数 / 增量 | 帧数 | P95 / P99（ms） | >100 ms | 分配（MiB） | GC |
|---|---:|---:|---:|---:|---:|
| 0 / 0 | 99 | 68.982 / 69.229 | 0 | 1.69 | 1 |
| 0 / 600 | 121 | 66.794 / 100.121 | 3（2.48%） | 26.75 | 7 |
| 10 / 0 | 68 | 37.186 / 83.679 | 1（1.47%） | 1.41 | 2 |
| 10 / 600 | 100 | 50.118 / 50.395 | 0 | 26.11 | 9 |

流式场景的进程分配量明显高于静态，需分离测量消息表、事件记录和排版的开销。长日志会改变相同手势滑过的条目数，不能用两种展开配置的 P95 排名。其他页面对照、1,000 条压力场景、冷启动、峰值内存、R8、90/120 Hz 和真机均未测。

### D14 单条工具输出复制与截断提示（2026-12-30 UTC）

`native/d14-output`，基于 D20 `820c7c5`。`d405d8eb77684615c3fe0f64cb42fc8154c7fb23`，[CI #52691827894](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52691827894)。Git HTTPS 中断后通过 GitHub Git 数据接口核对文件树和提交 SHA，创建独立分支；`gh workflow run ci.yml --ref native/d14-output`。普通版 `1.1.4`（5），Chat `1.1.4-preview`（5）。

- 原先流式和历史输出分别使用 `takeLast`，超长时缺少提示，且可能留下半个 UTF‑16 代理对。现在共用 `withToolOutput`，上限不变。后续增量与省略输出的完成帧保留截断标记，非空快照替换原内容并重新判定。过程内每条输出可独立查看或复制，保留长按选择。
- 本地 `git diff --check 820c7c5 d405d8e`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。33 项仪器用例与必测清单一致。检查器拒绝缺两项的 `2b586dc` 报告，以及逐项模拟缺失、跳过、失败、异常的 132 份报告。
- `app-server-contract` 通过：[隔离报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52691827894/artifacts/18215769958) CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`，构造样例与提交一致。
- `test-and-package` 通过：引擎 30/30、设置 smoke、模拟桥接 1/1。[网页 ZIP](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52691827894/artifacts/18214719864) 的校验和、CRC 通过，24 个文件均与提交逐字节一致。`codex-ui.zip` SHA-256 `3f09191095bdedaae73b49c192de6b88d0ecc10b2346d77051c7e3516ab98324`。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 99/99（含状态归并 12/12、传输 40/40）。覆盖长度边界、跨代理对截断、稀疏完成帧与最终快照修正。[普通版](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52691827894/artifacts/18215869929) `codex-ui-android.apk` SHA-256 `8191061ab53d6e68440315ad1cc15ccd2dd0647e14982697327bc079ce839687`。校验和、CRC 通过，11 个 DEX 中有 `ToolOutput` 和 `outputTruncated`，未发现仪器用例、模拟服务或协议样例。
- `android-compose-device` 通过：`gradle -PcodexPreview=chat connectedDebugAndroidTest --no-daemon`，[Android 14 模拟器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52691827894/artifacts/18215189760) XML 逐项核对 33/33，149.926 秒，无跳过。模拟剪贴板检查连续命令、截断提醒、流式追加后复制与 Markdown 原文隔离。280 dp、1.6 倍系统字体、明暗主题下，全局与输出同时设为 80% 或 130%，查看和复制热区各至少 48 × 48 dp，互不重叠。两张聊天样例截图与 `2b586dc` 逐字节一致。
- 200 条消息、600 个增量，2,589 ms，缺失、重复、无效均为 0。历史 200 行采到 28 帧，P95 150,132 μs，丢失报告 0。长代码追加 120 次，解析 5 次合计 11,988 μs，耗时 318 ms。仅为这次模拟器样本。
- `bash tests/native/package-preview.sh` 验证 [Chat 包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52691827894/artifacts/18217125622) 的包名 `dev.codexui.preview.chat`、标签、入口、仪器目标和签名。证书 SHA-256 同为 `8c8778c8893de99b553d1e92cfdb39f42364ea51aaddabd4b1ebddcc08be6b1d`，与 `2b586dc` 异签。五项产物直接下载到公共下载目录下的 `codex-ui-1.1.4-d405d8e/`；`sha256sum -c SHA256SUMS` 与 CRC 通过，模拟服务、测试用例与协议样例仅在仪器包。未安装或操作真机。

| `d405d8e` 预览产物 | SHA-256 |
|---|---|
| `codex-ui-preview.apk` | `d537523b31876c1b4c0ffbc5a9cb7c4cc9d0ebefaf4bfc964d36dc184c5176aa` |
| `codex-ui-preview-test.apk` | `0c98b8d16b866a1a5b97e99f380ff111268ca185b178247888ae6481c9a84f59` |

### D20 往返设置与历史时保留展开状态（2026-12-30 UTC）

`native/d20-chat`，`2b586dc71d01bf6dcf4501406eb8ff4af1dda631`，[CI #52675889381](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52675889381)。`git -c http.version=HTTP/1.1 push origin HEAD:refs/heads/native/d20-chat`，核对远端 SHA 后执行 `gh workflow run ci.yml --ref native/d20-chat`。普通版 `1.1.3`（4），Chat `1.1.3-preview`（4）。

- 以前离开聊天页就会丢弃过程和输出的展开状态。`ConversationViewport` 让两个展开记录与滚动位置共用当前地址和会话的生命周期，只暂存条目键，不持久化输出。只读预览单独持有状态，切换会话不继承。过程条增加「已展开 / 已收起」朗读状态。
- 模拟会话先展开命令和输出，进入设置后继续追加输出、回复和用量。返回时检查展开内容；再预览同一会话并切换至复用回合 ID、条目 ID 的另一会话。重连用例分别核对恢复中、等待模型列表和恢复后的顶栏。
- 长按排版后的 Markdown 选词，通过测试工具栏触发选区复制，另按「复制原文」核对完整 Markdown。测试剪贴板与系统隔离。角色和展开状态检查针对 Compose 语义，不代替真机朗读。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。核对 31 项仪器用例与必测清单一致。检查器拒绝缺少两项的旧报告，逐项模拟缺失、跳过、失败、异常的 124 份报告均被拒绝。
- `app-server-contract` 通过：CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`，构造样例与提交一致。`test-and-package` 通过：引擎 30/30、设置 smoke、模拟桥接 1/1。`codex-ui.zip` 的 SHA-256 为 `de93b4ffe6c7ce7925f512d6a3f06b2e3c439d2b332c4f0e56d133d162307fa0`，校验和与 CRC 通过，24 个文件与提交逐字节一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 97/97（含传输 40/40、顶栏 3/3）。`codex-ui-android.apk` SHA-256 `fc4f30d5cde37d836bd6178cb85df6a778cd32ed0a17f9f00ea86e6f3d87681a`。下载后核对校验和、CRC，包含 `ConversationViewport`，未发现仪器测试类、模拟服务或协议样例。
- `android-compose-device` 通过：`gradle -PcodexPreview=chat connectedDebugAndroidTest --no-daemon`，[Android 14 模拟器报告与截图](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52675889381/artifacts/18209732386) 31/31，122.558 秒，无跳过。下载后逐项核对 XML；明暗两张 PNG 与 `b4cda1f` [对照图](#d20-明暗截图对照)逐字节一致，窗口 1080 × 2138 px，末轮 366 px，单行正文 66 px。
- 200 条消息、600 个增量，2,293 ms，缺失、重复、无效均为 0。历史 200 行采到 30 帧，P95 133,725 μs，丢失报告 0；长代码追加 120 次，解析 5 次合计 33,629 μs，耗时 314 ms。只代表本次模拟器样本。
- `bash tests/native/package-preview.sh` 验证 [Chat 包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52675889381/artifacts/18209777280) 的包名 `dev.codexui.preview.chat`、标签、入口、仪器目标和签名。两包证书 SHA-256 同为 `c4f806379206fb2cd1c2e8532e228668febeb45783fdab9cd9cc8bd53b855554`，与前两版异签。五项产物直接下载到公共下载目录下 `codex-ui-1.1.3-2b586dc/`。`sha256sum -c SHA256SUMS`、CRC、测试代码与样例隔离检查通过。

| `2b586dc` 预览产物 | SHA-256 |
|---|---|
| `codex-ui-preview.apk` | `65005da44498fd5e41b5fe86cbd9017745436ecd2605ae9b1905caddb725e4ae` |
| `codex-ui-preview-test.apk` | `d4db049f8281abc0e962d077b3fec88506d29033e51be125ed144c72f80e1600` |

### D20 聊天界面轻量化与对照（2026-12-30 UTC）

分支 `native/d20-chat` 从 `6ebea12` 开出，应用代码与 D17 `7e5e320` 相同。`6203d385a160006b6059fdb153654a94db587e04` 只加入截图测试和 CI 取证。[对照 CI #52666964090](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52666964090) 协议、网页、普通 APK 三项通过。模拟器首次拉取 CommonMark 时 Maven Central 返回 HTTP 429，`gh run rerun 52666964090 --failed` 后 [Android 14 报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52666964090/artifacts/18205993580) 27/28、无跳过。历史列表反向滑动时 `performTouchInput` 读取语义树触发 `SnapshotStateObserver` 跨线程异常；截图用例通过。此次只作视觉对照，不更改 D17 原验收记录。

#### D20 明暗截图对照

各次构建均用同一组 6 轮模拟短问答，每轮带折叠命令，倒数第二轮包含长代码。Android 14 模拟器，1080 × 2138 像素的应用窗口，同一默认字号和缩放。`chatReadingSampleInBothThemes` 截取应用内容，不含系统栏。`lastPairPx` 是末次提问文字上沿到输入框上沿的距离，包含回复下方操作区与留白，不是整页高度。`replyLinePx` 是同一条单行正文的高度。

| 明暗两种模式 | 完整可见问答 | `lastPairPx` | `replyLinePx` |
|---|---:|---:|---:|
| D17 对照 `6203d38` | 2 | 563 | 66 |
| D20 首版 `4219ec5` | 4 | 366 | 66 |
| D20 复验 `b4cda1f` | 4 | 366 | 66 |

末轮节省 197 px（约 35%），正文行高不变。只统计从提问到回复操作区完整可见的问答，不计顶部残行。D20 两次构建的同主题 PNG 逐字节一致。下图保留对照与复验原图。

| D17 对照 `6203d38` | D20 复验 `b4cda1f` |
|---|---|
| ![浅色：原通栏消息和分开的操作栏](screenshots/d20/before-light.png) | ![浅色：右侧提问、左侧回复和同行操作](screenshots/d20/after-light.png) |
| ![深色：原通栏消息和分开的操作栏](screenshots/d20/before-dark.png) | ![深色：右侧提问、左侧回复和同行操作](screenshots/d20/after-dark.png) |

#### D20 窄屏与顶栏复验

`b4cda1f507af30c0fdd80f7a397a5c9cc687f31a`，[CI #52669351784](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52669351784)，`gh workflow run ci.yml --ref native/d20-chat`。本轮补充「设置 → 详细信息」的剩余上下文、窄屏大字和明暗首屏回归。普通版 `1.1.2`（3），Chat `1.1.2-preview`（3）。

- `app-server-contract` 通过：CLI `0.178.0`、12 份 schema、5 条脱敏帧，`thread/list` 返回空列表，构造样例与提交一致。
- `test-and-package` 通过：引擎 30/30、设置 smoke、模拟桥接 1/1。`codex-ui.zip` 的 24 个文件与提交逐字节一致。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 97/97（顶栏 3/3、直连传输 40/40）。
- `android-compose-device` 通过：`gradle -PcodexPreview=chat connectedDebugAndroidTest --no-daemon`，[Android 14 模拟器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52669351784/artifacts/18206214456) 29/29，160.051 秒，无跳过。280 dp 宽、1.6 倍系统字号下核对标题、中断状态、三个入口、提问换行和草稿位置。明暗两种模式下核对模型、推理强度、上下文 25%、执行状态，以及过程和复制各自至少 48 × 48 dp 的独立热区。
- 200 条消息、600 个增量，3,372 ms，缺失、重复、无效均为 0。历史 200 行采到 29 帧，P95 184,035 μs，丢失报告 0；长代码追加 120 次，解析 5 次合计 23,594 μs，耗时 329 ms。仅为本次模拟器样本，软键盘、长按选择和朗读待授权真机复核。
- `bash tests/native/package-preview.sh` 核对 [Chat 预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52669351784/artifacts/18207452789) 的包名 `dev.codexui.preview.chat`、标签、入口、仪器目标及签名。两包证书 SHA-256 同为 `18dc113db4517ceb5731386d08466daf68ffd01089ac5d1f9ea6669e1dcb3587`，与首版异签。五项产物直接下载至公共下载目录下 `codex-ui-1.1.2-b4cda1f/`。本地核对 SHA-256、CRC、测试代码与协议样例隔离、XML 和截图，`python3 -B tests/native/test_verify_preview.py` 6/6 通过。

| `b4cda1f` 产物 | SHA-256 |
|---|---|
| `codex-ui-preview.apk` | `e531451fbd7b08e132322583f8787f2106abd8b72819101cbccb9b40d27b1d27` |
| `codex-ui-preview-test.apk` | `425f0a04150c4caefec4a8ed6899e1261c3664f4322a10f64c6583cda550be3a` |
| `codex-ui-android.apk` | `75596beecb3bc9f79484a09607432abb74711c07dc008329b57862dac3357069` |
| `codex-ui.zip` | `a19f4f92054442798d4eae34662bf088443bde322efb14b2390cf67698b6a516` |

#### D20 首版构建

**D20 首版。** `4219ec5817948f2eff7e28281a98b59ded8be8fc` [CI #52668197918](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52668197918)，普通版 `1.1.2`（3），独立 `Codex UI Chat` 预览版 `1.1.2-preview`（`dev.codexui.preview.chat`）。Git HTTPS 中断后用 GitHub Git 数据接口核对文件树与提交 SHA，仅快进工作分支，执行 `gh workflow run ci.yml --ref native/d20-chat`。

- `app-server-contract`、`test-and-package` 通过：CLI `0.178.0`、12 份 schema、5 条脱敏帧，构造样例与本地一致。引擎 30/30、设置 smoke、模拟桥接 1/1。`codex-ui.zip` 的 24 个文件与提交一致，SHA-256 `20b3fb1836b04cdf33514be0cd83db48c1b8275819a86094b827ef5c0319a144`。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 97/97（含顶栏 3/3、直连传输 40/40）。`codex-ui-android.apk` SHA-256 `fe72689e3c025e7ba113f3acdb59a40843255d5df746b0f81cc4b3aa08df7f6f`。
- `android-compose-device` 通过：`gradle -PcodexPreview=chat connectedDebugAndroidTest --no-daemon`，[模拟器截图和报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52668197918/artifacts/18206808079) 28/28，124.582 秒，无跳过。包括历史滑动、明暗底色、复制与展开按钮位置和最小热区、流式展开及只读预览。
- 200 条消息、600 个增量，3,263 ms，缺失、重复、无效均为 0。历史 200 行采到 29 帧，P95 166,828 μs，丢失报告 0；长代码追加 120 次，解析 5 次合计 14,806 μs，耗时 291 ms。只代表本次模拟器样本。
- [首版预览包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52668197918/artifacts/18206454028) 标签、入口、仪器目标与验签通过，证书 SHA-256 `701af6ece4e0d5458e7abda48de0ae5167433a8619f118875621454021405b88`。`codex-ui-preview.apk` SHA-256 `41df11226fb09b8fd98461604f3d14c0219f1bff44d8606e359ecdceb2eb4390`，`codex-ui-preview-test.apk` SHA-256 `ab6a36b92ad59f8c35e44e154686569bd0de0dfd134bf45f15e441cd383ffa1c`。下载后校验和、CRC、测试代码与样例隔离检查通过。

### D17 设置分层与系统返回（2026-12-29 UTC）

分支 `native/d17-settings`，`f389ac1d747134a3bb350db86bc5d4089922dee0` [CI #52605247605](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52605247605)。

- `app-server-contract`、`test-and-package`、`android-native-apk` 通过。`gradle testDebugUnitTest assembleDebug --no-daemon` JVM 94/94（设置 4/4、传输 40/40）。下载核对 `codex-ui-android.apk` SHA-256 `990ba220f132d10cd629807fa0958bb030330326179c83bc2899818d9d8da553`，`codex-ui.zip` SHA-256 `aa34bc67f531f521384e4901feee6f6352268509757132fa0043cedb2cb09a74`。
- `android-compose-device` 失败。`gradle -PcodexPreview=settings connectedDebugAndroidTest --no-daemon`，Android 14 [模拟器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52605247605/artifacts/18180991621) 22/26，无跳过。系统返回后，脚本未保存弹窗、从审批页返回首页、聊天滚动位置、恢复 Markdown 四项检查失败。未生成 Settings 预览包。
- 200 条消息、600 个增量，2,812 ms，缺失、重复、无效均为 0。历史 200 行采到 29 帧，P95 134,441 μs，丢失报告 0；长代码追加 120 次，解析 5 次合计 14,530 μs，耗时 318 ms。

同分支 `c2c1908c58835cb220aa651b8eaca8b84b362e73` [CI #52607575743](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52607575743)。`git push origin native/d17-settings` 后核对远端提交，执行 `gh workflow run ci.yml --ref native/d17-settings`。

- 原先系统返回使用局部函数引用，页面切换后可能沿用旧的设置状态和脚本草稿对象。改为和顶栏共用当前回调，按返回时读取页面。复验先丢弃、再进入脚本页编辑并系统返回，第二次仍须提示。聊天滚动和 Markdown 检查先确认已回到输入框。
- `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。报告检查器覆盖全部 26 项 Compose 用例，拒绝 `f389ac1` 的失败报告，以及逐项缺失、跳过、失败和异常的 104 份内存模拟报告。
- `app-server-contract` 通过。核对 CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`，构造样例与提交一致。`test-and-package` 通过：引擎 30/30、设置 smoke、模拟桥接 1/1。网页 ZIP 校验通过，24 个文件与提交逐字节一致，SHA-256 `c26e324a7beeb6b9c80cc2c32d17140d2adc9e2a40abbd56a0b1a0530ec3a4c7`。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 94/94（设置 4/4、传输 40/40）。`codex-ui-android.apk` SHA-256 `bd58c70f23d46153d2047429c04629d3627f9665cb99b05ecf0cc298b8b02a1b`，下载后校验和与 CRC 通过。
- `android-compose-device` 失败：Android 14 [模拟器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52607575743/artifacts/18182755088) 24/26，无跳过。系统返回已能逐级退出并保护两次编辑的草稿。`settingsKeepsChatScrollAndTracksOnlyActivePluginJobs` 返回后同一消息仍可见，纵坐标相差 132 px，恰为键盘收起前后的窗口高度差（2,006 → 2,138 px）。`streamAndScroll` 在回合结束前检查批次末行时未看到完整文本，未产生 200 条流式指标。历史 29 帧、P95 200,584 μs，丢失报告 0；长代码追加 120 次、解析 5 次合计 16,843 μs，耗时 340 ms。未生成预览包。

同分支 `a2d402ce1486f17ad0bfda80517907501749eeb2` [CI #52609408499](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52609408499)。Git HTTPS 连接中断后使用 GitHub Git 数据接口，核对文件树与提交 SHA 后快进工作分支，再执行 `gh workflow run ci.yml --ref native/d17-settings`。

- 仅调整仪器测试与记录。反向列表按视口下沿比较同一回复的完整边界；检查每批末行前，等异步排版显示唯一的完整文本。保留全部 26 项用例以及 200 条消息的顺序、内容、数量与终态校验。
- `app-server-contract` 通过。核对 CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list` 和构造样例。`test-and-package` 通过：引擎 30/30、设置 smoke、模拟桥接 1/1。`codex-ui.zip` 校验通过，24 个文件与提交一致，SHA-256 `13a1e688aaa00640c9b8e1a6d4b5561813afd4f03edbb25f7b9157f44e96c13c`。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 94/94（设置 4/4、传输 40/40）。`codex-ui-android.apk` SHA-256 `2211dfec19de37e2f1cd47ae17903903e5d18c82db5b97d5a7379c30a67fffa2`。
- `android-compose-device` 失败：Android 14 [模拟器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52609408499/artifacts/18183445116) 25/26，无跳过。聊天锚点与流式批次末行复验通过。唯一失败是 `selectModelSaveAndRunPlugin` 进入用例前，`connect()` 只预期列表请求，却收到了 `thread/resume`。未生成 Settings 预览包。
- 200 条消息、600 个增量，2,794 ms，缺失、重复、无效均为 0。历史 200 行采到 30 帧，P95 133,869 μs，丢失报告 0；长代码追加 120 次，解析 5 次合计 32,670 μs，耗时 333 ms。

### D17 模拟会话隔离与同地址重连（2026-12-30 UTC）

分支 `native/d17-settings`，`7e5e320df56c3de726e7012a27a8ba75ee49f133` [CI #52654902699](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52654902699)。`git -c http.version=HTTP/1.1 push origin HEAD:refs/heads/native/d17-settings` 后核对远端 SHA，执行 `gh workflow run ci.yml --ref native/d17-settings`。

- 客户端按地址保存最近会话和模型选择，模拟服务使用随机端口，端口复用时用例间可能继承这些数据。`DirectUiTest` 现仅在空白预览环境运行：启动 Activity 前检查连接、会话选择、显示和脚本四个偏好存储，已有数据则停止；Activity 关闭后清理本次写入。未修改应用的恢复逻辑或放宽启动帧检查。
- 新增 `settingsRechecksSavedChoiceOnSameEndpointBeforeShowingIt`：用同一模拟地址重连，检查恢复中不显示旧会话，模型列表未到时选择器禁用，列表返回后恢复本会话的模型与推理强度。纳入 `tests/native/connected.sh` 必测清单。
- 本地 `git diff --check`、`bash -n tests/native/connected.sh`、`python3 -B tests/native/test_verify_preview.py`（6/6）通过。核对 27 项用例与报告检查器逐项对应；检查器拒绝 `a2d402c` 的失败报告和逐项缺失、跳过、失败、异常的 108 份内存模拟报告。
- `app-server-contract` 通过：CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`，构造样例与提交一致。`test-and-package` 通过：引擎 30/30、设置 smoke、模拟桥接 1/1。`codex-ui.zip` 校验和与 CRC 通过，24 个文件与提交逐字节一致，SHA-256 `1171e9e005811441d22a63fd195f5dc01214f210ba5567bb5dcf13d0c57527ae`。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 94/94（设置 4/4、传输 40/40）。`codex-ui-android.apk` SHA-256 `08a21e93d9af671ef064ddb75f555dc4fbc5d7af2fa4d89522efe20e379ddf19`。下载后校验和、CRC 通过；含设置页、回复渲染器，不含仪器测试类、测试偏好清理逻辑、模拟服务或协议样例。
- `android-compose-device` 通过：`gradle -PcodexPreview=settings connectedDebugAndroidTest --no-daemon`，[Android 14 模拟器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52654902699/artifacts/18199859222) 27/27，159.658 秒，无跳过。下载后复查 XML，确认模型选择与插件保存运行、同地址重连、两次脚本编辑、带草稿和审批跨页返回、聊天锚点和流式批次末行均通过。
- 200 条消息、600 个增量，4,856 ms，缺失、重复、无效均为 0。历史 200 行采到 29 帧，P95 216,891 μs，丢失报告 0；长代码追加 120 次，解析 5 次合计 17,096 μs，耗时 342 ms。仅为本次模拟器样本。
- `bash tests/native/package-preview.sh` 验证 [Settings 包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52654902699/artifacts/18200747577) 的包名 `dev.codexui.preview.settings`、标签、桌面入口和仪器目标。两包均通过验签，签名证书 SHA-256 同为 `52889c47ae5a9c9f1a97b5ef96b6b3753716565d4f4fa8ff9337077a764907d0`。下载后 `sha256sum -c SHA256SUMS`、CRC 和测试代码隔离检查通过；仪器包内协议样例与该提交逐字节一致。

| `7e5e320` 预览产物 | SHA-256 |
|---|---|
| `codex-ui-preview.apk` | `5f7f158ed29d38b8bbacf97eeeb68e7f70609545279ab7230a50a14bb1afdf03` |
| `codex-ui-preview-test.apk` | `a4d1d02beee503b584b1a4283d0d15e609686b725788f1a022b273a005ef3b5e` |

### D16 Codex 回复排版（2026-12-29 UTC）

分支 `native/d16-markdown`，`7375d38e328d3269f2e7059f6376b9f5e6312386` [CI #52583900977](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52583900977)。`git push -u origin native/d16-markdown` 后核对远端提交，执行 `gh workflow run ci.yml --ref native/d16-markdown`。

- [CommonMark 0.32.0](https://github.com/commonmark/commonmark-java/releases/tag/commonmark-parent-0.32.0) 的 Android 最低 API 24 不高于项目的 26；未在 API 26 设备实测。只解析 `agentMessage`，按会话与条目隔离，流式增量合并，终态绕过等待。`git diff --check`、`bash -n tests/native/connected.sh` 和 `python3 -B tests/native/test_verify_preview.py`（6/6）通过。
- `app-server-contract` 通过：CLI `0.178.0`、12 份 schema、5 条脱敏帧、空 `thread/list`，构造样例与提交一致。`test-and-package` 通过：引擎 30/30、设置 smoke、模拟桥接 1/1，网页 ZIP 的 24 个文件与提交一致，SHA-256 `f1c55eef8ce95d08508916754a7d29c87f1403fe0d609eb60beef2a240211e91`。
- `android-native-apk` 通过：`gradle testDebugUnitTest assembleDebug --no-daemon`，JVM 90/90（Markdown 8/8、传输 40/40）。`codex-ui-android.apk` SHA-256 `cdc59ceca82f32af5f57efae5219330b9c69dcd338944ac804bf341dd50ecede`；下载后校验和、CRC 通过，含 CommonMark 解析器与回复渲染器，未打包测试服务和样例。
- `android-compose-device` 通过：`gradle -PcodexPreview=layout connectedDebugAndroidTest --no-daemon`，[Android 14 模拟器报告](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52583900977/artifacts/18171478874) 21/21，150.768 秒，无跳过。核对了原文与代码复制、链接确认与取消、明暗主题窄屏大字、工具输出展开后中断和终态修正、预览与历史分页。用 `10e806e` 旧报告复查门槛，准确检出缺失的两项 Markdown 用例。
- 流式 200 条、600 个增量，5,702 ms，缺失、重复、无效均为 0。长代码追加 120 次，解析 5 次合计 16,294 μs，追加至终态呈现 338 ms，上滑后未回到底部。历史 200 行采到 24 帧，P95 383,608 μs，丢失报告 0。此次流式耗时和历史帧耗时均高于 `10e806e` 的单次样本，不能据此判断原因或真机流畅度。
- `bash tests/native/package-preview.sh` 核对 [Layout 包对](https://github.com/SleepSheepQwQ/codex-ui/actions/runs/52583900977/artifacts/18172866012) 包名 `dev.codexui.preview.layout`、入口和仪器目标，验签证书 SHA-256 均为 `8993b8a9c08b96d9a2f46aa9b3479d9937faafe93e802fb800f0a68ca5bf2093`。下载后 `sha256sum -c SHA256SUMS`、CRC 和测试内容隔离检查通过。与 `10e806e` 同包名异签。

| `7375d38` 预览产物 | SHA-256 |
|---|---|
| `codex-ui-preview.apk` | `a15410bb8cd3e3289ca19aebbec3d839c2890657e5fdfc33a4c6c9a3e40a1a5b` |
| `codex-ui-preview-test.apk` | `ebc6da8b44a0815cabca1995906c115d13385700972d9d529a8914e1a1db4751` |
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
- 2026-12-29：`7375d38` 推进 D16 原生 Markdown、流式合并和复制与链接确认；CI #52583900977 四项通过，JVM 90/90、模拟器 21/21。已核对五项产物。保留 `[~]` 待真机验收，未安装、未操作真实会话。
- 2026-12-29：D17 `f389ac1` 引入设置首页、二级页、脚本草稿保护和回复原文选项。首次模拟器检查 22/26；改为系统与顶栏共用当前页面的返回回调，增加二次进入脚本页和返回目标检查，待 CI 复验。
- 2026-12-29：D17 `c2c1908` 修复系统返回（24/26）；`a2d402c` 的聊天锚点和流式批次末行复验通过（25/26），模型与插件用例启动时意外恢复会话。
- 2026-12-30 UTC：D17 `7e5e320` 隔离仪器用例偏好，补同地址重连回归。CI #52654902699 四项通过，JVM 94/94、模拟器 27/27；已核对五项产物，首次生成独立 Settings 包。保留 `[~]` 待真机复核，未在真机安装或操作真实会话。
- 2026-12-30 UTC：D20 `4219ec5` 合并回复操作、精简顶栏并引入独立 Chat 包；`b4cda1f` 补窄屏大字和首屏回归。CI #52669351784 四项通过，JVM 97/97、模拟器 29/29。[明暗对照](#d20-明暗截图对照)的完整问答由 2 轮增至 4 轮。保留 `[~]` 待授权真机复核。
- 2026-12-30 UTC：D20 `2b586dc` 修复跨页丢失过程和工具输出展开状态，补选词复制、角色语义、只读预览隔离和重连顶栏检查。CI #52675889381 四项通过，JVM 97/97、模拟器 31/31。Chat `1.1.3-preview`（4）保留 `[~]` 待授权真机复核。
- 2026-12-30 UTC：D14 `d405d8e` 增加单条工具输出复制与截断提示，修复截断可能拆开 UTF‑16 代理对的问题。CI #52691827894 四项通过，JVM 99/99、模拟器 33/33。Chat `1.1.4-preview`（5）保留 `[~]` 待授权真机复核。
- 2026-12-30 UTC：`b8f72ad` 取得 D21/D23 首组 200 条聊天基线，D22 单项失败与回合状态分开显示。CI #52706028599 四项通过，JVM 101/101、模拟器 36/36。性能对照与真机朗读仍待复核。
- 2026-12-30 UTC：D24 `9391c08` 引入增量快照、有界事件环与惰性行索引。CI #52710407089 四项通过，JVM 105/105、模拟器 37/37。单独记录同机存储对照，不据此判定 D21 已完成。
- 2026-12-30 UTC：D21 / D26 `9ba6eee` 让无格式短句直接排版，增加与 `3a1c246` 的双向对照。CI #52743094002 四项通过，JVM 116/116、模拟器 43/43、四次对照各 4/4。Chat 1.1.10-preview（11）已校验；D21 仍为 `[~]`。
- 2026-12-30 UTC：D15 `8b871ec` 减少历史分页和按 ID 查找时的分配，补流式移区与分页对照。CI #52766789779 四项通过，JVM 127/127、模拟器 49/49。Perf 1.1.15-preview（16）落盘校验通过；真机流畅度仍为 `[~]`。
- 2026-12-30 UTC：D21 / D25 `f4e9ff7` 延后回复与日志的全文拼接，新增两项 JVM 回归。原生开发分支手动运行默认只做 JVM 单测，#52798367283 未触发完整验证。源码 1.1.16 不对应新的试用包。
- 2026-12-30 UTC：D25 `d7a24ed` 按文本块索引展开日志，按需读取可见片段，新增多日志追加和滚动替换回归。源码 1.1.17，仅触发 JVM 单测 #52802473903。
- 2026-12-30 UTC：D25 `fa3f181` 复用展开范围表，新增三项索引回归。源码 1.1.18，仅触发 JVM 单测 #52804819001。
- 2026-12-30 UTC：D25 `3888ea1` 支持单条日志连续更新时复用位置，按钮移位时跳过整段输出，新增四项回归。源码 1.1.19，仅触发 JVM 单测 #52809776990。
- 2026-12-31 UTC：D25 `474cd46` 按有限变更记录核对交替更新的多条日志，补充全量对照和跨组回退测试。源码 1.1.20，JVM 单测 #52918155386 通过 140/140。
- 2026-12-31 UTC：D25 `6ab3d52` 复用滚动日志的换行索引，按需读取分块范围，补充连续截断和跨存储块回归。源码 1.1.21，JVM 单测 #52920237892 通过 142/142。
- 2026-12-31：在分支 `native/d12-drawer-20261231` 推进 D12：用统一 `ModalNavigationDrawer` 收纳新建对话、对话列表、连接管理、设置和插件入口；设置与插件拆成独立页面，保留草稿、流式回合、审批和列表状态。更新 Compose 仪器用例覆盖抽屉导航、系统返回、页面切换期间的草稿与审批。当前已通过静态检查和原生脚本检查，待四项 CI；未安装 APK、未连接真实后端。
- 2026-12-31：`native/d12-drawer-checks` 的 `1d1bcc5` 通过首次抽屉回归（21/21）。`839d34a` 补齐菜单独立缩放、连接提示与切页阅读状态，四项 CI 通过，JVM 82/82、模拟器 23/23。已交付 Layout 应用 APK，D12–D15 待真机复核。插件编译与模组管理仅登记设计方向；未安装、未连接真实后端、未发布。
- 2026-12-31 UTC：`1165776` 统一抽屉和性能版，整合验证 #52946351031 模拟器 53/54。`a40f33a`（1.1.23）复用插件配置索引、加强双日志收起与重开检查，界面快验 #52949484355 通过 JVM 149/149、模拟器 51/51。未生成交付包。
