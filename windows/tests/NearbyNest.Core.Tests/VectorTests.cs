using System.Numerics;
using System.Text.Json;
using System.Text.Json.Nodes;
using NearbyNest.Core.Crypto;
using NearbyNest.Core.Protocol;
using NearbyNest.Core.Transfer;
using Xunit;

namespace NearbyNest.Core.Tests;

/// <summary>Checks this implementation against docs/test-vectors, which the Kotlin implementation also uses.</summary>
public class VectorTests
{
    private static JsonNode Load(string name) =>
        JsonNode.Parse(File.ReadAllText(Path.Combine(AppContext.BaseDirectory, "test-vectors", name)))!;

    [Fact]
    public void Srp()
    {
        foreach (var c in Load("srp.json")["cases"]!.AsArray())
        {
            string S(string k) => c![k]!.GetValue<string>();
            var salt = Hex.Decode(S("salt"));
            var server = new SrpServer(S("pin"), salt, Hex.Decode(S("b")));
            var client = new SrpClient(S("pin"), Hex.Decode(S("a")));
            Assert.Equal(S("A"), Hex.Encode(Srp6a.Bytes(client.A)));
            Assert.Equal(S("B"), Hex.Encode(Srp6a.Bytes(server.B)));
            var m1 = client.Respond(salt, server.B);
            Assert.Equal(S("M1"), Hex.Encode(m1));
            Assert.Equal(S("K"), Hex.Encode(client.SessionKey));
            Assert.Equal(S("M2"), Hex.Encode(server.Verify(Srp6a.Int(Hex.Decode(S("A"))), m1)));
            Assert.Equal(S("confirmS"), Hex.Encode(Srp6a.Confirm(client.SessionKey, "S", S("senderFingerprint"), S("receiverFingerprint"))));
            Assert.Equal(S("confirmR"), Hex.Encode(Srp6a.Confirm(client.SessionKey, "R", S("senderFingerprint"), S("receiverFingerprint"))));
        }
    }

    [Fact]
    public void WrongPinFails()
    {
        var server = new SrpServer("123456");
        var client = new SrpClient("123457");
        var m1 = client.Respond(server.Salt, server.B);
        Assert.Throws<SrpException>(() => server.Verify(client.A, m1));
        Assert.Throws<SrpException>(() => server.Verify(BigInteger.Zero, m1));
        Assert.Throws<SrpException>(() => server.Verify(Srp6a.N, m1));
    }

    [Fact]
    public void FileHashes()
    {
        var v = Load("protocol.json");
        int bs = v["blockSize"]!.GetValue<int>();
        foreach (var c in v["fileHash"]!.AsArray())
        {
            int size = (int)c!["size"]!.GetValue<long>();
            var data = new byte[size];
            for (int i = 0; i < size; i++) data[i] = (byte)(i % 251);
            var hashes = Enumerable.Range(0, Blocks.Count(size, bs))
                .Select(b => Blocks.BlockHash(data, (int)Blocks.Start(b, bs), Blocks.Length(size, b, bs))).ToList();
            Assert.Equal(c["blockHashes"]!.AsArray().Select(x => x!.GetValue<string>()), hashes.Select(h => Hex.Encode(h)));
            Assert.Equal(c["fileHash"]!.GetValue<string>(), Blocks.FileHash(hashes, size));
        }
    }

    [Fact]
    public void Paths()
    {
        var v = Load("protocol.json");
        foreach (var c in v["paths"]!.AsArray())
        {
            var input = c!["input"]!.GetValue<string>();
            var expected = c["output"]?.AsArray().Select(x => x!.GetValue<string>()).ToList();
            Assert.True(Equals(expected, PathRules.Sanitize(input)), $"path {input}");
        }
        foreach (var c in v["unique"]!.AsArray())
        {
            var existing = c!["existing"]!.AsArray().Select(x => x!.GetValue<string>()).ToHashSet();
            Assert.Equal(c["result"]!.GetValue<string>(), PathRules.Unique(c["name"]!.GetValue<string>(), existing.Contains));
        }
        static bool Equals(List<string>? a, List<string>? b) => a == null ? b == null : b != null && a.SequenceEqual(b);
    }

    [Fact]
    public void Frames()
    {
        foreach (var c in Load("protocol.json")["frames"]!.AsArray())
        {
            var bytes = Hex.Decode(c!["hex"]!.GetValue<string>());
            var outStream = new MemoryStream();
            var w = new FrameWriter(outStream);
            switch (new FrameReader(new MemoryStream(bytes)).Read())
            {
                case Frame.Data d:
                    Assert.Equal(c["fileIndex"]!.GetValue<int>(), d.FileIndex);
                    Assert.Equal(c["offset"]!.GetValue<long>(), d.Offset);
                    var data = d.Buffer.AsSpan(0, d.Length).ToArray();
                    Assert.Equal(c["data"]!.GetValue<string>(), Hex.Encode(data));
                    w.WriteData(d.FileIndex, d.Offset, data, 0, data.Length);
                    w.Flush();
                    break;
                case Frame.Control ctl:
                    Assert.Equal(c["json"]!.GetValue<string>(), ctl.Json);
                    w.WriteControl(ctl.Json);
                    break;
            }
            Assert.Equal(c["hex"]!.GetValue<string>(), Hex.Encode(outStream.ToArray()));
        }
    }

    [Fact]
    public void MessagesDecodeAndRoundTrip()
    {
        foreach (var m in Load("protocol.json")["messages"]!.AsArray())
        {
            var json = m!.ToJsonString();
            var decoded = MessageCodec.Decode(json);
            var encoded = JsonNode.Parse(MessageCodec.Encode(decoded))!.AsObject();
            Assert.Equal("type", encoded.First().Key);
            foreach (var (k, v) in m.AsObject())
                Assert.True(JsonNode.DeepEquals(v, encoded[k]), $"{k} in {json}: got {encoded[k]?.ToJsonString()}");
        }
    }

    [Fact]
    public void BadInputIsRejected()
    {
        Assert.Throws<ProtocolException>(() => new FrameReader(new MemoryStream([7, 0, 0, 0, 0])).Read());
        Assert.Throws<ProtocolException>(() => new FrameReader(new MemoryStream([1, 0x7F, 0, 0, 0])).Read());
        Assert.Throws<ProtocolException>(() => new FrameReader(new MemoryStream([2, 0, 0, 0, 4])).Read());
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode("{\"code\":\"x\"}"));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode("{\"type\":\"no_such\"}"));
        Assert.Throws<ProtocolException>(() => MessageCodec.Decode("{\"type\":\"resume\"}"));
        Assert.IsType<Ping>(MessageCodec.Decode("{\"type\":\"ping\",\"future\":1}"));
        Assert.Null(new FrameReader(new MemoryStream([])).Read());
    }

    [Fact]
    public void BlockMathAndRanges()
    {
        long big = 5L * 1024 * 1024 * 1024 + 7;
        Assert.Equal(1281, Blocks.Count(big));
        Assert.Equal(7, Blocks.Length(big, 1280));
        Assert.Equal([[0, 3], [5, 6], [8, 10]], Blocks.ToRanges([9, 0, 1, 2, 5, 8]));
        Assert.Equal([0, 1, 2, 5], Blocks.FromRanges([[0, 3], [5, 6]], 6));
        Assert.Throws<ArgumentException>(() => Blocks.FromRanges([[0, 7]], 6));
    }
}
