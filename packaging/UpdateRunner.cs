using System;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Security.Cryptography;
using System.Text.RegularExpressions;
using System.Windows.Forms;

internal static class UpdateRunner
{
    private static void WaitForExit(int pid, string expected, bool desktop)
    {
        Process process;
        try { process = Process.GetProcessById(pid); }
        catch (ArgumentException) { return; }
        using (process)
        {
            try
            {
                if (process.HasExited || !String.Equals(process.MainModule.FileName, expected, StringComparison.OrdinalIgnoreCase)) return;
            }
            catch (InvalidOperationException) { return; }
            if (process.WaitForExit(2500)) return;
            if (desktop) process.CloseMainWindow();
            if (!process.WaitForExit(30000)) throw new TimeoutException("AvaNevis did not close.");
        }
    }

    [STAThread]
    private static int Main(string[] args)
    {
        if (args.Length != 6 || !Regex.IsMatch(args[2], @"^\d{1,6}\.\d{1,6}\.\d{1,6}$")
            || !Regex.IsMatch(args[3], @"^[a-f0-9]{64}$")) return 1;
        int engine, desktop;
        if (!Int32.TryParse(args[4], out engine) || !Int32.TryParse(args[5], out desktop)
            || engine <= 0 || desktop <= 0) return 1;
        string install = Path.GetFullPath(args[0]).TrimEnd(Path.DirectorySeparatorChar);
        string profile = Path.GetFullPath(args[1]);
        string folder = Path.Combine(profile, "updates");
        string launcher = Path.Combine(install, "AvaNevis.exe");
        string setup = Path.Combine(folder, "setup.exe");
        string marker = Path.Combine(folder, "apply.pid");
        string result = "failed";
        try
        {
            File.WriteAllText(marker, Process.GetCurrentProcess().Id.ToString(CultureInfo.InvariantCulture));
            WaitForExit(desktop, launcher, true);
            WaitForExit(engine, Path.Combine(install, "runtime", "pythonw.exe"), false);
            using (var package = File.OpenRead(setup))
            using (var sha = SHA256.Create())
            {
                string digest = BitConverter.ToString(sha.ComputeHash(package)).Replace("-", "").ToLowerInvariant();
                if (!String.Equals(digest, args[3], StringComparison.Ordinal))
                    throw new InvalidDataException("Update checksum does not match.");
                var options = new ProcessStartInfo(setup,
                    "/SP- /VERYSILENT /SUPPRESSMSGBOXES /NORESTART /RESTARTEXITCODE=3010 /DIR=\"" + install + "\"")
                { UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = folder };
                options.EnvironmentVariables.Remove("WHISPER_LAUNCH_TOKEN");
                using (var apply = Process.Start(options))
                {
                    apply.WaitForExit();
                    if (apply.ExitCode == 3010) result = "reboot";
                    else if (apply.ExitCode == 0 && Version.Parse(FileVersionInfo.GetVersionInfo(launcher).FileVersion).ToString(3) == args[2])
                        result = "success";
                }
            }
            if (result == "success" || result == "reboot") File.Delete(setup);
        }
        catch (Exception error)
        {
            try { File.AppendAllText(Path.Combine(folder, "update.log"), error.GetType().Name + Environment.NewLine); }
            catch (IOException) { }
        }
        finally
        {
            try { File.WriteAllText(Path.Combine(folder, "result.txt"), result); }
            catch (IOException) { }
            try { File.Delete(marker); }
            catch (IOException) { }
        }
        if (result != "reboot" && File.Exists(launcher))
        {
            try
            {
                var options = new ProcessStartInfo(launcher) { UseShellExecute = false, WorkingDirectory = install };
                options.EnvironmentVariables["WHISPER_PRODUCT_HOME"] = profile;
                options.EnvironmentVariables.Remove("WHISPER_LAUNCH_TOKEN");
                using (Process.Start(options)) { }
                return result == "success" ? 0 : 1;
            }
            catch (System.ComponentModel.Win32Exception) { }
        }
        MessageBox.Show(result == "reboot" ? "برای تکمیل به‌روزرسانی ویندوز را دوباره راه‌اندازی کنید."
            : "نصب یا بازکردن آوانویس کامل نشد. از میان‌بر برنامه دوباره تلاش کنید.", "AvaNevis",
            MessageBoxButtons.OK, MessageBoxIcon.Information, MessageBoxDefaultButton.Button1,
            MessageBoxOptions.RtlReading | MessageBoxOptions.RightAlign);
        return result == "reboot" ? 0 : 1;
    }
}
