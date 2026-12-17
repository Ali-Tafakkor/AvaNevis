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
    private readonly ToolStripMenuItem startCommand, stopCommand;
    private readonly ContextMenuStrip menu;
    private readonly Timer hoverTimer = new Timer { Interval = 600 };
    private readonly GlobalShortcut shortcut;
    private readonly Icon idleIcon, recordingIcon;
    private Point hoverPosition;
    private readonly JavaScriptSerializer json = new JavaScriptSerializer { MaxJsonLength = 100000 };
    private readonly Queue<string> pending = new Queue<string>();
    private Settings settings;
    private bool recording;
    private bool shortcutCapture;
    private bool blocked;
    private bool closing;
    private string run;
    private IntPtr previous;
    private IntPtr target;
    private IntPtr control;
    private AutomationElement field;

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
        startCommand = new ToolStripMenuItem("روشن");
        startCommand.Image = MenuMark("▶", Color.MediumSeaGreen);
        startCommand.Click += delegate
        {
            menu.Close();
            owner.BeginInvoke(new Action(delegate { if (run == null) Toggle(true); }));
        };
        stopCommand = new ToolStripMenuItem("خاموش");
        stopCommand.Image = MenuMark("■", Color.IndianRed);
        stopCommand.Click += delegate { if (run != null) Toggle(true); };
        var exitCommand = new ToolStripMenuItem("خروج");
        exitCommand.Image = MenuMark("×", Color.LightSlateGray);
        exitCommand.Click += delegate
        {
            if (owner.WindowState == FormWindowState.Minimized) owner.WindowState = FormWindowState.Normal;
            owner.Activate();
            send(new { action = "direct-exit" });
        };
        menu.Items.AddRange(new ToolStripItem[] { startCommand, stopCommand, new ToolStripSeparator(), exitCommand });
        tray = new NotifyIcon { Icon = idleIcon, Text = "تایپ مستقیم آوانویس", ContextMenuStrip = menu };
        tray.MouseUp += (sender, e) => { if (e.Button == MouseButtons.Left) ShowMenu(); };
        tray.MouseMove += delegate
        {
            if (menu.Visible) return;
            hoverPosition = Cursor.Position;
            hoverTimer.Stop();
            hoverTimer.Start();
        };
        hoverTimer.Tick += delegate
        {
            hoverTimer.Stop();
            if (Math.Abs(Cursor.Position.X - hoverPosition.X) <= 5 && Math.Abs(Cursor.Position.Y - hoverPosition.Y) <= 5)
                ShowMenu();
        };
        timer.Tick += delegate { Tick(); };
        timer.Start();
        ApplyRegistration(settings);
        RefreshTray();
    }

    private void ShowMenu()
    {
        if (tray.Visible && !menu.Visible) menu.Show(Cursor.Position);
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

    private void RefreshTray()
    {
        tray.Visible = settings.tray;
        tray.Icon = recording ? recordingIcon : idleIcon;
        startCommand.Enabled = run == null;
        stopCommand.Enabled = run != null && !closing;
        tray.Text = run == null ? "تایپ مستقیم آوانویس" : "آوانویس در حال ضبط یا آماده‌سازی";
    }

    private void Status(string message)
    {
        send(new { action = "direct-status", message = message });
    }

    private void ShowSettings()
    {
        send(new { action = "direct-settings", settings.enabled, settings.tray, settings.hotkey, settings.model, keys = KeysFor(settings) });
        if (settings.enabled && settings.hotkey && !shortcut.Active && !shortcutCapture)
            Status("این ترکیب در ویندوز ثبت نشد. یک ترکیب دیگر انتخاب کنید.");
    }

    private void Save(Settings desired)
    {
        if (run != null)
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
        if (!ApplyRegistration(desired))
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
            Status("تنظیمات ذخیره شد.");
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
            if ((action as string) == "direct-settings") ShowSettings();
            else if ((action as string) == "direct-save") Save(json.Deserialize<Settings>(message));
            else if ((action as string) == "direct-capture")
            {
                object active;
                shortcutCapture = data.TryGetValue("active", out active) && active is bool && (bool)active;
                if (shortcutCapture) shortcut.Configure(null);
                else ApplyRegistration(settings);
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
                else if ((action as string) == "direct-recording")
                {
                    recording = true;
                    RefreshTray();
                    Status("ضبط فعال است. برای پایان، دوباره میانبر یا گزینهٔ کنار ساعت را بزنید.");
                }
                else if ((action as string) == "direct-complete")
                {
                    closing = true;
                    recording = false;
                    RefreshTray();
                    if (data.ContainsKey("failed"))
                        Status("ضبط شروع نشد. آماده‌بودن مدل فارسی، مجوز میکروفون و وضعیت صف را بررسی کنید.");
                }
            }
        }
        catch (ArgumentException) { }
        catch (InvalidOperationException) { }
    }

    internal void Toggle(bool fromTray)
    {
        if (shortcutCapture || (fromTray ? !settings.tray : !settings.enabled || !shortcut.Active)) return;
        if (fromTray && !settings.enabled && run == null)
        {
            Save(new Settings { enabled = true, tray = settings.tray, hotkey = settings.hotkey,
                keys = KeysFor(settings), model = settings.model });
            if (!settings.enabled) return;
        }
        if (run != null)
        {
            if (!closing) send(new { action = "direct-stop", run = run });
            return;
        }
        IntPtr foreground = GetForegroundWindow();
        if (fromTray && !IsDestination(foreground) && previous != IntPtr.Zero && IsDestination(previous))
        {
            SetForegroundWindow(previous);
            foreground = GetForegroundWindow();
        }
        if (!IsDestination(foreground) || !TryField(foreground, out control, out field))
        {
            Status("ابتدا نشانگر را در یک کادر متنی قابل ویرایش در برنامهٔ مقصد بگذارید.");
            if (tray.Visible) tray.ShowBalloonTip(2500, "تایپ مستقیم", "ابتدا در کادر متنی برنامهٔ مقصد کلیک کنید.", ToolTipIcon.Info);
            return;
        }
        target = foreground;
        blocked = closing = false;
        run = Guid.NewGuid().ToString("N");
        RefreshTray();
        send(new { action = "direct-start", run = run, model = settings.model, application = ApplicationName(target) });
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
            name.ToString() == "Progman" || name.ToString() == "WorkerW" || name.ToString() == "#32768";
    }

    private static bool TryField(IntPtr window, out IntPtr focus, out AutomationElement element)
    {
        focus = IntPtr.Zero;
        element = null;
        var info = new GuiThreadInfo { size = Marshal.SizeOf(typeof(GuiThreadInfo)) };
        uint process;
        uint thread = GetWindowThreadProcessId(window, out process);
        if (GetForegroundWindow() != window || !GetGUIThreadInfo(thread, ref info) || info.focus == IntPtr.Zero) return false;
        try
        {
            element = AutomationElement.FocusedElement;
            if (element == null || element.Current.IsPassword || !element.Current.IsEnabled ||
                element.Current.ProcessId != (int)process) return false;
            object pattern;
            bool editable = element.TryGetCurrentPattern(ValuePattern.Pattern, out pattern) &&
                !((ValuePattern)pattern).Current.IsReadOnly;
            if (!editable && element.TryGetCurrentPattern(TextPattern.Pattern, out pattern))
            {
                object readOnly = ((TextPattern)pattern).DocumentRange.GetAttributeValue(TextPattern.IsReadOnlyAttribute);
                editable = readOnly is bool && !(bool)readOnly;
            }
            if (!editable || GetForegroundWindow() != window) return false;
            focus = info.focus;
            return true;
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
        if (tray.Visible) tray.ShowBalloonTip(2500, "تایپ مستقیم", "درج متوقف شد. متن از تاریخچه در دسترس است.", ToolTipIcon.Info);
    }

    private void Tick()
    {
        IntPtr foreground = GetForegroundWindow();
        if (IsDestination(foreground)) previous = foreground;
        if (run == null) return;
        if (pending.Count != 0 && !ModifierHeld())
        {
            IntPtr focused;
            AutomationElement active;
            if (TryField(target, out focused, out active) && focused == control && field.Equals(active) &&
                GetForegroundWindow() == target && Insert(pending.Peek()))
                pending.Dequeue();
            else BlockInsertion();
        }
        if (closing && pending.Count == 0) Reset();
    }

    private static bool ModifierHeld()
    {
        foreach (int key in new[] { 0x10, 0x11, 0x12, 0x5B, 0x5C })
            if (GetAsyncKeyState(key) < 0) return true;
        return false;
    }

    private static bool Insert(string text)
    {
        var input = new List<Input>();
        foreach (char character in text)
        {
            char value = Char.IsControl(character) ? ' ' : character;
            input.Add(new Input { type = 1, data = new InputData { keyboard = new Keyboard { scan = value, flags = 4 } } });
            input.Add(new Input { type = 1, data = new InputData { keyboard = new Keyboard { scan = value, flags = 6 } } });
        }
        return input.Count == 0 || SendInput((uint)input.Count, input.ToArray(), Marshal.SizeOf(typeof(Input))) == input.Count;
    }

    internal void Reset()
    {
        pending.Clear();
        run = null;
        if (shortcutCapture) ApplyRegistration(settings);
        recording = shortcutCapture = false;
        field = null;
        RefreshTray();
    }

    public void Dispose()
    {
        timer.Dispose();
        hoverTimer.Dispose();
        shortcut.Dispose();
        tray.Visible = false;
        tray.Dispose();
        menu.Dispose();
        idleIcon.Dispose();
        recordingIcon.Dispose();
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
}
