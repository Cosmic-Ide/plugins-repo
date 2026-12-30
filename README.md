# Cosmic IDE plugins

This repository contains dynamically installable plugins for Cosmic IDE and the public
`plugins.json` index consumed by **Settings > Extensions > Plugins**.

Each marketplace entry provides two levels of copy:

- `description` is a concise, plain-text summary used on search result cards.
- `detailedDescription` is the full extension detail page and supports Markdown.

Keep the short description to roughly one sentence. The detailed description can use headings, lists,
links, inline code, code blocks, and other standard Markdown. For consistency, include both fields
in the repository index and the plugin's bundled `plugin.json` metadata.

## Included plugins

### Languages & Runtimes
- **Clangd Support** — `clangd` code intelligence and `clang-format` for C, C++, Objective-C, Objective-C++, and CUDA.
- **Rust Support** — `rust-analyzer` LSP, `rustfmt`, Cargo project creation/detection, and Cargo run/test/clippy workflows.
- **Go Support** — `gopls` LSP, `go.mod`/`go.work` detection, `gofmt`/`gofumpt` formatting, and Go run/test/build/tidy commands.
- **Zig Support** — ZLS code intelligence, TextMate highlighting, `zig fmt`, `build.zig` detection, and Zig build/run/test workflows.
- **Swift Support** — `sourcekit-lsp` intelligence, `swift-format`, `Package.swift` templates/detection, and `swiftly` toolchain management.
- **Java Support** — Eclipse JDT.LS with optional Lombok support, Java DAP debugger bridge, and runnable class detection.
- **Kotlin Support** — Standalone JetBrains Kotlin LSP with configurable JVM target and Gradle/Kotlin workflows.
- **Scala Support** — Metals code intelligence, sbt templates, and searchable tasks across sbt, Mill, Gradle, Maven, and Scala CLI.
- **Python Support** — `python-lsp-server`, Ruff formatting/linting, `debugpy`/`bdb` debugging, `.venv` management, and pytest workflows.
- **Dart Support** — Dart Analysis Server, `dart format`, Dart DAP adapter, `pubspec.yaml` snippets, and Pub workflows.
- **Flutter Support** — Flutter app/module/plugin templates, build mode/device/flavor configuration, and auto `pub get` on save.
- **Web Support** — TypeScript/JavaScript, HTML, and CSS language servers, Prettier formatting, and npm/pnpm/yarn/bun script discovery.
- **Vue Support** — Vue SFC Tree-sitter highlighting, `vue-language-server` (`tsdk` configurable), snippets, and Vite dev/build tasks.
- **Bun Support** — Bun script discovery, Vite/React scaffolding, package scripts, and Bun runtime/test commands.
- **Gleam Support** — `gleam lsp`, `gleam format`, Erlang/JavaScript target configuration, and Hex package commands.
- **Lua Support** — LuaLS, StyLua formatter (with `stylua.toml` support), Luacheck linting, LuaRocks, and DAP integration.
- **JSON Support** — `vscode-json-languageserver`, built-in JSON/JSONC formatting, key sorting, minification, folding, and syntax validation.
- **Markdown Support** — `markdown-oxide` LSP, TOC generation, section/fence folding, word count status bar, and relative link checking.

### Build Systems, VCS & Tools
- **AI Coding Agent** — BYOK streaming LLM chat & agent mode (OpenAI, Anthropic, Gemini, OpenRouter, Ollama, custom OpenAI-compatible) plus external CLI agent runner (Antigravity, Claude Code, Gemini CLI, Codex, OpenCode) via ACP, pre-wired to Cosmic IDE's MCP server and connected external MCP servers.
- **Git Support** — Full-featured interactive Git panel UI (staging, hunks/files, commit/amend, branches, tags, remotes, fetch/pull/push, rebase, merge, cherry-pick, stash, log, reset), gutter/status-bar indicators, blame annotations, merge conflict CodeLens actions, and `.gitignore` templates.
- **Gradle Support** — Gradle wrapper/offline/cache controls, project creation, task sync, and Java/Kotlin run target discovery.
- **Maven Support** — Apache archetypes, multi-module template, profile/settings.xml customization, lifecycle goals, and run targets.
- **Ant Support** — Java `build.xml` templates, configurable buildfile/flags, and cached Ant target discovery.
- **CMake Support** — CMake/Ninja/Make configure flags, compiler selection, `compile_commands.json` generation for clangd, build/run/test targets.
- **Android Support** — Android SDK/ADB integration, APK/bundle build & install actions, logcat, and emulator workflows.
- **DAP Debugger** — Built-in Debug Adapter Protocol panel UI, breakpoints/watches/call-stack/variables views, and multi-language adapter registry.
- **Diff Support** — TextMate syntax highlighting and GitHub-style rich HTML previews for unified diff and patch files.
- **HTTP Client** — `.http`/`.rest` request execution, response inspector, environment variable files (`http-client.env.json`), and cURL import/export.
- **VNC Viewer** — Integrated VNC client panel UI with multi-profile manager, scaling/quality controls, and on-device display sessions.

## Toolchain Setup Notes

Setup actions run only after the user confirms the terminal handoff:
- **Git Support** installs `git`, `openssh`, and `git-delta`.
- **Rust Support** installs `rust`, `rust-analyzer`, and `gcc`.
- **Clangd Support** installs `clang`; **CMake Support** remains independent, installs `cmake` and `make`, and exports `compile_commands.json` for `clangd`.
- **Gradle Support**, **Maven Support**, **Ant Support**, **Java Support**, and **Scala Support** install their respective JDKs/build tools via pacman or non-interactive SDKMAN/Coursier.
- **Kotlin Support** downloads the standalone JetBrains Kotlin LSP bundle.
- **Diff Support** provides syntax highlighting and rich diff previews without requiring an external LSP.

## Build & Package

The plugin build compiles against the sibling Cosmic IDE checkout without packaging Cosmic's API
classes into the plugin APK:

```sh
./gradlew :plugins:rust-support:packageReleasePlugin
```

Package all plugins and refresh SHA-256 checksums in `plugins.json`:

```sh
./gradlew updatePluginsIndex
```

The installable ZIPs are written under `artifacts/` with updated `plugins.json` metadata. Each bundle contains `plugin.json` and a loadable `plugin.apk`.

To validate plugin manifests, `plugins.json` entries, and committed artifact checksums:

```sh
./gradlew verifyPluginManifests
```

## License

All official Cosmic IDE plugins in this repository are free and open source software licensed under the [GNU General Public License v3.0](LICENSE). Every official plugin in this index is free to use, study, modify, and redistribute with no paywalls or proprietary restrictions.
