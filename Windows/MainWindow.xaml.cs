using System;
using System.Collections.Generic;
using System.Collections.Specialized;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text.Json;
using System.Diagnostics;
using Microsoft.Win32;
using System.Threading.Tasks;
using System.Threading;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Documents;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using Microsoft.Data.Sqlite;

namespace ClipVault
{
    public partial class MainWindow : Window
    {
        private enum HistoryTab { Text, Pictures, Files, Trash }
        private HistoryTab currentTab = HistoryTab.Text;

        private readonly string dataFolder = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ClipVault");
        private readonly string databasePath;
        private readonly string imagesFolder;
        private readonly string filesFolder;
        private const long MaxFileBytes = 5L * 1024 * 1024 * 1024;
        private readonly string settingsPath;
        private AppPreferences preferences = new();
        private bool isSettingsOpen;
        private bool settingStartupCheckbox;
        private double uiScale = 1;
        private bool previewOpen;
        private int previewLoadVersion;
        private bool exitRequested;
        private TrayIconService? trayIcon;
        private readonly SemaphoreSlim fileCaptureGate = new(1, 1);

        public sealed class AppPreferences
        {
            public AppPreferences() { }
            public string Language { get; set; } = "en";
            public string Theme { get; set; } = "purple";
            public int Scale { get; set; } = 100;
            // Explicit permission to exchange existing and future clipboard text over paired-device links.
            public bool P2PTextSharingConsent { get; set; } = false;
            public bool SyncPictures { get; set; } = true;
            public bool SyncFiles { get; set; } = true;
            public bool AutoCaptureText { get; set; } = true;
            public bool AutoCapturePictures { get; set; } = true;
            public bool AutoCaptureFiles { get; set; } = true;
        }

        private bool IsArabic => preferences.Language == "ar";
        private string T(string english, string arabic) => IsArabic ? arabic : english;
        private sealed class BatchObservableCollection<T> : ObservableCollection<T>
        {
        }

        private readonly BatchObservableCollection<ClipboardEntry> visibleEntries = new();
        private ICollectionView? itemsView;
        private readonly Dictionary<string, BitmapSource> thumbnailCache = new();
        private readonly object thumbnailCacheLock = new();
        private bool historyDatabaseReady;
        private int historyLoadVersion;
        private CancellationTokenSource? historyLoadCancellation;
        private bool tabTransitionPending;

        private const int HOTKEY_ID = 9000;
        private const int WM_HOTKEY = 0x0312;
        private const int WM_CLIPBOARDUPDATE = 0x031D;
        private const int DWMWA_WINDOW_CORNER_PREFERENCE = 33;
        private const int DWMWCP_ROUND = 2;
        private const uint MOD_CONTROL = 0x0002;
        private const uint MOD_SHIFT = 0x0004;
        private const byte VK_CONTROL = 0x11;
        private const byte VK_V = 0x56;
        private const uint KEYEVENTF_KEYUP = 0x0002;
        private const uint MONITOR_DEFAULTTONEAREST = 2;

        private IntPtr windowHandle;
        private IntPtr previousWindow;
        private HwndSource? windowSource;
        private bool clipboardListenerRegistered;
        private uint lastClipboardSequence;
        private uint ignoredClipboardSequence;
        private DispatcherTimer? clipboardFallbackTimer;

        private ScrollViewer? historyScrollViewer;
        private ScrollViewer? activeSmoothScrollViewer;
        // One WPF animation clock drives the scroll while a wheel burst is active.
        // Wheel input only changes the destination; it NEVER restarts easing.
        // WPF updates the dependency property before layout (not during Rendering),
        // so scrolling does not trigger an extra layout pass inside a render callback.
        private static readonly DependencyProperty SmoothScrollClockProperty =
            DependencyProperty.Register("SmoothScrollClock", typeof(double),
                typeof(MainWindow), new PropertyMetadata(0d, OnSmoothScrollClockChanged));
        private const double ScrollSpringResponseSeconds = 0.110;
        private bool smoothScrollActive;
        private double smoothScrollPosition;
        private double smoothScrollVelocity;
        private double smoothScrollTarget;
        private long smoothScrollLastTick;

        private Point dragStartPoint;
        private ClipboardEntry? dragEntry;
        private ListBoxItem? draggedContainer;
        private AdornerLayer? dragAdornerLayer;
        private DragPreviewAdorner? dragPreview;

        // Sweep-select works with content, checkboxes, wheel scrolling and virtualized rows.
        private ClipboardEntry? sweepAnchor;
        private Point sweepStartPoint;
        private bool sweepInProgress;
        private bool suppressPasteThisMouseUp;
        private DispatcherTimer? sweepAutoScrollTimer;

        // Dialogs are overlaid in our own window instead of native white MessageBoxes.
        private TaskCompletionSource<bool>? pendingDialog;
        private int dialogVersion;
        private bool searchPanelOpen;
        private int searchTransitionVersion;
        private readonly DispatcherTimer searchDebounce = new() { Interval = TimeSpan.FromMilliseconds(115) };

        // Prevent Windows clipboard format updates from recording the same snip twice.
        private string? latestImageHash;
        private DateTime latestImageTimeUtc;
        private static readonly TimeSpan ImageDedupWindow = TimeSpan.FromSeconds(8);

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint modifiers, uint key);

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool UnregisterHotKey(IntPtr hWnd, int id);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern IntPtr GetForegroundWindow();

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool SetForegroundWindow(IntPtr hWnd);

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool IsWindow(IntPtr hWnd);

        [DllImport("user32.dll")]
        private static extern void keybd_event(byte key, byte scan, uint flags, UIntPtr extraInfo);

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool AddClipboardFormatListener(IntPtr hWnd);

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool RemoveClipboardFormatListener(IntPtr hWnd);

        [DllImport("user32.dll")]
        private static extern uint GetClipboardSequenceNumber();

        [DllImport("user32.dll")]
        private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);

        [DllImport("user32.dll")]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool GetGUIThreadInfo(uint idThread, ref GuiThreadInfo info);

        [DllImport("user32.dll")]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool ClientToScreen(IntPtr hWnd, ref NativePoint point);

        [DllImport("user32.dll")]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool GetCursorPos(out NativePoint point);

        [DllImport("user32.dll")]
        private static extern IntPtr MonitorFromPoint(NativePoint point, uint flags);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool GetMonitorInfo(IntPtr monitor, ref MonitorInfo info);

        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(
            IntPtr hwnd, int attribute, ref int value, int valueSize);

        [StructLayout(LayoutKind.Sequential)]
        private struct NativePoint { public int X; public int Y; public NativePoint(int x, int y) { X = x; Y = y; } }

        [StructLayout(LayoutKind.Sequential)]
        private struct NativeRect { public int Left; public int Top; public int Right; public int Bottom; }

        [StructLayout(LayoutKind.Sequential)]
        private struct GuiThreadInfo
        {
            public int cbSize;
            public uint flags;
            public IntPtr hwndActive, hwndFocus, hwndCapture, hwndMenuOwner, hwndMoveSize, hwndCaret;
            public NativeRect rcCaret;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        private struct MonitorInfo
        {
            public int cbSize;
            public NativeRect rcMonitor;
            public NativeRect rcWork;
            public uint dwFlags;
        }

        private sealed class ClipboardEntry : INotifyPropertyChanged
        {
            private bool isSelected;
            private bool isReorderPlaceholder;
            public bool IsReorderPlaceholder
            {
                get => isReorderPlaceholder;
                set { if (isReorderPlaceholder == value) return; isReorderPlaceholder = value;
                    PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(IsReorderPlaceholder))); }
            }
            public string KindLabel { get; init; } = "";
            private string displayDate = "";
            public string Timestamp { get; init; } = "";
            public FlowDirection ContentDirection => TextReadingDirection.Detect(Content);
            public TextAlignment ContentAlignment { get; init; } = TextAlignment.Left;
            public HorizontalAlignment ContentHorizontalAlignment => ContentAlignment == TextAlignment.Right
                ? HorizontalAlignment.Right : HorizontalAlignment.Left;
            public FileTypeIcons.Spec FileIcon => FileTypeIcons.For(Content, IsFolder);
            public string DisplayDate
            {
                get => displayDate;
                set { if (displayDate == value) return; displayDate = value;
                    PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(DisplayDate))); }
            }
            public long Id { get; set; }
            private string content = "";
            public string Content { get => content; set { content = value; cardText = null; } }
            public bool IsPinned { get; set; }
            public bool IsPicture { get; set; }
            public bool IsFile { get; set; }
            public bool IsFolder { get; set; }
            public string ImageFile { get; set; } = "";
            private BitmapSource? thumbnail;
            private bool thumbnailRequested;
            public Func<string, BitmapSource?>? ThumbnailProvider { get; set; }
            // Image bindings never decode from disk on the UI thread.
            public BitmapSource? Thumbnail
            {
                get
                {
                    if (thumbnail == null && !thumbnailRequested && ThumbnailProvider is { } provider)
                    {
                        thumbnailRequested = true;
                        _ = RequestThumbnailAsync(provider, ImageFile);
                    }
                    return thumbnail;
                }
            }
            private async Task RequestThumbnailAsync(Func<string, BitmapSource?> provider, string path)
            {
                try
                {
                    thumbnail = await Task.Run(() => provider(path));
                    PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(Thumbnail)));
                }
                catch (Exception ex) { Debug.WriteLine("Thumbnail load failed: " + ex.Message); }
            }
            public string DisplayContent => IsFolder ? "📁 " + Content : IsFile ? "📄 " + Content : Content;
            private string? cardText;
            public string CardText => cardText ??= BuildCardText(DisplayContent);
            public bool ContentClipped { get; set; }
            public bool CardTextClipped => ContentClipped || !string.Equals(CardText, DisplayContent, StringComparison.Ordinal);
            public Func<long>? SizeBytesProvider { get; set; }
            private long? cachedSize;
            private bool sizeRequested;
            public string SizeBadge
            {
                get
                {
                    if (!(IsFile || IsPicture || IsFolder)) return "";
                    if (!cachedSize.HasValue && !sizeRequested && SizeBytesProvider is { } provider)
                    {
                        sizeRequested = true;
                        _ = RequestSizeAsync(provider);
                    }
                    if (!cachedSize.HasValue) return "…";
                    long size = cachedSize.Value;
                    if (size >= 1073741824L) return $"{size / 1073741824d:0.##} GB";
                    if (size >= 1048576L) return $"{size / 1048576d:0.#} MB";
                    return $"{size / 1024d:0.#} KB";
                }
            }
            private async Task RequestSizeAsync(Func<long> provider)
            {
                try { cachedSize = Math.Max(0L, await Task.Run(provider)); }
                catch { cachedSize = 0L; }
                PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(SizeBadge)));
            }
            public bool IsSelected
            {
                get => isSelected;
                set
                {
                    if (isSelected == value) return;
                    isSelected = value;
                    PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(IsSelected)));
                }
            }
            public event PropertyChangedEventHandler? PropertyChanged;
        }

        public MainWindow() : this(initializeServices: true) { }

        internal MainWindow(bool initializeServices)
        {
            databasePath = Path.Combine(dataFolder, "clipboard.db");
            imagesFolder = Path.Combine(dataFolder, "Images");
            filesFolder = Path.Combine(dataFolder, "Files");
            settingsPath = Path.Combine(dataFolder, "settings.json");
            InitializeComponent();
            HistoryList.PreviewMouseWheel += HistoryList_PreviewMouseWheel;
            if (!initializeServices) return;
            Activated += (_, _) => RefreshHistoryDateClock();
            RefreshHistoryDateClock();
            InitializeScaleSlider();
            PreviewMouseUp += (_, e) => HandlePanMouseUp(e);

            LoadPreferences();
            RemoveRetiredAccountState();
            Loaded += (s, e) =>
            {
                UpdateScaleLayout();
                InitializeTrayIcon();
            };
            SourceInitialized += MainWindow_SourceInitialized;
            Deactivated += (_, _) => StopMousePan();
            IsVisibleChanged += (_, _) => { if (!IsVisible) StopMousePan(); };

            // The PNG is optional at runtime. The EXE icon is configured in the project file.
            try
            {
                string iconFile = Path.Combine(AppContext.BaseDirectory, "Assets", "ClipVault.ico");
                if (File.Exists(iconFile))
                    Icon = BitmapFrame.Create(new Uri(iconFile, UriKind.Absolute));
            }
            catch { /* Keep the vector logo if no local icon is installed. */ }

            InitializeDatabase();
            historyDatabaseReady = true;
            StartTrashRetention();
            HistoryList.ItemsSource = visibleEntries;
            itemsView = CollectionViewSource.GetDefaultView(visibleEntries);
            if (itemsView != null) itemsView.Filter = MatchesSearch;

            searchDebounce.Tick += (_, _) =>
            {
                searchDebounce.Stop();
                if (transferPopupOpen && transferHistoryOpen)
                {
                    StopTransferScrollMotion();
                    UpdateTransferDirection();
                    if (SystemParameters.ClientAreaAnimation)
                        TransferRows.BeginAnimation(OpacityProperty,MakeEaseAnimation(.65,1,160));
                }
                else if (!transferPopupOpen) LoadClipboardHistory();
            };
            HistoryList.PreviewMouseDown += HistoryList_PreviewMouseDown;
            HistoryList.AddHandler(ScrollViewer.ScrollChangedEvent,
                new ScrollChangedEventHandler(HistoryList_ScrollChanged));
            sweepAutoScrollTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(24) };
            sweepAutoScrollTimer.Tick += SweepAutoScrollTimer_Tick;
            ApplyPreferences();
            LoadClipboardHistory();
            InitializePeerSync();

        }

        private void MainWindow_SourceInitialized(object? sender, EventArgs e)
        {
            windowHandle = new WindowInteropHelper(this).Handle;
            windowSource = HwndSource.FromHwnd(windowHandle);
            windowSource?.AddHook(WindowMessageHook);

            try
            {
                int rounded = DWMWCP_ROUND;
                DwmSetWindowAttribute(windowHandle, DWMWA_WINDOW_CORNER_PREFERENCE,
                    ref rounded, sizeof(int));
            }
            catch { /* Rounded corners require supported Windows versions. */ }

            if (!RegisterHotKey(windowHandle, HOTKEY_ID, MOD_CONTROL | MOD_SHIFT, 0x56))
                _ = ShowAppDialogAsync("Shortcut unavailable",
                    "Ctrl + Shift + V is already being used by another application.",
                    "Got it", requireConfirmation: false);

            lastClipboardSequence = GetClipboardSequenceNumber();
            clipboardListenerRegistered = AddClipboardFormatListener(windowHandle);
            if (!clipboardListenerRegistered)
            {
                // Fallback for systems where the clipboard listener cannot be registered.
                clipboardFallbackTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
                clipboardFallbackTimer.Tick += (s, args) => CheckClipboardSequence();
                clipboardFallbackTimer.Start();
            }
        }

        private IntPtr WindowMessageHook(IntPtr hwnd, int msg, IntPtr wParam,
            IntPtr lParam, ref bool handled)
        {
            if (msg == 0x001E) // WM_TIMECHANGE: re-evaluate local calendar labels after a clock change.
            {
                RefreshHistoryDateClock();
            }
            else if (msg == WM_CLIPBOARDUPDATE)
            {
                CheckClipboardSequence();
            }
            else if (msg == WM_HOTKEY && wParam.ToInt32() == HOTKEY_ID)
            {
                IntPtr active = GetForegroundWindow();
                previousWindow = active != windowHandle ? active : IntPtr.Zero;
                PositionNearTypingCaret(previousWindow);
                if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
                Show();
                Activate();
                handled = true;
            }
            return IntPtr.Zero;
        }

        // Windows caret location where available, otherwise mouse pointer location.
        // The popup is clamped to the current monitor's usable work area.
        private void PositionNearTypingCaret(IntPtr activeWindow)
        {
            NativePoint anchor;
            if (!TryGetCaretScreenPosition(activeWindow, out anchor) && !GetCursorPos(out anchor))
                return;

            IntPtr monitor = MonitorFromPoint(anchor, MONITOR_DEFAULTTONEAREST);
            var info = new MonitorInfo { cbSize = Marshal.SizeOf<MonitorInfo>() };
            if (monitor == IntPtr.Zero || !GetMonitorInfo(monitor, ref info)) return;

            var source = PresentationSource.FromVisual(this) as HwndSource;
            Matrix transform = source?.CompositionTarget?.TransformFromDevice ?? Matrix.Identity;
            Point caret = transform.Transform(new Point(anchor.X, anchor.Y));
            Point workTopLeft = transform.Transform(new Point(info.rcWork.Left, info.rcWork.Top));
            Point workBottomRight = transform.Transform(new Point(info.rcWork.Right, info.rcWork.Bottom));

            double popupW = Math.Min(Width, workBottomRight.X - workTopLeft.X);
            double popupH = Math.Min(Height, workBottomRight.Y - workTopLeft.Y);
            if (double.IsNaN(popupW) || double.IsNaN(popupH) || popupW < 1 || popupH < 1)
                return;

            // Prefer the right of the caret; otherwise show to its left.
            double x = caret.X + 18;
            if (x + popupW > workBottomRight.X)
                x = caret.X - popupW - 18;

            // Prefer below the caret; otherwise show above it.
            double y = caret.Y + 16;
            if (y + popupH > workBottomRight.Y)
                y = caret.Y - popupH - 16;

            Left = Math.Clamp(x, workTopLeft.X, Math.Max(workTopLeft.X, workBottomRight.X - popupW));
            Top = Math.Clamp(y, workTopLeft.Y, Math.Max(workTopLeft.Y, workBottomRight.Y - popupH));
            WindowStartupLocation = WindowStartupLocation.Manual;
        }

        private static bool TryGetCaretScreenPosition(IntPtr activeWindow, out NativePoint caretPoint)
        {
            caretPoint = default;
            if (activeWindow == IntPtr.Zero) return false;
            uint threadId = GetWindowThreadProcessId(activeWindow, out _);
            var info = new GuiThreadInfo { cbSize = Marshal.SizeOf<GuiThreadInfo>() };
            if (threadId == 0 || !GetGUIThreadInfo(threadId, ref info) || info.hwndCaret == IntPtr.Zero)
                return false;
            var p = new NativePoint(info.rcCaret.Left, info.rcCaret.Bottom);
            if (!ClientToScreen(info.hwndCaret, ref p)) return false;
            caretPoint = p;
            return true;
        }

        private void Header_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
        {
            if (e.ChangedButton != MouseButton.Left || e.Handled) return;
            // Native WindowChrome handles the caption. This is a fallback when the
            // click originates from header content, not one of its action buttons.
            if (FindAncestor<Button>(e.OriginalSource as DependencyObject) != null ||
                FindAncestor<System.Windows.Controls.Primitives.TextBoxBase>(e.OriginalSource as DependencyObject) != null) return;
            if (e.ClickCount == 2)
            {
                WindowState = WindowState == WindowState.Maximized
                    ? WindowState.Normal : WindowState.Maximized;
                e.Handled = true;
                return;
            }
            try { DragMove(); e.Handled = true; } catch (InvalidOperationException) { }
        }

        private void MinimizeButton_Click(object sender, RoutedEventArgs e) => HideToTray();
        // Closing hides the window; the clipboard listener and sync timer continue.
        private void CloseButton_Click(object sender, RoutedEventArgs e) => HideToTray();

        protected override void OnClosing(CancelEventArgs e)
        {
            if (!exitRequested)
            {
                e.Cancel = true;
                HideToTray();
                return;
            }
            base.OnClosing(e);
        }

        private void InitializeTrayIcon()
        {
            if (trayIcon != null) return;
            trayIcon = new TrayIconService(
                AppContext.BaseDirectory,
                () => Dispatcher.BeginInvoke(new Action(OpenFromTray)),
                () => Dispatcher.BeginInvoke(new Action(SyncFromTray)),
                () => Dispatcher.BeginInvoke(new Action(ExitApplication)));
        }

        private void HideToTray()
        {
            if (exitRequested) return;
            Hide();
            // No Shutdown here: clipboard monitoring continues while hidden.
        }

        private void OpenFromTray()
        {
            if (WindowState == WindowState.Minimized)
                WindowState = WindowState.Normal;
            Show();
            Activate();
        }

        private async void SyncFromTray()
        {
            if (peerSync?.PeerCount > 0) await SyncPairedDevicesAsync(true);
            else { OpenFromTray(); ToggleSettings(true); }

        }

        private void ExitApplication()
        {
            exitRequested = true;
            Close();
            Application.Current.Shutdown();
        }

        // Mouse side buttons navigate Text → Pictures → Files → Trash.
        // Back (XButton1) moves down; Forward (XButton2) moves up, with wrapping.
        private void Window_PreviewMouseDown(object sender, MouseButtonEventArgs e)
        {
            if (e.ChangedButton is MouseButton.XButton1 or MouseButton.XButton2 && IsPopupNavigationBlocked())
            { e.Handled = true; return; }
            if (HandlePanMouseDown(e)) return;
            if (e.ChangedButton is not (MouseButton.XButton1 or MouseButton.XButton2))
                return;
            if (DialogOverlay.Visibility == Visibility.Visible || previewOpen)
                return;
            if (isSettingsOpen) ToggleSettings(false);
            int next = (int)CycleHistoryTab(currentTab, MouseNavigationDirection(e.ChangedButton));
            if (next != (int)currentTab) SwitchTab((HistoryTab)next);
            e.Handled = true;
        }

        private void SearchToggleButton_Click(object sender, RoutedEventArgs e)
        {
            ToggleSearchPanel(!searchPanelOpen);
            PulseSearchIcon();
        }

        private void CloseSearchButton_Click(object sender, RoutedEventArgs e)
        {
            // The X inside the search box closes it; it doesn't just clear text.
            ToggleSearchPanel(false);
            PulseSearchIcon();
        }

        private void PulseSearchIcon()
        {
            if (SearchGlyph.RenderTransform is not ScaleTransform scale) return;
            scale.BeginAnimation(ScaleTransform.ScaleXProperty,
                new DoubleAnimation(1.0, 1.22, TimeSpan.FromMilliseconds(100))
                { AutoReverse = true, EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut } });
            scale.BeginAnimation(ScaleTransform.ScaleYProperty,
                new DoubleAnimation(1.0, 1.22, TimeSpan.FromMilliseconds(100))
                { AutoReverse = true, EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut } });
        }

        private static DoubleAnimation MakeEaseAnimation(double from, double to, int ms) =>
            new(from, to, TimeSpan.FromMilliseconds(ms))
            {
                EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
            };

        private void SearchBox_TextChanged(object sender, TextChangedEventArgs e)
        {
            searchDebounce.Stop();
            searchDebounce.Start();
        }

        private bool MatchesSearch(object value)
        {
            // Search is evaluated against complete stored content by the page query.
            return value is ClipboardEntry;
        }

        private void TextTabButton_Click(object sender, RoutedEventArgs e) => SwitchTab(HistoryTab.Text);
        private void PicturesTabButton_Click(object sender, RoutedEventArgs e) => SwitchTab(HistoryTab.Pictures);
        private void FilesTabButton_Click(object sender, RoutedEventArgs e) => SwitchTab(HistoryTab.Files);
        private void TrashTabButton_Click(object sender, RoutedEventArgs e) => SwitchTab(HistoryTab.Trash);

        private void SwitchTab(HistoryTab newTab)
        {
            SetTransferPopupOpen(false);
            StopMousePan();
            if (isSettingsOpen) ToggleSettings(false);
            AnimateTabChange(newTab);
            if (currentTab == newTab) return;
            CancelSweepSelection();
            currentTab = newTab;
            UpdateSearchHint();
            searchDebounce.Stop();
            if (SearchBox.Text.Length > 0) SearchBox.Clear();
            // Do not display stale cards from the previous tab while its
            // replacement snapshot is being fetched in the background.
            tabTransitionPending = true;
            StopBackToTop();
            RefreshBackToTopButton();
            HistoryList.Visibility = Visibility.Hidden;
            EmptyStatePanel.Visibility = Visibility.Collapsed;
            HistoryHost.BeginAnimation(OpacityProperty, null);
            var slide = HistoryHost.RenderTransform as TranslateTransform;
            slide?.BeginAnimation(TranslateTransform.YProperty, null);
            HistoryHost.Opacity = 0.38;
            if (slide != null) slide.Y = 8;
            LoadClipboardHistory();
        }

        private void AnimateTabChange(HistoryTab tab)
        {
            Button? active = tab switch
            {
                HistoryTab.Text => TextTabButton,
                HistoryTab.Pictures => PicturesTabButton,
                HistoryTab.Files => FilesTabButton,
                _ => TrashTabButton
            };
            if (active != null) PulseNavigationButton(active);
        }

        private static SolidColorBrush MakeBrush(byte r, byte g, byte b)
        {
            var brush = new SolidColorBrush(Color.FromRgb(r, g, b));
            brush.Freeze();
            return brush;
        }

        private void InitializeDatabase()
        {
            Directory.CreateDirectory(dataFolder);
            Directory.CreateDirectory(imagesFolder);
            Directory.CreateDirectory(filesFolder);
            using var connection = Connect();
            using (var create = connection.CreateCommand())
            {
                create.CommandText = @"
                    CREATE TABLE IF NOT EXISTS ClipboardHistory (
                        Id INTEGER PRIMARY KEY AUTOINCREMENT,
                        Content TEXT NOT NULL,
                        CreatedAt TEXT NOT NULL
                    );";
                create.ExecuteNonQuery();
            }
            var existingColumns = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            using (var pragma = connection.CreateCommand())
            {
                pragma.CommandText = "PRAGMA table_info(ClipboardHistory);";
                using var reader = pragma.ExecuteReader();
                while (reader.Read()) existingColumns.Add(reader.GetString(1));
            }
            var migrations = new (string Name, string Definition)[]
            {
                ("IsPinned", "INTEGER NOT NULL DEFAULT 0"),
                ("SortOrder", "INTEGER"),
                ("UnpinnedSortOrder", "INTEGER"),
                ("IsDeleted", "INTEGER NOT NULL DEFAULT 0"),
                ("DeletedAt", "TEXT"),
                ("ItemType", "TEXT NOT NULL DEFAULT 'Text'"),
                ("ImageFile", "TEXT"),
                ("ContentHash", "TEXT"),
                ("SyncId", "TEXT"),
                ("UpdatedAt", "TEXT")
            };
            foreach (var (name, definition) in migrations)
            {
                if (existingColumns.Contains(name)) continue;
                using var alter = connection.CreateCommand();
                alter.CommandText = $"ALTER TABLE ClipboardHistory ADD COLUMN {name} {definition};";
                alter.ExecuteNonQuery();
            }
            using var fill = connection.CreateCommand();
            fill.CommandText = "UPDATE ClipboardHistory SET SortOrder = -Id WHERE SortOrder IS NULL;";
            fill.ExecuteNonQuery();
            using var index = connection.CreateCommand();
            index.CommandText = @"CREATE INDEX IF NOT EXISTS IX_ClipboardHistory_ImageHash
                ON ClipboardHistory (ContentHash, CreatedAt) WHERE ItemType = 'Image';";
            index.ExecuteNonQuery();
            using (var readIds = connection.CreateCommand())
            {
                readIds.CommandText = "SELECT Id FROM ClipboardHistory WHERE SyncId IS NULL OR SyncId = '';";
                var ids = new List<long>();
                using (var reader = readIds.ExecuteReader())
                    while (reader.Read()) ids.Add(reader.GetInt64(0));
                foreach (long id in ids)
                {
                    using var update = connection.CreateCommand();
                    update.CommandText = @"UPDATE ClipboardHistory SET SyncId=$guid,
                        UpdatedAt=COALESCE(UpdatedAt,CreatedAt) WHERE Id=$id;";
                    update.Parameters.AddWithValue("$guid", Guid.NewGuid().ToString("D"));
                    update.Parameters.AddWithValue("$id", id);
                    update.ExecuteNonQuery();
                }
            }
            using (var uuidIndex = connection.CreateCommand())
            {
                uuidIndex.CommandText = "CREATE UNIQUE INDEX IF NOT EXISTS IX_ClipboardHistory_SyncId ON ClipboardHistory (SyncId);";
                uuidIndex.ExecuteNonQuery();
            }
            // Match the common history filters and sort order. Without these
            // SQLite scans/sorts the entire history before applying LIMIT 300.
            using (var historyIndex = connection.CreateCommand())
            {
                historyIndex.CommandText = @"CREATE INDEX IF NOT EXISTS IX_ClipboardHistory_ActiveList
                    ON ClipboardHistory (IsDeleted, ItemType, IsPinned DESC, SortOrder ASC, Id DESC);";
                historyIndex.ExecuteNonQuery();
            }
            using (var trashIndex = connection.CreateCommand())
            {
                trashIndex.CommandText = @"CREATE INDEX IF NOT EXISTS IX_ClipboardHistory_TrashList
                    ON ClipboardHistory (IsDeleted, DeletedAt DESC, Id DESC);";
                trashIndex.ExecuteNonQuery();
            }
            using var updated = connection.CreateCommand();
            // Avoid rewriting every history row on every app startup.
            updated.CommandText = "UPDATE ClipboardHistory SET UpdatedAt=CreatedAt WHERE UpdatedAt IS NULL;";
            updated.ExecuteNonQuery();
            using var tombstones = connection.CreateCommand();
            tombstones.CommandText = @"CREATE TABLE IF NOT EXISTS SyncTombstones (
                SyncId TEXT PRIMARY KEY NOT NULL,
                UpdatedAt TEXT NOT NULL,
                ItemType TEXT
            );";
            tombstones.ExecuteNonQuery();
            var oldTombstoneColumns = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            using (var checkTombstone = connection.CreateCommand())
            {
                checkTombstone.CommandText = "PRAGMA table_info(SyncTombstones);";
                using var reader = checkTombstone.ExecuteReader();
                while (reader.Read()) oldTombstoneColumns.Add(reader.GetString(1));
            }
            if (!oldTombstoneColumns.Contains("ItemType"))
            {
                using var alterTombstone = connection.CreateCommand();
                alterTombstone.CommandText = "ALTER TABLE SyncTombstones ADD COLUMN ItemType TEXT;";
                alterTombstone.ExecuteNonQuery();
            }
            using (var erase = connection.CreateCommand())
            {
                erase.CommandText = @"CREATE TABLE IF NOT EXISTS HistoryEraseState (Id INTEGER PRIMARY KEY, ErasedThrough TEXT);
                    INSERT OR IGNORE INTO HistoryEraseState(Id) VALUES (1);
                    CREATE TABLE IF NOT EXISTS HistoryMediaCleanup (Kind TEXT NOT NULL, Name TEXT NOT NULL, PRIMARY KEY(Kind, Name));
                    CREATE TABLE IF NOT EXISTS HistoryEraseTargets (DeviceId TEXT PRIMARY KEY, ErasedThrough TEXT NOT NULL);";
                erase.ExecuteNonQuery();
            }
            InitializeLocalSyncState(connection);
        }

        private SqliteConnection Connect(bool trackLocalChanges = true)
        {
            var connection = new SqliteConnection($"Data Source={databasePath}");
            connection.Open();
            if (historyDatabaseReady && trackLocalChanges) AttachLocalChangeTracking(connection);
            else DetachLocalChangeTracking(connection);
            return connection;
        }

        private sealed record HistoryRow(long Id, string Content, bool Pinned, string Kind, string ImageFile, string Timestamp, bool ContentClipped = false);
        private sealed record HistorySnapshot(List<HistoryRow> Rows);

        private void LoadClipboardHistory()
        {
            if (!historyDatabaseReady || exitRequested) return;
            if (!Dispatcher.CheckAccess())
            {
                Dispatcher.BeginInvoke(new Action(LoadClipboardHistory));
                return;
            }
            _ = RefreshTabCountsAsync();
            historyLoadCancellation?.Cancel();
            var cancellation = new CancellationTokenSource();
            historyLoadCancellation = cancellation;
            int version = ++historyLoadVersion;
            HistoryTab tab = currentTab;
            string query = SearchBox?.Text?.Trim() ?? "";
            historyRequestedLimit = tabTransitionPending || query != historyQuery ? HistoryPageSize : Math.Max(HistoryPageSize, visibleEntries.Count);
            historyQuery = query;
            historyHasMore = false;
            bool arabic = IsArabic;
            var selected = visibleEntries.Where(x => x.IsSelected).Select(x => x.Id).ToHashSet();
            _ = LoadClipboardHistoryAsync(tab, arabic, selected, version, cancellation);
        }

        private async Task LoadClipboardHistoryAsync(
            HistoryTab tab, bool arabic, HashSet<long> selected, int version,
            CancellationTokenSource cancellation)
        {
            try
            {
                // A SQLite connection is created and used entirely on the worker.
                // Only the final small, batched collection reset touches WPF.
                var timing = Stopwatch.StartNew();
                // Superseded reads return no snapshot. Let the worker handle cancellation
                // so Task.Run does not turn a request cancelled before scheduling into an exception.
                string query = historyQuery;
                int limit = Math.Max(HistoryPageSize, historyRequestedLimit);
                HistorySnapshot? snapshot = await Task.Run(
                    () => ReadHistoryRange(tab, query, limit, cancellation.Token));
                if (snapshot == null || cancellation.IsCancellationRequested || exitRequested ||
                    version != historyLoadVersion || tab != currentTab) return;
                long databaseMs = timing.ElapsedMilliseconds;
                timing.Restart();
                ApplyHistorySnapshot(snapshot, tab, arabic, selected, version);
                Debug.WriteLine($"[ClipVault V2.2] {tab}: {snapshot.Rows.Count} rows, " +
                    $"SQLite {databaseMs} ms, UI apply {timing.ElapsedMilliseconds} ms");
            }
            catch (Exception ex)
            {
                Debug.WriteLine("History refresh failed: " + ex);
                if (version == historyLoadVersion && !exitRequested)
                {
                    tabTransitionPending = false;
                    HistoryList.Visibility = Visibility.Visible;
                    HistoryHost.Opacity = 1;
                    EmptyStatePanel.Visibility = Visibility.Visible;
                    EmptyStateText.Text = T("Could not load history", "تعذر تحميل السجل");
                    HistoryEmptyHint.Text = T("Try opening this page again", "جرّب فتح الصفحة مجددًا");
                }
            }
            finally
            {
                if (ReferenceEquals(historyLoadCancellation, cancellation))
                    historyLoadCancellation = null;
                cancellation.Dispose();
            }
        }

        private HistorySnapshot? ReadHistorySnapshot(HistoryTab tab, CancellationToken token)
        {
            return ReadHistoryPage(tab, "", 0, HistoryPageSize, token);
        }

        private void ConfigureHistoryScrolling(HistoryTab tab, int count)
        {
            // Keep recycling enabled from page one; changing scroll mode as the
            // second page arrives would interrupt fractional wheel movement.
            ScrollViewer.SetCanContentScroll(HistoryList, true);
            // Keep fractional wheel offsets in the text panel. With rounding
            // enabled WPF's virtualizing panel snaps each offset to a pixel.
            if (tab == HistoryTab.Text)
            {
                HistoryList.UseLayoutRounding = false;
                HistoryList.SnapsToDevicePixels = false;
            }
            else
            {
                HistoryList.ClearValue(UseLayoutRoundingProperty);
                HistoryList.ClearValue(SnapsToDevicePixelsProperty);
            }
        }

        private void ApplyHistorySnapshot(
            HistorySnapshot snapshot, HistoryTab tab, bool arabic, HashSet<long> selected, int version)
        {
            if (dragLayoutActive) { historyRefreshAfterDrag = true; return; }
            var entries = CreateHistoryEntries(snapshot, arabic, selected);
            historyOffset = snapshot.Rows.Count;
            historyHasMore = snapshot.Rows.Count >= historyRequestedLimit;
            // A peer refresh can affect another tab without changing this one.
            // Resetting an identical list here would cut off the current wheel motion.
            if (smoothScrollActive && !tabTransitionPending &&
                HistoryList.Visibility == Visibility.Visible && entries.Count == visibleEntries.Count &&
                entries.Zip(visibleEntries).All(pair =>
                    pair.First.Id == pair.Second.Id &&
                    pair.First.Content == pair.Second.Content &&
                    pair.First.ImageFile == pair.Second.ImageFile &&
                    pair.First.IsPinned == pair.Second.IsPinned &&
                    pair.First.DisplayDate == pair.Second.DisplayDate &&
                    pair.First.IsPicture == pair.Second.IsPicture &&
                    pair.First.IsFile == pair.Second.IsFile &&
                    pair.First.IsFolder == pair.Second.IsFolder))
                return;

            if (tabTransitionPending)
            {
                StopBackToTop();
                StopSmoothScroll();
            }
            double savedOffset = FindScrollViewer(HistoryList)?.VerticalOffset ?? 0;
            historyScrollViewer = null;
            var template = (DataTemplate)FindResource(
                tab == HistoryTab.Trash ? "TrashItemTemplate" : "ActiveItemTemplate");
            if (!ReferenceEquals(HistoryList.ItemTemplate, template))
                HistoryList.ItemTemplate = template;
            HistoryList.AllowDrop = tab != HistoryTab.Trash;
            RefreshTabAppearance();

            // Reconcile IDs in place so recycling containers, selections and
            // active scroll animation survive incoming rows; never detach ItemsSource.
            ConfigureHistoryScrolling(tab, entries.Count);
            var removalPositions = TakeHistoryRemovalPositions(tab);
            ReconcileHistoryEntries(entries);
            TextTabLabel.Text = T("Text", "النصوص");
            PicturesTabLabel.Text = T("Pictures", "الصور");
            FilesTabLabel.Text = T("Files", "الملفات");
            TrashTabLabel.Text = T("Trash", "المحذوفات");
            UpdateSelectionState();
            UpdateEmptyState();
            HistoryList.Visibility = Visibility.Visible;
            AnimatePinAfterReload(version);
            AnimateHistoryShiftAfterReload(removalPositions, version);
            if (!tabTransitionPending)
            {
                FindScrollViewer(HistoryList)?.ScrollToVerticalOffset(savedOffset);
                return;
            }
            tabTransitionPending = false;
            historyScrollViewer = FindScrollViewer(HistoryList);
            historyScrollViewer?.ScrollToTop();
            Dispatcher.BeginInvoke(new Action(() =>
            {
                if (version != historyLoadVersion || tab != currentTab || tabTransitionPending) return;
                HistoryHost.BeginAnimation(OpacityProperty, MakeEaseAnimation(0.38, 1, 230));
                if (HistoryHost.RenderTransform is TranslateTransform slide)
                    slide.BeginAnimation(TranslateTransform.YProperty, MakeEaseAnimation(8, 0, 230));
            }), DispatcherPriority.Loaded);
        }

        private List<ClipboardEntry> CreateHistoryEntries(HistorySnapshot snapshot, bool arabic, HashSet<long> selected)
        {
            var entries = new List<ClipboardEntry>(snapshot.Rows.Count);
            var previous = visibleEntries.ToDictionary(x => x.Id);
            foreach (var row in snapshot.Rows)
            {
                bool picture = row.Kind == "Image";
                string imageFile = row.ImageFile;
                string storedContent = row.Content;
                var entry = new ClipboardEntry
                {
                    Id = row.Id,
                    KindLabel = row.Kind switch
                    {
                        "Image" => T("PICTURE", "صورة"), "File" => T("FILE", "ملف"),
                        "Folder" => T("FOLDER", "مجلد"), _ => T("TEXT", "نص")
                    },
                    Timestamp = row.Timestamp,
                    ContentAlignment = arabic ? TextAlignment.Right : TextAlignment.Left,
                    DisplayDate = FormatHistoryDate(row.Timestamp, arabic),
                    ContentClipped = row.ContentClipped,
                    Content = arabic && picture
                        ? storedContent.Replace("Screenshot / copied image", "لقطة شاشة / صورة منسوخة")
                        : storedContent,
                    IsPinned = row.Pinned,
                    IsPicture = picture,
                    IsFile = row.Kind is "File" or "Folder",
                    IsFolder = row.Kind == "Folder",
                    ImageFile = imageFile,
                    ThumbnailProvider = picture ? GetThumbnail : null,
                    SizeBytesProvider = picture ? (() =>
                        { var file = ImagePathFor(imageFile); return File.Exists(file) ? new FileInfo(file).Length : 0; })
                        : row.Kind is "File" or "Folder" ? (() =>
                        {
                            var path = Path.Combine(FileStorePath(imageFile), SafeItemName(storedContent));
                            if (File.Exists(path)) return new FileInfo(path).Length;
                            return Directory.Exists(path) ? MeasureFolder(path, MaxFileBytes) : 0;
                        }) : null,
                    IsSelected = selected.Contains(row.Id)
                };
                // Reuse unchanged models so selection, decoded thumbnails and animations survive page refresh.
                entries.Add(previous.TryGetValue(row.Id, out var old) && SameHistoryEntry(old, entry) ? old : entry);
            }
            return entries;
        }

        private BitmapSource? GetThumbnail(string imageFile)
        {
            if (string.IsNullOrWhiteSpace(imageFile)) return null;
            lock (thumbnailCacheLock)
                if (thumbnailCache.TryGetValue(imageFile, out var cached)) return cached;
            try
            {
                string path = ImagePathFor(imageFile);
                if (!File.Exists(path)) return null;
                var bitmap = new BitmapImage();
                bitmap.BeginInit();
                bitmap.UriSource = new Uri(path, UriKind.Absolute);
                bitmap.CacheOption = BitmapCacheOption.OnLoad;
                bitmap.DecodePixelWidth = 240;
                bitmap.EndInit();
                bitmap.Freeze();
                // Multiple background card loads may race for this cache.
                lock (thumbnailCacheLock)
                {
                    if (thumbnailCache.Count >= 160) thumbnailCache.Clear();
                    thumbnailCache[imageFile] = bitmap;
                }
                return bitmap;
            }
            catch { return null; }
        }

        private string ImagePathFor(string imageFile)
        {
            // Only file names generated by ClipVault should ever be read/deleted.
            return Path.Combine(imagesFolder, Path.GetFileName(imageFile));
        }

        private void UpdateEmptyState()
        {
            if (EmptyStateText == null || itemsView == null) return;
            bool empty = !itemsView.Cast<object>().Any();
            bool showAnimation = empty && EmptyStatePanel.Visibility != Visibility.Visible;
            bool trash = currentTab == HistoryTab.Trash;
            HistoryEmptyCard.Visibility = trash ? Visibility.Collapsed : Visibility.Visible;
            TrashEmptyContent.Visibility = trash ? Visibility.Visible : Visibility.Collapsed;
            EmptyStateText.Text = currentTab switch
            {
                HistoryTab.Trash => T("Trash is empty", "سلة المحذوفات فارغة"),
                HistoryTab.Pictures => T("No pictures yet", "لا توجد صور محفوظة بعد"),
                HistoryTab.Files => T("No files yet", "لا توجد ملفات محفوظة بعد"),
                _ => T("No text yet", "لا توجد نصوص محفوظة بعد")
            };
            HistoryEmptyHint.Text = currentTab switch
            {
                HistoryTab.Pictures => T("Copied and synced pictures will appear here", "ستظهر الصور المنسوخة والمتزامنة هنا"),
                HistoryTab.Files => T("Copied and synced files will appear here", "ستظهر الملفات المنسوخة والمتزامنة هنا"),
                _ => T("Copied and synced text will appear here", "ستظهر النصوص المنسوخة والمتزامنة هنا")
            };
            HistoryEmptyGlyph.Data = Geometry.Parse(currentTab switch
            {
                HistoryTab.Pictures => "M3,4 L21,4 L21,20 L3,20 Z M4,18 L10,12 L13,15 L16,12 L21,17 M7,8 L9,8",
                HistoryTab.Files => "M6,2 L15,2 L20,7 L20,22 L6,22 Z M15,2 L15,7 L20,7 M9,13 L17,13 M9,17 L15,17",
                _ => "M4,6 L20,6 M4,12 L20,12 M4,18 L16,18"
            });
            if (empty && !string.IsNullOrWhiteSpace(SearchBox?.Text))
            {
                EmptyStateText.Text = T("No matching items", "لا توجد نتائج مطابقة");
                HistoryEmptyHint.Text = T("Try another search", "جرّب البحث بكلمات أخرى");
            }
            EmptyStatePanel.Visibility = empty ? Visibility.Visible : Visibility.Collapsed;
            if (showAnimation && !trash && SystemParameters.ClientAreaAnimation)
                EmptyStatePanel.BeginAnimation(OpacityProperty, MakeEaseAnimation(0, 1, 180));
        }

        private void CheckClipboardSequence()
        {
            uint sequence = GetClipboardSequenceNumber();
            if (sequence == 0 || sequence == lastClipboardSequence) return;
            lastClipboardSequence = sequence;
            if (sequence == ignoredClipboardSequence) return;
            _ = CaptureClipboardAsync(sequence);
        }

        private async System.Threading.Tasks.Task CaptureClipboardAsync(uint sequence)
        {
            for (int attempt = 0; attempt < 3; attempt++)
            {
                try
                {
                    if (sequence == ignoredClipboardSequence) return;
                    if (GetClipboardSequenceNumber() != sequence) return;

                    // Images first: screenshot formats may also advertise text metadata.
                    // FileDrop is checked first: copying a file may also expose its name as text.
                    if (Clipboard.ContainsFileDropList())
                    {
                        if (!preferences.AutoCapturePictures && !preferences.AutoCaptureFiles) return;
                        string[] paths = Clipboard.GetFileDropList().Cast<string>().ToArray();
                        await fileCaptureGate.WaitAsync();
                        try
                        {
                            // Disk copies run off the UI thread, preserving smooth resizing.
                            var changes = await Task.Run(() => SaveClipboardPaths(paths));
                            if (changes.Pictures && currentTab == HistoryTab.Pictures ||
                                changes.Files && currentTab == HistoryTab.Files)
                                LoadClipboardHistory();
                            else if (changes.Pictures || changes.Files)
                                await RefreshTabCountsAsync();
                        }
                        finally { fileCaptureGate.Release(); }
                        return;
                    }
                    if (Clipboard.ContainsImage())
                    {
                        if (!preferences.AutoCapturePictures) return;
                        BitmapSource? image = Clipboard.GetImage();
                        if (image == null) return;
                        if (image.CanFreeze) image.Freeze();
                        await fileCaptureGate.WaitAsync();
                        try
                        {
                            bool saved = image.IsFrozen
                                ? await Task.Run(() => SaveClipboardImage(image))
                                : SaveClipboardImage(image);
                            if (saved && currentTab == HistoryTab.Pictures) LoadClipboardHistory();
                            else if (saved) await RefreshTabCountsAsync();
                        }
                        finally { fileCaptureGate.Release(); }
                        return;
                    }
                    if (Clipboard.ContainsText())
                    {
                        if (!preferences.AutoCaptureText) return;
                        string text = Clipboard.GetText();
                        if (string.IsNullOrWhiteSpace(text)) return;
                        // The duplicate check can scan an old large history;
                        // never block mouse/scroll/animation input on that SQL.
                        bool saved = await Task.Run(() => SaveClipboardText(text));
                        if (saved)
                        {
                            if (currentTab == HistoryTab.Text) LoadClipboardHistory();
                            else await RefreshTabCountsAsync();
                        }
                        return;
                    }
                    return;
                }
                catch (ExternalException)
                {
                    // Another app may still hold clipboard data after changing it.
                    await System.Threading.Tasks.Task.Delay(85);
                }
                catch (Exception ex)
                {
                    System.Diagnostics.Debug.WriteLine("Clipboard capture error: " + ex);
                    return;
                }
            }
        }

        private bool SaveClipboardText(string text)
        {
            // Pairing links carry encryption credentials: never record/sync them.
            if (text.StartsWith("clipvault://pair?", StringComparison.OrdinalIgnoreCase)) return false;
            // Ignore extra spaces for duplicate comparison, including Trash and
            // older rows. Save the original text unchanged. The guarded INSERT
            // keeps concurrent clipboard broadcasts from creating two copies.
            using var connection = Connect();
            connection.CreateFunction<string, string>("clipvault_text_key", TextDuplicateKey.Normalize, isDeterministic: true);
            using var command = connection.CreateCommand();
            command.CommandText = @"
                INSERT INTO ClipboardHistory
                    (Content, CreatedAt, ItemType, IsPinned, SortOrder, SyncId, UpdatedAt)
                SELECT $content, $date, 'Text', 0,
                    COALESCE((SELECT MIN(CASE WHEN IsPinned=1 THEN UnpinnedSortOrder ELSE SortOrder END) - 1024 FROM ClipboardHistory
                              WHERE IsDeleted = 0 AND ItemType = 'Text'), -1),
                    $guid, $date
                WHERE NOT EXISTS (SELECT 1 FROM ClipboardHistory
                    WHERE ItemType = 'Text' AND clipvault_text_key(Content) = $key COLLATE BINARY);";
            command.Parameters.AddWithValue("$content", text);
            command.Parameters.AddWithValue("$key", TextDuplicateKey.Normalize(text));
            command.Parameters.AddWithValue("$date", DateTime.UtcNow.ToString("O"));
            command.Parameters.AddWithValue("$guid", Guid.NewGuid().ToString("D"));
            return command.ExecuteNonQuery() == 1;
        }

        private bool SaveClipboardImage(BitmapSource image, string? name = null)
        {
            // Identical bitmap delivered in multiple clipboard formats/updates is
            // one screenshot, not several. Compare the encoded PNG fingerprint.
            var encoder = new PngBitmapEncoder();
            encoder.Frames.Add(BitmapFrame.Create(image));
            byte[] png;
            using (var buffer = new MemoryStream())
            {
                encoder.Save(buffer);
                png = buffer.ToArray();
            }
            string fingerprint = Convert.ToHexString(SHA256.HashData(png));
            DateTime utcNow = DateTime.UtcNow;

            if (fingerprint == latestImageHash &&
                utcNow - latestImageTimeUtc < ImageDedupWindow)
                return false;

            // Database check also catches double-delivery across app restarts.
            using var connection = Connect();
            using (var check = connection.CreateCommand())
            {
                check.CommandText = @"SELECT 1 FROM ClipboardHistory
                    WHERE ItemType = 'Image' AND ContentHash = $hash
                      AND CreatedAt >= $since LIMIT 1;";
                check.Parameters.AddWithValue("$hash", fingerprint);
                check.Parameters.AddWithValue("$since", (utcNow - ImageDedupWindow).ToString("O"));
                if (check.ExecuteScalar() != null)
                {
                    latestImageHash = fingerprint;
                    latestImageTimeUtc = utcNow;
                    return false;
                }
            }

            // PNGs live on disk; thumbnails are decoded lazily when visible.
            string imageFile = Guid.NewGuid().ToString("N") + ".png";
            string fullPath = ImagePathFor(imageFile);
            File.WriteAllBytes(fullPath, png);
            try
            {
                using var command = connection.CreateCommand();
                command.CommandText = @"
                    INSERT INTO ClipboardHistory
                        (Content, CreatedAt, ItemType, ImageFile, ContentHash, IsPinned, SortOrder, SyncId, UpdatedAt)
                    VALUES ($name, $date, 'Image', $imageFile, $hash, 0,
                        COALESCE((SELECT MIN(CASE WHEN IsPinned=1 THEN UnpinnedSortOrder ELSE SortOrder END) - 1024 FROM ClipboardHistory
                                  WHERE IsDeleted = 0 AND ItemType = 'Image'), -1), $guid, $date);";
                command.Parameters.AddWithValue("$name", name ?? "Screenshot / copied image · " + DateTime.Now.ToString("g"));
                command.Parameters.AddWithValue("$date", utcNow.ToString("O"));
                command.Parameters.AddWithValue("$imageFile", imageFile);
                command.Parameters.AddWithValue("$guid", Guid.NewGuid().ToString("D"));
                command.Parameters.AddWithValue("$hash", fingerprint);
                command.ExecuteNonQuery();
                latestImageHash = fingerprint;
                latestImageTimeUtc = utcNow;
                return true;
            }
            catch
            {
                try { File.Delete(fullPath); } catch { }
                throw;
            }
        }

        // Stored copies are independent of the original paths and survive reboot.
        // Reparse points/symlinks are rejected to prevent cycles and escapes.
        private bool SaveClipboardFileOrFolder(string source)
        {
            bool folder = Directory.Exists(source);
            if (!folder && !File.Exists(source)) return false;
            if (folder && (File.GetAttributes(source) & FileAttributes.ReparsePoint) != 0) return false;
            string type = folder ? "Folder" : "File";
            string label = Path.GetFileName(Path.TrimEndingDirectorySeparator(source));
            if (string.IsNullOrWhiteSpace(label)) return false;
            // Multiple clipboard broadcasts of the same path should not create copies.
            string canonical = Path.GetFullPath(source);
            // Never recursively copy ClipVault's own storage (or a parent of it).
            if (folder)
            {
                string root = canonical.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar)
                    + Path.DirectorySeparatorChar;
                string storage = Path.GetFullPath(filesFolder).TrimEnd(Path.DirectorySeparatorChar)
                    + Path.DirectorySeparatorChar;
                if (storage.StartsWith(root, StringComparison.OrdinalIgnoreCase) ||
                    root.StartsWith(storage, StringComparison.OrdinalIgnoreCase)) return false;
            }
            string legacyFingerprint = Convert.ToHexString(SHA256.HashData(System.Text.Encoding.UTF8.GetBytes(
                type + "\n" + canonical.ToUpperInvariant())));
            string storedName = Guid.NewGuid().ToString("N");
            string destination = FileStorePath(storedName);
            string payload = Path.Combine(destination, label);
            try
            {
                // Reject oversized folders before starting their private copy. The
                // copy also enforces the limit as bytes arrive if the source grows.
                if (folder && MeasureFolder(source, MaxFileBytes) > MaxFileBytes) return false;
                Directory.CreateDirectory(destination);
                // Hash exactly the bytes written, avoiding separate full reads of
                // the source and destination before a committed item can appear.
                string contentFingerprint = CopySnapshotAndFingerprint(source, payload, folder);
                string fingerprint = SnapshotIdentity(type, canonical, contentFingerprint);
                using var connection = Connect();
                if (HasSavedSnapshot(connection, type, fingerprint, legacyFingerprint, contentFingerprint))
                {
                    RemoveFileStorePath(destination);
                    return false;
                }
                using var command = connection.CreateCommand();
                command.CommandText = @"INSERT INTO ClipboardHistory
                    (Content, CreatedAt, ItemType, ImageFile, ContentHash, IsPinned, SortOrder, SyncId, UpdatedAt)
                    VALUES ($name, $now, $type, $stored, $hash, 0,
                    COALESCE((SELECT MIN(CASE WHEN IsPinned=1 THEN UnpinnedSortOrder ELSE SortOrder END)-1024 FROM ClipboardHistory
                        WHERE ItemType IN ('File','Folder') AND IsDeleted=0),-1),
                    $guid, $now);";
                command.Parameters.AddWithValue("$name", label);
                command.Parameters.AddWithValue("$now", DateTime.UtcNow.ToString("O"));
                command.Parameters.AddWithValue("$type", type);
                command.Parameters.AddWithValue("$stored", storedName);
                command.Parameters.AddWithValue("$hash", fingerprint);
                command.Parameters.AddWithValue("$guid", Guid.NewGuid().ToString("D"));
                command.ExecuteNonQuery();
                return true;
            }
            catch (Exception ex)
            {
                Debug.WriteLine("File snapshot skipped: " + ex);
                RemoveFileStorePath(destination);
                return false;
            }
        }

        private string FileStorePath(string name) =>
            Path.Combine(filesFolder, Path.GetFileName(name));

        private static string SafeItemName(string name)
        {
            string safe = Path.GetFileName(name);
            if (safe.Length == 0 || safe is "." or "..")
                throw new InvalidOperationException("Invalid stored file name.");
            return safe;
        }

        private static long MeasureFolder(string path, long limit)
        {
            long total = 0;
            var pending = new Stack<string>();
            pending.Push(path);
            while (pending.Count > 0)
            {
                string dir = pending.Pop();
                if ((File.GetAttributes(dir) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("Folder links are not supported.");
                foreach (string child in Directory.EnumerateDirectories(dir)) pending.Push(child);
                foreach (string file in Directory.EnumerateFiles(dir))
                {
                    if ((File.GetAttributes(file) & FileAttributes.ReparsePoint) != 0)
                        throw new IOException("File links are not supported.");
                    total += new FileInfo(file).Length;
                    if (total > limit) return total;
                }
            }
            return total;
        }

        private static void CopyFolderSnapshot(string source, string destination)
        {
            Directory.CreateDirectory(destination);
            foreach (string dir in Directory.EnumerateDirectories(source))
            {
                if ((File.GetAttributes(dir) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("Folder links are not supported.");
                CopyFolderSnapshot(dir, Path.Combine(destination, Path.GetFileName(dir)));
            }
            foreach (string file in Directory.EnumerateFiles(source))
            {
                if ((File.GetAttributes(file) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("File links are not supported.");
                File.Copy(file, Path.Combine(destination, Path.GetFileName(file)));
            }
        }

        private static void RemoveFileStorePath(string fullPath)
        {
            try
            {
                if (File.Exists(fullPath)) File.Delete(fullPath);
                else if (Directory.Exists(fullPath)) Directory.Delete(fullPath, recursive: true);
            }
            catch (Exception ex) { Debug.WriteLine("Could not delete snapshot: " + ex); }
        }

        private void SelectionCheckBox_Click(object sender, RoutedEventArgs e)
        {
            UpdateSelectionState();
            e.Handled = true;
        }

        private List<ClipboardEntry> SelectedEntries() =>
            visibleEntries.Where(x => x.IsSelected && MatchesSearch(x)).ToList();

        private void UpdateSelectionState()
        {
            int count = SelectedEntries().Count;
            SelectedCountText.Text = TrashSelectedCountText.Text = count.ToString();
            string clearSelectionName = T($"Clear selection, {count} selected", $"إلغاء التحديد، عدد العناصر المحددة {count}");
            System.Windows.Automation.AutomationProperties.SetName(ClearSelectionButton, clearSelectionName);
            System.Windows.Automation.AutomationProperties.SetName(TrashClearSelectionButton, clearSelectionName);
            DeleteSelectedButton.IsEnabled = count > 0;
            PinSelectedButton.IsEnabled = count > 0;
            PinSelectedButtonLabel.Text = SelectedEntries().All(x => x.IsPinned)
                ? T("Unpin", "إلغاء التثبيت") : T("Pin", "تثبيت");
            RestoreSelectedButton.IsEnabled = count > 0;
            PermanentDeleteSelectedButton.IsEnabled = count > 0;
            ClearSelectionButton.IsEnabled = count > 0;
            TrashClearSelectionButton.IsEnabled = count > 0;

            // Bulk controls only appear after the user selects at least one item.
            bool any = count > 0;
            bool trash = currentTab == HistoryTab.Trash;
            HistoryHeading.Text = LocalizedHistoryHeading();
            EmptyTrashButton.Visibility = trash && !any ? Visibility.Visible : Visibility.Collapsed;
            TrashRetentionNotice.Visibility = trash ? Visibility.Visible : Visibility.Collapsed;
            ActiveActions.Visibility = trash ? Visibility.Collapsed : Visibility.Visible;
            TrashToolbar.Visibility = trash ? Visibility.Visible : Visibility.Collapsed;
            DeleteAllButton.IsEnabled = any;
            UpdateSelectionToolbar(any, trash);
        }

        private string LocalizedHistoryHeading() => currentTab switch
        {
            HistoryTab.Pictures => T("Pictures history", "سجل الصور"),
            HistoryTab.Files => T("Files history", "سجل الملفات"),
            HistoryTab.Trash => T("Trash", "سلة المحذوفات"),
            _ => T("Text history", "سجل النصوص")
        };

        private bool selectionToolbarOpen;
        private bool? selectionToolbarInTrash;
        private int selectionToolbarAnimation;

        private void UpdateSelectionToolbar(bool show, bool trash)
        {
            FrameworkElement toolbar = trash ? TrashActions : SelectionToolbar;
            TranslateTransform toolbarOffset = trash ? TrashActionsOffset : SelectionToolbarOffset;
            if (selectionToolbarInTrash != trash)
            {
                selectionToolbarInTrash = trash;
                selectionToolbarAnimation++;
                selectionToolbarOpen = false;
                SelectionToolbar.BeginAnimation(OpacityProperty, null);
                SelectionToolbarOffset.BeginAnimation(TranslateTransform.YProperty, null);
                SelectionToolbar.Opacity = 1;
                SelectionToolbarOffset.Y = 0;
                HistoryItemsToolbarOffset.BeginAnimation(TranslateTransform.YProperty, null);
                HistoryItemsToolbarOffset.Y = 0;
                SelectionToolbar.Visibility = trash ? Visibility.Visible : Visibility.Collapsed;
                SelectionToolbar.IsHitTestVisible = trash;
                TrashActions.BeginAnimation(OpacityProperty, null);
                TrashActionsOffset.BeginAnimation(TranslateTransform.YProperty, null);
                TrashActions.Visibility = Visibility.Collapsed;
                TrashActions.IsHitTestVisible = false;
            }
            if (selectionToolbarOpen == show) return;

            selectionToolbarOpen = show;
            int version = ++selectionToolbarAnimation;
            bool visible = toolbar.Visibility == Visibility.Visible;
            double opacity = visible ? toolbar.Opacity : 0;
            double offset = visible ? toolbarOffset.Y : -14;
            double itemsOffset = HistoryItemsToolbarOffset.Y;
            toolbar.IsHitTestVisible = show;
            if (show && !visible)
            {
                toolbar.Visibility = Visibility.Visible;
                HistoryHost.UpdateLayout();
                // The row is already measured in its final position. Offset the
                // cards back to where they were, then render their slide into place.
                itemsOffset -= System.Windows.Controls.Primitives.LayoutInformation.GetLayoutSlot(toolbar).Height;
            }

            int duration = show ? 280 : 240;
            var fade = MakeEaseAnimation(opacity, show ? 1 : 0, duration);
            var itemsSlide = MakeEaseAnimation(itemsOffset, show ? 0 :
                -System.Windows.Controls.Primitives.LayoutInformation.GetLayoutSlot(toolbar).Height, duration);
            itemsSlide.Completed += (_, _) =>
            {
                if (version != selectionToolbarAnimation) return;
                if (!show) toolbar.Visibility = Visibility.Collapsed;
                HistoryItemsToolbarOffset.Y = 0;
                HistoryItemsToolbarOffset.BeginAnimation(TranslateTransform.YProperty, null);
            };
            toolbar.BeginAnimation(OpacityProperty, fade);
            toolbarOffset.BeginAnimation(TranslateTransform.YProperty,
                MakeEaseAnimation(offset, show ? 0 : -14, duration));
            HistoryItemsToolbarOffset.BeginAnimation(TranslateTransform.YProperty, null);
            HistoryItemsToolbarOffset.Y = itemsOffset;
            HistoryItemsToolbarOffset.BeginAnimation(TranslateTransform.YProperty, itemsSlide);
        }

        private void SelectAllButton_Click(object sender, RoutedEventArgs e)
        {
            // Select only cards actually intersecting the scroll viewport.
            // Visual-space intersection remains correct at every UI zoom level.
            historyScrollViewer ??= FindScrollViewer(HistoryList);
            if (historyScrollViewer == null) return;
            HistoryList.UpdateLayout();
            Rect viewport = new Rect(0, 0, historyScrollViewer.ActualWidth,
                historyScrollViewer.ActualHeight);
            var onScreen = new HashSet<long>();
            foreach (ClipboardEntry item in visibleEntries.Where(MatchesSearch))
            {
                if (HistoryList.ItemContainerGenerator.ContainerFromItem(item) is not ListBoxItem visual ||
                    !visual.IsVisible || visual.ActualWidth < 1 || visual.ActualHeight < 1) continue;
                try
                {
                    Rect card = visual.TransformToAncestor(historyScrollViewer)
                        .TransformBounds(new Rect(new Point(0, 0), visual.RenderSize));
                    if (card.IntersectsWith(viewport))
                    {
                        card.Intersect(viewport);
                        if (card.Width >= 2 && card.Height >= 2)
                            onScreen.Add(item.Id);
                    }
                }
                catch (InvalidOperationException) { /* An item recycled while scrolling. */ }
            }
            // Not additive: off-screen items must be deselected as requested.
            foreach (ClipboardEntry item in visibleEntries) item.IsSelected = onScreen.Contains(item.Id);
            UpdateSelectionState();
        }
        private void ClearSelectionButton_Click(object sender, RoutedEventArgs e)
        {
            foreach (var entry in visibleEntries) entry.IsSelected = false;
            UpdateSelectionState();
        }

        private async void DeleteSelectedButton_Click(object sender, RoutedEventArgs e)
        {
            var selected = SelectedEntries();
            if (selected.Count == 0) return;
            if (!await ShowAppDialogAsync("Move to Trash?",
                $"Move {selected.Count} selected items to Trash? You can restore them later.",
                "Move to Trash", destructive: true)) return;
            ExecuteForIds(selected.Select(x => x.Id), @"UPDATE ClipboardHistory
                SET IsDeleted = 1, DeletedAt = $when
                WHERE Id = $id AND IsDeleted = 0;", withTime: true);
            await AnimateAndReloadHistoryRemovalAsync(selected, toTrash: true);
        }

        private async void DeleteAllButton_Click(object sender, RoutedEventArgs e)
        {
            string type = currentTab switch { HistoryTab.Text => "Text", HistoryTab.Pictures => "Image", _ => "File" };
            if (!await ShowAppDialogAsync("Move all to Trash?",
                $"Move every {(type == "Text" ? "text entry" : type == "Image" ? "picture" : "file or folder")} to Trash, including pinned items? You can restore them later.",
                "Move all", destructive: true)) return;
            using var connection = Connect();
            using var command = connection.CreateCommand();
            command.CommandText = @"UPDATE ClipboardHistory
                SET IsDeleted = 1, DeletedAt = $when, UpdatedAt = $when
                WHERE IsDeleted = 0 AND (ItemType = $type
                    OR ($type = 'File' AND ItemType = 'Folder'));";
            command.Parameters.AddWithValue("$when", DateTime.UtcNow.ToString("O"));
            command.Parameters.AddWithValue("$type", type);
            command.ExecuteNonQuery();
            await AnimateAndReloadHistoryRemovalAsync(visibleEntries.ToArray(), toTrash: true);
        }

        private async void RestoreSelectedButton_Click(object sender, RoutedEventArgs e)
        {
            var selected = SelectedEntries();
            if (selected.Count == 0) return;
            ExecuteForIds(selected.Select(x => x.Id), @"UPDATE ClipboardHistory
                SET IsDeleted = 0, DeletedAt = NULL WHERE Id = $id AND IsDeleted = 1;");
            await AnimateAndReloadHistoryRemovalAsync(selected, toTrash: false);
        }

        private async void RestoreAllButton_Click(object sender, RoutedEventArgs e)
        {
            using var connection = Connect();
            using var command = connection.CreateCommand();
            command.CommandText = @"UPDATE ClipboardHistory SET IsDeleted = 0,
                DeletedAt = NULL, UpdatedAt = $now WHERE IsDeleted = 1;";
            command.Parameters.AddWithValue("$now", DateTime.UtcNow.ToString("O"));
            command.ExecuteNonQuery();
            await AnimateAndReloadHistoryRemovalAsync(visibleEntries.ToArray(), toTrash: false);
        }

        private async void PermanentDeleteSelectedButton_Click(object sender, RoutedEventArgs e)
        {
            var selected = SelectedEntries();
            if (selected.Count == 0) return;
            if (!await ShowAppDialogAsync("Delete selected forever?",
                $"Permanently delete {selected.Count} selected items? This cannot be undone.",
                "Delete forever", destructive: true)) return;
            PermanentlyDelete(selected.Select(x => x.Id));
            ReloadAfterHistoryRemoval(currentTab);
        }

        private async void EmptyTrashButton_Click(object sender, RoutedEventArgs e)
        {
            if (!await ShowAppDialogAsync("Empty Trash permanently?",
                "Everything in Trash, including pictures, will be deleted forever. This cannot be undone.",
                "Empty Trash", destructive: true)) return;
            using var connection = Connect();
            var pictures = new List<string>();
            using (var query = connection.CreateCommand())
            {
                query.CommandText = "SELECT ItemType, ImageFile FROM ClipboardHistory WHERE IsDeleted = 1 AND ItemType IN ('Image','File','Folder');";
                using var reader = query.ExecuteReader();
                while (reader.Read())
                    if (!reader.IsDBNull(1)) pictures.Add(reader.GetString(0) + ":" + reader.GetString(1));
            }
            using (var mark = connection.CreateCommand())
            {
                mark.CommandText = @"INSERT OR REPLACE INTO SyncTombstones (SyncId, UpdatedAt, ItemType)
                    SELECT SyncId, $now, ItemType FROM ClipboardHistory WHERE IsDeleted=1;";
                mark.Parameters.AddWithValue("$now", DateTime.UtcNow.ToString("O"));
                mark.ExecuteNonQuery();
            }
            using (var command = connection.CreateCommand())
            {
                command.CommandText = "DELETE FROM ClipboardHistory WHERE IsDeleted = 1;";
                command.ExecuteNonQuery();
            }
            DeleteImageFiles(pictures);
            LoadClipboardHistory();
        }

        private void PermanentlyDelete(IEnumerable<long> ids)
        {
            var idList = ids.Distinct().ToList();
            if (idList.Count == 0) return;
            using var connection = Connect();
            using var transaction = connection.BeginTransaction();
            var removedPictures = new List<string>();
            foreach (long id in idList)
            {
                using (var select = connection.CreateCommand())
                {
                    select.Transaction = transaction;
                    select.CommandText = @"SELECT ItemType || ':' || ImageFile FROM ClipboardHistory
                        WHERE Id = $id AND IsDeleted = 1 AND ItemType IN ('Image','File','Folder');";
                    select.Parameters.AddWithValue("$id", id);
                    object? file = select.ExecuteScalar();
                    if (file is string s) removedPictures.Add(s);
                }
                using (var mark = connection.CreateCommand())
                {
                    mark.Transaction = transaction;
                    mark.CommandText = @"INSERT OR REPLACE INTO SyncTombstones(SyncId, UpdatedAt, ItemType)
                        SELECT SyncId, $now, ItemType FROM ClipboardHistory WHERE Id=$id AND IsDeleted=1;";
                    mark.Parameters.AddWithValue("$now", DateTime.UtcNow.ToString("O"));
                    mark.Parameters.AddWithValue("$id", id);
                    mark.ExecuteNonQuery();
                }
                using (var delete = connection.CreateCommand())
                {
                    delete.Transaction = transaction;
                    delete.CommandText = "DELETE FROM ClipboardHistory WHERE Id = $id AND IsDeleted = 1;";
                    delete.Parameters.AddWithValue("$id", id);
                    delete.ExecuteNonQuery();
                }
            }
            transaction.Commit();
            DeleteImageFiles(removedPictures);
        }

        private void DeleteImageFiles(IEnumerable<string> filenames)
        {
            foreach (string file in filenames)
            {
                int split = file.IndexOf(':');
                if (split < 0) continue;
                string kind = file.Substring(0, split);
                string name = file.Substring(split + 1);
                if (kind == "Image")
                {
                    try { File.Delete(ImagePathFor(name)); } catch { }
                    lock (thumbnailCacheLock) thumbnailCache.Remove(name);
                }
                else if ((kind is "File" or "Folder") && !string.IsNullOrWhiteSpace(name))
                    RemoveFileStorePath(FileStorePath(name));
            }
        }

        private void ExecuteForIds(IEnumerable<long> ids, string sql, bool withTime = false)
        {
            using var connection = Connect();
            using var transaction = connection.BeginTransaction();
            using var command = connection.CreateCommand();
            command.Transaction = transaction;
            command.CommandText = sql;
            var idParam = command.Parameters.Add("$id", SqliteType.Integer);
            if (withTime)
                command.Parameters.AddWithValue("$when", DateTime.UtcNow.ToString("O"));
            var touch = connection.CreateCommand();
            touch.Transaction = transaction;
            touch.CommandText = "UPDATE ClipboardHistory SET UpdatedAt=$now WHERE Id=$id;";
            var touchId = touch.Parameters.Add("$id", SqliteType.Integer);
            touch.Parameters.AddWithValue("$now", DateTime.UtcNow.ToString("O"));
            foreach (long id in ids.Distinct())
            {
                idParam.Value = id;
                if(command.ExecuteNonQuery()>0)
                { touchId.Value = id; touch.ExecuteNonQuery(); }
            }
            touch.Dispose();
            transaction.Commit();
        }

        private void PinSelectedButton_Click(object sender, RoutedEventArgs e)
        {
            var selected = SelectedEntries();
            if (selected.Count == 0 || currentTab == HistoryTab.Trash) return;
            var first = selected[0];
            pendingPinMotion = new PinMotion(currentTab, first.Id, CaptureVisibleCard(first), CardPositions());
            SetPinnedItems(selected, !selected.All(x => x.IsPinned));
            LoadClipboardHistory();
        }

        private void SetPinnedItems(IEnumerable<ClipboardEntry> selected, bool pin)
        {
            var items = selected.ToArray();
            using var connection = Connect();
            using var transaction = connection.BeginTransaction();
            foreach (var item in items)
            {
                using var command = connection.CreateCommand(); command.Transaction = transaction;
                command.CommandText = @"UPDATE ClipboardHistory SET IsPinned=$pin,UpdatedAt=$time,
                    UnpinnedSortOrder=CASE WHEN $pin=1 THEN SortOrder ELSE NULL END,
                    SortOrder=CASE WHEN $pin=1 THEN
                        COALESCE((SELECT MIN(SortOrder)-1024 FROM ClipboardHistory
                            WHERE IsPinned=1 AND IsDeleted=0
                            AND (ItemType=$kind OR ($kind='File' AND ItemType='Folder'))),-1024)
                    ELSE COALESCE(UnpinnedSortOrder,
                        (SELECT SortOrder FROM ClipboardHistory
                            WHERE IsPinned=0 AND IsDeleted=0 AND Id<$id
                            AND (ItemType=$kind OR ($kind='File' AND ItemType='Folder'))
                            ORDER BY Id DESC LIMIT 1),
                        (SELECT SortOrder FROM ClipboardHistory
                            WHERE IsPinned=0 AND IsDeleted=0 AND Id>$id
                            AND (ItemType=$kind OR ($kind='File' AND ItemType='Folder'))
                            ORDER BY Id ASC LIMIT 1),
                        -Id)
                    END
                    WHERE Id=$id AND IsDeleted=0 AND IsPinned<>$pin;";
                command.Parameters.AddWithValue("$pin",pin?1:0);
                command.Parameters.AddWithValue("$time",DateTime.UtcNow.ToString("O"));
                command.Parameters.AddWithValue("$kind",item.IsPicture?"Image":item.IsFile?"File":"Text");
                command.Parameters.AddWithValue("$id",item.Id); command.ExecuteNonQuery();
            }
            transaction.Commit();
            foreach (var item in items) item.IsSelected = false;
        }

        private void ReorderItem(ClipboardEntry source, ClipboardEntry destination, bool after)
        {
            using var connection = Connect();
            var ranks = new List<SortRank>();
            using(var query = connection.CreateCommand())
            {
                query.CommandText = @"SELECT Id,SortOrder FROM ClipboardHistory WHERE IsPinned=$pin AND IsDeleted=0
                    AND (ItemType=$type OR ($type='File' AND ItemType='Folder')) ORDER BY SortOrder,Id DESC;";
                query.Parameters.AddWithValue("$pin",source.IsPinned?1:0);
                query.Parameters.AddWithValue("$type",source.IsPicture?"Image":source.IsFile?"File":"Text");
                using var reader=query.ExecuteReader();
                while(reader.Read())ranks.Add(new SortRank(reader.GetInt64(0),reader.GetInt64(1)));
            }
            var changes=PlanReorderRanks(ranks,source.Id,destination.Id,after);
            if(changes.Count==0)return;
            using var transaction=connection.BeginTransaction();
            using var update=connection.CreateCommand(); update.Transaction=transaction;
            update.CommandText="UPDATE ClipboardHistory SET SortOrder=$sort,UpdatedAt=$now WHERE Id=$id AND SortOrder IS NOT $sort;";
            update.Parameters.AddWithValue("$now",DateTime.UtcNow.ToString("O"));
            var sort=update.Parameters.Add("$sort",SqliteType.Integer); var id=update.Parameters.Add("$id",SqliteType.Integer);
            foreach(var change in changes){sort.Value=change.Rank;id.Value=change.Id;update.ExecuteNonQuery();}
            transaction.Commit();
        }

        private async void ItemContent_MouseLeftButtonUp(object sender, MouseButtonEventArgs e)
        {
            if (suppressPasteThisMouseUp || sweepInProgress) { e.Handled = true; return; }
            if ((sender as FrameworkElement)?.DataContext is ClipboardEntry item)
                await PasteItemAsync(item);
            e.Handled = true;
        }

        private async System.Threading.Tasks.Task PasteItemAsync(ClipboardEntry item)
        {
            if (DialogOverlay.Visibility == Visibility.Visible) return;
            try
            {
                if (item.IsFile)
                {
                    string path = Path.Combine(FileStorePath(item.ImageFile), SafeItemName(item.Content));
                    bool exists = item.IsFolder ? Directory.Exists(path) : File.Exists(path);
                    if (!exists)
                    {
                        await ShowAppDialogAsync("File not found",
                            "The saved copy is missing from ClipVault storage.", "OK", false);
                        return;
                    }
                    // Windows accepts both file paths and directory paths in FileDrop.
                    var paths = new StringCollection { path };
                    Clipboard.SetFileDropList(paths);
                }
                else if (item.IsPicture)
                {
                    string path = ImagePathFor(item.ImageFile);
                    if (!File.Exists(path))
                    {
                        await ShowAppDialogAsync("Picture not found",
                            "This picture is missing from ClipVault storage.", "OK", false);
                        return;
                    }
                    var bitmap = new BitmapImage();
                    bitmap.BeginInit();
                    bitmap.UriSource = new Uri(path, UriKind.Absolute);
                    bitmap.CacheOption = BitmapCacheOption.OnLoad;
                    bitmap.EndInit();
                    bitmap.Freeze();
                    Clipboard.SetImage(bitmap);
                }
                else
                {
                    string? text = await Task.Run(() => ReadHistoryContent(item.Id));
                    if (text == null || DialogOverlay.Visibility == Visibility.Visible) return;
                    Clipboard.SetText(text);
                }

                ignoredClipboardSequence = GetClipboardSequenceNumber();
                lastClipboardSequence = ignoredClipboardSequence;

                if (previousWindow == IntPtr.Zero || !IsWindow(previousWindow) ||
                    previousWindow == windowHandle)
                {
                    await ShowAppDialogAsync("Copied to clipboard",
                        "Use Ctrl + Shift + V to open ClipVault from the app where you want to paste.", "OK", false);
                    return;
                }

                Hide();
                bool activated = SetForegroundWindow(previousWindow);
                await System.Threading.Tasks.Task.Delay(145);
                if (!activated || GetForegroundWindow() != previousWindow)
                {
                    Show();
                    Activate();
                    await ShowAppDialogAsync("Ready to paste",
                        "The previous window couldn't be focused. Press Ctrl + V to paste manually.", "OK", false);
                    return;
                }

                keybd_event(VK_CONTROL, 0, 0, UIntPtr.Zero);
                keybd_event(VK_V, 0, 0, UIntPtr.Zero);
                keybd_event(VK_V, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
                keybd_event(VK_CONTROL, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
                previousWindow = IntPtr.Zero;
            }
            catch (Exception ex)
            {
                Show();
                Activate();
                await ShowAppDialogAsync("Paste failed", ex.Message, "OK", false);
            }
        }

        private void HistoryList_PreviewMouseDown(object sender, MouseButtonEventArgs e)
        {
            StopBackToTop();
            // Manual scrollbar dragging must immediately take over from the
            // wheel spring; do not fight the user's thumb position.
            DependencyObject? node = e.OriginalSource as DependencyObject;
            while (node != null && node != HistoryList)
            {
                if (node is System.Windows.Controls.Primitives.ScrollBar)
                {
                    StopSmoothScroll();
                    break;
                }
                node = node is Visual ? VisualTreeHelper.GetParent(node) :
                    (node as FrameworkContentElement)?.Parent;
            }
        }

        private void HistoryList_PreviewMouseWheel(object sender, MouseWheelEventArgs e)
        {
            StopBackToTop();
            if (dragLayoutActive) { QueueReorderWheel(e.Delta); e.Handled = true; return; }
            StopMousePan();

            // Preserve drag-selection while rolling the wheel on a card.
            if (sweepAnchor != null && Mouse.LeftButton == MouseButtonState.Pressed)
                BeginSweepSelection();

            historyScrollViewer ??= FindScrollViewer(HistoryList);
            ScrollViewer? viewer = historyScrollViewer;
            if (viewer == null) return;
            SmoothWheelFor(viewer, e);
        }

        private void SettingsScrollViewer_PreviewMouseWheel(object sender, MouseWheelEventArgs e)
        {
            StopMousePan();
            if (sender is ScrollViewer viewer) SmoothWheelFor(viewer, e);
        }

        private void SmoothWheelFor(ScrollViewer viewer, MouseWheelEventArgs e)
        {
            if (viewer.ScrollableHeight <= 0 || e.Delta == 0) return;
            if (smoothScrollActive && !ReferenceEquals(activeSmoothScrollViewer, viewer))
                StopSmoothScroll();

            // Respect the user's Windows wheel setting, including zero lines
            // and page-scroll mode. Keep precision for fractional wheel deltas.
            double lines = SystemParameters.WheelScrollLines;
            if (lines == 0) { e.Handled = true; return; }
            double step = lines < 0 ? viewer.ViewportHeight * 0.85 : lines * 25d;
            double deltaPixels = e.Delta / 120d * step;
            double current = Math.Clamp(smoothScrollActive ? smoothScrollPosition : viewer.VerticalOffset,
                0d, viewer.ScrollableHeight);
            double queuedTarget = smoothScrollActive ? smoothScrollTarget : current;

            // Avoid a long queue of pending pages after a fast mouse-wheel burst.
            // This caps only the *backlog*, not the speed of a single wheel event.
            double backlog = Math.Max(200d, viewer.ViewportHeight * 1.0d);
            double destination = Math.Clamp(queuedTarget - deltaPixels,
                Math.Max(0d, current - backlog),
                Math.Min(viewer.ScrollableHeight, current + backlog));
            e.Handled = true;

            if (!smoothScrollActive)
            {
                if (Math.Abs(destination - current) < 0.01d) return;
                activeSmoothScrollViewer = viewer;

                smoothScrollPosition = current;
                smoothScrollVelocity = 0d;
                smoothScrollTarget = destination;
                smoothScrollLastTick = Stopwatch.GetTimestamp();
                smoothScrollActive = true;


                // A single monotonic WPF animation clock. Never recreate it
                // for successive wheel events. The dynamic target is integrated
                // by a critically damped spring in the property callback.
                BeginAnimation(SmoothScrollClockProperty,
                    new DoubleAnimation(0d, 1d, TimeSpan.FromMinutes(10))
                    { FillBehavior = FillBehavior.Stop });
            }
            else
            {
                // Preserve the current position and velocity: there is no
                // ease-out restart, so wheel bursts remain C1-continuous.
                smoothScrollTarget = destination;
            }
        }

        private static void OnSmoothScrollClockChanged(
            DependencyObject sender, DependencyPropertyChangedEventArgs e)
        {
            if (sender is MainWindow window && window.smoothScrollActive)
                window.AdvanceSmoothScroll();
        }

        private void AdvanceSmoothScroll()
        {
            ScrollViewer? viewer = activeSmoothScrollViewer;
            if (!smoothScrollActive || viewer == null) { StopSmoothScroll(); return; }

            long now = Stopwatch.GetTimestamp();
            double elapsed = (now - smoothScrollLastTick) / (double)Stopwatch.Frequency;
            if (elapsed <= 0d) return;
            smoothScrollLastTick = now;
            // The window can stop rendering when hidden; don't replay a huge
            // accumulated timestep as a visible jump on the next frame.
            double dt = Math.Min(elapsed, 0.06d);
            smoothScrollTarget = Math.Clamp(smoothScrollTarget, 0d, viewer.ScrollableHeight);

            // Exact solution of a critically damped spring towards a fixed
            // destination over dt. The target may change between ticks without
            // resetting velocity. Decay depends on elapsed time, not frame count.
            const double omega = 2d / ScrollSpringResponseSeconds;
            double displacement = smoothScrollPosition - smoothScrollTarget;
            double slope = smoothScrollVelocity + omega * displacement;
            double decay = Math.Exp(-omega * dt);
            smoothScrollPosition = smoothScrollTarget +
                (displacement + slope * dt) * decay;
            smoothScrollVelocity = (smoothScrollVelocity - omega * slope * dt) * decay;

            if (currentTab == HistoryTab.Text && ReferenceEquals(viewer, historyScrollViewer))
            {
                // After a delayed layout, catch up over several visible updates.
                // Anchor the limit to the last applied offset so queued ticks
                // cannot combine into one large jump across a text card.
                const double maxTextStep = 20;
                smoothScrollPosition = Math.Clamp(smoothScrollPosition,
                    viewer.VerticalOffset - maxTextStep, viewer.VerticalOffset + maxTextStep);
            }

            double constrained = Math.Clamp(smoothScrollPosition, 0d, viewer.ScrollableHeight);
            if (constrained != smoothScrollPosition)
            {
                smoothScrollPosition = constrained;
                smoothScrollVelocity = 0d;
            }

            if (Math.Abs(smoothScrollTarget - smoothScrollPosition) < 0.25d &&
                Math.Abs(smoothScrollVelocity) < 2d)
            {
                double finalOffset = smoothScrollTarget;
                StopSmoothScroll();
                viewer.ScrollToVerticalOffset(finalOffset);
                return;
            }

            // Skip near-zero subpixel updates: each call can require WPF to
            // realize, measure and arrange recycled cards for the new viewport.
            if (Math.Abs(viewer.VerticalOffset - smoothScrollPosition) >= 0.15d)
            {
                viewer.ScrollToVerticalOffset(smoothScrollPosition);
            }
        }

        private void StopSmoothScroll()
        {
            if (!smoothScrollActive) return;
            smoothScrollActive = false; // Ignore the clock's reset callback.
            activeSmoothScrollViewer = null;
            smoothScrollVelocity = 0d;
            BeginAnimation(SmoothScrollClockProperty, null);
        }

        private void HistoryList_ScrollChanged(object sender, ScrollChangedEventArgs e)
        {
            RefreshBackToTopButton();
            if (e.OriginalSource is ScrollViewer viewer && e.VerticalChange > 0 && Math.Abs(e.ExtentHeightChange) < 0.01 &&
                viewer.ScrollableHeight - viewer.VerticalOffset < Math.Max(400, viewer.ViewportHeight))
                _ = LoadNextHistoryPageAsync();
            // Selection while wheel-scrolling still extends to newly realized
            // cards; ordinary scrolling does not execute any selection work.
            if (sweepInProgress && Math.Abs(e.VerticalChange) > 0.01)
                ExpandSweepSelectionAt(Mouse.GetPosition(HistoryList));
        }

        private static ScrollViewer? FindScrollViewer(DependencyObject parent)
        {
            if (parent is ScrollViewer viewer) return viewer;
            for (int i = 0; i < VisualTreeHelper.GetChildrenCount(parent); i++)
            {
                var found = FindScrollViewer(VisualTreeHelper.GetChild(parent, i));
                if (found != null) return found;
            }
            return null;
        }

        // ========================================
        // FULL CONTENT PREVIEW
        // ========================================
        private static string BuildCardText(string content)
        {
            // Bound shaping work as well as the visible height; long pasted logs
            // otherwise wrap and measure lines that never appear on the card.
            int limit = Math.Min(content.Length, 220), lines = 1;
            for (int i = 0; i < limit; i++)
                if ((content[i] == '\n' || (content[i] == '\r' && (i+1 == content.Length || content[i+1] != '\n'))) && ++lines > 3)
                { limit = i; break; }
            if (limit == content.Length) return content;
            if (limit > 0 && char.IsHighSurrogate(content[limit-1])) limit--;
            return content[..limit].TrimEnd() + "…";
        }

        private void PreviewItemButton_Click(object sender, RoutedEventArgs e)
        {
            if ((sender as FrameworkElement)?.DataContext is not ClipboardEntry item) return;
            int version = ++previewLoadVersion;
            PreviewHeading.Text = item.IsPicture ? T("Picture viewer", "عارض الصور") : T("Text viewer", "عارض النصوص");
            PreviewSubtitle.Text = item.IsPicture ? T("Zoom in and explore the details", "كبّر الصورة واستعرض التفاصيل")
                : T("Read comfortably, select and copy", "اقرأ بوضوح وحدد النص لنسخه");
            PreviewHint.Text = item.IsPicture ? T("Mouse wheel to zoom · Drag to move · Esc to close", "عجلة الماوس للتكبير · اسحب للتحريك · Esc للإغلاق")
                : T("Ctrl+C to copy selection · Esc to close", "Ctrl+C لنسخ التحديد · Esc للإغلاق");
            PreviewTextBox.Visibility = item.IsPicture ? Visibility.Collapsed : Visibility.Visible;
            PicturePreviewPanel.Visibility = item.IsPicture ? Visibility.Visible : Visibility.Collapsed;
            ResetPictureZoom();
            PreviewTextBox.Text = item.IsPicture ? "" : T("Loading…", "جاري التحميل…");
            PreviewImage.Source = null;
            previewOpen = true;
            AnimateOverlay(PreviewOverlay, PreviewCard, true);
            // Let the overlay paint before assigning very long text or decoding
            // a full-size image, so opening View responds to the first click.
            Dispatcher.BeginInvoke(new Action(() =>
            {
                if (!previewOpen || version != previewLoadVersion) return;
                if (item.IsPicture)
                    _ = LoadPreviewImageAsync(ImagePathFor(item.ImageFile), version);
                else
                    _ = LoadPreviewTextAsync(item, version);
            }), DispatcherPriority.Background);
            e.Handled = true;
        }

        private async Task LoadPreviewTextAsync(ClipboardEntry item, int version)
        {
            try
            {
                string? fullText = item.IsFile ? item.Content : await Task.Run(() => ReadHistoryContent(item.Id));
                if (!previewOpen || version != previewLoadVersion) return;
                PreviewTextBox.Text = item.IsFile
                    ? (item.IsFolder ? "📁 Folder" : "📄 File") + "\n" + item.Content +
                        "\n\n" + T("A private snapshot is saved in ClipVault. Click the item to copy/paste it.",
                                         "نسخة محفوظة محليًا. انقر العنصر لنسخه ولصقه.")
                    : fullText ?? "";
                PreviewTextBox.FlowDirection = TextReadingDirection.Detect(PreviewTextBox.Text);
                PreviewTextBox.TextAlignment = IsArabic ? TextAlignment.Right : TextAlignment.Left;
            }
            catch (Exception error)
            {
                Debug.WriteLine("Preview text load failed: " + error.Message);
                if (previewOpen && version == previewLoadVersion)
                    PreviewTextBox.Text = T("Could not load content", "تعذر تحميل المحتوى");
            }
        }

        private async Task LoadPreviewImageAsync(string path, int version)
        {
            try
            {
                var bitmap = await Task.Run<BitmapSource?>(() =>
                {
                    if (!File.Exists(path)) return null;
                    int width, height;
                    using (var stream = File.OpenRead(path))
                    {
                        var frame = BitmapDecoder.Create(stream, BitmapCreateOptions.None, BitmapCacheOption.OnDemand).Frames[0];
                        width = frame.PixelWidth;
                        height = frame.PixelHeight;
                    }
                    var image = new BitmapImage();
                    image.BeginInit();
                    image.UriSource = new Uri(path, UriKind.Absolute);
                    image.CacheOption = BitmapCacheOption.OnLoad;
                    const int maxPreviewEdge = 4096;
                    if (Math.Max(width, height) > maxPreviewEdge)
                    {
                        if (width >= height) image.DecodePixelWidth = maxPreviewEdge;
                        else image.DecodePixelHeight = maxPreviewEdge;
                    }
                    image.EndInit();
                    image.Freeze();
                    return image;
                });
                if (previewOpen && version == previewLoadVersion)
                    PreviewImage.Source = bitmap;
            }
            catch (Exception ex) { Debug.WriteLine("Preview image load failed: " + ex.Message); }
        }

        private void ClosePreviewButton_Click(object sender, RoutedEventArgs e) => ClosePreview();
        private void ClosePreview()
        {
            ++previewLoadVersion;
            previewOpen = false;
            EndPictureDrag();
            AnimateOverlay(PreviewOverlay, PreviewCard, false, () =>
            {
                PreviewImage.Source = null;
                PreviewTextBox.Text = "";
            });
        }

        // ========================================
        // PURPLE IN-APP CONFIRMATION / NOTICES
        // ========================================

        private Task<bool> ShowAppDialogAsync(string title, string message,
            string confirmText, bool requireConfirmation = true, bool destructive = false)
        {
            // Only one modal overlay can be open at a time.
            if (pendingDialog != null) return pendingDialog.Task;
            dialogReturnFocus = Keyboard.FocusedElement;
            dialogVersion++;
            DialogOverlay.BeginAnimation(OpacityProperty, null);
            pendingDialog = new TaskCompletionSource<bool>(
                TaskCreationOptions.RunContinuationsAsynchronously);
            DialogTitle.Text = LocalizeDialogTitle(title);
            DialogMessage.Text = LocalizeDialogMessage(message);
            DialogConfirmButton.Content = LocalizeConfirmLabel(confirmText);
            DialogCancelButton.Content = T("Cancel", "إلغاء");
            DialogCancelButton.Visibility = requireConfirmation
                ? Visibility.Visible : Visibility.Collapsed;
            DialogSymbol.Text = requireConfirmation ? "!" : "i";
            DialogSymbolSurface.SetResourceReference(BackgroundProperty, destructive ? "DangerActionBrush" : "ThemeAccent");
            DialogConfirmButton.SetResourceReference(BackgroundProperty, destructive ? "DangerActionBrush" : "ThemeAccent");
            DialogSymbol.SetResourceReference(TextBlock.ForegroundProperty, destructive ? "DangerInkBrush" : "ThemeOnAccent");
            DialogConfirmButton.SetResourceReference(Control.ForegroundProperty, destructive ? "DangerInkBrush" : "ThemeOnAccent");
            DialogOverlay.Background = PeerManageOverlay.Visibility == Visibility.Visible ||
                PairingResultPanel.Visibility == Visibility.Visible || PreviewOverlay.Visibility == Visibility.Visible
                ? Brushes.Transparent : (Brush)FindResource("ThemeOverlay");
            DialogOverlay.Visibility = Visibility.Visible;
            RefreshBackToTopButton();
            DialogOverlay.BeginAnimation(OpacityProperty, MakeEaseAnimation(0, 1, 190));
            if (DialogCard.RenderTransform is ScaleTransform transform)
            {
                transform.BeginAnimation(ScaleTransform.ScaleXProperty,
                    MakeEaseAnimation(0.94, 1, 230));
                transform.BeginAnimation(ScaleTransform.ScaleYProperty,
                    MakeEaseAnimation(0.94, 1, 230));
            }
            dialogInitialButton = destructive && requireConfirmation ? DialogCancelButton : DialogConfirmButton;
            dialogInitialButton.Focus();
            int focusVersion = dialogVersion;
            Dispatcher.BeginInvoke(new Action(() =>
            {
                if (focusVersion == dialogVersion && pendingDialog != null) dialogInitialButton.Focus();
            }), DispatcherPriority.Input);
            return pendingDialog.Task;
        }

        private void DialogCancelButton_Click(object sender, RoutedEventArgs e) => CloseAppDialog(false);
        private void DialogConfirmButton_Click(object sender, RoutedEventArgs e) => CloseAppDialog(true);

        private void CloseAppDialog(bool result)
        {
            if (pendingDialog == null) return;
            TaskCompletionSource<bool> completion = pendingDialog;
            pendingDialog = null;
            int version = ++dialogVersion;
            var fade = MakeEaseAnimation(DialogOverlay.Opacity, 0, 145);
            fade.Completed += (s, e) =>
            {
                if (version == dialogVersion && pendingDialog == null)
                {
                    DialogOverlay.Visibility = Visibility.Collapsed; RefreshBackToTopButton();
                    RestoreDialogFocus();
                }
            };
            DialogOverlay.BeginAnimation(OpacityProperty, fade);
            completion.TrySetResult(result);
        }

        private void Window_PreviewKeyDown(object sender, KeyEventArgs e)
        {
            if (HandleDialogKey(e)) return;
            if (Keyboard.FocusedElement is not TextBox &&
                e.Key is Key.Up or Key.Down or Key.PageUp or Key.PageDown or Key.Home or Key.End)
                StopSmoothScroll();
            if (e.Key == Key.Escape && mousePanViewer != null)
            { StopMousePan(); e.Handled = true; return; }
            if (e.Key == Key.Escape && PairingResultPanel.Visibility == Visibility.Visible && pendingDialog == null)
            { ClosePairingQr(); e.Handled = true; return; }
            if (e.Key == Key.Escape && PeerManageOverlay.Visibility == Visibility.Visible && pendingDialog == null)
            {
                AnimateOverlay(PeerManageOverlay, PeerManagerCard, false);
                e.Handled = true;
                return;
            }
            if (e.Key == Key.Escape && previewOpen && pendingDialog == null)
            {
                ClosePreview();
                e.Handled = true;
                return;
            }
            if (e.Key == Key.Escape && isSettingsOpen && pendingDialog == null)
            {
                ToggleSettings(false);
                e.Handled = true;
                return;
            }
            if (e.Key == Key.Escape && pendingDialog != null)
            {
                CloseAppDialog(false);
                e.Handled = true;
            }
        }

        // ========================================
        // SWEEP SELECTION - press, hold, drag, wheel/edge scroll
        // ========================================

        private static T? FindAncestor<T>(DependencyObject? source) where T : DependencyObject
        {
            while (source != null)
            {
                if (source is T match) return match;
                source = source is Visual || source is System.Windows.Media.Media3D.Visual3D
                    ? VisualTreeHelper.GetParent(source) : LogicalTreeHelper.GetParent(source);
            }
            return null;
        }

        private void SweepTarget_MouseDown(object sender, MouseButtonEventArgs e)
        {
            if (e.ChangedButton != MouseButton.Left || DialogOverlay.Visibility == Visibility.Visible ||
                FindAncestor<Button>(e.OriginalSource as DependencyObject) != null)
                return;
            if ((sender as FrameworkElement)?.DataContext is not ClipboardEntry entry) return;
            sweepAnchor = entry;
            sweepStartPoint = e.GetPosition(HistoryList);
            sweepInProgress = false;
            suppressPasteThisMouseUp = false;
            // Do not handle mouse down: a regular click still pastes / toggles.
        }

        private void HistoryList_PreviewMouseMove(object sender, MouseEventArgs e)
        {
            if (sweepAnchor == null || e.LeftButton != MouseButtonState.Pressed) return;
            Point current = e.GetPosition(HistoryList);
            if (!sweepInProgress)
            {
                if (Math.Abs(current.X - sweepStartPoint.X) < SystemParameters.MinimumHorizontalDragDistance &&
                    Math.Abs(current.Y - sweepStartPoint.Y) < SystemParameters.MinimumVerticalDragDistance)
                    return;
                BeginSweepSelection();
            }
            ExpandSweepSelectionAt(current);
            e.Handled = true;
        }

        private void BeginSweepSelection()
        {
            if (sweepAnchor == null || sweepInProgress) return;
            sweepInProgress = true;
            suppressPasteThisMouseUp = true;
            sweepAnchor.IsSelected = true;
            Mouse.Capture(HistoryList, CaptureMode.SubTree);
            sweepAutoScrollTimer?.Start();
            UpdateSelectionState();
        }

        private void ExpandSweepSelectionAt(Point position)
        {
            if (!sweepInProgress || sweepAnchor == null) return;
            // Pick the closest realized card; virtualization means other cards
            // don't have a visual container until we scroll to them.
            var current = FindNearestRealizedEntry(position);
            if (current == null) return;
            var entries = (itemsView?.Cast<ClipboardEntry>() ?? visibleEntries).ToList();
            int first = entries.FindIndex(x => x.Id == sweepAnchor.Id);
            int last = entries.FindIndex(x => x.Id == current.Id);
            if (first < 0 || last < 0) return;
            int low = Math.Min(first, last);
            int high = Math.Max(first, last);
            for (int i = low; i <= high; i++) entries[i].IsSelected = true;
            UpdateSelectionState();
        }

        private ClipboardEntry? FindNearestRealizedEntry(Point pointer)
        {
            ClipboardEntry? nearest = null;
            double best = double.MaxValue;
            foreach (ClipboardEntry entry in visibleEntries)
            {
                if (HistoryList.ItemContainerGenerator.ContainerFromItem(entry) is not ListBoxItem item ||
                    !item.IsVisible || item.ActualHeight <= 0) continue;
                Point top = item.TranslatePoint(new Point(0, 0), HistoryList);
                double y = Math.Clamp(pointer.Y, top.Y, top.Y + item.ActualHeight);
                double distance = Math.Abs(pointer.Y - y);
                if (distance < best)
                {
                    best = distance;
                    nearest = entry;
                    if (distance == 0) break;
                }
            }
            return nearest;
        }

        private void SweepAutoScrollTimer_Tick(object? sender, EventArgs e)
        {
            if (!sweepInProgress || Mouse.LeftButton != MouseButtonState.Pressed)
            {
                if (sweepInProgress) CancelSweepSelection();
                return;
            }
            Point pointer = Mouse.GetPosition(HistoryList);
            historyScrollViewer ??= FindScrollViewer(HistoryList);
            if (historyScrollViewer != null)
            {
                double direction = pointer.Y < 35 ? -1 :
                    pointer.Y > HistoryList.ActualHeight - 35 ? 1 : 0;
                if (direction != 0 && pointer.X > -30 && pointer.X < HistoryList.ActualWidth + 30)
                {
                    StopSmoothScroll();
                    historyScrollViewer.ScrollToVerticalOffset(
                        historyScrollViewer.VerticalOffset + direction * 11);
                }
            }
            ExpandSweepSelectionAt(pointer);
        }

        private void HistoryList_PreviewMouseLeftButtonUp(object sender, MouseButtonEventArgs e)
        {
            bool wasDragging = sweepInProgress;
            CancelSweepSelection();
            if (wasDragging)
            {
                suppressPasteThisMouseUp = true;
                e.Handled = true;
                Dispatcher.BeginInvoke(new Action(() => suppressPasteThisMouseUp = false),
                    DispatcherPriority.Background);
            }
        }

        private void CancelSweepSelection()
        {
            sweepAutoScrollTimer?.Stop();
            sweepAnchor = null;
            sweepInProgress = false;
            if (Mouse.Captured == HistoryList) Mouse.Capture(null);
        }


        // ========================================
        // PERSISTED SETTINGS: LANGUAGE, THEMES, STARTUP, SCALE
        // ========================================
        private void LoadPreferences()
        {
            try
            {
                if (File.Exists(settingsPath))
                    preferences = JsonSerializer.Deserialize<AppPreferences>(File.ReadAllText(settingsPath))
                        ?? new AppPreferences();
            }
            catch { preferences = new AppPreferences(); }
            if (preferences.Scale == 50) preferences.Scale = 75;
            if (preferences.Scale is not (75 or 100 or 125 or 150)) preferences.Scale = 100;
            if (preferences.Language is not ("en" or "ar")) preferences.Language = "en";
            if (preferences.Theme is not ("purple" or "dark" or "light")) preferences.Theme = "purple";
        }

        private void SavePreferences()
        {
            try
            {
                Directory.CreateDirectory(dataFolder);
                string temporary = settingsPath + ".tmp";
                File.WriteAllText(temporary, JsonSerializer.Serialize(preferences, new JsonSerializerOptions { WriteIndented = true }));
                File.Move(temporary, settingsPath, true);
            }
            catch (Exception ex) { Debug.WriteLine("Could not save settings: " + ex); }
        }

        private void ApplyPreferences()
        {
            BeginAnimation(DisplayInterfaceScaleProperty, null);
            DisplayInterfaceScale = preferences.Scale / 100.0;
            AppScaleTransform.ScaleX = uiScale;
            AppScaleTransform.ScaleY = uiScale;
            UpdateScaleLayout();
            ApplyTheme();
            ApplyLanguage();
            RefreshSettingsButtonStates();
        }

        private void ScaleHost_SizeChanged(object sender, SizeChangedEventArgs e)
        {
            ClearLanguageSurface(refreshViews: true);
            UpdateScaleLayout();
        }

        private void UpdateScaleLayout()
        {
            if (AppRoot == null || ScaleHost == null || uiScale <= 0 ||
                ScaleHost.ActualWidth <= 0 || ScaleHost.ActualHeight <= 0) return;
            if (!interfaceScaleAnimating) HistoryTextPreview.SetInterfaceScale(AppRoot, uiScale);
            // LayoutTransform scales all UI while the inverse-sized content keeps
            // the available viewport exactly aligned to the physical window.
            AppRoot.Width = Math.Max(1, (ScaleHost.ActualWidth - AppRoot.Margin.Left - AppRoot.Margin.Right) / uiScale);
            AppRoot.Height = Math.Max(1, (ScaleHost.ActualHeight - AppRoot.Margin.Top - AppRoot.Margin.Bottom) / uiScale);
            if (!interfaceScaleAnimating)
            {
                StopSmoothScroll();
                historyScrollViewer = null;
            }
        }

        private void SettingsToggleButton_Click(object sender, RoutedEventArgs e)
        {
            PulseNavigationButton(SettingsToggleButton);
            ToggleSettings(!isSettingsOpen);
        }

        private void ToggleSettings(bool open)
        {
            if (!open) ClearLanguageSurface(refreshViews: true);
            if (transferPopupOpen) SetTransferPopupOpen(false);
            StopMousePan();
            StopSmoothScroll();
            isSettingsOpen = open;
            HistoryHost.Visibility = open || transferPopupOpen ? Visibility.Hidden : Visibility.Visible;
            StopBackToTop();
            RefreshBackToTopButton();
            if (open)
            {
                if (searchPanelOpen) ToggleSearchPanel(false);
                SettingsPanel.Visibility = Visibility.Visible;
                SettingsPanel.BeginAnimation(OpacityProperty, MakeEaseAnimation(0, 1, 190));
                RefreshDatabaseStats();
                RefreshSettingsButtonStates();
            }
            else
                SettingsPanel.Visibility = Visibility.Collapsed;
            RefreshTabAppearance();
        }

        private void EnglishButton_Click(object sender, RoutedEventArgs e) => SetLanguage("en");
        private void ArabicButton_Click(object sender, RoutedEventArgs e) => SetLanguage("ar");
        private void SetLanguage(string language)
        {
            if (preferences.Language == language) return;
            CaptureLanguageSurface();
            preferences.Language = language;
            ApplyLanguage();
            RefreshSettingsButtonStates();
            AnimateLanguageChange();
            SavePreferences();
        }

        private void ApplyLanguage()
        {
            if (AppRoot == null) return;
            AppRoot.FlowDirection = IsArabic ? FlowDirection.RightToLeft : FlowDirection.LeftToRight;
            TransferPopup.FlowDirection = IsArabic ? FlowDirection.RightToLeft : FlowDirection.LeftToRight;
            // AppRoot mirrors the grid in Arabic; its leading edge remains Left
            // in layout coordinates and appears physically beside the right rail.
            TransferPopup.HorizontalAlignment = HorizontalAlignment.Stretch;
            TransferPopup.RenderTransformOrigin = new Point(0, 0);
            TransferFloatingButton.ToolTip = T("Uploads and downloads", "عمليات الرفع والتحميل");
            // Keep contents aligned with the active app language, including preview.
            PreviewTextBox.FlowDirection = TextReadingDirection.Detect(PreviewTextBox.Text);
            PreviewTextBox.TextAlignment = IsArabic ? TextAlignment.Right : TextAlignment.Left;
            SearchBox.FlowDirection = AppRoot.FlowDirection;
            SearchHint.FlowDirection = AppRoot.FlowDirection;
            UpdateSearchHint();
            CompletionNotice.FlowDirection = AppRoot.FlowDirection;
            TaglineText.Text = T("Your clipboard, always remembered", "حافظتك محفوظة دائمًا");
            UpdateHeaderSearchLayout();
            SearchToggleButton.ToolTip = T("Search", "بحث");
            SettingsToggleButton.ToolTip = T("Settings", "الإعدادات");
            TextTabButton.ToolTip = T("Text", "النصوص");
            PicturesTabButton.ToolTip = T("Pictures", "الصور");
            FilesTabButton.ToolTip = T("Files", "الملفات");
            TrashTabButton.ToolTip = T("Trash", "المحذوفات");
            foreach (Button navigation in new[] { TextTabButton, PicturesTabButton, FilesTabButton, TrashTabButton, SettingsToggleButton })
                System.Windows.Automation.AutomationProperties.SetName(navigation, navigation.ToolTip.ToString());
            MinimizeWindowButton.ToolTip = T("Minimize to tray", "تصغير إلى شريط النظام");
            CloseWindowButton.ToolTip = T("Keep running in tray", "متابعة التشغيل في شريط النظام");
            CloseSearchButton.ToolTip = T("Close search", "إغلاق البحث");
            SettingsHeading.Text = T("Settings", "الإعدادات");
            TransferSubtitle.Text = T("Directly between your devices", "مباشرة بين أجهزتك");
            CopyPairingLinkLabel.Text = T("Copy pairing link", "نسخ رابط الاقتران");
            UpdateTransferDirection();
            LanguageHeading.Text = T("App language", "لغة التطبيق");
            AppearanceHeading.Text = T("Appearance", "المظهر");
            PurpleThemeButton.Content = T("Purple", "بنفسجي");
            DarkThemeButton.Content = T("Dark", "داكن");
            LightThemeButton.Content = T("Light", "فاتح");
            ScaleHeading.Text = T("Interface scale", "حجم الواجهة");
            ScaleHelpText.Text = T("Changes the size of all interface elements.", "يغيّر حجم النصوص وجميع عناصر الواجهة.");
            StartupHeading.Text = T("Windows startup", "التشغيل مع ويندوز");
            UpdateAutoCaptureSettings();
            StartWithWindowsCheckBox.Content = T("Launch ClipVault when I sign in to Windows", "تشغيل ClipVault عند تسجيل الدخول إلى ويندوز");
            StartupHelpText.Text = T("Recommended: launch ClipVault with Windows so it can keep saving new copies in the background, even when you haven't opened its window. Without the app running, new clipboard items can't be recorded.",
                "ننصح بتشغيل ClipVault مع ويندوز حتى يستمر في حفظ النسخ الجديدة بالخلفية دون فتح النافذة. عند توقف التطبيق لن تُسجّل العناصر المنسوخة الجديدة.");
            StorageHeading.Text = T("Storage", "التخزين");
            PeerHeading.Text = T("Device sync", "مزامنة الأجهزة");
            ManagePeerSyncButton.Content = T("Manage Devices", "إدارة الأجهزة");
            PeerManagerHeading.Text = T("Manage Devices", "إدارة الأجهزة");
            PeerManagerSubtitle.Text = T("Pair devices and choose what to share", "اربط أجهزتك واختر ما تريد مشاركته");
            PeerDevicesHeading.Text = T("Paired devices", "الأجهزة المقترنة");
            PeerDevicesEmpty.Text = T("No paired devices yet", "لا توجد أجهزة مقترنة بعد");
            PastePairingLinkLabel.Text = T("Paste link", "لصق الرابط");
            CreatePairingLabel.Text = T("Pair a device", "ربط جهاز");
            CopyPairingLinkButton.ToolTip = T("Copy pairing link", "نسخ رابط الربط");
            System.Windows.Automation.AutomationProperties.SetName(CopyPairingLinkButton, (string)CopyPairingLinkButton.ToolTip);
            ResetPairingsButton.Content = T("Unpair all devices", "إلغاء ربط كل الأجهزة");
            PairingQrHeading.Text = T("Pair a new device", "ربط جهاز جديد");
            PairingQrHint.Text = T("Scan from ClipVault on your other device.", "امسح الرمز من ClipVault على جهازك الآخر.");
            RefreshPeerSyncStatus();
            UpdateSyncKinds();
            RefreshStorageButton.Content = T("Refresh", "تحديث");
            OpenStorageButton.Content = T("Open folder", "فتح المجلد");
            EraseStoredContentButton.Content = T("Erase all stored content", "مسح كل المحتوى المحفوظ");
            OptimizeStorageButton.Content = T("Optimize local database", "تحسين قاعدة البيانات المحلية");
            SelectAllButton.Content = "";
            ClearSelectionButtonLabel.Text = T("Clear", "إلغاء التحديد");
            TrashClearSelectionButtonLabel.Text = ClearSelectionButtonLabel.Text;
            DeleteSelectedButtonLabel.Text = T("Delete selected", "حذف المحدد");
            DeleteAllButtonLabel.Text = T("Delete all", "حذف الكل");
            PermanentDeleteSelectedButtonLabel.Text = T("Delete selected", "حذف المحدد");
            HistoryHeading.Text = LocalizedHistoryHeading();
            SettingsHeroSubtitle.Text = T("Your clipboard, on your devices", "حافظتك على أجهزتك");
            AppearanceSubtitle.Text = T("Theme and language", "الثيم واللغة");
            ColorThemeHeading.Text = T("Color theme", "ألوان الواجهة");
            RefreshPeerSyncStatus();
            TrashRetentionNotice.Text = T("Each item is permanently deleted 30 days after it is moved to Trash.",
                "يُحذف كل عنصر نهائيًا بعد 30 يومًا من تاريخ نقله إلى السلة.");
            EmptyTrashButtonLabel.Text = T("Empty Trash", "إفراغ السلة");
            RestoreSelectedButtonLabel.Text = T("Restore", "استعادة");
            RestoreAllButtonLabel.Text = T("Restore all", "استعادة الكل");
            PreviewHeading.Text = T("Full content", "المحتوى بالكامل");
            SettingsCloseButton.ToolTip = T("Close settings", "إغلاق الإعدادات");
            SearchBox.ToolTip = T("Search current tab", "بحث في التبويب الحالي");
            SearchBox.Language = System.Windows.Markup.XmlLanguage.GetLanguage(IsArabic ? "ar-SA" : "en-US");
            Resources["ImagePasteHint"] = T("Click to paste image", "اضغط للصق الصورة");
            Resources["TipSelect"] = T("Select item", "تحديد العنصر");
            Resources["TipReorder"] = T("Drag to reorder", "اسحب لإعادة الترتيب");
            Resources["TipPin"] = T("Pin / unpin", "تثبيت / إلغاء التثبيت");
            Resources["TipTrash"] = T("Move to Trash", "نقل إلى المحذوفات");
            Resources["TipRestore"] = T("Restore", "استعادة");
            Resources["TipDeleteForever"] = T("Delete permanently", "حذف نهائي");
            Resources["TipPreview"] = T("View full content", "عرض المحتوى بالكامل");
            Resources["TipBackToTop"] = T("Back to top", "الرجوع للأعلى");
            System.Windows.Automation.AutomationProperties.SetName(BackToTopButton, T("Back to top", "الرجوع للأعلى"));
            // Window titles and confirmation dialogs also reflect the selected language.
            Title = "ClipVault";
            if (!languageRefreshDeferred)
            {
                LoadClipboardHistory();
                RefreshDatabaseStatsIfOpen();
            }
        }

        private void ThemeButton_Click(object sender, RoutedEventArgs e)
        {
            if ((sender as Button)?.Tag is not string name) return;
            if (preferences.Theme == name) return;
            PulseNavigationButton((Button)sender);
            var previousColors = CaptureThemeColors();
            preferences.Theme = name;
            ApplyTheme();
            RefreshSettingsButtonStates();
            AnimateThemeChange(previousColors);
            SavePreferences();
        }

        private void ApplyTheme()
        {
            // Light uses accessible dark text on white surfaces. Dark is neutral.
            // Purple matches the application's original look and remains default.
            var colors = preferences.Theme switch
            {
                "light" => new Dictionary<string, string> {
                    ["ThemeWindow"]="#F8F5FF", ["ThemePanel"]="#F0E9FF", ["ThemeCard"]="#FFFFFF",
                    ["ThemePinned"]="#EAD8FF", ["ThemeSelected"]="#DCC3FF", ["ThemeButton"]="#E8DAFF",
                    ["ThemeText"]="#24123B", ["ThemeMuted"]="#66517C", ["ThemeBrand"]="#7026CD",
                    ["ThemeAccent"]="#8134DF", ["ThemeDanger"]="#FFD6E2", ["ThemeSuccess"]="#B8F0DC",
                    ["ThemeDialog"]="#FFFFFF", ["ThemeBorder"]="#B896E3", ["ThemeImageBackground"]="#EDE2FF",
                    ["ThemeOverlay"]="#990E0A1A", ["ThemeOnAccent"]="#FFFFFF", ["ThemeThumb"]="#9270B8",
                    ["ThemeThumbHover"]="#8134DF", ["ThemeThumbDrag"]="#7026CD",
                    ["ThemeInput"]="#F4ECFF", ["ThemeCheckbox"]="#FFFFFF", ["ThemeCheckboxBorder"]="#9470C2"
                },
                "dark" => new Dictionary<string, string> {
                    ["ThemeWindow"]="#111318", ["ThemePanel"]="#1B2028", ["ThemeCard"]="#292E38",
                    ["ThemePinned"]="#323544", ["ThemeSelected"]="#3D4257", ["ThemeButton"]="#2D3340",
                    ["ThemeText"]="#F4F6FA", ["ThemeMuted"]="#ACB6C5", ["ThemeBrand"]="#AAB9F8",
                    ["ThemeAccent"]="#5869AC", ["ThemeDanger"]="#603543", ["ThemeSuccess"]="#2E584C",
                    ["ThemeDialog"]="#242936", ["ThemeBorder"]="#525F78", ["ThemeImageBackground"]="#171C24",
                    ["ThemeOverlay"]="#CB0E111B", ["ThemeOnAccent"]="#FFFFFF", ["ThemeThumb"]="#67738A",
                    ["ThemeThumbHover"]="#92A8E3", ["ThemeThumbDrag"]="#7C8ED2",
                    ["ThemeInput"]="#2D3340", ["ThemeCheckbox"]="#1B2028", ["ThemeCheckboxBorder"]="#78849A"
                },
                _ => new Dictionary<string, string> {
                    ["ThemeWindow"]="#0C0915", ["ThemePanel"]="#1A1527", ["ThemeCard"]="#1A1527",
                    ["ThemePinned"]="#2F2645", ["ThemeSelected"]="#392E57", ["ThemeButton"]="#1A1527",
                    ["ThemeText"]="#FFFFFF", ["ThemeMuted"]="#ABA5C1", ["ThemeBrand"]="#947AF9",
                    ["ThemeAccent"]="#4F3E7D", ["ThemeDanger"]="#3E2A47", ["ThemeSuccess"]="#33584D",
                    ["ThemeDialog"]="#1A1527", ["ThemeBorder"]="#2F2644", ["ThemeImageBackground"]="#0F0C1A",
                    ["ThemeOverlay"]="#CB0C0915", ["ThemeOnAccent"]="#FFFFFF", ["ThemeThumb"]="#4F3E7D",
                    ["ThemeThumbHover"]="#947AF9", ["ThemeThumbDrag"]="#947AF9",
                    ["ThemeInput"]="#171325", ["ThemeCheckbox"]="#1A1527", ["ThemeCheckboxBorder"]="#514779"
                }
            };
            foreach (var (key, color) in colors)
                Resources[key] = new SolidColorBrush((Color)ColorConverter.ConvertFromString(color));
            Color ThemeColor(string key) => ((SolidColorBrush)FindResource(key)).Color;
            void SetBrush(string key, string reference) => Resources[key] = FindResource(reference);
            void SetGradient(string key, Color start, Color end) => Resources[key] = new LinearGradientBrush(start, end, 45);
            Color Sample(string hex) => (Color)ColorConverter.ConvertFromString(hex);
            bool purple = preferences.Theme is not ("dark" or "light");
            bool light = preferences.Theme == "light";
            SetGradient("SelectionCardBrush", purple ? Sample("#44376A") : ThemeColor("ThemeSelected"),
                purple ? Sample("#1A172A") : ThemeColor("ThemePinned"));
            SetGradient("SelectedControlBrush", purple ? Sample("#2F2645") : ThemeColor("ThemeSelected"),
                purple ? Sample("#1A1527") : ThemeColor("ThemeCard"));
            SetGradient("DangerActionBrush", purple ? Sample("#432F4B") : ThemeColor("ThemeDanger"),
                purple ? Sample("#1D192A") : ThemeColor("ThemeCard"));
            SetGradient("SegmentTrackBrush", purple ? Sample("#1A1527") : ThemeColor("ThemeButton"),
                purple ? Sample("#0C0915") : ThemeColor("ThemeWindow"));
            SetGradient("StorageSurfaceBrush", purple ? Sample("#171325") : ThemeColor("ThemeCard"),
                purple ? Sample("#0F0C1A") : ThemeColor("ThemePanel"));
            void SetInk(string key, Color color) => Resources[key] = new SolidColorBrush(color);
            SetInk("TransferPercentageBrush", Sample(light ? "#666666" : "#B8B8B8"));
            SetInk("DangerInkBrush", Sample(light ? "#AD2451" : "#E47387"));
            SetInk("DangerOutlineBrush", light ? Sample("#D87596") : purple ? Sample("#78445B") : ThemeColor("ThemeBorder"));
            SetInk("ActiveOutlineBrush", light ? Sample("#9254D8") : purple ? Sample("#514779") : ThemeColor("ThemeBorder"));
            SetBrush("BadgeBrush", "ThemeBrand");
            SetInk("BadgeInkBrush", light ? Sample("#FFFFFF") : ThemeColor("ThemeWindow"));
            SetInk("StorageTextBrush", Sample(light ? "#7026CD" : "#B78CFF"));
            SetInk("StorageImageBrush", Sample(light ? "#00717F" : "#51E3F1"));
            SetInk("StorageFileBrush", Sample(light ? "#B72164" : "#FF82AE"));
            SetInk("StorageDatabaseBrush", Sample(light ? "#875600" : "#FFCB5B"));
            foreach (var (label, brush) in new[] { (StorageTextLegend, "StorageTextBrush"),
                (StorageImagesLegend, "StorageImageBrush"), (StorageFilesLegend, "StorageFileBrush"),
                (StorageDbLegend, "StorageDatabaseBrush") })
                label.SetResourceReference(TextBlock.ForegroundProperty, brush);
            SetGradient("ItemSizeSurfaceBrush", Sample(light ? "#E5D4FF" : purple ? "#302747" : "#292F3C"), ThemeColor("ThemePanel"));
            SetGradient("TransferCardSurfaceBrush", ThemeColor("ThemeCard"), ThemeColor("ThemeDialog"));
            SetBrush("TransferFillBrush", "TransferPercentageBrush");
            // Refresh local button overrides used by active tabs.
            RefreshTabAppearance();
        }

        private void RefreshTabAppearance()
        {
            if (TextTabButton == null || PicturesTabButton == null || TrashTabButton == null) return;
            var activeBg = (Brush)FindResource("SelectedControlBrush");
            var inactiveBg = (Brush)FindResource("ThemeButton");
            var activeFg = (Brush)FindResource("ThemeBrand");
            var inactiveFg = (Brush)FindResource("ThemeText");
            foreach (var (button, tab) in new[] {
                (TextTabButton, HistoryTab.Text),
                (PicturesTabButton, HistoryTab.Pictures),
                (FilesTabButton, HistoryTab.Files),
                (TrashTabButton, HistoryTab.Trash) })
            {
                bool active = currentTab == tab && !isSettingsOpen && !transferPopupOpen;
                button.Background = active ? activeBg : inactiveBg;
                button.Foreground = active ? activeFg : inactiveFg;
                button.SetResourceReference(Control.BorderBrushProperty, active ? "ActiveOutlineBrush" : "ThemeBorder");
                button.BorderThickness = new Thickness(1);
                System.Windows.Automation.AutomationProperties.SetItemStatus(button, active ? T("Selected", "محدد") : "");
            }
            SettingsToggleButton.Background = isSettingsOpen ? activeBg : inactiveBg;
            SettingsToggleButton.Foreground = isSettingsOpen ? activeFg : inactiveFg;
            SettingsToggleButton.SetResourceReference(Control.BorderBrushProperty, isSettingsOpen ? "ActiveOutlineBrush" : "ThemeBorder");
            TransferFloatingButton.Background = transferPopupOpen ? activeBg : inactiveBg;
            TransferFloatingButton.Foreground = transferPopupOpen ? activeFg : inactiveFg;
            TransferFloatingButton.SetResourceReference(Control.BorderBrushProperty, transferPopupOpen ? "ActiveOutlineBrush" : "ThemeBorder");
            TransferFloatingButton.BorderThickness = new Thickness(1);
            SearchToggleButton.IsEnabled = !transferPopupOpen;
            System.Windows.Automation.AutomationProperties.SetItemStatus(TransferFloatingButton,
                transferPopupOpen ? T("Selected", "محدد") : "");
        }

        private void RefreshSettingsButtonStates()
        {
            if (EnglishButton == null) return;
            EnglishButton.Content = "English";
            ArabicButton.Content = "العربية";
            PurpleThemeButton.Content = T("Purple", "بنفسجي");
            DarkThemeButton.Content = T("Dark", "داكن");
            LightThemeButton.Content = T("Light", "فاتح");
            foreach (Button b in new[] { EnglishButton, ArabicButton, PurpleThemeButton,
                DarkThemeButton, LightThemeButton })
            {
                b.Background = Brushes.Transparent;
                b.BorderBrush = Brushes.Transparent;
                System.Windows.Automation.AutomationProperties.SetItemStatus(b, "");
                b.Foreground = (Brush)FindResource("ThemeMuted");
            }
            foreach (Button active in new[] {
                IsArabic ? ArabicButton : EnglishButton,
                preferences.Theme switch { "light" => LightThemeButton,
                    "dark" => DarkThemeButton, _ => PurpleThemeButton } })
            {
                active.Background = (Brush)FindResource("SelectedControlBrush");
                active.Foreground = (Brush)FindResource("ThemeText");
                active.Content = "✓ " + active.Content;
                active.BorderBrush = (Brush)FindResource("ThemeBrand");
                System.Windows.Automation.AutomationProperties.SetItemStatus(active, T("Selected", "محدد"));
            }
            settingScaleSlider = true;
            InterfaceScaleSlider.Value = preferences.Scale;
            ScaleValueText.Text = preferences.Scale + "%";
            settingScaleSlider = false;
            settingStartupCheckbox = true;
            StartWithWindowsCheckBox.IsChecked = IsStartupRegistered();
            settingStartupCheckbox = false;
        }

        private static bool IsStartupRegistered()
        {
            try
            {
                using var key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run");
                return key?.GetValue("ClipVault") is string value && !string.IsNullOrWhiteSpace(value);
            }
            catch { return false; }
        }

        private async void StartWithWindowsCheckBox_Changed(object sender, RoutedEventArgs e)
        {
            if (settingStartupCheckbox || StartWithWindowsCheckBox == null) return;
            bool enabled = StartWithWindowsCheckBox.IsChecked == true;
            try
            {
                using var key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true)
                    ?? Registry.CurrentUser.CreateSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true);
                if (enabled)
                {
                    string exe = Environment.ProcessPath ?? "";
                    if (string.IsNullOrWhiteSpace(exe) || !exe.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) ||
                        !File.Exists(exe) || Path.GetFileName(exe).Equals("dotnet.exe", StringComparison.OrdinalIgnoreCase))
                        throw new InvalidOperationException(T("Please publish ClipVault as an EXE before enabling startup.",
                            "يرجى نشر ClipVault بصيغة EXE قبل تفعيل التشغيل التلقائي."));
                    key.SetValue("ClipVault", "\"" + exe + "\"");
                }
                else key.DeleteValue("ClipVault", false);
            }
            catch (Exception ex)
            {
                settingStartupCheckbox = true;
                StartWithWindowsCheckBox.IsChecked = !enabled;
                settingStartupCheckbox = false;
                await ShowAppDialogAsync(T("Startup setting failed", "تعذر تغيير إعداد التشغيل"), ex.Message,
                    T("OK", "حسنًا"), false);
            }
        }

        private static string FormatBytes(long bytes)
        {
            double size = bytes;
            string[] units = { "B", "KB", "MB", "GB", "TB" };
            int unit = 0;
            while (size >= 1024 && unit < units.Length - 1) { size /= 1024; unit++; }
            return $"{size:0.##} {units[unit]}";
        }

        private void RefreshDatabaseStatsIfOpen()
        {
            if (isSettingsOpen) RefreshDatabaseStats();
        }

        private (long Database, long Images, long Files) ReadStorageUsage()
        {
            long dbSize = new[] { databasePath, databasePath + "-wal", databasePath + "-shm" }
                .Where(File.Exists).Sum(path => new FileInfo(path).Length);
            long imageBytes = Directory.Exists(imagesFolder)
                ? Directory.EnumerateFiles(imagesFolder, "*.png").Sum(path => new FileInfo(path).Length) : 0;
            long fileBytes = Directory.Exists(filesFolder)
                ? Directory.EnumerateFiles(filesFolder, "*", SearchOption.AllDirectories)
                    .Sum(path => new FileInfo(path).Length) : 0;
            return (dbSize, imageBytes, fileBytes);
        }

        private void RefreshDatabaseStats()
        {
            if (StorageTotalText == null) return;
            try
            {
                var usage = ReadStorageUsage();
                UpdateStorageChart(usage.Database, usage.Images, usage.Files);
            }
            catch (Exception ex) { StorageTotalLabel.Text = T("Storage unavailable", "تعذر قراءة التخزين"); Debug.WriteLine(ex); }
        }

        private async void RefreshStorageButton_Click(object sender, RoutedEventArgs e)
        {
            RefreshStorageButton.IsEnabled = false;
            var progress = new ProgressBar
            {
                IsIndeterminate = true, Width = 70, Height = 5,
                ToolTip = T("Refreshing storage…", "جارٍ تحديث التخزين…")
            };
            progress.SetResourceReference(Control.ForegroundProperty, "ThemeBrand");
            RefreshStorageButton.Content = progress;
            try
            {
                var usage = await Task.Run(ReadStorageUsage);
                UpdateStorageChart(usage.Database, usage.Images, usage.Files);
                RefreshStorageButton.Content = T("✓ Refreshed", "✓ تم التحديث");
            }
            catch (Exception ex)
            {
                Debug.WriteLine(ex);
                RefreshStorageButton.Content = T("Refresh failed", "تعذر التحديث");
            }
            await Task.Delay(900);
            RefreshStorageButton.Content = T("Refresh", "تحديث");
            RefreshStorageButton.IsEnabled = true;
        }
        private void OpenStorageButton_Click(object sender, RoutedEventArgs e)
        {
            Directory.CreateDirectory(dataFolder);
            Process.Start(new ProcessStartInfo { FileName = dataFolder, UseShellExecute = true });
        }
        private async void OptimizeStorageButton_Click(object sender, RoutedEventArgs e)
        {
            if (!await ShowAppDialogAsync(T("Optimize local database?", "تحسين قاعدة البيانات المحلية؟"),
                T("Compacts the local clipboard database on this computer. ClipVault may pause briefly; no items will be deleted.",
                    "يضغط قاعدة بيانات الحافظة المحلية على هذا الكمبيوتر. قد يتوقف التطبيق لفترة قصيرة، ولن تُحذف أي عناصر."), T("Optimize", "تحسين"))) return;
            try
            {
                using var connection = Connect();
                using var command = connection.CreateCommand();
                command.CommandText = "VACUUM;";
                command.ExecuteNonQuery();
                RefreshDatabaseStats();
            }
            catch (Exception ex) { await ShowAppDialogAsync(T("Database error", "خطأ في قاعدة البيانات"), ex.Message, T("OK", "حسنًا"), false); }
        }

        private string LocalizeDialogTitle(string en)
        {
            if (!IsArabic) return en;
            return en switch
            {
                "Shortcut unavailable" => "الاختصار غير متاح",
                "Move to Trash?" => "نقل إلى المحذوفات؟",
                "Move all to Trash?" => "نقل جميع العناصر؟",
                "Delete permanently?" => "حذف نهائي؟",
                "Delete selected forever?" => "حذف المحدد نهائيًا؟",
                "Empty Trash permanently?" => "إفراغ سلة المحذوفات نهائيًا؟",
                "Picture not found" => "الصورة غير موجودة",
                "Copied to clipboard" => "تم النسخ إلى الحافظة",
                "Ready to paste" => "جاهز للصق",
                "Paste failed" => "فشل اللصق",
                _ => en
            };
        }
        private string LocalizeConfirmLabel(string en)
        {
            if (!IsArabic) return en;
            return en switch
            {
                "Move to Trash" => "نقل إلى المحذوفات",
                "Move all" => "نقل الكل",
                "Delete forever" => "حذف نهائي",
                "Empty Trash" => "إفراغ السلة",
                "Got it" or "OK" => "حسنًا",
                _ => en
            };
        }
        private string LocalizeDialogMessage(string en)
        {
            if (!IsArabic) return en;
            if (en.StartsWith("Move every", StringComparison.Ordinal)) return "هل تريد نقل كل العناصر، بما فيها المثبّتة، إلى المحذوفات؟ يمكنك استعادتها لاحقًا.";
            if (en.StartsWith("Move ", StringComparison.Ordinal) && en.Contains("selected items")) return "هل تريد نقل العناصر المحددة إلى سلة المحذوفات؟ يمكنك استعادتها لاحقًا.";
            if (en.StartsWith("Permanently delete ", StringComparison.Ordinal)) return "هل تريد حذف العناصر المحددة نهائيًا؟ لا يمكن التراجع عن ذلك.";
            return en switch
            {
                "Ctrl + Shift + V is already being used by another application." => "يستخدم تطبيق آخر الاختصار Ctrl + Shift + V.",
                "This item will be deleted forever. This cannot be undone." => "سيُحذف هذا العنصر نهائيًا ولا يمكن استعادته.",
                "Everything in Trash, including pictures, will be deleted forever. This cannot be undone." => "سيتم حذف جميع عناصر السلة، بما فيها الصور، نهائيًا ولا يمكن التراجع عن ذلك.",
                "The previous application couldn't be focused. Press Ctrl + V to paste manually." => "تعذر الرجوع إلى التطبيق السابق. اضغط Ctrl + V للصق يدويًا.",
                "This picture is missing from ClipVault storage." => "ملف الصورة غير موجود في تخزين ClipVault.",
                "Use Ctrl + Shift + V to open ClipVault from the app where you want to paste." => "افتح ClipVault من التطبيق المطلوب باستخدام Ctrl + Shift + V ثم اختر العنصر للصقه.",
                _ => en
            };
        }

        // ========================================
        protected override void OnClosed(EventArgs e)
        {
            ClearLanguageSurface(refreshViews: false);
            transferHistoryWrite?.Wait(TimeSpan.FromSeconds(1));
            StopBackToTop();
            ++historyLoadVersion;
            historyLoadCancellation?.Cancel();
            ++previewLoadVersion;
            RemoveDragPreview();
            StopMousePan();
            CancelSweepSelection();
            StopSmoothScroll();
            StopTransferAnimations();
            StopHeaderSearchAnimation();
            searchDebounce.Stop();
            clipboardFallbackTimer?.Stop();
            historyDateTimer?.Stop();
            pendingDialog?.TrySetResult(false);
            pendingDialog = null;
            if (windowHandle != IntPtr.Zero)
            {
                if (clipboardListenerRegistered) RemoveClipboardFormatListener(windowHandle);
                UnregisterHotKey(windowHandle, HOTKEY_ID);
            }
            windowSource?.RemoveHook(WindowMessageHook);
            System.Net.NetworkInformation.NetworkChange.NetworkAvailabilityChanged -= PeerNetworkAvailabilityChanged;
            trashRetentionTimer?.Stop();
            peerUiRefreshTimer.Stop();
            peerWriteDebounce.Stop();
            peerSync?.Dispose();
            StopSyncNotifications();
            transfersHousekeepingTimer.Stop();
            trayIcon?.Dispose();
            trayIcon = null;
            base.OnClosed(e);
        }
    }
}
