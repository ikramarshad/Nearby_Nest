using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography.X509Certificates;
using NearbyNest.Core.Crypto;
using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Net;

/// <summary>
/// TLS with self-signed certificates. The TLS layer accepts any certificate; trust is decided right after
/// the handshake by comparing the peer's fingerprint with the trust store (or by PIN pairing).
/// </summary>
public static class Tls
{
    public const SslProtocols Protocols = SslProtocols.Tls12 | SslProtocols.Tls13;

    public static void Tune(Socket s)
    {
        s.NoDelay = false;
        s.SendBufferSize = 4 << 20;
        s.ReceiveBufferSize = 4 << 20;
        s.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
    }

    public static Connection Connect(DeviceIdentity me, string host, int port, int timeoutMs = 5000)
    {
        var socket = new Socket(SocketType.Stream, ProtocolType.Tcp);
        try
        {
            Tune(socket);
            using (var cts = new CancellationTokenSource(timeoutMs))
                socket.ConnectAsync(host, port, cts.Token).AsTask().GetAwaiter().GetResult();
            var ns = new NetworkStream(socket, ownsSocket: true) { ReadTimeout = ProtocolConstants.IdleTimeoutMs, WriteTimeout = ProtocolConstants.IdleTimeoutMs };
            var ssl = new SslStream(ns, false);
            ssl.AuthenticateAsClient(new SslClientAuthenticationOptions
            {
                TargetHost = "nearbynest",
                ClientCertificates = new X509CertificateCollection { me.Certificate },
                EnabledSslProtocols = Protocols,
                RemoteCertificateValidationCallback = (_, cert, _, _) => cert != null,
                CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
                LocalCertificateSelectionCallback = (_, _, _, _, _) => me.Certificate,
            });
            return new Connection(ssl, socket, PeerFingerprint(ssl));
        }
        catch
        {
            socket.Dispose();
            throw;
        }
    }

    public static Connection Accept(DeviceIdentity me, Socket socket)
    {
        Tune(socket);
        var ns = new NetworkStream(socket, ownsSocket: true) { ReadTimeout = ProtocolConstants.IdleTimeoutMs, WriteTimeout = ProtocolConstants.IdleTimeoutMs };
        var ssl = new SslStream(ns, false);
        ssl.AuthenticateAsServer(new SslServerAuthenticationOptions
        {
            ServerCertificate = me.Certificate,
            ClientCertificateRequired = true,
            EnabledSslProtocols = Protocols,
            RemoteCertificateValidationCallback = (_, cert, _, _) => cert != null,
            CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
        });
        return new Connection(ssl, socket, PeerFingerprint(ssl));
    }

    private static string PeerFingerprint(SslStream ssl) =>
        Fingerprint.Of((ssl.RemoteCertificate ?? throw new AuthenticationException("peer sent no certificate")).GetRawCertData());
}

/// <summary>One TLS connection after the handshake, with frame I/O and the peer's hello.</summary>
public sealed class Connection : IDisposable
{
    private readonly SslStream _ssl;
    private readonly Socket _socket;
    private Timer? _pinger;
    private int _closed;

    public FrameReader Reader { get; }
    public FrameWriter Writer { get; }
    public string PeerFingerprint { get; }
    public Hello Peer { get; private set; } = null!;
    public int Version { get; private set; }
    public bool Closed => _closed != 0;
    public IPAddress? RemoteAddress => (_socket.RemoteEndPoint as IPEndPoint)?.Address;

    public Connection(SslStream ssl, Socket socket, string peerFingerprint)
    {
        _ssl = ssl;
        _socket = socket;
        PeerFingerprint = peerFingerprint;
        Reader = new FrameReader(new BufferedStream(ssl, 256 * 1024));
        Writer = new FrameWriter(new BufferedStream(ssl, 256 * 1024));
    }

    public void Send(Message m) => Writer.Send(m);

    /// <summary>Reads the next control message; answers pings. Data frames here are a protocol error.</summary>
    public Message Receive()
    {
        while (true)
        {
            switch (Reader.ReadOrThrow())
            {
                case Frame.Control c:
                    var m = MessageCodec.Decode(c.Json);
                    if (m is Ping p) { Send(new Pong(p.T)); continue; }
                    if (m is Pong) continue;
                    if (m is ErrorMessage e) throw new ProtocolException(e.Code, e.Message);
                    return m;
                default:
                    throw new ProtocolException(ErrorCodes.BadFrame, "unexpected data frame");
            }
        }
    }

    public T Expect<T>() where T : Message
    {
        var m = Receive();
        return m as T ?? throw new ProtocolException(ErrorCodes.BadFrame, $"expected {typeof(T).Name}, got {m.GetType().Name}");
    }

    /// <summary>Both sides send hello, then use the highest version both support.</summary>
    public Hello Handshake(Hello me)
    {
        Send(me);
        var peer = (Reader.ReadOrThrow() is Frame.Control c ? MessageCodec.Decode(c.Json) : null) as Hello
                   ?? throw new ProtocolException(ErrorCodes.BadFrame, "first message must be hello");
        int v = Math.Min(me.Protocol, peer.Protocol);
        if (v < Math.Max(me.MinProtocol, peer.MinProtocol))
        {
            try { Send(new ErrorMessage(ErrorCodes.IncompatibleVersion, $"supported {me.MinProtocol}..{me.Protocol}", Enumerable.Range(me.MinProtocol, me.Protocol - me.MinProtocol + 1).ToList())); } catch { }
            Dispose();
            throw new ProtocolException(ErrorCodes.IncompatibleVersion,
                $"{peer.Name} speaks protocol {peer.MinProtocol}..{peer.Protocol}, this app {me.MinProtocol}..{me.Protocol}");
        }
        Peer = peer;
        Version = v;
        return peer;
    }

    public void StartPings() =>
        _pinger = new Timer(_ =>
        {
            if (Closed) return;
            try { Send(new Ping()); } catch { Dispose(); }
        }, null, ProtocolConstants.PingIntervalMs, ProtocolConstants.PingIntervalMs);

    public void SendError(string code, string message) { try { Send(new ErrorMessage(code, message)); } catch { } }

    /// <summary>
    /// Ends the connection without losing the last messages: sends close_notify, waits briefly for the peer
    /// to close (so unread bytes never turn into a TCP reset that discards what we sent), then closes.
    /// </summary>
    public void CloseGracefully(int timeoutMs = 2000)
    {
        if (Closed) return;
        try
        {
            Writer.Flush();
            _ssl.ShutdownAsync().Wait(timeoutMs);
            _ssl.ReadTimeout = timeoutMs;
            var buf = new byte[16 * 1024];
            var deadline = Environment.TickCount64 + timeoutMs;
            while (Environment.TickCount64 < deadline && _ssl.Read(buf, 0, buf.Length) > 0) { }
        }
        catch { }
        Dispose();
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref _closed, 1) != 0) return;
        _pinger?.Dispose();
        try { _socket.Shutdown(SocketShutdown.Both); } catch { }
        try { _ssl.Dispose(); } catch { }
        try { _socket.Dispose(); } catch { }
    }
}
