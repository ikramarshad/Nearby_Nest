using System.Collections.Concurrent;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Discovery;

public sealed record NearbyDevice(string Id, string Name, string DeviceType, string Host, int Port, string FingerprintPrefix, int Protocol, DateTime LastSeen);

/// <summary>UDP beacon, one JSON object per datagram. Same fields as the Kotlin Beacon.</summary>
public sealed record Beacon(string Id, string Name, string T, int Port, string Fp, int Nn = 1, int V = ProtocolConstants.Version, bool Q = false)
{
    private static readonly JsonSerializerOptions Opts = new() { PropertyNamingPolicy = JsonNamingPolicy.CamelCase };
    public byte[] Encode() => JsonSerializer.SerializeToUtf8Bytes(this, Opts);
    public static Beacon? Decode(byte[] b, int len)
    {
        try
        {
            var x = JsonSerializer.Deserialize<Beacon>(b.AsSpan(0, len), Opts);
            return x is { Nn: 1, Id: not null, Name: not null } ? x : null;
        }
        catch { return null; }
    }

    public static Dictionary<string, string> Txt(string id, string deviceType, string fp) => new()
    {
        ["id"] = id, ["v"] = ProtocolConstants.Version.ToString(), ["t"] = deviceType, ["fp"] = fp[..Math.Min(16, fp.Length)],
    };
}

/// <summary>Merges devices from mDNS and UDP by ID and expires stale ones.</summary>
public sealed class DeviceTable(TimeSpan? expiry = null)
{
    private readonly TimeSpan _expiry = expiry ?? TimeSpan.FromMilliseconds(6500);
    private readonly ConcurrentDictionary<string, NearbyDevice> _map = new();

    public bool Seen(NearbyDevice d)
    {
        bool changed = !_map.TryGetValue(d.Id, out var old) || old.Host != d.Host || old.Port != d.Port || old.Name != d.Name;
        _map[d.Id] = d;
        return changed;
    }

    public bool Expire()
    {
        var now = DateTime.UtcNow;
        bool changed = false;
        foreach (var (id, d) in _map) if (now - d.LastSeen > _expiry && _map.TryRemove(id, out _)) changed = true;
        return changed;
    }

    public IReadOnlyList<NearbyDevice> List() => _map.Values.OrderBy(d => d.Name, StringComparer.OrdinalIgnoreCase).ToList();
}

/// <summary>UDP broadcast discovery: announces every 2 s and reports beacons from others. Run while the device list is visible.</summary>
public sealed class UdpDiscovery(Beacon me, Action<NearbyDevice> onDevice, int port = ProtocolConstants.BeaconPort) : IDisposable
{
    private UdpClient? _udp;
    private CancellationTokenSource? _cts;

    public void Start()
    {
        if (_udp != null) return;
        var u = new UdpClient(AddressFamily.InterNetwork);
        u.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        u.EnableBroadcast = true;
        u.Client.Bind(new IPEndPoint(IPAddress.Any, port));
        _udp = u;
        _cts = new CancellationTokenSource();
        var token = _cts.Token;
        _ = Task.Run(async () =>
        {
            while (!token.IsCancellationRequested)
            {
                UdpReceiveResult r;
                try { r = await u.ReceiveAsync(token); } catch { break; }
                var b = Beacon.Decode(r.Buffer, r.Buffer.Length);
                if (b == null || b.Id == me.Id) continue;
                onDevice(new NearbyDevice(b.Id, b.Name, b.T, r.RemoteEndPoint.Address.ToString(), b.Port, b.Fp, b.V, DateTime.UtcNow));
                if (b.Q) Send(me with { Q = false });
            }
        }, token);
        _ = Task.Run(async () =>
        {
            bool first = true;
            while (!token.IsCancellationRequested)
            {
                Send(me with { Q = first });
                first = false;
                try { await Task.Delay(2000, token); } catch { break; }
            }
        }, token);
    }

    private void Send(Beacon b)
    {
        var u = _udp;
        if (u == null) return;
        var data = b.Encode();
        foreach (var addr in BroadcastAddresses())
            try { u.Send(data, data.Length, new IPEndPoint(addr, port)); } catch { }
    }

    public static List<IPAddress> BroadcastAddresses()
    {
        var result = new List<IPAddress> { IPAddress.Broadcast };
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork || ua.IPv4Mask == null) continue;
                    var ip = ua.Address.GetAddressBytes();
                    var mask = ua.IPv4Mask.GetAddressBytes();
                    var bc = new byte[4];
                    for (int i = 0; i < 4; i++) bc[i] = (byte)(ip[i] | ~mask[i]);
                    var a = new IPAddress(bc);
                    if (!result.Contains(a)) result.Add(a);
                }
            }
        }
        catch { }
        return result;
    }

    public void Dispose()
    {
        _cts?.Cancel();
        _udp?.Dispose();
        _udp = null;
    }
}
