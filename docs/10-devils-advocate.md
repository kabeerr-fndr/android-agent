# Devil's advocate: what in the vision can't work, or can't work as stated

Written 4 December 2026 for discussion. Each item names the assumption, why it breaks, and where we landed. "Open" means we still need to decide or verify.

Sources for the Sign in with ChatGPT details: [OpenAI SIWC open-source docs](https://developers.openai.com/siwc/token-sharing-open-source), [models and inference](https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference), [preview limitations](https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations), [profiles and sessions](https://developers.openai.com/siwc/token-sharing-open-source/profiles-and-sessions). These are preview docs and may change.

## 1. Contradictions inside the vision

### 1.1 "Preserve access to context" vs what ChatGPT sign-in gives us

**Assumption:** the assistant can use what ChatGPT already knows about the user.

**Why it breaks:** a Sign in with ChatGPT token can run inference on the user's plan, but explicitly does not give access to their ChatGPT conversations, memory or API key.

**Decision:** we don't migrate ChatGPT memory. The app builds its own context store on the device, fed over time by our own conversations and by every connector we add (notifications, calendar, contacts, app integrations). This is a product feature, not a workaround: the context is ours and portable across models.

**Open:** what we store, how long, how the user sees and deletes it, and whether it is ever backed up off the device.

### 1.2 "Voice-first" vs what the ChatGPT plan covers

**Assumption:** voice in and voice out through ChatGPT.

**Why it breaks:** the plan-usage flow is the Responses API only. Audio input, the transcription API and Realtime voice are not supported.

**Decision:** speech-to-text and text-to-speech run on the phone. V1 uses Android's on-device recognizer and TTS. Later we can ship a small bundled model (for example a Whisper-class model) for better accuracy and offline use.

**Cost:** no natural interruptions mid-reply, and one extra step of latency. Acceptable for V1.

### 1.3 "No permanent desktop host" vs the candidate repositories

**Assumption:** we can assemble the product from existing Android-agent repos and MCP gateways.

**Why it breaks:** most of those projects (Droid MCP style servers, MetaMCP, Rube, Pipedream) put the AI and the MCP server on a computer or a hosted server, which controls the phone over ADB or relays tool calls. That needs a machine that is always on and connected, which is exactly what we want to avoid.

**Decision:** a native Android app runs the whole loop: sign-in, model calls, tools and execution all on the phone. The PC-driven repos are reference material only. The MCP-transport and gateway research mostly no longer applies.

### 1.4 "Reliably perform real actions" vs Accessibility as the broad fallback

**Assumption:** the agent can reliably act in any app.

**Why it breaks:** screen automation depends on each app's layout, which changes without notice, and every step costs a model call. Reliability is realistic only for deterministic paths (intents, real APIs).

**Decision:** the goal becomes "reliable for a defined task list, best effort everywhere else", and we measure it instead of assuming it. The app logs every action with its outcome:

- **Dispatched:** the intent resolved or the Accessibility action returned success.
- **Verified:** a post-check confirmed the effect, for example the expected screen or text appeared afterwards.
- **Failed:** with the reason.

A stats screen shows success rates per tool and per task, so we can see which actions are trustworthy and which need a better path.

**Open:** a fixed acceptance list of everyday tasks to rerun after each change.

### 1.5 Selling commercially vs the open-source ChatGPT track

**Assumption:** we can sell the app and still let users pay with their ChatGPT plan.

**Why it breaks:** plan usage is open to all open-source apps. Commercial Sign in with ChatGPT is a limited trial for selected partners, and paid or hosted apps go through an interest form.

**Decision:** build open source now (AGPL-3.0 plus CLA). Before selling, apply through OpenAI's form, and have an alternative ready (the user's own API key, or our metered backend).

### 1.6 Dual licensing vs reusing upstream code

**Assumption:** we can borrow from candidate repos after checking their license.

**Why it breaks:** any GPL or AGPL code we pull in can never go into a paid closed edition. The CLA only covers our contributors, not third-party code.

**Decision:** copy only permissive code (MIT, Apache-2.0, BSD) and record its source. Copyleft projects are reference only.

## 2. Not possible on an unrooted Pixel

| Wish | Why not | What we do instead |
|---|---|---|
| Act silently in other apps in the background | Accessibility acts only on the visible screen | The agent visibly takes over the screen while it works |
| Act while the phone is locked | Third-party apps can't get past the lock screen or drive apps behind it | Intents that work when locked, otherwise ask the user to unlock |
| Always-on custom wake word ("Hey ___") | The low-power hotword hardware is reserved for system apps; an always-open mic drains the battery and shows the mic indicator | Long-press the power button, with our app as the default assistant |
| Call other apps' AppFunctions | Calling them needs a privileged permission (Gemini has it, we don't) | Intents, real APIs, then Accessibility |
| Distribute on the Play Store | Google's Accessibility policy restricts apps that use the API to act autonomously (check the current wording) | Sideload or other stores. Android developer verification applies to sideloaded apps too |
| Stable elevated actions through Shizuku | It needs re-pairing over wireless debugging after every reboot | Optional extra, never required |
| Reliable control of WhatsApp, Instagram and similar | No personal API, and screens change often | Intents where possible (share, compose), Accessibility otherwise, with reliability tracked |
| Banking and secure apps | Many block screen reading or refuse to run while an Accessibility service is on; Advanced Protection mode blocks it entirely | Treat them as out of scope |
| Replace the lock screen, notification shade or quick settings | System UI belongs to Google | Read notifications and act on them, but don't replace the surfaces |
| Recents and gestures as good as the Pixel Launcher | Third-party launchers get weaker gesture and recents integration | Accept it when the launcher work begins |

## 3. Sign in with ChatGPT constraints that shape the build

- **Plan tiers:** only Plus and Pro users qualify. Plus has a five-hour usage limit shared across every app that uses the plan.
- **No shared client ID:** the app registers itself on first sign-in (`client_id=dynamic_agent_client`) and saves the client ID it is issued.
- **Loopback redirect only:** the redirect must be `http://127.0.0.1:<port>/auth/callback`, so the app runs a small local HTTP listener during sign-in. The docs say nothing about mobile; this is the first thing to prove on a real phone.
- **Request rules:** every request must set `store: false` and `stream: true`, sends the full history (no `previous_response_id`), and omits fields like `temperature` and `max_output_tokens`.
- **Tools:** function tools work. Hosted tools (computer use, file search, hosted MCP) don't.
- **Branding:** the button must say "Sign in with ChatGPT" or "Continue with ChatGPT" and use OpenAI's approved assets.

## 4. Open questions for Kabir and Aditya

1. Copyright holder and repository owner: the repo is under `kabeerr-fndr`, while the license names Aditya Painuli. Settle this before outside contributions.
2. The acceptance task list (around 10 everyday tasks) that defines "works".
3. What the context store keeps, and its privacy rules.
4. When to file OpenAI's interest form for the paid version.
5. The 01 to 09 docs linked from the README are not in the repository yet.
