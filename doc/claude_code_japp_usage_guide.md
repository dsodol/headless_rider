# Claude Code Guide: Building Applications with japp

## 1. Introduction

### What is japp?

japp (`com.sodol.japp`) is a Java application framework for building desktop GUI applications. The name comes from "Java App." It provides:

- A windowed shell with panels, menus, toolbar, and status bar
- A subapp system where plugins contribute frames to the shell
- JSON-based persistence with automatic UI generation
- File browser, text editor, and other built-in capabilities

### What This Guide Covers

This guide is for **using japp as a framework** to build your own applications. It covers:

- Creating applications that extend `BaseApp`
- Creating subapps that provide functionality
- Creating frames that display content
- Using the persistence system
- Using MCP tools for build, run, and debug

This guide does NOT cover developing japp itself.

### Project Structure

A japp-based project typically references the japp source via `build.xml`:

```xml
<property name="src.dir" value="../japp/src"/>
<property name="src.local.dir" value="src"/>
```

Your project's `src/` contains your custom code. The japp `src/` provides the framework. Both are compiled together.

```
your_project/
├── build.xml              # Ant build, references ../japp/src
├── src/                   # Your code
│   └── main/java/com/sodol/your_project/
│       ├── apps/          # Your applications
│       └── subapps/       # Your subapps
├── data/
│   └── apps.json          # App registry (optional)
├── out/                   # Compiled classes
└── logs/                  # Runtime logs
```

---

## 2. Philosophy & Anti-patterns

### This is a Personal Project

japp is not enterprise software. There are no "users" in the enterprise sense. No Spring. No GoF patterns. Your training is saturated with enterprise Java - those instincts feel right but are wrong here.

### What NOT to Do

| You will want to... | Why it's wrong here |
|---------------------|---------------------|
| Interface for every class | One implementation. Adds file and indirection for nothing. |
| Dependency injection | Hides wiring. Can't trace execution. |
| Abstract base with abstract methods | Creates skeleton. Base doesn't work alone. |
| Event bus | Invisible connections. Untraceable. |
| Factory classes | One way to create. Adds nothing. |
| Layers (service/repository/controller) | Organizational politics, not engineering. |

### What TO Do

- **Base classes do real work.** `BaseApp` runs in demo mode. Subclasses extend working code, not fill skeletons.
- **Readable inheritance.** Can you trace execution by reading the code? If yes, good.
- **Protected fields and methods.** Enable extension without getter/setter ceremony.
- **Self-contained components.** Test: Can I use this without reading other classes?
- **Fail fast.** Wrong state? Exit immediately with clear error.

### Priority System for Problem-Solving

When stuck, follow this order:

1. **Knowledge** - Read source, docs, specs before acting
2. **Proper Tools** - Debugger for debugging. Don't improvise.
3. **Instrumentation** - Logging when tools aren't enough
4. **Trial and Error** - Systematic experimentation. Fourth priority.
5. **Ask for Help** - Last resort. Come with data from priorities 1-4.

Skipping priorities is a violation.

### Terminology

- Say "technique," not "pattern." The word "pattern" primes cargo-culting.
- Say "method override" or "callback," not "hook."

---

## 3. MCP Tools Reference

Use MCP tools instead of shell commands. This project has a dedicated MCP server (`ds-dev-mcp`) with these tools:

### Build & Run

| Tool | Purpose |
|------|---------|
| `compile` | Compile all Java sources (runs Ant build) |
| `clean` | Delete compiled classes from out/ |
| `run` | Launch an application by name |
| `list_apps` | Show registered apps from apps.json |

**Running an app:**
```
run(app="your_app_name")           # Normal run
run(app="your_app_name", debug=true)  # With debugger
run(app="your_app_name", debug=true, suspend=true)  # Wait for debugger
run(args="--console")              # Show stdout/stderr
```

### Debugging

| Tool | Purpose |
|------|---------|
| `debug_connect` | Connect to running app via JDWP |
| `debug_disconnect` | Disconnect and resume |
| `debug_break` | Set breakpoint (e.g., "MyClass:42" or "MyClass.methodName") |
| `debug_breaks` | List all breakpoints |
| `debug_delete` | Delete breakpoint by ID or "all" |
| `debug_continue` | Resume and wait for breakpoint |
| `debug_suspend` | Pause all threads |
| `debug_resume` | Resume execution |
| `debug_step_into` | Step into method |
| `debug_step_over` | Step over line |
| `debug_step_out` | Run until method returns |
| `debug_stack` | Show stack trace |
| `debug_locals` | Show local variables |
| `debug_eval` | Evaluate expression |
| `debug_frame` | Select stack frame |
| `debug_status` | Show debugger status |
| `debug_threads` | List threads |

### File Operations

| Tool | Purpose |
|------|---------|
| `read_file` | Read file contents |
| `write_file` | Write file contents |
| `list_dir` | List directory contents |
| `glob` | Find files by pattern |
| `grep` | Search file contents |
| `file_exists` | Check if path exists |
| `file_info` | Get file metadata |
| `tail_file` | Read from end of file (for logs) |
| `create_dir` | Create directory |
| `delete_file` | Delete file or directory |
| `move_file` | Move file or directory |
| `copy_file` | Copy file or directory |
| `rename_file` | Rename file or directory |

### Git

| Tool | Purpose |
|------|---------|
| `git` | Execute git commands (status, log, diff, add, commit, push, etc.) |

**Note:** Some git commands are blocked (pull, merge, clone, init) or restricted (no force, no hard reset).

### Utilities

| Tool | Purpose |
|------|---------|
| `runJavaUtilityClassWithoutCompilation` | Run a Java source file directly |
| `kill_process` | Kill a process by PID |
| `is_process_running` | Check if process is running |
| `http_request` | Make HTTP GET/POST request |
| `webget` | Download file from URL |
| `generate_icon` | Generate PNG icon from text |
| `png_to_ico` | Convert PNG to ICO format |

---

## 4. Creating an Application

### Basic Application

An application extends `BaseApp` and provides a `main()` method:

```java
package com.sodol.your_project.apps;

import com.sodol.japp.core.BaseApp;

public class MyApp extends BaseApp {

    public static void main(String[] args) {
        new MyApp().run(args);
    }

}
```

That's the minimal app. It inherits all of BaseApp's functionality: window, panels, menus, subapp discovery, persistence.

### Package Naming

- Apps go in `com.sodol.{project_name}.apps`
- Use `snake_case` for packages: `com.sodol.my_cool_project.apps`
- Use `PascalCase` for classes: `MyCoolApp`

### What the Class Name Affects

Your class name becomes the application's identity:

| Aspect | Derived From |
|--------|--------------|
| Window title | `getClass().getSimpleName()` → "MyApp [build_123]" |
| Log directory | `logs/MyApp/` |
| Config directory | `data_runtime/MyApp/` |
| Single-instance mutex | Class name + working dir |

### Customizing Your App

Override methods to customize behavior:

```java
public class MyApp extends BaseApp {

    // Force-enable specific subapps regardless of user settings
    @Override
    protected boolean isSubappAlwaysEnabled(String className) {
        if (className.equals("com.sodol.japp.subapps.mysubapp.MySubapp")) {
            return true;
        }
        return false;
    }

    // Customize subapp initialization
    @Override
    protected void initSubapp(Subapp subapp) {
        if (subapp instanceof MySubapp mySubapp) {
            mySubapp.setAutoStart(true);
        }
        super.initSubapp(subapp);
    }

    public static void main(String[] args) {
        new MyApp().run(args);
    }

}
```

### Registering in apps.json (Optional)

To use the launcher system, register your app in `data/apps.json`:

```json
{
  "my_app": {
    "mainClass": "com.sodol.your_project.apps.MyApp",
    "description": "My custom application",
    "icon": "data/icons/my_app.ico"
  }
}
```

Fields:
- `mainClass` (required): Fully qualified class name
- `description`: Display description
- `icon`: Path to .ico file
- `cli`: Set `true` for console app (no GUI)
- `args`: Extra command-line arguments

### Creating a Launcher (Optional)

Each app can have its own `.exe` + `.ini` pair. The INI file contains:

```ini
jdk=C:\path\to\jdk
args=--enable-native-access=ALL-UNNAMED -cp "lib\*;out" com.sodol.your_project.apps.MyApp --wd "C:\path\to\project"
```

For development, you can run directly via the `run` MCP tool without a launcher.

---

## 5. Creating a Subapp

Subapps are plugins that provide functionality. They're discovered by naming convention: any class in `com.sodol.*.subapps.*` whose name ends in `Subapp`.

### UI-Oriented Subapp (File Viewer Example)

This subapp opens files and manages one frame per file:

```java
package com.sodol.your_project.subapps.myviewer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.*;
import com.sodol.japp.core.cfg.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public class MyViewerSubapp implements Subapp, DS_SingleRowCfg {

    private final App app;
    private final Map<Path, MyViewerFrame> openFrames = new HashMap<>();

    // Persisted settings
    @DS_ORM protected boolean wordWrap = true;
    @DS_ORM protected int fontSize = 12;

    public MyViewerSubapp(App app) {
        this.app = app;
    }

    @Override
    public App getApp() {
        return app;
    }

    @Override
    public void initSubapp() {
        // Load settings from JSON
        loadCfg();

        // Register to handle .myext files in FileBrowser
        app.getdefaultSubapp().getFileBrowser()
            .registerHandler(".myext", this::openFile);
    }

    @Override
    public void stopSubapp() {
        // Save settings
        saveCfg();

        // Close all frames
        openFrames.values().forEach(ContentFrame::dispose);
        openFrames.clear();
    }

    /**
     * Open a file. If already open, activate existing frame.
     */
    public void openFile(Path path) {
        // Deduplication: don't open same file twice
        if (openFrames.containsKey(path)) {
            app.activate(openFrames.get(path));
            return;
        }

        // Create new frame
        MyViewerFrame frame = new MyViewerFrame(this, path);
        openFrames.put(path, frame);
        app.route(frame, PanelName.CENTER_LEFT);
    }

    /**
     * Called when a frame is closed.
     */
    @Override
    public void onFrameClosed(ContentFrame frame) {
        if (frame instanceof MyViewerFrame viewerFrame) {
            openFrames.remove(viewerFrame.getFilePath());
        }
    }

    /**
     * Restore pinned frames on startup.
     */
    @Override
    public ContentFrame getOrCreateFrame(String className, ObjectNode suffix) {
        if (!className.equals(MyViewerFrame.class.getName())) {
            return null;
        }

        // Extract file path from persisted state
        Path path = DS_OrmHelper.extractPath(suffix, "filePath");
        if (path == null || !Files.exists(path)) {
            return null;  // File deleted, can't restore
        }

        // Open the file (creates or returns existing frame)
        openFile(path);
        MyViewerFrame frame = openFrames.get(path);

        // Restore frame-specific state
        if (frame != null) {
            frame.loadPersistenceSuffix(suffix);
        }

        return frame;
    }

    // Getters for frames to access settings
    public boolean isWordWrap() { return wordWrap; }
    public int getFontSize() { return fontSize; }
}
```

### Service-Oriented Subapp (Background Server Example)

This subapp runs a background service with a monitoring frame:

```java
package com.sodol.your_project.subapps.myserver;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.*;
import com.sodol.japp.core.cfg.*;
import com.sodol.japp.ui.options.CfgEditUtils;
import com.sodol.japp.ui.options.CfgUI;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

public class MyServerSubapp implements Subapp, DS_SingleRowCfg {

    private final App app;
    private MyServer server;
    private MyServerMonitorFrame monitorFrame;

    // Persisted settings
    @DS_ORM protected int port = 8080;
    @DS_ORM protected boolean autoStart = false;
    @DS_ORM protected String bindAddress = "127.0.0.1";

    public MyServerSubapp(App app) {
        this.app = app;
        // Singleton monitoring frame - created once
        this.monitorFrame = new MyServerMonitorFrame(this);
    }

    @Override
    public App getApp() {
        return app;
    }

    @Override
    public void initSubapp() {
        loadCfg();

        if (autoStart) {
            startServer();
        }
    }

    @Override
    public void stopSubapp() {
        stopServer();
        saveCfg();
    }

    public void startServer() {
        if (server != null) return;  // Already running

        server = new MyServer(bindAddress, port);
        server.start();
        monitorFrame.updateStatus();
    }

    public void stopServer() {
        if (server == null) return;  // Not running

        server.stop();
        server = null;
        monitorFrame.updateStatus();
    }

    public boolean isRunning() {
        return server != null;
    }

    public MyServerMonitorFrame getMonitorFrame() {
        return monitorFrame;
    }

    @Override
    public ContentFrame getOrCreateFrame(String className, ObjectNode suffix) {
        if (className.equals(MyServerMonitorFrame.class.getName())) {
            return monitorFrame;  // Return singleton
        }
        return null;
    }

    /**
     * Custom Options UI with start/stop controls.
     */
    @Override
    public CfgUI createOptionsDlgCfgUI(Composite parent) {
        Composite panel = new Composite(parent, SWT.NONE);
        panel.setLayout(new GridLayout(2, false));

        // Status indicator
        Label statusLabel = new Label(panel, SWT.NONE);
        statusLabel.setText("Status:");
        Label statusValue = new Label(panel, SWT.NONE);
        statusValue.setText(isRunning() ? "Running on port " + port : "Stopped");

        // Start/Stop button
        new Label(panel, SWT.NONE);  // Spacer
        Button toggleButton = new Button(panel, SWT.PUSH);
        toggleButton.setText(isRunning() ? "Stop Server" : "Start Server");
        toggleButton.addListener(SWT.Selection, e -> {
            if (isRunning()) {
                stopServer();
            } else {
                startServer();
            }
            statusValue.setText(isRunning() ? "Running on port " + port : "Stopped");
            toggleButton.setText(isRunning() ? "Stop Server" : "Start Server");
        });

        // Auto-generated fields for port, autoStart, bindAddress
        CfgUI autoCfgUI = CfgEditUtils.createCfgUI(panel, this);

        return new CfgUI(panel, autoCfgUI);
    }
}
```

### Subapp Lifecycle Summary

| Method | When Called | What to Do |
|--------|-------------|------------|
| Constructor | During discovery | Store `App` reference, create singleton frames |
| `initSubapp()` | After all subapps discovered | `loadCfg()`, register handlers, start services |
| `stopSubapp()` | On shutdown or disable | Stop services, `saveCfg()`, close frames |
| `getOrCreateFrame()` | On startup for pinned frames | Parse suffix, create/find frame, return it |
| `onFrameClosed()` | When a frame closes | Remove from tracking map |

---

## 6. Creating Frames

Frames are the content areas that appear as tabs in panels.

### Singleton Frame

A singleton frame exists once for the subapp's lifetime. When closed, it hides to staging (not disposed).

```java
package com.sodol.your_project.subapps.myserver;

import com.sodol.japp.core.*;
import com.sodol.japp.core.cfg.*;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

public class MyServerMonitorFrame extends SingletonFrame implements DS_Cfg {

    private final MyServerSubapp subapp;
    private Label statusLabel;
    private Text logText;

    // Persisted state
    @DS_ORM protected int logBufferSize = 1000;

    public MyServerMonitorFrame(MyServerSubapp subapp) {
        super(subapp);
        this.subapp = subapp;
    }

    @Override
    public String getTitle() {
        return "Server Monitor";
    }

    @Override
    public PanelName getDefaultPanel() {
        return PanelName.LEFT_LOWER;
    }

    @Override
    public void createContent() {
        setLayout(new GridLayout(1, false));

        // Status row
        Composite statusRow = new Composite(this, SWT.NONE);
        statusRow.setLayout(new GridLayout(2, false));
        statusRow.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        new Label(statusRow, SWT.NONE).setText("Status:");
        statusLabel = new Label(statusRow, SWT.NONE);
        updateStatus();

        // Log area
        logText = new Text(this, SWT.MULTI | SWT.V_SCROLL | SWT.READ_ONLY | SWT.BORDER);
        logText.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
    }

    public void updateStatus() {
        if (statusLabel != null && !statusLabel.isDisposed()) {
            statusLabel.setText(subapp.isRunning() ? "Running" : "Stopped");
        }
    }

    public void appendLog(String message) {
        if (logText != null && !logText.isDisposed()) {
            logText.append(message + "\n");
        }
    }

    @Override
    public void handleCloseRequest() {
        // Singleton: hide to staging, don't dispose
        getApp().hide(this);
    }
}
```

### Multi-Instance Frame

A multi-instance frame exists per file/document. When closed, it disposes.

```java
package com.sodol.your_project.subapps.myviewer;

import com.sodol.japp.core.*;
import com.sodol.japp.core.cfg.*;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.*;

import java.nio.file.Files;
import java.nio.file.Path;

public class MyViewerFrame extends ContentFrame implements DS_SingleRowCfg {

    private final MyViewerSubapp subapp;
    private StyledText textWidget;

    // Persisted state (for pinned frame restoration)
    @DS_ORM private Path filePath;
    @DS_ORM private int scrollPosition = 0;

    public MyViewerFrame(MyViewerSubapp subapp, Path filePath) {
        super(subapp);
        this.subapp = subapp;
        this.filePath = filePath;
    }

    public Path getFilePath() {
        return filePath;
    }

    @Override
    public String getTitle() {
        return filePath.getFileName().toString();
    }

    @Override
    public PanelName getDefaultPanel() {
        return PanelName.CENTER_LEFT;
    }

    @Override
    public void createContent() {
        setLayout(new FillLayout());

        textWidget = new StyledText(this, SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL);
        textWidget.setEditable(false);
        textWidget.setWordWrap(subapp.isWordWrap());

        // Load file content
        loadFile();
    }

    private void loadFile() {
        try {
            String content = Files.readString(filePath);
            textWidget.setText(content);
            textWidget.setTopIndex(scrollPosition);
        } catch (Exception e) {
            textWidget.setText("Error loading file: " + e.getMessage());
        }
    }

    @Override
    public void handleCloseRequest() {
        // Multi-instance: dispose the frame
        dispose();
    }

    // Capture scroll position before persistence
    @Override
    public ObjectNode getPersistenceSuffix() {
        if (textWidget != null && !textWidget.isDisposed()) {
            scrollPosition = textWidget.getTopIndex();
        }
        return super.getPersistenceSuffix();
    }

    // Restore scroll position after loading
    @Override
    public void loadPersistenceSuffix(ObjectNode suffix) {
        super.loadPersistenceSuffix(suffix);
        if (textWidget != null && !textWidget.isDisposed()) {
            textWidget.setTopIndex(scrollPosition);
        }
    }

    // React to visibility/focus changes
    @Override
    public void onFrameStateChanged(FrameState oldState, FrameState newState) {
        boolean becameVisible = (newState == FrameState.ROUTED_FOREGROUND || newState == FrameState.ACTIVE_FOCUS)
                && (oldState == FrameState.STAGING || oldState == FrameState.ROUTED_BACKGROUND);

        if (becameVisible) {
            // Refresh content when becoming visible
            loadFile();
        }

        if (newState == FrameState.ACTIVE_FOCUS) {
            // Take ownership of menus when focused
            // getApp().getMenu().setSaveHandler(this::save);
        }

        if (oldState == FrameState.ACTIVE_FOCUS) {
            // Release menus when losing focus
            // getApp().getMenu().setSaveHandler(null);
        }
    }
}
```

### Frame Lifecycle (5 States)

```
STAGING ──route()──> ROUTED_BACKGROUND
    ^                      │ ▲
    │                tab   │ │ another tab
  hide()             selected │ selected
    │                      ▼ │
    │                ROUTED_FOREGROUND  ← visible, working
    │                      │ ▲
    │                click/│ │ another frame
    │               activate │ activated
    │                      ▼ │
    └──────────────── ACTIVE_FOCUS  ← owns keyboard/menu
                           │
                        close()
                           │
                           ▼
                       DISPOSED  ← terminal
```

| State | Description |
|-------|-------------|
| `STAGING` | Hidden. Frame exists but not in any visible panel. |
| `ROUTED_BACKGROUND` | In a panel, but another tab is selected. Tab header visible. |
| `ROUTED_FOREGROUND` | Tab selected, content visible. Multiple frames can be here (one per panel). |
| `ACTIVE_FOCUS` | Has app-wide focus. Only ONE frame at a time. Owns keyboard and menus. |
| `DISPOSED` | Destroyed. Terminal state. |

### Responding to State Changes

```java
@Override
public void onFrameStateChanged(FrameState oldState, FrameState newState) {
    // Became visible (either foreground or active)
    boolean becameVisible = (newState == FrameState.ROUTED_FOREGROUND || newState == FrameState.ACTIVE_FOCUS)
            && (oldState == FrameState.STAGING || oldState == FrameState.ROUTED_BACKGROUND);

    // Became hidden (either staging or background)
    boolean becameHidden = (newState == FrameState.STAGING || newState == FrameState.ROUTED_BACKGROUND)
            && (oldState == FrameState.ROUTED_FOREGROUND || oldState == FrameState.ACTIVE_FOCUS);

    if (becameVisible) {
        startFileWatcher();  // Start watching when visible
    }
    if (becameHidden) {
        stopFileWatcher();   // Stop when hidden
    }
    if (newState == FrameState.ACTIVE_FOCUS) {
        getApp().getMenu().setSaveHandler(this::save);  // Take Save menu
    }
    if (oldState == FrameState.ACTIVE_FOCUS) {
        getApp().getMenu().setSaveHandler(null);        // Release Save menu
    }
}
```

---

## 7. Persistence

japp uses a JSON-based ORM. Annotate fields with `@DS_ORM`, call `loadCfg()`/`saveCfg()`.

### Basic Field Persistence

```java
public class MySubapp implements Subapp, DS_SingleRowCfg {

    @DS_ORM protected int port = 8080;           // Spinner in Options UI
    @DS_ORM protected boolean autoStart = false; // Checkbox
    @DS_ORM protected String serverUrl = "";     // Text field
    @DS_ORM protected Path logPath;              // Text field + browse button

    @Override
    public void initSubapp() {
        loadCfg();  // Load from data_runtime/com.sodol...MySubapp.json
    }

    @Override
    public void stopSubapp() {
        saveCfg();  // Save to data_runtime/com.sodol...MySubapp.json
    }
}
```

Stored in `data_runtime/{fully.qualified.ClassName}.json`:

```json
{
  "port": 8080,
  "autoStart": false,
  "serverUrl": "localhost",
  "logPath": "C:/logs/myapp.log"
}
```

### Supported Types

| Type | JSON Representation |
|------|---------------------|
| `int`, `long`, `double` | Number |
| `boolean` | Boolean |
| `String` | String |
| `Path` | String (path) |
| `Enum` | String (enum name) |
| Nested `DS_Cfg` | Object |
| `Map<String, DS_Cfg>` | Object (keys are map keys) |

### Nested Objects

```java
public class MySubapp implements Subapp, DS_SingleRowCfg {

    @DS_ORM protected ServerSettingsCfg serverSettings = new ServerSettingsCfg();

}

public class ServerSettingsCfg implements DS_Cfg {

    @DS_ORM protected int port = 8080;
    @DS_ORM protected boolean ssl = false;
    @DS_ORM protected String hostname = "localhost";

}
```

JSON:

```json
{
  "serverSettings": {
    "port": 8080,
    "ssl": false,
    "hostname": "localhost"
  }
}
```

### Collections (Maps)

For maps where values are `DS_Cfg` objects:

```java
@DS_ORM(elementClass = ConnectionRowCfg.class)
protected Map<String, ConnectionRowCfg> connections = new LinkedHashMap<>();
```

```java
public class ConnectionRowCfg implements DS_Cfg {
    @DS_ORM protected String host;
    @DS_ORM protected int port;
}
```

JSON:

```json
{
  "connections": {
    "main": { "host": "localhost", "port": 8080 },
    "backup": { "host": "192.168.1.100", "port": 8081 }
  }
}
```

### Frame Persistence (Suffix Pattern)

Frames persist via a "suffix" - a JSON snippet stored in the pinned frames registry.

**In your frame:**

```java
public class MyViewerFrame extends ContentFrame implements DS_SingleRowCfg {

    @DS_ORM private Path filePath;
    @DS_ORM private int scrollPosition = 0;

    // Capture widget state before persistence
    @Override
    public ObjectNode getPersistenceSuffix() {
        if (textWidget != null && !textWidget.isDisposed()) {
            scrollPosition = textWidget.getTopIndex();
        }
        return super.getPersistenceSuffix();  // Serializes @DS_ORM fields
    }

    // Restore widget state after loading
    @Override
    public void loadPersistenceSuffix(ObjectNode suffix) {
        super.loadPersistenceSuffix(suffix);  // Populates @DS_ORM fields
        if (textWidget != null && !textWidget.isDisposed()) {
            textWidget.setTopIndex(scrollPosition);
        }
    }
}
```

**In your subapp:**

```java
@Override
public ContentFrame getOrCreateFrame(String className, ObjectNode suffix) {
    if (!className.equals(MyViewerFrame.class.getName())) {
        return null;
    }

    Path path = DS_OrmHelper.extractPath(suffix, "filePath");
    if (path == null || !Files.exists(path)) {
        return null;
    }

    openFile(path);
    MyViewerFrame frame = openFrames.get(path);
    if (frame != null) {
        frame.loadPersistenceSuffix(suffix);
    }
    return frame;
}
```

### Controlling UI Generation

**Custom label:**

```java
@DS_ORM
@DS_Label("Maximum Connections")
protected int maxConnections = 10;
```

**Hide from Options UI:**

```java
@DS_ORM
@DS_No_UI_Gen
protected long lastSyncTimestamp;  // Persisted but not shown in UI
```

### Schema Evolution

- **Missing fields in JSON:** POJO defaults are preserved
- **Extra fields in JSON:** Ignored (forward compatibility)
- **Renamed fields:** Old data is lost (no migration system)

---

## 8. Options Dialog UI

### Auto-Generated UI

If your subapp implements `DS_SingleRowCfg`, it automatically gets an Options tab. The generator creates appropriate widgets for each `@DS_ORM` field:

| Type | Widget |
|------|--------|
| `boolean` | Checkbox |
| `int`, `long` | Spinner |
| `String` | Text field |
| `Path` | Text field + browse button |
| `Enum` | Dropdown combo |
| Nested `DS_Cfg` | Group box with nested editors |

### Custom Options UI

Override `createOptionsDlgCfgUI()` to add custom controls:

```java
@Override
public CfgUI createOptionsDlgCfgUI(Composite parent) {
    Composite panel = new Composite(parent, SWT.NONE);
    panel.setLayout(new GridLayout(2, false));

    // Custom controls (status, buttons, etc.)
    Label statusLabel = new Label(panel, SWT.NONE);
    statusLabel.setText(isRunning() ? "Running" : "Stopped");

    Button toggleButton = new Button(panel, SWT.PUSH);
    toggleButton.setText(isRunning() ? "Stop" : "Start");
    toggleButton.addListener(SWT.Selection, e -> {
        if (isRunning()) stopServer(); else startServer();
        // Update UI...
    });

    // Auto-generated fields below custom UI
    CfgUI autoCfgUI = CfgEditUtils.createCfgUI(panel, this);

    return new CfgUI(panel, autoCfgUI);
}
```

### Reacting to Apply

Override `onOptionsDlgApply()` to react when the user clicks OK/Apply:

```java
@Override
public void onOptionsDlgApply(CfgUI cfgUI) {
    // Settings have been updated, restart service if needed
    if (isRunning()) {
        stopServer();
        startServer();
    }
}
```

---

## 9. Common Tasks Checklist

### Build

```
compile
```

### Run Application

```
run(app="my_app")                      # Normal run
run(app="my_app", debug=true)          # With debugger
run(app="my_app", args="--console")    # Show stdout/stderr
```

### Debug

```
run(app="my_app", debug=true, suspend=true)  # Start suspended
debug_connect                                  # Connect debugger
debug_break(location="MyClass:42")            # Set breakpoint
debug_continue                                 # Resume to breakpoint
debug_locals                                   # View variables
debug_step_over                               # Step
debug_disconnect                              # Disconnect
```

### Check Logs

```
tail_file(path="logs/MyApp/MyApp_running_12345.log")
```

### Git Workflow

```
git(command="git status")
git(command="git add .")
git(command="git commit -m 'My changes'")
git(command="git push")
```

### Create New Subapp

1. Create package: `src/main/java/com/sodol/{project}/subapps/{subappname}/`
2. Create subapp class: `{SubappName}Subapp.java` implementing `Subapp, DS_SingleRowCfg`
3. Create frame class(es) as needed
4. Compile and run - subapp is discovered automatically

### Create New App

1. Create class in `apps/` extending `BaseApp`
2. Add `main()` method: `new MyApp().run(args);`
3. (Optional) Register in `data/apps.json`
4. Compile and run

---

## 10. Key Classes Reference

| Class | Purpose |
|-------|---------|
| `com.sodol.japp.core.BaseApp` | Main application class to extend |
| `com.sodol.japp.core.App` | Interface exposing BaseApp services |
| `com.sodol.japp.core.Subapp` | Interface all subapps implement |
| `com.sodol.japp.core.ContentFrame` | Base class for all frames |
| `com.sodol.japp.core.SingletonFrame` | Base class for singleton frames |
| `com.sodol.japp.core.FrameState` | Frame lifecycle enum (5 states) |
| `com.sodol.japp.core.PanelName` | Panel identifiers enum |
| `com.sodol.japp.core.cfg.DS_Cfg` | Base persistence interface |
| `com.sodol.japp.core.cfg.DS_SingleRowCfg` | Single-object persistence |
| `com.sodol.japp.core.cfg.DS_ORM` | Field annotation for persistence |
| `com.sodol.japp.core.cfg.DS_OrmHelper` | Helper for extracting values from ObjectNode |
| `com.sodol.japp.core.cfg.DS_Label` | Custom label annotation |
| `com.sodol.japp.core.cfg.DS_No_UI_Gen` | Hide from Options UI annotation |
| `com.sodol.japp.ui.options.CfgEditUtils` | Auto-generates Options UI |
| `com.sodol.japp.ui.options.CfgUI` | Options UI wrapper |

---

## 11. Logging

### Logger Declaration (Required Pattern)

```java
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;

public class MyClass {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
}
```

### Log Levels

- **TRACE** - IO operations (file reads, HTTP requests)
- **DEBUG** - Logic (decisions, state changes)
- **INFO** - Normal operations
- **WARN** - Potential problems
- **ERROR** - Actual problems

### Log File Location

```
logs/{ClassName}/{ClassName}_running_{PID}.log
logs/{ClassName}/{ClassName}_old_{PID}.log
```

### Startup Logging

Every app logs at startup:

```
[INFO] PID: 12345
[INFO] Startup complete
```

### Verifying Startup

After starting an app, Claude must:
1. Capture PID from run output
2. Check logs for PID
3. Check for "Startup complete" marker
4. Check for errors
5. Confirm no errors found
