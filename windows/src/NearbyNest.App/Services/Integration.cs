using System.Diagnostics;
using System.IO;
using Microsoft.Win32;

namespace NearbyNest.App.Services;

/// <summary>Start with Windows: a value under HKCU\...\Run (no admin rights needed).</summary>
public static class Autostart
{
    private const string Key = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string Name = "NearbyNest";

    public static bool IsEnabled()
    {
        using var k = Registry.CurrentUser.OpenSubKey(Key);
        return k?.GetValue(Name) is string;
    }

    public static void Set(bool enabled)
    {
        using var k = Registry.CurrentUser.CreateSubKey(Key);
        if (enabled) k.SetValue(Name, $"\"{AppPaths.Exe}\" --minimized");
        else k.DeleteValue(Name, false);
    }
}

/// <summary>
/// "Send to phone" in the File Explorer right-click menu, for files and folders, under HKCU (no admin rights).
/// On Windows 11 it appears under "Show more options".
/// </summary>
public static class ExplorerMenu
{
    private static readonly string[] Roots = [@"Software\Classes\*\shell\NearbyNestSend", @"Software\Classes\Directory\shell\NearbyNestSend"];

    public static void Set(bool enabled)
    {
        foreach (var root in Roots)
        {
            if (!enabled) { Registry.CurrentUser.DeleteSubKeyTree(root, false); continue; }
            using var k = Registry.CurrentUser.CreateSubKey(root);
            k.SetValue("", "Send to phone");
            k.SetValue("Icon", $"\"{AppPaths.Exe}\",0");
            k.SetValue("MultiSelectModel", "Player");
            using var c = k.CreateSubKey("command");
            c.SetValue("", $"\"{AppPaths.Exe}\" --send \"%1\"");
        }
    }

    public static bool IsEnabled()
    {
        using var k = Registry.CurrentUser.OpenSubKey(Roots[0] + @"\command");
        return k?.GetValue("") is string s && s.Contains(AppPaths.Exe, StringComparison.OrdinalIgnoreCase);
    }
}

/// <summary>
/// Inbound firewall rule for this program (TCP transfers and UDP discovery), on Private and Public networks.
/// Adding it needs admin rights once: the app relaunches itself elevated with --add-firewall-rule.
/// </summary>
public static class Firewall
{
    public const string RuleName = "Nearby Nest";

    private static int Netsh(string args, out string output)
    {
        var psi = new ProcessStartInfo("netsh", args)
        {
            CreateNoWindow = true, UseShellExecute = false, RedirectStandardOutput = true, RedirectStandardError = true,
        };
        using var p = Process.Start(psi)!;
        output = p.StandardOutput.ReadToEnd();
        p.WaitForExit(10_000);
        return p.ExitCode;
    }

    public static bool RuleExists()
    {
        try
        {
            return Netsh($"advfirewall firewall show rule name=\"{RuleName}\" verbose", out var o) == 0 &&
                   o.Contains(AppPaths.Exe, StringComparison.OrdinalIgnoreCase);
        }
        catch { return false; }
    }

    /// <summary>Runs inside the elevated helper process.</summary>
    public static int AddRuleElevated(string exe)
    {
        Netsh($"advfirewall firewall delete rule name=\"{RuleName}\"", out _);
        int a = Netsh($"advfirewall firewall add rule name=\"{RuleName}\" dir=in action=allow program=\"{exe}\" protocol=TCP profile=private,public enable=yes", out _);
        int b = Netsh($"advfirewall firewall add rule name=\"{RuleName}\" dir=in action=allow program=\"{exe}\" protocol=UDP profile=private,public enable=yes", out _);
        return a == 0 && b == 0 ? 0 : 1;
    }

    /// <summary>Starts the elevated helper (shows the UAC prompt). Returns true if the rule now exists.</summary>
    public static bool RequestAdd()
    {
        try
        {
            var psi = new ProcessStartInfo(AppPaths.Exe, $"--add-firewall-rule \"{AppPaths.Exe}\"") { UseShellExecute = true, Verb = "runas" };
            using var p = Process.Start(psi);
            p?.WaitForExit(30_000);
        }
        catch (System.ComponentModel.Win32Exception)
        {
            return false; // user said no to UAC
        }
        return RuleExists();
    }
}

public static class Shell
{
    public static void OpenFolder(string path)
    {
        try
        {
            if (File.Exists(path)) Process.Start("explorer.exe", $"/select,\"{path}\"");
            else if (Directory.Exists(path)) Process.Start("explorer.exe", $"\"{path}\"");
        }
        catch { }
    }

    public static void Open(string path)
    {
        try { Process.Start(new ProcessStartInfo(path) { UseShellExecute = true }); } catch { }
    }
}
