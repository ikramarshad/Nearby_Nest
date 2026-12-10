using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using NearbyNest.Core.Crypto;
using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Transfer;

/// <summary>Receive store on a folder. Partial files live in a hidden folder inside the root so the final move is a rename.</summary>
public sealed class FileSystemStore : IReceiveStore
{
    private readonly string _root;
    private readonly string _stateDir;
    private readonly string _parts;
    private readonly string _resume;

    public FileSystemStore(string root, string? stateDir = null)
    {
        _root = Path.GetFullPath(root);
        _stateDir = stateDir ?? Path.Combine(_root, ".nearbynest");
        _parts = Path.Combine(_stateDir, "partial");
        _resume = Path.Combine(_stateDir, "resume");
        Directory.CreateDirectory(_parts);
        Directory.CreateDirectory(_resume);
        try { File.SetAttributes(_stateDir, File.GetAttributes(_stateDir) | FileAttributes.Hidden); } catch { }
    }

    public string Root => _root;

    public long FreeBytes()
    {
        try { return new DriveInfo(Path.GetPathRoot(_root)!).AvailableFreeSpace; }
        catch { return long.MaxValue; }
    }

    public bool TopLevelExists(string name) =>
        string.Equals(name, Path.GetFileName(_stateDir), StringComparison.OrdinalIgnoreCase) ||
        File.Exists(Path.Combine(_root, name)) || Directory.Exists(Path.Combine(_root, name));

    private static string Key(params string[] s) =>
        Hex.Encode(SHA256.HashData(Encoding.UTF8.GetBytes(string.Join("|", s))))[..32];

    public IPartialFile OpenPartial(string peerId, string transferId, int index, IReadOnlyList<string> segments, long size) =>
        new FsPartial(this, Path.Combine(_parts, Key(peerId, transferId, index.ToString()) + ".part"), segments);

    private sealed class FsPartial(FileSystemStore store, string path, IReadOnlyList<string> segments) : IPartialFile
    {
        private FileStream? _fs;
        private volatile bool _dead;
        private readonly object _lock = new();

        private FileStream Fs()
        {
            lock (_lock)
            {
                if (_fs != null) return _fs;
                if (_dead) throw new IOException("file was finished or discarded");
                _fs = new FileStream(path, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.Read | FileShare.Delete, 1, FileOptions.RandomAccess);
                return _fs;
            }
        }

        public void Write(long position, byte[] buf, int off, int len) =>
            RandomAccess.Write(Fs().SafeFileHandle, buf.AsSpan(off, len), position);

        public int Read(long position, byte[] buf, int off, int len) =>
            RandomAccess.Read(Fs().SafeFileHandle, buf.AsSpan(off, len), position);

        public void Sync() => Fs().Flush(flushToDisk: true);

        public string Commit()
        {
            Fs();
            Dispose();
            _dead = true;
            var dir = store._root;
            foreach (var s in segments.Take(segments.Count - 1)) dir = Path.Combine(dir, s);
            Directory.CreateDirectory(dir);
            var name = segments[^1];
            while (true)
            {
                var target = Path.Combine(dir, PathRules.Unique(name, n => File.Exists(Path.Combine(dir, n)) || Directory.Exists(Path.Combine(dir, n))));
                try
                {
                    File.Move(path, target, overwrite: false);
                    return target;
                }
                catch (IOException) when (File.Exists(target) && File.Exists(path))
                {
                    // Someone created the same name a moment ago; try the next number.
                }
            }
        }

        public void Discard()
        {
            _dead = true;
            Dispose();
            // A lane may still be finishing a write on Windows; the handle allows delete, but retry briefly anyway.
            for (int i = 0; ; i++)
            {
                try { File.Delete(path); return; }
                catch (FileNotFoundException) { return; }
                catch (IOException) when (i < 20) { Thread.Sleep(100); }
                catch (UnauthorizedAccessException) when (i < 20) { Thread.Sleep(100); }
            }
        }

        public void Dispose()
        {
            lock (_lock) { _fs?.Dispose(); _fs = null; }
        }
    }

    private static readonly JsonSerializerOptions JsonOpts = new(MessageCodec.Options) { WriteIndented = false };

    private string ResumeFile(string peerId, string transferId) => Path.Combine(_resume, Key(peerId, transferId) + ".json");

    public ResumeState? LoadResume(string peerId, string transferId)
    {
        var f = ResumeFile(peerId, transferId);
        if (!File.Exists(f)) return null;
        try { return JsonSerializer.Deserialize<ResumeState>(File.ReadAllText(f), JsonOpts); }
        catch { return null; }
    }

    public void SaveResume(ResumeState state)
    {
        var f = ResumeFile(state.PeerId, state.TransferId);
        var tmp = f + ".tmp";
        using (var fs = new FileStream(tmp, FileMode.Create, FileAccess.Write))
        {
            JsonSerializer.Serialize(fs, state, JsonOpts);
            fs.Flush(flushToDisk: true);
        }
        File.Move(tmp, f, overwrite: true);
    }

    public void DeleteResume(string peerId, string transferId)
    {
        try { File.Delete(ResumeFile(peerId, transferId)); } catch (IOException) { }
    }

    /// <summary>Deletes partial data and resume records older than maxAge.</summary>
    public void Cleanup(TimeSpan maxAge)
    {
        var cutoff = DateTime.UtcNow - maxAge;
        foreach (var d in new[] { _parts, _resume })
            foreach (var f in Directory.EnumerateFiles(d))
                if (File.GetLastWriteTimeUtc(f) < cutoff) try { File.Delete(f); } catch { }
    }
}

/// <summary>A file on disk to send.</summary>
public sealed class FileSendItem(string path, string file) : ISendItem
{
    public string Path { get; } = path;
    public string FilePath { get; } = file;
    public long Size { get; } = new FileInfo(file).Length;
    public long Mtime { get; } = new DateTimeOffset(File.GetLastWriteTimeUtc(file)).ToUnixTimeMilliseconds();

    public IRandomReader Open() => new Reader(File.OpenHandle(FilePath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite, FileOptions.RandomAccess));

    private sealed class Reader(Microsoft.Win32.SafeHandles.SafeFileHandle h) : IRandomReader
    {
        public int Read(long position, byte[] buf, int off, int len) => RandomAccess.Read(h, buf.AsSpan(off, len), position);
        public void Dispose() => h.Dispose();
    }

    /// <summary>Files keep their name; folders keep their structure under the folder's own name.</summary>
    public static List<FileSendItem> Collect(IEnumerable<string> paths)
    {
        var result = new List<FileSendItem>();
        foreach (var p0 in paths)
        {
            var p = System.IO.Path.GetFullPath(p0).TrimEnd(System.IO.Path.DirectorySeparatorChar);
            if (Directory.Exists(p))
            {
                var parent = System.IO.Path.GetDirectoryName(p) ?? p;
                foreach (var f in Directory.EnumerateFiles(p, "*", SearchOption.AllDirectories).OrderBy(x => x, StringComparer.Ordinal))
                {
                    var rel = System.IO.Path.GetRelativePath(parent, f).Replace(System.IO.Path.DirectorySeparatorChar, '/');
                    result.Add(new FileSendItem(rel, f));
                }
            }
            else result.Add(new FileSendItem(System.IO.Path.GetFileName(p), p));
        }
        return result;
    }
}
