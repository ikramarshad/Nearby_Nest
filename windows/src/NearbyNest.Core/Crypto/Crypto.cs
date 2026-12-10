using System.Numerics;
using System.Security.Cryptography;
using System.Text;
using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Crypto;

public static class Hex
{
    public static string Encode(ReadOnlySpan<byte> b) => Convert.ToHexString(b).ToLowerInvariant();
    public static byte[] Decode(string s) => Convert.FromHexString(s);
}

public static class Fingerprint
{
    /// <summary>SHA-256 of a DER certificate, lowercase hex. Stored when two devices pair.</summary>
    public static string Of(byte[] der) => Hex.Encode(SHA256.HashData(der));
}

public sealed class SrpException(string message) : Exception(message);

/// <summary>
/// SRP-6a (RFC 5054 group 2048, SHA-256, RFC 5054 padding for k and u).
/// M1 = H(H(N) xor H(PAD(g)) | H(I) | s | A | B | K), M2 = H(A | M1 | K), K = H(S).
/// Must match the Kotlin implementation and docs/test-vectors/srp.json.
/// </summary>
public static class Srp6a
{
    public static readonly BigInteger N = FromHex(
        "AC6BDB41324A9A9BF166DE5E1389582FAF72B6651987EE07FC3192943DB56050A37329CBB4" +
        "A099ED8193E0757767A13DD52312AB4B03310DCD7F48A9DA04FD50E8083969EDB767B0CF60" +
        "95179A163AB3661A05FBD5FAAAE82918A9962F0B93B855F97993EC975EEAA80D740ADBF4FF" +
        "747359D041D5C33EA71D281E446B14773BCA97B43A23FB801676BD207A436C6481F1D2B907" +
        "8717461A5B9D32E688F87748544523B524B0D57D5EA77A2775D2ECFA032CFBDBF52FB37861" +
        "60279004E57AE6AF874E7303CE53299CCC041C7BC308D82A5698F3A8D0C38271AE35F8E9DB" +
        "FBB694B5C803D89F7AE435DE236D525F54759B65E372FCD68EF20FA7111F9E4AFF73");
    public static readonly BigInteger G = 2;
    private static readonly int Width = Bytes(N).Length;
    public static readonly BigInteger K = Int(H(Bytes(N), Pad(Bytes(G))));

    public static BigInteger FromHex(string hex) => Int(Convert.FromHexString(hex));
    public static BigInteger Int(byte[] b) => new(b, isUnsigned: true, isBigEndian: true);

    /// <summary>Minimal unsigned big-endian bytes.</summary>
    public static byte[] Bytes(BigInteger x) => x.IsZero ? [0] : x.ToByteArray(isUnsigned: true, isBigEndian: true);

    public static byte[] Pad(byte[] b) => b.Length >= Width ? b : [.. new byte[Width - b.Length], .. b];

    public static byte[] H(params byte[][] parts)
    {
        using var h = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        foreach (var p in parts) h.AppendData(p);
        return h.GetHashAndReset();
    }

    public static BigInteger X(byte[] salt, string identity, string password) =>
        Int(H(salt, H(Encoding.UTF8.GetBytes(identity + ":" + password))));

    public static BigInteger U(BigInteger a, BigInteger b) => Int(H(Pad(Bytes(a)), Pad(Bytes(b))));

    public static BigInteger Mod(BigInteger x) { var r = x % N; return r.Sign < 0 ? r + N : r; }

    public static byte[] M1(string identity, byte[] salt, BigInteger a, BigInteger b, byte[] k)
    {
        var hN = H(Bytes(N));
        var hg = H(Pad(Bytes(G)));
        var x = new byte[hN.Length];
        for (int i = 0; i < x.Length; i++) x[i] = (byte)(hN[i] ^ hg[i]);
        return H(x, H(Encoding.UTF8.GetBytes(identity)), salt, Bytes(a), Bytes(b), k);
    }

    public static byte[] M2(BigInteger a, byte[] m1, byte[] k) => H(Bytes(a), m1, k);

    public static byte[] RandomSecret() => RandomNumberGenerator.GetBytes(32);
    public static byte[] RandomSalt() => RandomNumberGenerator.GetBytes(16);

    /// <summary>Binds the SRP key to the TLS certificates each side saw.</summary>
    public static byte[] Confirm(byte[] k, string role, string senderFingerprint, string receiverFingerprint) =>
        HMACSHA256.HashData(k, Encoding.UTF8.GetBytes($"{ProtocolConstants.PairConfirmLabel}|{role}|{senderFingerprint}|{receiverFingerprint}"));
}

/// <summary>The side that shows the PIN.</summary>
public sealed class SrpServer
{
    private readonly BigInteger _b;
    private readonly BigInteger _v;
    private readonly string _identity;
    public byte[] Salt { get; }
    public BigInteger B { get; }
    public byte[]? SessionKey { get; private set; }

    public SrpServer(string pin, byte[]? salt = null, byte[]? secret = null, string identity = ProtocolConstants.SrpIdentity)
    {
        _identity = identity;
        Salt = salt ?? Srp6a.RandomSalt();
        _b = Srp6a.Int(secret ?? Srp6a.RandomSecret());
        _v = BigInteger.ModPow(Srp6a.G, Srp6a.X(Salt, identity, pin), Srp6a.N);
        B = Srp6a.Mod(Srp6a.K * _v + BigInteger.ModPow(Srp6a.G, _b, Srp6a.N));
    }

    /// <summary>Checks the client's proof. Returns M2, or throws on a wrong PIN.</summary>
    public byte[] Verify(BigInteger a, byte[] m1)
    {
        if (Srp6a.Mod(a).IsZero) throw new SrpException("bad A");
        var u = Srp6a.U(a, B);
        var s = BigInteger.ModPow(Srp6a.Mod(a * BigInteger.ModPow(_v, u, Srp6a.N)), _b, Srp6a.N);
        var k = Srp6a.H(Srp6a.Bytes(s));
        var expected = Srp6a.M1(_identity, Salt, a, B, k);
        if (!CryptographicOperations.FixedTimeEquals(expected, m1)) throw new SrpException("wrong PIN");
        SessionKey = k;
        return Srp6a.M2(a, m1, k);
    }
}

/// <summary>The side that types the PIN.</summary>
public sealed class SrpClient
{
    private readonly BigInteger _a;
    private readonly string _pin;
    private readonly string _identity;
    public BigInteger A { get; }
    public byte[] SessionKey { get; private set; } = [];
    public byte[] M1 { get; private set; } = [];

    public SrpClient(string pin, byte[]? secret = null, string identity = ProtocolConstants.SrpIdentity)
    {
        _pin = pin;
        _identity = identity;
        _a = Srp6a.Int(secret ?? Srp6a.RandomSecret());
        A = BigInteger.ModPow(Srp6a.G, _a, Srp6a.N);
    }

    public byte[] Respond(byte[] salt, BigInteger b)
    {
        if (Srp6a.Mod(b).IsZero) throw new SrpException("bad B");
        var u = Srp6a.U(A, b);
        if (u.IsZero) throw new SrpException("bad u");
        var x = Srp6a.X(salt, _identity, _pin);
        var baseV = Srp6a.Mod(b - Srp6a.K * BigInteger.ModPow(Srp6a.G, x, Srp6a.N));
        var s = BigInteger.ModPow(baseV, _a + u * x, Srp6a.N);
        SessionKey = Srp6a.H(Srp6a.Bytes(s));
        M1 = Srp6a.M1(_identity, salt, A, b, SessionKey);
        return M1;
    }

    public void CheckServer(byte[] m2)
    {
        if (!CryptographicOperations.FixedTimeEquals(Srp6a.M2(A, M1, SessionKey), m2)) throw new SrpException("server proof failed");
    }
}
