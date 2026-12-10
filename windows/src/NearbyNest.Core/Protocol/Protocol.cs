namespace NearbyNest.Core.Protocol;

/// <summary>Constants shared with docs/PROTOCOL.md. Changing any of these is a protocol change.</summary>
public static class ProtocolConstants
{
    public const int Version = 1;
    public const int MinVersion = 1;

    public const string ServiceType = "_nearbynest._tcp";
    public const int DefaultTcpPort = 47800;
    public const int BeaconPort = 47801;

    public const byte FrameControl = 0x01;
    public const byte FrameData = 0x02;

    public const int MaxControlBytes = 1 << 20;
    public const int MaxDataBytes = 1 << 20;
    public const int DataHeaderBytes = 12;

    public const int BlockSize = 4 << 20;
    public const int FrameChunk = 1 << 20;

    public const int MaxLanes = 4;
    public const long MultiLaneThreshold = 16L << 20;

    public const int MaxItems = 10_000;
    public const int MaxTextBytes = 64 * 1024;

    public const long PinTtlMs = 120_000;
    public const int PinMaxFailures = 3;

    public const int PingIntervalMs = 15_000;
    public const int IdleTimeoutMs = 45_000;
    public const int BlockMaxRetries = 3;

    public const string SrpIdentity = "nearbynest";
    public const string PairConfirmLabel = "NN-PAIR-v1";
}

public static class ErrorCodes
{
    public const string NotPaired = "not_paired";
    public const string IncompatibleVersion = "incompatible_version";
    public const string IdentityChanged = "identity_changed";
    public const string DiskFull = "disk_full";
    public const string PermissionDenied = "permission_denied";
    public const string BadFrame = "bad_frame";
    public const string Internal = "internal";
}

public sealed class ProtocolException(string code, string message) : Exception(message)
{
    public string Code { get; } = code;
}
