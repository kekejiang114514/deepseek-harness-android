# DeepSeek Harness for Android

English | [中文](README.zh.md) | [日本語](README.ja.md)

> **Renamed — DShAndroid is now Flint.** The project moved to the **Copfire Studio** organization: [`Copfire-Studio/Flint-agent`](https://github.com/Copfire-Studio/Flint-agent).
> This old repository is kept for history only and no longer receives updates.
> From 1.0 the application ID is `com.copfire.flint`, so Flint installs as a separate app next to the old one — export your data in the old app (设置 → 数据管理) and import it in Flint.

An Agent client that makes DeepSeek (or any OpenAI-compatible endpoint) **actually do work on a phone**.

Not another chat wrapper. What sets it apart: context compacts itself, many tools run concurrently, the phone itself can be driven through the accessibility service, a real terminal is built in, and third-party plugins can be installed.

Pure Java on top of the Android platform APIs — **zero third-party dependencies**, hand-written build chain, no Gradle.

---

## Features

### Conversation

- Streaming output with live Markdown rendering (headings, emphasis, code blocks, lists, quotes, tables)
- **Pause and continue** — while a reply streams, the send button turns into a pause button. Pausing keeps the half-written text (including the reasoning), and a **▸ 继续思考 (Continue thinking)** capsule appears under the messages: tap it to resume mid-sentence. The send button stays *send* while paused, so typing extra instructions sends them as a normal message. Long-press the button to stop outright.
- Thinking is shown as a collapsible block (collapsed by default, tap the header to expand)
- Long-press a message to copy or regenerate
- Multiple sessions with automatic titles from the first message; multi-select and delete in the drawer; deleting takes effect immediately
- **Error capsule** — when a request fails, the chat shows `⚠ request failed: <reason>` with the API's own message; tap to copy the full error
- Attachments: up to 8 files per message (2 MB each, 120k characters in total) plus images (compressed before sending)

### Endpoints, models and reasoning effort

- **Add AI provider wizard** (Settings → Endpoint & key → ＋ Add AI provider): presets for DeepSeek, OpenAI / Compatible API, Anthropic / Compatible API, Google Gemini, xAI (Grok), Kimi (Moonshot), OpenRouter — or add a custom one. Each profile has a tag, API key (with a reveal eye), base URL with an optional "auto append /v1" switch and an **API FORMAT** choice: *Chat Completions* or *Responses API* (OpenAI `/responses`, streamed).
- Multiple profiles, edit in the same full page, switch with one tap; a fresh install ships with **no preset endpoint** — you add your own. Every profile can be deleted.
- Model list is read from the endpoint's `/models` and cached per endpoint; the chat popup and the Settings model list share one cache, so both always show the same list (with a refresh button).
- Under the chat title sits `model · effort ▾`:
  - six effort levels `off / low / medium / high / xhigh / max`, mapping to different output budgets and reasoning effort
  - at `max` the filled track turns into a blue-to-purple gradient with particles flowing right
- Account **balance** (DeepSeek `/user/balance`) and token usage stats in Settings
- Custom **User-Agent** for all API requests (Settings → Endpoint & key → Network)

### Tool calling

The agent loop has **no step limit**: it keeps going as long as the model keeps asking for tools. Two guards prevent spinning in place — a repeated call returning an identical result is flagged to the model, and several identical results in a row are treated as a stall.

Within one step, read-only tools (file reads, web fetches, screen dumps) run concurrently; writes and taps stay sequential. Results are written back in the order the model requested them.

| Tool | Purpose |
|---|---|
| `fs.list` / `fs.read` / `fs.write` / `fs.mkdir` / `fs.delete` / `fs.info` | File access, bounded by the file scope (workspace / device) |
| `web.search` / `web.fetch` | Web search and page text extraction (controlled by the “Web search” switch) |
| `ui.ask` | Ask the user a multiple-choice question, rendered inline in the chat |
| `a11y.*` | Read the node tree, tap, swipe, type, wait for text (requires accessibility) |
| `app.open` / `notify` | Launch an app, post a notification |
| `shell.run` | Run a command in the built-in Alpine sandbox terminal |
| `memory.read` / `memory.update` | Long-term memory the model keeps across conversations |
| `vault.list` / `vault.fill` | Credentials that never enter the chat history |
| `browser.*` | Read / drive the in-app browser page the AI is looking at |
| `mcp.*` | Tools from user-configured MCP (HTTP) servers |

### Built-in terminal

A real Linux shell runs inside the app: **Alpine Linux in a PRoot sandbox**, the same approach as Minis. The APK ships PRoot (`libproot.so` + loaders, arm64) and an Alpine minirootfs; on first start the rootfs is unpacked into the app's private directory and PRoot binds `/dev`, `/proc` and `/sys` around it. Inside you get `apk` (Alpine's package manager — `apk add python3 git nodejs …`), bash, coreutils and the usual Alpine userland with `/root` as the working directory. The session is persistent — `cd` and exported variables survive between commands; ↑/↓ history, clear and reset buttons. The model's `shell.run` uses the same sandbox. While the rootfs is being unpacked (or if PRoot is unavailable) it falls back to the bundled static busybox (378 applets). No real root: the sandbox only fakes uid 0, Android still confines it to the app's own permissions.

### Automatic context compaction

Once history exceeds the model window the server rejects the request outright. Two layers handle it:

1. **Checked before every tool step**, not just once at the start — long tool results are the main contributor.
2. Over the threshold, oversized tool results are truncated first; if that is not enough, earlier turns are folded into a summary. **The summary extends the previous one**, so repeated compaction never drops older content.

A grey line such as `↻ folded 5 turns 24.1k → 13.8k tokens` appears in the chat so the process stays visible.

If the request is still rejected with a context-overflow error, history is compacted aggressively and retried once instead of surfacing the raw error.

### Multiple-choice cards

When a decision needs the user, the model calls `ui.ask` with 2–6 options. Cards are inline in the chat and follow the real ordering:

```
text A  →  option card  →  selection  →  text B
```

**History replays correctly**: cards are not stored separately, they are rebuilt from the conversation itself (question and options live in the `tool_calls` arguments, the answer in the following `tool` message). Switching sessions, restarting the app, or compacting the context does not break them.

### Accessibility control

With the service enabled, the model can read the screen, tap, swipe and type.

Two entry points for reading: `a11y.screen` prints a compact one-line-per-control outline with the same indices `a11y.dump` uses; `a11y.dump` returns the full JSON tree when exact attributes matter. `a11y.app` says which app is in front, and `a11y.wait` blocks until a piece of text shows up, so a tap can be followed by "wait for the next screen" instead of a fixed sleep.

Actions degrade rather than fail: clicking a text node walks up to the nearest clickable ancestor, typing walks up to the nearest editable field, and scrolling falls back to a gesture inside the node's bounds when no scrollable container is found.

The service itself is declared with a name and description, marked `stopWithTask="false"`, keeps the configuration the system hands it, and subscribes only to window-state/scroll events. If it is found off while the app is open, the chat shows a one-tap prompt to turn it back on.

Android does not allow an app to grant itself accessibility — the user must enable it manually (the settings entry deep-links to this app's accessibility page). On rooted devices the app can write the setting directly, appending rather than overwriting.

### Floating window

An optional overlay shows what the agent is doing, but only while a turn is actually running.

- A capsule at the screen edge: status icon, what it is doing ("thinking · 12s", or tool name and elapsed time), and a pause/continue button on the right
- Drag it anywhere; on release it snaps back to the nearest side
- Tap the capsule to return to the app, long-press to hide it until the next turn
- It never appears while the app itself is in the foreground

It runs as a foreground service; that notification keeps the process alive, which is what stops the system from taking the accessibility service down with it. There is a separate **background keep-alive** switch that runs the same service without the bubble.

### Long-term memory, presets, vault

- **Long-term memory** — facts the model keeps across conversations; viewable and editable in Settings → Long-term memory, written by the model via `memory.update`
- **Presets** — background and working style you set in advance (Settings → Presets)
- **Vault** — credentials the model can use via `vault.fill` without them ever appearing in the chat history

### Scheduled tasks, MCP, QQ bot

- **Scheduled tasks** — a prompt that fires on time (one-off or recurring); the task list is in Settings → Scheduled tasks
- **MCP servers** — connect external tool servers over HTTP (Settings → MCP servers); their tools are exposed as `mcp.*`
- **QQ bot** — connects the official QQ bot (WebSocket protocol), with binding/settings under Settings → QQ bot

### Data, display, logs

- **Data management** — import / export conversations, clear history; **settings backup** export / import
- **Appearance** — dark / light / follow system with a circular-reveal transition; **font size** page with a live preview bubble and a 7-step slider (follow system supported)
- **Run log** — every operation is logged (request, HTTP status, response summary, tool calls and results, errors); view, clear and export it from Settings → About → Run log. A crash leaves a marker; the next launch offers "you may have hit a problem" with view-log / export-log. The log is also mirrored to `Download/DShAndroid/dshandroid-run.log` so it can be retrieved even if the app hangs.
- Interface language: Simplified Chinese, English, Japanese and more (Settings → Language)

### Plugins

Two kinds share one directory, `/sdcard/DShAndroid/plugins/`, distinguished by their entry file.

#### Declarative HTTP plugins

A single `plugin.json` connects any HTTP API, no code required:

```json
{
  "id": "weather",
  "name": "Weather",
  "version": "1.0.0",
  "baseUrl": "https://api.example.com",
  "headers": { "Authorization": "Bearer ${TOKEN}" },
  "secrets": { "TOKEN": "your-key" },
  "tools": [{
    "name": "weather.now",
    "description": "Current weather for a city",
    "parameters": {
      "type": "object",
      "properties": { "city": { "type": "string" } },
      "required": ["city"]
    },
    "request": { "method": "GET", "url": "/v1/now?city={city}", "resultPath": "data.temperature" }
  }]
}
```

- Placeholders: `{arg}` URL-encoded, `{arg|raw}` verbatim, `{arg|json}` JSON-escaped
- Secrets: `${NAME}` resolves from `secrets`, usable in headers and URLs
- `resultPath` supports `a.b` and `list[0].name` so only the needed fields reach the model
- http/https only; responses are capped at 512 KB on read and 20k characters before reaching the model

#### DSH-compatible plugins

Tool plugins written for DeepSeek Harness run as-is:

```js
import { defineTool } from '@deepseek-ai/dsh-tools'

export function apply(ctx) {
  ctx.tools.register(defineTool({
    name: 'greet',
    description: 'Greet someone by name.',
    parameters: { name: { type: 'string', required: true } },
    async execute(args) { return `Hello, ${args.name}!` },
  }))
}
```

Implemented extension points:

| Extension point | Behaviour |
|---|---|
| `ctx.tools.register` | Register a tool |
| `ctx.on(name, fn)` | Event subscription: `turn/start`, `tool/call`, `tool/result`, `message` |
| `ctx.command(name, desc, fn)` | `/name args` in the input box, async supported |
| `ctx.service` / `ctx.get` | In-process service registry shared between plugins |
| `fs` / `path` / `os` / `process` / `util` / `url` / `crypto` | Compatibility layer; file access is confined to the plugin's own data directory |

Execution happens in the system WebView, so `async / await` and `fetch` work natively. TypeScript annotations and ESM syntax are rewritten before loading.

Missing capabilities never crash a plugin: unknown modules return a permissive placeholder, and a throwing `apply()` keeps whatever tools were already registered.

**UI plugins (`ctx.slots` / `ctx.client` / `ctx.render`) cannot work**: DSH client plugins are React components rendered inside its frontend; there is no component tree on the Android side to mount them into.

#### Plugin market

Settings → Plugins → Open plugin market. The index comes from dshmarket's open data; search and install in one tap — download, unpack into the plugin directory, reload immediately. The index is cached on disk and paginated (20 per page); tap **Refresh** in the top bar to pull the latest one.

---

## Install

Download the APK from [Releases](../../releases/latest). Android 6.0 (API 23) or newer.

> Gesture dispatch requires Android 7.0+; on older versions taps fall back to node-level actions, which fail on some custom-drawn controls.

### Configuration

Settings → Endpoint & key → ＋ Add AI provider: pick a provider preset (or custom), enter the API key and save. The model list loads from the endpoint automatically and can be picked in the chat's model popup.

---

## Building from source

### Why not Gradle

The whole project is about 120 Java files with zero third-party dependencies, so Gradle's dependency resolution and incremental builds buy nothing — while costing a downloaded distribution and hundreds of megabytes. javac + d8 + a hand-written AXML/ARSC packer produces an APK in tens of seconds.

### Dependencies

```sh
# 1. android.jar (compile-time stubs, not packaged)
#    From the Android SDK: $ANDROID_HOME/platforms/android-29/android.jar

# 2. r8.jar (contains d8, performs dex conversion)

# 3. apksigner.jar (only needed to produce a signed build)

# 4. org.json (only needed to run unit tests)
curl -Lo deps/json.jar https://repo1.maven.org/maven2/org/json/json/20231013/json-20231013.jar
```

### Build

```sh
# Unsigned (for debugging)
ANDROID_JAR=/path/to/android.jar sh build.sh

# Signed (bring your own keystore)
ANDROID_JAR=/path/to/android.jar \
R8_JAR=deps/r8.jar \
APKSIGNER_JAR=/path/to/apksigner.jar \
KEYSTORE=/path/to/release.p12 KS_ALIAS=youralias \
STORE_PASS_FILE=/path/to/pass.txt \
sh build.sh
```

Several bundled files are packed as native libraries and unpacked by the system (the manifest sets `extractNativeLibs=true`): `libbusybox.so` (fallback shell), `libproot.so` + `libproot-loader.so` / `libproot-loader32.so`, plus the `libtalloc.so` / `libandroid-shmem.so` it needs. The Alpine minirootfs is in `app/assets/alpine-rootfs.tar.gz` and is extracted to the app's files directory on first start.

### Tests

```sh
sh test/run.sh
```

Around 550 pure-JVM tests, no device needed: context compaction, version comparison, release selection, plugin parsing and loading, tar.gz extraction, effort-level mapping, conversations, profiles, secret storage, model cache, history compaction and more.

---

## Project layout

```
app/src/com/dsh/android/
├── a11y/        Accessibility service, state detection, permission guidance
├── boot/        Boot / task receivers for scheduled tasks
├── kernel/      Constants, session & profile storage, memory, vault, schedules, MCP, QQ bot, logs, updater
├── llm/         Model client (Chat Completions + Responses API), agent loop, context compaction
├── market/      Plugin market index (with disk cache) and installer
├── plugins/     Plugin model, discovery, built-in fs/web/a11y tools, JS runtime (with Node compatibility layer)
├── service/     Foreground services (floating bubble, auto task, QQ bot)
├── tools/       Tool registry, executors, shell engine (Alpine/PRoot sandbox with busybox fallback)
└── ui/          UI: chat, settings, market, terminal, browser, hand-drawn components
app/assets/      Alpine minirootfs, plugin bootstrap script
app/libs/        Bundled busybox + PRoot libraries (arm64)
tools/           Hand-written build chain (AXML / ARSC / packaging)
test/            Pure-JVM tests
```

---

## Known limitations

- UI-type DSH plugins cannot run (no frontend rendering layer)
- Node-only capabilities such as `child_process`, `net`, `dgram`, `worker_threads` are unavailable
- The terminal has no real root and no Play Store packages — it is an Alpine PRoot sandbox, packages come from `apk`
- Accessibility must be enabled once by the user in system settings
- Targets SDK 29; newer Android policy changes (e.g. exact notification permission) are not handled

---

## License

MIT. See [LICENSE](LICENSE).

Slider visuals reference [dsh-effort-switcher](https://github.com/lemonorangeapple/dsh-effort-switcher);
concurrent tool scheduling, request retry and compaction-retry follow the approach of
[DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) (MIT). This repository contains
source code from neither project.
