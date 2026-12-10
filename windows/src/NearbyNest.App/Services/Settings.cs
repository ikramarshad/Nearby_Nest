using System.IO;
using System.Text.Json;

namespace NearbyNest.App.Services;

public static class AppPaths
{
    /// <summary>%AppData%\NearbyNest: identity, trusted devices, settings, history.</summary>
    public static string Data { get; } = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "NearbyNest");
    /// <summary>%LocalAppData%\NearbyNest: partial downloads and resume records.</summary>
    public static string Local { get; } = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "NearbyNest");
    public static string DefaultSaveFolder { get; } = Path.Combine(KnownFolders.Downloads, "NearbyNest");
    public static string Exe => Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "NearbyNest.exe");
}

public sealed class Settings
{
    public string DeviceName { get; set; } = Environment.MachineName;
    public string SaveFolder { get; set; } = AppPaths.DefaultSaveFolder;
    public bool StartWithWindows { get; set; } = true;
    public bool ExplorerMenu { get; set; } = true;
    public bool FirstRunDone { get; set; }
    public bool Receiving { get; set; } = true;
    public int Port { get; set; } = NearbyNest.Core.Protocol.ProtocolConstants.DefaultTcpPort;

    private static string FilePath => Path.Combine(AppPaths.Data, "settings.json");
    private static readonly JsonSerializerOptions Opts = new() { WriteIndented = true };

    public static Settings Load()
    {
        try
        {
            if (File.Exists(FilePath)) return JsonSerializer.Deserialize<Settings>(File.ReadAllText(FilePath), Opts) ?? new Settings();
        }
        catch { }
        return new Settings();
    }

    public void Save()
    {
        Directory.CreateDirectory(AppPaths.Data);
        var tmp = FilePath + ".tmp";
        File.WriteAllText(tmp, JsonSerializer.Serialize(this, Opts));
        File.Move(tmp, FilePath, true);
    }
}

/// <summary>Known folder lookup (Downloads has no Environment.SpecialFolder value).</summary>
public static class KnownFolders
{
    private static readonly Guid DownloadsId = new("374DE290-123F-4565-9164-39C4925E467B");

    [System.Runtime.InteropServices.DllImport("shell32.dll", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private static extern int SHGetKnownFolderPath(ref Guid id, uint flags, IntPtr token, out IntPtr path);

    public static string Downloads
    {
        get
        {
            try
            {
                var id = DownloadsId;
                if (SHGetKnownFolderPath(ref id, 0, IntPtr.Zero, out var p) == 0)
                {
                    var s = System.Runtime.InteropServices.Marshal.PtrToStringUni(p);
                    System.Runtime.InteropServices.Marshal.FreeCoTaskMem(p);
                    if (!string.IsNullOrEmpty(s)) return s;
                }
            }
            catch { }
            return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads");
        }
    }
}
