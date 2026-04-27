<#
.SYNOPSIS
    Builds custom Java launchers from apps.json

.EXAMPLE
    .\build.ps1
#>

$ErrorActionPreference = "Stop"

# === PATHS (baked in) ===
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectRoot = Split-Path -Parent $ScriptDir
$TemplateDir = Join-Path $ScriptDir "template"
$AppsJson = Join-Path $ProjectRoot "data\apps.json"
$IconsDir = Join-Path $ProjectRoot "data\icons"
$BuildDir = Join-Path $ProjectRoot "data_runtime\launcher_build_out"
$OutDir = $ProjectRoot

# === FIND VISUAL STUDIO ===
function Find-VisualStudio {
    $vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
    
    if (-not (Test-Path $vswhere)) {
        return $null
    }
    
    $vcvarsall = & $vswhere -latest -prerelease -find "VC\Auxiliary\Build\vcvarsall.bat" 2>$null
    if ($vcvarsall -and (Test-Path $vcvarsall)) {
        return $vcvarsall
    }
    
    return $null
}

function Initialize-VsEnvironment {
    param([string]$VcVarsAll)
    
    Write-Host "Initializing Visual Studio environment..."
    
    # Run vcvarsall and capture environment
    $tempFile = [System.IO.Path]::GetTempFileName() + ".bat"
    @"
@echo off
call "$VcVarsAll" x64 >nul 2>&1
set
"@ | Set-Content $tempFile
    
    $output = & cmd.exe /c $tempFile 2>$null
    Remove-Item $tempFile -ErrorAction SilentlyContinue
    
    foreach ($line in $output) {
        if ($line -match '^([^=]+)=(.*)$') {
            [System.Environment]::SetEnvironmentVariable($matches[1], $matches[2], 'Process')
        }
    }
}

# Check if cl.exe is available
$cl = Get-Command cl.exe -ErrorAction SilentlyContinue
if (-not $cl) {
    $vcvarsall = Find-VisualStudio
    if ($vcvarsall) {
        Initialize-VsEnvironment $vcvarsall
        $cl = Get-Command cl.exe -ErrorAction SilentlyContinue
    }
}

if (-not $cl) {
    Write-Host "ERROR: Could not find Visual Studio." -ForegroundColor Red
    Write-Host ""
    Write-Host "Options:"
    Write-Host "  1. Run from Developer Command Prompt"
    Write-Host "  2. Install Visual Studio with C++ workload"
    exit 1
}

# === DETECT JDK FROM PATH ===
$DetectedJdkPath = ""
$javaExe = Get-Command java.exe -ErrorAction SilentlyContinue
if ($javaExe) {
    $jdkBin = Split-Path $javaExe.Source
    $DetectedJdkPath = Split-Path $jdkBin  # go up from bin to jdk root

    # Validate jli.dll exists
    $jliPath = Join-Path $jdkBin "jli.dll"
    if (-not (Test-Path $jliPath)) {
        Write-Host "WARNING: jli.dll not found at $jliPath" -ForegroundColor Yellow
        Write-Host "         The generated launchers may not work." -ForegroundColor Yellow
    } else {
        Write-Host "Detected JDK: $DetectedJdkPath" -ForegroundColor Green
    }
} else {
    Write-Host "WARNING: java.exe not in PATH, jdk= will be empty in INI files" -ForegroundColor Yellow
    Write-Host "         You will need to edit INI files manually or add JDK to PATH." -ForegroundColor Yellow
}

# === SETUP ===
if (Test-Path $BuildDir) {
    Write-Host "Cleaning build directory..."
    Remove-Item -Recurse -Force $BuildDir
}

New-Item -ItemType Directory -Force -Path $BuildDir | Out-Null

# Read templates
$mainTemplate = Get-Content (Join-Path $TemplateDir "main.c") -Raw
$rcTemplate = Get-Content (Join-Path $TemplateDir "app.rc") -Raw

# Parse apps.json
if (-not (Test-Path $AppsJson)) {
    Write-Host "ERROR: apps.json not found at $AppsJson" -ForegroundColor Red
    exit 1
}

$apps = Get-Content $AppsJson -Raw | ConvertFrom-Json

Write-Host ""
Write-Host "========================================"
Write-Host "Custom Java Launcher Builder"
Write-Host "========================================"
Write-Host "Project:  $ProjectRoot"
Write-Host "Apps:     $AppsJson"
Write-Host "Build:    $BuildDir"
Write-Host "Output:   $OutDir"
Write-Host "========================================"
Write-Host ""

$successful = @()
$failed = @()
$skipped = @()
$appInfo = @{}

foreach ($prop in $apps.PSObject.Properties) {
    $key = $prop.Name
    $app = $prop.Value
    
    $mainClass = $app.mainClass
    if (-not $mainClass) {
        Write-Host "SKIP: $key - no mainClass" -ForegroundColor Yellow
        continue
    }
    
    # exe name = class name (last part of mainClass)
    $exeName = $mainClass.Split('.')[-1]
    $appId = $mainClass
    $title = if ($app.title) { $app.title } else { $exeName }
    $cli = $app.cli -eq $true
    $appArgs = if ($app.args) { $app.args } else { "" }
    
    # Icon path
    $iconPath = $null
    if ($app.icon) {
        $iconPath = Join-Path $ProjectRoot $app.icon
        if (-not (Test-Path $iconPath)) {
            Write-Host "WARNING: Icon not found for ${key}: $iconPath" -ForegroundColor Yellow
            $iconPath = $null
        }
    }
    
    $subsystemType = if ($cli) { "console" } else { "GUI" }
    Write-Host "Building: $exeName.exe ($subsystemType)" -ForegroundColor Cyan
    
    # Create app build directory
    $appBuildDir = Join-Path $BuildDir $exeName
    New-Item -ItemType Directory -Force -Path $appBuildDir | Out-Null
    
    # Generate main.c
    $subsystemDefine = if ($cli) { "/* Console application */" } else { "#define JAVAW" }
    $mainC = $mainTemplate `
        -replace '\{\{EXE_NAME\}\}', $exeName `
        -replace '\{\{APP_ID\}\}', $appId `
        -replace '\{\{APP_TITLE\}\}', $title `
        -replace '\{\{SUBSYSTEM_DEFINE\}\}', $subsystemDefine
    
    Set-Content -Path (Join-Path $appBuildDir "main.c") -Value $mainC -Encoding UTF8
    
    # Generate resource file
    $iconLine = ""
    if ($iconPath) {
        Copy-Item $iconPath (Join-Path $appBuildDir "app.ico") -Force
        $iconLine = '1 ICON "app.ico"'
    }
    
    $rc = $rcTemplate `
        -replace '\{\{EXE_NAME\}\}', $exeName `
        -replace '\{\{APP_TITLE\}\}', $title `
        -replace '\{\{ICON_LINE\}\}', $iconLine
    
    Set-Content -Path (Join-Path $appBuildDir "app.rc") -Value $rc -Encoding UTF8
    
    # Compile
    Push-Location $appBuildDir
    try {
        # Compile resource file
        $rcExe = Get-Command rc.exe -ErrorAction SilentlyContinue
        if ($rcExe) {
            & rc.exe /nologo app.rc 2>&1 | Out-Null
            if ($LASTEXITCODE -ne 0) {
                Write-Host "  RC failed" -ForegroundColor Red
                $failed += $exeName
                continue
            }
        }
        
        # Compile and link
        $subsystemFlag = if ($cli) { "/SUBSYSTEM:CONSOLE" } else { "/SUBSYSTEM:WINDOWS" }
        
        $clArgs = @(
            "/nologo"
            "/O2"
            "/W3"
            "/MD"
            "/DUNICODE"
            "/D_UNICODE"
            "/DNDEBUG"
            "main.c"
        )
        
        if ((Test-Path "app.res")) {
            $clArgs += "app.res"
        }
        
        $clArgs += @(
            "/Fe:$exeName.exe"
            "/link"
            $subsystemFlag
            "/OPT:REF"
            "/OPT:ICF"
            "shell32.lib"
            "user32.lib"
        )
        
        $output = & cl.exe @clArgs 2>&1
        if ($LASTEXITCODE -ne 0) {
            Write-Host "  CL failed:" -ForegroundColor Red
            $output | Where-Object { $_ -match "error" } | ForEach-Object { Write-Host "    $_" }
            $failed += $exeName
            continue
        }
        
        # Delete old exe if exists, then copy new one
        $outExe = Join-Path $OutDir "$exeName.exe"
        if (Test-Path $outExe) {
            try {
                Remove-Item $outExe -Force -ErrorAction Stop
            } catch {
                Write-Host "  SKIPPED: $exeName.exe is running" -ForegroundColor Yellow
                $skipped += $exeName
                continue
            }
        }
        Copy-Item "$exeName.exe" $outExe -Force
        Write-Host "  -> $outExe" -ForegroundColor Green
        
        $successful += $exeName
        $appInfo[$exeName] = @{
            MainClass = $mainClass
            Title = $title
            Args = $appArgs
            Icon = $iconPath
        }
    }
    finally {
        Pop-Location
    }
}

# Create ini files (new key=value format)
foreach ($exeName in $successful) {
    $info = $appInfo[$exeName]
    $mainClass = $info.MainClass
    $extraArgs = $info.Args

    # Build args with absolute paths
    $cpPath = "$OutDir\lib\*;$OutDir\out"

    $argsLine = "--enable-native-access=ALL-UNNAMED -cp `"$cpPath`" $mainClass --wd `"$OutDir`""
    if ($extraArgs) {
        $argsLine += " $extraArgs"
    }

    # Create ini file with key=value format
    $iniContent = @"
jdk=$DetectedJdkPath
args=$argsLine
"@

    $iniPath = Join-Path $OutDir "$exeName.ini"
    Set-Content -Path $iniPath -Value $iniContent -Encoding UTF8
    Write-Host "  Config: $exeName.ini" -ForegroundColor Gray
}

Write-Host ""
Write-Host "========================================"
Write-Host "Build Complete"
Write-Host "========================================"
Write-Host "  Successful: $($successful.Count)" -ForegroundColor Green
if ($skipped.Count -gt 0) {
    Write-Host "  Skipped:    $($skipped.Count) (running)" -ForegroundColor Yellow
    Write-Host "    $($skipped -join ', ')"
}
if ($failed.Count -gt 0) {
    Write-Host "  Failed:     $($failed.Count)" -ForegroundColor Red
    Write-Host "    $($failed -join ', ')"
}
Write-Host ""
