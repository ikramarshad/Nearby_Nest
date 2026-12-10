using System.Numerics;
using System.Security.Cryptography;
using NearbyNest.Core.Crypto;
using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Net;

public sealed class PairingException(string reason, string message) : Exception(message)
{
    public const string WrongPin = "wrong_pin";
    public const string PinExpired = "pin_expired";
    public const string Mitm = "certificate_mismatch";
    public const string Refused = "refused";
    public const string Cancelled = "cancelled";
    public string Reason { get; } = reason;
}

/// <summary>A PIN shown on this device: valid for 120 s and 3 wrong attempts, across connections from the same peer.</summary>
public sealed class PinState(string peerId, string pin)
{
    private readonly long _created = Environment.TickCount64;
    public string PeerId { get; } = peerId;
    public string Pin { get; } = pin;
    public int Failures { get; set; }
    public bool Valid => Environment.TickCount64 - _created < ProtocolConstants.PinTtlMs && Failures < ProtocolConstants.PinMaxFailures;
    public static string NewPin() => RandomNumberGenerator.GetInt32(1_000_000).ToString("D6", System.Globalization.CultureInfo.InvariantCulture);
}

public static class Pairing
{
    private static BigInteger Int(string hex) => Srp6a.Int(Hex.Decode(hex));

    /// <summary>Receiver side, after reading pair_request.</summary>
    public static TrustedDevice Respond(Connection c, DeviceIdentity me, PinState pin)
    {
        if (!pin.Valid)
        {
            c.Send(new PairResult(false, PairingException.PinExpired));
            throw new PairingException(PairingException.PinExpired, "PIN expired");
        }
        var srp = new SrpServer(pin.Pin);
        c.Send(new PairChallenge(Hex.Encode(srp.Salt), Hex.Encode(Srp6a.Bytes(srp.B))));
        var proof = c.Expect<PairProof>();
        byte[] m2;
        try { m2 = srp.Verify(Int(proof.A), Hex.Decode(proof.M1)); }
        catch (SrpException)
        {
            pin.Failures++;
            c.Send(new PairResult(false, PairingException.WrongPin));
            throw new PairingException(PairingException.WrongPin, "wrong PIN");
        }
        var k = srp.SessionKey!;
        var expected = Srp6a.Confirm(k, "S", c.PeerFingerprint, me.Fingerprint);
        if (!CryptographicOperations.FixedTimeEquals(expected, Hex.Decode(proof.Confirm)))
        {
            c.Send(new PairResult(false, PairingException.Mitm));
            throw new PairingException(PairingException.Mitm, "certificate binding failed");
        }
        c.Send(new PairVerify(Hex.Encode(m2), Hex.Encode(Srp6a.Confirm(k, "R", c.PeerFingerprint, me.Fingerprint))));
        c.Send(new PairResult(true));
        pin.Failures = ProtocolConstants.PinMaxFailures; // a PIN pairs once
        return new TrustedDevice(c.Peer.Id, c.Peer.Name, c.Peer.DeviceType, c.PeerFingerprint, false, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    }

    /// <summary>
    /// Sender side. [pinProvider] is called after the receiver shows its PIN and blocks until the user types it;
    /// it returns null if the user cancels.
    /// </summary>
    public static TrustedDevice Request(Connection c, DeviceIdentity me, Func<string?> pinProvider)
    {
        c.Send(new PairRequest(me.Name));
        var first = c.Receive();
        if (first is PairResult r0) throw new PairingException(r0.Reason ?? PairingException.Refused, $"pairing refused: {r0.Reason}");
        var ch = first as PairChallenge ?? throw new PairingException(PairingException.Refused, $"unexpected {first.GetType().Name}");
        c.StartPings();
        var pin = pinProvider() ?? throw new PairingException(PairingException.Cancelled, "cancelled");
        var srp = new SrpClient(pin);
        var m1 = srp.Respond(Hex.Decode(ch.Salt), Int(ch.B));
        var k = srp.SessionKey;
        c.Send(new PairProof(Hex.Encode(Srp6a.Bytes(srp.A)), Hex.Encode(m1), Hex.Encode(Srp6a.Confirm(k, "S", me.Fingerprint, c.PeerFingerprint))));
        var reply = c.Receive();
        if (reply is PairResult r1) throw new PairingException(r1.Reason ?? PairingException.Refused, $"pairing failed: {r1.Reason}");
        var verify = reply as PairVerify ?? throw new PairingException(PairingException.Refused, $"unexpected {reply.GetType().Name}");
        try { srp.CheckServer(Hex.Decode(verify.M2)); }
        catch (SrpException) { throw new PairingException(PairingException.Mitm, "receiver proof failed"); }
        if (!CryptographicOperations.FixedTimeEquals(Srp6a.Confirm(k, "R", me.Fingerprint, c.PeerFingerprint), Hex.Decode(verify.Confirm)))
            throw new PairingException(PairingException.Mitm, "certificate binding failed");
        var result = c.Expect<PairResult>();
        if (!result.Ok) throw new PairingException(result.Reason ?? PairingException.Refused, "pairing failed");
        return new TrustedDevice(c.Peer.Id, c.Peer.Name, c.Peer.DeviceType, c.PeerFingerprint, false, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    }
}
