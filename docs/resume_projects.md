# Projects (2026)

## Summary

Solo developer of a Java desktop framework and five applications built on it (2026). **All of these projects were
built with AI coding agents (Claude Code, OpenAI Codex):** I directed the agents and approved their plans before
they changed code. The agents worked through tools I wrote for them: build, debugging, git and UI-testing tools,
written instructions for each project, and automated checks they run to verify their own changes.

## How I worked with AI

- **Agent tools:** Wrote an MCP server, and the agent sessions that run it, giving each AI session a restricted set
  of folders plus compile, run, git and Java debugger tools (breakpoints, stepping, inspecting variables).
- **UI testing:** Added an HTTP API to my desktop apps that lets an agent find controls, click, type and take
  screenshots, so it can check the UI changes it made.
- **Rules and checks:** Every project has written instructions for the agent: stop on non-trivial issues, plan
  before changing code, never run apps without permission. Agents verify changes with automated check suites and
  through each app's HTTP API instead of by hand.

---

## UCAI (Universal Client for AI) — desktop workbench for AI coding agents

Mar–Nov 2026 · built with AI · [github.com/dsodol/headless_rider](https://github.com/dsodol/headless_rider)

- **Rich text editor for writing documents together with an AI agent.** You and the agent take turns, and the
  editor enforces whose turn it is: during yours, the agent's file tools refuse to change the document. When you
  hand it over, the editor becomes read-only, notifies the agent's chat session and reloads each edit the agent
  saves. It also has an HTML source view, spell-check, a table of contents and automatic backups.
- One desktop client for sessions with four AI agents: Claude Code, OpenAI Codex, the Claude API and Qwen. It has
  projects, transcripts, prompt libraries, conversation branching and live lists of each agent's models.
- Wrote a Java client for Claude Code's Agent SDK protocol that needs no Node or Python runtime, checked against
  Anthropic's TypeScript and Python SDKs. Also connected to the OpenAI Codex app server.
- Sessions are stored in PostgreSQL, readable through an HTTP API, and each session gets its own MCP tool server.

*Tech: Java 25, SWT, PostgreSQL, MCP, Anthropic API, WebView2, TinyMCE*

## japp — Java desktop application framework

Jan 2026–present · built with AI · [github.com/dsodol/japp](https://github.com/dsodol/japp)

- The base for all the other projects: a window with movable panels that plug-in modules fill with their own tabs,
  menus and background services.
- Includes an embedded browser built on Microsoft WebView2 and called directly from Java (no packaged wrapper),
  editors, a terminal, a Git UI, and the UI-testing API above.

*Tech: Java 25, SWT, Jackson, WebView2*

## DS_Money — personal finance tracker

Oct 2026 · built with AI in 2 days

- An embedded browser signs in to the bank and downloads statements. PDF and QFX bank files are then filed and
  imported into PostgreSQL automatically.
- Matched 1,703 Amazon orders to credit-card charges by card, amount and ship date (118 of 124 Amazon charges
  matched).

*Tech: Java 25, SWT, PostgreSQL, PDFBox, WebView2*

## DS Imgen — local text-to-image generation

Oct 2026 · prototype built with AI in 1 day

- Runs image models (FLUX, SDXL, Qwen-Image) locally without Python. It manages the stable-diffusion.cpp server,
  picks the right build for the machine's GPU, and downloads models from Hugging Face.

*Tech: Java 25, SWT, stable-diffusion.cpp, Hugging Face*

## DS Frege — digital edition of Frege's *Begriffsschrift* (1879)

Oct 2026 · built with AI in 4 days

- Used AI to transcribe the German original from 1879 Gothic-type scans and to translate it into English. Every
  page was checked against the scans and recorded in a review log, and scripts check the formulas automatically.
- Shows each page with the scan, the German text and the English translation side by side, and draws Frege's
  diagram-style logic notation as SVG images.

*Tech: Java 25, SWT, WebView2, SVG*

## elog_ide — language tools for a custom notation

Sep–Oct 2026 · built with AI · ~95 commits in 4 weeks

- A grammar-driven parser: it reads a grammar written in a custom grammar notation (OGN), checks the grammar, and
  parses source text by it, with an error-tolerant mode for live editing.
- An HTTP language service (syntax colouring, error reports, bracket matching) with a browser editor, used by both
  the desktop editor and Claude Code. It replaced an earlier version built on ANTLR (a standard parser generator).

*Tech: Java 25, CodeMirror, HTTP/JSON*
