// Isolated checks for shortcut state, destination identity and Unicode events.
// This fixture neither attaches system-wide hooks nor sends input to any window.
using System;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Windows.Forms;

internal static class WindowsTypingChecks
{
    const BindingFlags Hidden = BindingFlags.Instance | BindingFlags.NonPublic;
    [DllImport("user32.dll")] static extern bool RegisterHotKey(IntPtr window, int id, uint modifiers, uint key);
    [DllImport("user32.dll")] static extern bool UnregisterHotKey(IntPtr window, int id);

    static void Check(bool result, string name)
    {
        if (!result) throw new InvalidOperationException(name);
    }

    static object Field(object obj, string name)
    {
        return obj.GetType().GetField(name, Hidden).GetValue(obj);
    }

    static void CheckText()
    {
        const string input = "صدای ۱۲۳\tعَرَبی\nHello 👋\u200c";
        string expected = input.Replace('\t', ' ').Replace('\n', ' ');
        var build = typeof(DirectTyping).GetMethod("TextInputs", BindingFlags.Static | BindingFlags.NonPublic);
        var events = (Array)build.Invoke(null, new object[] { input });
        Check(events.Length == expected.Length * 2, "wrong event count");
        for (int i = 0; i < events.Length; i++)
        {
            object ev = events.GetValue(i);
            object key = Field(Field(ev, "data"), "keyboard");
            Check((uint)Field(ev, "type") == 1, "not a keyboard event");
            Check((ushort)Field(key, "key") == 0 && (ushort)Field(key, "scan") == expected[i / 2], "wrong code unit");
            Check((uint)Field(key, "flags") == (i % 2 == 0 ? 4u : 6u), "down/up order");
            Check(Marshal.SizeOf(ev) == 40, "x64 event layout");
        }
        IntPtr first = (IntPtr)1, second = (IntPtr)2;
        var id = new[] { 70, 31 };
        Check(DirectTyping.SameField(first, id, first, new[] { 70, 31 }), "same target");
        Check(!DirectTyping.SameField(first, id, second, id), "changed focus");
        Check(!DirectTyping.SameField(first, id, first, new[] { 70, 32 }), "new field in the same window");
        Check(!DirectTyping.SameField(first, null, first, id), "missing original identity");
        Check(!DirectTyping.SameField(first, id, first, null), "missing current identity");
        Check(!DirectTyping.SameField(first, new int[0], first, new int[0]), "empty identity");
        Check(!DirectTyping.SameField(IntPtr.Zero, id, IntPtr.Zero, id), "missing control");
        Console.WriteLine("Unicode text, spaces for controls, focus and UI Automation identity passed.");
    }

    [STAThread]
    static void Main()
    {
        CheckText();
        int dispatches = 0;
        using (var form = new Form())
        using (var shortcut = new GlobalShortcut(form, () => dispatches++))
        {
            IntPtr window = form.Handle;
            foreach (var invalid in new[] {
                new int[0], new[] {1}, new[] {2}, new[] {17, 16}, new[] {0}, new[] {255},
                new[] {17, 65, 65}, new[] {17, 16, 65, 66, 67} })
                Check(!GlobalShortcut.IsValid(invalid), "invalid chord accepted");
            var chord = new[] {17, 4, 65, 66};
            Check(shortcut.Check(chord) == "custom", "mouse and keyboard chord");
            // Inject only private fixture state. Do not monitor anyone's keyboard.
            typeof(GlobalShortcut).GetField("keys", Hidden).SetValue(shortcut, chord);
            var input = typeof(GlobalShortcut).GetMethod("OnInput", Hidden);
            foreach (int k in new[] {17, 4, 65, 66, 66, 66}) input.Invoke(shortcut, new object[] {k, true});
            Application.DoEvents();
            Check(dispatches == 1, "auto-repeat");
            foreach (int k in new[] {66, 65, 4, 17}) input.Invoke(shortcut, new object[] {k, false});
            foreach (int k in new[] {4, 17, 66, 65}) input.Invoke(shortcut, new object[] {k, true});
            Application.DoEvents();
            Check(dispatches == 2, "reordered second chord");
            // Briefly reserve Ctrl-Shift-F23 only inside a disposable hosted VM.
            if (Environment.GetEnvironmentVariable("RUNNER_ENVIRONMENT") == "github-hosted")
            {
                var native = new[] {17, 16, 134};
                Check(RegisterHotKey(window, 128, 6, 134), "reserve test shortcut");
                try { Check(shortcut.Check(native) == "occupied", "conflict"); }
                finally { UnregisterHotKey(window, 128); }
                Check(shortcut.Check(native) == "available", "released");
                Check(shortcut.Configure(native) && shortcut.Active, "registration");
                Check(shortcut.Check(new[] {16, 17, 134}) == "available", "same registration");
                Check(shortcut.Configure(null) && !shortcut.Active, "registration released");
                Console.WriteLine("Windows hotkey conflict, registration and release passed.");
            }
        }
        Console.WriteLine("Four-input mouse and keyboard combinations, validation and repeat suppression passed.");
    }
}
