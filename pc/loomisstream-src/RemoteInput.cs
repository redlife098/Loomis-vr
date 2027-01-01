using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;

namespace LoomisStream
{
    // Multi-monitor geometry + Win32 SendInput bridge for optional VSC2 interactive VR control.
    internal struct MonitorRect
    {
        public int Left, Top, Right, Bottom;
        public bool Primary;
        public int Width { get { return Math.Max(1, Right - Left); } }
        public int Height { get { return Math.Max(1, Bottom - Top); } }
    }

    internal static class RemoteInput
    {
        private const int INPUT_MOUSE = 0;
        private const int INPUT_KEYBOARD = 1;

        private const uint MOUSEEVENTF_MOVE = 0x0001;
        private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
        private const uint MOUSEEVENTF_LEFTUP = 0x0004;
        private const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
        private const uint MOUSEEVENTF_RIGHTUP = 0x0010;
        private const uint MOUSEEVENTF_MIDDLEDOWN = 0x0020;
        private const uint MOUSEEVENTF_MIDDLEUP = 0x0040;
        private const uint MOUSEEVENTF_WHEEL = 0x0800;
        private const uint MOUSEEVENTF_HWHEEL = 0x1000;
        private const uint MOUSEEVENTF_VIRTUALDESK = 0x4000;
        private const uint MOUSEEVENTF_ABSOLUTE = 0x8000;

        private const uint KEYEVENTF_EXTENDEDKEY = 0x0001;
        private const uint KEYEVENTF_KEYUP = 0x0002;

        private const int SM_XVIRTUALSCREEN = 76;
        private const int SM_YVIRTUALSCREEN = 77;
        private const int SM_CXVIRTUALSCREEN = 78;
        private const int SM_CYVIRTUALSCREEN = 79;

        private const uint MONITORINFOF_PRIMARY = 1;

        [StructLayout(LayoutKind.Sequential)]
        private struct RECT { public int Left, Top, Right, Bottom; }

        [StructLayout(LayoutKind.Sequential)]
        private struct MONITORINFO
        {
            public uint cbSize;
            public RECT rcMonitor;
            public RECT rcWork;
            public uint dwFlags;
        }

        private delegate bool MonitorEnumProc(IntPtr hMonitor, IntPtr hdcMonitor, ref RECT lprcMonitor, IntPtr dwData);

        [DllImport("user32.dll")]
        private static extern bool EnumDisplayMonitors(IntPtr hdc, IntPtr lprcClip, MonitorEnumProc lpfnEnum, IntPtr dwData);

        [DllImport("user32.dll")]
        private static extern bool GetMonitorInfo(IntPtr hMonitor, ref MONITORINFO lpmi);

        [DllImport("user32.dll")]
        private static extern int GetSystemMetrics(int nIndex);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

        [StructLayout(LayoutKind.Sequential)]
        private struct INPUT
        {
            public int type;
            public InputUnion u;
        }

        [StructLayout(LayoutKind.Explicit)]
        private struct InputUnion
        {
            [FieldOffset(0)] public MOUSEINPUT mi;
            [FieldOffset(0)] public KEYBDINPUT ki;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct MOUSEINPUT
        {
            public int dx, dy;
            public uint mouseData, dwFlags, time;
            public IntPtr dwExtraInfo;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct KEYBDINPUT
        {
            public ushort wVk, wScan;
            public uint dwFlags, time;
            public IntPtr dwExtraInfo;
        }

        // Returns connected monitors sorted with the primary monitor at index 0.
        public static List<MonitorRect> GetMonitors()
        {
            var list = new List<MonitorRect>();
            try
            {
                EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, (IntPtr hMon, IntPtr hdc, ref RECT rc, IntPtr data) =>
                {
                    var mi = new MONITORINFO { cbSize = (uint)Marshal.SizeOf(typeof(MONITORINFO)) };
                    if (GetMonitorInfo(hMon, ref mi))
                    {
                        list.Add(new MonitorRect
                        {
                            Left = mi.rcMonitor.Left,
                            Top = mi.rcMonitor.Top,
                            Right = mi.rcMonitor.Right,
                            Bottom = mi.rcMonitor.Bottom,
                            Primary = (mi.dwFlags & MONITORINFOF_PRIMARY) != 0
                        });
                    }
                    return true;
                }, IntPtr.Zero);
            }
            catch { }

            if (list.Count == 0)
            {
                int w, h;
                Native.GetPrimaryScreenSize(out w, out h);
                list.Add(new MonitorRect { Left = 0, Top = 0, Right = w, Bottom = h, Primary = true });
            }
            else
            {
                list.Sort((a, b) =>
                {
                    if (a.Primary != b.Primary) return a.Primary ? -1 : 1;
                    int cmp = a.Left.CompareTo(b.Left);
                    return cmp != 0 ? cmp : a.Top.CompareTo(b.Top);
                });
            }
            return list;
        }

        public static MonitorRect GetMonitor(int index)
        {
            var list = GetMonitors();
            if (index < 0 || index >= list.Count) return list[0];
            return list[index];
        }

        private static void ToVirtualAbsolute(int monitorIndex, double u, double v, out int ax, out int ay)
        {
            u = Math.Max(0.0, Math.Min(1.0, u));
            v = Math.Max(0.0, Math.Min(1.0, v));
            MonitorRect m = GetMonitor(monitorIndex);
            double px = m.Left + u * (m.Width - 1);
            double py = m.Top + v * (m.Height - 1);
            int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
            int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
            int vw = Math.Max(1, GetSystemMetrics(SM_CXVIRTUALSCREEN));
            int vh = Math.Max(1, GetSystemMetrics(SM_CYVIRTUALSCREEN));
            ax = (int)Math.Round((px - vx) * 65535.0 / Math.Max(1, vw - 1));
            ay = (int)Math.Round((py - vy) * 65535.0 / Math.Max(1, vh - 1));
        }

        public static void MoveMouse(int monitorIndex, double u, double v)
        {
            int ax, ay;
            ToVirtualAbsolute(monitorIndex, u, v, out ax, out ay);
            SendMouse(ax, ay, 0, MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK);
        }

        public static void MouseButton(int monitorIndex, int button, bool down, double u, double v)
        {
            MoveMouse(monitorIndex, u, v);
            uint flag;
            switch (button)
            {
                case 1: flag = down ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP; break;
                case 2: flag = down ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP; break;
                default: flag = down ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP; break;
            }
            SendMouse(0, 0, 0, flag);
        }

        public static void MouseScroll(int monitorIndex, int dx, int dy, double u, double v)
        {
            MoveMouse(monitorIndex, u, v);
            if (dy != 0) SendMouse(0, 0, unchecked((uint)dy), MOUSEEVENTF_WHEEL);
            if (dx != 0) SendMouse(0, 0, unchecked((uint)dx), MOUSEEVENTF_HWHEEL);
        }

        private static void SendMouse(int dx, int dy, uint data, uint flags)
        {
            try
            {
                var input = new INPUT
                {
                    type = INPUT_MOUSE,
                    u = new InputUnion { mi = new MOUSEINPUT { dx = dx, dy = dy, mouseData = data, dwFlags = flags } }
                };
                SendInput(1, new[] { input }, Marshal.SizeOf(typeof(INPUT)));
            }
            catch { }
        }

        public static void SendAndroidKey(bool down, int androidKeyCode, int metaState)
        {
            ushort vk;
            bool extended;
            if (!TryMapKey(androidKeyCode, out vk, out extended)) return;

            bool shift = (metaState & 0x01) != 0;
            bool alt = (metaState & 0x02) != 0;
            bool ctrl = (metaState & 0x1000) != 0;

            var seq = new List<INPUT>(8);
            if (down)
            {
                if (ctrl) seq.Add(KeyInput(0x11, true, false));  // VK_CONTROL
                if (alt) seq.Add(KeyInput(0x12, true, false));   // VK_MENU
                if (shift) seq.Add(KeyInput(0x10, true, false)); // VK_SHIFT
                seq.Add(KeyInput(vk, true, extended));
            }
            else
            {
                seq.Add(KeyInput(vk, false, extended));
                if (shift) seq.Add(KeyInput(0x10, false, false));
                if (alt) seq.Add(KeyInput(0x12, false, false));
                if (ctrl) seq.Add(KeyInput(0x11, false, false));
            }
            try
            {
                SendInput((uint)seq.Count, seq.ToArray(), Marshal.SizeOf(typeof(INPUT)));
            }
            catch { }
        }

        private static INPUT KeyInput(ushort vk, bool press, bool extended)
        {
            uint flags = 0;
            if (extended) flags |= KEYEVENTF_EXTENDEDKEY;
            if (!press) flags |= KEYEVENTF_KEYUP;
            return new INPUT
            {
                type = INPUT_KEYBOARD,
                u = new InputUnion { ki = new KEYBDINPUT { wVk = vk, dwFlags = flags } }
            };
        }

        // Maps common Android KeyEvent.KEYCODE_* values to Windows Virtual-Key (VK_*) codes.
        internal static bool TryMapKey(int code, out ushort vk, out bool extended)
        {
            extended = false;
            // KEYCODE_0 (7) .. KEYCODE_9 (16) -> '0'..'9'
            if (code >= 7 && code <= 16) { vk = (ushort)('0' + (code - 7)); return true; }
            // KEYCODE_A (29) .. KEYCODE_Z (54) -> 'A'..'Z'
            if (code >= 29 && code <= 54) { vk = (ushort)('A' + (code - 29)); return true; }
            // KEYCODE_F1 (131) .. KEYCODE_F12 (142) -> VK_F1 (0x70)..VK_F12 (0x7B)
            if (code >= 131 && code <= 142) { vk = (ushort)(0x70 + (code - 131)); return true; }
            switch (code)
            {
                case 62: vk = 0x20; return true; // SPACE
                case 66: vk = 0x0D; return true; // ENTER
                case 67: vk = 0x08; return true; // DEL (backspace)
                case 112: vk = 0x2E; extended = true; return true; // FORWARD_DEL
                case 61: vk = 0x09; return true; // TAB
                case 111: vk = 0x1B; return true; // ESCAPE
                case 4: vk = 0x1B; return true;   // BACK -> ESC
                case 19: vk = 0x26; extended = true; return true; // DPAD_UP
                case 20: vk = 0x28; extended = true; return true; // DPAD_DOWN
                case 21: vk = 0x25; extended = true; return true; // DPAD_LEFT
                case 22: vk = 0x27; extended = true; return true; // DPAD_RIGHT
                case 122: vk = 0x24; extended = true; return true; // MOVE_HOME
                case 123: vk = 0x23; extended = true; return true; // MOVE_END
                case 92: vk = 0x21; extended = true; return true;  // PAGE_UP
                case 93: vk = 0x22; extended = true; return true;  // PAGE_DOWN
                case 124: vk = 0x2D; extended = true; return true; // INSERT
                case 55: vk = 0xBC; return true; // COMMA
                case 56: vk = 0xBE; return true; // PERIOD
                case 68: vk = 0xC0; return true; // GRAVE
                case 69: vk = 0xBD; return true; // MINUS
                case 70: vk = 0xBB; return true; // EQUALS
                case 71: vk = 0xDB; return true; // LEFT_BRACKET
                case 72: vk = 0xDD; return true; // RIGHT_BRACKET
                case 73: vk = 0xDC; return true; // BACKSLASH
                case 74: vk = 0xBA; return true; // SEMICOLON
                case 75: vk = 0xDE; return true; // APOSTROPHE
                case 76: vk = 0xBF; return true; // SLASH
                case 59: vk = 0xA0; return true; // SHIFT_LEFT
                case 60: vk = 0xA1; return true; // SHIFT_RIGHT
                case 113: vk = 0xA2; return true; // CTRL_LEFT
                case 114: vk = 0xA3; return true; // CTRL_RIGHT
                case 57: vk = 0xA4; return true; // ALT_LEFT
                case 58: vk = 0xA5; return true; // ALT_RIGHT
                case 117: vk = 0x5B; extended = true; return true; // META_LEFT (Win)
                case 118: vk = 0x5C; extended = true; return true; // META_RIGHT (Win)
                default: vk = 0; return false;
            }
        }
    }
}
