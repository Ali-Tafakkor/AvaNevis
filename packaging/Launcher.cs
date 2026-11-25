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

internal static class Launcher
{
    [STAThread]
    private static int Main(string[] args)
    {
        string root = Environment.GetEnvironmentVariable("WHISPER_PRODUCT_HOME");
        if (String.IsNullOrWhiteSpace(root))
            root = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "WhisperLocal");
        bool noBrowser = Array.IndexOf(args, "--no-browser") >= 0;

        try
        {
            Directory.CreateDirectory(root);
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
            try { File.AppendAllText(Path.Combine(root, "launcher.log"), error.ToString() + Environment.NewLine); }
            catch (IOException) { }
            if (!noBrowser)
                MessageBox.Show("برنامه باز نشد. یک‌بار دیگر تلاش کنید. اگر مشکل ادامه داشت، پوشهٔ زیر را برای یافتن گزارش اجرا باز کنید:\n\n" + root,
                    "AvaNevis", MessageBoxButtons.OK, MessageBoxIcon.Error,
                    MessageBoxDefaultButton.Button1, MessageBoxOptions.RtlReading | MessageBoxOptions.RightAlign);
            return 1;
        }
    }

    private static void RunDesktopWindow(string address, string root, EventWaitHandle focus)
    {
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new DesktopWindow(new Uri(address), root, focus));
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
                lines[1].Length != 64)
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
