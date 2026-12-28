using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

internal sealed class DesktopWindow : Form
{
    private const string CopyTranscriptPrefix = "copy-transcript:";
    private readonly Uri address;
    private readonly string profile;
    private readonly WebView2 view;
    private bool darkTheme;
    private readonly System.Windows.Forms.Timer focusTimer;
    private bool microphoneAllowed;
    private DirectTyping directTyping;
    private bool terminating;
    private bool exitWhenReady, pageReady;
    private bool unavailable;
    private FormWindowState lastState = FormWindowState.Maximized;

    public DesktopWindow(Uri address, string profile, EventWaitHandle focus)
    {
        this.address = address;
        this.profile = profile;
        Text = "AvaNevis " + Assembly.GetExecutingAssembly().GetName().Version.ToString(3);
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        StartPosition = FormStartPosition.CenterScreen;
        AutoScaleDimensions = new SizeF(96F, 96F);
        AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(1100, 760);
        MinimumSize = new Size(370, 440);
        WindowState = FormWindowState.Maximized;
        darkTheme = InitialDarkTheme(profile);
        BackColor = CanvasColor(darkTheme);

        view = new WebView2 { Dock = DockStyle.Fill, DefaultBackgroundColor = BackColor };
        Controls.Add(view);
        focusTimer = new System.Windows.Forms.Timer { Interval = 180 };
        focusTimer.Tick += delegate
        {
            if (focus.WaitOne(0)) RestoreWindow();
        };
        focusTimer.Start();
    }

    // Match the first frame to the saved profile before WebView2 loads.
    // After that, the page resolves automatic mode and monitors OS changes.
    private static bool InitialDarkTheme(string profile)
    {
        try
        {
            var file = new FileInfo(Path.Combine(profile, "appearance.json"));
            if (file.Exists && file.Length <= 4096)
            {
                var preferences = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(
                    File.ReadAllText(file.FullName));
                object theme;
                if (preferences != null && preferences.TryGetValue("theme", out theme))
                {
                    if (Object.Equals(theme, "dark")) return true;
                    if (Object.Equals(theme, "light")) return false;
                }
            }
        }
        catch (Exception) { /* An unreadable preference must not block startup. */ }
        try
        {
            return Object.Equals(Microsoft.Win32.Registry.GetValue(
                @"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
                "AppsUseLightTheme", 1), 0);
        }
        catch (Exception) { return false; }
    }

    private static Color CanvasColor(bool dark)
    {
        if (SystemInformation.HighContrast) return SystemColors.Window;
        return dark ? Color.FromArgb(11, 28, 35) : Color.FromArgb(243, 246, 246);
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    private void ApplyCaptionTheme()
    {
        // Unsupported DWM attributes return an HRESULT and leave the OS frame intact.
        const int ImmersiveDarkMode = 20, CaptionColor = 35, CaptionTextColor = 36;
        bool contrast = SystemInformation.HighContrast;
        int immersive = darkTheme && !contrast ? 1 : 0;
        var ink = Color.FromArgb(17, 42, 50);
        int caption = contrast ? -1 : ColorTranslator.ToWin32(darkTheme ? ink : Color.White);
        int text = contrast ? -1 : ColorTranslator.ToWin32(darkTheme ? Color.White : ink);
        DwmSetWindowAttribute(Handle, ImmersiveDarkMode, ref immersive, sizeof(int));
        DwmSetWindowAttribute(Handle, CaptionColor, ref caption, sizeof(int));
        DwmSetWindowAttribute(Handle, CaptionTextColor, ref text, sizeof(int));
    }

    protected override void OnHandleCreated(EventArgs args)
    {
        base.OnHandleCreated(args);
        ApplyCaptionTheme();
    }

    private void ApplyTheme(bool dark)
    {
        darkTheme = dark;
        BackColor = CanvasColor(dark);
        if (view != null) view.DefaultBackgroundColor = BackColor;
        if (IsHandleCreated) ApplyCaptionTheme();
        if (directTyping != null) directTyping.SetTheme(dark);
    }

    protected override void OnSystemColorsChanged(EventArgs args)
    {
        base.OnSystemColorsChanged(args);
        ApplyTheme(darkTheme);
    }

    protected override void OnResize(EventArgs args)
    {
        base.OnResize(args);
        if (WindowState != FormWindowState.Minimized) lastState = WindowState;
    }

    private void RestoreWindow()
    {
        if (terminating || IsDisposed) return;
        if (!Visible) Show();
        if (WindowState == FormWindowState.Minimized) WindowState = lastState;
        Activate();
        if (directTyping != null) directTyping.SetBackground(false);
    }

    private void BackgroundWindow()
    {
        if (terminating || IsDisposed) return;
        if (directTyping == null) return;
        // Keep the native HWND, hotkey and current WebView document alive.
        // Always expose a way back, including when the typing icon is disabled.
        directTyping.SetBackground(true);
        Hide();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (!terminating && e.CloseReason == CloseReason.UserClosing)
        {
            // A failed WebView has no live page that can acknowledge a dialog.
            // Allow the damaged window to be closed so the launcher can reopen it.
            if (unavailable) { base.OnFormClosing(e); return; }
            e.Cancel = true;
            RequestExit();
        }
        base.OnFormClosing(e);
    }

    private void FinishWindow()
    {
        terminating = true;
        Close();
    }

    private void RequestExit()
    {
        RestoreWindow();
        if (!pageReady) { exitWhenReady = true; return; }
        if (view.CoreWebView2 == null || !IsAppOrigin(view.CoreWebView2.Source)) return;
        view.CoreWebView2.PostWebMessageAsJson("{\"action\":\"desktop-exit\"}");
    }

    protected override async void OnShown(EventArgs args)
    {
        base.OnShown(args);
        try
        {
            var browser = await CoreWebView2Environment.CreateAsync(null, Path.Combine(profile, "webview"));
            if (IsDisposed) return;
            await view.EnsureCoreWebView2Async(browser);
            if (IsDisposed) return;
            view.ZoomFactor = 1.0;
            // This app only uses origin-checked web messages, never scriptable native objects.
            view.CoreWebView2.Settings.AreHostObjectsAllowed = false;
            view.CoreWebView2.Settings.IsPasswordAutosaveEnabled = false;
            view.CoreWebView2.Settings.IsGeneralAutofillEnabled = false;
            view.CoreWebView2.WebMessageReceived += OnWebMessage;
            view.CoreWebView2.PermissionRequested += OnPermissionRequest;
            view.CoreWebView2.ProcessFailed += OnProcessFailed;
            view.CoreWebView2.DownloadStarting += OnReportDownload;
            view.CoreWebView2.NavigationStarting += OnNavigation;
            view.CoreWebView2.NavigationCompleted += (sender, result) =>
            {
                if (!result.IsSuccess && !pageReady &&
                    result.WebErrorStatus != CoreWebView2WebErrorStatus.OperationCanceled)
                {
                    unavailable = true;
                    RestoreWindow();
                }
            };
            view.CoreWebView2.NewWindowRequested += (sender, request) =>
            {
                request.Handled = true;
                OpenExternal(request.Uri);
            };
            var json = new JavaScriptSerializer { MaxJsonLength = 100000 };
            directTyping = new DirectTyping(this, profile, message =>
            {
                if (view.CoreWebView2 != null && IsAppOrigin(view.CoreWebView2.Source))
                    view.CoreWebView2.PostWebMessageAsJson(json.Serialize(message));
            });
            directTyping.RestoreRequested += RestoreWindow;
            directTyping.ExitRequested += RequestExit;
            directTyping.SetTheme(darkTheme);
            view.Source = address;
        }
        catch (Exception error)
        {
            if (IsDisposed) return;
            Launcher.NoteFault(profile, "webview_error");
            Launcher.LogFailure(profile, error);
            if (error is WebView2RuntimeNotFoundException)
            {
                var selection = MessageBox.Show(this,
                    "برای باز کردن آوانویس، Microsoft Edge WebView2 Runtime را نصب کنید. صفحهٔ دریافت باز شود؟",
                    Text, MessageBoxButtons.YesNo, MessageBoxIcon.Information, MessageBoxDefaultButton.Button1,
                    MessageBoxOptions.RtlReading | MessageBoxOptions.RightAlign);
                if (selection == DialogResult.Yes)
                    OpenExternal("https://developer.microsoft.com/microsoft-edge/webview2/#download");
            }
            else
            {
                MessageBox.Show(this, "پنجرهٔ آوانویس باز نشد. جزئیات در گزارش راه‌انداز ثبت شد.", Text,
                    MessageBoxButtons.OK, MessageBoxIcon.Error, MessageBoxDefaultButton.Button1,
                    MessageBoxOptions.RtlReading | MessageBoxOptions.RightAlign);
            }
            FinishWindow();
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            if (directTyping != null) { directTyping.Dispose(); directTyping = null; }
            focusTimer.Dispose();
        }
        base.Dispose(disposing);
    }

    protected override void WndProc(ref Message message)
    {
        if (message.Msg == DirectTyping.HotkeyMessage && message.WParam.ToInt32() == DirectTyping.HotkeyId)
        {
            if (directTyping != null) directTyping.Toggle(false);
            return;
        }
        base.WndProc(ref message);
    }

    private void OnReportDownload(object sender, CoreWebView2DownloadStartingEventArgs download)
    {
        var operation = download.DownloadOperation;
        Uri uri;
        if (!IsAppOrigin(operation.Uri) || !Uri.TryCreate(operation.Uri, UriKind.Absolute, out uri)) return;
        var path = Regex.Match(uri.AbsolutePath, @"^/api/reports/([0-9a-f]{32})/download$");
        var query = Regex.Match(uri.Query, @"^\?revision=([1-9][0-9]*)$");
        long revision;
        if (!path.Success || !query.Success || !Int64.TryParse(query.Groups[1].Value, out revision)) return;

        EventHandler<object> finished = null;
        finished = delegate
        {
            if (operation.State == CoreWebView2DownloadState.InProgress) return;
            operation.StateChanged -= finished;
            if (operation.State != CoreWebView2DownloadState.Completed || IsDisposed ||
                view.CoreWebView2 == null || !IsAppOrigin(view.CoreWebView2.Source)) return;
            view.CoreWebView2.PostWebMessageAsJson(new JavaScriptSerializer().Serialize(new
            {
                action = "report-download-completed", id = path.Groups[1].Value, revision = revision
            }));
        };
        operation.StateChanged += finished;
    }

    private void OnProcessFailed(object sender, CoreWebView2ProcessFailedEventArgs failure)
    {
        try
        {
            File.AppendAllText(Path.Combine(profile, "launcher.log"), String.Format(
                "{0:O} WebView2 {1} {2} 0x{3:X8}{4}", DateTime.UtcNow,
                failure.ProcessFailedKind, failure.Reason, failure.ExitCode, Environment.NewLine));
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }

        Launcher.NoteFault(profile, "webview_error");
        if (failure.ProcessFailedKind == CoreWebView2ProcessFailedKind.RenderProcessExited ||
            failure.ProcessFailedKind == CoreWebView2ProcessFailedKind.BrowserProcessExited)
        {
            unavailable = true;
            pageReady = false;
            if (directTyping != null) directTyping.Reset(pageChanging: true);
            RestoreWindow();
        }
    }

    private bool IsAppOrigin(string uri)
    {
        Uri target;
        return Uri.TryCreate(uri, UriKind.Absolute, out target) && target.Scheme == address.Scheme
            && target.Host == address.Host && target.Port == address.Port;
    }

    private void OnWebMessage(object sender, CoreWebView2WebMessageReceivedEventArgs message)
    {
        if (!IsAppOrigin(message.Source)) return;
        string json = message.WebMessageAsJson;
        if (json == "\"close-avanevis\"")
            BeginInvoke((Action)FinishWindow);
        else if (json == "\"background-avanevis\"")
            BeginInvoke((Action)BackgroundWindow);
        else if (json == "\"theme-dark\"" || json == "\"theme-light\"")
            ApplyTheme(json == "\"theme-dark\"");
        else if (json == "\"desktop-ready\"")
        {
            unavailable = false;
            pageReady = true;
            if (exitWhenReady) { exitWhenReady = false; RequestExit(); }
        }
        else if (json.StartsWith("\"" + CopyTranscriptPrefix, StringComparison.Ordinal))
            CopyTranscript(message.TryGetWebMessageAsString());
        else if (directTyping != null)
            directTyping.OnMessage(json);
    }

    private void CopyTranscript(string command)
    {
        int separator = command.IndexOf(':', CopyTranscriptPrefix.Length);
        Guid id;
        if (separator < 0 || !Guid.TryParseExact(
            command.Substring(CopyTranscriptPrefix.Length, separator - CopyTranscriptPrefix.Length), "D", out id))
            return;

        bool copied = false;
        string text = command.Substring(separator + 1);
        if (text.Length > 0)
        {
            try
            {
                Clipboard.SetText(text, TextDataFormat.UnicodeText);
                copied = true;
            }
            catch (ExternalException) { }
        }
        view.CoreWebView2.PostWebMessageAsJson(new JavaScriptSerializer().Serialize(new
        {
            action = "transcript-copied", id = id.ToString("D"), ok = copied
        }));
    }

    private void OnPermissionRequest(object sender, CoreWebView2PermissionRequestedEventArgs request)
    {
        if (request.PermissionKind != CoreWebView2PermissionKind.Microphone) return;
        request.SavesInProfile = false;
        request.State = CoreWebView2PermissionState.Deny;
        if (!IsAppOrigin(request.Uri)) return;
        // Only a prior explicit successful permission review in this local
        // product profile may suppress the repeated WebView2 prompt.
        try
        {
            var path = Path.Combine(profile, "permissions.json");
            if (File.Exists(path))
            {
                var saved = new JavaScriptSerializer().Deserialize<System.Collections.Generic.Dictionary<string, object>>(File.ReadAllText(path));
                object reviewed;
                if (saved != null && saved.TryGetValue("microphone", out reviewed))
                {
                    if (Object.Equals(reviewed, "granted")) microphoneAllowed = true;
                    else if (Object.Equals(reviewed, "denied")) microphoneAllowed = false;
                }
            }
        }
        catch (Exception) { microphoneAllowed = false; }
        if (!microphoneAllowed)
        {
            if (!Visible) RestoreWindow();
            microphoneAllowed = MessageBox.Show(this,
                "به آوانویس اجازه می‌دهید برای تبدیل در لحظه از میکروفون استفاده کند؟ پردازش صدا روی این رایانه انجام می‌شود.",
                Text, MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2,
                MessageBoxOptions.RtlReading | MessageBoxOptions.RightAlign) == DialogResult.Yes;
        }
        if (microphoneAllowed) request.State = CoreWebView2PermissionState.Allow;
    }

    private void OnNavigation(object sender, CoreWebView2NavigationStartingEventArgs navigation)
    {
        if (IsAppOrigin(navigation.Uri))
        {
            pageReady = false;
            if (directTyping != null) directTyping.Reset(pageChanging: true);
            return;
        }
        navigation.Cancel = true;
        OpenExternal(navigation.Uri);
    }

    private static void OpenExternal(string uri)
    {
        Uri target;
        if (Uri.TryCreate(uri, UriKind.Absolute, out target) && (target.Scheme == "https" || target.Scheme == "http"))
            using (Process.Start(new ProcessStartInfo(target.AbsoluteUri) { UseShellExecute = true })) { }
    }
}
