using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Shapes;
using System.Windows.Shell;
using System.Windows.Threading;

namespace LoomisStream
{
    public class MainWindow : Window
    {
        private sealed class ModeConfig
        {
            public int FpsIndex, ResIndex, QualityIndex;
            public int MonitorIndex;
            public bool AllowControl = true;
            // "auto" (the encoder the start-up test found best) or an encoder key chosen in Advanced Settings.
            public string EncoderKey = "auto";
            public ModeConfig(int fps, int res, int quality) { FpsIndex = fps; ResIndex = res; QualityIndex = quality; }
        }

        private const string IdleTitle = "Ready to Connect";
        private const string TestingTitle = "Testing encoders";
        private const string TestingDetail = "Testing the NVIDIA, AMD, Intel and CPU encoders to find the most efficient one on this PC\u2026";
        private const string TestingEncoderLabel = "__testing__"; // shown as "Encoder: Testing..." until the test finishes
        private const int MaxLogLines = 120;
        private const double SheetMinHeight = 330;
        private const double ActivityBodyHeight = 156;

        private static readonly int[] FpsValues = { 60, 45, 30 };
        private static readonly string[] FpsLabels = { "60 fps", "45 fps", "30 fps" };
        private static readonly string[] ResLabels = { "1080p", "720p" };
        private static readonly int[][] ResSizes = { new[] { 1920, 1080 }, new[] { 1280, 720 } };
        private static readonly string[] QualityLabels = { "High", "Balanced", "Low" };

        // Average, peak and burst buffer for each quality preset (USB / Wi-Fi).
        private static readonly string[][] UsbRates = { new[] { "10M", "16M", "4M" }, new[] { "6M", "10M", "3M" }, new[] { "3M", "5M", "2M" } };
        private static readonly string[][] WifiRates = { new[] { "10M", "10M", "3M" }, new[] { "8M", "8M", "2M" }, new[] { "4M", "4M", "1500K" } };

        // ---------------------------------------------------------------- engine state

        private readonly int _port;
        private StreamMode _mode = StreamMode.Usb;
        private readonly ModeConfig[] _configs = { new ModeConfig(0, 0, 0), new ModeConfig(0, 1, 1) };
        private string _binDir = "";
        private bool _binReady;
        private bool _autoStart;
        private bool _engineActive; // user has sharing switched on (starting, waiting or live)
        private bool _suppressBars, _suppressGuide;
        private bool _closing;
        private StreamEngine _engine;
        private EngineState _uiState = new EngineState();
        private EncoderReport _encoderReport; // result of the start-up encoder test; null until it finishes
        private string _autoFallbackLabel = ""; // encoder Auto is really using now when it differs from the test winner (CPU fallback)
        private bool _probeRunning;
        private CancellationTokenSource _probeCts;

        // ---------------------------------------------------------------- window + theme

        private Border _frame;
        private Grid _stage;
        private ScaleTransform _stageScale;
        private System.Windows.Shapes.Path _maxGlyph;
        private Border _maxBtn;
        private bool _maximized;
        private Rect _restoreBounds;
        private bool _dark;
        private uint _themeMessage;
        private HwndSource _source;
        private DispatcherTimer _themeTimer;

        // ---------------------------------------------------------------- main view

        private SegmentedControl _modeSeg;
        private ConnectionDiagram _diagram;
        private StatusDot _dot;
        private Border _statusPill;
        private TextBlock _statusTitle, _statusDetail, _encoderText;
        private Grid _slot;
        private Border _ipPanel, _copyBtn;
        private TextBlock _ipText, _ipOthers, _copyLabel;
        private Border _statsPanel;
        private TextBlock _mbpsText, _elapsedText;
        private Sparkline _spark;
        private DispatcherTimer _statsTimer;
        private readonly Stopwatch _liveWatch = new Stopwatch();
        private PillButton _startBtn;
        private OptionBar _fpsBar, _resBar, _qualityBar, _monBar, _ctrlBar;
        private int _monitorCount = 1;
        private Border _advRow;          // "Encoder  <choice> >" row that opens Advanced Settings
        private TextBlock _advValueText;
        private bool _advRowEnabled = true;

        // ---------------------------------------------------------------- footer + activity

        private bool _activityOpen;
        private Border _activityBody;
        private RotateTransform _activityChevron;
        private TextBlock _activityLabel;
        private ScrollViewer _logScroll;
        private StackPanel _logPanel;
        private readonly List<string> _log = new List<string>();

        // ---------------------------------------------------------------- bottom sheet (How to Connect / Advanced Settings)

        private Grid _sheet;
        private Border _sheetPanel, _sheetShade;
        private TranslateTransform _sheetTx;
        private Grid _guidePage, _advPage;
        private SegmentedControl _guideSeg;
        private StackPanel _guideUsb, _guideWifi;
        private TextBlock _guideHint, _guideHint2;
        private StackPanel _advList;
        private TextBlock _advNote;
        private bool _sheetOpen, _sheetAdvanced;
        private int _guideIndex;

        public MainWindow()
        {
            _port = Program.Port;
            _autoStart = Environment.GetEnvironmentVariable("LOOMIS_NO_AUTOSTART") != "1";

            // Pick the palette before any control exists, so the very first frame is already correct.
            _dark = DetectDarkTheme();
            Ui.SetDark(_dark, false);

            Title = "Loomis Stream";
            WindowStyle = WindowStyle.None;
            // Layered (transparent) windows render in software and make animations stutter.
            // A WindowChrome frame keeps GPU rendering and still gives a borderless window with a native shadow.
            AllowsTransparency = false;
            WindowChrome.SetWindowChrome(this, new WindowChrome
            {
                CaptionHeight = 0,
                CornerRadius = new CornerRadius(0),
                GlassFrameThickness = new Thickness(0),
                ResizeBorderThickness = new Thickness(0),
                UseAeroCaptionButtons = false
            });
            ResizeMode = ResizeMode.NoResize;
            ShowInTaskbar = true;
            Width = 442;
            SizeToContent = SizeToContent.Height;
            MinHeight = 560;
            double work = SystemParameters.WorkArea.Height;
            MaxHeight = Math.Max(560, work - 6);
            WindowStartupLocation = WindowStartupLocation.CenterScreen;
            UseLayoutRounding = true;
            SnapsToDevicePixels = true;
            TextOptions.SetTextFormattingMode(this, TextFormattingMode.Ideal);

            Content = BuildUi();

            Loaded += OnLoaded;
            Closing += OnClosing;
            StateChanged += (s, e) => UpdateMaxGlyph();
            PreviewKeyDown += (s, e) =>
            {
                if (e.Key == Key.Escape && _sheetOpen) { e.Handled = true; CloseSheet(); }
            };
        }

        // =====================================================================
        //  Theme: follows the Windows app theme (light / dark) automatically
        // =====================================================================

        private static bool DetectDarkTheme()
        {
            string forced = Environment.GetEnvironmentVariable("LOOMIS_THEME");
            if (string.Equals(forced, "dark", StringComparison.OrdinalIgnoreCase)) return true;
            if (string.Equals(forced, "light", StringComparison.OrdinalIgnoreCase)) return false;
            return Native.IsSystemDark();
        }

        private static bool ThemeIsOverridden()
        {
            string forced = Environment.GetEnvironmentVariable("LOOMIS_THEME");
            return string.Equals(forced, "dark", StringComparison.OrdinalIgnoreCase) || string.Equals(forced, "light", StringComparison.OrdinalIgnoreCase);
        }

        protected override void OnSourceInitialized(EventArgs e)
        {
            base.OnSourceInitialized(e);
            try
            {
                var hwnd = new WindowInteropHelper(this).Handle;
                Native.TryRoundCorners(hwnd);
                Native.TryUseDarkTitleBar(hwnd, _dark);
                _themeMessage = (uint)Math.Max(0, Native.RegisterThemeMessage());
                _source = HwndSource.FromHwnd(hwnd);
                if (_source != null) _source.AddHook(WndProc);
            }
            catch { }
        }

        private IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
        {
            if (_themeMessage != 0 && msg == (int)_themeMessage)
            {
                Dispatcher.BeginInvoke(new Action(ApplySystemTheme), DispatcherPriority.Background);
            }
            return IntPtr.Zero;
        }

        private void ApplySystemTheme()
        {
            if (_closing) return;
            bool dark = DetectDarkTheme();
            if (dark == _dark) return;
            _dark = dark;
            try
            {
                var hwnd = new WindowInteropHelper(this).Handle;
                if (hwnd != IntPtr.Zero) Native.TryUseDarkTitleBar(hwnd, dark);
            }
            catch { }
            Ui.SetDark(dark, true);
            if (_sheetShade != null) _sheetShade.Opacity = dark ? 0.45 : 0.22;
        }

        private void OnThemeTick()
        {
            // Safety net: normally the ImmersiveColorSet broadcast switches instantly, this catches the rest.
            if (_closing || ThemeIsOverridden()) return;
            if (Native.IsSystemDark() != _dark) ApplySystemTheme();
        }

        // =====================================================================
        //  UI construction
        // =====================================================================

        private UIElement BuildUi()
        {
            var bg = Ui.Brush(UiRole.Bg);
            Background = bg;

            _frame = new Border
            {
                Background = bg,
                BorderBrush = Ui.Brush(UiRole.WindowBorder),
                BorderThickness = new Thickness(1)
            };

            // The stage fills the window; the body column and sheet content keep their own 442 px
            // measure so a maximized window stays tidy (title bar and footer stretch, content stays centred).
            _stage = new Grid { Background = Brushes.Transparent };
            // Maximized mode scales the whole stage up; a LayoutTransform keeps text vector-crisp.
            _stageScale = new ScaleTransform(1, 1);
            _stage.LayoutTransform = _stageScale;
            _stage.RowDefinitions.Add(new RowDefinition { Height = new GridLength(44) });
            _stage.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
            _stage.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            var title = BuildTitleBar();
            Grid.SetRow(title, 0);
            _stage.Children.Add(title);

            var body = BuildBody();
            Grid.SetRow(body, 1);
            _stage.Children.Add(body);

            var footer = BuildFooterArea();
            Grid.SetRow(footer, 2);
            _stage.Children.Add(footer);

            _sheet = BuildSheet();
            Grid.SetRow(_sheet, 0);
            Grid.SetRowSpan(_sheet, 3);
            Panel.SetZIndex(_sheet, 20);
            _stage.Children.Add(_sheet);

            _frame.Child = _stage;
            return _frame;
        }

        // --------------------------------------------------------------------- title bar

        private Grid BuildTitleBar()
        {
            var bar = new Grid { Background = Brushes.Transparent, Height = 44 };
            bar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            bar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var brand = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(16, 0, 0, 0), Background = Brushes.Transparent };
            brand.Children.Add(BuildLogo());
            var title = Ui.Text("Loomis Stream", 13.5, UiRole.Text, FontWeights.SemiBold, Ui.TextFont);
            title.TextWrapping = TextWrapping.NoWrap;
            title.Margin = new Thickness(7, 0, 0, 0);
            brand.Children.Add(title);
            Grid.SetColumn(brand, 0);
            bar.Children.Add(brand);

            var buttons = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 10, 0) };
            buttons.Children.Add(MakeWindowButton("M6,12 H18", "Minimize", () => WindowState = WindowState.Minimized, false, false));
            buttons.Children.Add(MakeWindowButton("M6.5,6.5 H17.5 V17.5 H6.5 Z", "Maximize", ToggleMaximize, false, true));
            buttons.Children.Add(MakeWindowButton("M6.5,6.5 L17.5,17.5 M17.5,6.5 L6.5,17.5", "Close", Close, true, false));
            Grid.SetColumn(buttons, 2);
            bar.Children.Add(buttons);

            bar.MouseLeftButtonDown += (s, e) =>
            {
                if (e.ClickCount == 2) { ToggleMaximize(); return; }
                if (_maximized) return;
                if (e.ButtonState == MouseButtonState.Pressed) { try { DragMove(); } catch { } }
            };
            return bar;
        }

        // Small goggles mark: a rounded headset silhouette with two quiet lens openings.
        private static Viewbox BuildLogo()
        {
            var canvas = new Canvas { Width = 24, Height = 24 };
            var body = new System.Windows.Shapes.Path
            {
                Data = Geometry.Parse("M2.2,9.6 C2.2,6.4 4.6,4.6 7.6,4.6 H16.4 C19.4,4.6 21.8,6.4 21.8,9.6 V13.2 C21.8,15.9 19.9,17.6 17.6,17.6 H16.1 C14.6,17.6 13.6,16.7 12.9,15.3 C12.5,14.5 12.3,14.2 12,14.2 C11.7,14.2 11.5,14.5 11.1,15.3 C10.4,16.7 9.4,17.6 7.9,17.6 H6.4 C4.1,17.6 2.2,15.9 2.2,13.2 Z"),
                Fill = Ui.Brush(UiRole.WindowIcon)
            };
            canvas.Children.Add(body);
            var lensBrush = Ui.Brush(UiRole.Bg);
            var left = new Ellipse { Width = 3.2, Height = 3.2, Fill = lensBrush };
            Canvas.SetLeft(left, 6.6); Canvas.SetTop(left, 9.2);
            var right = new Ellipse { Width = 3.2, Height = 3.2, Fill = lensBrush };
            Canvas.SetLeft(right, 14.2); Canvas.SetTop(right, 9.2);
            canvas.Children.Add(left);
            canvas.Children.Add(right);
            return new Viewbox { Width = 19, Height = 19, Child = canvas, Stretch = Stretch.Uniform, VerticalAlignment = VerticalAlignment.Center };
        }

        private Border MakeWindowButton(string glyph, string tip, Action onClick, bool isClose, bool isMax)
        {
            var b = new Border
            {
                Width = 33, Height = 27, CornerRadius = new CornerRadius(6), Background = Brushes.Transparent,
                Cursor = Cursors.Hand, Margin = new Thickness(2, 0, 0, 0)
            };
            ToolTipService.SetToolTip(b, tip);
            System.Windows.Shapes.Path iconPath;
            var icon = Ui.MakeIcon(glyph, 13.5, UiRole.TextSecondary, 1.6, false, out iconPath);
            if (isMax) { _maxGlyph = iconPath; _maxBtn = b; }
            b.Child = icon;

            var rest = Brushes.Transparent;
            var hover = Ui.Brush(UiRole.Hover);
            var red = Ui.Brush(UiRole.Red);
            var normalIcon = Ui.Brush(UiRole.TextSecondary);
            var hoverIcon = Ui.Brush(UiRole.Text);
            var whiteIcon = Ui.Brush(UiRole.OnAccent);

            b.MouseEnter += (s, e) =>
            {
                b.Background = isClose ? red : hover;
                iconPath.Stroke = isClose ? whiteIcon : hoverIcon;
            };
            b.MouseLeave += (s, e) =>
            {
                b.Background = rest;
                iconPath.Stroke = normalIcon;
            };
            b.MouseLeftButtonDown += (s, e) => { e.Handled = true; };
            b.MouseLeftButtonUp += (s, e) => { e.Handled = true; onClick(); };
            return b;
        }

        // Borderless tool-style maximize: fill the work area and keep the footer pinned to the bottom.
        // (A plain WindowState.Maximized is ignored by WPF when SizeToContent and NoResize are combined.)
        private void ToggleMaximize()
        {
            if (_closing) return;
            if (!_maximized)
            {
                _restoreBounds = new Rect(Left, Top, Width, ActualHeight > 0 ? ActualHeight : 591);
                _maximized = true;
                SizeToContent = SizeToContent.Manual;
                MaxHeight = double.PositiveInfinity;
                MinHeight = 0;
                Rect wa = SystemParameters.WorkArea;
                Left = wa.Left;
                Top = wa.Top;
                Width = Math.Max(442, wa.Width);
                Height = Math.Max(560, wa.Height);
                // Scale the content to the free height (tallest layout: live or Wi-Fi waiting + Activity open = 865 px).
                double fit = (wa.Height - 10) / 868.0;
                double factor = fit >= 1.10 ? Math.Min(1.45, fit) : 1.0;
                _stageScale.ScaleX = factor;
                _stageScale.ScaleY = factor;
            }
            else
            {
                _maximized = false;
                _stageScale.ScaleX = 1;
                _stageScale.ScaleY = 1;
                Left = _restoreBounds.Left;
                Top = _restoreBounds.Top;
                Width = 442;
                double work = SystemParameters.WorkArea.Height;
                MinHeight = 560;
                MaxHeight = Math.Max(560, work - 6);
                SizeToContent = SizeToContent.Height;
            }
            UpdateMaxGlyph();
        }

        private void UpdateMaxGlyph()
        {
            if (_maxBtn != null) ToolTipService.SetToolTip(_maxBtn, _maximized ? "Restore" : "Maximize");
            if (_maxGlyph == null) return;
            try
            {
                _maxGlyph.Data = Geometry.Parse(_maximized
                    ? "M8,8 H18 V18 H8 Z M6,16 V6 H16"
                    : "M6.5,6.5 H17.5 V17.5 H6.5 Z");
            }
            catch { }
        }

        // --------------------------------------------------------------------- body

        private FrameworkElement BuildBody()
        {
            var root = new StackPanel { Background = Brushes.Transparent, MaxWidth = 442, HorizontalAlignment = HorizontalAlignment.Stretch };

            // USB | Wi-Fi switch.
            _modeSeg = new SegmentedControl(new[] { "USB", "Wi-Fi" }, 0, 32) { Margin = new Thickness(22, 10, 22, 11) };
            _modeSeg.SelectionChanged += idx => OnModeSelected(idx);
            root.Children.Add(_modeSeg);

            root.Children.Add(new Border { Height = 1, Background = Ui.Brush(UiRole.Hairline), SnapsToDevicePixels = true });

            // Connection picture: monitor - cable / Wi-Fi - phone.
            _diagram = new ConnectionDiagram { HorizontalAlignment = HorizontalAlignment.Center, Margin = new Thickness(0, 28, 0, 0) };
            root.Children.Add(_diagram);

            // Status pill.
            _dot = new StatusDot { Margin = new Thickness(0, 0, 7, 0) };
            _statusTitle = Ui.Text(IdleTitle, 13.5, UiRole.Text, FontWeights.SemiBold, Ui.TextFont);
            _statusTitle.TextWrapping = TextWrapping.NoWrap;
            var pillRow = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
            pillRow.Children.Add(_dot);
            pillRow.Children.Add(_statusTitle);
            _statusPill = new Border
            {
                Background = Ui.Brush(UiRole.StatusBg), CornerRadius = new CornerRadius(8),
                Padding = new Thickness(12, 6, 13, 6), HorizontalAlignment = HorizontalAlignment.Center,
                Margin = new Thickness(0, 24, 0, 0), Child = pillRow
            };
            root.Children.Add(_statusPill);

            _statusDetail = Ui.Text("", 12.5, UiRole.TextSecondary, FontWeights.Normal, Ui.TextFont);
            _statusDetail.TextAlignment = TextAlignment.Center;
            _statusDetail.LineHeight = 18;
            _statusDetail.LineStackingStrategy = LineStackingStrategy.BlockLineHeight;
            _statusDetail.MaxWidth = 360;
            _statusDetail.HorizontalAlignment = HorizontalAlignment.Center;
            _statusDetail.Margin = new Thickness(22, 10, 22, 0);
            _statusDetail.Visibility = Visibility.Collapsed;
            root.Children.Add(_statusDetail);

            // Encoder line.
            var encRow = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Center, Margin = new Thickness(0, 10, 0, 0) };
            var bolt = Ui.Icon("M13,2 L5,13 H11 L10,22 L19,10 H13 Z", 10.5, UiRole.TextTertiary, 0, true);
            bolt.Margin = new Thickness(0, 0, 5, 0);
            bolt.VerticalAlignment = VerticalAlignment.Center;
            encRow.Children.Add(bolt);
            _encoderText = Ui.Text("Encoder: Auto", 12, UiRole.TextTertiary, FontWeights.Medium, Ui.TextFont);
            _encoderText.TextWrapping = TextWrapping.NoWrap;
            encRow.Children.Add(_encoderText);
            root.Children.Add(encRow);

            // Primary action.
            _startBtn = new PillButton { Margin = new Thickness(0, 16, 0, 0) };
            _startBtn.SetStyle("disabled");
            _startBtn.SetLabel("Preparing\u2026", false);
            _startBtn.Clicked += OnStartClicked;
            root.Children.Add(_startBtn);

            // Address (Wi-Fi) or live statistics share one slot, so the window keeps its rhythm.
            _slot = new Grid { Margin = new Thickness(22, 10, 22, 0), MinHeight = 44 };
            _ipPanel = BuildIpPanel();
            _statsPanel = BuildStatsPanel();
            _slot.Children.Add(_ipPanel);
            _slot.Children.Add(_statsPanel);
            root.Children.Add(_slot);

            root.Children.Add(BuildSettingsCard());

            // Small breathing room above the footer.
            root.Children.Add(new Border { Height = 28, Background = Brushes.Transparent });
            return root;
        }

        private Border BuildIpPanel()
        {
            var panel = new Border
            {
                CornerRadius = new CornerRadius(10), Background = Ui.Brush(UiRole.Inset), BorderBrush = Ui.Brush(UiRole.HairlineSoft),
                BorderThickness = new Thickness(1), Padding = new Thickness(12, 8, 10, 9), Visibility = Visibility.Collapsed
            };
            var grid = new Grid();
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var texts = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
            var label = Ui.Text("Type this address in Loomis on your phone:", 11.5, UiRole.TextTertiary, FontWeights.Medium);
            label.TextWrapping = TextWrapping.NoWrap;
            texts.Children.Add(label);
            _ipText = Ui.Text("", 20, UiRole.Text, FontWeights.SemiBold, Ui.DisplayFont);
            _ipText.TextWrapping = TextWrapping.NoWrap;
            _ipText.Margin = new Thickness(0, 1, 0, 0);
            texts.Children.Add(_ipText);
            var hint = Ui.Text("Full IP address and port \u2014 include both, with the colon.", 11, UiRole.TextTertiary);
            hint.Margin = new Thickness(0, 1, 0, 0);
            texts.Children.Add(hint);
            _ipOthers = Ui.Text("", 11, UiRole.TextTertiary);
            _ipOthers.Margin = new Thickness(0, 3, 0, 0);
            _ipOthers.Visibility = Visibility.Collapsed;
            texts.Children.Add(_ipOthers);
            grid.Children.Add(texts);

            _copyBtn = new Border
            {
                CornerRadius = new CornerRadius(7), Background = Ui.Brush(UiRole.Sheet), BorderBrush = Ui.Brush(UiRole.InputBorder),
                BorderThickness = new Thickness(1), Padding = new Thickness(10, 6, 11, 6), VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(10, 0, 0, 0), Cursor = Cursors.Hand
            };
            ToolTipService.SetToolTip(_copyBtn, "Copy the full address (IP and port)");
            var row = new StackPanel { Orientation = Orientation.Horizontal };
            var copyIcon = Ui.Icon("M9,9 H19 V19 H9 Z M5,15 V5 H14", 12.5, UiRole.TextSecondary, 2.0);
            copyIcon.Margin = new Thickness(0, 0, 5, 0);
            row.Children.Add(copyIcon);
            _copyLabel = Ui.Text("Copy", 12, UiRole.Text, FontWeights.SemiBold);
            _copyLabel.TextWrapping = TextWrapping.NoWrap;
            row.Children.Add(_copyLabel);
            _copyBtn.Child = row;
            var copyRest = Ui.Brush(UiRole.Sheet);
            var copyHover = Ui.Brush(UiRole.Hover);
            _copyBtn.MouseEnter += (s, e) => _copyBtn.Background = copyHover;
            _copyBtn.MouseLeave += (s, e) => _copyBtn.Background = copyRest;
            _copyBtn.MouseLeftButtonUp += (s, e) => CopyAddress();
            Grid.SetColumn(_copyBtn, 1);
            grid.Children.Add(_copyBtn);

            panel.Child = grid;
            return panel;
        }

        private Border BuildStatsPanel()
        {
            var panel = new Border
            {
                CornerRadius = new CornerRadius(10), Background = Ui.Brush(UiRole.Inset), BorderBrush = Ui.Brush(UiRole.HairlineSoft),
                BorderThickness = new Thickness(1), Padding = new Thickness(12, 8, 12, 7), Visibility = Visibility.Collapsed
            };
            var stack = new StackPanel();
            var top = new Grid();
            top.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            top.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            top.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var mbpsRow = new StackPanel { Orientation = Orientation.Horizontal };
            _mbpsText = Ui.Text("0.0", 21, UiRole.Text, FontWeights.SemiBold, Ui.DisplayFont);
            _mbpsText.TextWrapping = TextWrapping.NoWrap;
            _mbpsText.MinWidth = 38;
            mbpsRow.Children.Add(_mbpsText);
            var unit = Ui.Text("Mbps", 11.5, UiRole.TextSecondary, FontWeights.Medium, Ui.TextFont);
            unit.TextWrapping = TextWrapping.NoWrap;
            unit.Margin = new Thickness(5, 0, 0, 2);
            unit.VerticalAlignment = VerticalAlignment.Bottom;
            mbpsRow.Children.Add(unit);
            Grid.SetColumn(mbpsRow, 0);
            top.Children.Add(mbpsRow);

            _elapsedText = Ui.Text("00:00", 11.5, UiRole.TextSecondary, FontWeights.SemiBold, Ui.MonoFont);
            _elapsedText.TextWrapping = TextWrapping.NoWrap;
            _elapsedText.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumn(_elapsedText, 2);
            top.Children.Add(_elapsedText);

            stack.Children.Add(top);
            _spark = new Sparkline(56) { Height = 36, Margin = new Thickness(0, 2, 0, 0) };
            stack.Children.Add(_spark);
            panel.Child = stack;
            return panel;
        }

        private Border BuildSettingsCard()
        {
            var card = new Border
            {
                Background = Ui.Brush(UiRole.Inset), BorderBrush = Ui.Brush(UiRole.Hairline), BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(12), Margin = new Thickness(22, 12, 22, 0), Padding = new Thickness(14, 2, 14, 2)
            };
            var cfg = _configs[(int)_mode];
            _monitorCount = Math.Max(1, Math.Min(4, RemoteInput.GetMonitors().Count));
            var monLabels = new string[_monitorCount];
            var monWidths = new double[_monitorCount];
            for (int i = 0; i < _monitorCount; i++) { monLabels[i] = "M" + (i + 1); monWidths[i] = 44; }
            _fpsBar = new OptionBar(FpsLabels, cfg.FpsIndex, 30, 13, new double[] { 58, 58, 58 });
            _resBar = new OptionBar(ResLabels, cfg.ResIndex, 30, 13, new double[] { 62, 54 });
            _qualityBar = new OptionBar(QualityLabels, cfg.QualityIndex, 30, 13, new double[] { 52, 82, 52 });
            _monBar = new OptionBar(monLabels, Math.Min(cfg.MonitorIndex, _monitorCount - 1), 30, 13, monWidths);
            _ctrlBar = new OptionBar(new[] { "On", "View only" }, cfg.AllowControl ? 0 : 1, 30, 13, new double[] { 46, 80 });
            _fpsBar.SelectionChanged += idx => OnSettingChanged(() => _configs[(int)_mode].FpsIndex = idx);
            _resBar.SelectionChanged += idx => OnSettingChanged(() => _configs[(int)_mode].ResIndex = idx);
            _qualityBar.SelectionChanged += idx => OnSettingChanged(() => _configs[(int)_mode].QualityIndex = idx);
            _monBar.SelectionChanged += idx => OnSettingChanged(() => _configs[(int)_mode].MonitorIndex = idx);
            _ctrlBar.SelectionChanged += idx => OnSettingChanged(() => _configs[(int)_mode].AllowControl = (idx == 0));

            var stack = new StackPanel();
            stack.Children.Add(SettingsRow("Frame Rate", _fpsBar));
            stack.Children.Add(SettingsSeparator());
            stack.Children.Add(SettingsRow("Resolution", _resBar));
            stack.Children.Add(SettingsSeparator());
            stack.Children.Add(SettingsRow("Bitrate", _qualityBar));
            if (_monitorCount > 1)
            {
                stack.Children.Add(SettingsSeparator());
                stack.Children.Add(SettingsRow("Monitor", _monBar));
            }
            stack.Children.Add(SettingsSeparator());
            stack.Children.Add(SettingsRow("VR Control", _ctrlBar));
            stack.Children.Add(SettingsSeparator());
            stack.Children.Add(BuildAdvancedRow());
            card.Child = stack;
            UpdateAdvancedRow();
            return card;
        }

        // The Encoder row opens the Advanced Settings sheet instead of showing every encoder up front;
        // the sheet lists only the encoders that were found working on this PC.
        private Border BuildAdvancedRow()
        {
            var g = new Grid();
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var label = Ui.Text("Encoder", 13.5, UiRole.Text, FontWeights.Normal, Ui.TextFont);
            label.TextWrapping = TextWrapping.NoWrap;
            Grid.SetColumn(label, 0);
            g.Children.Add(label);

            _advValueText = Ui.Text("Auto", 13, UiRole.TextSecondary, FontWeights.Medium, Ui.TextFont);
            _advValueText.TextWrapping = TextWrapping.NoWrap;
            _advValueText.VerticalAlignment = VerticalAlignment.Center;
            var chev = Ui.Icon("M9,6 L15,12 L9,18", 9.5, UiRole.TextTertiary, 2.0);
            chev.Margin = new Thickness(4, 1, 0, 0);
            chev.VerticalAlignment = VerticalAlignment.Center;
            var value = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
            value.Children.Add(_advValueText);
            value.Children.Add(chev);
            Grid.SetColumn(value, 1);
            g.Children.Add(value);

            _advRow = new Border
            {
                Height = 35, Margin = new Thickness(-8, 1, -8, 1), Padding = new Thickness(8, 0, 8, 0), CornerRadius = new CornerRadius(8),
                Background = Brushes.Transparent, Cursor = Cursors.Hand, Child = g
            };
            ToolTipService.SetToolTip(_advRow, "Video encoder (Advanced Settings)");
            var hover = Ui.Brush(UiRole.Hover);
            _advRow.MouseEnter += (s, e) => { if (_advRowEnabled) _advRow.Background = hover; };
            _advRow.MouseLeave += (s, e) => _advRow.Background = Brushes.Transparent;
            _advRow.MouseLeftButtonUp += (s, e) => { if (_advRowEnabled) OpenAdvancedSheet(); };
            return _advRow;
        }

        // Short text for the Encoder row: "Auto (Quick Sync)", "Auto (CPU)", "CPU (libx264)", ...
        private string EncoderChoiceText(string key)
        {
            if (_probeRunning) return "Testing\u2026";
            EncoderReport report = _encoderReport;
            if (key == "auto")
            {
                if (!string.IsNullOrEmpty(_autoFallbackLabel)) return "Auto (" + ShortNameForLabel(_autoFallbackLabel) + ")";
                if (report == null) return "Auto";
                if (report.Best == null) return "Auto (no encoder worked)";
                return "Auto (" + ShortEncoderName(report.Best) + ")";
            }
            if (report != null)
            {
                EncoderScore score = report.Find(key);
                if (score != null && score.Works) return score.Label;
            }
            return EncoderProbe.LabelForKey(key);
        }

        private static string ShortEncoderName(EncoderScore score)
        {
            if (score.Key == "qsv") return "Quick Sync";
            if (score.Key == "nvenc") return "NVIDIA";
            if (score.Key == "amf") return "AMD";
            return "CPU";
        }

        private static string ShortNameForLabel(string label)
        {
            if (label == "Intel Quick Sync") return "Quick Sync";
            if (label == "NVIDIA NVENC") return "NVIDIA";
            if (label == "AMD hardware encoder") return "AMD";
            if (label == "CPU (libx264)") return "CPU";
            return label;
        }

        private void UpdateAdvancedRow()
        {
            if (_advValueText == null) return;
            _advValueText.Text = EncoderChoiceText(_configs[(int)_mode].EncoderKey);
        }

        private static Grid SettingsRow(string label, OptionBar bar)
        {
            var g = new Grid { Height = 37 };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var l = Ui.Text(label, 13.5, UiRole.Text, FontWeights.Normal, Ui.TextFont);
            l.TextWrapping = TextWrapping.NoWrap;
            Grid.SetColumn(l, 0);
            g.Children.Add(l);
            bar.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumn(bar, 1);
            g.Children.Add(bar);
            return g;
        }

        private static Border SettingsSeparator()
        {
            return new Border { Height = 1, Background = Ui.Brush(UiRole.HairlineSoft), SnapsToDevicePixels = true };
        }

        // --------------------------------------------------------------------- footer + activity

        private Grid BuildFooterArea()
        {
            var wrap = new Grid();
            wrap.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            wrap.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            _logPanel = new StackPanel();
            _logScroll = new ScrollViewer
            {
                Height = 132, VerticalScrollBarVisibility = ScrollBarVisibility.Auto, HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
                Content = _logPanel, Focusable = false, Padding = new Thickness(0, 0, 2, 0)
            };
            ApplyScrollBarStyle(_logScroll);
            var logCard = new Border
            {
                CornerRadius = new CornerRadius(10), Background = Ui.Brush(UiRole.Inset), BorderBrush = Ui.Brush(UiRole.HairlineSoft),
                BorderThickness = new Thickness(1), Margin = new Thickness(22, 0, 22, 10), Padding = new Thickness(12, 6, 6, 6), Child = _logScroll
            };
            _activityBody = new Border { Background = Ui.Brush(UiRole.FooterBg), ClipToBounds = true, Height = 0, Visibility = Visibility.Collapsed, Child = logCard };
            Grid.SetRow(_activityBody, 0);
            wrap.Children.Add(_activityBody);

            var footer = new Border
            {
                Height = 44, Background = Ui.Brush(UiRole.FooterBg),
                BorderBrush = Ui.Brush(UiRole.Hairline), BorderThickness = new Thickness(0, 1, 0, 0)
            };
            var row = new Grid { Margin = new Thickness(14, 0, 16, 0) };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            // Activity (N) >  -- expands the log above the footer.
            _activityLabel = Ui.Text("Activity (0)", 13, UiRole.TextSecondary, FontWeights.Medium, Ui.TextFont);
            _activityLabel.TextWrapping = TextWrapping.NoWrap;
            _activityChevron = new RotateTransform(0);
            var chev = Ui.Icon("M9,6 L15,12 L9,18", 9.5, UiRole.TextSecondary, 2.0);
            chev.RenderTransformOrigin = new Point(0.5, 0.5);
            chev.RenderTransform = _activityChevron;
            chev.Margin = new Thickness(5, 0, 0, 0);
            chev.VerticalAlignment = VerticalAlignment.Center;
            var actRow = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
            actRow.Children.Add(_activityLabel);
            actRow.Children.Add(chev);
            var actBtn = new Border
            {
                Background = Brushes.Transparent, CornerRadius = new CornerRadius(7), Padding = new Thickness(8, 6, 10, 6),
                HorizontalAlignment = HorizontalAlignment.Left, VerticalAlignment = VerticalAlignment.Center, Cursor = Cursors.Hand, Child = actRow
            };
            ToolTipService.SetToolTip(actBtn, "Show recent activity");
            var actHover = Ui.Brush(UiRole.Hover);
            actBtn.MouseEnter += (s, e) => actBtn.Background = actHover;
            actBtn.MouseLeave += (s, e) => actBtn.Background = Brushes.Transparent;
            actBtn.MouseLeftButtonUp += (s, e) => ToggleActivity();
            Grid.SetColumn(actBtn, 0);
            row.Children.Add(actBtn);

            // Circular ? button opens How to Connect.
            var help = new Border
            {
                Width = 28, Height = 28, CornerRadius = new CornerRadius(14), Background = Ui.Brush(UiRole.Sheet),
                BorderBrush = Ui.Brush(UiRole.Hairline), BorderThickness = new Thickness(1), Cursor = Cursors.Hand,
                VerticalAlignment = VerticalAlignment.Center, HorizontalAlignment = HorizontalAlignment.Right,
                Child = new TextBlock
                {
                    Text = "?", FontSize = 13.5, FontWeight = FontWeights.SemiBold, FontFamily = Ui.TextFont,
                    Foreground = Ui.Brush(UiRole.Text), HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center
                }
            };
            ToolTipService.SetToolTip(help, "How to connect");
            var helpHover = Ui.Brush(UiRole.Hover);
            help.MouseEnter += (s, e) => help.Background = helpHover;
            help.MouseLeave += (s, e) => help.Background = Ui.Brush(UiRole.Sheet);
            help.MouseLeftButtonUp += (s, e) => OpenSheet();
            Grid.SetColumn(help, 1);
            row.Children.Add(help);

            footer.Child = row;
            Grid.SetRow(footer, 1);
            wrap.Children.Add(footer);
            return wrap;
        }

        private void ApplyScrollBarStyle(ScrollViewer scroller)
        {
            try
            {
                var style = (Style)XamlReader.Parse(@"
<Style xmlns='http://schemas.microsoft.com/winfx/2006/xaml/presentation' xmlns:x='http://schemas.microsoft.com/winfx/2006/xaml' TargetType='{x:Type ScrollBar}'>
  <Setter Property='Width' Value='8'/>
  <Setter Property='MinWidth' Value='8'/>
  <Setter Property='Background' Value='Transparent'/>
  <Setter Property='Template'>
    <Setter.Value>
      <ControlTemplate TargetType='{x:Type ScrollBar}'>
        <Grid Background='Transparent'>
          <Track x:Name='PART_Track' IsDirectionReversed='True'>
            <Track.DecreaseRepeatButton>
              <RepeatButton Command='{x:Static ScrollBar.PageUpCommand}' Opacity='0' Focusable='False'>
                <RepeatButton.Template>
                  <ControlTemplate TargetType='{x:Type RepeatButton}'><Border Background='Transparent'/></ControlTemplate>
                </RepeatButton.Template>
              </RepeatButton>
            </Track.DecreaseRepeatButton>
            <Track.Thumb>
              <Thumb MinHeight='24'>
                <Thumb.Template>
                  <ControlTemplate TargetType='{x:Type Thumb}'>
                    <Border Background='#8E8E93' CornerRadius='3' Margin='2,2' Opacity='0.7'/>
                  </ControlTemplate>
                </Thumb.Template>
              </Thumb>
            </Track.Thumb>
            <Track.IncreaseRepeatButton>
              <RepeatButton Command='{x:Static ScrollBar.PageDownCommand}' Opacity='0' Focusable='False'>
                <RepeatButton.Template>
                  <ControlTemplate TargetType='{x:Type RepeatButton}'><Border Background='Transparent'/></ControlTemplate>
                </RepeatButton.Template>
              </RepeatButton>
            </Track.IncreaseRepeatButton>
          </Track>
        </Grid>
      </ControlTemplate>
    </Setter.Value>
  </Setter>
</Style>");
                scroller.Resources.Add(typeof(ScrollBar), style);
            }
            catch { }
        }

        // --------------------------------------------------------------------- How to Connect sheet

        private Grid BuildSheet()
        {
            _sheetTx = new TranslateTransform(0, 0);
            var sheet = new Grid
            {
                VerticalAlignment = VerticalAlignment.Bottom, HorizontalAlignment = HorizontalAlignment.Stretch,
                Background = Brushes.Transparent, Visibility = Visibility.Collapsed, RenderTransform = _sheetTx
            };
            sheet.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            sheet.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            // Soft shadow drawn as a fading strip above the panel: no blur effect, so low-end GPUs stay smooth.
            _sheetShade = new Border
            {
                Height = 28, Background = Brushes.Black, Opacity = _dark ? 0.45 : 0.22, IsHitTestVisible = false,
                OpacityMask = new LinearGradientBrush(System.Windows.Media.Color.FromArgb(0, 0, 0, 0), System.Windows.Media.Color.FromArgb(255, 0, 0, 0), 90),
                Margin = new Thickness(0, -1, 0, -1)
            };
            Grid.SetRow(_sheetShade, 0);
            sheet.Children.Add(_sheetShade);

            _sheetPanel = new Border
            {
                MinHeight = SheetMinHeight, HorizontalAlignment = HorizontalAlignment.Stretch,
                Background = Ui.Brush(UiRole.Sheet), BorderBrush = Ui.Brush(UiRole.Hairline),
                BorderThickness = new Thickness(1, 1, 1, 0), CornerRadius = new CornerRadius(16, 16, 0, 0),
                Padding = new Thickness(22, 12, 22, 12)
            };
            Grid.SetRow(_sheetPanel, 1);
            sheet.Children.Add(_sheetPanel);

            var grid = new Grid { MaxWidth = 442, HorizontalAlignment = HorizontalAlignment.Center };
            _guidePage = grid;
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            grid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            // Header: title + Done.
            var header = BuildSheetHeader("How to Connect");
            Grid.SetRow(header, 0);
            grid.Children.Add(header);

            // Its own USB Cable | Wi-Fi switch, independent of the main window.
            _guideSeg = new SegmentedControl(new[] { "USB Cable", "Wi-Fi" }, 1, 30) { Margin = new Thickness(0, 10, 0, 0) };
            _guideSeg.SelectionChanged += idx =>
            {
                if (_suppressGuide) return;
                ShowGuide(idx, true);
            };
            Grid.SetRow(_guideSeg, 1);
            grid.Children.Add(_guideSeg);

            // Steps.
            var stepsHost = new Grid { Margin = new Thickness(0, 16, 0, 0) };
            _guideUsb = BuildGuideSteps(true);
            _guideWifi = BuildGuideSteps(false);
            _guideUsb.Visibility = Visibility.Collapsed;
            _guideWifi.Visibility = Visibility.Visible;
            stepsHost.Children.Add(_guideUsb);
            stepsHost.Children.Add(_guideWifi);
            Grid.SetRow(stepsHost, 2);
            grid.Children.Add(stepsHost);

            // Hint pinned to the bottom.
            var hintStack = new StackPanel();
            _guideHint = Ui.Text("Prefer a wired connection? Switch to USB Cable above.", 12, UiRole.TextTertiary, FontWeights.Normal, Ui.TextFont);
            _guideHint.LineHeight = 17;
            _guideHint.LineStackingStrategy = LineStackingStrategy.BlockLineHeight;
            hintStack.Children.Add(_guideHint);
            _guideHint2 = Ui.Text("Firewall prompt? Allow Loomis Stream on Private networks.", 11.5, UiRole.TextTertiary, FontWeights.Normal, Ui.TextFont);
            _guideHint2.LineHeight = 16;
            _guideHint2.LineStackingStrategy = LineStackingStrategy.BlockLineHeight;
            _guideHint2.Margin = new Thickness(0, 2, 0, 0);
            hintStack.Children.Add(_guideHint2);
            Grid.SetRow(hintStack, 3);
            grid.Children.Add(hintStack);

            // Second page of the same sheet: Advanced Settings (video encoder).
            _advPage = BuildAdvancedPage();
            _advPage.Visibility = Visibility.Collapsed;
            var host = new Grid();
            host.Children.Add(grid);
            host.Children.Add(_advPage);
            _sheetPanel.Child = host;
            return sheet;
        }

        // Sheet header shared by the How to Connect and Advanced Settings pages: title + Done.
        private Grid BuildSheetHeader(string text)
        {
            var header = new Grid();
            header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var title = Ui.Text(text, 17, UiRole.Text, FontWeights.SemiBold, Ui.DisplayFont);
            title.TextWrapping = TextWrapping.NoWrap;
            Grid.SetColumn(title, 0);
            header.Children.Add(title);
            var doneLabel = Ui.Text("Done", 14, UiRole.Accent, FontWeights.SemiBold, Ui.TextFont);
            doneLabel.TextWrapping = TextWrapping.NoWrap;
            var doneBtn = new Border
            {
                Background = Brushes.Transparent, CornerRadius = new CornerRadius(6), Padding = new Thickness(8, 3, 8, 3),
                Margin = new Thickness(0, 0, -8, 0), Cursor = Cursors.Hand, VerticalAlignment = VerticalAlignment.Center, Child = doneLabel
            };
            var doneHover = Ui.Brush(UiRole.Hover);
            doneBtn.MouseEnter += (s, e) => doneBtn.Background = doneHover;
            doneBtn.MouseLeave += (s, e) => doneBtn.Background = Brushes.Transparent;
            doneBtn.MouseLeftButtonUp += (s, e) => CloseSheet();
            Grid.SetColumn(doneBtn, 1);
            header.Children.Add(doneBtn);
            return header;
        }

        // --------------------------------------------------------------------- Advanced Settings page

        // The video encoder choice. Only Auto and the encoders that were found working on this PC are
        // listed as options; the others are named in a small footnote.
        private Grid BuildAdvancedPage()
        {
            var page = new Grid { MaxWidth = 442, HorizontalAlignment = HorizontalAlignment.Center };
            page.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            page.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            page.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            page.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            var header = BuildSheetHeader("Advanced Settings");
            Grid.SetRow(header, 0);
            page.Children.Add(header);

            var sub = Ui.Text("Video encoder. Only encoders that work on this PC are listed; Auto picks the most efficient one.", 12, UiRole.TextTertiary, FontWeights.Normal, Ui.TextFont);
            sub.LineHeight = 17;
            sub.LineStackingStrategy = LineStackingStrategy.BlockLineHeight;
            sub.Margin = new Thickness(0, 8, 0, 0);
            Grid.SetRow(sub, 1);
            page.Children.Add(sub);

            _advList = new StackPanel { Margin = new Thickness(0, 12, 0, 0) };
            Grid.SetRow(_advList, 2);
            page.Children.Add(_advList);

            _advNote = Ui.Text("", 11.5, UiRole.TextTertiary, FontWeights.Normal, Ui.TextFont);
            _advNote.LineHeight = 16;
            _advNote.LineStackingStrategy = LineStackingStrategy.BlockLineHeight;
            _advNote.Margin = new Thickness(0, 2, 0, 0);
            _advNote.Visibility = Visibility.Collapsed;
            Grid.SetRow(_advNote, 3);
            page.Children.Add(_advNote);
            return page;
        }

        private void RebuildAdvancedOptions()
        {
            if (_advList == null) return;
            _advList.Children.Clear();
            string key = _configs[(int)_mode].EncoderKey;
            bool locked = _engineActive;
            EncoderReport report = _encoderReport;
            string bestKey = report != null && report.Best != null ? report.Best.Key : null;

            // Auto first: the encoder the start-up test found most efficient.
            string autoSub;
            if (_probeRunning) autoSub = "Testing the encoders on this PC\u2026";
            else if (bestKey != null) autoSub = "Uses " + EncoderProbe.LabelForKey(bestKey) + ", the most efficient encoder found on this PC.";
            else autoSub = "Picks the best encoder for this PC when sharing starts.";
            _advList.Children.Add(AdvancedOption("auto", "Auto (recommended)", autoSub, key == "auto", locked));

            var notAvailable = new List<string>();
            if (report != null)
            {
                foreach (EncoderScore t in report.Trials)
                {
                    if (!t.Works || t.Fps <= 0) { notAvailable.Add(t.Label); continue; }
                    string sub = EncoderProbe.SpeedText(t) + " at 1080p, " + EncoderProbe.CostText(t) + ".";
                    if (t.Key == bestKey) sub += " Auto's pick.";
                    _advList.Children.Add(AdvancedOption(t.Key, t.Label, sub, key == t.Key, locked));
                }
            }
            else if (!_probeRunning)
            {
                // The test could not finish: still offer the CPU encoder, which works on every PC.
                _advList.Children.Add(AdvancedOption("x264", "CPU (libx264)", "Software encoder. Works on every PC but uses more processor time.", key == "x264", locked));
            }

            string note;
            if (locked) note = "Stop sharing to change the encoder.";
            else if (_probeRunning) note = "Only encoders that work on this PC will be listed.";
            else if (notAvailable.Count > 0) note = "Not available on this PC: " + string.Join(", ", notAvailable.ToArray()) + ".";
            else note = "";
            _advNote.Text = note;
            _advNote.Visibility = string.IsNullOrEmpty(note) ? Visibility.Collapsed : Visibility.Visible;
        }

        // One radio card in the Advanced Settings list (click = choose this encoder).
        private Border AdvancedOption(string key, string title, string subtitle, bool selected, bool locked)
        {
            var card = new Border
            {
                CornerRadius = new CornerRadius(10), BorderThickness = new Thickness(1), Margin = new Thickness(0, 0, 0, 8),
                Padding = new Thickness(12, 9, 12, 9), SnapsToDevicePixels = true, Cursor = locked ? Cursors.Arrow : Cursors.Hand,
                Background = selected ? Ui.Brush(UiRole.Accent, 24) : Ui.Brush(UiRole.Inset),
                BorderBrush = selected ? Ui.Brush(UiRole.Accent) : Ui.Brush(UiRole.Hairline)
            };
            var g = new Grid();
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

            // Radio mark: ring + inner dot when selected.
            var ring = new Grid { Width = 18, Height = 18, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 11, 0) };
            ring.Children.Add(new Ellipse
            {
                Width = 18, Height = 18, StrokeThickness = 1.5, Fill = Brushes.Transparent,
                Stroke = selected ? Ui.Brush(UiRole.Accent) : Ui.Brush(UiRole.TextTertiary)
            });
            if (selected) ring.Children.Add(new Ellipse { Width = 8, Height = 8, Fill = Ui.Brush(UiRole.Accent), HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center });
            Grid.SetColumn(ring, 0);
            g.Children.Add(ring);

            var texts = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
            var t = Ui.Text(title, 13.5, UiRole.Text, FontWeights.SemiBold, Ui.TextFont);
            t.TextWrapping = TextWrapping.NoWrap;
            texts.Children.Add(t);
            var s = Ui.Text(subtitle, 11.5, UiRole.TextSecondary, FontWeights.Normal, Ui.TextFont);
            s.LineHeight = 16;
            s.LineStackingStrategy = LineStackingStrategy.BlockLineHeight;
            s.Margin = new Thickness(0, 2, 0, 0);
            texts.Children.Add(s);
            Grid.SetColumn(texts, 1);
            g.Children.Add(texts);
            card.Child = g;

            if (!locked)
            {
                var normal = selected ? Ui.Brush(UiRole.Accent, 24) : Ui.Brush(UiRole.Inset);
                var hover = selected ? normal : Ui.Brush(UiRole.Hover);
                card.MouseEnter += (bx, e) => card.Background = hover;
                card.MouseLeave += (bx, e) => card.Background = normal;
                card.MouseLeftButtonUp += (bx, e) => SelectEncoder(key);
            }
            return card;
        }

        // Applies an encoder choice from Advanced Settings to the current connection mode (USB / Wi-Fi
        // keep separate choices). Only used while idle; sharing is locked to the chosen encoder.
        private void SelectEncoder(string key)
        {
            if (_engineActive) return;
            var cfg = _configs[(int)_mode];
            if (cfg.EncoderKey == key) return;
            cfg.EncoderKey = key;
            LogLine("Encoder for " + (_mode == StreamMode.Usb ? "USB cable" : "Wi-Fi") + ": " + EncoderChoiceText(key) + ".");
            RebuildAdvancedOptions();
            UpdateAdvancedRow();
            if (_binReady && _encoderText != null) _encoderText.Text = EncoderSummary(IdleEncoderLabel());
        }

        private StackPanel BuildGuideSteps(bool usb)
        {
            var panel = new StackPanel();
            if (usb)
            {
                panel.Children.Add(GuideStep("1", "On your phone, open Settings \u2192 About phone, tap Build number 7 times to turn on Developer options."));
                panel.Children.Add(GuideStep("2", "In Settings \u2192 Developer options, turn on USB debugging."));
                panel.Children.Add(GuideStep("3", "Plug in a USB data cable, unlock your phone, and tap Allow."));
                panel.Children.Add(GuideStep("4", "Open Loomis, tap PC Screen, type usb, and tap Done."));
                panel.Children.Add(GuideStep("5", "Click Start Sharing, then tap the monitor icon in Loomis."));
            }
            else
            {
                panel.Children.Add(GuideStep("1", "Connect your PC and phone to the same Wi-Fi network (5 GHz recommended)."));
                panel.Children.Add(GuideStep("2", "Click Start Sharing on your PC to display your local IP address and port."));
                panel.Children.Add(GuideStep("3", "Open Loomis on your phone, tap PC Screen, enter the IP:port shown on your PC, and tap Done."));
            }
            return panel;
        }

        private static Grid GuideStep(string number, string text)
        {
            var g = new Grid { Margin = new Thickness(0, 0, 0, 12) };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

            var badge = new Border
            {
                Width = 26, Height = 26, CornerRadius = new CornerRadius(13), Background = Ui.Brush(UiRole.NumberBg),
                VerticalAlignment = VerticalAlignment.Top, Margin = new Thickness(0, 1, 12, 0),
                Child = new TextBlock
                {
                    Text = number, FontSize = 12, FontWeight = FontWeights.SemiBold, FontFamily = Ui.TextFont,
                    Foreground = Ui.Brush(UiRole.NumberText), HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center
                }
            };
            g.Children.Add(badge);

            var tb = Ui.Text(text, 13, UiRole.Text, FontWeights.Normal, Ui.TextFont);
            tb.LineHeight = 19;
            tb.LineStackingStrategy = LineStackingStrategy.BlockLineHeight;
            tb.VerticalAlignment = VerticalAlignment.Top;
            tb.Margin = new Thickness(0, 1, 0, 0);
            Grid.SetColumn(tb, 1);
            g.Children.Add(tb);
            return g;
        }

        private void SyncGuideToMode()
        {
            int idx = _mode == StreamMode.Usb ? 0 : 1;
            _suppressGuide = true;
            try { _guideSeg.SetSelected(idx, false); }
            finally { _suppressGuide = false; }
            ShowGuide(idx, false);
        }

        private void ShowGuide(int index, bool animate)
        {
            _guideIndex = index;
            bool usb = index == 0;
            var show = usb ? _guideUsb : _guideWifi;
            var hide = usb ? _guideWifi : _guideUsb;
            hide.Visibility = Visibility.Collapsed;
            show.Visibility = Visibility.Visible;
            if (animate)
            {
                show.BeginAnimation(OpacityProperty, Ui.Anim(1, 170, 0, Ui.EaseOut(), 0));
                var tt = show.RenderTransform as TranslateTransform;
                if (tt == null) { tt = new TranslateTransform(0, 0); show.RenderTransform = tt; }
                tt.BeginAnimation(TranslateTransform.YProperty, Ui.Anim(0, 190, 0, Ui.EaseOut(), 5));
            }
            else
            {
                show.BeginAnimation(OpacityProperty, null);
                show.Opacity = 1;
            }
            _guideHint.Text = usb ? "Need wireless? Switch to Wi-Fi above." : "Prefer a wired connection? Switch to USB Cable above.";
            _guideHint2.Visibility = usb ? Visibility.Collapsed : Visibility.Visible;
        }

        // "?" button: the How to Connect guide for the current connection mode.
        private void OpenSheet()
        {
            OpenSheetPage(false);
        }

        // Encoder row in the settings card: the Advanced Settings page (video encoder).
        private void OpenAdvancedSheet()
        {
            OpenSheetPage(true);
        }

        private void OpenSheetPage(bool advanced)
        {
            if (!_sheetOpen)
            {
                _sheetOpen = true;
                _sheet.Visibility = Visibility.Visible;
                _sheet.BeginAnimation(OpacityProperty, Ui.Anim(1, 200, 0, Ui.EaseOut(), 0));
                _sheetTx.BeginAnimation(TranslateTransform.YProperty, Ui.Anim(0, 250, 0, Ui.EaseOut(), 40));
            }
            if (!advanced) SyncGuideToMode();
            ShowSheetPage(advanced);
        }

        private void ShowSheetPage(bool advanced)
        {
            _sheetAdvanced = advanced;
            _guidePage.Visibility = advanced ? Visibility.Collapsed : Visibility.Visible;
            _advPage.Visibility = advanced ? Visibility.Visible : Visibility.Collapsed;
            if (advanced) RebuildAdvancedOptions();
        }

        private void CloseSheet()
        {
            if (!_sheetOpen) return;
            _sheetOpen = false;
            _sheetAdvanced = false;
            var fade = new DoubleAnimation(0.0, TimeSpan.FromMilliseconds(150)) { EasingFunction = Ui.EaseInOut() };
            fade.Completed += (s, e) =>
            {
                if (_sheetOpen) return;
                _sheet.BeginAnimation(OpacityProperty, null);
                _sheet.Opacity = 1;
                _sheet.Visibility = Visibility.Collapsed;
            };
            _sheet.BeginAnimation(OpacityProperty, fade);
            _sheetTx.BeginAnimation(TranslateTransform.YProperty, Ui.Anim(28, 170, 0, Ui.EaseInOut()));
        }

        // =====================================================================
        //  Start-up
        // =====================================================================

        private async void OnLoaded(object sender, RoutedEventArgs e)
        {
            PlayIntro();
            _diagram.SetMode(_mode, false);
            ApplyState(InitialPreparingState());
            _statsTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(250) };
            _statsTimer.Tick += (s, ev) => OnStatsTick();

            // Theme safety net (every 2 s; instant switching is handled by the Windows broadcast).
            if (_themeTimer == null)
            {
                _themeTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) };
                _themeTimer.Tick += (s, ev) => OnThemeTick();
                _themeTimer.Start();
            }

            _startBtn.SetStyle("disabled");
            _startBtn.SetLabel("Preparing\u2026", false);

            Func<Action<int, string>, Task<string>> work = progress => Task.Run(() => Program.PrepareBinaries(progress));
            try
            {
                _binDir = await work((p, stage) =>
                {
                    Dispatcher.BeginInvoke(new Action(() =>
                    {
                        if (_closing) return;
                        var st = InitialPreparingState();
                        st.Detail = "Unpacking the video engine for first use (" + p + "%). This only happens once\u2026";
                        _statusTitle.Text = st.Title;
                        ShowDetail(st.Detail);
                    }));
                });
            }
            catch (Exception ex)
            {
                LogLine("Could not prepare the bundled tools: " + ex.Message);
                _binReady = false;
                _engineActive = false;
                _modeSeg.SetEnabled(true);
                UpdateSettingsEnabled();
                ApplyState(new EngineState
                {
                    Phase = EnginePhase.Error, Tone = StateTone.Error, Mode = _mode, Title = "Could not prepare Loomis Stream",
                    Detail = "The bundled tools could not be unpacked (" + ex.Message + "). Close any other copy of Loomis Stream and open the app again."
                });
                SetButton("disabled", "Unavailable");
                return;
            }
            if (_closing) return;
            _binReady = true;
            LogLine("Loomis Stream ready. Tools folder: " + _binDir);
            await RunEncoderTest();
            if (_closing) return;
            SetIdleUi();
            SetButton("start", "Start Sharing");
            if (_autoStart) StartEngine(false);
        }

        // Tests every encoder once when the window opens (see EncoderProbe) and keeps the result for Auto.
        private async Task RunEncoderTest()
        {
            _probeRunning = true;
            var cts = new CancellationTokenSource();
            _probeCts = cts;
            _startBtn.SetStyle("disabled");
            _startBtn.SetLabel("Testing\u2026");
            ApplyTestingState();
            StreamSettings probeSettings = BuildSettings();
            LogLine("Testing which video encoder is most efficient on this PC (NVIDIA, Quick Sync, AMD, CPU)\u2026");
            EncoderReport report = null;
            try
            {
                report = await Task.Run(() => EncoderProbe.Run(probeSettings, score => Dispatcher.BeginInvoke(new Action(() =>
                {
                    if (!_closing) LogLine(EncoderProbe.Describe(score));
                })), cts.Token));
            }
            catch (Exception ex)
            {
                if (!_closing) LogLine("Encoder test could not finish (" + ex.Message + "); Auto will pick the encoder when sharing starts.");
            }
            try { cts.Dispose(); } catch { }
            if (_closing) return;
            _probeRunning = false;
            _probeCts = null;
            if (report != null && !report.Cancelled)
            {
                _encoderReport = report;
                LogLine(EncoderProbe.BestLine(report));
                foreach (string line in EncoderProbe.WhyNotLines(report)) LogLine(line);
            }
            UpdateAdvancedRow();
            if (_sheetOpen && _sheetAdvanced) RebuildAdvancedOptions();
        }

        private EngineState InitialPreparingState()
        {
            return new EngineState
            {
                Phase = EnginePhase.Idle, Tone = StateTone.Idle, Mode = _mode, Title = "Getting things ready",
                Detail = "Unpacking the video engine for first use. This only happens once\u2026",
                LanIp = _mode == StreamMode.Wireless ? FirstLanIp() : ""
            };
        }

        private void PlayIntro()
        {
            // Quick fade-in so the window appears softly instead of popping in.
            BeginAnimation(OpacityProperty, Ui.Anim(1, 180, 0, Ui.EaseOut(), 0));
        }

        // =====================================================================
        //  Mode + settings
        // =====================================================================

        private void OnModeSelected(int index)
        {
            var newMode = index == 0 ? StreamMode.Usb : StreamMode.Wireless;
            if (newMode == _mode) return;
            bool wasActive = _engineActive;
            if (wasActive) StopEngine(false);
            _mode = newMode;
            ApplyModeVisuals(_mode, true);
            SyncSettingBars();
            UpdateAdvancedRow();
            if (_sheetOpen && _sheetAdvanced) RebuildAdvancedOptions();
            LogLine("Mode: " + (_mode == StreamMode.Usb ? "USB cable" : "Wi-Fi"));
            if (wasActive) StartEngine(false);
            else if (_binReady) SetIdleUi();
        }

        private void ApplyModeVisuals(StreamMode mode, bool animate)
        {
            _diagram.SetMode(mode, animate);

            // A short fade on the status pill gives the switch a smooth feel.
            if (animate)
            {
                _statusPill.BeginAnimation(OpacityProperty, new DoubleAnimation(0.45, 1.0, TimeSpan.FromMilliseconds(200)) { EasingFunction = Ui.EaseOut() });
            }

            if (!_engineActive && _binReady && _uiState.Phase != EnginePhase.Error)
            {
                if (_probeRunning)
                {
                    ApplyState(new EngineState { Phase = EnginePhase.Idle, Tone = StateTone.Accent, Mode = mode, Title = TestingTitle, Detail = TestingDetail, EncoderLabel = TestingEncoderLabel, LanIp = mode == StreamMode.Wireless ? FirstLanIp() : "" });
                }
                else
                {
                    // Phase/Tone stay Idle; ApplyState refreshes the address panel for the new mode.
                    ApplyState(new EngineState { Phase = EnginePhase.Idle, Tone = StateTone.Idle, Mode = mode, Title = IdleTitle, Detail = "", EncoderLabel = IdleEncoderLabel(), LanIp = mode == StreamMode.Wireless ? FirstLanIp() : "" });
                }
            }
        }

        private void SyncSettingBars()
        {
            var cfg = _configs[(int)_mode];
            _suppressBars = true;
            try
            {
                _fpsBar.SetSelected(cfg.FpsIndex, true);
                _resBar.SetSelected(cfg.ResIndex, true);
                _qualityBar.SetSelected(cfg.QualityIndex, true);
                if (_monBar != null) _monBar.SetSelected(Math.Min(cfg.MonitorIndex, _monitorCount - 1), true);
                if (_ctrlBar != null) _ctrlBar.SetSelected(cfg.AllowControl ? 0 : 1, true);
            }
            finally { _suppressBars = false; }
        }

        private void OnSettingChanged(Action apply)
        {
            if (_suppressBars) return;
            apply();
            if (_engineActive)
            {
                LogLine("Settings changed \u2014 restarting sharing.");
                StopEngine(false);
                StartEngine(false);
            }
            else if (_binReady && _encoderText != null)
            {
                // Idle card: keep the encoder line in step with the selected encoder.
                _encoderText.Text = EncoderSummary(IdleEncoderLabel());
            }
        }

        private void UpdateSettingsEnabled()
        {
            if (_fpsBar == null) return;
            bool en = !_engineActive;
            _fpsBar.SetEnabled(en);
            _resBar.SetEnabled(en);
            _qualityBar.SetEnabled(en);
            if (_monBar != null) _monBar.SetEnabled(en);
            if (_ctrlBar != null) _ctrlBar.SetEnabled(en);
            if (_advRow != null && _advRowEnabled != en)
            {
                _advRowEnabled = en;
                _advRow.Cursor = en ? Cursors.Hand : Cursors.Arrow;
                _advRow.BeginAnimation(OpacityProperty, new DoubleAnimation(en ? 1.0 : 0.5, TimeSpan.FromMilliseconds(160)));
                if (!en) _advRow.Background = Brushes.Transparent;
            }
        }

        private StreamSettings BuildSettings()
        {
            var cfg = _configs[(int)_mode];
            var rates = (_mode == StreamMode.Usb ? UsbRates : WifiRates)[cfg.QualityIndex];
            var sz = ResSizes[cfg.ResIndex];
            string enc = cfg.EncoderKey;
            // Auto = the most efficient encoder found by the start-up test. If the test could not run or found
            // nothing, "auto" lets the engine try the encoders in its usual order when sharing starts.
            EncoderReport report = _encoderReport;
            if (enc == "auto" && report != null && report.Best != null) enc = report.Best.Key;
            return new StreamSettings
            {
                Mode = _mode,
                Port = _port,
                Fps = FpsValues[cfg.FpsIndex],
                MaxWidth = sz[0],
                MaxHeight = sz[1],
                AverageBitrate = rates[0],
                MaxBitrate = rates[1],
                Bufsize = rates[2],
                Intra = 1,
                Encoder = enc,
                MonitorIndex = Math.Max(0, Math.Min(cfg.MonitorIndex, _monitorCount - 1)),
                AllowControl = cfg.AllowControl,
                FfmpegPath = System.IO.Path.Combine(_binDir, "ffmpeg.exe"),
                AdbPath = System.IO.Path.Combine(_binDir, "adb.exe"),
                BinDir = _binDir
            };
        }

        // =====================================================================
        //  Engine control
        // =====================================================================

        private void OnStartClicked()
        {
            if (!_binReady || _probeRunning) return;
            if (_engineActive) StopEngine(true);
            else StartEngine(true);
        }

        private void StartEngine(bool log)
        {
            if (!_binReady || _closing || _probeRunning) return;
            if (_engine != null) StopEngine(false);
            var settings = BuildSettings();
            StreamEngine engineRef = null;
            Action<EngineState> onState = st => OnEngineState(engineRef, st);
            engineRef = new StreamEngine(settings, onState, OnEngineLog);
            _engine = engineRef;
            _engineActive = true;
            _engine.Start();
            _modeSeg.SetEnabled(false);
            UpdateSettingsEnabled();
            if (_mode == StreamMode.Wireless) _ipPanel.Visibility = Visibility.Collapsed;
            _startBtn.SetStyle("stop");
            _startBtn.SetLabel("Stop Sharing");
            // Clear the live view until the engine reports in.
            _spark.Clear();
            _mbpsText.Text = "0.0";
            _elapsedText.Text = "00:00";
            _liveWatch.Reset();
            if (log) LogLine("Sharing started (" + (_mode == StreamMode.Usb ? "USB cable" : "Wi-Fi") + ", " + settings.Fps + " fps, " + settings.MaxWidth + "x" + settings.MaxHeight + " max, up to " + settings.MaxBitrate + ").");
        }

        private void StopEngine(bool log)
        {
            _engineActive = false;
            var e = _engine;
            _engine = null;
            if (e != null)
            {
                try { e.Stop(); } catch { }
            }
            _modeSeg.SetEnabled(true);
            UpdateSettingsEnabled();
            if (_statsTimer != null) _statsTimer.Stop();
            if (log) LogLine("Sharing stopped.");
            if (_closing) return;
            if (_binReady && _uiState.Phase == EnginePhase.Error) { SetButton("start", "Start Sharing"); return; }
            SetIdleUi();
            SetButton("start", "Start Sharing");
        }

        private void OnEngineLog(string message)
        {
            if (_closing) return;
            Dispatcher.BeginInvoke(new Action(() => LogLine(message)));
        }

        private void OnEngineState(StreamEngine source, EngineState state)
        {
            if (_closing) return;
            Dispatcher.BeginInvoke(new Action(() =>
            {
                if (_closing || !ReferenceEquals(_engine, source)) return;
                ApplyState(state);
            }));
        }

        private void SetButton(string style, string label)
        {
            _startBtn.SetStyle(style);
            _startBtn.SetLabel(label);
        }

        private void SetIdleUi()
        {
            if (_probeRunning) { ApplyTestingState(); return; }
            ApplyState(new EngineState
            {
                Phase = EnginePhase.Idle, Tone = StateTone.Idle, Mode = _mode, Title = IdleTitle, Detail = "",
                EncoderLabel = IdleEncoderLabel(),
                LanIp = _mode == StreamMode.Wireless ? FirstLanIp() : "", Port = _port
            });
        }

        private void ApplyTestingState()
        {
            ApplyState(new EngineState
            {
                Phase = EnginePhase.Idle, Tone = StateTone.Accent, Mode = _mode, Title = TestingTitle, Detail = TestingDetail,
                EncoderLabel = TestingEncoderLabel,
                LanIp = _mode == StreamMode.Wireless ? FirstLanIp() : "", Port = _port
            });
        }

        // Encoder named in the idle card: the start-up test winner for Auto, or what a manual choice
        // will really use (a hardware encoder the test could not start falls back to the CPU encoder).
        private string IdleEncoderLabel()
        {
            if (_probeRunning) return TestingEncoderLabel;
            string want = _configs[(int)_mode].EncoderKey;
            EncoderReport report = _encoderReport;
            if (want == "auto") return report != null && report.Best != null ? report.Best.Label : "";
            if (report != null)
            {
                EncoderScore score = report.Find(want);
                if (score == null) return EncoderProbe.LabelForKey(want);
                if (score.Works) return score.Label;
                if (want != "x264") return "CPU (libx264)";
            }
            return EncoderProbe.LabelForKey(want);
        }

        private string FirstLanIp()
        {
            var ips = StreamEngine.GetLanAddresses();
            return ips.Count > 0 ? ips[0] : "";
        }

        private static string EncoderSummary(string label)
        {
            if (label == TestingEncoderLabel) return "Encoder: Testing\u2026";
            if (string.IsNullOrEmpty(label)) return "Encoder: Auto";
            if (label == "NVIDIA NVENC") return "Encoder: NVIDIA";
            if (label == "Intel Quick Sync") return "Encoder: Quick Sync";
            if (label == "AMD hardware encoder") return "Encoder: AMD";
            if (label == "CPU (libx264)") return "Encoder: CPU";
            return "Encoder: " + label;
        }

        private void ShowDetail(string detail)
        {
            bool show = !string.IsNullOrEmpty(detail);
            var vis = show ? Visibility.Visible : Visibility.Collapsed;
            if (_statusDetail.Visibility != vis)
            {
                _statusDetail.Visibility = vis;
                if (show) _statusDetail.BeginAnimation(OpacityProperty, Ui.Anim(1, 160, 0, Ui.EaseOut(), 0));
            }
            if (show && _statusDetail.Text != detail) _statusDetail.Text = detail;
        }

        private void ApplyState(EngineState state)
        {
            if (state == null) return;
            _uiState = state;
            StreamMode mode = state.Mode;

            // --- status dot + pill
            UiRole dotRole = UiRole.Green;
            bool pulsing = false;
            double period = 1.8;
            switch (state.Tone)
            {
                case StateTone.Live: dotRole = UiRole.Green; pulsing = true; period = 1.3; break;
                case StateTone.Accent: dotRole = UiRole.Accent; pulsing = true; period = 1.4; break;
                case StateTone.Attention: dotRole = UiRole.Orange; pulsing = true; period = 1.5; break;
                case StateTone.Error: dotRole = UiRole.Red; pulsing = false; break;
                default:
                    // Idle: the calm green "Ready to Connect" dot from the mockup.
                    dotRole = state.Title == IdleTitle ? UiRole.Green : UiRole.TextTertiary;
                    pulsing = state.Title != IdleTitle && state.Title != "Stopped";
                    break;
            }
            _dot.SetRole(dotRole, pulsing, period);

            if (_statusTitle.Text != state.Title)
            {
                _statusTitle.Text = state.Title;
                if (!_closing && IsLoaded) _statusPill.BeginAnimation(OpacityProperty, new DoubleAnimation(0.55, 1.0, TimeSpan.FromMilliseconds(180)) { EasingFunction = Ui.EaseOut() });
            }

            // Idle-ready has no detail line (matches the mockup); everything else explains itself.
            bool hideDetail = state.Title == IdleTitle && state.Tone == StateTone.Idle;
            ShowDetail(hideDetail ? "" : state.Detail);

            // --- encoder summary
            _encoderText.Text = EncoderSummary(state.EncoderLabel);
            // While sharing with Auto, remember when the engine fell back to another encoder than the test
            // winner (hardware encoder stopped before the first frame), so the Encoder row names the one in use.
            if (state.Phase == EnginePhase.Streaming)
            {
                EncoderReport rep = _encoderReport;
                string bestLabel = rep != null && rep.Best != null ? rep.Best.Label : "";
                bool fellBack = !string.IsNullOrEmpty(state.EncoderLabel) && state.EncoderLabel != bestLabel && state.EncoderLabel != TestingEncoderLabel;
                _autoFallbackLabel = fellBack ? state.EncoderLabel : "";
            }
            else if (_engine == null)
            {
                _autoFallbackLabel = "";
            }
            UpdateAdvancedRow();

            bool live = state.Phase == EnginePhase.Streaming;
            bool usb = mode == StreamMode.Usb;

            // --- address panel (Wi-Fi, before going live)
            bool showIp = !usb && !live && state.Phase != EnginePhase.Error && !string.IsNullOrEmpty(state.LanIp);
            if (showIp && _ipPanel.Visibility != Visibility.Visible)
            {
                _ipPanel.Visibility = Visibility.Visible;
                _ipPanel.BeginAnimation(OpacityProperty, Ui.Anim(1, 180, 0, Ui.EaseOut(), 0));
            }
            else if (!showIp && _ipPanel.Visibility == Visibility.Visible)
            {
                _ipPanel.Visibility = Visibility.Collapsed;
            }
            if (showIp)
            {
                int port = state.Port > 0 ? state.Port : _port;
                string addr = state.LanIp + ":" + port;
                if (_ipText.Text != addr) _ipText.Text = addr;
                var others = new List<string>();
                if (state.OtherLanIps != null)
                {
                    foreach (var other in state.OtherLanIps)
                        if (!string.IsNullOrEmpty(other)) others.Add(other + ":" + port);
                }
                if (others.Count > 0)
                {
                    _ipOthers.Text = "Other adapters: " + string.Join(", ", others.ToArray());
                    _ipOthers.Visibility = Visibility.Visible;
                }
                else _ipOthers.Visibility = Visibility.Collapsed;
            }

            // --- live statistics panel
            if (live)
            {
                if (_statsPanel.Visibility != Visibility.Visible)
                {
                    _statsPanel.Visibility = Visibility.Visible;
                    _statsPanel.BeginAnimation(OpacityProperty, Ui.Anim(1, 180, 0, Ui.EaseOut(), 0));
                    _ipPanel.Visibility = Visibility.Collapsed;
                    _liveWatch.Restart();
                    _spark.Clear();
                    _mbpsText.Text = "0.0";
                    _elapsedText.Text = "00:00";
                    if (_statsTimer != null && !_statsTimer.IsEnabled) _statsTimer.Start();
                }
            }
            else if (_statsPanel.Visibility == Visibility.Visible)
            {
                if (_statsTimer != null) _statsTimer.Stop();
                _statsPanel.Visibility = Visibility.Collapsed;
                _liveWatch.Reset();
            }

            // --- button + lock state mirror the engine
            if (state.Phase == EnginePhase.Error)
            {
                _engineActive = false;
                _modeSeg.SetEnabled(true);
                UpdateSettingsEnabled();
                SetButton("start", "Start Sharing");
            }
            else if (_engineActive)
            {
                _startBtn.SetStyle("stop");
                _startBtn.SetLabel("Stop Sharing");
            }
        }

        // =====================================================================
        //  Live statistics
        // =====================================================================

        private void OnStatsTick()
        {
            if (_engine == null || !_engine.IsStreaming)
            {
                if (_engine == null || !_engineActive) { if (_statsTimer != null) _statsTimer.Stop(); }
                return;
            }
            double mbps = _engine.SampleMbps();
            _mbpsText.Text = mbps.ToString("0.0", CultureInfo.InvariantCulture);
            // The first half second can contain a pipe-filling burst; keep it out of the graph.
            if (_liveWatch.ElapsedMilliseconds < 900) return;
            _spark.Push(mbps);
            double secs = _engine.StreamSeconds();
            TimeSpan t = TimeSpan.FromSeconds(Math.Max(0, secs));
            _elapsedText.Text = ((int)t.TotalMinutes).ToString("00") + ":" + t.Seconds.ToString("00");
        }

        // =====================================================================
        //  Copy, activity log
        // =====================================================================

        private void CopyAddress()
        {
            string address = _ipText.Text;
            if (string.IsNullOrEmpty(address)) return;
            try { Clipboard.SetText(address); } catch { }
            _copyLabel.Text = "Copied";
            var t = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(1500) };
            t.Tick += (s, e) => { t.Stop(); if (_copyLabel != null) _copyLabel.Text = "Copy"; };
            t.Start();
        }

        private void ToggleActivity()
        {
            _activityOpen = !_activityOpen;
            _activityChevron.BeginAnimation(RotateTransform.AngleProperty, Ui.Anim(_activityOpen ? 90 : 0, 180, 0, Ui.EaseOut()));
            if (_activityOpen)
            {
                RebuildLog();
                if (_activityBody.Visibility != Visibility.Visible)
                {
                    _activityBody.Visibility = Visibility.Visible;
                    _activityBody.BeginAnimation(HeightProperty, new DoubleAnimation(0, ActivityBodyHeight, TimeSpan.FromMilliseconds(210)) { EasingFunction = Ui.EaseOut() });
                }
                Dispatcher.BeginInvoke(new Action(() => { try { _logScroll.ScrollToEnd(); } catch { } }), DispatcherPriority.Background);
            }
            else
            {
                double from = _activityBody.ActualHeight > 0 ? _activityBody.ActualHeight : ActivityBodyHeight;
                var a = new DoubleAnimation(from, 0, TimeSpan.FromMilliseconds(160)) { EasingFunction = Ui.EaseInOut() };
                a.Completed += (s, e) =>
                {
                    if (_activityOpen) return;
                    _activityBody.BeginAnimation(HeightProperty, null);
                    _activityBody.Height = 0;
                    _activityBody.Visibility = Visibility.Collapsed;
                };
                _activityBody.BeginAnimation(HeightProperty, a);
            }
        }

        private void UpdateActivityLabel()
        {
            if (_activityLabel == null) return;
            _activityLabel.Text = "Activity (" + _log.Count + ")";
        }

        private static TextBlock MakeLogText(string line)
        {
            return new TextBlock
            {
                Text = line, FontSize = 11.5, FontFamily = Ui.MonoFont, Foreground = Ui.Brush(UiRole.TextSecondary),
                TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 2, 0, 3), LineHeight = 16,
                LineStackingStrategy = LineStackingStrategy.BlockLineHeight
            };
        }

        private void LogLine(string message)
        {
            if (_closing) return;
            string line = DateTime.Now.ToString("HH:mm:ss") + "  " + message;
            _log.Add(line);
            while (_log.Count > MaxLogLines) _log.RemoveAt(0);
            UpdateActivityLabel();
            if (_logPanel == null) return;
            // Keep the panel light: only touch the list when Activity is open; otherwise rebuild on open.
            if (_activityOpen) AppendLogLine(line);
        }

        private void AppendLogLine(string line)
        {
            var tb = MakeLogText(line);
            tb.BeginAnimation(OpacityProperty, Ui.Anim(1, 140, 0, Ui.EaseOut(), 0));
            _logPanel.Children.Add(tb);
            while (_logPanel.Children.Count > MaxLogLines) _logPanel.Children.RemoveAt(0);
            if (_logScroll != null)
            {
                try { _logScroll.ScrollToEnd(); } catch { }
            }
        }

        private void RebuildLog()
        {
            _logPanel.Children.Clear();
            var recent = _log.Count > MaxLogLines ? _log.GetRange(_log.Count - MaxLogLines, MaxLogLines) : _log;
            foreach (var line in recent) _logPanel.Children.Add(MakeLogText(line));
        }

        // =====================================================================
        //  Shutdown
        // =====================================================================

        private void OnClosing(object sender, System.ComponentModel.CancelEventArgs e)
        {
            _closing = true;
            try { if (_statsTimer != null) _statsTimer.Stop(); } catch { }
            try { if (_themeTimer != null) _themeTimer.Stop(); } catch { }
            try { if (_probeCts != null) _probeCts.Cancel(); } catch { }
            try { if (_source != null) _source.RemoveHook(WndProc); } catch { }
            var engine = _engine;
            _engine = null;
            _engineActive = false;
            if (engine != null) { try { engine.Stop(); } catch { } }
        }
    }
}
