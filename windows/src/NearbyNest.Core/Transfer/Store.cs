using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Transfer;

/// <summary>Random-access source of one file being sent.</summary>
public interface IRandomReader : IDisposable
{
    /// <summary>Reads up to len bytes at position. Returns bytes read, 0 at end of file.</summary>
    int Read(long position, byte[] buf, int off, int len);
}

/// <summary>A file the user chose to send.</summary>
public interface ISendItem
{
    /// <summary>Relative path with '/' separators.</summary>
    string Path { get; }
    long Size { get; }
    long Mtime { get; }
    IRandomReader Open();
}

/// <summary>A file being received: written at any offset, then committed under a name that never overwrites.</summary>
public interface IPartialFile : IDisposable
{
    void Write(long position, byte[] buf, int off, int len);
    int Read(long position, byte[] buf, int off, int len);
    void Sync();
    /// <summary>Moves into the final place under a free name; returns the final path.</summary>
    string Commit();
    void Discard();
}

public interface IReceiveStore
{
    long FreeBytes();
    bool TopLevelExists(string name);
    IPartialFile OpenPartial(string peerId, string transferId, int index, IReadOnlyList<string> segments, long size);
    ResumeState? LoadResume(string peerId, string transferId);
    void SaveResume(ResumeState state);
    void DeleteResume(string peerId, string transferId);
}

/// <summary>Same fields as the Kotlin ResumeState (each app only reads its own).</summary>
public sealed record ResumeState(
    string PeerId,
    string TransferId,
    Offer Offer,
    Dictionary<string, string> TopNames,
    Dictionary<int, Dictionary<int, string>> Verified,
    HashSet<int> Committed,
    long CreatedAt);
