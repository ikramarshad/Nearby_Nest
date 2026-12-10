using System.Buffers.Binary;
using System.Security.Cryptography;
using NearbyNest.Core.Crypto;
using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Transfer;

public static class Blocks
{
    public static int Count(long size, int blockSize = ProtocolConstants.BlockSize) =>
        size <= 0 ? 0 : (int)((size + blockSize - 1) / blockSize);

    public static long Start(int block, int blockSize = ProtocolConstants.BlockSize) => (long)block * blockSize;

    public static int Length(long size, int block, int blockSize = ProtocolConstants.BlockSize) =>
        (int)Math.Min(blockSize, size - Start(block, blockSize));

    /// <summary>fileHash = SHA-256( blockHash[0] | ... | blockHash[n-1] | size as uint64 big-endian ).</summary>
    public static string FileHash(IEnumerable<byte[]> blockHashes, long size)
    {
        using var h = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        foreach (var b in blockHashes) h.AppendData(b);
        Span<byte> s = stackalloc byte[8];
        BinaryPrimitives.WriteInt64BigEndian(s, size);
        h.AppendData(s);
        return Hex.Encode(h.GetHashAndReset());
    }

    public static byte[] BlockHash(byte[] buf, int off, int len) => SHA256.HashData(buf.AsSpan(off, len));

    public static List<List<int>> ToRanges(IEnumerable<int> blocks)
    {
        var s = blocks.OrderBy(x => x).ToList();
        var outList = new List<List<int>>();
        int i = 0;
        while (i < s.Count)
        {
            int j = i;
            while (j + 1 < s.Count && s[j + 1] == s[j] + 1) j++;
            outList.Add([s[i], s[j] + 1]);
            i = j + 1;
        }
        return outList;
    }

    public static List<int> FromRanges(IEnumerable<List<int>> ranges, int blockCount)
    {
        var outList = new List<int>();
        foreach (var r in ranges)
        {
            if (r.Count != 2 || r[0] < 0 || r[0] >= r[1] || r[1] > blockCount)
                throw new ArgumentException($"bad block range [{string.Join(",", r)}]");
            for (int b = r[0]; b < r[1]; b++) outList.Add(b);
        }
        return outList;
    }
}

/// <summary>Receiver-side rules for offered paths. Identical in both apps; checked by the shared test vectors.</summary>
public static class PathRules
{
    private static readonly HashSet<string> Reserved = new(
        new[] { "CON", "PRN", "AUX", "NUL" }
            .Concat(Enumerable.Range(1, 9).Select(i => "COM" + i))
            .Concat(Enumerable.Range(1, 9).Select(i => "LPT" + i)));
    private const string Invalid = "<>:\"|?*\\";
    public const int MaxPathChars = 1024;
    public const int MaxSegmentBytes = 255;
    public const int MaxDepth = 32;

    /// <summary>Returns safe path segments, or null if the path must be rejected.</summary>
    public static List<string>? Sanitize(string path)
    {
        if (string.IsNullOrEmpty(path) || path.Length > MaxPathChars) return null;
        if (path.StartsWith('/')) return null;
        var parts = path.Split('/');
        if (parts.Length > MaxDepth) return null;
        var result = new List<string>(parts.Length);
        foreach (var raw in parts)
        {
            if (raw.Length == 0 || raw == "." || raw == "..") return null;
            if (raw.Any(c => c < 0x20 || c == 0x7F)) return null;
            if (result.Count == 0 && raw.Length == 2 && raw[1] == ':' && char.IsLetter(raw[0])) return null;
            var s = new string(raw.Select(c => Invalid.Contains(c) ? '_' : c).ToArray());
            s = s.TrimEnd('.', ' ');
            if (s.Length == 0 || s == "..") s = "_";
            var dot = s.IndexOf('.');
            var stem = (dot >= 0 ? s[..dot] : s).ToUpperInvariant();
            if (Reserved.Contains(stem)) s = "_" + s;
            if (System.Text.Encoding.UTF8.GetByteCount(s) > MaxSegmentBytes) return null;
            result.Add(s);
        }
        return result;
    }

    public static string Numbered(string name, int n)
    {
        int dot = name.LastIndexOf('.');
        return dot <= 0 ? $"{name} ({n})" : $"{name[..dot]} ({n}){name[dot..]}";
    }

    /// <summary>First free name: name, name (1), name (2), ...</summary>
    public static string Unique(string name, Func<string, bool> exists)
    {
        if (!exists(name)) return name;
        for (int n = 1; ; n++)
        {
            var c = Numbered(name, n);
            if (!exists(c)) return c;
        }
    }
}
