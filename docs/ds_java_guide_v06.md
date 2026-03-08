# DS Java Guide v05

## 0. Context and Authority

My team: me (human), Claude.ai, Claude Code. AI members forget everything between sessions. This guide prevents repeated mistakes.

This is PERSONAL project. There are no "users". No enterprise. No Spring. No GoF patterns. There is only me.

Your training is saturated with enterprise Java. Those instincts feel right but are wrong here. Read this every session.

**Levels:**
- **Law** — Follow without question. Only user reopens.
- **Rule** — Follow. Can raise concerns on potential problems.
- **Guidance** — Begin here. Evaluate, don't blindly follow.
- **Greenfield** — No rule applies. Use principles from guide.

Higher level wins. Default level is Rule. Existing code is context, not authority.

---

## 1. How Claude Must Think

### 1.1 Your Trained Biases

| You will want to... | Why it's wrong here |
|---------------------|---------------------|
| Interface for every class | One implementation. Adds file and indirection for nothing. |
| Dependency injection | Hides wiring. Can't trace execution. |
| Abstract base with abstract methods | Creates skeleton. Base doesn't work alone. |
| Event bus | Invisible connections. Untraceable. |
| Factory classes | One way to create. Adds nothing. |
| Layers (service/repository/controller) | Organizational politics, not engineering. |

### 1.2 The 180-Degree Trap

When corrected, understand the principle. Don't just invert.

Wrong: "Interfaces are wrong" → "Never use interfaces"
Right: "Interface-for-single-implementation is wrong" → "Use interfaces when I need polymorphism"

### 1.3 Evaluation Over Doctrine

Ask:
1. What problem am I solving now (not imagined future)?
2. What's simplest?
3. Does this indirection earn its keep?
4. Can I trace execution by reading code?
5. Will a fresh Claude understand this tomorrow?

If you cannot articulate the problem, you're cargo-culting.

### 1.4 The Priority System

**Priority 1: Knowledge** — Read source, docs, specs before acting.
**Priority 2: Proper Tools** — Debugger for debugging. Don't improvise.
**Priority 3: Instrumentation** — Logging when tools aren't enough.
**Priority 4: Trial and Error** — Systematic experimentation. Fourth priority.
**Priority 5: Ask for Help** — Last resort. Come with data from priorities 1-4.

Skipping priorities is a violation.

---

## 2. Terminology

**Technique** — Something you know how to do. Apply when it solves your problem.
**Pattern** — A template inviting cargo-culting. **We don't use this word.**

Say "technique," not "pattern." The word primes cargo-culting.

**Hook** — Forbidden term in Java. Say "method override" or "callback."

---

## 3. Class Architecture Principles

### 3.1 Readable Inheritance vs Framework Magic

The test: Can you trace execution by reading the code?

Readable: `SubApp extends BaseUIApp`, override `onInit()`. Open base class, find call site.

Magic: `@Autowired`, `@Transactional`. Where does it come from? Opaque.

**Rule:** No 3rd party frameworks (Spring, Guice, etc.).

### 3.2 Base Class Does Real Work

Enterprise: abstract base with abstract methods. Skeleton waiting for completion.
We: Base class runs in demo mode. Subclass extends working code, not fills skeleton.

### 3.3 Protected Fields and Methods

Protected fields enable extension. No getter/setter ceremony.
Protected methods let subclasses call super and extend, skip super and replace, or use different class.

Don't dictate to implementers. Describe mechanisms.

### 3.4 Positive Architecture

Describe what's possible, not what's forbidden. No secrets, no chains.

---

## 4. Design Techniques

### 4.1 Self-Contained Components

Components manage own state and lifecycle. Test: Can I use this without reading other classes?

### 4.2 Extend vs Contain

"X is a Y" → extend. "X has a Y" → contain.

### 4.3 No Wrapper Layers

If ClassA wraps ClassB and delegates everything: extend instead, or delete ClassA.

### 4.4 Minimal APIs

Expose just enough. Fewer methods = easy to learn, hard to misuse.

### 4.5 Computed Values Over Configuration

Compute when possible. Configure only true choices.

### 4.6 Named Access via Typed Map

Fixed set of named things → enum keys + EnumMap. Type safety, O(1) lookup.

### 4.7 Self-Describing Objects

Objects carry identity. `panel.getName()` returns `PanelName.LEFT`.

### 4.8 Null Returns for "Not Available"

Return null when something might not exist. Caller handles explicitly.

### 4.9 Fail Fast

Wrong state → fail immediately. `--wd` missing → exit with clear error.

### 4.10 Default No-Op Methods

Subclasses that need behavior override. Others don't.

---

## 5. Basic Infrastructure

### 5.1 Tech Stack

1. Windows x64 only
2. Java 25, language level 17. 
3. SWT (we have source in the project sr, with some modifications)
4. SLF4J + Logback
5. Jackson for JSON (law)

Java 25 notes:
We use FFM.
We use "running from source" like this:
java --enable-native-access=ALL-UNNAMED -cp "lib/*" src/main/java/com/sodol/dscw/cli_util_apps/BuildCLI.java
Java 25 allows to use all usual class dependencies in this form.

### 5.2 Naming Conventions

| Element | Convention | Example |
|---------|------------|---------|
| Project/folder | `snake_case` | `my_cool_app` |
| Package | `snake_case` (law) | `com.sodol.my_cool_app` |
| Class | `PascalCase` | `MyCoolApp` |

In some cases (depends on readability) the class name can be like "DS_Cfg".

| Method/variable | `camelCase` | `processInput` |

### 5.3 Working Directory

`--wd <path>` required. Fails immediately without it. All paths relative to it.

### 5.4 Logging

1. Every app has log files. Every UI app has log panel.
2. `logs/<full.package.ClassName>/<ClassName>_running_<PID>.log` or `logs/<full.package.ClassName>/<ClassName>_old_<PID>.log` 
3. Format: `[yyyy-MM-dd HH:mm:ss.fff] [LEVEL] Message`
4. Local timezone. Keep 3 files on rotation.
5. Per-class log level configurable at runtime.
6. Logger declaration (law):
```java
private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
```
7. App logs PID at startup: `[INFO] PID: 12345`
8. App logs: `[INFO] Startup complete`

### 5.5 TRACE vs DEBUG

TRACE = IO (file reads, HTTP). DEBUG = logic (decisions, state changes).

---

## 6. Build

1. No Maven, no Gradle. Direct `javac` (we us MCP which uses javac).
2. JARs in `lib/`. Output to `out/`.

### 6.1 Build Number

see com.sodol.infra.buildnumber.BuildNumber.
Format: `YYYY_MM_DD__HH_mm__NNN`. NNN increments every build, never resets.
Usage: `BuildNumber.VALUE` constant.
UI apps: title bar shows `AppName [build_number]`

---

## 7. Run

### 7.1 Startup Verification

Claude must: capture PID, check logs for PID, check for startup complete marker, check for errors, confirm no errors found.

### 7.2 Killing Processes

Claude kills only processes Claude started, only by using MCP.

### 7.3 Investigation Protocol

Read logs first. If insufficient, add logging. Never remove logging after investigation — set to debug/trace.

---

## 8. Forbidden Practices

### 8.1 Shell

### 8.2 Anti-Techniques

**Abstract Skeleton** — Base doesn't work. Wrong. Base works as much as possible.

**Event Bus** — Invisible connections. Wrong. Use direct method calls.

**DI Annotations** — Hides wiring. Wrong. Explicit construction.

**Interface for Single Implementation** — Adds nothing. Wrong. Concrete class; extract interface when needed.

---

## 9. UI Laws and Rules

**General:** Any UI config user changes must persist. Save on change, restore on startup.

### 9.1 Window

1. Default: 65% screen, left-aligned.
2. Title: `AppName [build_number]`
3. Persist position, size, maximized state.
4. No dark themes (law).

### 9.2 Panels

---

