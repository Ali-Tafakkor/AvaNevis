// Real packaged DirectTyping with a dedicated, local test editor in another process.
// This fixture only runs on disposable GitHub-hosted desktop runners. There are no
// general-purpose target, input, shortcut or data parameters and no real microphone.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;

internal static class WindowsEditorTest
{
    const string A = "تمرین فارسی ۱۲۳";
    const string B = "\tکلمه\u200cها روی خط\nHello ۹";
    const string Expected = A + " کلمه\u200cها روی خط Hello ۹";
    static readonly string[] Cases = { "plain", "rtl", "multi", "rich", "change", "lock", "readonly", "private" };
    static string root;
    static string scenario;
    static readonly JavaScriptSerializer Json = new JavaScriptSerializer();
    const BindingFlags Methods = BindingFlags.Instance | BindingFlags.NonPublic;
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    static void Check(bool ok, string detail)
    {
        if (!ok) throw new Exception(scenario + " - " + detail);
    }
    static string Signal(string name)
    {
        return Path.Combine(root, scenario + "." + name);
    }
    static void Mark(string name)
    {
        if (!File.Exists(Signal(name))) File.WriteAllText(Signal(name), "ok");
    }
    static bool Seen(string name) { return File.Exists(Signal(name)); }
    static void Until(Func<bool> done, string description, int timeout = 10000)
    {
        var clock = Stopwatch.StartNew();
        while (!done())
        {
            Application.DoEvents();
            Check(clock.ElapsedMilliseconds < timeout, "timed out waiting for " + description);
            Thread.Sleep(20);
        }
    }
    static void Pump(int ms)
    {
        var clock = Stopwatch.StartNew();
        Until(delegate { return clock.ElapsedMilliseconds >= ms; }, "message loop", ms + 1000);
    }
    static int RunTestEditor()
    {
        using (var form = new Form())
        using (var timer = new System.Windows.Forms.Timer())
        {
            form.Text = "AvaNevis " + scenario + " test editor";
            form.Size = new Size(700,300);
            TextBoxBase first = scenario == "rich" ? (TextBoxBase)new RichTextBox() :
                new TextBox { Multiline = scenario == "multi", UseSystemPasswordChar = scenario == "private" };
            first.Dock = DockStyle.Top;
            first.ReadOnly = scenario == "readonly";
            first.RightToLeft = scenario == "rtl" ? RightToLeft.Yes : RightToLeft.No;
            if (first.Multiline) first.Height = 90;
            var other = new TextBox { Dock = DockStyle.Bottom };
            form.Controls.Add(first);
            form.Controls.Add(other);
            form.Shown += delegate { form.Activate(); first.Focus(); };
            bool changed = false;
            var clock = Stopwatch.StartNew();
            int result = 5;
            timer.Interval = 30;
            timer.Tick += delegate
            {
                if (first.Focused && GetForegroundWindow()==form.Handle) Mark("ready");
                if (first.Text == A && other.TextLength == 0) Mark("first");
                if (first.Text == Expected && other.TextLength == 0) Mark("both");
                if (!changed && Seen("change"))
                {
                    changed = true;
                    if (scenario == "change") other.Focus();
                    if (scenario == "lock") first.ReadOnly = true;
                }
                if (changed && ((scenario=="change" && other.Focused) ||
                    (scenario=="lock" && first.Focused && first.ReadOnly))) Mark("changed");
                if (Seen("finish"))
                {
                    bool decline = scenario=="readonly" || scenario=="private";
                    result = first.Text == (decline ? "" : changed ? A : Expected) && other.TextLength==0 ? 0 : 7;
                    form.Close();
                }
                else if (clock.Elapsed.TotalSeconds > 45) form.Close();
            };
            timer.Start();
            Application.Run(form);
            return result;
        }
    }
    static int MainRunner()
    {
        string product = Path.Combine(root, "product", "AvaNevis.exe");
        var type = Assembly.LoadFrom(product).GetType("DirectTyping",true);
        using (var owner = new Form())
        {
            owner.Icon = SystemIcons.Application;
            if (owner.Handle == IntPtr.Zero) throw new Exception("Test handle unavailable");
            // Do not register any shortcuts. Start via the tray command on the test process.
            File.WriteAllText(Path.Combine(root,"direct-typing.json"),
                Json.Serialize(new { enabled=true, hotkey=false, tray=true, keys=new int[]{17,16,120}, model="tinyasr-en-fa" }));
            string run = null;
            int starts = 0;
            Action<object> receive = delegate(object message)
            {
                var msg = Json.Deserialize<Dictionary<string,object>>(Json.Serialize(message));
                if (msg.ContainsKey("action") && (string)msg["action"]=="direct-start")
                {
                    run = (string)msg["run"];
                    Check((string)msg["model"]=="tinyasr-en-fa","unexpected profile");
                    starts++;
                }
            };
            using (var app = (IDisposable)Activator.CreateInstance(type, Methods, null, new object[]{owner,root,receive}, null))
            {
                Action<object> post = obj => type.GetMethod("OnMessage", Methods).Invoke(app,new object[]{Json.Serialize(obj)});
                Func<string,object> state = key => type.GetField(key,Methods).GetValue(app);
                post(new {action="direct-ready"});
                foreach (string sample in Cases)
                {
                    scenario = sample;
                    Console.WriteLine("Testing synthetic editor " + sample);
                    run = null;
                    int before=starts;
                    using (var editor = Process.Start(new ProcessStartInfo(Application.ExecutablePath, sample){
                        UseShellExecute=false, CreateNoWindow=true, WorkingDirectory=root }))
                    {
                        try
                        {
                            Func<bool> own = delegate {
                                editor.Refresh();
                                return !editor.HasExited && editor.MainWindowHandle != IntPtr.Zero &&
                                    GetForegroundWindow()==editor.MainWindowHandle;
                            };
                            Until(() => Seen("ready") && own(), "own active editor");
                            type.GetMethod("Toggle",Methods).Invoke(app,new object[]{true});
                            bool rejected=sample=="private" || sample=="readonly";
                            if (rejected)
                            {
                                Until(() => state("run")==null,"ineligible field rejection");
                                Check(run==null && starts==before, "ineligible field started");
                            }
                            else
                            {
                                Until(()=>run!=null,"editable field");
                                Check(starts==before+1 && own(),"wrong editor");
                                post(new {action="direct-recording",run=run});
                                post(new {action="direct-text",run="obsolete",text="stale"});
                                Pump(350);
                                Check(own(),"test editor lost foreground");
                                post(new {action="direct-text",run=run,text=A});
                                Until(()=>Seen("first"),"first exact Persian chunk");
                                bool change=sample=="change" || sample=="lock";
                                if (change) { Mark("change"); Until(()=>Seen("changed"),"test field change"); }
                                Check(own(),"test editor no longer in foreground");
                                post(new {action="direct-text",run=run,text=B});
                                if (change)
                                {
                                    Until(()=>(bool)state("blocked"),"destination refusal");
                                    post(new {action="direct-text",run=run,text="ignored"});
                                }
                                else Until(()=>Seen("both"),"exact second chunk and spaces");
                                post(new {action="direct-finishing",run=run});
                                post(new {action="direct-complete",run=run,failed=false});
                                Until(()=>state("run")==null,"normal finish");
                                post(new {action="direct-text",run=run,text="late"});
                            }
                            Pump(300);
                            Mark("finish");
                            Check(editor.WaitForExit(3000) && editor.ExitCode==0,"unexpected test editor content");
                            Console.WriteLine("PASS " + sample);
                        }
                        finally { Mark("finish"); }
                    }
                }
                Check(starts==6,"six valid fields expected");
            }
        }
        return 0;
    }
    [STAThread] static int Main(string[] args)
    {
        try
        {
            if (Environment.GetEnvironmentVariable("RUNNER_ENVIRONMENT")!="github-hosted" ||
                Environment.GetEnvironmentVariable("GITHUB_ACTIONS")!="true" ||
                Environment.GetEnvironmentVariable("GITHUB_REPOSITORY")!="Ali-Tafakkor/AvaNevis" ||
                !Environment.GetEnvironmentVariable("GITHUB_REF").StartsWith("refs/heads/qa/editor-3.0.0") ||
                !Environment.UserInteractive || !Environment.Is64BitProcess) return 9;
            root=Path.Combine(Environment.GetEnvironmentVariable("RUNNER_TEMP"),"desktop-editor-300");
            if (!String.Equals(Application.ExecutablePath,Path.Combine(root,"EditorChecks.exe"),
                    StringComparison.OrdinalIgnoreCase)) return 8;
            if (args.Length==0) return MainRunner();
            if (args.Length!=1 || Array.IndexOf(Cases,args[0])<0) return 6;
            scenario=args[0];
            return RunTestEditor();
        }
        catch (Exception ex) { Console.WriteLine(ex.ToString()); return 1; }
    }
}
