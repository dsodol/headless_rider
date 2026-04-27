# Custom Java Launchers

Builds javaw-style executables with custom name, icon, and AppUserModelID for taskbar pinning.

## Project Structure

```
<project-root>/
├── launcher_build/           <- this
│   ├── template/
│   │   ├── main.c
│   │   └── app.rc
│   ├── build.ps1
│   └── build.cmd
├── data_runtime/
│   └── launcher_build_out/   <- intermediate files
├── data/
│   ├── apps.json
│   └── icons/
├── DSBaseApp.exe             <- output
├── DSBaseApp.ini             <- output (args for pinned exe)
└── ...
```

## Usage

```
cd launcher_build
build.cmd
```

Script auto-detects Visual Studio using vswhere.

## apps.json Format

```json
{
  "key": {
    "mainClass": "com.example.MyApp",
    "title": "My App",
    "icon": "data/icons/myapp.ico",
    "cli": true,
    "args": "--set-icon"
  }
}
```

- `mainClass` - exe name taken from class name, also used as AppUserModelID
- `title` - short name for dialogs/file properties (default: exe name)
- `icon` - path relative to project root (optional)
- `cli` - `true` for console app (default: GUI, no console window)
- `args` - extra arguments appended to command line (optional)

Note: JSON doesn't support comments. Use `"_comment": "..."` fields if needed.

## Output

For each app:
- `<n>.exe` - the launcher executable
- `<n>.ini` - configuration file with JDK path and args

### INI File Format

The INI file uses a simple key=value format:

```ini
jdk=C:\Program Files\Java\jdk-25
args=--enable-native-access=ALL-UNNAMED -cp "..." com.example.Main --wd "..."
```

**Keys:**
- `jdk` - Path to JDK installation (auto-populated from PATH during build)
- `args` - Command line arguments for the Java application

**Relative JDK paths:** You can use relative paths starting with `.\` which resolve relative to the exe location:
```ini
jdk=.\jdk-25
args=...
```

**Backward compatibility:** If the first line doesn't contain `=`, the entire file is treated as args (old format).

**Args merging:** ini args + command line args are merged. Command line is appended after ini.

**Taskbar pinning:** Pin the exe directly. It reads configuration from the .ini file.

## --console Flag

GUI apps (without `cli: true`) can be run with `--console` to show stdout/stderr:

```
DSBaseApp.exe --console
```

This allocates a console window at runtime (or attaches to parent console if run from cmd).

## --no-ini Flag

Skip loading the ini file entirely:

```
DSBaseApp.exe --no-ini -cp "..." com.example.Main
```

Useful when external tools (like IDE debuggers) provide the full command line.

## How It Works

### JDK Search Order

The launcher finds jli.dll in this order:

1. **INI file** - Uses the `jdk=` path if specified
2. **PATH** - Searches for `java.exe` in PATH and uses its parent JDK

Note: JAVA_HOME is **not** checked.

### Build-Time JDK Detection

When running `build.ps1`, the script:
1. Finds `java.exe` in PATH
2. Validates that `jli.dll` exists in the JDK's bin directory
3. Writes the JDK path to each INI file

If `java.exe` is not in PATH, the INI files will have an empty `jdk=` line and you'll need to edit them manually.

### Error Handling

If the launcher fails to find or load jli.dll:
1. Creates `_jli_error.txt` next to the exe with detailed diagnostic information
2. Shows a MessageBox with a summary and the error file path

The error file contains:
- Search log (all locations tried)
- Detailed error messages
- Instructions for fixing the issue

**System properties set by launcher:**
- `launcher.exe` - full path to the exe
- `launcher.cmdline` - full merged command line
