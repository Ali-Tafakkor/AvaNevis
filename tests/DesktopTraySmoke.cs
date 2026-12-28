// Only for a disposable, offline Pilot fixture launched with --no-browser.
using System;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.WinForms;

class TraySmoke
{
    [System.Runtime.InteropServices.DllImport("user32.dll",SetLastError=true)]
    static extern bool RegisterHotKey(IntPtr window, int id, uint modifiers, uint key);
    [System.Runtime.InteropServices.DllImport("user32.dll")]
    static extern bool UnregisterHotKey(IntPtr window, int id);
    static Form form;
    static WebView2 web;
    static EventWaitHandle focus;
    static int outcome = 1;
    static object Read(object o, string name)
    {
        return o.GetType().GetField(name, BindingFlags.Instance | BindingFlags.NonPublic).GetValue(o);
    }
    static void Require(bool yes, string reason) { if (!yes) throw new Exception(reason); }
    static async Task Wait(Func<bool> test, string stage)
    {
        for (int i = 0; i < 300; i++) { if (test()) return; await Task.Delay(100); }
        throw new Exception(stage);
    }
    static async Task Eval(string code, string result)
    {
        var received = await web.ExecuteScriptAsync(code);
        Require(received == result, "WebView assertion: " + received + " expected " + result);
    }
    static async Task CheckJS(string code)
    {
        for (int i=0; i<120; i++) {
            if (await web.ExecuteScriptAsync(code)=="true") return;
            await Task.Delay(150);
        }
        string status = await web.ExecuteScriptAsync("document.getElementById('live-status')?.textContent");
        throw new Exception("No expected state: " + code + " " + status);
    }
    static async void Test(object sender, EventArgs e)
    {
        try {
            await Wait(() => (bool)Read(form, "pageReady"), "desktop didn't get ready");
            web = (WebView2)Read(form,"view");
            var direct = Read(form, "directTyping");
            await Wait(() => (bool)Read(direct, "ready"), "direct controls missing");
            var tray = (NotifyIcon)Read(direct, "tray");
            var shortcut = Read(direct, "shortcut");
            var cfg=Read(direct,"settings");
            Console.WriteLine("Tray visible={0}, shortcut={1}, persisted enabled={2}",tray.Visible,Read(shortcut,"registered"),cfg.GetType().GetField("enabled").GetValue(cfg));
            bool wasActive = (bool)Read(shortcut,"registered");
            if (!wasActive) {
                var canRegister=RegisterHotKey(form.Handle,2255,6|0x4000,121);
                var status=System.Runtime.InteropServices.Marshal.GetLastWin32Error();
                if (canRegister) UnregisterHotKey(form.Handle,2255);
                Console.WriteLine("OS registration probe: {0} code={1}",canRegister,status);
                Require(!canRegister, "OS accepted the same key after startup failure");
            }
            Require(!tray.Visible && (bool)cfg.GetType().GetField("enabled").GetValue(cfg), "invalid test settings");
            var hwnd = form.Handle;
            if (!SystemInformation.HighContrast) {
                await Eval("window.chrome.webview.postMessage('theme-dark');true", "true");
                await Wait(() => form.BackColor.ToArgb()==System.Drawing.Color.FromArgb(11,28,35).ToArgb(),"dark native");
                await Eval("window.chrome.webview.postMessage('theme-light');true", "true");
                await Wait(() => form.BackColor.ToArgb()==System.Drawing.Color.FromArgb(243,246,246).ToArgb(),"light native");
                Console.WriteLine("Native light/dark theme bridge OK.");
            }
            await Eval("window.trayQA=42", "42");
            form.Close();
            await CheckJS("document.querySelector('#desktop-exit').open");
            await Eval("document.getElementById('desktop-stay').click();true","true");
            Require(form.Visible, "cancelled close hid app");
            form.Close();
            await CheckJS("document.getElementById('desktop-exit').open");
            await Eval("document.getElementById('desktop-hide').click();true","true");
            await Wait(() => !form.Visible && tray.Visible, "no tray");
            Require(wasActive || ((ToolStripMenuItem)Read(direct,"startCommand")).Enabled, "no fallback for denied hotkey");
            Require(wasActive==(bool)Read(shortcut, "registered"), "hotkey state changed");
            Require((bool)Read(direct,"ready") && Read(direct,"run") == null, "unexpected recording");
            Console.WriteLine("Close, cancel, background, hotkey state and tray visibility OK.");
            // Replace the microphone with a generated signal. The test never
            // requests hardware audio or sends keystrokes to a real window.
            await Eval(@"(() => {
                const context=window.testSound=new AudioContext({sampleRate:16000});
                const tone=context.createOscillator();
                const out=context.createMediaStreamDestination();
                tone.frequency.value=193;
                tone.connect(out); tone.start(); context.resume();
                Object.defineProperty(navigator.mediaDevices, 'getUserMedia', {
                   value:async()=>out.stream,configurable:true
                });
                return true;
            })()", "true");
            web.CoreWebView2.PostWebMessageAsJson("{\"action\":\"direct-start\",\"run\":\"test204\",\"application\":\"PilotQA\",\"model\":\"tinyasr-en-fa\"}");
            await CheckJS("document.body.classList.contains('is-live-transcribing')");
            await Task.Delay(2700);
            web.CoreWebView2.PostWebMessageAsJson("{\"action\":\"direct-stop\",\"run\":\"test204\"}");
            await CheckJS("!window.avaLive.active");
            Console.WriteLine("Synthetic WebView2 direct session started and stopped with form hidden.");
            focus.Set();
            await Wait(() => form.Visible && !tray.Visible, "desktop shortcut restore");
            Require(form.Handle == hwnd && wasActive==(bool)Read(shortcut,"registered"),"window replaced");
            await Eval("window.trayQA","42");
            await Eval("document.getElementById('exit-product').click();true","true");
            await CheckJS("document.getElementById('desktop-exit').open");
            await Eval("document.getElementById('desktop-hide').click();true","true");
            await Wait(() => !form.Visible && tray.Visible, "second hide");
            var menu=(ContextMenuStrip)Read(direct,"menu");
            menu.Items[menu.Items.Count-1].PerformClick();
            await Wait(() => form.Visible, "tray exit did not restore");
            await CheckJS("document.getElementById('desktop-exit').open");
            Console.WriteLine("Same window and page restored, tray exit requested confirmation.");
            outcome = 0;
            await web.ExecuteScriptAsync("document.getElementById('desktop-quit').click()");
            await Task.Delay(15000);
            if (!form.IsDisposed) throw new Exception("Shutdown signal missing");
        } catch(Exception error) {
            Console.Error.WriteLine(error);
            outcome=1;
            if(!form.IsDisposed) {
                form.Dispose();
            }
            Application.ExitThread();
        }
    }
    [STAThread]
    public static int Main(string[] args)
    {
        var root = Path.GetFullPath(args[0]);
        if (!Directory.Exists(root) || !File.Exists(Path.Combine(root,"test-data-only"))) return 2;
        var endpoint = File.ReadAllLines(Path.Combine(root,"endpoint"));
        var url = new Uri(endpoint[0]+"/open?key="+endpoint[1]);
        Require(url.Host == "127.0.0.1", "local QA only");
        var app = Assembly.LoadFrom(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"AvaNevis.exe"));
        Application.EnableVisualStyles();
        focus = new EventWaitHandle(false, EventResetMode.AutoReset);
        form = (Form)Activator.CreateInstance(app.GetType("DesktopWindow"), url, root, focus);
        form.WindowState = FormWindowState.Normal;
        form.StartPosition = FormStartPosition.Manual;
        form.Left = -3000;
        form.Shown += Test;
        Application.Run(form);
        focus.Dispose();
        return outcome;
    }
}
