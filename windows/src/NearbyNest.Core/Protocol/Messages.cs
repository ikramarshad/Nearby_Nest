using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;

namespace NearbyNest.Core.Protocol;

/// <summary>Every control message. The JSON field "type" selects the class. See docs/PROTOCOL.md.</summary>
public abstract record Message;

public sealed record Hello(int Protocol, int MinProtocol, string Id, string Name, string DeviceType, string AppVersion) : Message;
public sealed record PairRequest(string? Name = null) : Message;
public sealed record PairChallenge(string Salt, string B) : Message;
public sealed record PairProof(string A, string M1, string Confirm) : Message;
public sealed record PairVerify(string M2, string Confirm) : Message;
public sealed record PairResult(bool Ok, string? Reason = null) : Message;
public sealed record Unpair(string? Id = null) : Message;

public sealed record OfferItem(int Index, string Path, long Size, long Mtime);

public sealed record Offer(
    string TransferId,
    string Kind,
    List<OfferItem> Items,
    long TotalSize = 0,
    int TotalCount = 0,
    string? Text = null,
    int BlockSize = ProtocolConstants.BlockSize) : Message
{
    public const string KindFiles = "files";
    public const string KindText = "text";
}

public sealed record HaveBlock(int Block, string Sha256);

public sealed record FileBlocks(int Index, List<List<int>>? Missing = null, List<HaveBlock>? Have = null, bool Done = false)
{
    [JsonIgnore] public List<List<int>> MissingOrEmpty => Missing ?? [];
    [JsonIgnore] public List<HaveBlock> HaveOrEmpty => Have ?? [];
}

public sealed record Accept(string TransferId, string LaneToken, int Lanes, List<FileBlocks> Files) : Message;

public sealed record Decline(string TransferId, string Reason) : Message
{
    public const string User = "user";
    public const string Busy = "busy";
    public const string DiskFull = "disk_full";
    public const string UnknownTransfer = "unknown_transfer";
    public const string TooLarge = "too_large";
}

public sealed record Resume(string TransferId) : Message;
public sealed record Join(string TransferId, string LaneToken) : Message;
public sealed record BlockEnd(int Index, int Block, string Sha256) : Message;
public sealed record BlockNack(int Index, int Block) : Message;
public sealed record FileEnd(int Index, long Size, string FileHash) : Message;
public sealed record FileAck(int Index, bool Ok, string? Reason = null) : Message;
public sealed record TransferDone(string TransferId) : Message;
public sealed record Cancel(string TransferId, string Reason) : Message;
public sealed record Ping(long? T = null) : Message;
public sealed record Pong(long? T = null) : Message;
public sealed record ErrorMessage(string Code, string Message = "", List<int>? Supported = null) : Message;

public static class MessageCodec
{
    private static readonly Dictionary<string, Type> ByName = new()
    {
        ["hello"] = typeof(Hello), ["pair_request"] = typeof(PairRequest), ["pair_challenge"] = typeof(PairChallenge),
        ["pair_proof"] = typeof(PairProof), ["pair_verify"] = typeof(PairVerify), ["pair_result"] = typeof(PairResult),
        ["unpair"] = typeof(Unpair), ["offer"] = typeof(Offer), ["accept"] = typeof(Accept), ["decline"] = typeof(Decline),
        ["resume"] = typeof(Resume), ["join"] = typeof(Join), ["block_end"] = typeof(BlockEnd), ["block_nack"] = typeof(BlockNack),
        ["file_end"] = typeof(FileEnd), ["file_ack"] = typeof(FileAck), ["transfer_done"] = typeof(TransferDone),
        ["cancel"] = typeof(Cancel), ["ping"] = typeof(Ping), ["pong"] = typeof(Pong), ["error"] = typeof(ErrorMessage),
    };
    private static readonly Dictionary<Type, string> ByType = ByName.ToDictionary(kv => kv.Value, kv => kv.Key);

    public static readonly JsonSerializerOptions Options = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = false,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
    };

    public static string Encode(Message m)
    {
        var body = JsonSerializer.SerializeToNode(m, m.GetType(), Options)!.AsObject();
        var obj = new JsonObject { ["type"] = ByType[m.GetType()] };
        foreach (var (k, v) in body.ToList())
        {
            body.Remove(k);
            obj[k] = v;
        }
        return obj.ToJsonString(Options);
    }

    public static Message Decode(string json)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            if (doc.RootElement.ValueKind != JsonValueKind.Object ||
                !doc.RootElement.TryGetProperty("type", out var t) || t.ValueKind != JsonValueKind.String ||
                !ByName.TryGetValue(t.GetString()!, out var type))
                throw new ProtocolException(ErrorCodes.BadFrame, "bad control message: missing or unknown type");
            var m = (Message?)doc.RootElement.Deserialize(type, Options)
                    ?? throw new ProtocolException(ErrorCodes.BadFrame, "bad control message");
            Validate(m);
            return m;
        }
        catch (JsonException e)
        {
            throw new ProtocolException(ErrorCodes.BadFrame, "bad control message: " + e.Message);
        }
    }

    /// <summary>Required string and list fields must be present (records do not enforce it when deserializing).</summary>
    private static void Validate(Message m)
    {
        bool bad = m switch
        {
            Hello h => h.Id is null || h.Name is null || h.DeviceType is null || h.AppVersion is null,
            PairChallenge c => c.Salt is null || c.B is null,
            PairProof p => p.A is null || p.M1 is null || p.Confirm is null,
            PairVerify v => v.M2 is null || v.Confirm is null,
            Offer o => o.TransferId is null || o.Kind is null,
            Accept a => a.TransferId is null || a.LaneToken is null || a.Files is null,
            Decline d => d.TransferId is null || d.Reason is null,
            Resume r => r.TransferId is null,
            Join j => j.TransferId is null || j.LaneToken is null,
            BlockEnd b => b.Sha256 is null,
            FileEnd f => f.FileHash is null,
            TransferDone t => t.TransferId is null,
            Cancel c => c.TransferId is null || c.Reason is null,
            ErrorMessage e => e.Code is null,
            _ => false,
        };
        if (bad) throw new ProtocolException(ErrorCodes.BadFrame, $"missing field in {m.GetType().Name}");
    }
}
