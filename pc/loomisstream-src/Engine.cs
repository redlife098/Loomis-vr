using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

namespace LoomisStream
{
    public enum StreamMode { Usb = 0, Wireless = 1 }

    public enum EnginePhase { Idle, Waiting, Ready, Streaming, Error, Stopped }

    public enum StateTone { Idle, Accent, Attention, Live, Error }

    // Everything the window needs to draw the status card.
    public sealed class EngineState
    {
        public EnginePhase Phase;
        public StateTone Tone;
        public StreamMode Mode;
        public string Title = "";
        public string Detail = "";
        public string EncoderLabel = "";
        public string DeviceName = "";
        public string ClientAddress = "";
        public string LanIp = "";
        public List<string> OtherLanIps = new List<string>();
        public int Port;

        public EngineState Clone()
        {
            var c = (EngineState)MemberwiseClone();
            c.OtherLanIps = new List<string>(OtherLanIps);
            return c;
        }
    }

    public sealed class StreamSettings
    {
        public StreamMode Mode = StreamMode.Usb;
        public int Port = 47777;
        public int Fps = 60;
        public int MaxWidth = 1920;
        public int MaxHeight = 1080;
        public string AverageBitrate = "10M";
        public string MaxBitrate = "16M";
        public string Bufsize = "4M";
        public int Intra = 1;
        public string Encoder = "auto"; // auto = NVIDIA, then Quick Sync, then AMD, then CPU
        public int MonitorIndex = 0;    // 0 = primary monitor
        public bool AllowControl = true; // honor VSC2 mouse/keyboard/scroll/command packets from VR
        public string FfmpegPath = "ffmpeg.exe";
        public string AdbPath = "adb.exe";
        public string BinDir = "";
    }

    // The streaming engine. It owns the network port, waits for the phone, runs ffmpeg and stops
    // everything again. It is the exact logic of pc-stream-usb.ps1 (USB cable) and
    // start-pc-stream.bat (Wi-Fi), with the encoder choice shared by both modes.
    public sealed class StreamEngine
    {
        private readonly StreamSettings _settings;
        private readonly Action<EngineState> _onState;
        private readonly Action<string> _onLog;
        private readonly object _gate = new object();
        private readonly object _statGate = new object();

        private CancellationTokenSource _cts;
        private Task _task;
        private TcpListener _listener;
        private IAsyncResult _pendingAccept;
        private TcpListener _pendingAcceptListener;
        private TcpClient _client;
        private Process _ffmpeg;
        private volatile bool _stopping;

        private long _bytesTotal;
        private long _sampleBytes;
        private long _sampleStamp;
        private long _streamStartStamp;
        private double _smoothedMbps;

        // Longest a write to the phone may stall before the connection is treated as dead (milliseconds).
        private const int SendStallTimeoutMs = 30000;
        private string _activeEncoder = "x264";
        private string _encoderLabel = "";
        // Screen capture method. GPU capture (Windows Desktop Duplication) keeps the CPU free and holds a steady
        // 60 fps; if it cannot start on this PC, the engine switches to the compatible GDI capture and stays there.
        private string _capture = CaptureGpu;
        private string _deviceName = "";
        private string _clientAddress = "";
        private volatile int _monitorIndex = 0;
        private volatile bool _restartRequested;
        private volatile EngineState _state = new EngineState();
        private readonly List<string> _lanOthers = new List<string>();

        public StreamEngine(StreamSettings settings, Action<EngineState> onState, Action<string> onLog)
        {
            _settings = settings;
            _onState = onState;
            _onLog = onLog;
        }

        public EngineState State { get { return _state; } }
        public bool IsRunning { get { return _task != null && !_task.IsCompleted; } }
        public bool IsStreaming { get { return _state.Phase == EnginePhase.Streaming; } }
        public string EncoderLabel { get { return _encoderLabel; } }

        // ---------------- lifecycle ----------------

        public void Start()
        {
            lock (_gate)
            {
                if (_task != null && !_task.IsCompleted) return;
                _stopping = false;
                _bytesTotal = 0;
                _streamStartStamp = 0;
                _deviceName = "";
                _clientAddress = "";
                _encoderLabel = "";
                _cts = new CancellationTokenSource();
                var token = _cts.Token;
                _task = Task.Factory.StartNew(() => Run(token), token, TaskCreationOptions.LongRunning, TaskScheduler.Default);
            }
        }

        public void Stop()
        {
            CancellationTokenSource cts;
            Task task;
            lock (_gate)
            {
                cts = _cts;
                task = _task;
                _stopping = true;
            }
            if (cts != null) { try { cts.Cancel(); } catch { } }
            CloseListener();
            KillFfmpeg();
            KillClient();
            try { if (task != null) task.Wait(3000); } catch { }
        }

        private void CloseListener()
        {
            var l = _listener;
            _listener = null;
            _pendingAccept = null;
            _pendingAcceptListener = null;
            if (l != null) { try { l.Stop(); } catch { } }
        }

        private void KillFfmpeg()
        {
            var p = _ffmpeg;
            if (p == null) return;
            try { if (!p.HasExited) p.Kill(); } catch { }
            try { p.WaitForExit(1500); } catch { }
        }

        private void KillClient()
        {
            var c = _client;
            if (c == null) return;
            try { c.Close(); } catch { }
        }

        // Smooth bitrate in megabits per second; the window calls this four times a second.
        public double SampleMbps()
        {
            long bytes = Interlocked.Read(ref _bytesTotal);
            long now = Stopwatch.GetTimestamp();
            lock (_statGate)
            {
                long dtTicks = now - _sampleStamp;
                long db = bytes - _sampleBytes;
                _sampleBytes = bytes;
                _sampleStamp = now;
                if (dtTicks <= 0) return _smoothedMbps;
                double seconds = (double)dtTicks / Stopwatch.Frequency;
                double instant = db * 8.0 / seconds / 1000000.0;
                if (instant < 0 || instant > 2000) instant = 0;
                _smoothedMbps = _smoothedMbps * 0.55 + instant * 0.45;
                if (_state.Phase != EnginePhase.Streaming) _smoothedMbps = 0;
                return _smoothedMbps;
            }
        }

        public double StreamSeconds()
        {
            long start = Interlocked.Read(ref _streamStartStamp);
            if (start == 0) return 0;
            return (Stopwatch.GetTimestamp() - start) / (double)Stopwatch.Frequency;
        }

        private void ResetStats()
        {
            Interlocked.Exchange(ref _bytesTotal, 0);
            lock (_statGate)
            {
                _sampleBytes = 0;
                _sampleStamp = Stopwatch.GetTimestamp();
                _smoothedMbps = 0;
            }
            Interlocked.Exchange(ref _streamStartStamp, 0);
        }

        // ---------------- state ----------------

        private void Emit(EnginePhase phase, StateTone tone, string title, string detail)
        {
            var st = new EngineState
            {
                Phase = phase,
                Tone = tone,
                Mode = _settings.Mode,
                Title = title ?? "",
                Detail = detail ?? "",
                EncoderLabel = _encoderLabel,
                DeviceName = _deviceName,
                ClientAddress = _clientAddress,
                Port = _settings.Port
            };
            if (_settings.Mode == StreamMode.Wireless)
            {
                var ips = GetLanAddresses();
                if (ips.Count > 0) st.LanIp = ips[0];
                for (int i = 1; i < ips.Count; i++) st.OtherLanIps.Add(ips[i]);
            }
            _state = st;
            try { _onState(st); } catch { }
        }

        private void Log(string message)
        {
            try { _onLog(message); } catch { }
        }

        public static List<string> GetLanAddresses()
        {
            var preferred = new List<string>();
            var others = new List<string>();
            try
            {
                foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up) continue;
                    if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    IPInterfaceProperties props;
                    try { props = ni.GetIPProperties(); } catch { continue; }
                    bool hasGateway = false;
                    try
                    {
                        foreach (var gw in props.GatewayAddresses)
                        {
                            if (gw.Address != null && gw.Address.AddressFamily == AddressFamily.InterNetwork) { hasGateway = true; break; }
                        }
                    }
                    catch { }
                    foreach (var ua in props.UnicastAddresses)
                    {
                        if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                        string ip = ua.Address.ToString();
                        if (ip.StartsWith("127.") || ip.StartsWith("169.254.")) continue;
                        if (hasGateway) { if (!preferred.Contains(ip)) preferred.Add(ip); }
                        else { if (!others.Contains(ip)) others.Add(ip); }
                    }
                }
            }
            catch { }
            var all = new List<string>();
            all.AddRange(preferred);
            foreach (var ip in others) if (!all.Contains(ip)) all.Add(ip);
            return all;
        }

        // ---------------- main loop ----------------

        private void Run(CancellationToken token)
        {
            try
            {
                // Sanity-check the bundled tools before opening the port.
                if (!File.Exists(_settings.FfmpegPath))
                {
                    Emit(EnginePhase.Error, StateTone.Error, "Video engine is missing", "The bundled encoder could not be found. Download LoomisStream.exe again.");
                    Log("ffmpeg not found: " + _settings.FfmpegPath);
                    return;
                }
                if (_settings.Mode == StreamMode.Usb && !File.Exists(_settings.AdbPath))
                {
                    Emit(EnginePhase.Error, StateTone.Error, "USB helper is missing", "The bundled adb could not be found. Download LoomisStream.exe again.");
                    Log("adb not found: " + _settings.AdbPath);
                    return;
                }

                Emit(EnginePhase.Waiting, StateTone.Accent, "Getting things ready", "Choosing the best encoder for this PC\u2026");
                ChooseEncoder(token);
                if (token.IsCancellationRequested) return;

                // Open the port once, for the active mode. Windows lets a second listener share a port
                // that is already open (for example the old script still running or a quick second copy),
                // so check for existing listeners first and report a clear message instead.
                if (IsPortListening(_settings.Port))
                {
                    Log("Could not open port " + _settings.Port + ": another program is already listening on it.");
                    Emit(EnginePhase.Error, StateTone.Error, "Port " + _settings.Port + " is already in use",
                        "Another Loomis Stream window or a PC stream script is still running. Close it, then tap Start Sharing again.");
                    return;
                }
                IPAddress bindAddress = _settings.Mode == StreamMode.Usb ? IPAddress.Loopback : IPAddress.Any;
                TcpListener listener;
                try
                {
                    listener = new TcpListener(bindAddress, _settings.Port);
                    listener.Start();
                    // Background helpers (adb, ffmpeg) must never inherit this socket: a leftover adb server
                    // holding it would keep the port busy after the app closed it.
                    try { Native.MarkHandleNonInheritable(listener.Server.Handle); } catch { }
                }
                catch (Exception ex)
                {
                    Log("Could not open port " + _settings.Port + ": " + ex.Message);
                    Emit(EnginePhase.Error, StateTone.Error, "Port " + _settings.Port + " is already in use",
                        "Another Loomis Stream window is still running. Close it, then tap Start Sharing again.");
                    return;
                }
                _listener = listener;
                _pendingAccept = null;
                _pendingAcceptListener = null;

                if (_settings.Mode == StreamMode.Usb) RunUsb(token);
                else RunWireless(token);
            }
            catch (Exception ex)
            {
                if (!_stopping && !(ex is OperationCanceledException))
                {
                    Log("Stream engine error: " + ex.Message);
                    Emit(EnginePhase.Error, StateTone.Error, "Sharing stopped unexpectedly", ex.Message);
                }
            }
            finally
            {
                KillFfmpeg();
                KillClient();
                CloseListener();
                Interlocked.Exchange(ref _streamStartStamp, 0);
            }
        }

        private static bool IsPortListening(int port)
        {
            try
            {
                foreach (var ep in IPGlobalProperties.GetIPGlobalProperties().GetActiveTcpListeners())
                {
                    if (ep.Port == port) return true;
                }
            }
            catch { }
            return false;
        }

        // ---------------- encoder choice ----------------

        private void ChooseEncoder(CancellationToken token)
        {
            _activeEncoder = "x264";
            _encoderLabel = "CPU (libx264)";
            string want = (_settings.Encoder ?? "auto").Trim().ToLowerInvariant();
            if (want == "nvenc")
            {
                if (TestHwEncoder("nvenc", token)) { _activeEncoder = "nvenc"; _encoderLabel = "NVIDIA NVENC"; }
                else Log("NVIDIA NVENC is not available on this PC; using the CPU encoder instead.");
            }
            else if (want == "qsv")
            {
                if (TestHwEncoder("qsv", token)) { _activeEncoder = "qsv"; _encoderLabel = "Intel Quick Sync"; }
                else Log("Quick Sync is not available on this PC; using the CPU encoder instead.");
            }
            else if (want == "amf")
            {
                if (TestHwEncoder("amf", token)) { _activeEncoder = "amf"; _encoderLabel = "AMD hardware encoder"; }
                else Log("AMD hardware encoding is not available on this PC; using the CPU encoder instead.");
            }
            else if (want != "x264")
            {
                if (TestHwEncoder("nvenc", token)) { _activeEncoder = "nvenc"; _encoderLabel = "NVIDIA NVENC"; }
                else if (token.IsCancellationRequested) return;
                else if (TestHwEncoder("qsv", token)) { _activeEncoder = "qsv"; _encoderLabel = "Intel Quick Sync"; }
                else if (token.IsCancellationRequested) return;
                else if (TestHwEncoder("amf", token)) { _activeEncoder = "amf"; _encoderLabel = "AMD hardware encoder"; }
            }
            if (_activeEncoder == "nvenc") Log("Encoder: NVIDIA NVENC (graphics card) - the CPU stays free for other work.");
            else if (_activeEncoder == "qsv") Log("Encoder: Intel Quick Sync (graphics chip) - the CPU stays free for other work.");
            else if (_activeEncoder == "amf") Log("Encoder: AMD hardware encoder (graphics card) - the CPU stays free for other work.");
            else Log("Encoder: CPU (libx264) - works on every PC.");
        }

        private bool TestHwEncoder(string encName, CancellationToken token)
        {
            if (token.IsCancellationRequested) return false;
            // Same encoder options as the live stream, on a tiny clip so the check is quick.
            var quick = new StreamSettings { AverageBitrate = "4M", MaxBitrate = "4M", Bufsize = "1M" };
            var probeArgs = new List<string>
            {
                "-hide_banner", "-nostdin", "-loglevel", "error",
                "-f", "lavfi", "-i", "color=c=black:s=640x360:r=30", "-frames:v", "10"
            };
            probeArgs.AddRange(EncoderOptions(encName, _settings.Fps, quick));
            probeArgs.AddRange(new[] { "-f", "null", "-" });
            string args = JoinArgs(probeArgs);
            try
            {
                var psi = NewProcessStart(_settings.FfmpegPath, args, _settings.BinDir);
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
                using (var p = Process.Start(psi))
                {
                    if (p == null) return false;
                    try { p.StandardOutput.ReadToEndAsync(); p.StandardError.ReadToEndAsync(); } catch { }
                    var sw = Stopwatch.StartNew();
                    while (!p.WaitForExit(50))
                    {
                        if (token.IsCancellationRequested || sw.ElapsedMilliseconds > 20000)
                        {
                            try { p.Kill(); } catch { }
                            return false;
                        }
                    }
                    return p.ExitCode == 0;
                }
            }
            catch { return false; }
        }

        // ---------------- ffmpeg arguments (same as the scripts) ----------------

        public static void GetOutputSize(StreamSettings s, out int outW, out int outH)
        {
            MonitorRect m = RemoteInput.GetMonitor(s.MonitorIndex);
            int sw = m.Width;
            int sh = m.Height;
            double scale = Math.Min(Math.Min((double)s.MaxWidth / sw, (double)s.MaxHeight / sh), 1.0);
            outW = 2 * (int)Math.Floor(sw * scale / 2.0);
            outH = 2 * (int)Math.Floor(sh * scale / 2.0);
            if (outW < 2) outW = 2;
            if (outH < 2) outH = 2;
        }

        // Everything from "-c:v" up to (but not including) the output options. The live stream, the
        // start-up speed test and the quick availability check all use these exact options, so the
        // speed test measures the encoder settings the stream will really run with.
        internal static List<string> EncoderOptions(string enc, int fps, StreamSettings s)
        {
            string fpsText = fps.ToString(CultureInfo.InvariantCulture);
            var rate = new[] { "-b:v", s.AverageBitrate, "-maxrate", s.MaxBitrate, "-bufsize", s.Bufsize };
            var o = new List<string>();
            if (enc == "qsv")
            {
                o.AddRange(new[] { "-c:v", "h264_qsv", "-preset", "veryfast", "-look_ahead", "0", "-async_depth", "1", "-bf", "0", "-profile:v", "main", "-g", fpsText });
                o.AddRange(rate);
            }
            else if (enc == "nvenc")
            {
                o.AddRange(new[] { "-c:v", "h264_nvenc", "-preset", "p1", "-tune", "ull", "-rc", "vbr", "-zerolatency", "1", "-delay", "0", "-bf", "0", "-profile:v", "main", "-g", fpsText });
                o.AddRange(rate);
            }
            else if (enc == "amf")
            {
                o.AddRange(new[] { "-c:v", "h264_amf", "-usage", "lowlatency", "-quality", "speed", "-rc", "vbr_peak", "-profile:v", "main", "-g", fpsText, "-bf", "0", "-aud", "0" });
                o.AddRange(rate);
            }
            else
            {
                string x264 = "repeat-headers=1:sliced-threads=1:sync-lookahead=0:rc-lookahead=0:vbv-init=0.5";
                o.AddRange(new[] { "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-profile:v", "baseline", "-pix_fmt", "yuv420p" });
                o.AddRange(rate);
                if (s.Intra == 1) x264 += ":intra-refresh=1:keyint=" + fpsText;
                else o.AddRange(new[] { "-g", fpsText, "-keyint_min", fpsText });
                o.AddRange(new[] { "-bf", "0", "-x264-params", x264 });
            }
            return o;
        }

        // Capture methods.
        public const string CaptureGpu = "ddagrab"; // GPU desktop capture (Windows Desktop Duplication, Direct3D 11)
        public const string CaptureGdi = "gdigrab"; // compatible GDI capture, used when GPU capture cannot start

        public static string CaptureName(string capture)
        {
            return capture == CaptureGpu ? "GPU capture" : "compatible capture";
        }

        public static List<string> GetFfmpegArgs(StreamSettings s, string enc, int fps, int outW, int outH)
        {
            return GetFfmpegArgs(s, enc, fps, outW, outH, CaptureGpu);
        }

        // The live capture command: screen -> scale/convert -> encoder -> H.264 on stdout.
        public static List<string> GetFfmpegArgs(StreamSettings s, string enc, int fps, int outW, int outH, string capture)
        {
            string fpsText = fps.ToString(CultureInfo.InvariantCulture);
            // Final size: the screen scaled down to the chosen stream size (never up), with even dimensions.
            string scaleChain = "scale=w='min(iw," + outW + ")':h='min(ih," + outH + ")':force_original_aspect_ratio=decrease:flags=fast_bilinear,scale=trunc(iw/2)*2:trunc(ih/2)*2";
            // Hardware encoders take nv12 frames straight from the converter; the CPU encoder wants yuv420p (set below).
            bool hardware = enc == "qsv" || enc == "nvenc" || enc == "amf";
            var a = new List<string> { "-hide_banner", "-loglevel", "warning", "-nostdin" };
            if (capture == CaptureGdi)
            {
                // Compatible mode: GDI screen grabbing scoped to the selected monitor rect.
                MonitorRect mon = RemoteInput.GetMonitor(s.MonitorIndex);
                a.AddRange(new[]
                {
                    "-fflags", "nobuffer", "-flags", "low_delay",
                    "-f", "gdigrab", "-framerate", fpsText, "-draw_mouse", "1",
                    "-offset_x", mon.Left.ToString(CultureInfo.InvariantCulture),
                    "-offset_y", mon.Top.ToString(CultureInfo.InvariantCulture),
                    "-video_size", mon.Width.ToString(CultureInfo.InvariantCulture) + "x" + mon.Height.ToString(CultureInfo.InvariantCulture),
                    "-i", "desktop"
                });
                a.AddRange(new[] { "-vf", hardware ? scaleChain + ",format=nv12" : scaleChain });
            }
            else
            {
                // GPU mode: Desktop Duplication for the selected monitor index.
                int idx = Math.Max(0, s.MonitorIndex);
                a.AddRange(new[] { "-f", "lavfi", "-i", "ddagrab=output_idx=" + idx.ToString(CultureInfo.InvariantCulture) + ":framerate=" + fpsText + ":draw_mouse=1" });
                a.AddRange(new[] { "-vf", hardware ? "hwdownload,format=bgra," + scaleChain + ",format=nv12" : "hwdownload,format=bgra," + scaleChain });
            }
            a.AddRange(EncoderOptions(enc, fps, s));
            a.AddRange(new[] { "-flush_packets", "1", "-f", "h264", "pipe:1" });
            return a;
        }

        public static string QuoteArg(string arg)
        {
            if (arg == null) return "\"\"";
            bool need = arg.Length == 0;
            foreach (char c in arg) { if (char.IsWhiteSpace(c) || c == '"') { need = true; break; } }
            if (!need) return arg;
            var sb = new StringBuilder();
            sb.Append('"');
            int backslashes = 0;
            foreach (char c in arg)
            {
                if (c == '\\') backslashes++;
                else if (c == '"') { sb.Append('\\', backslashes * 2 + 1); sb.Append('"'); backslashes = 0; }
                else { if (backslashes > 0) { sb.Append('\\', backslashes); backslashes = 0; } sb.Append(c); }
            }
            if (backslashes > 0) sb.Append('\\', backslashes * 2);
            sb.Append('"');
            return sb.ToString();
        }

        public static string JoinArgs(IEnumerable<string> args)
        {
            var sb = new StringBuilder();
            foreach (var a in args)
            {
                if (sb.Length > 0) sb.Append(' ');
                sb.Append(QuoteArg(a));
            }
            return sb.ToString();
        }

        internal static ProcessStartInfo NewProcessStart(string file, string args, string workDir)
        {
            var psi = new ProcessStartInfo(file, args);
            psi.UseShellExecute = false;
            psi.CreateNoWindow = true;
            if (!string.IsNullOrEmpty(workDir) && Directory.Exists(workDir)) psi.WorkingDirectory = workDir;
            return psi;
        }

        // ---------------- adb helpers (USB cable mode only) ----------------

        private string InvokeAdb(params string[] adbArgs)
        {
            try
            {
                var psi = NewProcessStart(args: null, file: _settings.AdbPath, argsList: adbArgs, workDir: _settings.BinDir);
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
                using (var p = Process.Start(psi))
                {
                    if (p == null) return "";
                    var outTask = p.StandardOutput.ReadToEndAsync();
                    try { p.StandardError.ReadToEndAsync(); } catch { }
                    if (!p.WaitForExit(8000))
                    {
                        try { p.Kill(); } catch { }
                        return "";
                    }
                    try { return outTask.Result; } catch { return ""; }
                }
            }
            catch { return ""; }
        }

        private static ProcessStartInfo NewProcessStart(string file, string args, string[] argsList, string workDir)
        {
            string line = argsList != null ? JoinArgs(argsList) : args;
            return NewProcessStart(file, line, workDir);
        }

        // True only when a phone is connected with a USB cable and has allowed USB debugging.
        private bool TestPhone()
        {
            return Regex.IsMatch(InvokeAdb("-d", "get-state"), @"(?m)^\s*device\s*$");
        }

        // (Re)creates the tunnel on the USB device: phone's localhost:Port -> this PC's localhost:Port.
        private bool SetUsbTunnel()
        {
            InvokeAdb("-d", "reverse", "tcp:" + _settings.Port, "tcp:" + _settings.Port);
            string list = InvokeAdb("-d", "reverse", "--list");
            return Regex.IsMatch(list, @"tcp:" + _settings.Port + @"\s+tcp:" + _settings.Port);
        }

        // "none", "unauthorized", "offline", "multiple", "other" or "device" (ready).
        private string GetUsbState()
        {
            string output = InvokeAdb("devices");
            var found = new List<string>();
            foreach (var raw in Regex.Split(output, @"\r?\n"))
            {
                string line = raw.Trim();
                if (line.Length == 0) continue;
                var m = Regex.Match(line, @"^(\S+)\s+(device|unauthorized|offline|authorizing|no permissions|recovery|sideload|bootloader)\s*$");
                if (!m.Success) continue;
                string serial = m.Groups[1].Value;
                if (serial.Contains(":") || serial.StartsWith("emulator-", StringComparison.OrdinalIgnoreCase)) continue;
                found.Add(m.Groups[2].Value);
            }
            if (found.Count == 0) return "none";
            if (found.Count > 1) return "multiple";
            if (found[0] == "device") return "device";
            if (found[0] == "unauthorized") return "unauthorized";
            if (found[0] == "offline") return "offline";
            return "other";
        }

        private string QueryDeviceName()
        {
            string model = (InvokeAdb("-d", "shell", "getprop", "ro.product.model") ?? "").Trim();
            if (model.Length == 0) return "USB device";
            return model;
        }

        // ---------------- USB cable mode ----------------

        private void RunUsb(CancellationToken token)
        {
            // Start the adb background program once; the phone's permission prompt appears when it is plugged in.
            InvokeAdb("start-server");
            if (token.IsCancellationRequested) return;

            bool phoneReady = false;
            string seenState = "";
            bool tunnelWarned = false;
            bool cableJustLost = false;
            _clientAddress = "USB cable";

            Emit(EnginePhase.Waiting, StateTone.Accent, "Waiting for your phone", "Plug it in with a USB cable, unlock it, and allow USB debugging.");
            Log("USB mode: listening on 127.0.0.1:" + _settings.Port + " only (traffic stays on the cable).");

            while (!token.IsCancellationRequested)
            {
                if (!phoneReady)
                {
                    if (!TestPhone())
                    {
                        if (token.IsCancellationRequested) break;
                        string st = GetUsbState();
                        if (st != seenState)
                        {
                            seenState = st;
                            if (st == "none")
                            {
                                if (cableJustLost)
                                    Emit(EnginePhase.Waiting, StateTone.Attention, "Waiting for your phone", "Cable unplugged. Plug it back in \u2014 Loomis reconnects by itself.");
                                else
                                    Emit(EnginePhase.Waiting, StateTone.Accent, "Waiting for your phone", "Plug it in with a USB cable (not charge-only), unlock it, and allow USB debugging.");
                                Log("No phone found over USB yet.");
                            }
                            else if (st == "unauthorized")
                            {
                                Emit(EnginePhase.Waiting, StateTone.Attention, "Allow USB debugging", "Unlock your phone and tap Allow on the \u201cAllow USB debugging?\u201d prompt. Tick \u201cAlways allow from this computer\u201d.");
                                Log("Phone found, but this PC is not allowed yet: unlock the phone and tap Allow.");
                            }
                            else if (st == "offline")
                            {
                                Emit(EnginePhase.Waiting, StateTone.Attention, "Phone is offline", "Unplug the USB cable and plug it back in.");
                                Log("Phone is shown as offline: unplug the USB cable and plug it in again.");
                            }
                            else if (st == "multiple")
                            {
                                Emit(EnginePhase.Waiting, StateTone.Attention, "More than one device connected", "Unplug the other devices and plug your phone in again.");
                                Log("More than one USB device is connected to adb.");
                            }
                            else if (st == "other")
                            {
                                Emit(EnginePhase.Waiting, StateTone.Attention, "Phone not ready yet", "Check your phone screen for a USB debugging prompt and tap Allow.");
                                Log("Phone found, but it is not ready for USB debugging yet.");
                            }
                        }
                        cableJustLost = false;
                        if (token.WaitHandle.WaitOne(600)) break;
                        continue;
                    }

                    if (!SetUsbTunnel())
                    {
                        if (token.IsCancellationRequested) break;
                        if (!tunnelWarned)
                        {
                            tunnelWarned = true;
                            Emit(EnginePhase.Waiting, StateTone.Attention, "Couldn\u2019t open the USB tunnel", "Phone is connected, but adb could not create the USB bridge. Update Android Platform Tools on the PC or try another USB port.");
                            Log("Phone is connected, but adb could not create the USB tunnel (adb reverse).");
                        }
                        if (token.WaitHandle.WaitOne(1400)) break;
                        continue;
                    }

                    tunnelWarned = false;
                    seenState = "";
                    cableJustLost = false;
                    phoneReady = true;
                    _deviceName = QueryDeviceName();
                    Emit(EnginePhase.Ready, StateTone.Accent, "Phone connected over USB", "Open the PC screen in Loomis \u2014 the address must be \u201cusb\u201d.");
                    Log("Phone connected over USB (" + _deviceName + "). Open the PC screen in Loomis (address: usb).");
                }
                else if (!TestPhone())
                {
                    phoneReady = false;
                    cableJustLost = true;
                    Emit(EnginePhase.Waiting, StateTone.Attention, "USB connection lost", "Plug the cable back in \u2014 Loomis reconnects by itself.");
                    Log("USB connection lost. Waiting for the phone again ...");
                    continue;
                }

                TcpClient client = null;
                if (WaitForClient(_listener, 1000, token, out client))
                {
                    // No phone tried to connect during this second: loop round to check the cable again.
                    if (client == null) continue;
                    try
                    {
                        RunStream(client, token, out cableJustLost);
                    }
                    finally
                    {
                        CloseClientQuietly(client);
                        _client = null;
                    }
                    if (token.IsCancellationRequested) break;

                    if (cableJustLost || !TestPhone())
                    {
                        phoneReady = false;
                        cableJustLost = true;
                        Emit(EnginePhase.Waiting, StateTone.Attention, "USB connection lost", "Plug the cable back in \u2014 Loomis reconnects by itself.");
                        Log("USB connection lost. Waiting for the phone again ...");
                    }
                    else
                    {
                        Emit(EnginePhase.Ready, StateTone.Accent, "Phone connected over USB", "Open the PC screen in Loomis \u2014 the address must be \u201cusb\u201d.");
                        Log("Phone disconnected. Waiting for the next connection...");
                    }
                    if (token.WaitHandle.WaitOne(500)) break;
                }
            }
        }

        // ---------------- Wi-Fi mode ----------------

        private void RunWireless(CancellationToken token)
        {
            _clientAddress = "";
            var ips = GetLanAddresses();
            string ip = ips.Count > 0 ? ips[0] : "";
            if (ip.Length > 0)
            {
                string address = ip + ":" + _settings.Port;
                Emit(EnginePhase.Waiting, StateTone.Accent, "Waiting for your phone", "On the same Wi-Fi, open Loomis \u2192 PC screen and type " + address + " (IP address and port).");
                Log("Wi-Fi mode: waiting on port " + _settings.Port + ". On the phone, type " + address + " in the PC screen card.");
            }
            else
            {
                Emit(EnginePhase.Waiting, StateTone.Attention, "No Wi-Fi connection found", "Connect this PC to Wi-Fi (or a router), then restart sharing. You can also use a USB cable.");
                Log("No network address found - is Wi-Fi connected?");
            }

            while (!token.IsCancellationRequested)
            {
                TcpClient client;
                if (!WaitForClient(_listener, Timeout.Infinite, token, out client)) break;
                if (client == null) break;
                try
                {
                    RunStream(client, token, out _);
                }
                finally
                {
                    CloseClientQuietly(client);
                    _client = null;
                }
                if (token.IsCancellationRequested) break;

                Emit(EnginePhase.Waiting, StateTone.Accent, "Waiting for your phone", ip.Length > 0
                    ? "Phone disconnected. Open the PC screen in Loomis to reconnect \u2014 type " + ip + ":" + _settings.Port + " again."
                    : "Connect this PC to Wi-Fi, then open the PC screen in Loomis.");
                Log("Phone disconnected. Waiting for the next connection...");
                if (token.WaitHandle.WaitOne(800)) break;
            }
        }

        // Waits up to timeoutMs for a phone connection. One accept stays pending across timeouts so
        // a phone that connects at any moment is picked up. Returns false when stopping or when the
        // listener was closed; client is null on a plain timeout.
        private bool WaitForClient(TcpListener listener, int timeoutMs, CancellationToken token, out TcpClient client)
        {
            client = null;
            if (listener == null) return false;
            try
            {
                if (_pendingAccept == null || !ReferenceEquals(_pendingAcceptListener, listener))
                {
                    _pendingAccept = listener.BeginAcceptTcpClient(null, null);
                    _pendingAcceptListener = listener;
                }
                var ar = _pendingAccept;
                var sw = Stopwatch.StartNew();
                while (true)
                {
                    if (token.IsCancellationRequested) return false;
                    if (ar.AsyncWaitHandle.WaitOne(20))
                    {
                        if (!ReferenceEquals(_pendingAccept, ar)) return false;
                        _pendingAccept = null;
                        _pendingAcceptListener = null;
                        try { client = listener.EndAcceptTcpClient(ar); } catch { return false; }
                        try { if (client != null) Native.MarkHandleNonInheritable(client.Client.Handle); } catch { }
                        return true;
                    }
                    if (timeoutMs != Timeout.Infinite && sw.ElapsedMilliseconds >= timeoutMs) return true;
                }
            }
            catch
            {
                return false;
            }
        }

        private void CloseClientQuietly(TcpClient client)
        {
            if (client == null) return;
            try { client.Close(); } catch { }
        }

        // ---------------- one connection: ffmpeg -> phone ----------------

        private void RunStream(TcpClient client, CancellationToken token, out bool usbLost)
        {
            usbLost = false;
            bool usbMode = _settings.Mode == StreamMode.Usb;
            _client = client;
            try { client.NoDelay = true; } catch { }
            // A Wi-Fi hiccup can stall the phone for a few seconds without the connection being dead. Only
            // stop waiting after this long without the socket accepting a single byte; a phone that really
            // went away is also dropped by TCP itself, usually sooner. A 5 second limit turned short
            // stalls into "Phone disconnected" in the middle of a perfectly good stream.
            try { client.SendTimeout = SendStallTimeoutMs; } catch { }
            _clientAddress = usbMode ? "USB cable" : FormatClient(client);
            _bytesTotal = 0;
            Interlocked.Exchange(ref _streamStartStamp, 0);

            NetworkStream net = null;
            try { net = client.GetStream(); } catch { }
            if (net == null)
            {
                Log("The phone connection closed before the stream started.");
                return;
            }

            // Detect protocol hello ("VSC1" = view-only legacy, "VSC2" = bidirectional input/commands).
            bool interactive = false;
            try
            {
                client.ReceiveTimeout = 600;
                var hello = new byte[4];
                int got = 0;
                while (got < 4)
                {
                    int r = net.Read(hello, got, 4 - got);
                    if (r <= 0) break;
                    got += r;
                }
                if (got == 4 && hello[0] == (byte)'V' && hello[1] == (byte)'S' && hello[2] == (byte)'C' && hello[3] == (byte)'2')
                {
                    interactive = true;
                }
            }
            catch { }
            try { client.ReceiveTimeout = 0; } catch { }

            _monitorIndex = _settings.MonitorIndex;
            _restartRequested = false;
            var ctrlStop = new CancellationTokenSource();
            Thread ctrlThread = null;
            if (interactive)
            {
                Log("Interactive VR control enabled (VSC2, monitor " + (_monitorIndex + 1) + ", remote input " + (_settings.AllowControl ? "ON" : "OFF") + ").");
                ctrlThread = StartControlReader(net, ctrlStop.Token);
            }

            try
            {
                ResetStats();
                bool streamOpen = true;
                while (streamOpen && !token.IsCancellationRequested)
                {
                    _restartRequested = false;
                    _settings.MonitorIndex = _monitorIndex;
                    int outW, outH;
                    GetOutputSize(_settings, out outW, out outH);

                    var plans = new List<string[]>();
                    plans.Add(new[] { _capture, _activeEncoder });
                    if (_capture == CaptureGpu) plans.Add(new[] { CaptureGdi, _activeEncoder });
                    if (_activeEncoder != "x264") plans.Add(new[] { CaptureGdi, "x264" });

                    bool reconfigured = false;
                    for (int attempt = 0; attempt < plans.Count; attempt++)
                    {
                        if (token.IsCancellationRequested) { streamOpen = false; break; }
                        string capture = plans[attempt][0];
                        string enc = plans[attempt][1];
                        string encLabel = enc == _activeEncoder ? _encoderLabel : EncoderProbe.LabelForKey(enc);
                        Emit(EnginePhase.Streaming, StateTone.Live, usbMode ? "Live over USB cable" : "Live over Wi-Fi",
                            usbMode ? ("Streaming to " + (string.IsNullOrEmpty(_deviceName) ? "your phone" : _deviceName) + " (Monitor " + (_monitorIndex + 1) + ").")
                                    : ("Streaming to " + _clientAddress + " (Monitor " + (_monitorIndex + 1) + ")."));
                        string args = JoinArgs(GetFfmpegArgs(_settings, enc, _settings.Fps, outW, outH, capture));
                        Log("Starting capture: M" + (_monitorIndex + 1) + " " + outW + "x" + outH + " @ " + _settings.Fps + " fps, " + _settings.AverageBitrate + " avg / " + _settings.MaxBitrate + " peak (" + encLabel + ", " + CaptureName(capture) + ").");

                        Process proc = null;
                        bool phoneGone = false;
                        long sent = 0;
                        bool firstFrame = false;
                        string[] firstError = new string[1];
                        try
                        {
                            var psi = NewProcessStart(_settings.FfmpegPath, args, _settings.BinDir);
                            psi.RedirectStandardOutput = true;
                            psi.RedirectStandardError = true;
                            proc = new Process { StartInfo = psi };
                            proc.ErrorDataReceived += (s, e) =>
                            {
                                if (string.IsNullOrEmpty(e.Data)) return;
                                string line = e.Data.Trim();
                                if (line.Length == 0) return;
                                if (firstError[0] == null) firstError[0] = line;
                                Log("ffmpeg: " + line);
                            };
                            proc.Start();
                            _ffmpeg = proc;
                            proc.BeginErrorReadLine();

                            var src = proc.StandardOutput.BaseStream;
                            var buf = new byte[65536];
                            var check = Stopwatch.StartNew();
                            while (!token.IsCancellationRequested && !_restartRequested)
                            {
                                int n = src.Read(buf, 0, buf.Length);
                                if (n <= 0) break;
                                if (!firstFrame)
                                {
                                    firstFrame = true;
                                    Interlocked.Exchange(ref _streamStartStamp, Stopwatch.GetTimestamp());
                                    Log("First frame arrived.");
                                }
                                net.Write(buf, 0, n);
                                sent += n;
                                Interlocked.Add(ref _bytesTotal, n);
                                if (usbMode && check.ElapsedMilliseconds >= 1000)
                                {
                                    if (!TestPhone()) { phoneGone = true; usbLost = true; break; }
                                    check.Restart();
                                }
                            }
                        }
                        catch (Exception ex)
                        {
                            if (!token.IsCancellationRequested && !_stopping && !_restartRequested)
                            {
                                phoneGone = true;
                                if (!(ex is IOException) && !(ex is SocketException)) Log("Stream error: " + ex.Message);
                            }
                        }
                        finally
                        {
                            if (proc != null)
                            {
                                try { if (!proc.HasExited) proc.Kill(); } catch { }
                                try { proc.WaitForExit(2000); } catch { }
                            }
                            _ffmpeg = null;
                        }

                        if (_restartRequested && !phoneGone && !token.IsCancellationRequested)
                        {
                            reconfigured = true;
                            break;
                        }

                        bool badExit = true;
                        if (proc != null)
                        {
                            try { badExit = !proc.HasExited || proc.ExitCode != 0; } catch { badExit = true; }
                            try { proc.Dispose(); } catch { }
                        }

                        if (firstFrame) Log("Stream ended. Sent " + (sent / 1048576.0).ToString("0.0", CultureInfo.InvariantCulture) + " MB.");
                        bool didNotStart = !phoneGone && sent == 0 && badExit && !token.IsCancellationRequested;
                        if (!didNotStart) { streamOpen = false; break; }
                        if (capture == CaptureGpu)
                        {
                            _capture = CaptureGdi;
                            string why = firstError[0] == null ? "" : " (" + firstError[0] + ")";
                            Log("GPU screen capture could not start on this PC" + why + "; using the compatible capture method instead.");
                            continue;
                        }
                        if (enc != "x264")
                        {
                            _activeEncoder = "x264";
                            _encoderLabel = "CPU (libx264)";
                            Log("Hardware encoding stopped before the first frame; using the CPU encoder instead ...");
                            continue;
                        }
                        streamOpen = false;
                        break;
                    }
                    if (!reconfigured) break;
                }
            }
            finally
            {
                try { ctrlStop.Cancel(); } catch { }
                try { ctrlStop.Dispose(); } catch { }
                lock (_statGate) { _smoothedMbps = 0; }
                Interlocked.Exchange(ref _streamStartStamp, 0);
            }
        }

        private static bool ReadExact(Stream s, byte[] buf, int count)
        {
            int off = 0;
            while (off < count)
            {
                int n = s.Read(buf, off, count - off);
                if (n <= 0) return false;
                off += n;
            }
            return true;
        }

        private static int ReadU16BE(byte[] b, int off) { return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff); }
        private static int ReadI16BE(byte[] b, int off) { return (short)ReadU16BE(b, off); }

        private Thread StartControlReader(NetworkStream net, CancellationToken stopToken)
        {
            var t = new Thread(() =>
            {
                var hdr = new byte[4];
                try
                {
                    while (!stopToken.IsCancellationRequested)
                    {
                        if (!ReadExact(net, hdr, 4)) break;
                        if (hdr[0] != 0x4C) continue;
                        byte type = hdr[1];
                        int len = ReadU16BE(hdr, 2);
                        if (len > 256) break;
                        var payload = new byte[len];
                        if (len > 0 && !ReadExact(net, payload, len)) break;
                        HandleControlPacket(type, payload);
                    }
                }
                catch { }
            });
            t.IsBackground = true;
            t.Name = "loomis-ctrl-rx";
            t.Start();
            return t;
        }

        private void HandleControlPacket(byte type, byte[] p)
        {
            switch (type)
            {
                case 0x01: // MouseMove (u16 u, u16 v)
                    if (_settings.AllowControl && p.Length == 4)
                        RemoteInput.MoveMouse(_monitorIndex, ReadU16BE(p, 0) / 65535.0, ReadU16BE(p, 2) / 65535.0);
                    break;
                case 0x02: // MouseButton (u8 btn, u8 down, u16 u, u16 v)
                    if (_settings.AllowControl && p.Length == 6)
                        RemoteInput.MouseButton(_monitorIndex, p[0], p[1] != 0, ReadU16BE(p, 2) / 65535.0, ReadU16BE(p, 4) / 65535.0);
                    break;
                case 0x03: // MouseScroll (i16 dx, i16 dy, u16 u, u16 v)
                    if (_settings.AllowControl && p.Length == 8)
                        RemoteInput.MouseScroll(_monitorIndex, ReadI16BE(p, 0), ReadI16BE(p, 2), ReadU16BE(p, 4) / 65535.0, ReadU16BE(p, 6) / 65535.0);
                    break;
                case 0x04: // KeyEvent (u8 down, u16 androidKeyCode, u16 metaState)
                    if (_settings.AllowControl && p.Length == 5)
                        RemoteInput.SendAndroidKey(p[0] != 0, ReadU16BE(p, 1), ReadU16BE(p, 3));
                    break;
                case 0x05: // ControlCmd
                    if (p.Length < 1) break;
                    byte cmd = p[0];
                    if (cmd == 0x01 && p.Length >= 2)
                    {
                        var mons = RemoteInput.GetMonitors();
                        int req = p[1];
                        int next = (req == 255) ? (_monitorIndex + 1) % Math.Max(1, mons.Count) : Math.Max(0, Math.Min(mons.Count - 1, req));
                        if (next != _monitorIndex)
                        {
                            _monitorIndex = next;
                            _settings.MonitorIndex = next;
                            Log("VR switched stream to monitor " + (next + 1) + " of " + mons.Count + ".");
                            _restartRequested = true;
                            KillFfmpeg();
                        }
                    }
                    else if (cmd == 0x02 && p.Length >= 10)
                    {
                        _settings.Fps = Math.Max(15, Math.Min(60, (int)p[1]));
                        _settings.MaxWidth = Math.Max(640, Math.Min(3840, ReadU16BE(p, 2)));
                        _settings.MaxHeight = Math.Max(360, Math.Min(2160, ReadU16BE(p, 4)));
                        double avgM = Math.Max(1.0, ReadU16BE(p, 6) / 10.0);
                        double maxM = Math.Max(avgM, ReadU16BE(p, 8) / 10.0);
                        _settings.AverageBitrate = Math.Round(avgM * 1000).ToString(CultureInfo.InvariantCulture) + "K";
                        _settings.MaxBitrate = Math.Round(maxM * 1000).ToString(CultureInfo.InvariantCulture) + "K";
                        _settings.Bufsize = Math.Round(Math.Max(1.0, maxM * 0.3) * 1000).ToString(CultureInfo.InvariantCulture) + "K";
                        Log("VR updated quality: " + _settings.MaxWidth + "x" + _settings.MaxHeight + " @ " + _settings.Fps + " fps, " + _settings.AverageBitrate + "/" + _settings.MaxBitrate + ".");
                        _restartRequested = true;
                        KillFfmpeg();
                    }
                    else if (cmd == 0x03)
                    {
                        Log("VR requested fresh keyframe.");
                        _restartRequested = true;
                        KillFfmpeg();
                    }
                    break;
            }
        }

        private static string FormatClient(TcpClient client)
        {
            try
            {
                var ep = client.Client.RemoteEndPoint as IPEndPoint;
                if (ep == null) return "your phone";
                string ip = ep.Address.ToString();
                if (ip.StartsWith("::ffff:")) ip = ip.Substring(7);
                if (ip == "::1" || ip == "127.0.0.1") return "this PC (127.0.0.1)";
                return "your phone at " + ip;
            }
            catch { return "your phone"; }
        }
    }

    // Result of the start-up test for one encoder.
    public sealed class EncoderScore
    {
        public string Key = "";    // nvenc, qsv, amf or x264
        public string Label = "";  // NVIDIA NVENC, Intel Quick Sync, AMD hardware encoder, CPU (libx264)
        public bool Works;
        public double Fps;         // measured encoding speed; 0 when it did not work
        public double CpuCores;    // average processor cores busy while encoding (1.0 = one core fully used); 0 if unknown
        public string Note = "";   // short reason when it did not work

        public bool Hardware { get { return Key != "x264"; } }

        // CPU work spent on every encoded frame (milliseconds of one core busy). Lower is more efficient.
        public double CpuMsPerFrame { get { return Works && Fps > 0 && CpuCores > 0 ? CpuCores * 1000.0 / Fps : 0; } }

        // CPU cores this encoder would keep busy while streaming at the 60 fps target.
        public double StreamCores { get { return Works && Fps > 0 && CpuCores > 0 ? CpuCores * EncoderProbe.ProbeFps / Fps : 0; } }
    }

    public sealed class EncoderReport
    {
        public readonly List<EncoderScore> Trials = new List<EncoderScore>();
        public EncoderScore Best;  // null when no encoder worked (or the test was cancelled)
        public bool Cancelled;

        public EncoderScore Find(string key)
        {
            foreach (var t in Trials) if (t.Key == key) return t;
            return null;
        }
    }

    // Tests every encoder on this PC when Loomis Stream opens: each one encodes the same short
    // 1080p clip with the same options the live stream uses. Two things are measured: the real
    // encoding speed and the processor time the encoder uses while doing it. Auto then chooses
    // for efficiency, not raw speed: an encoder has to hold at least 1.5x the 60 fps target so
    // 60 fps never stutters, and among those the one with the lowest CPU cost per frame wins
    // (a close call within 10% on CPU goes to the faster one for extra headroom). Nothing here
    // touches the network or the phone.
    public static class EncoderProbe
    {
        public const int ProbeFrames = 120;   // 2 seconds of 60 fps video
        public const int ProbeFps = 60;
        public const double MinHeadroom = 1.5; // keep up with 1.5x the target frame rate so 60 fps never stutters
        public const double MinFps = ProbeFps * MinHeadroom;
        private const int TimeoutMs = 10000;  // an encoder slower than 12 fps cannot stream 1080p anyway
        private const double MinCpuCores = 0.05; // below this the CPU reading is just noise

        public static string LabelForKey(string key)
        {
            if (key == "nvenc") return "NVIDIA NVENC";
            if (key == "qsv") return "Intel Quick Sync";
            if (key == "amf") return "AMD hardware encoder";
            return "CPU (libx264)";
        }

        public static string SpeedText(EncoderScore t)
        {
            return t.Fps.ToString("0", CultureInfo.InvariantCulture) + " fps";
        }

        private static string Num(double v, string format)
        {
            return v.ToString(format, CultureInfo.InvariantCulture);
        }

        // "3.0x the 60 fps target"
        public static string HeadroomText(EncoderScore t)
        {
            return Num(t.Fps / ProbeFps, "0.0") + "x the 60 fps target";
        }

        // "about 0.3 CPU cores at 60 fps (4.8 ms of CPU per frame)"
        public static string CostText(EncoderScore t)
        {
            if (t.CpuCores < MinCpuCores || t.Fps <= 0) return "CPU load could not be measured";
            return "about " + Num(t.StreamCores, "0.0") + " CPU cores at 60 fps (" + Num(t.CpuMsPerFrame, "0.0") + " ms of CPU per frame)";
        }

        public static bool IsCapable(EncoderScore t)
        {
            return t != null && t.Works && t.Fps >= MinFps;
        }

        // One line for the Activity log while the test is running.
        public static string Describe(EncoderScore t)
        {
            if (t.Works)
            {
                string cpu = t.CpuCores >= MinCpuCores ? " using " + Num(t.CpuCores, "0.0") + " CPU cores while tested" : "";
                return "Encoder test: " + t.Label + " works - " + SpeedText(t) + " at 1080p" + cpu + ".";
            }
            string why = string.IsNullOrEmpty(t.Note) ? "" : " (" + t.Note + ")";
            return "Encoder test: " + t.Label + " is not available on this PC" + why + ".";
        }

        // First summary line: who won and why.
        public static string BestLine(EncoderReport report)
        {
            if (report == null || report.Best == null) return "Encoder test found no working encoder; Auto will try again when sharing starts.";
            EncoderScore b = report.Best;
            if (!IsCapable(b))
                return "Encoder test finished: no working encoder reached " + Num(MinFps, "0") + " fps at 1080p, so Auto will use the fastest one, " + b.Label + " (" + SpeedText(b) + ").";
            bool leastCpu = true;
            foreach (EncoderScore t in report.Trials)
            {
                if (t == b || !IsCapable(t)) continue;
                if (b.CpuCores >= MinCpuCores && t.CpuCores >= MinCpuCores && t.CpuMsPerFrame < b.CpuMsPerFrame * 0.90) { leastCpu = false; break; }
            }
            string why = leastCpu
                ? "It had the least CPU cost per frame of the encoders that keep up."
                : "It was the faster of the encoders with about the same CPU cost, which gives more headroom at 60 fps.";
            return "Encoder test finished: Auto chose " + b.Label + " - " + SpeedText(b) + " (" + HeadroomText(b) + "), " + CostText(b) + ". " + why;
        }

        // One line for every working encoder that lost, saying why the winner was preferred.
        public static List<string> WhyNotLines(EncoderReport report)
        {
            var lines = new List<string>();
            if (report == null || report.Best == null) return lines;
            EncoderScore b = report.Best;
            foreach (EncoderScore t in report.Trials)
            {
                if (t == b || !t.Works || t.Fps <= 0) continue;
                if (!IsCapable(t))
                {
                    lines.Add("Encoder test: " + t.Label + " was not chosen - " + SpeedText(t) + " is below the " + Num(MinFps, "0") + " fps needed to hold 60 fps without drops.");
                    continue;
                }
                string speed = t.Fps >= b.Fps ? "faster (" + SpeedText(t) + ")" : "slower (" + SpeedText(t) + ")";
                if (!IsCapable(b))
                {
                    lines.Add("Encoder test: " + t.Label + " was not chosen - " + speed + " than " + b.Label + ".");
                    continue;
                }
                if (t.CpuCores >= MinCpuCores && b.CpuCores >= MinCpuCores)
                {
                    double ratio = t.StreamCores / b.StreamCores;
                    string load = ratio >= 1.05
                        ? "uses about " + Num(ratio, "0.0") + "x the CPU of " + b.Label + " at 60 fps (" + Num(t.StreamCores, "0.0") + " cores), so it is less efficient."
                        : "uses about the same CPU as " + b.Label + " (within 10%), so the faster one wins.";
                    lines.Add("Encoder test: " + t.Label + " was not chosen - " + speed + ", " + load);
                }
                else
                {
                    lines.Add("Encoder test: " + t.Label + " was not chosen - " + speed + " than " + b.Label + ", which has the better balance of speed and CPU load.");
                }
            }
            return lines;
        }

        public static EncoderReport Run(StreamSettings template, Action<EncoderScore> onTrial, CancellationToken token)
        {
            var report = new EncoderReport();
            // Every encoder is measured with the same workload: 1080p, 60 fps target, Balanced-style bitrate.
            var bench = new StreamSettings
            {
                Fps = ProbeFps, MaxWidth = 1920, MaxHeight = 1080,
                AverageBitrate = "6M", MaxBitrate = "10M", Bufsize = "3M", Intra = 1,
                FfmpegPath = template.FfmpegPath, AdbPath = template.AdbPath, BinDir = template.BinDir
            };
            string[] keys = { "nvenc", "qsv", "amf", "x264" };
            foreach (string key in keys)
            {
                if (token.IsCancellationRequested) { report.Cancelled = true; break; }
                EncoderScore score = ProbeOne(bench, key, token);
                if (score == null) { report.Cancelled = true; break; }
                report.Trials.Add(score);
                if (onTrial != null) { try { onTrial(score); } catch { } }
            }
            if (!report.Cancelled) report.Best = PickBest(report);
            return report;
        }

        // Picks the most efficient encoder:
        //   1. It must work and reach MinFps (1.5x the 60 fps target) so 60 fps never drops frames.
        //   2. Among those, the lowest CPU cost per frame wins (CPU cores used / frames per second),
        //      which is the CPU load it would put on the PC while streaming at 60 fps.
        //   3. If two are within 10% on CPU cost, the faster one wins for extra headroom.
        //   4. If nothing reaches MinFps, the fastest working encoder is the fallback.
        public static EncoderScore PickBest(EncoderReport report)
        {
            EncoderScore best = null;
            foreach (var t in report.Trials)
            {
                if (!IsCapable(t)) continue;
                best = Better(best, t);
            }
            if (best != null) return best;
            EncoderScore fastest = null;
            foreach (var t in report.Trials)
            {
                if (!t.Works || t.Fps <= 0) continue;
                if (fastest == null || t.Fps > fastest.Fps) fastest = t;
            }
            return fastest;
        }

        // Returns the more efficient of the current best and a new candidate (both capable).
        private static EncoderScore Better(EncoderScore best, EncoderScore t)
        {
            if (best == null) return t;
            if (best.CpuCores < MinCpuCores || t.CpuCores < MinCpuCores)
                return t.Fps > best.Fps ? t : best;
            double bCost = best.CpuMsPerFrame, cCost = t.CpuMsPerFrame;
            if (cCost < bCost * 0.90) return t;
            if (bCost < cCost * 0.90) return best;
            return t.Fps > best.Fps ? t : best;
        }

        // Returns null only when the test was cancelled (window closed).
        private static EncoderScore ProbeOne(StreamSettings bench, string key, CancellationToken token)
        {
            var score = new EncoderScore { Key = key, Label = LabelForKey(key) };
            Process proc = null;
            try
            {
                var a = new List<string>
                {
                    "-hide_banner", "-nostdin", "-loglevel", "error", "-nostats", "-stats_period", "0.05", "-progress", "pipe:1",
                    "-f", "lavfi", "-i", "testsrc2=s=1920x1080:r=" + ProbeFps.ToString(CultureInfo.InvariantCulture),
                    "-frames:v", ProbeFrames.ToString(CultureInfo.InvariantCulture)
                };
                if (key != "x264") a.AddRange(new[] { "-vf", "format=nv12" });
                a.AddRange(StreamEngine.EncoderOptions(key, ProbeFps, bench));
                a.AddRange(new[] { "-f", "null", "-" });
                var psi = StreamEngine.NewProcessStart(bench.FfmpegPath, StreamEngine.JoinArgs(a), bench.BinDir);
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;

                var sw = Stopwatch.StartNew();
                var gate = new object();
                var frames = new List<int>();
                var stamps = new List<long>();
                var cpus = new List<double>();
                var errors = new List<string>();
                proc = new Process { StartInfo = psi };
                proc.OutputDataReceived += (s, e) =>
                {
                    if (e.Data == null) return;
                    string line = e.Data.Trim();
                    if (!line.StartsWith("frame=", StringComparison.Ordinal)) return;
                    int f;
                    if (!int.TryParse(line.Substring(6).Trim(), NumberStyles.Integer, CultureInfo.InvariantCulture, out f)) return;
                    // Processor time used by ffmpeg so far, sampled at the same moment as the frame count.
                    double cpu = 0;
                    try { cpu = proc.TotalProcessorTime.TotalSeconds; } catch { }
                    lock (gate) { frames.Add(f); stamps.Add(sw.ElapsedMilliseconds); cpus.Add(cpu); }
                };
                proc.ErrorDataReceived += (s, e) =>
                {
                    if (string.IsNullOrEmpty(e.Data)) return;
                    lock (gate) { if (errors.Count < 8) errors.Add(e.Data.Trim()); }
                };
                proc.Start();
                proc.BeginOutputReadLine();
                proc.BeginErrorReadLine();

                bool exited = false, timedOut = false;
                while (true)
                {
                    if (proc.WaitForExit(40)) { exited = true; break; }
                    if (token.IsCancellationRequested) break;
                    if (sw.ElapsedMilliseconds > TimeoutMs) { timedOut = true; break; }
                }
                if (!exited)
                {
                    try { if (!proc.HasExited) proc.Kill(); } catch { }
                    try { proc.WaitForExit(1500); } catch { }
                    if (token.IsCancellationRequested) return null;
                }
                if (timedOut)
                {
                    score.Note = "took longer than " + (TimeoutMs / 1000) + " seconds";
                    return score;
                }
                // Flush the asynchronous readers that were started with BeginOutputReadLine/BeginErrorReadLine.
                try { proc.WaitForExit(); } catch { }
                if (proc.ExitCode != 0)
                {
                    score.Note = ShortError(errors, key);
                    return score;
                }

                int[] fArr; long[] tArr; double[] cArr;
                lock (gate) { fArr = frames.ToArray(); tArr = stamps.ToArray(); cArr = cpus.ToArray(); }
                if (fArr.Length < 2 || fArr[fArr.Length - 1] < ProbeFrames)
                {
                    score.Note = "did not finish the test clip";
                    return score;
                }
                // Speed and CPU use between the first and the last progress report: this leaves out
                // process start-up and encoder set-up, so only the real encoding work is compared.
                int last = fArr.Length - 1;
                int df = fArr[last] - fArr[0];
                long dt = tArr[last] - tArr[0];
                if (df <= 0 || dt <= 0)
                {
                    score.Note = "its speed could not be measured";
                    return score;
                }
                score.Fps = Math.Round(df * 1000.0 / dt, 1);
                // Average processor cores busy over the same window (the test clip generator, which is
                // identical for every encoder, is part of this reading).
                double dc = cArr[last] - cArr[0];
                if (dc > 0) score.CpuCores = Math.Round(dc * 1000.0 / dt, 2);
                score.Works = true;
                return score;
            }
            catch (Exception ex)
            {
                score.Note = ShortError(new List<string> { ex.Message }, key);
                return score;
            }
            finally
            {
                if (proc != null) { try { proc.Dispose(); } catch { } }
            }
        }

        // First useful ffmpeg error line without the "[h264_nvenc @ 0000...]" noise.
        private static string ShortError(List<string> errors, string key)
        {
            // Called after the process has exited and its output readers have finished, so no lock is needed.
            foreach (string raw in errors)
            {
                string line = raw;
                while (line.StartsWith("[", StringComparison.Ordinal))
                {
                    int close = line.IndexOf(']');
                    if (close <= 0) break;
                    line = line.Substring(close + 1).Trim();
                }
                if (line.Length == 0) continue;
                if (line.Length > 90) line = line.Substring(0, 87) + "...";
                return line;
            }
            return key == "x264" ? "the CPU encoder could not start" : "not supported by this PC";
        }
    }
}
