@echo off
rem ===========================================================================
rem  ColorOS 17 Wired CarPlay - build script (Windows)
rem
rem  Requires Android NDK r29 (or any NDK with aarch64-linux-android35 clang++).
rem  Set ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) to your NDK directory, e.g.
rem      set ANDROID_NDK_HOME=C:\Android\Sdk\ndk\29.0.14206865
rem  Output: bin\carplay_usb_daemon
rem ===========================================================================
setlocal enabledelayedexpansion

set "ROOT=%~dp0"
if "%ROOT:~-1%"=="\" set "ROOT=%ROOT:~0,-1%"

if defined ANDROID_NDK_HOME set "NDK=%ANDROID_NDK_HOME%"
if not defined NDK if defined ANDROID_NDK_ROOT set "NDK=%ANDROID_NDK_ROOT%"
if not defined NDK set "NDK=%LOCALAPPDATA%\Android\Sdk\ndk\29.0.14206865"

set "CXX=%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android35-clang++.cmd"
set "SRC1=%ROOT%\src\carplay_usb_daemon.cpp"
set "SRC2=%ROOT%\src\usb_host_iap2.cpp"
set "SRC3=%ROOT%\src\iap2_protocol.cpp"
set "SRC4=%ROOT%\src\airplay_carplay_session.cpp"
set "SRC5=%ROOT%\src\iphone_stack.cpp"
set "OUTDIR=%ROOT%\bin"
set "OUT=%OUTDIR%\carplay_usb_daemon"

if not exist "%CXX%" (
    echo [ERROR] NDK clang++ not found: %CXX%
    echo         Set ANDROID_NDK_HOME to your NDK directory.
    exit /b 1
)
if not exist "%SRC1%" (
    echo [ERROR] source not found: %SRC1%
    exit /b 1
)
if not exist "%SRC2%" (
    echo [ERROR] source not found: %SRC2%
    exit /b 1
)
if not exist "%SRC3%" (
    echo [ERROR] source not found: %SRC3%
    exit /b 1
)
if not exist "%SRC4%" (
    echo [ERROR] source not found: %SRC4%
    exit /b 1
)
if not exist "%SRC5%" (
    echo [ERROR] source not found: %SRC5%
    exit /b 1
)
if not exist "%OUTDIR%" mkdir "%OUTDIR%"

echo [BUILD] compiler: %CXX%
echo [BUILD] sources:  %SRC1% %SRC2% %SRC3% %SRC4% %SRC5%
echo [BUILD] output:   %OUT%

call "%CXX%" -std=c++17 -O2 -Wall -Wextra -fPIE -pie -pthread -static-libstdc++ "%SRC1%" "%SRC2%" "%SRC3%" "%SRC4%" "%SRC5%" -o "%OUT%" -ldl
if errorlevel 1 (
    echo [ERROR] compilation failed
    exit /b 1
)
if not exist "%OUT%" (
    echo [ERROR] output binary missing: %OUT%
    exit /b 1
)
echo [BUILD] OK: %OUT%
for %%F in ("%OUT%") do echo [BUILD] size: %%~zF bytes
exit /b 0
