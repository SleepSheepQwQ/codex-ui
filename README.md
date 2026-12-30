# Codex UI

[English](README.md) · [简体中文](README.zh-CN.md) · [Русский](README.ru.md)

A web frontend for the Codex app-server, plus a sandboxed script engine that can
read live numbers from the conversation, branch on them, and act on the
app-server — no TUI or accessibility tricks. The web client uses a Node bridge.
A direct connection for the native Compose client is in development.

Built for Termux on Android, but runs anywhere Node runs.

```text
browser ── WebSocket ── server.mjs ── stdio JSON-RPC ── codex app-server
                         (static files)                (the real codex in PATH)
```

## What it does

- Renders the structured event stream: reasoning, agent messages, tool calls,
  approvals, deltas. Refreshing the page replays recent events.
- Model and reasoning-effort pickers driven by `model/list`, so the effort sent
  upstream is always one the selected model accepts.
- New thread, steer a running turn, interrupt, token usage.
- **Script engine** (Settings → Script engine): write small JS-subset scripts
  that read `ctx.*` numbers and call `api.*` actions, triggered manually or by
  app-server events (`turn/completed`, `error`, `thread/tokenUsage/updated`, …).

## Script engine

Scripts run in a custom AST interpreter — no `eval`, no `Function`, no access to
`window`, `document`, `fetch`, or the prototype chain. Loops are capped at 20k
iterations and 500k steps. Async host calls are awaited by a generator driver,
so `await api.send(...)` reads naturally without exposing real JS.

Readable numbers (all from real app-server events):

| name | meaning |
|---|---|
| `ctx.window` | model context window (`modelContextWindow`) |
| `ctx.used` | input tokens of the last turn (incl. cached) |
| `ctx.free` | `window - used` |
| `ctx.usedPercent` | percent of window used |
| `ctx.usedTotal` | cumulative tokens this thread |
| `ctx.output` / `ctx.cached` | output / cache-hit tokens |
| `ctx.turns` | completed turns this thread |
| `ctx.threadId` `ctx.turnId` `ctx.model` `ctx.effort` `ctx.cwd` `ctx.busy` | session state |
| `ctx.lastError` | last upstream error (`message`, `additionalDetails`) |
| `ctx.lastAgentText` | last agent reply text |
| `ctx.event` | the raw event that triggered this script |

Actions:

```js
await api.send(text, opts)      // start a turn in the current/given thread
await api.wait(method, ms)      // wait for a notification, e.g. turn/completed
await api.newThread(opts)       // create a thread and switch the view to it
await api.archive(id?)          // archive a thread
await api.remove(id)            // delete a thread
await api.list(opts)            // list threads (id/name/preview/cwd)
await api.read(id?)             // thread metadata
await api.interrupt()           // interrupt the running turn
await api.call(method, params)  // whitelisted RPC: thread/*, turn/*, model/list, usage
api.log(msg) / api.toast(msg)   // run log / page toast
api.get(k) / api.set(k, v)      // values shared between script runs
api.round / min / max / abs / floor / json / now / stop
```

`api.call` refuses anything that writes config, touches the filesystem, runs
shell commands, or changes auth.

Built-in scripts: context report, auto-handoff (off by default — it really
creates a new thread and archives the old one), error translation for
429/503/turn-limit, and a turn counter.

Example — hand off to a fresh thread when the window runs low:

```js
var threshold = 30000;
if (ctx.window == null) return null;
if (ctx.free > threshold) return ctx.free;

var old = ctx.threadId;
await api.send("Summarize progress, decisions, and remaining work as a handoff note.");
await api.wait("turn/completed", 180000);
var summary = ctx.lastAgentText;

var next = await api.newThread({});
await api.archive(old);
await api.send("Continue from this handoff note:\n" + summary, { threadId: next });
```

## Run the web client (Node bridge)

```sh
npm install
npm start            # http://127.0.0.1:8787
```

Environment:

| var | default | meaning |
|---|---|---|
| `PORT` | `8787` | HTTP/WS port |
| `HOST` | `127.0.0.1` | bind address |
| `CODEX_BIN` | `codex` | codex executable |
| `CODEX_CWD` | `$HOME` | working directory for the app-server |

The bridge spawns its own `codex app-server --stdio`; it does not attach to a
running TUI. One app-server accepts `initialize` once, so independent clients
should share the bridge rather than spawn their own.

## Android APK

**Side-by-side install:** Extract `codex-ui-preview` from CI, run `sha256sum -c SHA256SUMS`
and install only `codex-ui-preview.apk` (Codex UI Chat, `dev.codexui.preview.chat`).
It stores data separately from the regular app, Codex UI Preview, Layout and Settings.
`codex-ui-preview-test.apk` is only for instrumentation with the
matching build. CI debug signatures can differ across runs. Don't uninstall an app
with data you need if an update is rejected.

Select the model and reasoning effort or check usage on the Settings home screen.
Use Display & layout to switch between rendered Markdown and raw replies or adjust sizing. Tap the strip
under a reply to see reasoning and tool details. The button on the right copies the original
Markdown; the one inside a code block copies only the code. The copy button next to each
tool's output works even when the log is collapsed. A warning indicates when only the
end of the output is available to view or copy. Long-press a history title to select
multiple conversations; Back leaves selection mode.

“命令 ×5 · 1 项失败” means one of five commands failed. Other commands may still be
running. Expand the strip to see each item's latest result. A failed or interrupted
turn is shown separately, only when the server reports that outcome.

**Check your build first.** The APK built from `109d9c5` still needs the web
bridge: run `npm start` as above and use `http://127.0.0.1:8787`. Changing
the address alone cannot enable direct connections in that APK.

The **direct development build** in `android/` uses OkHttp WebSocket to reach
Termux on the same phone without `server.mjs`. The isolated CLI `0.178.0`
handshake, JVM tests and APK build passed at `aaa8199`. Same-phone validation
is pending. The WebSocket protocol is experimental; retest other CLI versions.

1. In Termux, enter your project directory and start the server explicitly:
   `codex app-server --listen ws://127.0.0.1:8787`
2. Install `codex-ui-android.apk` from the matching CI build, keep the default
   `ws://127.0.0.1:8787`, and tap connect. Confirm migration of old HTTP or
   `/ws` addresses first. Only a successful handshake saves the address.
   If capability-token auth is enabled, enter the token in the connection field;
   it is sent only as an `Authorization: Bearer` handshake header and is not
   persisted.
3. Use the toolbar for history, new threads and model/effort settings. Send
   text to steer an active turn, or leave the field empty to interrupt it.
   Approvals and tool questions appear in separate dialogs.

The unauthenticated command is for testing; other local apps can reach loopback.
For regular use, append `--ws-auth capability-token --ws-token-file /absolute/path/to/token`
and enter the file's token in the APK, never in the URL. Authentication failures
do not trigger anonymous retries. Disconnect in Settings. To use the web client
alongside the APK, run `PORT=8788 npm start` in another terminal and open
`http://127.0.0.1:8788`. The APK stays on `8787` and never falls back to the bridge.
After a transient disconnect it retries up to six times in the foreground and
resumes only the last confirmed thread for that address. Check history if a
send is unconfirmed; it is never retried automatically.

The native settings screen also includes the same plugin contract: plugins are
stored in app preferences, can be edited or run manually, and can subscribe to
app-server events. The APK uses a Kotlin data-only interpreter (no WebView,
`eval`, reflection, or arbitrary network/filesystem access). The static preview
at `http://127.0.0.1:8787/native-preview.html` is only an early layout mockup.

Extract the `codex-ui-apk` CI artifact and run `sha256sum -c codex-ui-android.apk.sha256`
in that directory. `android-compose-device` runs `connectedDebugAndroidTest`
against a mock WebSocket inside the emulator. See the [coordination notes](docs/NATIVE_REWRITE_COORDINATION.md)
for build evidence and phone validation status.

## Test

```sh
npm test
```

- `tests/engine.test.mjs` — 30 interpreter cases, including sandbox denials
  (`eval`, `fetch`, prototype access, host writes) and the loop guard.
- `tests/ui.smoke.mjs` — 16 headless-DOM cases for the settings page: rendering,
  editing, syntax feedback, persistence, run, enable/disable, delete, reset.
- `android/app/src/test/.../PluginRuntimeTest.kt` — native plugin branches,
  loops, functions, async host actions, and stop-guard coverage.

## Release

GitHub Actions builds the web ZIP and debug APK with SHA-256 files on pushes
to `main`, pull requests, manual dispatches and `v*` tags. Only tag builds
attach the artifacts to a release.

## Security

The bridge binds to loopback by default. Do not expose it to `0.0.0.0` without
an authenticated reverse proxy: anyone who can reach the WebSocket can drive
your Codex. Scripts are sandboxed, but `api.send` still spends real tokens.

## License

MIT
