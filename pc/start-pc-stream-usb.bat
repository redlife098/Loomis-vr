@echo off
setlocal EnableExtensions
title Loomis Stream - PC screen stream (USB cable)

rem ============================================================
rem  Loomis Stream PC screen sender over a USB cable (Windows + ffmpeg + adb)
rem
rem  The phone and the PC talk through the USB cable instead of Wi-Fi:
rem  no Wi-Fi lag or stutter, a sharper and smoother picture, and the
rem  phone's Wi-Fi radio stays free. On a PC with an Intel graphics chip
rem  that supports Quick Sync (HD 530 / 6th-gen Core and newer) the
rem  video is encoded on the graphics chip, so the CPU stays free for
rem  other work. Without Quick Sync an AMD Radeon card encodes it; any
rem  other PC uses the CPU encoder (same as start-pc-stream.bat).
rem
rem  Needs: USB debugging turned on on the phone, and adb (Android
rem  Platform Tools) installed on the PC once. Use a data cable, not a
rem  charge-only cable. No root is needed and Shizuku is not used here.
rem
rem  1. Run this file on the PC. It waits for the phone.
rem  2. On the phone: Loomis start screen -> "PC screen" card -> type  usb
rem     -> press Done on the keyboard.
rem  3. In VR: tap the monitor icon in the left tab bar ->
rem     "Open PC screen".
rem  Keep this window open while sharing. Closing it stops sharing.
rem ============================================================

rem ---- Settings: lower FPS / MAXW / MAXH / BITRATE if the PC or VR feels slow ----
set "PORT=47777"
set "FPS=60"
set "MAXW=1920"
set "MAXH=1080"
set "BITRATE=16M"
rem Average speed the stream aims for. A still desktop (no video or scrolling) then sends
rem far fewer bits; moving video may burst up to BITRATE. Set equal to BITRATE for a constant rate.
set "AVGBITRATE=10M"
rem How much video may arrive in a short burst. Smaller = steadier.
set "BUFSIZE=4M"
rem 1 = smooth refresh without keyframe pauses (lowest delay). Set to 0 only if the picture shows blocks.
rem (used by the CPU encoder; the hardware encoders use a keyframe every second instead)
set "INTRA=1"
rem Encoder: auto = Intel Quick Sync (graphics chip), else AMD hardware encoder, else the CPU.
rem Set to x264 to force the CPU encoder, amf to require AMD hardware, or qsv to require Quick Sync.
set "ENCODER=auto"
rem Monitor to capture (0 = primary display, 1 = second display, ...).
set "MONITOR=0"

rem ---- Find ffmpeg: next to this file first, then PATH, then WinGet's links folder ----
set "FFMPEG=ffmpeg"
if exist "%~dp0ffmpeg.exe" set "FFMPEG=%~dp0ffmpeg.exe"
if not "%FFMPEG%"=="ffmpeg" goto ffmpegcheck
if exist "%LOCALAPPDATA%\Microsoft\WinGet\Links\ffmpeg.exe" set "FFMPEG=%LOCALAPPDATA%\Microsoft\WinGet\Links\ffmpeg.exe"
:ffmpegcheck
"%FFMPEG%" -hide_banner -version >nul 2>nul
if not errorlevel 1 goto ffmpegok
echo.
echo  ffmpeg was not found on this PC. Loomis Stream needs it to capture and encode the screen.
echo.
where winget >nul 2>nul
if errorlevel 1 goto ffmpeginstallhelp
echo  You can install it now with winget ^(free, one time, takes about a minute^).
echo.
choice /c YN /n /m "Install ffmpeg now? [Y/N] "
if errorlevel 2 goto ffmpeginstallhelp
echo.
winget install --id Gyan.FFmpeg -e --accept-source-agreements --accept-package-agreements
if exist "%LOCALAPPDATA%\Microsoft\WinGet\Links\ffmpeg.exe" set "FFMPEG=%LOCALAPPDATA%\Microsoft\WinGet\Links\ffmpeg.exe"
"%FFMPEG%" -hide_banner -version >nul 2>nul
if not errorlevel 1 goto ffmpegok
:ffmpeginstallhelp
echo.
echo  Install ffmpeg once, then run this file again:
echo    - winget install Gyan.FFmpeg      ^(in a new terminal^), or
echo    - download a build from https://ffmpeg.org/download.html and put
echo      ffmpeg.exe next to this file ^(or add it to PATH^).
echo.
pause
exit /b 1
:ffmpegok

rem ---- Find adb: next to this file first, then PATH, then the usual install folders ----
set "ADB=adb"
if exist "%~dp0adb.exe" set "ADB=%~dp0adb.exe"
:adbcheck
if not "%ADB%"=="adb" goto adbtest
if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" set "ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
if not "%ADB%"=="adb" goto adbtest
if exist "%LOCALAPPDATA%\Microsoft\WinGet\Links\adb.exe" set "ADB=%LOCALAPPDATA%\Microsoft\WinGet\Links\adb.exe"
if not "%ADB%"=="adb" goto adbtest
for /d %%d in ("%LOCALAPPDATA%\Microsoft\WinGet\Packages\Google.PlatformTools*") do if exist "%%~fd\platform-tools\adb.exe" set "ADB=%%~fd\platform-tools\adb.exe"
:adbtest
"%ADB%" version >nul 2>nul
if not errorlevel 1 goto adbok
echo.
echo  adb was not found on this PC. The USB cable mode needs Android Platform
echo  Tools ^(adb^), a free tool from Google.
echo.
where winget >nul 2>nul
if errorlevel 1 goto adbhelp
echo  You can install it now with winget ^(free, about 10 MB^).
echo.
choice /c YN /n /m "Install adb now? [Y/N] "
if errorlevel 2 goto adbhelp
echo.
winget install --id Google.PlatformTools -e --accept-source-agreements --accept-package-agreements
if exist "%LOCALAPPDATA%\Microsoft\WinGet\Links\adb.exe" set "ADB=%LOCALAPPDATA%\Microsoft\WinGet\Links\adb.exe"
if not "%ADB%"=="adb" goto adbtest2
for /d %%d in ("%LOCALAPPDATA%\Microsoft\WinGet\Packages\Google.PlatformTools*") do if exist "%%~fd\platform-tools\adb.exe" set "ADB=%%~fd\platform-tools\adb.exe"
:adbtest2
"%ADB%" version >nul 2>nul
if not errorlevel 1 goto adbok
:adbhelp
echo.
echo  Install adb once, then run this file again:
echo    - winget install Google.PlatformTools      ^(in a new terminal^), or
echo    - download Platform Tools from
echo      https://developer.android.com/tools/releases/platform-tools
echo      unzip it and put adb.exe, AdbWinApi.dll and AdbWinUsbApi.dll next to this file.
echo  Or use the Wi-Fi scripts instead: start-pc-stream.bat, or start-pc-stream-gpu.bat
echo  on a PC with an AMD graphics card.
echo.
pause
exit /b 1
:adbok

rem ---- Helper script that waits for the phone and then runs ffmpeg ----
if not exist "%~dp0pc-stream-usb.ps1" (
    echo.
    echo  pc-stream-usb.ps1 is missing. Keep it next to this file.
    echo.
    pause
    exit /b 1
)

rem ---- Work out the output size from the desktop size ----
set "OW="
for /f "tokens=1,2" %%a in ('powershell -NoProfile -Command "Add-Type -AssemblyName System.Windows.Forms; $b=[System.Windows.Forms.Screen]::PrimaryScreen.Bounds; $s=[Math]::Min([Math]::Min(%MAXW%/$b.Width, %MAXH%/$b.Height), 1); $ow=2*[Math]::Floor($b.Width*$s/2); $oh=2*[Math]::Floor($b.Height*$s/2); Write-Output ($ow.ToString() + ' ' + $oh)"') do (set "OW=%%a" & set "OH=%%b")
if "%OW%"=="" set "OW=1280"
if "%OH%"=="" set "OH=720"

echo ============================================================
echo  Loomis Stream PC screen stream over USB cable
echo ============================================================
echo.
echo  STEP 1 - On the phone, open Loomis and scroll to the
echo           "PC screen (Wi-Fi or USB cable)" card.
echo  STEP 2 - Type this on the phone:  usb
echo           then tap Done on the keyboard.
echo  STEP 3 - Connect the phone to this PC with a USB data cable.
echo           On the phone turn on: Settings -^> Developer options -^>
echo           USB debugging. Tap Allow when this PC asks.
echo  STEP 4 - Start VR, tap the monitor icon (2nd from the top in
echo           the left tab bar), then tap "Open PC screen".
echo.
echo  Stream: %OW%x%OH% (desktop up to %MAXW%x%MAXH%), %FPS% fps, average %AVGBITRATE%, up to %BITRATE% per second.
echo  Runs through the USB cable: no Wi-Fi is used and no firewall rule is needed.
echo  Keep this window open while sharing. Press Ctrl+C or close it to stop.
echo ------------------------------------------------------------

:loop
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0pc-stream-usb.ps1" -Ffmpeg "%FFMPEG%" -Adb "%ADB%" -Port %PORT% -Fps %FPS% -Width %OW% -Height %OH% -Bitrate %BITRATE% -AvgBitrate %AVGBITRATE% -Bufsize %BUFSIZE% -Intra %INTRA% -Encoder %ENCODER% -Monitor %MONITOR%
if errorlevel 2 (
    pause
    exit /b 1
)
if errorlevel 1 (
    echo.
    echo  The USB stream helper stopped unexpectedly. Starting it again in 3 seconds...
    echo  If this repeats, close this window and use start-pc-stream.bat instead.
    ping -n 4 127.0.0.1 >nul
    goto loop
)
