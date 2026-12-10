using System.Buffers.Binary;
using System.Text;

namespace NearbyNest.Core.Protocol;

public abstract record Frame
{
    public sealed record Control(string Json) : Frame;
    /// <summary>Data frames reuse the reader's buffer; copy before the next read.</summary>
    public sealed record Data(int FileIndex, long Offset, byte[] Buffer, int Length) : Frame;
}

/// <summary>Reads frames: type (1 byte) | length (uint32 big-endian) | payload. One reader thread per connection.</summary>
public sealed class FrameReader(Stream input)
{
    private readonly byte[] _header = new byte[ProtocolConstants.DataHeaderBytes];
    private readonly byte[] _data = new byte[ProtocolConstants.MaxDataBytes];

    /// <summary>Returns null on a clean end of stream before a new frame starts.</summary>
    public Frame? Read()
    {
        int type = input.ReadByte();
        if (type < 0) return null;
        Span<byte> len4 = stackalloc byte[4];
        input.ReadExactly(len4);
        long length = BinaryPrimitives.ReadUInt32BigEndian(len4);
        switch ((byte)type)
        {
            case ProtocolConstants.FrameControl:
            {
                if (length > ProtocolConstants.MaxControlBytes)
                    throw new ProtocolException(ErrorCodes.BadFrame, $"control frame too large: {length}");
                var bytes = new byte[length];
                input.ReadExactly(bytes);
                return new Frame.Control(Encoding.UTF8.GetString(bytes));
            }
            case ProtocolConstants.FrameData:
            {
                if (length < ProtocolConstants.DataHeaderBytes || length > ProtocolConstants.DataHeaderBytes + ProtocolConstants.MaxDataBytes)
                    throw new ProtocolException(ErrorCodes.BadFrame, $"bad data frame length: {length}");
                input.ReadExactly(_header);
                int fileIndex = BinaryPrimitives.ReadInt32BigEndian(_header);
                long offset = BinaryPrimitives.ReadInt64BigEndian(_header.AsSpan(4));
                if (fileIndex < 0 || offset < 0) throw new ProtocolException(ErrorCodes.BadFrame, "negative index or offset");
                int n = (int)(length - ProtocolConstants.DataHeaderBytes);
                input.ReadExactly(_data, 0, n);
                return new Frame.Data(fileIndex, offset, _data, n);
            }
            default:
                throw new ProtocolException(ErrorCodes.BadFrame, $"unknown frame type {type}");
        }
    }

    public Frame ReadOrThrow() => Read() ?? throw new EndOfStreamException("connection closed");
}

/// <summary>Writes frames. Thread-safe: whole frames are written under a lock.</summary>
public sealed class FrameWriter(Stream output)
{
    private readonly object _lock = new();
    private readonly byte[] _header = new byte[1 + 4 + ProtocolConstants.DataHeaderBytes];

    public void WriteControl(string json)
    {
        var bytes = Encoding.UTF8.GetBytes(json);
        if (bytes.Length > ProtocolConstants.MaxControlBytes) throw new ArgumentException("control message too large");
        lock (_lock)
        {
            _header[0] = ProtocolConstants.FrameControl;
            BinaryPrimitives.WriteInt32BigEndian(_header.AsSpan(1), bytes.Length);
            output.Write(_header, 0, 5);
            output.Write(bytes);
            output.Flush();
        }
    }

    public void WriteData(int fileIndex, long offset, byte[] buf, int off, int len)
    {
        if (len < 0 || len > ProtocolConstants.MaxDataBytes) throw new ArgumentOutOfRangeException(nameof(len));
        lock (_lock)
        {
            _header[0] = ProtocolConstants.FrameData;
            BinaryPrimitives.WriteInt32BigEndian(_header.AsSpan(1), ProtocolConstants.DataHeaderBytes + len);
            BinaryPrimitives.WriteInt32BigEndian(_header.AsSpan(5), fileIndex);
            BinaryPrimitives.WriteInt64BigEndian(_header.AsSpan(9), offset);
            output.Write(_header, 0, _header.Length);
            output.Write(buf, off, len);
        }
    }

    public void Flush() { lock (_lock) output.Flush(); }

    public void Send(Message m) => WriteControl(MessageCodec.Encode(m));
}
