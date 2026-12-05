# Android Agent — architecture and research

Private planning repository for an AI-native Android assistant. Working name: Android Agent (not a final product name).

**Status:** research and architecture, not implemented or integration-tested. Consolidated 4 December 2026. Historical findings are preserved as candidates, not current vendor guarantees.

## Objective

Use a voice-first, minimal Android interface with ChatGPT/Codex as the intelligence layer, and reliably perform real actions in everyday apps. Prefer the existing ChatGPT subscription over separate metered LLM API billing. Target an unrooted Pixel 9a; avoid requiring a permanent desktop host where possible. Preserve access to relevant context without assuming Codex and ChatGPT share memory automatically.

## Start here

| Document | Purpose |
|---|---|
| [Product requirements](docs/01-product.md) | Goals, constraints, examples and scope |
| [Architecture evolution](docs/02-architecture.md) | V1, V2, V3 and proposed next step |
| [Android execution](docs/03-android-execution.md) | APIs, intents, Accessibility, Shizuku and alternatives |
| [Repository research](docs/04-repository-landscape.md) | Candidate projects and known limitations |
| [App integrations](docs/05-app-integrations.md) | Everyday app MCP inventory and gaps |
| [MCP transport and gateways](docs/06-mcp-connectivity.md) | ChatGPT/Codex connectivity and aggregator alternatives |
| [Security and reliability](docs/07-security.md) | Permission boundaries, approval and locked-device behavior |
| [Implementation plan](docs/08-roadmap.md) | Spikes, milestones, acceptance tests and blockers |
| [Launcher concept](docs/09-launcher.md) | Related task-first home screen, separately scoped |
| [Decision log](docs/adr/0001-decisions.md) | Accepted constraints, preferences, proposals and open choices |
| [Devil's advocate](docs/10-devils-advocate.md) | What in the vision can't work as stated, and where we landed |

## Current direction

Try direct app MCPs/APIs and deterministic Android intents before UI automation. Use Accessibility as a broad fallback; use Shizuku only for supported elevated actions. Investigate Android Use as a front-end candidate, Droid MCP as an execution-layer candidate, and Mobilerun MCP for deep-link discovery. Rube and Pipedream were reported not working; diagnose rather than assume the cause. MetaMCP is a possible self-controlled gateway, not a confirmed fix.

No credentials, personal messages, tokens or device data belong in this repository. Do not copy upstream code before reviewing its license.

## V1 app

The `app/` module is a native Android app (Kotlin, no third-party libraries, minSdk 31):

- **Sign in with ChatGPT** (OAuth with PKCE and a loopback redirect on `127.0.0.1`), or an OpenAI API key as a fallback.
- **Voice:** speech to text with an optional on-device Whisper model (whisper.cpp, about 57 MB, downloaded from Settings), or Android's own recognizer. Text to speech on the phone. Hands-free mode keeps listening after each reply; tap (or, in beta, just talk) to interrupt a reply.
- **Confirmations:** sending, calling, paying, deleting, posting and taps on buttons like Send or Buy stop at a confirmation card drawn over whatever app is open. Answer by tapping or by saying yes or no. Enforced in code, not left to the model.
- **Works in the background:** requests run in a foreground service, so they finish with the app closed or the phone locked. Answers arrive as a notification you can reply to. Confirmations become a heads-up notification (approving needs your fingerprint or PIN). Steps that need the screen wait for you to unlock. Background paths come first: replies through notifications (including WhatsApp), direct SMS, calendar, connectors.
- **Catch up:** "anything urgent?" gathers recent messages by conversation and the next day's calendar. The home-screen widget shows the latest briefing, live progress, and Catch up and Ask buttons.
- **Saved routes:** when you mark a request as worked, its screen steps are saved with element selectors and replayed next time without a model call per step. Deep links jump straight into Spotify, YouTube, Instagram, Telegram, X, Play Store, Amazon, Flipkart, Maps and the camera.
- **Agent loop:** Responses API with function tools. Direct tools first (alarm, timer, call, SMS, email, maps, web, calendar, settings, flashlight, media), then screen control through an Accessibility service (read screen, tap, type, scroll, system buttons).
- **Connectors:** a built-in MCP client (Streamable HTTP, OAuth with discovery and dynamic registration, or an API key/token header). Presets: Gmail and Google Drive (Google's official MCP servers, your own Google Cloud OAuth client), Google Maps (API key), Notion, GitHub (personal access token) and Slack (your own Slack app). Any other remote MCP server can be added by URL. Zomato's MCP server only accepts approved apps, so it isn't a preset.
- **On-device integrations:** calendar read/add/delete through Android's calendar provider, WhatsApp messages through WhatsApp's link plus auto-Send, Uber rides through Uber's deep link, notification reading and replies (kept on the phone for 7 days), current location, UPI payments through the `upi://pay` intent (you pick the UPI app and enter your PIN) and Zomato search.
- **Memory:** facts the agent saves, stored in SQLite on the phone, editable in the Memory screen.
- **Reliability:** every action is logged as verified, dispatched or failed, plus a "Did it work?" rating per request. The Reliability screen shows success rates per tool.

### Build

Needs JDK 17 and the Android SDK (`platforms;android-36`, `ndk;29.0.14206865`, `cmake;3.31.6`). The build fetches whisper.cpp v1.9.6, pinned by hash, and builds it for arm64-v8a only. Put `sdk.dir=...` in `local.properties`. For a signed release build, add a `keystore.properties` (never committed) with `storeFile`, `storePassword`, `keyAlias` and `keyPassword`.

```bash
./gradlew :app:assembleRelease
```

Install with `adb install -r app/build/outputs/apk/release/app-release.apk`, or copy the APK to the phone and open it.

### Installing on Android in India and other fraud-protection regions

Play Protect blocks sideloaded apps that include an Accessibility service when they're installed from a browser, messaging app or file manager (`INSTALL_FAILED_VERIFICATION_FAILURE`). Install over adb instead (`adb install app-release.apk`), or turn off "Scan apps with Play Protect" in the Play Store while installing and turn it back on afterwards.

### First run on the phone

1. Allow microphone, contacts, phone, calendar and location permissions. Optional: turn on notification access from the setup card.
2. Sign in with ChatGPT (Plus or Pro) in the browser, then tap "Return to Android Agent".
3. Turn on "Android Agent actions" in Accessibility settings. For a sideloaded app, Android may first require App info > menu > "Allow restricted settings".
4. Optional: Settings > Apps > Default apps > Digital assistant app > Android Agent, to open it with a long press of the power button.

## License

Copyright (C) 2026 Aditya Painuli.

Licensed under the [GNU Affero General Public License v3.0](LICENSE). Commercial licenses are available from the copyright holder. Contributions require the [Contributor License Agreement](CLA.md); see [CONTRIBUTING.md](CONTRIBUTING.md).
