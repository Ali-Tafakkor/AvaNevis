// Only on isolated hosted runners. Fixed generated speech and an empty disposable test editor.
using System.Diagnostics;
using System.Drawing;
using System;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.WinForms;

class LiveTypingCheck
{
    [System.Runtime.InteropServices.DllImport("user32.dll")]
    static extern IntPtr GetForegroundWindow();
    static string root;
    static string Signal(string name) { return Path.Combine(root, "qa-" + name); }
    static bool Seen(string name) { return File.Exists(Signal(name)); }
    static void Mark(string name) { if (!Seen(name)) File.WriteAllText(Signal(name), "ok"); }

    static int RunTestEditor()
    {
        using (var editor = new Form())
        using (var timer = new System.Windows.Forms.Timer())
        {
            editor.Text = "AvaNevis synthetic speech test editor";
            editor.Size = new Size(700,300);
            var first = new TextBox { Multiline = true, Dock = DockStyle.Top,
                RightToLeft = RightToLeft.Yes, Height = 150 };
            var other = new TextBox { Dock = DockStyle.Bottom };
            editor.Controls.Add(first);
            editor.Controls.Add(other);
            editor.Shown += delegate { editor.Activate(); first.Focus(); };
            var clock = Stopwatch.StartNew();
            int result = 5;
            bool switchField = File.Exists(Path.Combine(root,"switch-field"));
            long firstMs = -1;
            int prefix = 0;
            timer.Interval = 30;
            timer.Tick += delegate
            {
                if (first.Focused && GetForegroundWindow()==editor.Handle) Mark("ready");
                if (first.TextLength > 0 && firstMs < 0)
                {
                    firstMs = clock.ElapsedMilliseconds;
                    Mark("began");
                }
                if (switchField && firstMs > 0 && prefix == 0 && clock.ElapsedMilliseconds-firstMs>450)
                {
                    prefix = first.TextLength;
                    other.Focus();
                    if (other.Focused) Mark("changed");
                }
                if (Seen("finish"))
                {
                    if (first.TextLength > 0 && other.TextLength == 0 &&
                        (!switchField || (Seen("changed") && prefix == first.TextLength))) {
                        File.WriteAllText(Signal("first-ms"),firstMs.ToString());
                        File.WriteAllText(Signal("text"),first.Text);
                        result = 0;
                    }
                    editor.Close();
                }
                else if (clock.Elapsed.TotalSeconds > 140) editor.Close();
            };
            timer.Start();
            Application.Run(editor);
            return result;
        }
    }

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
        for (int i=0; i<640; i++) {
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
            Require(tray.Visible && (bool)cfg.GetType().GetField("enabled").GetValue(cfg), "invalid test settings");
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
            // The input is generated by this build's synthetic speech workflow.
            var encoded = Convert.ToBase64String(File.ReadAllBytes(Path.Combine(root,"capture.raw")));
            await Eval("window.qaWave='';true","true");
            for (int i=0; i<encoded.Length; i+=32000) {
                await Eval("window.qaWave+='" + encoded.Substring(i,Math.Min(32000,encoded.Length-i)) + "';true","true");
            }
            await Eval(@"(() => {
                const context=window.testSound=new AudioContext({sampleRate:16000});
                const out=context.createMediaStreamDestination();
                const data = new Int16Array(Uint8Array.from(atob(window.qaWave), c=>c.charCodeAt(0)).buffer);
                const speech = context.createBufferSource();
                const buf = context.createBuffer(1,data.length,16000);
                buf.copyToChannel(Float32Array.from(data, x=>x/32768),0);
                speech.buffer=buf;
                speech.connect(out);
                speech.onended=()=>window.sampleEnded=true;
                window.qaWave='';
                Object.defineProperty(navigator.mediaDevices, 'getUserMedia', {
                   value:async()=> {
                       await context.resume();
                       speech.start(context.currentTime + 0.4);
                       return out.stream;
                   },configurable:true
                });
                return true;
            })()", "true");
            using (var editor=Process.Start(new ProcessStartInfo(Application.ExecutablePath, "\""+root+"\" editor") {
                CreateNoWindow=true,UseShellExecute=false,WorkingDirectory=root }))
            {
                try {
                    await Wait(()=>Seen("ready"),"test editor not ready");
                    editor.Refresh();
                    var target=editor.MainWindowHandle;
                    Require(target!=IntPtr.Zero && target==GetForegroundWindow(),"test editor not foreground");
                    var start=(ToolStripMenuItem)Read(direct,"startCommand");
                    var stop=(ToolStripMenuItem)Read(direct,"stopCommand");
                    Require(start.Enabled && !stop.Enabled,"bad initial menu");
                    start.PerformClick();
                    await Wait(()=>(bool)Read(direct,"recording"),"capture did not begin");
                    Require(target==(IntPtr)Read(direct,"target") && target==GetForegroundWindow(),"wrong target");
                    await CheckJS("window.sampleEnded===true");
                    await Task.Delay(1300);
                    Require(Seen("began"),"no confirmed text before stop");
                    Console.WriteLine("Text reached test editor before stop. Field changed: {0}", Seen("changed"));
                    Require(stop.Enabled && !start.Enabled,"bad menu during capture");
                    stop.PerformClick();
                    await Wait(()=>Read(direct,"run")==null,"insertion did not finish");
                    await CheckJS("!window.avaLive.active");
                    await Wait(()=>Seen("began"),"no output in test editor");
                    await Task.Delay(600);
                    Require(target==GetForegroundWindow() && start.Enabled && !stop.Enabled,"final menu or focus changed");
                } finally { Mark("finish"); }
                await Wait(()=>editor.HasExited,"test editor did not exit");
                Require(editor.ExitCode==0,"editor field assertion failed");
            }
            Console.WriteLine("Speech from WebView2 inserted into the isolated editor via the native tray actions.");
            focus.Set();
            await Wait(() => form.Visible && tray.Visible, "desktop shortcut restore");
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
        if (Environment.GetEnvironmentVariable("RUNNER_ENVIRONMENT")!="github-hosted" ||
            Environment.GetEnvironmentVariable("GITHUB_ACTIONS")!="true") return 9;
        var allowed = Path.Combine(Environment.GetEnvironmentVariable("RUNNER_TEMP"),"desktop-editor-300");
        root = Path.GetFullPath(args[0]);
        if (Directory.GetParent(root).FullName != Path.GetFullPath(allowed)) return 8;
        if (!Directory.Exists(root) || !File.Exists(Path.Combine(root,"test-data-only"))) return 2;
        if (args.Length==2 && args[1]=="editor") return RunTestEditor();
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
