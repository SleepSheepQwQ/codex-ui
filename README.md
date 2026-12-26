# Codex UI

[English](README.md) · [简体中文](README.zh-CN.md) · [Русский](README.ru.md)

A web frontend for the Codex app-server, plus a sandboxed script engine that can
read live numbers from the conversation, branch on them, and act on the
app-server — no TUI, no accessibility tricks, no native modules.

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

## Run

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

`android/` is a thin WebView shell (no AndroidX, no bundled server). It renders
the bridge running in Termux on the same phone:

1. In Termux: `cd ~/codex-ui && npm start`
2. Install `codex-ui-android.apk` from the release, open it, keep the default
   `http://127.0.0.1:8787`, tap connect.

The APK is built by CI (`gradle assembleDebug`); nothing Android-related is
compiled on the phone.

## Test

```sh
npm test
```

- `tests/engine.test.mjs` — 30 interpreter cases, including sandbox denials
  (`eval`, `fetch`, prototype access, host writes) and the loop guard.
- `tests/ui.smoke.mjs` — 16 headless-DOM cases for the settings page: rendering,
  editing, syntax feedback, persistence, run, enable/disable, delete, reset.

## Release

GitHub Actions runs both suites on every push and packages `codex-ui.zip`
(+ `.sha256`). Tagging `v*` attaches them to the release.

## Security

The bridge binds to loopback by default. Do not expose it to `0.0.0.0` without
an authenticated reverse proxy: anyone who can reach the WebSocket can drive
your Codex. Scripts are sandboxed, but `api.send` still spends real tokens.

## License

MIT
