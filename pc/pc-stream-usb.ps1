# Loomis Stream PC screen stream over USB - connection helper.
#
# Used by start-pc-stream-usb.bat; you do not run this file yourself.
#
# The phone does not use Wi-Fi in this mode: it connects to its own localhost port
# (the address "usb" in Loomis) and `adb reverse` carries that connection through the
# USB cable to this PC. This helper owns the network port, waits until the phone is
# connected with USB debugging, creates the adb tunnel, and only then starts ffmpeg,
# so no old frames pile up.
#
# The stream is kept strictly on the cable:
# - The port listens on this PC itself only (127.0.0.1), which is where the adb tunnel
#   delivers the phone's connection. A phone that still has the PC's Wi-Fi address typed
#   in cannot reach this window, so a USB stream can never quietly fall back to Wi-Fi.
# - Every adb command uses -d (the USB device only), so a phone that is also connected
#   for wireless debugging can't put the tunnel on Wi-Fi by mistake.
# - While streaming, the helper checks about once a second that the phone is still on
#   USB. When the cable is unplugged, ffmpeg is stopped, the connection is closed and
#   everything waits for the phone again.
#
# Encoding: on an Intel graphics chip that supports Quick Sync (HD 530 / 6th-gen Core and
# newer) H.264 is encoded on the graphics chip, which leaves the CPU free. Without Quick Sync
# an AMD Radeon card's hardware encoder is used if it is available. Any other PC, or an old
# driver, automatically uses the CPU encoder (the same one as start-pc-stream.bat).

param(
    [string]$Ffmpeg = "ffmpeg",
    [string]$Adb = "adb",
    [int]$Port = 47777,
    [int]$Fps = 60,
    [int]$Width = 1920,
    [int]$Height = 1080,
    [string]$Bitrate = "16M",
    [string]$AvgBitrate = "10M",
    [string]$Bufsize = "4M",
    [int]$Intra = 1,
    [string]$Encoder = "auto",
    [int]$Monitor = 0
)

$ErrorActionPreference = "Stop"

Add-Type -AssemblyName System.Windows.Forms | Out-Null
$screens = [System.Windows.Forms.Screen]::AllScreens | Sort-Object { -([int]$_.Primary) }, { $_.Bounds.X }, { $_.Bounds.Y }
$monIndex = [Math]::Max(0, [Math]::Min($Monitor, $screens.Count - 1))
$monBounds = $screens[$monIndex].Bounds

$scaleChain = "scale=w='min(iw,$Width)':h='min(ih,$Height)':force_original_aspect_ratio=decrease:flags=fast_bilinear,scale=trunc(iw/2)*2:trunc(ih/2)*2"

# ffmpeg arguments for one encoder. All three share the same picture size and rate settings:
# AvgBitrate is the speed the stream aims for on average, Bitrate is the peak it may burst to.
#   qsv  = Intel Quick Sync Video. Same profile as the CPU encoder, with a keyframe every
#          second (hardware keyframes are cheap) instead of intra refresh.
#   amf  = AMD hardware encoder on a Radeon card (low latency mode, no AUD units, keyframe every second).
#   x264 = the CPU encoder, works on every PC (same as start-pc-stream.bat).
function Get-FfmpegArgs {
    param([string]$enc)
    $common = @(
        "-hide_banner", "-loglevel", "warning", "-nostdin",
        "-fflags", "nobuffer", "-flags", "low_delay",
        "-f", "gdigrab", "-framerate", "$Fps", "-draw_mouse", "1",
        "-offset_x", "$($monBounds.X)", "-offset_y", "$($monBounds.Y)",
        "-video_size", "$($monBounds.Width)x$($monBounds.Height)",
        "-i", "desktop"
    )
    $rate = @("-b:v", $AvgBitrate, "-maxrate", $Bitrate, "-bufsize", $Bufsize)
    if ($enc -eq "qsv") {
        return $common + @(
            "-vf", "$scaleChain,format=nv12",
            "-c:v", "h264_qsv", "-preset", "veryfast", "-look_ahead", "0", "-async_depth", "1",
            "-bf", "0", "-profile:v", "main", "-g", "$Fps"
        ) + $rate + @(
            "-flush_packets", "1", "-f", "h264", "pipe:1"
        )
    }
    if ($enc -eq "amf") {
        return $common + @(
            "-vf", "$scaleChain,format=nv12",
            "-c:v", "h264_amf", "-usage", "lowlatency", "-quality", "speed", "-rc", "vbr_peak",
            "-profile:v", "main", "-g", "$Fps", "-bf", "0", "-aud", "0"
        ) + $rate + @(
            "-flush_packets", "1", "-f", "h264", "pipe:1"
        )
    }
    $gop = @()
    $x264 = "repeat-headers=1:sliced-threads=1:sync-lookahead=0:rc-lookahead=0:vbv-init=0.5"
    if ($Intra -eq 1) { $x264 += ":intra-refresh=1:keyint=$Fps" } else { $gop = @("-g", "$Fps", "-keyint_min", "$Fps") }
    return $common + @(
        "-vf", $scaleChain,
        "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-profile:v", "baseline", "-pix_fmt", "yuv420p"
    ) + $rate + $gop + @(
        "-bf", "0", "-x264-params", $x264,
        "-flush_packets", "1", "-f", "h264", "pipe:1"
    )
}

# A hardware encoder works only when the matching graphics chip and a current driver are present.
# A tiny test encode tells for sure; any error (no such GPU, old driver, encoder missing from
# ffmpeg) means "not available". $EncName is "qsv" (Intel Quick Sync) or "amf" (AMD).
function Test-HwEncoder {
    param([string]$EncName)
    $rate = "-b:v 4M -maxrate 4M -bufsize 1M"
    if ($EncName -eq "amf") {
        $encArgs = "-c:v h264_amf -usage lowlatency -quality speed -rc vbr_peak -profile:v main -g $Fps -bf 0 -aud 0 $rate"
    } else {
        $encArgs = "-c:v h264_qsv -preset veryfast -look_ahead 0 -async_depth 1 -bf 0 -profile:v main -g $Fps $rate"
    }
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $Ffmpeg
    $psi.Arguments = '-hide_banner -nostdin -loglevel error -f lavfi -i "color=c=black:s=640x360:r=30" -frames:v 10 ' + $encArgs + ' -f null -'
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    try { $p = [System.Diagnostics.Process]::Start($psi) } catch { return $false }
    $outTask = $p.StandardOutput.ReadToEndAsync()
    $errTask = $p.StandardError.ReadToEndAsync()
    if (-not $p.WaitForExit(20000)) {
        try { $p.Kill() } catch { }
        return $false
    }
    return ($p.ExitCode -eq 0)
}

# Runs adb and returns its standard output ("" if adb could not be started). adb writes its
# error messages to stderr; they are swallowed on purpose so the console stays clean.
function Invoke-Adb {
    param([string[]]$AdbArgs)
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $Adb
    $psi.Arguments = ($AdbArgs | ForEach-Object { '"' + $_ + '"' }) -join " "
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    try { $p = [System.Diagnostics.Process]::Start($psi) } catch { return "" }
    $outTask = $p.StandardOutput.ReadToEndAsync()
    $errTask = $p.StandardError.ReadToEndAsync()
    if (-not $p.WaitForExit(8000)) {
        try { $p.Kill() } catch { }
        return ""
    }
    try { return $outTask.Result } catch { return "" }
}

# True only when a phone is connected with a USB cable and has allowed USB debugging.
# -d makes adb talk to the USB device only, even if a wireless-debugging connection exists.
function Test-Phone {
    return [regex]::IsMatch((Invoke-Adb @("-d", "get-state")), "(?m)^\s*device\s*$")
}

# (Re)creates the tunnel on the USB device: phone's localhost:Port -> this PC's localhost:Port.
function Set-UsbTunnel {
    [void](Invoke-Adb @("-d", "reverse", "tcp:$Port", "tcp:$Port"))
    $list = Invoke-Adb @("-d", "reverse", "--list")
    return [regex]::IsMatch($list, "tcp:$Port\s+tcp:$Port")
}

# What adb sees on the USB cable right now, so the messages while waiting can say what is wrong:
# "none" (no USB device), "unauthorized" (the Allow prompt on the phone was not accepted yet),
# "offline", "multiple" (more than one USB device), "other", or "device" (ready).
# Entries with a ':' in the name are wireless-debugging connections and are ignored here.
function Get-UsbState {
    $out = Invoke-Adb @("devices")
    $found = @()
    foreach ($line in ($out -split "\r?\n")) {
        if ($line -match '^(?!List of devices)(?!emulator-)([^\s:]+)\s+(device|unauthorized|offline|authorizing|no permissions|recovery|sideload|bootloader)\s*$') {
            $found += $line.Trim()
        }
    }
    if ($found.Count -eq 0) { return "none" }
    if ($found.Count -gt 1) { return "multiple" }
    if ($found[0] -match '\sdevice$') { return "device" }
    if ($found[0] -match '\sunauthorized$') { return "unauthorized" }
    if ($found[0] -match '\soffline$') { return "offline" }
    return "other"
}

# 127.0.0.1 only: adb reverse hands the phone's connection to this PC's localhost through the cable.
# Not reachable from Wi-Fi, so the picture can only travel through the USB cable.
$listener = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, $Port)
try {
    $listener.Start()
} catch {
    Write-Host ""
    Write-Host "  Port $Port could not be opened. Is another PC stream window still running?"
    Write-Host "  Close it and run the .bat again."
    Write-Host ""
    exit 2
}

# ---- Choose the encoder: Quick Sync, then AMD hardware, then the CPU (unless the .bat forces one) ----
# (Note: PowerShell variable names ignore case, so this must not be called $encoder: that is $Encoder.)
$activeEncoder = "x264"
if ($Encoder -eq "qsv") {
    if (Test-HwEncoder "qsv") { $activeEncoder = "qsv" }
    else { Write-Host ""; Write-Host "  Quick Sync is not available on this PC; using the CPU encoder instead." }
} elseif ($Encoder -eq "amf") {
    if (Test-HwEncoder "amf") { $activeEncoder = "amf" }
    else { Write-Host ""; Write-Host "  AMD hardware encoding is not available on this PC; using the CPU encoder instead." }
} elseif ($Encoder -ne "x264") {
    if (Test-HwEncoder "qsv") { $activeEncoder = "qsv" }
    elseif (Test-HwEncoder "amf") { $activeEncoder = "amf" }
}
if ($activeEncoder -eq "qsv") {
    Write-Host ""
    Write-Host "  Encoder: Intel Quick Sync (graphics chip) - the CPU stays free for other work."
} elseif ($activeEncoder -eq "amf") {
    Write-Host ""
    Write-Host "  Encoder: AMD hardware encoder (graphics card) - the CPU stays free for other work."
} else {
    Write-Host ""
    Write-Host "  Encoder: CPU (libx264) - works on every PC."
}

# Start the adb background program once; the phone's permission prompt appears when it is plugged in.
[void](Invoke-Adb @("start-server"))

$accept = $listener.AcceptTcpClientAsync()
$phoneReady = $false
$seenState = ""
$tunnelWarned = $false
Write-Host ""
Write-Host "Waiting for the phone over USB ..."
Write-Host "(plug it in with a USB cable, unlock it, and allow USB debugging)"

while ($true) {
    if (-not $phoneReady) {
        if (-not (Test-Phone)) {
            # Say once what adb sees, so a cable problem, a missing "Allow" or a locked phone is easy to tell apart.
            $st = Get-UsbState
            if ($st -ne $seenState) {
                $seenState = $st
                if ($st -eq "none") {
                    Write-Host "  No phone found over USB yet. Use a data cable (not charge-only), unlock the phone,"
                    Write-Host "  turn on Settings - Developer options - USB debugging, then plug the cable in again."
                } elseif ($st -eq "unauthorized") {
                    Write-Host "  Phone found, but this PC is not allowed yet: unlock the phone and tap Allow on the"
                    Write-Host "  'Allow USB debugging?' prompt (tick 'Always allow from this computer')."
                } elseif ($st -eq "offline") {
                    Write-Host "  Phone is shown as offline: unplug the USB cable and plug it in again."
                } elseif ($st -eq "multiple") {
                    Write-Host "  More than one USB device is connected to adb. Unplug the others and plug the phone in again."
                } elseif ($st -eq "other") {
                    Write-Host "  Phone found, but it is not ready for USB debugging yet. Check the phone screen for a prompt."
                }
            }
            Start-Sleep -Milliseconds 500
            continue
        }
        if (-not (Set-UsbTunnel)) {
            # The phone is there but adb could not set up the tunnel yet (for example still locked).
            if (-not $tunnelWarned) {
                $tunnelWarned = $true
                Write-Host "  Phone is connected, but adb could not create the USB tunnel (adb reverse)."
                Write-Host "  If this stays, update Android Platform Tools (adb) on the PC and run this script again."
            }
            Start-Sleep -Milliseconds 1500
            continue
        }
        $tunnelWarned = $false
        $seenState = ""
        $phoneReady = $true
        Write-Host ""
        Write-Host "Phone connected over USB. Open the PC screen in VR (address: usb)."
        Write-Host "Press Ctrl+C or close this window to stop."
    } elseif (-not (Test-Phone)) {
        $phoneReady = $false
        Write-Host ""
        Write-Host "USB connection lost. Waiting for the phone again ..."
        continue
    }

    if ($accept.Wait(1000)) {
        $client = $accept.Result
        $accept = $listener.AcceptTcpClientAsync()
        try {
            $client.NoDelay = $true
            $net = $client.GetStream()

            # Start ffmpeg for the chosen encoder. If a hardware encoder passed its test but the driver
            # still stops ffmpeg before the first frame, try once more with the CPU encoder on the same connection.
            $usbLost = $false
            for ($try = 0; $try -lt 2; $try++) {
                $enc = $activeEncoder
                if ($try -eq 1) { $enc = "x264" }
                $ffArgLine = ((Get-FfmpegArgs $enc) | ForEach-Object { '"' + $_ + '"' }) -join " "

                $psi = New-Object System.Diagnostics.ProcessStartInfo
                $psi.FileName = $Ffmpeg
                $psi.Arguments = $ffArgLine
                $psi.UseShellExecute = $false
                $psi.RedirectStandardOutput = $true
                # stderr is left on this window so ffmpeg warnings stay visible
                $proc = [System.Diagnostics.Process]::Start($psi)

                $sent = 0
                $phoneGone = $false
                try {
                    $src = $proc.StandardOutput.BaseStream
                    $buf = New-Object byte[] 65536
                    $check = [System.Diagnostics.Stopwatch]::StartNew()
                    while ($true) {
                        $n = $src.Read($buf, 0, $buf.Length)
                        if ($n -le 0) { break }
                        $net.Write($buf, 0, $n)
                        $sent += $n
                        # Once a second, make sure the phone is still on the cable. adb closes the tunnel by
                        # itself when the cable is pulled; this also catches a phone that dropped off USB
                        # without the connection noticing, so the stream stops at once instead of running on.
                        if ($check.ElapsedMilliseconds -ge 1000) {
                            if (-not (Test-Phone)) { $phoneGone = $true; $usbLost = $true; break }
                            $check.Restart()
                        }
                    }
                } catch {
                    # The phone closed the connection or the cable was unplugged: the write failed.
                    $phoneGone = $true
                }

                # Either the phone went away or ffmpeg stopped: make sure both ends are closed.
                if (-not $proc.HasExited) {
                    try { $proc.Kill() } catch { }
                    try { [void]$proc.WaitForExit(2000) } catch { }
                }
                $badExit = (-not $proc.HasExited -or $proc.ExitCode -ne 0)
                try { $proc.Dispose() } catch { }

                if ($try -eq 0 -and $enc -ne "x264" -and -not $phoneGone -and $sent -eq 0 -and $badExit) {
                    $activeEncoder = "x264"
                    Write-Host ""
                    Write-Host "  Hardware encoding stopped before the first frame; using the CPU encoder instead ..."
                    continue
                }
                break
            }
        } catch {
            Write-Host "  Stream error: $($_.Exception.Message)"
        } finally {
            try { $net.Close() } catch { }
            try { $client.Close() } catch { }
        }

        if ($usbLost -or -not (Test-Phone)) {
            $phoneReady = $false
            Write-Host ""
            Write-Host "USB connection lost. Waiting for the phone again ..."
        } else {
            Write-Host "Phone disconnected. Waiting for the next connection..."
        }
        Start-Sleep -Milliseconds 500
    }
}
