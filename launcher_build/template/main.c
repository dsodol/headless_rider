/*
 * Custom Java Launcher
 * Name: {{EXE_NAME}}
 * AppUserModelID: {{APP_ID}}
 */

#include <windows.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <shlobj.h>

{{SUBSYSTEM_DEFINE}}

typedef int (WINAPI *JLI_Launch_t)(
    int argc, char **argv,
    int jargc, const char **jargv,
    int appclassc, const char **appclassv,
    const char *fullversion,
    const char *dotversion,
    const char *pname,
    const char *lname,
    unsigned char javaargs,
    unsigned char cpwildcard,
    unsigned char javaw,
    int ergo
);

/* INI configuration */
typedef struct {
    char jdkPath[MAX_PATH];
    char args[8192];
} IniConfig;

static void SetAppId(void) {
    SetCurrentProcessExplicitAppUserModelID(L"{{APP_ID}}");
}

/* Get directory containing the exe */
static void GetExeDirectory(char *outDir, size_t maxLen) {
    char *lastSlash;
    GetModuleFileNameA(NULL, outDir, (DWORD)maxLen);
    lastSlash = strrchr(outDir, '\\');
    if (lastSlash) *lastSlash = '\0';
}

/* Resolve relative path (starting with .\) relative to exe directory */
static void ResolveRelativePath(char *path) {
    char exeDir[MAX_PATH];
    char resolved[MAX_PATH];

    if (path[0] == '.' && (path[1] == '\\' || path[1] == '/')) {
        GetExeDirectory(exeDir, MAX_PATH);
        /* Combine: exeDir + relative path (skip the leading '.') */
        snprintf(resolved, MAX_PATH, "%s%s", exeDir, path + 1);
        strcpy(path, resolved);
    }
}

/* Trim whitespace from end of string */
static void TrimEnd(char *str) {
    char *end = str + strlen(str) - 1;
    while (end >= str && (*end == ' ' || *end == '\t' || *end == '\r' || *end == '\n')) {
        *end = '\0';
        end--;
    }
}

/* Verbose mode flag */
static int verbose = 0;

/* Debug log buffer */
static char debugLog[16384];
static int debugLogPos = 0;

static void DebugLog(const char *fmt, ...) {
    va_list args;
    va_start(args, fmt);
    debugLogPos += vsnprintf(debugLog + debugLogPos,
                             sizeof(debugLog) - debugLogPos,
                             fmt, args);
    va_end(args);
}

/* Verbose log path (shared between WriteVerboseLog and RedirectOutputToLog) */
static char verboseLogPath[MAX_PATH];

/* Write debug log to file next to exe */
static void WriteVerboseLog(void) {
    char exeDir[MAX_PATH];
    FILE *f;

    GetExeDirectory(exeDir, MAX_PATH);
    snprintf(verboseLogPath, MAX_PATH, "%s\\{{EXE_NAME}}_launcher.log", exeDir);

    f = fopen(verboseLogPath, "w");
    if (f) {
        fprintf(f, "%s", debugLog);
        fclose(f);
    }
}

/* Redirect stdout/stderr to the verbose log file (append).
 * Call after WriteVerboseLog so JVM output goes into the same file. */
static void RedirectOutputToLog(void) {
    SECURITY_ATTRIBUTES sa = { sizeof(SECURITY_ATTRIBUTES), NULL, TRUE };
    HANDLE hFile = CreateFileA(verboseLogPath,
        GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa,
        OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
    if (hFile == INVALID_HANDLE_VALUE) return;

    /* Seek to end (append) */
    SetFilePointer(hFile, 0, NULL, FILE_END);

    SetStdHandle(STD_OUTPUT_HANDLE, hFile);
    SetStdHandle(STD_ERROR_HANDLE, hFile);
}

/* Check for --verbose flag and remove it from argv */
static int CheckAndRemoveVerboseFlag(int *argc, char **argv) {
    int i, j;
    int found = 0;

    for (i = 1; i < *argc; i++) {
        if (strcmp(argv[i], "--verbose") == 0) {
            found = 1;
            for (j = i; j < *argc - 1; j++) {
                argv[j] = argv[j + 1];
            }
            (*argc)--;
            argv[*argc] = NULL;
            i--;
        }
    }
    return found;
}

/* Read INI config file (new key=value format with backward compat) */
static int ReadIniConfig(IniConfig *config) {
    char iniPath[MAX_PATH];
    char *lastDot;
    FILE *f;
    char line[8192];
    int foundAnyKey = 0;

    config->jdkPath[0] = '\0';
    config->args[0] = '\0';

    /* Build ini path: same dir as exe, same name but .ini */
    GetModuleFileNameA(NULL, iniPath, MAX_PATH);
    lastDot = strrchr(iniPath, '.');
    if (lastDot) {
        strcpy(lastDot, ".ini");
    } else {
        strcat(iniPath, ".ini");
    }

    DebugLog("INI file: %s\n", iniPath);

    f = fopen(iniPath, "r");
    if (!f) {
        DebugLog("  NOT FOUND\n\n");
        return 0;
    }
    DebugLog("  Found, reading...\n");

    while (fgets(line, sizeof(line), f)) {
        char *eq;

        /* Trim newline */
        TrimEnd(line);

        /* Skip empty lines and comments */
        if (line[0] == '\0' || line[0] == '#' || line[0] == ';') continue;

        /* Check for key=value format */
        eq = strchr(line, '=');
        if (eq) {
            *eq = '\0';
            char *key = line;
            char *value = eq + 1;

            /* Trim key */
            TrimEnd(key);

            if (_stricmp(key, "jdk") == 0) {
                strncpy(config->jdkPath, value, MAX_PATH - 1);
                config->jdkPath[MAX_PATH - 1] = '\0';
                ResolveRelativePath(config->jdkPath);
                foundAnyKey = 1;
            } else if (_stricmp(key, "args") == 0) {
                strncpy(config->args, value, sizeof(config->args) - 1);
                config->args[sizeof(config->args) - 1] = '\0';
                foundAnyKey = 1;
            }
        } else if (!foundAnyKey) {
            /* Backward compatibility: no '=' means old format (entire line is args) */
            strncpy(config->args, line, sizeof(config->args) - 1);
            config->args[sizeof(config->args) - 1] = '\0';
            fclose(f);
            return 1;
        }
    }

    fclose(f);
    DebugLog("  jdk  = %s\n", config->jdkPath[0] ? config->jdkPath : "(empty)");
    DebugLog("  args = %s\n\n", config->args[0] ? config->args : "(empty)");
    return 1;
}

/* Parse args from string into argv array */
static int ParseArgsString(char *line, char **argv, int maxArgs) {
    int argc = 0;
    char *p = line;

    while (*p && argc < maxArgs - 1) {
        /* Skip whitespace */
        while (*p == ' ' || *p == '\t') p++;
        if (!*p) break;

        /* Start of arg */
        if (*p == '"') {
            p++;
            argv[argc++] = p;
            while (*p && *p != '"') p++;
        } else {
            argv[argc++] = p;
            while (*p && *p != ' ' && *p != '\t') p++;
        }

        if (*p) {
            *p = '\0';
            p++;
        }
    }
    argv[argc] = NULL;
    return argc;
}

/* Build argv from INI config */
static char** BuildArgvFromIni(IniConfig *config, int *outArgc) {
    static char exePath[MAX_PATH];
    static char* argv[256];

    *outArgc = 0;

    if (config->args[0] == '\0') return NULL;

    /* argv[0] is exe path */
    GetModuleFileNameA(NULL, exePath, MAX_PATH);
    argv[0] = exePath;

    *outArgc = 1 + ParseArgsString(config->args, argv + 1, 254);
    return argv;
}

/* Merge ini args with command line args. Command line appended after ini. */
static char** MergeArgs(char **iniArgv, int iniArgc, char **cmdArgv, int cmdArgc, int *outArgc) {
    static char* merged[512];
    int i, j = 0;

    /* Copy ini args (including argv[0]) */
    for (i = 0; i < iniArgc && j < 510; i++) {
        merged[j++] = iniArgv[i];
    }

    /* Append command line args (skip argv[0]) */
    for (i = 1; i < cmdArgc && j < 510; i++) {
        merged[j++] = cmdArgv[i];
    }

    merged[j] = NULL;
    *outArgc = j;
    return merged;
}

/* Build launcher info properties and prepend to argv */
static char** PrependLauncherInfo(char **argv, int *argc) {
    static char exeProp[MAX_PATH + 32];
    static char cmdlineProp[8192];
    static char* newArgv[512];
    char exePath[MAX_PATH];
    int i, j = 0;

    /* Get exe path */
    GetModuleFileNameA(NULL, exePath, MAX_PATH);
    snprintf(exeProp, sizeof(exeProp), "-Dlauncher.exe=%s", exePath);

    /* Build command line from argv */
    cmdlineProp[0] = '\0';
    strcat(cmdlineProp, "-Dlauncher.cmdline=");
    for (i = 0; i < *argc; i++) {
        if (i > 0) strcat(cmdlineProp, " ");
        /* Quote if contains space */
        if (strchr(argv[i], ' ')) {
            strcat(cmdlineProp, "\"");
            strcat(cmdlineProp, argv[i]);
            strcat(cmdlineProp, "\"");
        } else {
            strcat(cmdlineProp, argv[i]);
        }
    }

    /* Build new argv: exe, props, then original args (skip argv[0]) */
    newArgv[j++] = argv[0];
    newArgv[j++] = exeProp;
    newArgv[j++] = cmdlineProp;
    for (i = 1; i < *argc && j < 510; i++) {
        newArgv[j++] = argv[i];
    }
    newArgv[j] = NULL;
    *argc = j;

    return newArgv;
}

/* Check for --console flag and remove it from argv */
static int CheckAndRemoveConsoleFlag(int *argc, char **argv) {
    int i, j;
    int found = 0;

    for (i = 1; i < *argc; i++) {
        if (strcmp(argv[i], "--console") == 0) {
            found = 1;
            /* Shift remaining args down */
            for (j = i; j < *argc - 1; j++) {
                argv[j] = argv[j + 1];
            }
            (*argc)--;
            argv[*argc] = NULL;
            i--; /* Check same position again */
        }
    }
    return found;
}

/* Check for --no-ini flag and remove it from argv */
static int CheckAndRemoveNoIniFlag(int *argc, char **argv) {
    int i, j;
    int found = 0;

    for (i = 1; i < *argc; i++) {
        if (strcmp(argv[i], "--no-ini") == 0) {
            found = 1;
            /* Shift remaining args down */
            for (j = i; j < *argc - 1; j++) {
                argv[j] = argv[j + 1];
            }
            (*argc)--;
            argv[*argc] = NULL;
            i--; /* Check same position again */
        }
    }
    return found;
}

/* Allocate console and redirect stdout/stderr */
static void EnableConsole(void) {
    /* Try to attach to parent console first (e.g., cmd.exe) */
    if (!AttachConsole(ATTACH_PARENT_PROCESS)) {
        /* No parent console, create new one */
        AllocConsole();
    }

    /* Redirect stdout */
    freopen("CONOUT$", "w", stdout);
    setvbuf(stdout, NULL, _IONBF, 0);

    /* Redirect stderr */
    freopen("CONOUT$", "w", stderr);
    setvbuf(stderr, NULL, _IONBF, 0);

    /* Redirect stdin */
    freopen("CONIN$", "r", stdin);
}

/* Write detailed error to file and show message box */
static void ShowJliError(void) {
    char errorFile[MAX_PATH];
    char exeDir[MAX_PATH];
    char message[2048];
    FILE *f;

    /* Write to file next to exe */
    GetExeDirectory(exeDir, MAX_PATH);
    snprintf(errorFile, MAX_PATH, "%s\\_jli_error.txt", exeDir);

    f = fopen(errorFile, "w");
    if (f) {
        fprintf(f, "{{APP_TITLE}} - Failed to load Java Runtime\n");
        fprintf(f, "================================================\n\n");
        fprintf(f, "Search log:\n");
        fprintf(f, "------------------------------------------------\n");
        fprintf(f, "%s\n", debugLog);
        fprintf(f, "------------------------------------------------\n\n");
        fprintf(f, "To fix this problem:\n\n");
        fprintf(f, "Option 1: Edit the .ini file next to this exe\n");
        fprintf(f, "          Set jdk= to your JDK installation path\n");
        fprintf(f, "          Example: jdk=C:\\Program Files\\Java\\jdk-25\n\n");
        fprintf(f, "Option 2: Add the JDK bin directory to your PATH\n");
        fprintf(f, "          The launcher will find java.exe and use its jli.dll\n");
        fclose(f);
    }

    snprintf(message, sizeof(message),
        "Failed to load Java Runtime (jli.dll)\n\n"
        "The launcher searched:\n"
        "  1. JDK path from .ini file\n"
        "  2. java.exe in system PATH\n\n"
        "Neither location had a valid JDK.\n\n"
        "Details written to:\n%s\n\n"
        "To fix: Edit the .ini file and set jdk= to your JDK path,\n"
        "or add java.exe to your PATH.", errorFile);

    MessageBoxA(NULL, message, "{{APP_TITLE}}", MB_OK | MB_ICONERROR);
}

/* Load jli.dll - search order: INI jdk path, then PATH */
static HMODULE LoadJLI(const char *iniJdkPath) {
    char path[MAX_PATH];
    char jliPath[MAX_PATH];
    HMODULE jli = NULL;
    char *pathEnv;
    char *pathCopy;
    char *dir;
    DWORD attrs;

    DebugLog("LoadJLI: Starting search for jli.dll\n\n");

    /* Try 1: INI-specified JDK path */
    if (iniJdkPath && iniJdkPath[0]) {
        DebugLog("Step 1: Checking INI jdk path\n");
        DebugLog("  jdk = %s\n", iniJdkPath);

        snprintf(jliPath, MAX_PATH, "%s\\bin\\jli.dll", iniJdkPath);
        DebugLog("  Looking for: %s\n", jliPath);

        attrs = GetFileAttributesA(jliPath);
        if (attrs != INVALID_FILE_ATTRIBUTES) {
            DebugLog("  File exists, loading...\n");
            jli = LoadLibraryA(jliPath);
            if (jli) {
                DebugLog("  SUCCESS: Loaded from INI jdk path\n");
                return jli;
            }
            DebugLog("  FAILED: LoadLibrary error %lu\n", GetLastError());
        } else {
            DebugLog("  File does not exist\n");
        }
        DebugLog("\n");
    } else {
        DebugLog("Step 1: INI jdk path\n");
        DebugLog("  (not specified in .ini file)\n\n");
    }

    /* Try 2: Search PATH for java.exe */
    DebugLog("Step 2: Searching PATH for java.exe\n");

    pathEnv = getenv("PATH");
    if (!pathEnv) {
        DebugLog("  PATH environment variable not set\n");
        return NULL;
    }

    pathCopy = _strdup(pathEnv);
    if (!pathCopy) {
        DebugLog("  Failed to allocate memory for PATH copy\n");
        return NULL;
    }

    dir = strtok(pathCopy, ";");
    while (dir) {
        snprintf(path, MAX_PATH, "%s\\java.exe", dir);
        attrs = GetFileAttributesA(path);

        if (attrs != INVALID_FILE_ATTRIBUTES) {
            DebugLog("  Found java.exe at: %s\n", dir);

            /* Try jli.dll in same dir */
            snprintf(jliPath, MAX_PATH, "%s\\jli.dll", dir);
            DebugLog("  Looking for: %s\n", jliPath);

            attrs = GetFileAttributesA(jliPath);
            if (attrs != INVALID_FILE_ATTRIBUTES) {
                DebugLog("  File exists, loading...\n");
                jli = LoadLibraryA(jliPath);
                if (jli) {
                    free(pathCopy);
                    DebugLog("  SUCCESS: Loaded from PATH\n");
                    return jli;
                }
                DebugLog("  FAILED: LoadLibrary error %lu\n", GetLastError());
            } else {
                DebugLog("  jli.dll not found in this directory\n");
            }
        }

        dir = strtok(NULL, ";");
    }

    free(pathCopy);
    DebugLog("\nFAILED: jli.dll not found in any searched location\n");
    return NULL;
}

#ifdef JAVAW
int WINAPI WinMain(HINSTANCE inst, HINSTANCE prev, LPSTR cmdline, int show) {
    int argc = __argc;
    char **argv = __argv;
    unsigned char isJavaw = 1;
#else
int main(int argc, char **argv) {
    unsigned char isJavaw = 0;
#endif

    HMODULE jli;
    JLI_Launch_t JLI_Launch;
    IniConfig iniConfig;
    int iniArgc;
    char **iniArgv;
    int cmdArgc = argc;
    char **cmdArgv = argv;
    int wantConsole = 0;
    int skipIni = 0;

    SetAppId();

    /* Check for --no-ini and --verbose flags first (on original command line) */
    skipIni = CheckAndRemoveNoIniFlag(&argc, argv);
    verbose = CheckAndRemoveVerboseFlag(&argc, argv);
    cmdArgc = argc;
    cmdArgv = argv;

    DebugLog("{{APP_TITLE}} launcher\n");
    DebugLog("========================================\n\n");

    /* Initialize config */
    iniConfig.jdkPath[0] = '\0';
    iniConfig.args[0] = '\0';

    /* Read INI config */
    if (!skipIni) {
        ReadIniConfig(&iniConfig);

        /* Build argv from INI args */
        iniArgv = BuildArgvFromIni(&iniConfig, &iniArgc);
        if (iniArgv && iniArgc > 0) {
            argv = MergeArgs(iniArgv, iniArgc, cmdArgv, cmdArgc, &argc);
        }
    }

    /* Add launcher info as system properties */
    argv = PrependLauncherInfo(argv, &argc);

    /* Check for --console flag */
    wantConsole = CheckAndRemoveConsoleFlag(&argc, argv);

#ifdef JAVAW
    /* For GUI app, --console flag enables console output */
    if (wantConsole) {
        EnableConsole();
        isJavaw = 0; /* Tell JVM to behave like java.exe */
    }
#endif

    /* Log final argv */
    {
        int i;
        DebugLog("Final argv (%d args):\n", argc);
        for (i = 0; i < argc; i++) {
            DebugLog("  [%d] %s\n", i, argv[i]);
        }
        DebugLog("\n");
    }

    /* Load JLI - pass JDK path from INI (may be empty) */
    jli = LoadJLI(iniConfig.jdkPath);
    if (!jli) {
        ShowJliError();
        if (verbose) WriteVerboseLog();
        return 1;
    }

    JLI_Launch = (JLI_Launch_t)GetProcAddress(jli, "JLI_Launch");
    if (!JLI_Launch) {
        DebugLog("FAILED: JLI_Launch not found in jli.dll\n");
        MessageBoxA(NULL,
            "Failed to find JLI_Launch in jli.dll\n\n"
            "The jli.dll file may be corrupted or from an incompatible JDK version.",
            "{{APP_TITLE}}", MB_OK | MB_ICONERROR);
        if (verbose) WriteVerboseLog();
        return 1;
    }

    DebugLog("Calling JLI_Launch (isJavaw=%d)...\n", isJavaw);
    if (verbose) {
        WriteVerboseLog();
        RedirectOutputToLog();
    }

    {
        int result = JLI_Launch(
            argc, argv,
            0, NULL,
            0, NULL,
            "",
            "",
            "{{EXE_NAME}}",
            "{{EXE_NAME}}",
            0,
            1,
            isJavaw,
            0
        );

        DebugLog("JLI_Launch returned: %d\n", result);
        if (verbose) WriteVerboseLog();
        return result;
    }
}
