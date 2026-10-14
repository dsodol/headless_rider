@echo off
rem ---------------------------------------------------------------------------
rem pull_all.cmd - git pull every 2026 project.
rem
rem Usage:
rem   pull_all.cmd                 pull with --ff-only (default, safe)
rem   pull_all.cmd --rebase        pass your own args to git pull
rem   pull_all.cmd --pause         keep the window open at the end
rem
rem The project root is derived from this script's own location, so the script
rem works regardless of drive letter or user name. Exit code = number of
rem projects that failed.
rem ---------------------------------------------------------------------------
setlocal EnableExtensions EnableDelayedExpansion

if defined PULL_ALL_ROOT goto :main

rem --- stage 1: resolve root, then re-run from a temp copy ---------------------
rem This script lives inside headless_rider and also pulls headless_rider.
rem cmd.exe reads a batch file incrementally, so a pull that rewrites this file
rem while it is running would corrupt execution. Running a copy avoids that.
pushd "%~dp0.." 2>nul || (echo [ERROR] cannot resolve project root from "%~dp0" & exit /b 1)
set "PULL_ALL_ROOT=%CD%"
popd

set "PULL_ALL_COPY=%TEMP%\pull_all_running.cmd"
copy /y "%~f0" "%PULL_ALL_COPY%" >nul || (echo [ERROR] cannot copy script to "%PULL_ALL_COPY%" & exit /b 1)
cmd /d /s /c ""%PULL_ALL_COPY%" %*"
set "RC=%errorlevel%"
del "%PULL_ALL_COPY%" >nul 2>&1
endlocal & exit /b %RC%

rem --- stage 2: the actual work ------------------------------------------------
:main
set "PROJECTS=headless_rider japp elog elog_ide ucai elog_v2 ds_imgen"

set "PULL_ARGS="
set "DO_PAUSE="
:parse
if "%~1"=="" goto :parsed
if /i "%~1"=="--pause" (set "DO_PAUSE=1") else (set "PULL_ARGS=!PULL_ARGS! %1")
shift
goto :parse
:parsed
if not defined PULL_ARGS set "PULL_ARGS= --ff-only"

where git >nul 2>&1
if errorlevel 1 (
    echo [ERROR] git was not found on PATH.
    if defined DO_PAUSE pause
    exit /b 1
)

echo Root      : %PULL_ALL_ROOT%
echo Pull args :%PULL_ARGS%
echo.

set /a FAILED=0
set "FAILED_LIST="

for %%P in (%PROJECTS%) do (
    set "DIR=%PULL_ALL_ROOT%\%%P"
    echo ============================================================
    echo  %%P
    echo ============================================================

    if not exist "!DIR!\.git" (
        echo [SKIP] "!DIR!" is not a git working copy.
        set /a FAILED+=1
        set "FAILED_LIST=!FAILED_LIST! %%P"
    ) else (
        pushd "!DIR!"

        set "BRANCH=?"
        for /f "delims=" %%B in ('git rev-parse --abbrev-ref HEAD 2^>nul') do set "BRANCH=%%B"
        echo Branch: !BRANCH!

        set "DIRTY="
        for /f "delims=" %%S in ('git status --porcelain -uno 2^>nul') do set "DIRTY=1"
        if defined DIRTY echo [WARN] working tree has uncommitted changes.

        git pull!PULL_ARGS!
        if errorlevel 1 (
            echo [FAIL] git pull failed in %%P
            set /a FAILED+=1
            set "FAILED_LIST=!FAILED_LIST! %%P"
        ) else (
            echo [OK] %%P
        )

        popd
    )
    echo.
)

echo ============================================================
if !FAILED! EQU 0 (
    echo All projects up to date.
) else (
    echo !FAILED! failed:!FAILED_LIST!
)
echo ============================================================

if defined DO_PAUSE pause
endlocal & exit /b %FAILED%
