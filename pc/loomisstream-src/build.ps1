<#
    Builds pc\LoomisStream.exe: one self-contained Windows app (WPF UI + streaming engine)
    with ffmpeg and the adb trio embedded as gzip resources and an embedded app icon.

    Usage:  powershell -NoProfile -ExecutionPolicy Bypass -File build.ps1
    Options:
      -Out <path>            output exe (default: ..\LoomisStream.exe)
      -Ffmpeg <path>         ffmpeg.exe to embed (default: newest Gyan "full" build found)
      -PlatformTools <dir>   Android platform-tools folder (default: %LOCALAPPDATA%\Android\Sdk\platform-tools)
      -SkipResources         compile only (debug build, tools are not embedded, output goes to %TEMP%)

    Needs the .NET SDK (for the Roslyn C# compiler) and the .NET Framework 4.7.2
    reference assemblies (Visual Studio Build Tools or the Targeting Pack).
#>
param(
    [string]$Out = "",
    [string]$Ffmpeg = "",
    [string]$PlatformTools = "",
    [switch]$SkipResources
)
$ErrorActionPreference = "Stop"
$src = $PSScriptRoot
if ([string]::IsNullOrEmpty($Out)) {
    if ($SkipResources) { $Out = Join-Path $env:TEMP "LoomisStream-build\LoomisStream.exe" }
    else { $Out = Join-Path (Split-Path $src -Parent) "LoomisStream.exe" }
}
$work = Join-Path $env:TEMP "LoomisStream-build"
$resDir = Join-Path $work "res"
New-Item -ItemType Directory -Force -Path $resDir | Out-Null

# ---- 1. Locate the C# compiler (Roslyn ships inside the .NET SDK) ----
$csc = $null
$sdkRoot = Join-Path $env:ProgramFiles "dotnet\sdk"
if (Test-Path $sdkRoot) {
    $csc = Get-ChildItem $sdkRoot -Directory | Sort-Object Name -Descending |
        ForEach-Object { Join-Path $_.FullName "Roslyn\bincore\csc.dll" } |
        Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $csc) { throw "Could not find the .NET SDK (Roslyn csc.dll). Install the .NET SDK and run this script again." }

$refDir = Join-Path ${env:ProgramFiles(x86)} "Reference Assemblies\Microsoft\Framework\.NETFramework\v4.7.2"
if (-not (Test-Path $refDir)) { throw "Could not find the .NET Framework 4.7.2 reference assemblies at $refDir" }

# ---- 2. Locate ffmpeg and adb ----
$resArgs = @()
if (-not $SkipResources) {
if ([string]::IsNullOrEmpty($Ffmpeg)) {
    $packages = Join-Path $env:LOCALAPPDATA "Microsoft\WinGet\Packages"
    $cand = @()
    if (Test-Path $packages) {
        $cand = @(Get-ChildItem $packages -Directory -Filter "Gyan.FFmpeg*" -ErrorAction SilentlyContinue |
            ForEach-Object { Get-ChildItem $_.FullName -Directory | Where-Object { $_.Name -like "ffmpeg-*" } } |
            Sort-Object Name -Descending |
            ForEach-Object { Join-Path $_.FullName "bin\ffmpeg.exe" } |
            Where-Object { Test-Path $_ })
    }
    if ($cand.Count -gt 0) { $Ffmpeg = $cand[0] }
}
if ([string]::IsNullOrEmpty($Ffmpeg) -or -not (Test-Path $Ffmpeg)) { throw "ffmpeg.exe not found. Pass -Ffmpeg <path>." }
if ([string]::IsNullOrEmpty($PlatformTools)) { $PlatformTools = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools" }
$adbFiles = @("adb.exe", "AdbWinApi.dll", "AdbWinUsbApi.dll")
foreach ($f in $adbFiles) {
    if (-not (Test-Path (Join-Path $PlatformTools $f))) { throw "Missing $f in $PlatformTools. Pass -PlatformTools <dir>." }
}

$sources = @{
    "ffmpeg.exe"       = $Ffmpeg
    "adb.exe"          = Join-Path $PlatformTools "adb.exe"
    "AdbWinApi.dll"    = Join-Path $PlatformTools "AdbWinApi.dll"
    "AdbWinUsbApi.dll" = Join-Path $PlatformTools "AdbWinUsbApi.dll"
}
$expected = @{ "ffmpeg.exe" = 231078400; "adb.exe" = 8659608; "AdbWinApi.dll" = 108184; "AdbWinUsbApi.dll" = 73368 }
foreach ($name in $sources.Keys) {
    $len = (Get-Item $sources[$name]).Length
    if ($len -ne $expected[$name]) { Write-Warning "$name is $len bytes, the app was built for $($expected[$name]) bytes. Update BinSizes in Program.cs if this is intended." }
}

# ---- 3. Embed resources (gzip each tool) ----
    foreach ($name in @("ffmpeg.exe", "adb.exe", "AdbWinApi.dll", "AdbWinUsbApi.dll")) {
        $gzPath = Join-Path $resDir ($name + ".gz")
        $in = [System.IO.File]::OpenRead($sources[$name])
        try {
            $outFile = [System.IO.File]::Create($gzPath)
            try {
                $gz = New-Object System.IO.Compression.GZipStream($outFile, [System.IO.Compression.CompressionLevel]::Optimal)
                try { $in.CopyTo($gz, 1048576) } finally { $gz.Dispose() }
            } finally { $outFile.Dispose() }
        } finally { $in.Dispose() }
        Write-Host ("packed " + $name + " -> " + [Math]::Round((Get-Item $gzPath).Length / 1MB, 1) + " MB")
        $resArgs += "/resource:" + $gzPath + "," + $name + ".gz"
    }
}

# ---- 4. App icon (rounded blue-to-indigo tile with a white monitor, like the in-app badge) ----
$iconPath = Join-Path $work "loomisstream.ico"
if (-not ("LoomisIconBuilder" -as [type])) {
Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition @"
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;

public static class LoomisIconBuilder
{
    public static void Make(string path)
    {
        int[] sizes = new int[] { 16, 24, 32, 48, 64, 128, 256 };
        var frames = new List<byte[]>();
        foreach (int s in sizes)
        {
            using (Bitmap bmp = Render(s))
            using (MemoryStream ms = new MemoryStream())
            {
                bmp.Save(ms, ImageFormat.Png);
                frames.Add(ms.ToArray());
            }
        }
        using (FileStream fs = new FileStream(path, FileMode.Create))
        using (BinaryWriter bw = new BinaryWriter(fs))
        {
            bw.Write((short)0); bw.Write((short)1); bw.Write((short)sizes.Length);
            int offset = 6 + 16 * sizes.Length;
            for (int i = 0; i < sizes.Length; i++)
            {
                bw.Write((byte)(sizes[i] >= 256 ? 0 : sizes[i]));
                bw.Write((byte)(sizes[i] >= 256 ? 0 : sizes[i]));
                bw.Write((byte)0); bw.Write((byte)0);
                bw.Write((short)1); bw.Write((short)32);
                bw.Write(frames[i].Length); bw.Write(offset);
                offset += frames[i].Length;
            }
            for (int i = 0; i < frames.Count; i++) bw.Write(frames[i]);
        }
    }

    static GraphicsPath RoundRect(RectangleF rc, float r)
    {
        float d = Math.Max(0.5f, r * 2f);
        if (d > rc.Width) d = rc.Width;
        if (d > rc.Height) d = rc.Height;
        var p = new GraphicsPath();
        p.AddArc(rc.X, rc.Y, d, d, 180, 90);
        p.AddArc(rc.Right - d, rc.Y, d, d, 270, 90);
        p.AddArc(rc.Right - d, rc.Bottom - d, d, d, 0, 90);
        p.AddArc(rc.X, rc.Bottom - d, d, d, 90, 90);
        p.CloseFigure();
        return p;
    }

    static Bitmap Render(int s)
    {
        var bmp = new Bitmap(s, s, PixelFormat.Format32bppArgb);
        using (Graphics g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            g.Clear(Color.Transparent);
            float pad = s * 0.045f;
            var rect = new RectangleF(pad, pad, s - 2 * pad, s - 2 * pad);
            float r = s * 0.225f;
            using (GraphicsPath path = RoundRect(rect, r))
            {
                using (LinearGradientBrush lg = new LinearGradientBrush(new PointF(0, 0), new PointF(s, s), Color.FromArgb(255, 0x14, 0x8E, 0xFF), Color.FromArgb(255, 0x5B, 0x4F, 0xE8)))
                {
                    lg.WrapMode = WrapMode.TileFlipXY;
                    g.FillPath(lg, path);
                }
                using (LinearGradientBrush hl = new LinearGradientBrush(new PointF(0, pad), new PointF(0, s * 0.56f), Color.FromArgb(64, 255, 255, 255), Color.FromArgb(0, 255, 255, 255)))
                {
                    GraphicsState st = g.Save();
                    g.SetClip(path, CombineMode.Intersect);
                    g.FillRectangle(hl, 0, 0, s, s * 0.56f);
                    g.Restore(st);
                }
                float bw = Math.Max(1f, s * 0.02f);
                using (Pen edge = new Pen(Color.FromArgb(56, 255, 255, 255), bw))
                using (GraphicsPath inner = RoundRect(new RectangleF(rect.X + bw * 0.75f, rect.Y + bw * 0.75f, rect.Width - bw * 1.5f, rect.Height - bw * 1.5f), r - bw * 0.5f))
                {
                    g.DrawPath(edge, inner);
                }
            }
            float k = s / 24f;
            float pw = Math.Max(1.55f, 1.95f * k);
            using (Pen pen = new Pen(Color.White, pw))
            {
                pen.LineJoin = LineJoin.Round; pen.StartCap = LineCap.Round; pen.EndCap = LineCap.Round;
                PointF[] box = new PointF[] {
                    new PointF(3.5f * k, 4.5f * k), new PointF(20.5f * k, 4.5f * k), new PointF(20.5f * k, 16.5f * k),
                    new PointF(3.5f * k, 16.5f * k), new PointF(3.5f * k, 4.5f * k) };
                g.DrawLines(pen, box);
                g.DrawLine(pen, 12f * k, 16.5f * k, 12f * k, 20f * k);
                g.DrawLine(pen, 8.5f * k, 20f * k, 15.5f * k, 20f * k);
            }
        }
        return bmp;
    }
}
"@
}
[LoomisIconBuilder]::Make($iconPath)

# ---- 5. Compile ----
if (Test-Path $Out) {
    try { Remove-Item $Out -Force } catch { throw "Could not replace $Out. Close LoomisStream.exe first." }
}
$refs = @("mscorlib.dll", "System.dll", "System.Core.dll", "WindowsBase.dll", "PresentationCore.dll", "PresentationFramework.dll", "System.Xaml.dll") |
    ForEach-Object { "/r:" + (Join-Path $refDir $_) }
$files = Get-ChildItem $src -Filter *.cs | Sort-Object Name | ForEach-Object { $_.FullName }
$cscArgs = @($csc, "-nologo", "-target:winexe", "-langversion:latest", "-optimize+", ("-out:" + $Out), ("-win32icon:" + $iconPath)) + $refs + $resArgs + $files
# PowerShell 5.1 does not quote array arguments for native programs, so build one quoted command line.
$quoted = foreach ($a in $cscArgs) { if ($a -match '[\s"]') { '"' + ($a -replace '"', '\"') + '"' } else { $a } }
$argLine = $quoted -join " "
$soFile = Join-Path $work "csc-out.txt"
$seFile = Join-Path $work "csc-err.txt"
$proc = Start-Process -FilePath "dotnet" -ArgumentList $argLine -NoNewWindow -Wait -PassThru -RedirectStandardOutput $soFile -RedirectStandardError $seFile
if (Test-Path $soFile) { Get-Content $soFile | ForEach-Object { Write-Host $_ } }
if (Test-Path $seFile) { Get-Content $seFile | ForEach-Object { Write-Host $_ } }
if ($proc.ExitCode -ne 0) { throw "Compile failed ($($proc.ExitCode))." }

$info = Get-Item $Out
$sha = (Get-FileHash $Out -Algorithm SHA256).Hash
Write-Host ("built " + $info.FullName + "  " + [Math]::Round($info.Length / 1MB, 1) + " MB (" + $info.Length + " bytes)")
Write-Host ("sha256 " + $sha)