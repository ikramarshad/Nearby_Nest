using System.Collections.Concurrent;
using NearbyNest.Core.Crypto;
using NearbyNest.Core.Net;
using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Transfer;

public interface ISendListener
{
    void OnWaitingForAccept() { }
    void OnAccepted(long alreadyDeliveredBytes) { }
    /// <summary>Bytes written to the network so far (not yet confirmed).</summary>
    void OnProgress(long sentBytes, long totalBytes) { }
    /// <summary>The receiver verified and saved this file. Only now should the UI call it delivered.</summary>
    void OnFileDelivered(int index, string fileHash) { }
    void OnComplete() { }
    void OnDeclined(string reason) { }
    void OnFailed(string reason, bool resumable) { }
}

public sealed class SendFailure(string reason, bool resumable) : Exception(reason)
{
    public string Reason { get; } = reason;
    public bool Resumable { get; } = resumable;
}

/// <summary>Sends files to one receiver. [connector] returns a new trusted connection. Run blocks until the end.</summary>
public sealed class SendSession
{
    private sealed record Job(int File, int Block);

    private sealed class FileSend(int index, ISendItem item)
    {
        public readonly int Index = index;
        public readonly ISendItem Item = item;
        public readonly int BlockCount = Blocks.Count(item.Size);
        public byte[]?[] Hashes = [];
        public ConcurrentDictionary<int, bool> SentOnce = new();
        public int ToSend;
        public volatile bool Delivered;
        public int FileEndSent;

        public void MaybeSendFileEnd(Connection control)
        {
            if (SentOnce.Count < ToSend) return;
            if (Interlocked.Exchange(ref FileEndSent, 1) != 0) return;
            string hash;
            lock (this) hash = Blocks.FileHash(Hashes.Select(h => h!), Item.Size);
            control.Send(new FileEnd(Index, Item.Size, hash));
        }
    }

    private readonly IReadOnlyList<ISendItem> _items;
    private readonly Func<Connection> _connector;
    private readonly ISendListener _listener;
    private readonly int _maxLanes;
    private readonly BlockingCollection<Job> _queue = new(new ConcurrentQueue<Job>());
    private readonly ConcurrentDictionary<long, int> _retries = new();
    private readonly ConcurrentBag<Connection> _lanes = [];
    private int _stop;
    private readonly ManualResetEventSlim _ended = new(true);
    private long _sentBytes;
    private volatile SendFailure? _failure;
    private volatile Connection? _control;
    private List<FileSend> _files = [];

    public string TransferId { get; }
    public Offer Offer { get; }

    public SendSession(IReadOnlyList<ISendItem> items, Func<Connection> connector, ISendListener listener, string? transferId = null, int maxLanes = ProtocolConstants.MaxLanes)
    {
        _items = items; _connector = connector; _listener = listener; _maxLanes = maxLanes;
        TransferId = transferId ?? Guid.NewGuid().ToString();
        Offer = new Offer(TransferId, Offer.KindFiles,
            items.Select((it, i) => new OfferItem(i, it.Path, it.Size, it.Mtime)).ToList(),
            items.Sum(i => i.Size), items.Count);
    }

    private bool Stopped => Volatile.Read(ref _stop) != 0;

    /// <summary>Runs the transfer. With resume = true it asks the receiver to continue a broken transfer.</summary>
    public void Run(bool resume = false)
    {
        _ended.Reset();
        Volatile.Write(ref _stop, 0);
        _failure = null;
        while (_queue.TryTake(out _)) { }
        _retries.Clear(); _lanes.Clear(); Interlocked.Exchange(ref _sentBytes, 0);
        _files = _items.Select((it, i) => new FileSend(i, it)).ToList();
        foreach (var f in _files) f.Hashes = new byte[]?[f.BlockCount];
        var workers = new List<Thread>();
        try
        {
            var c = _connector();
            _control = c;
            _lanes.Add(c);
            c.StartPings();
            c.Send(resume ? new Resume(TransferId) : Offer);
            _listener.OnWaitingForAccept();
            var reply = c.Receive();
            if (reply is Decline d)
            {
                c.Dispose();
                if (resume && d.Reason == Decline.UnknownTransfer) throw new SendFailure("receiver has no partial data; send again", false);
                _listener.OnDeclined(d.Reason);
                return;
            }
            var accept = reply as Accept ?? throw new ProtocolException(ErrorCodes.BadFrame, "expected accept");
            var already = Plan(accept);
            _listener.OnAccepted(already);
            foreach (var f in _files.Where(f => !f.Delivered && f.ToSend == 0)) f.MaybeSendFileEnd(c);

            var remaining = Offer.TotalSize - already;
            int laneCount = _queue.Count == 0 || remaining < ProtocolConstants.MultiLaneThreshold
                ? 1 : Math.Max(1, Math.Min(Math.Min(_maxLanes, accept.Lanes), _queue.Count));
            workers.Add(Worker(c));
            for (int i = 1; i < laneCount; i++)
            {
                var lane = _connector();
                lane.Send(new Join(TransferId, accept.LaneToken));
                _lanes.Add(lane);
                workers.Add(Worker(lane));
            }
            workers.ForEach(w => w.Start());
            ReadControl(c);
        }
        catch (SendFailure e) { _failure ??= e; }
        catch (ProtocolException e)
        {
            _failure ??= new SendFailure(Describe(e), e.Code != ErrorCodes.IncompatibleVersion && e.Code != ErrorCodes.NotPaired && e.Code != ErrorCodes.IdentityChanged);
        }
        catch (Exception e)
        {
            _failure ??= new SendFailure(Stopped ? "cancelled" : "connection lost: " + e.Message, !Stopped);
        }
        finally
        {
            _ended.Set();
            Volatile.Write(ref _stop, 1);
            foreach (var l in _lanes) l.Dispose();
            foreach (var w in workers) if (w.ThreadState != ThreadState.Unstarted) w.Join(5000);
        }
        if (_failure is { } f2) _listener.OnFailed(f2.Reason, f2.Resumable);
        else _listener.OnComplete();
    }

    private static string Describe(ProtocolException e) => e.Code switch
    {
        ErrorCodes.DiskFull => "receiver is out of storage",
        ErrorCodes.NotPaired => "not paired with this device",
        _ => e.Message,
    };

    private long Plan(Accept accept)
    {
        long already = 0;
        var buf = new byte[Offer.BlockSize];
        foreach (var fb in accept.Files)
        {
            var f = fb.Index >= 0 && fb.Index < _files.Count ? _files[fb.Index] : throw new ProtocolException(ErrorCodes.BadFrame, "accept names unknown file");
            if (fb.Done) { f.Delivered = true; already += f.Item.Size; continue; }
            if (fb.HaveOrEmpty.Count > 0)
            {
                using var r = f.Item.Open();
                foreach (var h in fb.HaveOrEmpty)
                {
                    if (h.Block < 0 || h.Block >= f.BlockCount) throw new ProtocolException(ErrorCodes.BadFrame, "bad block");
                    var len = Blocks.Length(f.Item.Size, h.Block);
                    ReadFully(r, Blocks.Start(h.Block), buf, len);
                    var mine = Blocks.BlockHash(buf, 0, len);
                    if (Hex.Encode(mine) != h.Sha256) throw new SendFailure("a file changed since the transfer started; send again", false);
                    f.Hashes[h.Block] = mine;
                    already += len;
                }
            }
            var missing = Blocks.FromRanges(fb.MissingOrEmpty, f.BlockCount);
            f.ToSend = missing.Count;
            foreach (var b in missing) _queue.Add(new Job(f.Index, b));
        }
        if (accept.Files.Count != _files.Count) throw new ProtocolException(ErrorCodes.BadFrame, "accept does not list every file");
        Interlocked.Exchange(ref _sentBytes, already);
        return already;
    }

    private static void ReadFully(IRandomReader r, long pos, byte[] buf, int len)
    {
        int n = 0;
        while (n < len)
        {
            int k = r.Read(pos + n, buf, n, len - n);
            if (k <= 0) throw new SendFailure("a file got shorter while sending; send again", false);
            n += k;
        }
    }

    private Thread Worker(Connection lane) => new(() =>
    {
        var buf = new byte[Offer.BlockSize];
        int openIndex = -1;
        IRandomReader? reader = null;
        try
        {
            while (!Stopped)
            {
                if (!_queue.TryTake(out var job, 200)) continue;
                var f = _files[job.File];
                if (openIndex != job.File)
                {
                    reader?.Dispose();
                    reader = f.Item.Open();
                    openIndex = job.File;
                }
                var start = Blocks.Start(job.Block);
                var len = Blocks.Length(f.Item.Size, job.Block);
                ReadFully(reader!, start, buf, len);
                var hash = Blocks.BlockHash(buf, 0, len);
                lock (f)
                {
                    if (f.Hashes[job.Block] is { } prev && !prev.AsSpan().SequenceEqual(hash))
                        throw new SendFailure("a file changed while sending; send again", false);
                    f.Hashes[job.Block] = hash;
                }
                for (int off = 0; off < len;)
                {
                    int n = Math.Min(ProtocolConstants.FrameChunk, len - off);
                    lane.Writer.WriteData(job.File, start + off, buf, off, n);
                    off += n;
                    _listener.OnProgress(Interlocked.Add(ref _sentBytes, n), Offer.TotalSize);
                }
                lane.Send(new BlockEnd(job.File, job.Block, Hex.Encode(hash)));
                f.SentOnce[job.Block] = true;
                f.MaybeSendFileEnd(_control!);
            }
        }
        catch (SendFailure e) { Abort(e); }
        catch (Exception e) { if (!Stopped) Abort(new SendFailure("connection lost: " + e.Message, true)); }
        finally { reader?.Dispose(); }
    }) { IsBackground = true, Name = "nn-send-lane" };

    private void Abort(SendFailure f)
    {
        _failure ??= f;
        if (Interlocked.Exchange(ref _stop, 1) == 0)
        {
            if (!f.Resumable) try { _control?.Send(new NearbyNest.Core.Protocol.Cancel(TransferId, f.Reason)); } catch { }
            foreach (var l in _lanes) l.Dispose();
        }
    }

    private void ReadControl(Connection c)
    {
        while (!Stopped)
        {
            switch (c.Receive())
            {
                case FileAck m:
                {
                    var f = m.Index >= 0 && m.Index < _files.Count ? _files[m.Index] : throw new ProtocolException(ErrorCodes.BadFrame, "ack for unknown file");
                    if (!m.Ok) throw new SendFailure($"receiver could not verify {f.Item.Path}: {m.Reason}", false);
                    if (!f.Delivered)
                    {
                        f.Delivered = true;
                        string hash;
                        lock (f) hash = Blocks.FileHash(f.Hashes.Select(h => h!), f.Item.Size);
                        _listener.OnFileDelivered(m.Index, hash);
                    }
                    if (_files.All(x => x.Delivered))
                    {
                        c.Send(new TransferDone(TransferId));
                        Volatile.Write(ref _stop, 1);
                        return;
                    }
                    break;
                }
                case BlockNack m:
                {
                    long key = ((long)m.Index << 32) | (uint)m.Block;
                    int n = _retries.AddOrUpdate(key, 1, (_, v) => v + 1);
                    if (n > ProtocolConstants.BlockMaxRetries) throw new SendFailure("block kept failing its check; network may be corrupting data", true);
                    if (m.Index < 0 || m.Index >= _files.Count) throw new ProtocolException(ErrorCodes.BadFrame, "nack for unknown file");
                    _queue.Add(new Job(m.Index, m.Block));
                    break;
                }
                case NearbyNest.Core.Protocol.Cancel:
                    throw new SendFailure("cancelled by receiver", false);
                case var other:
                    throw new ProtocolException(ErrorCodes.BadFrame, $"unexpected {other.GetType().Name}");
            }
        }
    }

    /// <summary>Cancels from this side. The receiver deletes partial files.</summary>
    public void Cancel()
    {
        _failure ??= new SendFailure("cancelled", false);
        var control = _control;
        if (Interlocked.Exchange(ref _stop, 1) == 0)
            try { control?.Send(new NearbyNest.Core.Protocol.Cancel(TransferId, "user")); } catch { }
        foreach (var l in _lanes) if (!ReferenceEquals(l, control)) l.Dispose();
        // Let the receiver read the cancel and close first: closing now could reset the connection
        // and drop the message, and the receiver would keep the partial files for a resume.
        _ended.Wait(2000);
        foreach (var l in _lanes) l.Dispose();
    }

    /// <summary>Sends a text snippet. Returns null on success, or the decline reason.</summary>
    public static string? SendText(Connection conn, string text)
    {
        using (conn)
        {
            conn.Send(new Offer(Guid.NewGuid().ToString(), Offer.KindText, [], Text: text));
            return conn.Receive() switch
            {
                Accept => null,
                Decline d => d.Reason,
                var r => throw new ProtocolException(ErrorCodes.BadFrame, $"unexpected {r.GetType().Name}"),
            };
        }
    }
}
