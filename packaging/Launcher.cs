using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Reflection;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

[assembly: System.Runtime.Versioning.TargetFramework(".NETFramework,Version=v4.7.2")]

internal static class Launcher
{
#if AVANEVIS_PILOT
    private const string ProfileName = "WhisperLocalPilot";
#else
    private const string ProfileName = "WhisperLocal";
#endif
    [STAThread]
    private static int Main(string[] args)
    {
        string root = Environment.GetEnvironmentVariable("WHISPER_PRODUCT_HOME");
        if (String.IsNullOrWhiteSpace(root))
            root = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), ProfileName);
        bool noBrowser = Array.IndexOf(args, "--no-browser") >= 0;
        AppDomain.CurrentDomain.UnhandledException += delegate { NoteFault(root, "desktop_error"); };
        Application.ThreadException += delegate { NoteFault(root, "desktop_error"); };

        try
        {
            Directory.CreateDirectory(root);
            if (UpdateInProgress(root))
            {
                if (!noBrowser)
                    MessageBox.Show("نصب نسخهٔ تازه در جریان است. آوانویس پس از پایان نصب باز می‌شود.", "AvaNevis");
                return 0;
            }
            string key = "Local\\WhisperLocalLauncher-" + WindowsIdentity.GetCurrent().User.Value;
            string address;
            EventWaitHandle focus = null;
            using (var mutex = new Mutex(false, key))
            {
                try
                {
                    if (!mutex.WaitOne(TimeSpan.FromSeconds(40)))
                        throw new InvalidOperationException("راه‌اندازی قبلی هنوز پایان نیافته است.");
                }
                catch (AbandonedMutexException) { }

                try
                {
                    if (!noBrowser)
                    {
                        string profile = Path.GetFullPath(root).TrimEnd(Path.DirectorySeparatorChar).ToUpperInvariant();
                        bool firstWindow;
                        focus = new EventWaitHandle(false, EventResetMode.AutoReset,
                            key + "-window-" + Hash(profile), out firstWindow);
                        if (!firstWindow)
                        {
                            using (focus) focus.Set();
                            return 0;
                        }
                    }
                    try { address = StartOrReuse(root); }
                    catch { if (focus != null) focus.Dispose(); throw; }
                }
                finally { mutex.ReleaseMutex(); }
            }
            if (!noBrowser)
            {
                using (focus) RunDesktopWindow(address, root, focus);
            }
            return 0;
        }
        catch (Exception error)
        {
            NoteFault(root, "desktop_error");
            LogFailure(root, error);
            if (!noBrowser)
                MessageBox.Show("برنامه باز نشد. یک‌بار دیگر تلاش کنید. اگر مشکل ادامه داشت، پوشهٔ زیر را برای یافتن گزارش اجرا باز کنید:\n\n" + root,
                    "AvaNevis", MessageBoxButtons.OK, MessageBoxIcon.Error,
                    MessageBoxDefaultButton.Button1, MessageBoxOptions.RtlReading | MessageBoxOptions.RightAlign);
            return 1;
        }
    }

    internal static void LogFailure(string root, Exception error)
    {
        // A navigation error can contain a session URL or a path into the user's profile.
        try
        {
            File.AppendAllText(Path.Combine(root, "launcher.log"), String.Format(
                "{0:o} {1} 0x{2:X8}{3}", DateTime.UtcNow, error.GetType().Name, error.HResult, Environment.NewLine));
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    private static bool UpdateInProgress(string root)
    {
        try
        {
            string folder = Path.Combine(root, "updates");
            int pid;
            if (!Int32.TryParse(File.ReadAllText(Path.Combine(folder, "apply.pid")), out pid) || pid <= 0) return false;
            using (var process = Process.GetProcessById(pid))
                return !process.HasExited && String.Equals(process.MainModule.FileName,
                    Path.Combine(folder, "AvaNevis-Update.exe"), StringComparison.OrdinalIgnoreCase);
        }
        catch (IOException) { return false; }
        catch (ArgumentException) { return false; }
        catch (InvalidOperationException) { return false; }
        catch (System.ComponentModel.Win32Exception) { return false; }
    }

    internal static void NoteFault(string root, string code)
    {
        try
        {
            string directory = Path.Combine(root, "diagnostics");
            Directory.CreateDirectory(directory);
            File.WriteAllText(Path.Combine(directory, "native-" + Guid.NewGuid().ToString("N") + ".txt"), code);
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    private static void RunDesktopWindow(string address, string root, EventWaitHandle focus)
    {
        string marker = Path.Combine(root, "desktop-pid");
        try { File.WriteAllText(marker, Process.GetCurrentProcess().Id.ToString(System.Globalization.CultureInfo.InvariantCulture)); }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        try { Application.Run(new DesktopWindow(new Uri(address), root, focus)); }
        finally
        {
            try { File.Delete(marker); }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }
    }

    private static string Hash(string value)
    {
        using (var sha = SHA256.Create())
            return BitConverter.ToString(sha.ComputeHash(System.Text.Encoding.UTF8.GetBytes(value))).Replace("-", "");
    }

    private static string StartOrReuse(string root)
    {
        string endpoint = Path.Combine(root, "endpoint");
        string existing = ReadyUrl(endpoint);
        if (existing != null) return existing;
        File.Delete(endpoint);

        string app = AppDomain.CurrentDomain.BaseDirectory;
        var settings = new ProcessStartInfo(Path.Combine(app, "runtime", "pythonw.exe"), "-B -m product_start");
        settings.WorkingDirectory = app;
        settings.UseShellExecute = false;
        settings.CreateNoWindow = true;
        settings.EnvironmentVariables["WHISPER_PRODUCT_HOME"] = root;
#if AVANEVIS_PILOT
        settings.EnvironmentVariables["AVANEVIS_PILOT"] = "1";
#endif
        settings.EnvironmentVariables["WHISPER_PRODUCT_VERSION"] = Assembly.GetExecutingAssembly().GetName().Version.ToString(3);
        settings.EnvironmentVariables["HF_HUB_DISABLE_TELEMETRY"] = "1";
        settings.EnvironmentVariables["WHISPER_LAUNCH_TOKEN"] = Token();
        if (settings.EnvironmentVariables["WHISPER_OFFLINE_FOLDER"] == null)
        {
            var folder = Registry.GetValue(@"HKEY_CURRENT_USER\Software\WhisperLocal", "OfflineFolder", "") as string;
            if (!String.IsNullOrEmpty(folder)) settings.EnvironmentVariables["WHISPER_OFFLINE_FOLDER"] = folder;
        }
        using (var child = Process.Start(settings))
        {
            for (var timeout = Stopwatch.StartNew(); timeout.Elapsed < TimeSpan.FromSeconds(32);)
            {
                if (child.HasExited)
                    throw new InvalidOperationException("The local engine stopped with exit code " + child.ExitCode);
                string address = ReadyUrl(endpoint);
                if (address != null) return address;
                Thread.Sleep(200);
            }
            child.Kill();
        }
        throw new TimeoutException("The local engine did not respond.");
    }

    private static string ReadyUrl(string endpoint)
    {
        try
        {
            string[] lines = File.ReadAllLines(endpoint);
            Uri address;
            if (lines.Length != 2 || !Uri.TryCreate(lines[0], UriKind.Absolute, out address) ||
                address.Scheme != "http" || address.Host != "127.0.0.1" || address.AbsolutePath != "/" ||
                address.UserInfo.Length != 0 || address.Query.Length != 0 || address.Fragment.Length != 0 ||
                !System.Text.RegularExpressions.Regex.IsMatch(lines[1], "^[a-f0-9]{64}$"))
                return null;
            var request = (HttpWebRequest)WebRequest.Create(new Uri(address, "/api/health"));
            request.Proxy = null;
            request.AllowAutoRedirect = false;
            request.Timeout = 750;
            request.Headers.Add("X-Whisper-Launch", lines[1]);
            using (var response = (HttpWebResponse)request.GetResponse())
            {
                if (response.StatusCode == HttpStatusCode.OK)
                    return new Uri(address, "/open?key=" + Uri.EscapeDataString(lines[1])).AbsoluteUri;
            }
        }
        catch (IOException) { }
        catch (WebException) { }
        return null;
    }

    private static string Token()
    {
        byte[] bytes = new byte[32];
        using (var random = RandomNumberGenerator.Create()) random.GetBytes(bytes);
        return BitConverter.ToString(bytes).Replace("-", "").ToLowerInvariant();
    }
}
