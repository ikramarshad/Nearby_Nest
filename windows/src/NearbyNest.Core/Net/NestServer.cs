using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using NearbyNest.Core.Protocol;
using NearbyNest.Core.Transfer;

namespace NearbyNest.Core.Net;

public interface IServerListener : IReceiveListener
{
    /// <summary>An unpaired device asks to pair. Show [pin] and return true, or return false to refuse.</summary>
    bool OnPairingRequest(Hello peer, string pin);
    void OnPaired(TrustedDevice device) { }
    void OnPairingFailed(Hello peer, string reason) { }
    void OnUnpairedByPeer(string deviceId) { }
    void OnError(string message) { }
}

/// <summary>Accepts connections, pairs new devices and receives transfers.</summary>
public sealed class NestServer : IDisposable
{
    private readonly DeviceIdentity _identity;
    private readonly ITrustStore _trust;
    private readonly IReceiveStore _store;
    private readonly IServerListener _listener;
    private readonly TcpListener _server;
    private readonly SessionRegistry _registry = new();
    private readonly ConcurrentDictionary<string, PinState> _pins = new();
    private volatile bool _running = true;

    public NestServer(DeviceIdentity identity, ITrustStore trust, IReceiveStore store, IServerListener listener, int requestedPort)
    {
        _identity = identity; _trust = trust; _store = store; _listener = listener;
        _server = Bind(requestedPort);
    }

    private static TcpListener Bind(int port)
    {
        try
        {
            var l = new TcpListener(IPAddress.IPv6Any, port);
            l.Server.DualMode = true;
            l.Start();
            return l;
        }
        catch (SocketException)
        {
            var l = new TcpListener(IPAddress.Any, port);
            try { l.Start(); return l; }
            catch (SocketException) { l = new TcpListener(IPAddress.Any, 0); l.Start(); return l; }
        }
    }

    public int Port => ((IPEndPoint)_server.LocalEndpoint).Port;

    public NestServer Start()
    {
        new Thread(() =>
        {
            while (_running)
            {
                Socket s;
                try { s = _server.AcceptSocket(); } catch { break; }
                new Thread(() => Handle(s)) { IsBackground = true, Name = "nn-conn" }.Start();
            }
        }) { IsBackground = true, Name = "nn-accept" }.Start();
        return this;
    }

    public ReceiveSession? Session(string transferId) => _registry.Get(transferId);

    private void Handle(Socket socket)
    {
        Connection? c = null;
        var remote = socket.RemoteEndPoint?.ToString();
        try
        {
            c = Tls.Accept(_identity, socket);
            var peer = c.Handshake(_identity.Hello());
            var known = _trust.ById(peer.Id);
            var trusted = known != null && known.Fingerprint == c.PeerFingerprint ? known : null;
            switch (c.Receive())
            {
                case PairRequest:
                    Pair(c, peer);
                    break;
                case Offer o:
                    if (trusted == null) { NotPaired(c); return; }
                    c.StartPings();
                    ReceiveSession.HandleOffer(trusted, c, o, _store, _listener, _registry);
                    break;
                case Resume r:
                    if (trusted == null) { NotPaired(c); return; }
                    c.StartPings();
                    ReceiveSession.HandleResume(trusted, c, r.TransferId, _store, _listener, _registry);
                    break;
                case Join j:
                    if (trusted == null) { NotPaired(c); return; }
                    _registry.Get(j.TransferId)?.AddLane(c, j.LaneToken);
                    break;
                case Unpair:
                    if (trusted != null)
                    {
                        _trust.Remove(trusted.Id);
                        _listener.OnUnpairedByPeer(trusted.Id);
                    }
                    break;
                case var other:
                    throw new ProtocolException(ErrorCodes.BadFrame, $"unexpected {other.GetType().Name}");
            }
        }
        catch (Exception e)
        {
            if (_running) _listener.OnError($"{remote}: {e.Message}");
        }
        finally
        {
            if (c != null) c.CloseGracefully(); else socket.Dispose();
        }
    }

    private static void NotPaired(Connection c) => c.SendError(ErrorCodes.NotPaired, "pair with this device first");

    private void Pair(Connection c, Hello peer)
    {
        if (!_pins.TryGetValue(peer.Id, out var state) || !state.Valid)
        {
            var fresh = new PinState(peer.Id, PinState.NewPin());
            if (!_listener.OnPairingRequest(peer, fresh.Pin))
            {
                c.Send(new PairResult(false, PairingException.Refused));
                return;
            }
            _pins[peer.Id] = fresh;
            state = fresh;
        }
        c.StartPings();
        try
        {
            var device = Pairing.Respond(c, _identity, state);
            _pins.TryRemove(peer.Id, out _);
            _trust.Put(device);
            _listener.OnPaired(device);
        }
        catch (PairingException e)
        {
            if (!state.Valid) _pins.TryRemove(peer.Id, out _);
            _listener.OnPairingFailed(peer, e.Reason);
        }
    }

    public void Dispose()
    {
        _running = false;
        try { _server.Stop(); } catch { }
    }
}

/// <summary>Outgoing side: pairing, sending files and text, unpairing.</summary>
public sealed class NestClient(DeviceIdentity identity, ITrustStore trust)
{
    /// <summary>Connects and exchanges hello. No trust decision yet.</summary>
    public Connection Connect(string host, int port)
    {
        var c = Tls.Connect(identity, host, port);
        try { c.Handshake(identity.Hello()); }
        catch { c.Dispose(); throw; }
        return c;
    }

    /// <summary>Connects and requires that the peer is the paired device [deviceId].</summary>
    public Connection ConnectTrusted(string host, int port, string deviceId)
    {
        var c = Connect(host, port);
        var known = trust.ById(deviceId);
        if (known == null || c.Peer.Id != deviceId)
        {
            c.Dispose();
            throw new ProtocolException(ErrorCodes.NotPaired, "not paired");
        }
        if (known.Fingerprint != c.PeerFingerprint)
        {
            c.Dispose();
            throw new ProtocolException(ErrorCodes.IdentityChanged, $"{known.Name} has a new identity; unpair and pair again");
        }
        return c;
    }

    /// <summary>Pairs with the device at host:port. [pinProvider] blocks until the user types the PIN shown on it.</summary>
    public TrustedDevice Pair(string host, int port, Func<string?> pinProvider)
    {
        using var c = Connect(host, port);
        var device = Pairing.Request(c, identity, pinProvider);
        trust.Put(device);
        return device;
    }

    public SendSession NewSend(string host, int port, string deviceId, IReadOnlyList<ISendItem> items, ISendListener listener, string? transferId = null) =>
        new(items, () => ConnectTrusted(host, port, deviceId), listener, transferId);

    public string? SendText(string host, int port, string deviceId, string text) =>
        SendSession.SendText(ConnectTrusted(host, port, deviceId), text);

    public void Unpair(string deviceId, string? host, int? port)
    {
        if (host != null && port != null)
            try { using var c = ConnectTrusted(host, port.Value, deviceId); c.Send(new Unpair(identity.Id)); } catch { }
        trust.Remove(deviceId);
    }
}
