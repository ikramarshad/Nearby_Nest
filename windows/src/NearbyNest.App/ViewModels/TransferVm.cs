using System.Collections.ObjectModel;
using System.Diagnostics;
using System.IO;
using System.Text.Json;
using System.Windows;
using NearbyNest.App.Services;
using NearbyNest.Core.Protocol;
using NearbyNest.Core.Transfer;

namespace NearbyNest.App.ViewModels;

public enum TransferState { Waiting, Transferring, Complete, Failed, Paused, Declined, Cancelled }

public sealed class FileVm(int index, string path, long size) : Observable
{
    public int Index { get; } = index;
    public string Path { get; } = path;
    public string Name => System.IO.Path.GetFileName(Path);
    public string SizeText => Format.Bytes(size);
    public long Size { get; } = size;
    private bool _done;
    /// <summary>True only after the receiver verified the SHA-256 and saved the file.</summary>
    public bool Done { get => _done; set { if (Set(ref _done, value)) Raise(nameof(StatusText)); } }
    public string? Location { get; set; }
    public string StatusText => Done ? "Verified" : "";
}

/// <summary>One transfer, in either direction. Updated from network threads through the dispatcher.</summary>
public sealed class TransferVm : Observable
{
    public string Id { get; }
    public bool Outgoing { get; }
    public string PeerId { get; }
    public string PeerName { get; }
    public string Title { get; }
    public long TotalBytes { get; }
    public DateTime StartedAt { get; init; } = DateTime.Now;
    public ObservableCollection<FileVm> Files { get; } = [];
    public string? SaveFolder { get; set; }

    /// <summary>Outgoing only: what is needed to resume.</summary>
    public IReadOnlyList<ISendItem>? Items { get; set; }
    public SendSession? Send { get; set; }
    public Action? CancelAction { get; set; }

    private readonly Stopwatch _clock = Stopwatch.StartNew();
    private long _lastBytes;
    private double _lastTime;
    private double _speed;
    private long _pendingBytes = -1;
    private int _posted;

    public TransferVm(string id, bool outgoing, string peerId, string peerName, IEnumerable<(int index, string path, long size)> files)
    {
        Id = id; Outgoing = outgoing; PeerId = peerId; PeerName = peerName;
        foreach (var f in files) Files.Add(new FileVm(f.index, f.path, f.size));
        TotalBytes = Files.Sum(f => f.Size);
        Title = Describe(Files.Select(f => f.Path).ToList(), TotalBytes);
    }

    public static string Describe(IReadOnlyList<string> paths, long total)
    {
        var tops = paths.Select(p => p.Split('/')[0]).Distinct().ToList();
        var name = tops.Count == 1 ? tops[0] : $"{tops[0]} and {tops.Count - 1} more";
        return paths.Count == 1 ? $"{name} · {Format.Bytes(total)}" : $"{name} · {Format.Count(paths.Count, "file")} · {Format.Bytes(total)}";
    }

    private TransferState _state;
    public TransferState State
    {
        get => _state;
        set
        {
            if (!Set(ref _state, value)) return;
            Raise(nameof(StatusText)); Raise(nameof(IsActive)); Raise(nameof(CanResume)); Raise(nameof(CanOpen)); Raise(nameof(IsFinished));
        }
    }

    private long _doneBytes;
    public long DoneBytes { get => _doneBytes; private set { if (Set(ref _doneBytes, value)) { Raise(nameof(Progress)); Raise(nameof(StatusText)); } } }
    public double Progress => TotalBytes == 0 ? (State == TransferState.Complete ? 1 : 0) : Math.Min(1.0, (double)DoneBytes / TotalBytes);

    private string? _error;
    public string? Error { get => _error; set { if (Set(ref _error, value)) Raise(nameof(StatusText)); } }

    public int DeliveredCount => Files.Count(f => f.Done);
    public bool IsActive => State is TransferState.Waiting or TransferState.Transferring;
    public bool IsFinished => !IsActive;
    public bool CanResume => Outgoing && State == TransferState.Paused && Items != null;
    public bool CanOpen => !Outgoing && Files.Any(f => f.Location != null);
    public string Direction => Outgoing ? "To" : "From";
    public string When => StartedAt.ToString("MMM d, HH:mm");

    public string StatusText => State switch
    {
        TransferState.Waiting => Outgoing ? $"Waiting for {PeerName} to accept…" : "Starting…",
        TransferState.Transferring => $"{Format.Bytes(DoneBytes)} of {Format.Bytes(TotalBytes)} · {Format.Speed(_speed)}" +
                                      (Eta is { } e ? " · " + e : "") + $" · {DeliveredCount}/{Files.Count} verified",
        TransferState.Complete => Outgoing ? $"Delivered and verified · {When}" : $"Received and verified · {When}",
        TransferState.Paused => Outgoing ? $"Interrupted: {Error}. You can resume." : $"Interrupted: {Error}. It resumes when {PeerName} retries.",
        TransferState.Failed => $"Failed: {Error}",
        TransferState.Declined => Outgoing ? $"{PeerName} declined" : "Declined",
        TransferState.Cancelled => "Cancelled",
        _ => "",
    };

    private string? Eta
    {
        get
        {
            if (_speed < 1) return null;
            var left = TotalBytes - DoneBytes;
            return left <= 0 ? null : Format.Eta(TimeSpan.FromSeconds(left / _speed));
        }
    }

    /// <summary>Thread-safe; coalesces updates to about 8 per second.</summary>
    public void Report(long bytes)
    {
        Interlocked.Exchange(ref _pendingBytes, bytes);
        if (Interlocked.Exchange(ref _posted, 1) == 1) return;
        _ = Application.Current.Dispatcher.InvokeAsync(async () =>
        {
            await Task.Delay(125);
            Interlocked.Exchange(ref _posted, 0);
            var b = Interlocked.Read(ref _pendingBytes);
            var now = _clock.Elapsed.TotalSeconds;
            var dt = now - _lastTime;
            if (dt >= 0.25)
            {
                var inst = Math.Max(0, b - _lastBytes) / dt;
                _speed = _speed == 0 ? inst : _speed * 0.7 + inst * 0.3;
                _lastBytes = b; _lastTime = now;
            }
            if (State == TransferState.Waiting) State = TransferState.Transferring;
            DoneBytes = b;
        });
    }

    /// <summary>Sample progress for the README screenshot.</summary>
    public void SetSample(long bytes, double speed) { _speed = speed; DoneBytes = bytes; Raise(nameof(StatusText)); }

    public void ResetSpeed(long bytes) { _lastBytes = bytes; _lastTime = _clock.Elapsed.TotalSeconds; _speed = 0; DoneBytes = bytes; }

    public void MarkDelivered(int index, string? location)
    {
        var f = Files.FirstOrDefault(x => x.Index == index);
        if (f == null) return;
        f.Location = location;
        f.Done = true;
        Raise(nameof(StatusText)); Raise(nameof(CanOpen));
    }

    public void Finish(TransferState state, string? error = null)
    {
        Error = error;
        if (state == TransferState.Complete) DoneBytes = TotalBytes;
        State = state;
    }

    public HistoryEntry ToHistory() => new(Id, Outgoing, PeerId, PeerName, StartedAt, State, Error,
        Files.Select(f => new HistoryFile(f.Index, f.Path, f.Size, f.Done, f.Location)).ToList());

    public static TransferVm FromHistory(HistoryEntry h)
    {
        var vm = new TransferVm(h.Id, h.Outgoing, h.PeerId, h.PeerName, h.Files.Select(f => (f.Index, f.Path, f.Size))) { StartedAt = h.StartedAt };
        foreach (var f in h.Files) if (f.Done) vm.MarkDelivered(f.Index, f.Location);
        // A transfer that was running when the app closed can no longer be resumed from this list.
        var st = h.State is TransferState.Waiting or TransferState.Transferring or TransferState.Paused ? TransferState.Failed : h.State;
        vm.Finish(st, st == TransferState.Failed && h.State != TransferState.Failed ? "app was closed" : h.Error);
        if (st == TransferState.Complete) vm.DoneBytes = vm.TotalBytes; else vm.DoneBytes = vm.Files.Where(f => f.Done).Sum(f => f.Size);
        return vm;
    }
}

public sealed record HistoryFile(int Index, string Path, long Size, bool Done, string? Location);
public sealed record HistoryEntry(string Id, bool Outgoing, string PeerId, string PeerName, DateTime StartedAt, TransferState State, string? Error, List<HistoryFile> Files);

public static class History
{
    private static string FilePath => Path.Combine(AppPaths.Data, "history.json");
    public const int Max = 200;

    public static List<HistoryEntry> Load()
    {
        try { if (File.Exists(FilePath)) return JsonSerializer.Deserialize<List<HistoryEntry>>(File.ReadAllText(FilePath)) ?? []; }
        catch { }
        return [];
    }

    public static void Save(IEnumerable<HistoryEntry> entries)
    {
        try
        {
            Directory.CreateDirectory(AppPaths.Data);
            var tmp = FilePath + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(entries.Take(Max).ToList()));
            File.Move(tmp, FilePath, true);
        }
        catch { }
    }
}
