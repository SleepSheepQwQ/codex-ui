# 子代理与命令修复预览版

本修复从 `b83e921` 独立迭代，分支为 `fix/agent-links-slash-goal`。不合并现用工作区未提交的改动，不修改网页前端 `public/`，也不重做原生应用的布局、主题、尺寸或样式。

## 本次范围

- 将 `collabAgentToolCall`、`subAgentActivity` 解码为中文协作摘要。展开现有过程区域后，可点击协议给出的子会话 ID 打开会话，即使它尚未出现在历史索引里。
- 跳转不新建回合、不自动发消息或中断父任务；失败保留父会话记录和输入草稿。未知、非法、缺失或截断的目标不启用跳转，后台事件不自动切换会话。
- `/goal` 查看目标；`/goal 目标内容` 设置目标；`/goal pause`、`/goal resume`、`/goal clear` 分别暂停、恢复、清除目标。设置和恢复前需确认，因为后端可能自动继续执行目标。后端不支持时显示原始错误并保留命令，不降级成普通提示词、不重试。
- 接入 `/compact`、`/fork`；`/agents`、`/subagents` 打开原有会话列表，并非完整终端代理管理中心；`/tasks` 打开已有任务栏。
- 补全支持触屏、硬件 Tab/Enter、软键盘 Go；光标中部、选区和输入法组合输入不自动替换内容。目标内容保留内部空白和换行。
- `/help` 列出实际支持的命令。识别终端命令不等于实现对应动作，未接入时保留草稿、不发送聊天消息。输入 `//` 才显式转义；绝对路径仍按普通消息处理。

## 命令兼容范围

以 [Codex CLI 0.180.0 的命令枚举](https://github.com/openai/codex/blob/cc8ab2ea5654c15673ca3095fee461c88429a0c3/codex-rs/tui/src/slash_command.rs) 为准，解析全部 68 个内置名称、4 个固定别名及其行内参数标记；保留输入的大小写、参数、缩进和换行。另按[输入框解析规则](https://github.com/openai/codex/blob/cc8ab2ea5654c15673ca3095fee461c88429a0c3/codex-rs/tui/src/bottom_pane/slash_commands.rs)识别 `/goooal` 等变体。调试命令可识别但不提供补全。当前模型 `serviceTiers[].name` 仅用于识别和提示（前 32 个，名称最多 64 字符），不代表账号已开通，也不切换档位。用户自定义预设不在内置表内。

命令目录来自固定版本的终端，不代表当前后端声明了这些能力。只有 `/compact` 请求 `thread/compact/start` 压缩当前会话上下文。`/compress`、`/comprss` 均不是它的别名，不猜测、纠错或改写。另一个[实验性协议操作 `rollout/compress`](https://github.com/openai/codex/blob/cc8ab2ea5654c15673ca3095fee461c88429a0c3/codex-rs/app-server/tests/suite/v2/rollout_compress_tests.rs) 处理冷历史文件，并非当前会话压缩，也没有证据证明它对应上述输入，因此不调用。

终端 `/clean` 是清理后台终端的别名，不能调用这里的 `/stop` 中断当前回合。`/new`、`/resume`、`/fork` 暂只执行无参形式；带参时明确提示，避免丢掉参数后误执行。只识别的命令如 `/review`、`/permissions`、`/mcp` 不会透传给模型或当成 RPC 方法名。

升级 CLI 时一并核对 `tests/native/cli_slash_catalog.py` 的提交、摘要和解析规则。用 `python3 -B tests/native/cli_slash_catalog.py --print` 查看生成结果，不带参数则对照已有 Kotlin 目录。CI 校验只读取固定提交的上游源文件；应用运行时不下载命令表，也不启动终端。

## 独立安装与验证

预览包名为 `dev.codexui.preview.agentfix`，应用名为 `Codex UI Agent Fix`。它与现用应用分开安装、分开保存偏好，不会覆盖原应用；本次不自动安装、不重启现用后端。

专用工作流 `agent-fix-preview` 运行 Node 回归、JVM 单测、0.180.0 离线 schema 契约，以及完整原有 Android 仪器测试和新增 `AgentFixTest`。协议样例为构造数据，不读取个人历史，不调用真实模型。仅 CI 编译 Android，不在 Termux 安装 JDK/SDK。

只有全部门禁通过后才打包同一次模拟器测试产生的应用与测试 APK，并记录源码提交、样例哈希、APK SHA-256 和签名一致性。模拟器验证不等于真机验证；实际通过情况以对应修复提交的 CI 报告为准。
