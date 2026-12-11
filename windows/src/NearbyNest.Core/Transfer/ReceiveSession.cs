using System.Collections.Concurrent;
using System.Security.Cryptography;
using NearbyNest.Core.Crypto;
using NearbyNest.Core.Net;
using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Transfer;

/// <summary>UI callbacks for incoming transfers. Called from network threads.</summary>
public interface IReceiveListener
{
    /// <summary>Blocks until the user (or auto-accept) decides. Return true to accept.</summary>
    bool OnOffer(TrustedDevice peer, Offer offer);
    void OnText(TrustedDevice peer, string text) { }
    void OnStarted(TrustedDevice peer, Offer offer, long alreadyVerifiedBytes) { }
    void OnProgress(string transferId, long verifiedBytes, long totalBytes) { }
    /// <summary>The file is complete, verified and in its final place. Only now should the UI call it received.</summary>
    void OnFileReceived(string transferId, int index, string location, string fileHash) { }
    void OnComplete(string transferId) { }
    void OnFailed(string transferId, string reason, bool resumable) { }
}

public sealed class SessionRegistry
{
    private readonly ConcurrentDictionary<string, ReceiveSession> _map = new();
    public void Put(ReceiveSession s) => _map[s.TransferId] = s;
    public ReceiveSession? Get(string id) => _map.TryGetValue(id, out var s) ? s : null;
    public void Remove(ReceiveSession s) => _map.TryRemove(new KeyValuePair<string, ReceiveSession>(s.TransferId, s));

    /// <summary>Waits until no session with this id is registered, or the timeout passes.</summary>
    public bool WaitGone(string id, int timeoutMs)
    {
        var until = Environment.TickCount64 + timeoutMs;
        while (_map.ContainsKey(id))
        {
            if (Environment.TickCount64 > until) return false;
            Thread.Sleep(20);
        }
        return true;
    }
}

public sealed class ReceiveSession
{
    private const int CheckpointBlocks = 8;

    private readonly TrustedDevice _peer;
    private readonly Connection _control;
    private readonly IReceiveStore _store;
    private readonly IReceiveListener _listener;
    private readonly SessionRegistry _registry;
    private readonly Offer _offer;
    private readonly Dictionary<string, string> _topNames;
    private readonly long _createdAt;
    private readonly string _laneToken = Hex.Encode(RandomNumberGenerator.GetBytes(16));
    private readonly List<FileState> _files;
    private readonly ConcurrentBag<Connection> _lanes = [];
    private readonly object _checkpointLock = new();
    private int _finished;
    private long _verifiedBytes;
    private int _sinceCheckpoint;

    public string TransferId => _offer.TransferId;
    public Offer Offer => _offer;
    public TrustedDevice Peer => _peer;
    private bool Finished => Volatile.Read(ref _finished) != 0;

    private ReceiveSession(TrustedDevice peer, Connection control, IReceiveStore store, IReceiveListener listener,
        SessionRegistry registry, Offer offer, Dictionary<string, string> topNames, long createdAt)
    {
        _peer = peer; _control = control; _store = store; _listener = listener; _registry = registry;
        _offer = offer; _topNames = topNames; _createdAt = createdAt;
        _files = offer.Items.Select(item =>
        {
            var segs = PathRules.Sanitize(item.Path)!;
            if (topNames.TryGetValue(segs[0], out var top)) segs[0] = top;
            return new FileState(this, item.Index, segs, item.Size, Blocks.Count(item.Size, offer.BlockSize));
        }).ToList();
    }

    private sealed class FileState(ReceiveSession s, int index, List<string> segments, long size, int blockCount)
    {
        public readonly int Index = index;
        public readonly List<string> Segments = segments;
        public readonly long Size = size;
        public readonly int BlockCount = blockCount;
        public readonly byte[]?[] Hashes = new byte[]?[blockCount];
        public int Verified;
        public FileEnd? End;
        public bool Done;
        public bool Committed;
        private IPartialFile? _partial;

        public IPartialFile Partial()
        {
            lock (this)
            {
                if (_partial != null) return _partial;
                if (s.Finished && !Done) throw new IOException("transfer ended");
                return _partial = s._store.OpenPartial(s._peer.Id, s.TransferId, Index, Segments, Size);
            }
        }

        public IPartialFile? OpenPartialOrNull() { lock (this) return _partial; }

        public bool MarkVerified(int block, byte[] hash)
        {
            lock (this)
            {
                if (Hashes[block] != null) return false;
                Hashes[block] = hash;
                Verified++;
                return true;
            }
        }

        public void ClosePartial() { lock (this) { try { _partial?.Dispose(); } catch { } _partial = null; } }
    }

    private FileState File(int index) =>
        index >= 0 && index < _files.Count ? _files[index] : throw new ProtocolException(ErrorCodes.BadFrame, $"no file {index}");

    private void Run(long alreadyVerified)
    {
        _registry.Put(this);
        _lanes.Add(_control);
        var accept = new Accept(TransferId, _laneToken, ProtocolConstants.MaxLanes, _files.Select(f =>
        {
            if (f.Committed) return new FileBlocks(f.Index, [], [], true);
            var missing = Enumerable.Range(0, f.BlockCount).Where(b => f.Hashes[b] == null);
            var have = Enumerable.Range(0, f.BlockCount).Where(b => f.Hashes[b] != null).Select(b => new HaveBlock(b, Hex.Encode(f.Hashes[b]!))).ToList();
            return new FileBlocks(f.Index, Blocks.ToRanges(missing), have);
        }).ToList());
        _control.Send(accept);
        _listener.OnStarted(_peer, _offer, alreadyVerified);
        Interlocked.Exchange(ref _verifiedBytes, alreadyVerified);
        try
        {
            RunLane(_control, isControl: true);
            if (!Finished) Fail("connection lost", resumable: true);
        }
        catch (ProtocolException e) when (!Finished)
        {
            _control.SendError(e.Code, e.Message);
            Fail(e.Message, resumable: e.Code != ErrorCodes.DiskFull);
        }
        catch (IOException e) when (!Finished)
        {
            Fail(IsDiskFull(e) ? ErrorCodes.DiskFull : "connection lost", resumable: true);
        }
        catch (Exception e) when (!Finished)
        {
            _control.SendError(ErrorCodes.Internal, e.Message);
            Fail(e.Message, resumable: true);
        }
        catch { }
        finally { _registry.Remove(this); }
    }

    /// <summary>Called by the server for a join on a new connection. Blocks until the lane closes.</summary>
    public void AddLane(Connection c, string token)
    {
        if (!CryptographicOperations.FixedTimeEquals(System.Text.Encoding.UTF8.GetBytes(token), System.Text.Encoding.UTF8.GetBytes(_laneToken)) || Finished)
        {
            c.Dispose(); return;
        }
        _lanes.Add(c);
        try { RunLane(c, isControl: false); }
        catch (IOException e) when (!Finished && !IsDiskFull(e))
        {
            // A dropped data lane: the control lane decides (cancel, or end of stream means resumable).
        }
        catch (Exception e) when (!Finished)
        {
            if (e is ProtocolException pe) _control.SendError(pe.Code, pe.Message);
            Fail(e is IOException io && IsDiskFull(io) ? ErrorCodes.DiskFull : "lane failed: " + e.Message, resumable: true);
        }
        catch { }
        finally { c.Dispose(); }
    }

    private sealed class LaneBlock(int file, int block, long end, long next)
    {
        public readonly int File = file;
        public readonly int Block = block;
        public readonly long End = end;
        public long Next = next;
        public readonly IncrementalHash Md = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
    }

    private void RunLane(Connection conn, bool isControl)
    {
        LaneBlock? cur = null;
        while (!Finished)
        {
            var frame = conn.Reader.Read();
            if (frame == null) return;
            switch (frame)
            {
                case Frame.Data d:
                {
                    var f = File(d.FileIndex);
                    if (f.Committed) throw new ProtocolException(ErrorCodes.BadFrame, "data for finished file");
                    LaneBlock lb;
                    if (cur != null && cur.File == d.FileIndex && cur.Next == d.Offset) lb = cur;
                    else
                    {
                        if (d.Offset % _offer.BlockSize != 0) throw new ProtocolException(ErrorCodes.BadFrame, "data not at block start");
                        var block = (int)(d.Offset / _offer.BlockSize);
                        if (block >= f.BlockCount) throw new ProtocolException(ErrorCodes.BadFrame, "block out of range");
                        lb = new LaneBlock(f.Index, block, d.Offset + Blocks.Length(f.Size, block, _offer.BlockSize), d.Offset);
                    }
                    if (d.Offset + d.Length > lb.End) throw new ProtocolException(ErrorCodes.BadFrame, "data past block end");
                    f.Partial().Write(d.Offset, d.Buffer, 0, d.Length);
                    lb.Md.AppendData(d.Buffer, 0, d.Length);
                    lb.Next += d.Length;
                    cur = lb;
                    break;
                }
                case Frame.Control c:
                    switch (MessageCodec.Decode(c.Json))
                    {
                        case BlockEnd m:
                        {
                            var lb = cur;
                            cur = null;
                            var f = File(m.Index);
                            if (lb == null || lb.File != m.Index || lb.Block != m.Block || lb.Next != lb.End)
                                throw new ProtocolException(ErrorCodes.BadFrame, "block_end without its data");
                            var got = lb.Md.GetHashAndReset();
                            if (CryptographicOperations.FixedTimeEquals(got, Hex.Decode(m.Sha256)))
                            {
                                if (f.MarkVerified(m.Block, got))
                                {
                                    var total = Interlocked.Add(ref _verifiedBytes, Blocks.Length(f.Size, m.Block, _offer.BlockSize));
                                    _listener.OnProgress(TransferId, total, _offer.TotalSize);
                                    if (Interlocked.Increment(ref _sinceCheckpoint) >= CheckpointBlocks) Checkpoint();
                                }
                                TryComplete(f);
                            }
                            else _control.Send(new BlockNack(m.Index, m.Block));
                            break;
                        }
                        case FileEnd m:
                        {
                            var f = File(m.Index);
                            lock (f) f.End = m;
                            TryComplete(f);
                            break;
                        }
                        case TransferDone:
                            if (!isControl) throw new ProtocolException(ErrorCodes.BadFrame, "transfer_done on data lane");
                            if (!_files.All(x => x.Committed)) throw new ProtocolException(ErrorCodes.BadFrame, "transfer_done before all files verified");
                            Finish();
                            _listener.OnComplete(TransferId);
                            return;
                        case NearbyNest.Core.Protocol.Cancel:
                            Cancelled("cancelled by sender");
                            return;
                        case Ping p: conn.Send(new Pong(p.T)); break;
                        case Pong: break;
                        case ErrorMessage e:
                            Fail($"sender error: {e.Code} {e.Message}", resumable: true);
                            return;
                        case var other:
                            throw new ProtocolException(ErrorCodes.BadFrame, $"unexpected {other.GetType().Name}");
                    }
                    break;
            }
        }
    }

    private void TryComplete(FileState f)
    {
        string location, hash;
        lock (f)
        {
            if (f.End is not { } end || f.Done || f.Verified < f.BlockCount) return;
            f.Done = true;
            var p = f.Partial();
            p.Sync();
            hash = Blocks.FileHash(f.Hashes.Select(h => h!), f.Size);
            if (end.Size != f.Size || hash != end.FileHash)
            {
                p.Discard();
                _control.Send(new FileAck(f.Index, false, "hash_mismatch"));
                throw new ProtocolException(ErrorCodes.BadFrame, $"file {f.Index} hash mismatch");
            }
            location = p.Commit();
            f.Committed = true;
            f.ClosePartial();
        }
        // Outside the file lock: Checkpoint takes every file's lock in turn.
        Checkpoint();
        _control.Send(new FileAck(f.Index, true));
        _listener.OnFileReceived(TransferId, f.Index, location, hash);
    }

    /// <summary>Flushes partial files, then records which blocks are safely on disk.</summary>
    private void Checkpoint()
    {
        lock (_checkpointLock)
        {
            Interlocked.Exchange(ref _sinceCheckpoint, 0);
            var snapshot = new Dictionary<int, Dictionary<int, string>>();
            foreach (var f in _files)
            {
                lock (f)
                {
                    var m = new Dictionary<int, string>();
                    for (int b = 0; b < f.BlockCount; b++) if (f.Hashes[b] is { } h) m[b] = Hex.Encode(h);
                    if (m.Count > 0) snapshot[f.Index] = m;
                }
            }
            var committed = _files.Where(f => f.Committed).Select(f => f.Index).ToHashSet();
            foreach (var f in _files) try { f.OpenPartialOrNull()?.Sync(); } catch { }
            _store.SaveResume(new ResumeState(_peer.Id, TransferId, _offer, _topNames, snapshot, committed, _createdAt));
        }
    }

    private void Finish()
    {
        if (Interlocked.Exchange(ref _finished, 1) != 0) return;
        _store.DeleteResume(_peer.Id, TransferId);
        foreach (var f in _files) f.ClosePartial();
        foreach (var l in _lanes) l.Dispose();
    }

    private void Fail(string reason, bool resumable)
    {
        if (Interlocked.Exchange(ref _finished, 1) != 0) return;
        if (resumable) try { Checkpoint(); } catch { }
        foreach (var l in _lanes) l.Dispose();
        foreach (var f in _files) f.ClosePartial();
        if (!resumable) DiscardAll();
        _listener.OnFailed(TransferId, reason, resumable);
    }

    private void Cancelled(string reason)
    {
        if (Interlocked.Exchange(ref _finished, 1) != 0) return;
        foreach (var l in _lanes) l.Dispose();
        DiscardAll();
        _listener.OnFailed(TransferId, reason, false);
    }

    private void DiscardAll()
    {
        foreach (var f in _files.Where(f => !f.Committed))
        {
            try { (f.OpenPartialOrNull() ?? _store.OpenPartial(_peer.Id, TransferId, f.Index, f.Segments, f.Size)).Discard(); } catch { }
            f.ClosePartial();
        }
        try { _store.DeleteResume(_peer.Id, TransferId); } catch { }
    }

    /// <summary>Ends a session whose sender has reconnected to resume it; verified blocks are kept.</summary>
    private void Supersede()
    {
        Fail("connection lost", resumable: true);
        try { _control.Dispose(); } catch { }
    }

    /// <summary>Cancels from this side (user pressed Cancel).</summary>
    public void Cancel()
    {
        try { _control.Send(new NearbyNest.Core.Protocol.Cancel(TransferId, "user")); } catch { }
        Cancelled("cancelled");
    }

    public static bool IsDiskFull(IOException e)
    {
        const int ERROR_DISK_FULL = 0x70, ERROR_HANDLE_DISK_FULL = 0x27;
        var code = e.HResult & 0xFFFF;
        var m = e.Message.ToLowerInvariant();
        return code == ERROR_DISK_FULL || code == ERROR_HANDLE_DISK_FULL || m.Contains("no space") || m.Contains("disk full") || m.Contains("not enough space");
    }

    /// <summary>Returns a decline reason, or null if the offer is acceptable.</summary>
    public static string? Validate(Offer offer)
    {
        if (offer.Kind == Offer.KindText)
            return offer.Text != null && System.Text.Encoding.UTF8.GetByteCount(offer.Text) <= ProtocolConstants.MaxTextBytes ? null : Decline.TooLarge;
        if (offer.Kind != Offer.KindFiles) return "bad_offer";
        if (offer.Items is not { Count: > 0 } || offer.Items.Count > ProtocolConstants.MaxItems) return Decline.TooLarge;
        if (offer.BlockSize != ProtocolConstants.BlockSize) return "bad_offer";
        if (offer.TotalCount != offer.Items.Count) return "bad_offer";
        long total = 0;
        var seen = new HashSet<string>();
        for (int i = 0; i < offer.Items.Count; i++)
        {
            var item = offer.Items[i];
            if (item.Index != i || item.Size < 0 || item.Path is null) return "bad_offer";
            var segs = PathRules.Sanitize(item.Path);
            if (segs == null) return "bad_path";
            if (!seen.Add(string.Join("/", segs).ToLowerInvariant())) return "bad_path";
            total += item.Size;
        }
        return total != offer.TotalSize ? "bad_offer" : null;
    }

    /// <summary>Handles a fresh offer. Blocks until the transfer ends.</summary>
    public static void HandleOffer(TrustedDevice peer, Connection conn, Offer offer, IReceiveStore store, IReceiveListener listener, SessionRegistry registry)
    {
        if (Validate(offer) is { } bad) { conn.Send(new Decline(offer.TransferId, bad)); return; }
        if (!listener.OnOffer(peer, offer)) { conn.Send(new Decline(offer.TransferId, Decline.User)); return; }
        if (offer.Kind == Offer.KindText)
        {
            listener.OnText(peer, offer.Text!);
            conn.Send(new Accept(offer.TransferId, "", 0, []));
            return;
        }
        if (store.FreeBytes() < offer.TotalSize) { conn.Send(new Decline(offer.TransferId, Decline.DiskFull)); return; }
        var tops = new Dictionary<string, string>();
        var used = new HashSet<string>();
        foreach (var item in offer.Items)
        {
            var top = PathRules.Sanitize(item.Path)![0];
            if (tops.ContainsKey(top)) continue;
            var name = PathRules.Unique(top, n => store.TopLevelExists(n) || used.Contains(n.ToLowerInvariant()));
            tops[top] = name;
            used.Add(name.ToLowerInvariant());
        }
        new ReceiveSession(peer, conn, store, listener, registry, offer, tops, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()).Run(0);
    }

    /// <summary>Handles resume: answers with the blocks still missing, without asking the user again.</summary>
    public static void HandleResume(TrustedDevice peer, Connection conn, string transferId, IReceiveStore store, IReceiveListener listener, SessionRegistry registry)
    {
        // The sender only resumes after its old connection broke. If this side has not noticed yet,
        // end the old session now (keeping its verified blocks) instead of refusing the resume.
        if (registry.Get(transferId) is { } old && old._peer.Id == peer.Id)
        {
            old.Supersede();
            registry.WaitGone(transferId, 5000);
        }
        var state = store.LoadResume(peer.Id, transferId);
        if (state == null || registry.Get(transferId) != null) { conn.Send(new Decline(transferId, Decline.UnknownTransfer)); return; }
        var s = new ReceiveSession(peer, conn, store, listener, registry, state.Offer, state.TopNames, state.CreatedAt);
        long have = 0;
        var buf = new byte[state.Offer.BlockSize];
        foreach (var f in s._files)
        {
            if (state.Committed.Contains(f.Index)) { f.Committed = true; f.Done = true; have += f.Size; continue; }
            if (!state.Verified.TryGetValue(f.Index, out var blocks)) continue;
            foreach (var (b, hex) in blocks)
            {
                if (b >= f.BlockCount) continue;
                var len = Blocks.Length(f.Size, b, state.Offer.BlockSize);
                var p = f.Partial();
                int read = 0;
                while (read < len)
                {
                    int n = p.Read(Blocks.Start(b, state.Offer.BlockSize) + read, buf, read, len - read);
                    if (n <= 0) break;
                    read += n;
                }
                if (read != len) continue;
                var h = Blocks.BlockHash(buf, 0, len);
                if (Hex.Encode(h) == hex) { f.MarkVerified(b, h); have += len; }
            }
        }
        if (store.FreeBytes() < state.Offer.TotalSize - have) { conn.Send(new Decline(transferId, Decline.DiskFull)); return; }
        s.Run(have);
    }
}
