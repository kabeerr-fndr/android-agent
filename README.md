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

## License

Copyright (C) 2026 Aditya Painuli.

Licensed under the [GNU Affero General Public License v3.0](LICENSE). Commercial licenses are available from the copyright holder. Contributions require the [Contributor License Agreement](CLA.md); see [CONTRIBUTING.md](CONTRIBUTING.md).
