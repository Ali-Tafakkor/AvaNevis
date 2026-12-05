using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

internal sealed class DesktopWindow : Form
{
    private readonly Uri address;
    private readonly string profile;
    private readonly WebView2 view;
    private readonly System.Windows.Forms.Timer focusTimer;
    private bool microphoneAllowed;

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
        BackColor = Color.FromArgb(8, 26, 35);

        view = new WebView2 { Dock = DockStyle.Fill, DefaultBackgroundColor = BackColor };
        Controls.Add(view);
        focusTimer = new System.Windows.Forms.Timer { Interval = 180 };
        focusTimer.Tick += delegate
        {
            if (!focus.WaitOne(0)) return;
            if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Maximized;
            Activate();
        };
        focusTimer.Start();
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
            view.CoreWebView2.WebMessageReceived += OnWebMessage;
            view.CoreWebView2.PermissionRequested += OnPermissionRequest;
            view.CoreWebView2.ProcessFailed += OnProcessFailed;
            view.CoreWebView2.NavigationStarting += OnNavigation;
            view.CoreWebView2.NewWindowRequested += (sender, request) =>
            {
                request.Handled = true;
                OpenExternal(request.Uri);
            };
            view.Source = address;
        }
        catch (Exception error)
        {
            if (IsDisposed) return;
            Launcher.NoteFault(profile, "webview_error");
            try { File.AppendAllText(Path.Combine(profile, "launcher.log"), error.ToString() + Environment.NewLine); }
            catch (IOException) { }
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
            Close();
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) focusTimer.Dispose();
        base.Dispose(disposing);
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

        if (failure.ProcessFailedKind != CoreWebView2ProcessFailedKind.GpuProcessExited &&
            failure.ProcessFailedKind != CoreWebView2ProcessFailedKind.UtilityProcessExited)
            Launcher.NoteFault(profile, "webview_error");
    }

    private bool IsAppOrigin(string uri)
    {
        Uri target;
        return Uri.TryCreate(uri, UriKind.Absolute, out target) && target.Scheme == address.Scheme
            && target.Host == address.Host && target.Port == address.Port;
    }

    private void OnWebMessage(object sender, CoreWebView2WebMessageReceivedEventArgs message)
    {
        if (IsAppOrigin(message.Source) && message.WebMessageAsJson == "\"close-avanevis\"")
            BeginInvoke((Action)Close);
    }

    private void OnPermissionRequest(object sender, CoreWebView2PermissionRequestedEventArgs request)
    {
        if (request.PermissionKind != CoreWebView2PermissionKind.Microphone) return;
        request.SavesInProfile = false;
        request.State = CoreWebView2PermissionState.Deny;
        if (!IsAppOrigin(request.Uri)) return;
        if (!microphoneAllowed)
        {
            microphoneAllowed = MessageBox.Show(this,
                "به آوانویس اجازه می‌دهید برای تبدیل در لحظه از میکروفون استفاده کند؟ پردازش صدا روی این رایانه انجام می‌شود.",
                Text, MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2,
                MessageBoxOptions.RtlReading | MessageBoxOptions.RightAlign) == DialogResult.Yes;
        }
        if (microphoneAllowed) request.State = CoreWebView2PermissionState.Allow;
    }

    private void OnNavigation(object sender, CoreWebView2NavigationStartingEventArgs navigation)
    {
        if (IsAppOrigin(navigation.Uri)) return;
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
