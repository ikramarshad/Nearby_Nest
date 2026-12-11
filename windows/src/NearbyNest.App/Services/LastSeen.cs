using System.IO;
using System.Text.Json;

namespace NearbyNest.App.Services;

/// <summary>When each paired device was last on the network with this PC. Saved to lastseen.json, at most once a minute.</summary>
public sealed class LastSeen
{
    private readonly string _file;
    private readonly Dictionary<string, long> _map = new();
    private DateTime _saved = DateTime.MinValue;

    public LastSeen(string file)
    {
        _file = file;
        try
        {
            if (File.Exists(file))
                foreach (var (k, v) in JsonSerializer.Deserialize<Dictionary<string, long>>(File.ReadAllText(file)) ?? []) _map[k] = v;
        }
        catch { }
    }

    /// <summary>Unix milliseconds, or null if not seen since pairing (or since this version was installed).</summary>
    public long? Get(string id) => _map.TryGetValue(id, out var v) ? v : null;

    public void Touch(IEnumerable<string> ids)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var any = false;
        foreach (var id in ids) { _map[id] = now; any = true; }
        if (any && DateTime.UtcNow - _saved > TimeSpan.FromMinutes(1)) Save();
    }

    public void Forget(IEnumerable<string> ids)
    {
        var any = false;
        foreach (var id in ids) any |= _map.Remove(id);
        if (any) Save();
    }

    public void Save()
    {
        _saved = DateTime.UtcNow;
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(_file))!);
            var tmp = _file + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(_map));
            File.Move(tmp, _file, true);
        }
        catch { }
    }
}
