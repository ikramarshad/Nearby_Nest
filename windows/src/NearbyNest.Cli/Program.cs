// Command-line peer used by the cross-language interop tests (tools/interop).
using NearbyNest.Core.Net;
using NearbyNest.Core.Protocol;
using NearbyNest.Core.Transfer;

if (args.Length == 0) { Console.Error.WriteLine("usage: serve|pair|send|text --state DIR ..."); return 2; }
var cmd = args[0];
var opts = new Dictionary<string, string>();
var rest = new List<string>();
for (int i = 1; i < args.Length;)
{
    if (args[i].StartsWith("--")) { opts[args[i][2..]] = i + 1 < args.Length ? args[i + 1] : ""; i += 2; }
    else rest.Add(args[i++]);
}
var state = opts["state"];
var identity = DeviceIdentity.LoadOrCreate(state, opts.GetValueOrDefault("name", "dotnet-cli"));
var trust = new FileTrustStore(Path.Combine(state, "trust.json"));
var outLock = new object();
void Out(string line) { lock (outLock) { Console.WriteLine(line); Console.Out.Flush(); } }

switch (cmd)
{
    case "serve":
    {
        var inbox = Directory.CreateDirectory(opts["inbox"]).FullName;
        var server = new NestServer(identity, trust, new FileSystemStore(inbox), new ServeListener(state, Out), int.Parse(opts.GetValueOrDefault("port", "0"))).Start();
        Out($"READY {server.Port} {identity.Id}");
        Thread.Sleep(Timeout.Infinite);
        return 0;
    }
    case "pair":
    {
        var pinFile = opts["pin-file"];
        var d = new NestClient(identity, trust).Pair(opts["host"], int.Parse(opts["port"]), () =>
        {
            for (int i = 0; i < 100; i++) { if (File.Exists(pinFile)) return File.ReadAllText(pinFile).Trim(); Thread.Sleep(100); }
            return null;
        });
        Out($"PAIRED {d.Id}");
        return 0;
    }
    case "send":
    {
        var items = FileSendItem.Collect(rest);
        long? dropAfter = opts.TryGetValue("drop-after", out var da) ? long.Parse(da) : null;
        var listener = new SendOut(items, dropAfter, Out);
        var tid = opts.GetValueOrDefault("resume") ?? opts.GetValueOrDefault("transfer-id");
        var s = new NestClient(identity, trust).NewSend(opts["host"], int.Parse(opts["port"]), opts["peer"], items, listener, tid);
        Out($"TRANSFER {s.TransferId}");
        s.Run(resume: opts.ContainsKey("resume"));
        return listener.Ok ? 0 : 1;
    }
    case "text":
    {
        var r = new NestClient(identity, trust).SendText(opts["host"], int.Parse(opts["port"]), opts["peer"], string.Join(" ", rest));
        Out(r == null ? "SENT" : $"DECLINED {r}");
        return 0;
    }
    default:
        Console.Error.WriteLine($"unknown command {cmd}");
        return 2;
}

sealed class ServeListener(string state, Action<string> outFn) : IServerListener
{
    public bool OnPairingRequest(Hello peer, string pin) { File.WriteAllText(Path.Combine(state, "pin.txt"), pin); outFn($"PIN {pin}"); return true; }
    public void OnPaired(TrustedDevice device) => outFn($"PAIRED {device.Id}");
    public bool OnOffer(TrustedDevice peer, Offer offer) => true;
    public void OnText(TrustedDevice peer, string text) => outFn($"TEXT {text}");
    public void OnFileReceived(string transferId, int index, string location, string fileHash) => outFn($"RECEIVED {fileHash} {location}");
    public void OnComplete(string transferId) => outFn($"COMPLETE {transferId}");
    public void OnFailed(string transferId, string reason, bool resumable) => outFn($"FAILED {transferId} resumable={resumable.ToString().ToLowerInvariant()} {reason}");
    public void OnError(string message) => outFn($"ERROR {message}");
}

sealed class SendOut(List<FileSendItem> items, long? dropAfter, Action<string> outFn) : ISendListener
{
    private bool _dropped;
    public bool Ok;
    public void OnProgress(long sent, long total)
    {
        if (dropAfter is { } d && !_dropped && sent > d) { _dropped = true; throw new IOException("simulated drop"); }
    }
    public void OnFileDelivered(int index, string fileHash) => outFn($"DELIVERED {fileHash} {items[index].Path}");
    public void OnComplete() { Ok = true; outFn("COMPLETE"); }
    public void OnDeclined(string reason) => outFn($"DECLINED {reason}");
    public void OnFailed(string reason, bool resumable) => outFn($"FAILED resumable={resumable.ToString().ToLowerInvariant()} {reason}");
}
