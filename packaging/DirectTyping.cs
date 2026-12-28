using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Web.Script.Serialization;
using System.Windows.Automation;
using System.Windows.Forms;

internal sealed class DirectTyping : IDisposable
{
    internal const int HotkeyMessage = 0x0312;
    internal const int HotkeyId = GlobalShortcut.Id;
    private readonly Form owner;
    private readonly Action<object> send;
    private readonly string settingsPath;
    private readonly Timer timer = new Timer { Interval = 90 };
    private readonly NotifyIcon tray;
    internal event Action RestoreRequested;
    internal event Action ExitRequested;
    private bool background, explained;
    private string liveState;
    private readonly ToolStripMenuItem startCommand, stopCommand, disableCommand;
    private readonly ContextMenuStrip menu;
    private readonly Timer hoverTimer = new Timer { Interval = 600 };
    private readonly GlobalShortcut shortcut;
    private readonly Icon idleIcon, recordingIcon;
    private readonly RecordingNotice notice = new RecordingNotice();
    private readonly MouseHook outsideClick;
    private IntPtr menuHook;
    private Point hoverPosition;
    private readonly JavaScriptSerializer json = new JavaScriptSerializer { MaxJsonLength = 100000 };
    private readonly Queue<string> pending = new Queue<string>();
    private Settings settings;
    private bool recording;
    private bool shortcutCapture;
    private bool blocked;
    private bool closing;
    private bool ready;
    private bool startSent;
    private bool stopping;
    private bool failed;
    private string run;
    private IntPtr previous;
    private IntPtr target;
    private IntPtr control;
    private int[] field;

    public sealed class Settings
    {
        public bool enabled = false;
        public bool tray = true;
        public bool hotkey = true;
        public uint modifiers = 6;
        public uint key = 120;
        public int[] keys;
        public string model = "shenava-koochik";
    }

    internal DirectTyping(Form owner, string profile, Action<object> send)
    {
        this.owner = owner;
        this.send = send;
        shortcut = new GlobalShortcut(owner, () => Toggle(false));
        settingsPath = Path.Combine(profile, "direct-typing.json");
        settings = new Settings();
        try
        {
            if (File.Exists(settingsPath) && new FileInfo(settingsPath).Length <= 1024)
            {
                var saved = json.Deserialize<Settings>(File.ReadAllText(settingsPath));
                if (saved != null && GlobalShortcut.IsValid(KeysFor(saved)) && ValidModel(saved.model)) settings = saved;
            }
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
        catch (ArgumentException) { }
        catch (InvalidOperationException) { }

        idleIcon = StatusIcon(owner.Icon, Color.IndianRed);
        recordingIcon = StatusIcon(owner.Icon, Color.MediumSeaGreen);
        menu = new ContextMenuStrip { RightToLeft = RightToLeft.Yes };
        var restore = new ToolStripMenuItem("باز کردن آوانویس");
        restore.Click += delegate { owner.BeginInvoke(new Action(() => { if (RestoreRequested != null) RestoreRequested(); })); };
        var exit = new ToolStripMenuItem("خروج کامل…");
        exit.Click += delegate { owner.BeginInvoke(new Action(() => { if (ExitRequested != null) ExitRequested(); })); };
        startCommand = new ToolStripMenuItem("شروع تایپ مستقیم");
        startCommand.Image = MenuMark("▶", Color.MediumSeaGreen);
        startCommand.Click += delegate
        {
            menu.Close();
            owner.BeginInvoke(new Action(delegate { if (run == null) Toggle(true); }));
        };
        stopCommand = new ToolStripMenuItem("توقف و ذخیرهٔ ضبط");
        stopCommand.Image = MenuMark("■", Color.Goldenrod);
        stopCommand.Click += delegate
        {
            if (run != null) Stop();
            else if (liveState != null) send(new { action = "desktop-stop-live" });
        };
        disableCommand = new ToolStripMenuItem("خاموش کردن تایپ مستقیم");
        disableCommand.Image = MenuMark("×", Color.IndianRed);
        disableCommand.Click += delegate
        {
            if (!settings.enabled) return;
            Save(new Settings { enabled = false, tray = settings.tray, hotkey = settings.hotkey,
                keys = KeysFor(settings), model = settings.model }, disablingFromTray: true);
            if (settings.enabled) return;
            if (run != null) Stop();
            else Feedback("تایپ مستقیم خاموش شد", Color.IndianRed, 2200);
        };
        menu.Items.AddRange(new ToolStripItem[] { restore, new ToolStripSeparator(),
            startCommand, stopCommand, disableCommand, new ToolStripSeparator(), exit });
        outsideClick = CloseMenuOnOutsideClick;
        menu.Opened += delegate
        {
            hoverTimer.Stop();
            menuHook = SetWindowsHookEx(14, outsideClick, GetModuleHandle(null), 0);
        };
        menu.Closed += delegate { ReleaseMenuHook(); };
        tray = new NotifyIcon { Icon = idleIcon, Text = "تایپ مستقیم آوانویس", ContextMenuStrip = menu };
        tray.MouseUp += (sender, e) =>
        {
            if (e.Button != MouseButtons.Left) return;
            if (background && RestoreRequested != null) RestoreRequested();
            else ShowMenu();
        };
        tray.BalloonTipClicked += delegate { if (RestoreRequested != null) RestoreRequested(); };
        tray.MouseMove += delegate
        {
            if (background || menu.Visible) return;
            hoverPosition = Cursor.Position;
            hoverTimer.Stop();
            hoverTimer.Start();
        };
        hoverTimer.Tick += delegate
        {
            hoverTimer.Stop();
            if (!background && Math.Abs(Cursor.Position.X - hoverPosition.X) <= 5 && Math.Abs(Cursor.Position.Y - hoverPosition.Y) <= 5)
                ShowMenu();
        };
        timer.Tick += delegate { Tick(); };
        timer.Start();
        ApplyRegistration(settings);
        RefreshTray();
    }

    private sealed class TrayPalette : ProfessionalColorTable
    {
        private readonly Color background, selection, border;
        internal TrayPalette(bool dark)
        {
            background = dark ? Color.FromArgb(17, 42, 50) : Color.White;
            selection = dark ? Color.FromArgb(30, 78, 85) : Color.FromArgb(222, 243, 241);
            border = dark ? Color.FromArgb(51, 82, 91) : Color.FromArgb(211, 226, 227);
        }
        public override Color ToolStripDropDownBackground { get { return background; } }
        public override Color ImageMarginGradientBegin { get { return background; } }
        public override Color ImageMarginGradientMiddle { get { return background; } }
        public override Color ImageMarginGradientEnd { get { return background; } }
        public override Color MenuItemSelected { get { return selection; } }
        public override Color MenuItemBorder { get { return selection; } }
        public override Color MenuBorder { get { return border; } }
        public override Color SeparatorDark { get { return border; } }
        public override Color SeparatorLight { get { return background; } }
    }

    internal void SetTheme(bool dark)
    {
        if (SystemInformation.HighContrast)
        {
            menu.Renderer = new ToolStripSystemRenderer();
            menu.BackColor = notice.BackColor = SystemColors.Menu;
            menu.ForeColor = notice.ForeColor = SystemColors.MenuText;
            return;
        }
        var colors = new TrayPalette(dark);
        menu.Renderer = new ToolStripProfessionalRenderer(colors) { RoundedEdges = false };
        menu.BackColor = notice.BackColor = colors.ToolStripDropDownBackground;
        menu.ForeColor = notice.ForeColor = dark ? Color.WhiteSmoke : Color.FromArgb(17, 42, 50);
    }

    private void ShowMenu()
    {
        if (tray.Visible && !menu.Visible) menu.Show(Cursor.Position);
    }

    private IntPtr CloseMenuOnOutsideClick(int code, IntPtr message, IntPtr data)
    {
        int kind = message.ToInt32();
        if (code >= 0 && menu.Visible && (kind == 0x201 || kind == 0x204 || kind == 0x207 || kind == 0x20B))
        {
            var point = new Point(Marshal.ReadInt32(data), Marshal.ReadInt32(data, 4));
            if (!menu.Bounds.Contains(point)) owner.BeginInvoke(new Action(() => menu.Close()));
        }
        return CallNextHookEx(menuHook, code, message, data);
    }

    private void ReleaseMenuHook()
    {
        if (menuHook == IntPtr.Zero) return;
        UnhookWindowsHookEx(menuHook);
        menuHook = IntPtr.Zero;
    }

    private static Icon StatusIcon(Icon icon, Color color)
    {
        using (var bitmap = new Bitmap(32, 32))
        using (var graphics = Graphics.FromImage(bitmap))
        using (var fill = new SolidBrush(color))
        {
            graphics.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            graphics.DrawIcon(icon ?? SystemIcons.Application, new Rectangle(0, 0, 30, 30));
            graphics.FillEllipse(Brushes.Black, 19, 19, 13, 13);
            graphics.FillEllipse(fill, 21, 21, 10, 10);
            IntPtr handle = bitmap.GetHicon();
            try { using (var borrowed = Icon.FromHandle(handle)) return (Icon)borrowed.Clone(); }
            finally { DestroyIcon(handle); }
        }
    }

    private static Bitmap MenuMark(string symbol, Color color)
    {
        var image = new Bitmap(16, 16);
        using (var graphics = Graphics.FromImage(image))
        using (var brush = new SolidBrush(color))
            graphics.DrawString(symbol, SystemFonts.MenuFont, brush, 0, -2);
        return image;
    }

    private static int[] KeysFor(Settings settings)
    {
        if (settings.keys != null) return settings.keys;
        var keys = new List<int>();
        if ((settings.modifiers & 2) != 0) keys.Add(17);
        if ((settings.modifiers & 4) != 0) keys.Add(16);
        if ((settings.modifiers & 1) != 0) keys.Add(18);
        keys.Add((int)settings.key);
        return keys.ToArray();
    }

    private static bool ValidModel(string model) { return model == "shenava-koochik" || model == "tinyasr-en-fa"; }

    private bool ApplyRegistration(Settings value) { return shortcut.Configure(value.enabled && value.hotkey ? KeysFor(value) : null); }

    private bool ShortcutUnavailable
    {
        get { return settings.enabled && settings.hotkey && !shortcut.Active && !shortcutCapture; }
    }

    private bool CanStartFromTray
    {
        get { return settings.tray || (background && ShortcutUnavailable); }
    }

    internal void SetBackground(bool hidden)
    {
        background = hidden;
        hoverTimer.Stop();
        if (menu.Visible) menu.Close();
        RefreshTray();
        if (hidden && (!explained || recording || liveState == "recording"))
        {
            explained = true;
            try
            {
                tray.ShowBalloonTip(4000, "آوانویس در پس‌زمینه فعال است",
                    (recording || liveState == "recording" ? "ضبط صدا ادامه دارد. " : "") +
                    (ShortcutUnavailable ? "میانبر در دسترس نیست. برای تایپ یا خروج راست‌کلیک کنید." :
                    "برای باز کردن کلیک کنید. برای توقف یا خروج کامل راست‌کلیک کنید."), ToolTipIcon.Info);
            }
            catch (System.ComponentModel.Win32Exception) { }
        }
    }

    private void RefreshTray()
    {
        tray.Visible = background || settings.tray;
        timer.Interval = run == null ? 320 : 90;
        tray.Icon = recording || liveState == "recording" ? recordingIcon : idleIcon;
        startCommand.Enabled = CanStartFromTray && run == null && liveState == null && ready && !shortcutCapture;
        stopCommand.Enabled = (run != null && !stopping && !closing) ||
            liveState == "recording" || liveState == "paused";
        disableCommand.Enabled = settings.enabled;
        tray.Text = liveState == "recording" ? "آوانویس · میکروفون روشن است" :
            liveState == "paused" ? "آوانویس · ضبط متوقف شده است" :
            liveState == "finishing" ? "آوانویس · در حال ذخیرهٔ ضبط" :
            run == null && ShortcutUnavailable ? "آوانویس · میانبر در دسترس نیست" :
            run == null ? (settings.enabled ? "آوانویس · تایپ مستقیم فعال است" : "آوانویس · تایپ مستقیم خاموش است") :
            stopping || closing ? "آوانویس در حال پایان ضبط" :
            recording ? "آوانویس در حال ضبط" : "آوانویس در حال آماده‌سازی";
    }

    private void Status(string message)
    {
        send(new { action = "direct-status", message = message });
    }

    private void Feedback(string message, Color color, int duration = 0)
    {
        IntPtr screenWindow = target != IntPtr.Zero ? target : GetForegroundWindow();
        Screen screen = screenWindow == IntPtr.Zero ? Screen.FromPoint(Cursor.Position) : Screen.FromHandle(screenWindow);
        notice.ShowStatus(screen.WorkingArea, message, color, duration);
    }

    private void ShowSettings()
    {
        send(new { action = "direct-settings", settings.enabled, settings.tray, settings.hotkey, settings.model, keys = KeysFor(settings) });
        if (settings.enabled && settings.hotkey && !shortcut.Active && !shortcutCapture)
            Status("این ترکیب در ویندوز ثبت نشد. یک ترکیب دیگر انتخاب کنید.");
    }

    private void Save(Settings desired, bool disablingFromTray = false, bool startingFromTray = false)
    {
        if (run != null && !disablingFromTray)
        {
            ShowSettings();
            Status("برای تغییر این تنظیم، ابتدا ضبط را تمام کنید.");
            return;
        }
        if (desired == null || !GlobalShortcut.IsValid(KeysFor(desired)) || !ValidModel(desired.model) ||
            (desired.enabled && !desired.tray && !desired.hotkey))
        {
            ShowSettings();
            Status("یک روش شروع و حداکثر چهار کلید معتبر انتخاب کنید.");
            return;
        }
        if (!ApplyRegistration(desired) && !(startingFromTray && desired.tray))
        {
            ApplyRegistration(settings);
            ShowSettings();
            Status("ویندوز این میانبر را در اختیار آوانویس نگذاشت. ترکیب دیگری انتخاب کنید.");
            return;
        }
        string temporary = settingsPath + ".tmp";
        try
        {
            File.WriteAllText(temporary, json.Serialize(desired));
            if (File.Exists(settingsPath)) File.Replace(temporary, settingsPath, null);
            else File.Move(temporary, settingsPath);
            settings = desired;
            RefreshTray();
            ShowSettings();
            if (!ShortcutUnavailable) Status("تنظیمات ذخیره شد.");
        }
        catch (IOException) { ApplyRegistration(settings); ShowSettings(); Status("ذخیرهٔ تنظیمات انجام نشد."); }
        catch (UnauthorizedAccessException) { ApplyRegistration(settings); ShowSettings(); Status("ذخیرهٔ تنظیمات انجام نشد."); }
    }

    internal void OnMessage(string message)
    {
        if (message.Length > 100000 || !message.StartsWith("{", StringComparison.Ordinal)) return;
        try
        {
            var data = json.Deserialize<Dictionary<string, object>>(message);
            object action;
            if (data == null || !data.TryGetValue("action", out action)) return;
            if ((action as string) == "direct-ready") { ready = true; RefreshTray(); }
            else if ((action as string) == "desktop-live")
            {
                object state;
                if (!data.TryGetValue("state", out state)) return;
                string value = state as string;
                if (value != "recording" && value != "paused" && value != "finishing" && value != "idle") return;
                liveState = value == "idle" ? null : value;
                RefreshTray();
            }
            else if ((action as string) == "direct-settings") ShowSettings();
            else if ((action as string) == "direct-save") Save(json.Deserialize<Settings>(message));
            else if ((action as string) == "direct-capture")
            {
                object active;
                shortcutCapture = data.TryGetValue("active", out active) && active is bool && (bool)active;
                if (shortcutCapture) shortcut.Configure(null);
                else ApplyRegistration(settings);
                RefreshTray();
            }
            else if ((action as string) == "direct-check")
            {
                var choice = json.Deserialize<Settings>(message);
                object check;
                data.TryGetValue("check", out check);
                send(new { action = "direct-checked", check = check, result = shortcut.Check(choice.keys) });
            }
            else
            {
                object id;
                if (run == null || !data.TryGetValue("run", out id) || (id as string) != run) return;
                if ((action as string) == "direct-text" && !blocked)
                {
                    object value;
                    if (data.TryGetValue("text", out value) && value is string)
                    {
                        string text = (string)value;
                        if (text.Length > 8192 || pending.Count >= 12) BlockInsertion();
                        else pending.Enqueue(text);
                    }
                }
                else if ((action as string) == "direct-recording" && !stopping && !closing)
                {
                    recording = true;
                    RefreshTray();
                    Feedback("تایپ مستقیم در حال ضبط است", Color.MediumSeaGreen);
                    Status("ضبط فعال است. برای پایان، دوباره میانبر یا «توقف» را بزنید.");
                }
                else if ((action as string) == "direct-finishing" && !closing)
                {
                    ShowFinishing();
                }
                else if ((action as string) == "direct-complete")
                {
                    closing = true;
                    recording = false;
                    object failure;
                    failed = data.TryGetValue("failed", out failure) && failure is bool && (bool)failure;
                    RefreshTray();
                }
            }
        }
        catch (ArgumentException) { }
        catch (InvalidOperationException) { }
    }

    internal void Toggle(bool fromTray)
    {
        if (shortcutCapture || liveState != null || (fromTray ? !CanStartFromTray : !settings.enabled || !shortcut.Active)) return;
        if (fromTray && !settings.enabled && run == null)
        {
            Save(new Settings { enabled = true, tray = settings.tray, hotkey = settings.hotkey,
                keys = KeysFor(settings), model = settings.model }, startingFromTray: true);
            if (!settings.enabled) return;
        }
        if (run != null)
        {
            Stop();
            return;
        }
        if (!ready)
        {
            Feedback("آوانویس در حال آماده‌شدن است", Color.Goldenrod, 2200);
            return;
        }
        IntPtr foreground = GetForegroundWindow();
        if (fromTray && !IsDestination(foreground) && previous != IntPtr.Zero && IsDestination(previous))
        {
            SetForegroundWindow(previous);
            foreground = GetForegroundWindow();
        }
        if (!IsDestination(foreground))
        {
            MissingDestination();
            return;
        }
        target = foreground;
        string currentRun = run = Guid.NewGuid().ToString("N");
        RefreshTray();
        Feedback("در حال آماده‌سازی تایپ مستقیم…", Color.Goldenrod);
        System.Threading.ThreadPool.QueueUserWorkItem(delegate { StartInDestination(foreground, currentRun); });
    }

    private void StartInDestination(IntPtr foreground, string currentRun)
    {
        IntPtr focused;
        int[] element;
        bool editable = TryField(foreground, out focused, out element);
        string application = editable ? ApplicationName(foreground) : null;
        try
        {
            owner.BeginInvoke(new Action(delegate
            {
                if (run != currentRun || stopping) return;
                if (!editable || FocusedControl(foreground) != focused)
                {
                    Reset();
                    MissingDestination();
                    return;
                }
                control = focused;
                field = element;
                startSent = true;
                send(new { action = "direct-start", run = run, model = settings.model, application = application });
            }));
        }
        catch (InvalidOperationException) { }
    }

    private void MissingDestination()
    {
        Status("ابتدا نشانگر را در یک کادر متنی قابل ویرایش در برنامهٔ مقصد بگذارید.");
        Feedback("ابتدا در یک کادر متنی کلیک کنید", Color.IndianRed, 3000);
    }

    private void ShowFinishing()
    {
        stopping = true;
        recording = false;
        RefreshTray();
        Feedback("ضبط متوقف شد · در حال ذخیره…", Color.Goldenrod);
    }

    private void Stop()
    {
        if (run == null || stopping || closing) return;
        if (!startSent)
        {
            EndRun();
            return;
        }
        stopping = true;
        RefreshTray();
        Feedback("در حال توقف ضبط…", Color.Goldenrod);
        send(new { action = "direct-stop", run = run });
    }

    private void EndRun()
    {
        string message = !settings.enabled ? "تایپ مستقیم خاموش شد" :
            failed ? "ضبط تایپ مستقیم با خطا پایان یافت" : "ضبط تایپ مستقیم متوقف شد";
        if (failed) Status("ضبط ناموفق بود. مدل فارسی، مجوز میکروفون و وضعیت صف را بررسی کنید.");
        Feedback(message, !settings.enabled || failed ? Color.IndianRed : Color.LightSteelBlue, failed ? 3300 : 2100);
        Reset();
    }

    private static string ApplicationName(IntPtr window)
    {
        uint id;
        GetWindowThreadProcessId(window, out id);
        try
        {
            using (var process = Process.GetProcessById((int)id))
            {
                string label = process.ProcessName;
                try
                {
                    string product = process.MainModule.FileVersionInfo.ProductName;
                    if (!String.IsNullOrWhiteSpace(product)) label = product;
                }
                catch (System.ComponentModel.Win32Exception) { }
                catch (InvalidOperationException) { }
                string readable = new string(label.Where(c => !Char.IsControl(c) && Char.GetUnicodeCategory(c) !=
                    System.Globalization.UnicodeCategory.Format).Take(100).ToArray()).Trim();
                if (readable.Length > 0) return readable;
            }
        }
        catch (ArgumentException) { }
        catch (InvalidOperationException) { }
        return "برنامهٔ ویندوز";
    }

    private bool IsDestination(IntPtr window)
    {
        if (window == IntPtr.Zero || IsShell(window)) return false;
        uint process;
        GetWindowThreadProcessId(window, out process);
        uint own;
        GetWindowThreadProcessId(owner.Handle, out own);
        return process != 0 && own != process;
    }

    private static bool IsShell(IntPtr window)
    {
        var name = new System.Text.StringBuilder(100);
        GetClassName(window, name, name.Capacity);
        return name.ToString() == "Shell_TrayWnd" || name.ToString() == "Shell_SecondaryTrayWnd" ||
            name.ToString() == "NotifyIconOverflowWindow" || name.ToString() == "TopLevelWindowForOverflowXamlIsland" ||
            name.ToString() == "Progman" || name.ToString() == "WorkerW" || name.ToString() == "#32768";
    }

    private static IntPtr FocusedControl(IntPtr window)
    {
        var info = new GuiThreadInfo { size = Marshal.SizeOf(typeof(GuiThreadInfo)) };
        uint process;
        uint thread = GetWindowThreadProcessId(window, out process);
        return GetForegroundWindow() == window && thread != 0 && GetGUIThreadInfo(thread, ref info) ? info.focus : IntPtr.Zero;
    }

    private static bool TryField(IntPtr window, out IntPtr focus, out int[] runtimeId)
    {
        focus = FocusedControl(window);
        runtimeId = null;
        if (focus == IntPtr.Zero) return false;
        uint process;
        GetWindowThreadProcessId(window, out process);
        try
        {
            var element = AutomationElement.FocusedElement;
            if (element == null || element.Current.IsPassword || !element.Current.IsEnabled ||
                element.Current.ProcessId != (int)process) return false;
            object pattern;
            bool editable = false;
            if (element.TryGetCurrentPattern(ValuePattern.Pattern, out pattern))
                editable = !((ValuePattern)pattern).Current.IsReadOnly;
            else if (element.TryGetCurrentPattern(TextPattern.Pattern, out pattern))
            {
                object readOnly = ((TextPattern)pattern).DocumentRange.GetAttributeValue(TextPattern.IsReadOnlyAttribute);
                editable = readOnly is bool && !(bool)readOnly;
            }
            if (!editable) return false;
            runtimeId = element.GetRuntimeId();
            return runtimeId != null && FocusedControl(window) == focus;
        }
        catch (ElementNotAvailableException) { return false; }
        catch (InvalidOperationException) { return false; }
        catch (COMException) { return false; }
    }

    private void BlockInsertion()
    {
        blocked = true;
        pending.Clear();
        Status("درج متوقف شد. نتیجهٔ ضبط را در تاریخچهٔ آوانویس می‌توانید بردارید.");
        if (recording) Feedback("ضبط ادامه دارد · درج متن متوقف شد", Color.Goldenrod);
        else Feedback("درج متوقف شد · متن در تاریخچه", Color.Goldenrod, 3000);
    }

    private void Tick()
    {
        IntPtr foreground = GetForegroundWindow();
        if (!menu.Visible && IsDestination(foreground)) previous = foreground;
        if (run == null) return;
        if (pending.Count != 0 && !ModifierHeld())
        {
            IntPtr focused;
            int[] active;
            if (TryField(target, out focused, out active) && SameField(control, field, focused, active) &&
                GetForegroundWindow() == target && Insert(pending.Peek()))
                pending.Dequeue();
            else BlockInsertion();
        }
        if (closing && pending.Count == 0) EndRun();
    }

    private static bool ModifierHeld()
    {
        foreach (int key in new[] { 0x10, 0x11, 0x12, 0x5B, 0x5C })
            if (GetAsyncKeyState(key) < 0) return true;
        return false;
    }

    internal static bool SameField(IntPtr original, int[] expected, IntPtr focused, int[] current)
    {
        return original != IntPtr.Zero && focused == original && expected != null && expected.Length != 0 &&
            current != null && expected.SequenceEqual(current);
    }

    private static Input[] TextInputs(string text)
    {
        var input = new List<Input>();
        foreach (char character in text)
        {
            char value = Char.IsControl(character) ? ' ' : character;
            input.Add(new Input { type = 1, data = new InputData { keyboard = new Keyboard { scan = value, flags = 4 } } });
            input.Add(new Input { type = 1, data = new InputData { keyboard = new Keyboard { scan = value, flags = 6 } } });
        }
        return input.ToArray();
    }

    private static bool Insert(string text)
    {
        var input = TextInputs(text);
        return input.Length == 0 || SendInput((uint)input.Length, input, Marshal.SizeOf(typeof(Input))) == input.Length;
    }

    internal void Reset(bool pageChanging = false)
    {
        pending.Clear();
        run = null;
        if (shortcutCapture) ApplyRegistration(settings);
        recording = shortcutCapture = false;
        blocked = closing = stopping = failed = startSent = false;
        field = null;
        target = control = IntPtr.Zero;
        if (pageChanging)
        {
            liveState = null;
            ready = false;
            notice.Hide();
        }
        RefreshTray();
    }

    public void Dispose()
    {
        timer.Dispose();
        hoverTimer.Dispose();
        ReleaseMenuHook();
        shortcut.Dispose();
        tray.Visible = false;
        tray.Dispose();
        menu.Dispose();
        notice.Dispose();
        idleIcon.Dispose();
        recordingIcon.Dispose();
    }

    private sealed class RecordingNotice : Form
    {
        private readonly Timer lifetime = new Timer();
        private Color indicator;
        private const TextFormatFlags Format = TextFormatFlags.RightToLeft | TextFormatFlags.Right |
            TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix;

        internal RecordingNotice()
        {
            FormBorderStyle = FormBorderStyle.None;
            StartPosition = FormStartPosition.Manual;
            ShowInTaskbar = false;
            TopMost = true;
            Opacity = 0.99;
            DoubleBuffered = true;
            Font = SystemFonts.MessageBoxFont;
            lifetime.Tick += delegate { lifetime.Stop(); Hide(); };
        }

        protected override bool ShowWithoutActivation { get { return true; } }

        protected override CreateParams CreateParams
        {
            get
            {
                var style = base.CreateParams;
                const int noActivate = 0x08000000, toolWindow = 0x80, transparent = 0x20;
                style.ExStyle |= noActivate | toolWindow | transparent;
                return style;
            }
        }

        internal void ShowStatus(Rectangle workingArea, string message, Color color, int duration)
        {
            lifetime.Stop();
            Text = AccessibleName = message;
            indicator = color;
            var size = TextRenderer.MeasureText(message, Font);
            int margin = Math.Max(12, size.Height / 2);
            Size = new Size(size.Width + margin * 4, size.Height + margin * 2);
            Location = new Point(workingArea.Right - Width - margin, workingArea.Bottom - Height - margin);
            if (!Visible) Show();
            Invalidate();
            if (duration > 0) { lifetime.Interval = duration; lifetime.Start(); }
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            base.OnPaint(e);
            int dot = Math.Max(8, Font.Height / 2);
            int margin = (Height - Font.Height) / 2;
            using (var outline = new Pen(Color.FromArgb(76, 115, 124)))
            using (var brush = new SolidBrush(indicator))
            {
                e.Graphics.DrawRectangle(outline, 0, 0, Width - 1, Height - 1);
                e.Graphics.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                e.Graphics.FillEllipse(brush, Width - margin - dot, (Height - dot) / 2, dot, dot);
            }
            TextRenderer.DrawText(e.Graphics, Text, Font, new Rectangle(margin, 0, Width - margin * 3 - dot, Height), ForeColor, Format);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing) lifetime.Dispose();
            base.Dispose(disposing);
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct GuiThreadInfo
    {
        internal int size, flags;
        internal IntPtr active, focus, capture, menu, moveSize, caret;
        internal int left, top, right, bottom;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct Input { internal uint type; internal InputData data; }
    [StructLayout(LayoutKind.Explicit, Size = 32)]
    private struct InputData { [FieldOffset(0)] internal Keyboard keyboard; }
    [StructLayout(LayoutKind.Sequential)]
    private struct Keyboard { internal ushort key, scan; internal uint flags, time; internal IntPtr extra; }

    [DllImport("user32.dll")] private static extern bool DestroyIcon(IntPtr icon);
    [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] private static extern bool SetForegroundWindow(IntPtr hwnd);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint process);
    [DllImport("user32.dll")] private static extern bool GetGUIThreadInfo(uint thread, ref GuiThreadInfo info);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern int GetClassName(IntPtr hwnd, System.Text.StringBuilder name, int capacity);
    [DllImport("user32.dll")] private static extern short GetAsyncKeyState(int key);
    [DllImport("user32.dll")] private static extern uint SendInput(uint count, Input[] input, int size);
    private delegate IntPtr MouseHook(int code, IntPtr message, IntPtr data);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern IntPtr SetWindowsHookEx(int type, MouseHook hook, IntPtr module, uint thread);
    [DllImport("user32.dll")] private static extern bool UnhookWindowsHookEx(IntPtr hook);
    [DllImport("user32.dll")] private static extern IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr message, IntPtr data);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)] private static extern IntPtr GetModuleHandle(string name);
}
