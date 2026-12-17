using System;
using System.Collections.Generic;
using System.Linq;
using System.Runtime.InteropServices;
using System.Windows.Forms;

internal sealed class GlobalShortcut : IDisposable
{
    internal const int Id = 0x4156;
    private readonly Form owner;
    private readonly Action pressed;
    private readonly Hook keyboardCallback, mouseCallback;
    private readonly HashSet<int> held = new HashSet<int>();
    private int[] keys = new int[0];
    private int swallowed;
    private bool registered;
    private IntPtr keyboard, mouse;

    internal bool Active { get { return registered || keyboard != IntPtr.Zero; } }

    internal GlobalShortcut(Form owner, Action pressed)
    {
        this.owner = owner;
        this.pressed = pressed;
        keyboardCallback = OnKeyboard;
        mouseCallback = OnMouse;
    }

    internal static bool IsValid(int[] chord)
    {
        return chord != null && chord.Length >= 1 && chord.Length <= 4 &&
            chord.Distinct().Count() == chord.Length && chord.All(key => key > 0 && key < 255) &&
            chord.Any(key => Modifier(key) == 0) &&
            !(chord.Length == 1 && (chord[0] == 1 || chord[0] == 2));
    }

    private static uint Modifier(int key)
    {
        switch (key)
        {
            case 18: return 1;
            case 17: return 2;
            case 16: return 4;
            case 91: return 8;
            default: return 0;
        }
    }

    private static bool IsMouse(int key)
    {
        return key == 1 || key == 2 || key == 4 || key == 5 || key == 6;
    }

    private static bool NativeChord(int[] chord, out uint modifiers, out uint key)
    {
        key = modifiers = 0;
        foreach (int value in chord)
        {
            uint modifier = Modifier(value);
            if (modifier != 0) modifiers |= modifier;
            else if (IsMouse(value) || key != 0) return false;
            else key = (uint)value;
        }
        return key != 0;
    }

    internal string Check(int[] chord)
    {
        if (!IsValid(chord)) return "invalid";
        uint modifiers, key;
        if (!NativeChord(chord, out modifiers, out key)) return "custom";
        if (registered && SameKeys(chord)) return "available";
        if (!RegisterHotKey(owner.Handle, Id + 1, modifiers | 0x4000, key)) return "occupied";
        UnregisterHotKey(owner.Handle, Id + 1);
        return "available";
    }

    private bool SameKeys(int[] chord)
    {
        return keys.Length == chord.Length && keys.All(chord.Contains);
    }

    internal bool Configure(int[] chord)
    {
        if (chord != null && Active && SameKeys(chord)) return true;
        Dispose();
        if (chord == null) return true;
        if (!IsValid(chord)) return false;
        uint modifiers, key;
        keys = chord;
        if (NativeChord(chord, out modifiers, out key))
        {
            registered = RegisterHotKey(owner.Handle, Id, modifiers | 0x4000, key);
            return registered;
        }
        IntPtr module = GetModuleHandle(null);
        keyboard = SetWindowsHookEx(13, keyboardCallback, module, 0);
        if (chord.Any(IsMouse)) mouse = SetWindowsHookEx(14, mouseCallback, module, 0);
        if (keyboard != IntPtr.Zero && (!chord.Any(IsMouse) || mouse != IntPtr.Zero)) return true;
        Dispose();
        return false;
    }

    private bool OnInput(int key, bool down)
    {
        if (!keys.Contains(key)) return false;
        if (!down)
        {
            held.Remove(key);
            if (swallowed != key) return false;
            swallowed = 0;
            return true;
        }
        if (key == swallowed) return true;
        if (!held.Add(key) || held.Count != keys.Length) return false;
        swallowed = key;
        owner.BeginInvoke(pressed);
        return true;
    }

    private IntPtr OnKeyboard(int code, IntPtr message, IntPtr data)
    {
        if (code == 0 && (Marshal.ReadInt32(data, 8) & 0x10) == 0)
        {
            int kind = message.ToInt32(), key = Marshal.ReadInt32(data);
            if (key >= 160 && key <= 165) key = new[] { 16, 16, 17, 17, 18, 18 }[key - 160];
            if (key == 92) key = 91;
            if (OnInput(key, kind == 0x100 || kind == 0x104)) return (IntPtr)1;
        }
        return CallNextHookEx(keyboard, code, message, data);
    }

    private IntPtr OnMouse(int code, IntPtr message, IntPtr data)
    {
        int kind = message.ToInt32();
        if (code == 0 && kind != 0x200 && (Marshal.ReadInt32(data, 12) & 1) == 0)
        {
            int key = 0;
            switch (kind)
            {
                case 0x201: case 0x202: key = 1; break;
                case 0x204: case 0x205: key = 2; break;
                case 0x207: case 0x208: key = 4; break;
                case 0x20B: case 0x20C: key = Marshal.ReadInt32(data, 8) >> 16 == 1 ? 5 : 6; break;
            }
            if (key != 0 && OnInput(key, kind % 2 == 1)) return (IntPtr)1;
        }
        return CallNextHookEx(mouse, code, message, data);
    }

    public void Dispose()
    {
        if (registered) UnregisterHotKey(owner.Handle, Id);
        if (keyboard != IntPtr.Zero) UnhookWindowsHookEx(keyboard);
        if (mouse != IntPtr.Zero) UnhookWindowsHookEx(mouse);
        keyboard = mouse = IntPtr.Zero;
        registered = false;
        held.Clear();
        swallowed = 0;
    }

    private delegate IntPtr Hook(int code, IntPtr message, IntPtr data);
    [DllImport("user32.dll")] private static extern bool RegisterHotKey(IntPtr hwnd, int id, uint modifiers, uint key);
    [DllImport("user32.dll")] private static extern bool UnregisterHotKey(IntPtr hwnd, int id);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern IntPtr SetWindowsHookEx(int type, Hook hook, IntPtr module, uint thread);
    [DllImport("user32.dll")] private static extern bool UnhookWindowsHookEx(IntPtr hook);
    [DllImport("user32.dll")] private static extern IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr message, IntPtr data);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)] private static extern IntPtr GetModuleHandle(string name);
}
