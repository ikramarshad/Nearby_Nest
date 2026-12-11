using System.Collections.Concurrent;
using System.Security.Cryptography;
using NearbyNest.Core.Net;
using NearbyNest.Core.Protocol;
using NearbyNest.Core.Transfer;
using Xunit;

namespace NearbyNest.Core.Tests;

public sealed class EndToEndTests : IDisposable
{
    private readonly string _tmp = Directory.CreateTempSubdirectory("nn-e2e").FullName;
    private readonly List<Device> _devices = [];

    public void Dispose()
    {
        foreach (var d in _devices) d.Server.Dispose();
        try { Directory.Delete(_tmp, true); } catch { }
    }

    private sealed class Device : IServerListener
    {
        public readonly DeviceIdentity Identity;
        public readonly MemoryTrustStore Trust = new();
        public readonly string Inbox;
        public readonly NestServer Server;
        public readonly NestClient Client;
        public bool AcceptOffers = true;
        public volatile string? ShownPin;
        public readonly ConcurrentQueue<string> Texts = new();
        public readonly ManualResetEventSlim Completed = new();
        public readonly ManualResetEventSlim Failed = new();

        public Device(string root, string name)
        {
            Identity = DeviceIdentity.CreateNew(name);
            Inbox = Directory.CreateDirectory(Path.Combine(root, name + "-inbox")).FullName;
            Server = new NestServer(Identity, Trust, new FileSystemStore(Inbox), this, 0).Start();
            Client = new NestClient(Identity, Trust);
        }

        public bool OnPairingRequest(Hello peer, string pin) { ShownPin = pin; return true; }
        public bool OnOffer(TrustedDevice peer, Offer offer) => AcceptOffers;
        public void OnText(TrustedDevice peer, string text) => Texts.Enqueue(text);
        public void OnComplete(string transferId) => Completed.Set();
        public void OnFailed(string transferId, string reason, bool resumable) => Failed.Set();
    }

    private Device NewDevice(string name) { var d = new Device(_tmp, name); _devices.Add(d); return d; }

    private static void Pair(Device a, Device b) => a.Client.Pair("127.0.0.1", b.Server.Port, () => b.ShownPin);

    private string RandomFile(string rel, long size)
    {
        var p = Path.Combine(_tmp, "src", rel);
        Directory.CreateDirectory(Path.GetDirectoryName(p)!);
        var r = new Random((int)(size % int.MaxValue));
        var buf = new byte[1 << 20];
        using var f = File.Create(p);
        for (long left = size; left > 0;)
        {
            r.NextBytes(buf);
            int n = (int)Math.Min(left, buf.Length);
            f.Write(buf, 0, n);
            left -= n;
        }
        return p;
    }

    private static string Sha(string p) { using var f = File.OpenRead(p); return Convert.ToHexString(SHA256.HashData(f)); }

    private class Recorder : ISendListener
    {
        public readonly ConcurrentBag<int> Delivered = [];
        public string? Failure; public bool Resumable; public string? Declined; public bool Complete;
        public long Accepted = -1; public long Sent;
        public Func<long, bool>? DropWhen;
        public void OnFileDelivered(int index, string fileHash) => Delivered.Add(index);
        public void OnComplete() => Complete = true;
        public void OnFailed(string reason, bool resumable) { Failure = reason; Resumable = resumable; }
        public void OnDeclined(string reason) => Declined = reason;
        public void OnAccepted(long already) => Accepted = already;
        public void OnProgress(long sentBytes, long totalBytes)
        {
            Sent = sentBytes;
            if (DropWhen?.Invoke(sentBytes) == true) { DropWhen = null; throw new IOException("simulated network drop"); }
        }
    }

    [Fact]
    public void PairingRejectsWrongPinThenWorks()
    {
        var a = NewDevice("a"); var b = NewDevice("b");
        var e = Assert.Throws<PairingException>(() => a.Client.Pair("127.0.0.1", b.Server.Port, () => b.ShownPin == "111111" ? "222222" : "111111"));
        Assert.Equal(PairingException.WrongPin, e.Reason);
        Assert.Null(a.Trust.ById(b.Identity.Id));
        Pair(a, b);
        Assert.Equal(b.Identity.Fingerprint, a.Trust.ById(b.Identity.Id)!.Fingerprint);
        // The responder saves the pairing just after sending its last message, so it can land a moment after Pair returns.
        Assert.True(SpinWait.SpinUntil(() => b.Trust.ById(a.Identity.Id) != null, 5000));
        Assert.Equal(a.Identity.Fingerprint, b.Trust.ById(a.Identity.Id)!.Fingerprint);
    }

    [Fact]
    public void UnpairedCannotSend()
    {
        var a = NewDevice("a"); var b = NewDevice("b");
        var e = Assert.Throws<ProtocolException>(() => a.Client.ConnectTrusted("127.0.0.1", b.Server.Port, b.Identity.Id));
        Assert.Equal(ErrorCodes.NotPaired, e.Code);
        a.Trust.Put(new TrustedDevice(b.Identity.Id, "b", "pc", b.Identity.Fingerprint));
        var rec = new Recorder();
        a.Client.NewSend("127.0.0.1", b.Server.Port, b.Identity.Id, FileSendItem.Collect([RandomFile("x.bin", 10)]), rec).Run();
        Assert.Contains("not paired", rec.Failure);
        Assert.Empty(Directory.GetFiles(b.Inbox));
    }

    [Fact]
    public void SendsFoldersBigAndEmptyFilesExactly()
    {
        var a = NewDevice("a"); var b = NewDevice("b");
        Pair(a, b);
        RandomFile("Album/one.jpg", 3_000_001);
        var two = RandomFile("Album/sub/two.raw", 37L * 1024 * 1024 + 123);
        RandomFile("Album/empty.txt", 0);
        var single = RandomFile("notes.txt", 4L * 1024 * 1024);
        File.WriteAllText(Path.Combine(b.Inbox, "notes.txt"), "existing");
        var rec = new Recorder();
        a.Client.NewSend("127.0.0.1", b.Server.Port, b.Identity.Id, FileSendItem.Collect([Path.Combine(_tmp, "src", "Album"), single]), rec).Run();
        Assert.Null(rec.Failure);
        Assert.True(rec.Complete);
        Assert.Equal(4, rec.Delivered.Count);
        Assert.True(b.Completed.Wait(5000));
        Assert.Equal(Sha(two), Sha(Path.Combine(b.Inbox, "Album", "sub", "two.raw")));
        Assert.Equal(0, new FileInfo(Path.Combine(b.Inbox, "Album", "empty.txt")).Length);
        Assert.Equal("existing", File.ReadAllText(Path.Combine(b.Inbox, "notes.txt")));
        Assert.Equal(Sha(single), Sha(Path.Combine(b.Inbox, "notes (1).txt")));
    }

    [Fact]
    public void DeclineAndText()
    {
        var a = NewDevice("a"); var b = NewDevice("b");
        Pair(a, b);
        Assert.Null(a.Client.SendText("127.0.0.1", b.Server.Port, b.Identity.Id, "hello مرحبا"));
        Assert.True(b.Texts.TryDequeue(out var t));
        Assert.Equal("hello مرحبا", t);
        b.AcceptOffers = false;
        var rec = new Recorder();
        a.Client.NewSend("127.0.0.1", b.Server.Port, b.Identity.Id, FileSendItem.Collect([RandomFile("d.bin", 5)]), rec).Run();
        Assert.Equal("user", rec.Declined);
    }

    [Fact]
    public void ResumesAfterDropAndVerifies()
    {
        var a = NewDevice("a"); var b = NewDevice("b");
        Pair(a, b);
        var f = RandomFile("big.bin", 90L * 1024 * 1024 + 5);
        var items = FileSendItem.Collect([f]);
        var rec = new Recorder { DropWhen = s => s > 50L * 1024 * 1024 };
        var s1 = a.Client.NewSend("127.0.0.1", b.Server.Port, b.Identity.Id, items, rec);
        s1.Run();
        Assert.NotNull(rec.Failure);
        Assert.True(rec.Resumable, rec.Failure);
        Assert.True(b.Failed.Wait(10000));
        Assert.False(File.Exists(Path.Combine(b.Inbox, "big.bin")));
        var rec2 = new Recorder();
        a.Client.NewSend("127.0.0.1", b.Server.Port, b.Identity.Id, items, rec2, s1.TransferId).Run(resume: true);
        Assert.True(rec2.Complete, rec2.Failure);
        // How much was verified before the drop depends on socket buffer sizes; at least one block must be kept.
        Assert.True(rec2.Accepted >= 4L * 1024 * 1024, $"resume kept {rec2.Accepted} bytes");
        Assert.True(rec2.Sent - rec2.Accepted <= new FileInfo(f).Length - 4L * 1024 * 1024);
        Assert.Equal(Sha(f), Sha(Path.Combine(b.Inbox, "big.bin")));
    }

    [Fact]
    public void CancelRemovesPartials()
    {
        var a = NewDevice("a"); var b = NewDevice("b");
        Pair(a, b);
        var f = RandomFile("cancel.bin", 64L * 1024 * 1024);
        SendSession? s = null;
        var rec = new CancelRecorder(() => s!);
        s = a.Client.NewSend("127.0.0.1", b.Server.Port, b.Identity.Id, FileSendItem.Collect([f]), rec);
        s.Run();
        Assert.Equal("cancelled", rec.Failure);
        Assert.True(b.Failed.Wait(10000));
        // The receiver deletes partials after its lanes close, which on Windows can trail the failure callback.
        var parts = Path.Combine(b.Inbox, ".nearbynest", "partial");
        Assert.True(SpinWait.SpinUntil(() => Directory.GetFiles(parts).Length == 0, 5000), "partial files were not removed");
        Assert.False(File.Exists(Path.Combine(b.Inbox, "cancel.bin")));
    }

    private sealed class CancelRecorder(Func<SendSession> s) : Recorder, ISendListener
    {
        private int _done;
        void ISendListener.OnProgress(long sentBytes, long totalBytes)
        {
            if (sentBytes > 20L * 1024 * 1024 && Interlocked.Exchange(ref _done, 1) == 0) new Thread(() => s().Cancel()).Start();
        }
    }

    [Fact]
    public void RejectsPathTraversal()
    {
        var a = NewDevice("a"); var b = NewDevice("b");
        Pair(a, b);
        var f = RandomFile("evil.bin", 10);
        var rec = new Recorder();
        a.Client.NewSend("127.0.0.1", b.Server.Port, b.Identity.Id, [new FileSendItem("../../evil.bin", f)], rec).Run();
        Assert.Equal("bad_path", rec.Declined);
    }
}
