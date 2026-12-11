using System.Collections.Concurrent;
using System.Collections.ObjectModel;
using System.IO;
using System.Security.Cryptography;
using System.Windows;
using System.Windows.Threading;
using NearbyNest.App.Services;
using NearbyNest.App.Views;
using NearbyNest.Core.Discovery;
using NearbyNest.Core.Net;
using NearbyNest.Core.Protocol;
using NearbyNest.Core.Transfer;

namespace NearbyNest.App.ViewModels;

/// <summary>
/// The app's brain: owns the identity, trusted devices, server, discovery and the transfer list.
/// Network callbacks arrive on background threads and are marshalled to the UI thread here.
/// </summary>
public sealed class MainViewModel : Observable, IServerListener, IDisposable
{
    public static string AppVersion { get; } = typeof(MainViewModel).Assembly.GetName().Version?.ToString(3) ?? "1.0.0";

    public Settings Settings { get; }
    public DeviceIdentity Identity { get; private set; } = null!;
    public FileTrustStore Trust { get; private set; } = null!;
    public LastSeen LastSeen { get; private set; } = null!;
    private int _ticks;
    public ObservableCollection<DeviceVm> Devices { get; } = [];
    public ObservableCollection<TransferVm> Transfers { get; } = [];

    private readonly Dispatcher _ui = Application.Current.Dispatcher;
    private readonly StoreProxy _store = new();
    private NestServer? _server;
    private NestClient _client = null!;
    private UdpDiscovery? _udp;
    private Mdns? _mdns;
    private readonly DeviceTable _table = new(TimeSpan.FromSeconds(6.5));
    private readonly DispatcherTimer _timer = new() { Interval = TimeSpan.FromSeconds(1) };
    private readonly ConcurrentDictionary<string, TaskCompletionSource<bool>> _pendingOffers = new();
    private readonly ConcurrentDictionary<string, PinDisplayWindow> _pinWindows = new();

    public MainViewModel(Settings settings) { Settings = settings; }

    // ---------- state shown in the main window ----------

    private string? _banner;
    /// <summary>Network problem shown at the top (Wi-Fi off, discovery blocked).</summary>
    public string? Banner { get => _banner; set { if (Set(ref _banner, value)) Raise(nameof(HasBanner)); } }
    public bool HasBanner => !string.IsNullOrEmpty(Banner);

    private string? _notice;
    private bool _noticeIsError;
    public string? Notice { get => _notice; private set { if (Set(ref _notice, value)) Raise(nameof(HasNotice)); } }
    public bool NoticeIsError { get => _noticeIsError; private set => Set(ref _noticeIsError, value); }
    public bool HasNotice => !string.IsNullOrEmpty(Notice);
    public Command DismissNotice => new(() => Notice = null);

    public bool Receiving
    {
        get => Settings.Receiving;
        set { if (Settings.Receiving == value) return; Settings.Receiving = value; Settings.Save(); Raise(); Raise(nameof(ReceivingText)); }
    }
    private string? _sampleName;
    public string ReceivingText => Receiving ? $"Visible as “{_sampleName ?? Identity?.Name}” · receiving on" : "Receiving is off: others can't send to this PC";
    public bool NoDevices => Devices.Count == 0;

    private bool _firewallMissing;
    /// <summary>The inbound rule for this exe is missing (first run skipped, or the app moved).</summary>
    public bool FirewallMissing { get => _firewallMissing; set => Set(ref _firewallMissing, value); }

    public void CheckFirewall() => Task.Run(() =>
    {
        var ok = Firewall.RuleExists();
        _ui.InvokeAsync(() => FirewallMissing = !ok);
    });

    public void FixFirewall() => Task.Run(() =>
    {
        var ok = Firewall.RequestAdd();
        _ui.InvokeAsync(() => FirewallMissing = !ok);
        if (!ok) Say("The firewall rule wasn't added. Phones may not reach this PC until it is allowed.", true);
    });
    public bool NoTransfers => Transfers.Count == 0;
    public string SaveFolder => Settings.SaveFolder;

    /// <summary>Shows a short message in the window, or as a toast when the window is hidden.</summary>
    public void Say(string message, bool error = false)
    {
        _ui.InvokeAsync(() =>
        {
            Notice = message;
            NoticeIsError = error;
            var w = Application.Current.MainWindow;
            if (w == null || !w.IsVisible || w.WindowState == WindowState.Minimized)
                Notifier.Show(error ? "Nearby Nest: problem" : "Nearby Nest", message);
        });
    }

    // ---------- start / stop ----------

    /// <summary>Fills the window with made-up devices and transfers for the README screenshot (--screenshot). Starts no networking.</summary>
    public void LoadSample()
    {
        _sampleName = "Living room PC";
        Settings.Receiving = true;
        var now = new DateTime(2026, 12, 11, 18, 40, 0);
        DeviceVm Dev(string id, string name, string type, bool paired)
        {
            var d = new DeviceVm(id) { Name = name, DeviceType = type };
            d.Seen = new NearbyDevice(id, name, type, "192.168.1.30", 47800, "", 1, DateTime.Now);
            if (paired) d.Trusted = new TrustedDevice(id, name, type, "00");
            return d;
        }
        Devices.Add(Dev("p1", "Galaxy S24", "phone", true));
        Devices.Add(Dev("p2", "Pixel 8", "phone", true));
        Devices.Add(Dev("p3", "Kitchen tablet", "tablet", false));

        var photos = new TransferVm("t1", false, "p1", "Galaxy S24",
            Enumerable.Range(0, 48).Select(i => (i, $"Holiday photos/IMG_{2040 + i}.jpg", 6_300_000L))) { StartedAt = now };
        for (int i = 0; i < 31; i++) photos.Files[i].Done = true;
        photos.State = TransferState.Transferring;
        photos.SetSample(196_000_000, 38_500_000);
        var plan = new TransferVm("t2", true, "p1", "Galaxy S24", [(0, "Project plan.pdf", 2_400_000L)]) { StartedAt = now.AddHours(-1) };
        plan.Files[0].Done = true; plan.State = TransferState.Complete;
        var video = new TransferVm("t3", false, "p2", "Pixel 8", [(0, "Concert.mp4", 1_900_000_000L)]) { StartedAt = now.AddDays(-1) };
        video.Files[0].Done = true; video.State = TransferState.Complete;
        Transfers.Add(photos); Transfers.Add(plan); Transfers.Add(video);
        Raise(nameof(ReceivingText));
    }

    public void Start()
    {
        Identity = DeviceIdentity.LoadOrCreate(AppPaths.Data, Settings.DeviceName, "pc", AppVersion,
            b => ProtectedData.Protect(b, null, DataProtectionScope.CurrentUser),
            b => ProtectedData.Unprotect(b, null, DataProtectionScope.CurrentUser));
        if (Identity.Name != Settings.DeviceName) Identity.SaveName(AppPaths.Data, Settings.DeviceName);
        Trust = new FileTrustStore(Path.Combine(AppPaths.Data, "trusted.json"));
        Trust.Changed += () => _ui.InvokeAsync(RefreshDevices);
        LastSeen = new LastSeen(Path.Combine(AppPaths.Data, "lastseen.json"));
        _client = new NestClient(Identity, Trust);
        UseSaveFolder(Settings.SaveFolder);

        foreach (var h in History.Load()) Transfers.Add(TransferVm.FromHistory(h));
        Transfers.CollectionChanged += (_, _) => Raise(nameof(NoTransfers));
        Devices.CollectionChanged += (_, _) => Raise(nameof(NoDevices));

        _server = new NestServer(Identity, Trust, _store, this, Settings.Port).Start();
        StartDiscovery();
        RefreshDevices();
        _timer.Tick += (_, _) => Tick();
        _timer.Start();
        Notifier.Activated += OnToast;
        Raise(nameof(ReceivingText));
    }

    private void StartDiscovery()
    {
        var beacon = new Beacon(Identity.Id, Identity.Name, "pc", _server!.Port, Identity.Fingerprint[..16]);
        try
        {
            _udp = new UdpDiscovery(beacon, OnSeen);
            _udp.Start();
        }
        catch (Exception)
        {
            _udp = null;
            Banner = $"Another app is using UDP port {ProtocolConstants.BeaconPort}. Nearby devices may not appear; mDNS discovery still runs.";
        }
        _mdns = new Mdns(Identity.Id, OnSeen);
        _mdns.Register(Identity.Name, Identity.Id, "pc", Identity.Fingerprint, _server.Port);
        _mdns.StartBrowsing();
    }

    private void StopDiscovery()
    {
        _udp?.Dispose(); _udp = null;
        _mdns?.Dispose(); _mdns = null;
    }

    public void UseSaveFolder(string folder)
    {
        Directory.CreateDirectory(folder);
        var fs = new FileSystemStore(folder);
        try { fs.Cleanup(TimeSpan.FromHours(24)); } catch { }
        _store.Inner = fs;
        Raise(nameof(SaveFolder));
    }

    public void Rename(string name)
    {
        name = name.Trim();
        if (name.Length == 0 || name == Identity.Name) return;
        Settings.DeviceName = name; Settings.Save();
        Identity.SaveName(AppPaths.Data, name);
        StopDiscovery();
        StartDiscovery();
        Raise(nameof(ReceivingText));
    }

    private void Tick()
    {
        if (_table.Expire()) RefreshDevices();
        else if (++_ticks % 30 == 0) LastSeen?.Touch(Devices.Where(d => d.Paired && d.Online).Select(d => d.Id).ToList());
        var net = Errors.NetworkProblem();
        if (net != null) Banner = net;
        else if (Banner != null && Banner.StartsWith("This PC isn't connected")) Banner = null;
    }

    private void OnSeen(NearbyDevice d)
    {
        if (_table.Seen(d)) _ui.InvokeAsync(RefreshDevices);
    }

    /// <summary>Merges nearby and paired devices into the card list, keeping existing card objects.</summary>
    public void RefreshDevices()
    {
        var seen = _table.List().ToDictionary(d => d.Id);
        var trusted = Trust.All().ToDictionary(d => d.Id);
        LastSeen?.Touch(seen.Keys.Where(trusted.ContainsKey).ToList());
        var ids = seen.Keys.Union(trusted.Keys).ToHashSet();
        foreach (var gone in Devices.Where(d => !ids.Contains(d.Id)).ToList()) Devices.Remove(gone);
        foreach (var id in ids)
        {
            var vm = Devices.FirstOrDefault(d => d.Id == id);
            if (vm == null) { vm = new DeviceVm(id); Devices.Add(vm); }
            seen.TryGetValue(id, out var s);
            trusted.TryGetValue(id, out var t);
            vm.Seen = s;
            vm.Trusted = t;
            vm.Name = s?.Name ?? t!.Name;
            vm.DeviceType = s?.DeviceType ?? t!.DeviceType;
        }
        var order = Devices.OrderBy(d => d.Paired && d.Online ? 0 : d.Online ? 1 : 2)
            .ThenBy(d => d.Name, StringComparer.OrdinalIgnoreCase).ToList();
        for (int i = 0; i < order.Count; i++)
        {
            var cur = Devices.IndexOf(order[i]);
            if (cur != i) Devices.Move(cur, i);
        }
    }

    public IReadOnlyList<DeviceVm> SendTargets => Devices.Where(d => d.Paired && d.Online && !d.IdentityChanged).ToList();

    // ---------- pairing (this PC asks) ----------

    public void Pair(DeviceVm d, Window owner)
    {
        if (d.Seen is not { } seen) { Say(Errors.Unreachable(d.Name), true); return; }
        if (d.Busy) return;
        d.Busy = true;
        Task.Run(() =>
        {
            try
            {
                var dev = _client.Pair(seen.Host, seen.Port, () => _ui.Invoke(() => PinEntryWindow.Ask(owner, d.Name)));
                Say($"Paired with {dev.Name}. You can send files now.");
            }
            catch (PairingException e) when (e.Reason == PairingException.Cancelled) { }
            catch (Exception e) { Say(Errors.Describe(e, d.Name), true); }
            finally { _ui.InvokeAsync(() => { d.Busy = false; RefreshDevices(); }); }
        });
    }

    public void Unpair(DeviceVm d)
    {
        var seen = d.Seen;
        Task.Run(() =>
        {
            _client.Unpair(d.Id, seen?.Host, seen?.Port);
            Say($"Unpaired {d.Name}.");
        });
    }

    /// <summary>Removes every paired device that isn't on the network right now. Returns how many were removed.</summary>
    public int RemoveOffline()
    {
        var online = Devices.Where(d => d.Online).Select(d => d.Id).ToHashSet();
        var gone = Trust.All().Where(t => !online.Contains(t.Id)).Select(t => t.Id).ToList();
        foreach (var id in gone) Trust.Remove(id);
        LastSeen?.Forget(gone);
        if (gone.Count > 0) Say(gone.Count == 1 ? "Removed 1 offline device." : $"Removed {gone.Count} offline devices.");
        return gone.Count;
    }

    public void SetAutoAccept(string deviceId, bool on)
    {
        if (Trust.ById(deviceId) is { } t) Trust.Put(t with { AutoAccept = on });
    }

    // ---------- pairing (another device asks) ----------

    public bool OnPairingRequest(Hello peer, string pin)
    {
        if (_pinWindows.TryGetValue(peer.Id, out var existing))
        {
            _ui.InvokeAsync(() => existing.Close());
            _pinWindows.TryRemove(peer.Id, out _);
        }
        _ui.Invoke(() =>
        {
            var w = new PinDisplayWindow(peer.Name, pin);
            w.Closed += (_, _) => _pinWindows.TryRemove(new KeyValuePair<string, PinDisplayWindow>(peer.Id, w));
            _pinWindows[peer.Id] = w;
            w.Show();
            w.Activate();
            Notifier.Show($"{peer.Name} wants to pair", $"Enter PIN {pin[..3]} {pin[3..]} on {peer.Name}.");
        });
        return true;
    }

    public void OnPaired(TrustedDevice device)
    {
        _ui.InvokeAsync(() =>
        {
            if (_pinWindows.TryRemove(device.Id, out var w)) w.Close();
            RefreshDevices();
        });
        Say($"Paired with {device.Name}.");
    }

    public void OnPairingFailed(Hello peer, string reason)
    {
        _ui.InvokeAsync(() =>
        {
            if (!_pinWindows.TryGetValue(peer.Id, out var w)) return;
            if (reason == PairingException.WrongPin) w.ShowWrongPin();
            else { _pinWindows.TryRemove(peer.Id, out _); w.Close(); Say(Errors.Pairing(reason, peer.Name), true); }
        });
    }

    public void OnUnpairedByPeer(string deviceId) => _ui.InvokeAsync(RefreshDevices);

    public void OnError(string message) { /* connection-level noise (port scans, dropped sockets) is not shown */ }

    // ---------- receiving ----------

    public bool OnOffer(TrustedDevice peer, Offer offer)
    {
        if (!Receiving) return false;
        if (offer.Kind == Offer.KindText) return true;
        if (peer.AutoAccept) return true;
        var tcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        _pendingOffers[offer.TransferId] = tcs;
        var paths = offer.Items.Select(i => i.Path).ToList();
        var summary = $"{Format.Count(offer.Items.Count, "file")} · {Format.Bytes(offer.TotalSize)}";
        IncomingWindow? window = null;
        _ui.Invoke(() =>
        {
            window = new IncomingWindow(peer.Name, TransferVm.Describe(paths, offer.TotalSize), summary, paths, Settings.SaveFolder,
                ok => Decide(offer.TransferId, ok),
                always => { if (always) SetAutoAccept(peer.Id, true); });
            window.Show();
            window.Activate();
            Notifier.ShowIncoming(offer.TransferId, $"{peer.Name} wants to send {summary}", TransferVm.Describe(paths, offer.TotalSize));
        });
        bool ok;
        try { ok = tcs.Task.Wait(TimeSpan.FromMinutes(2)) && tcs.Task.Result; }
        finally
        {
            _pendingOffers.TryRemove(offer.TransferId, out _);
            Notifier.Remove(offer.TransferId);
            _ui.InvokeAsync(() => window?.CloseQuietly());
        }
        return ok;
    }

    private void Decide(string transferId, bool accept)
    {
        if (_pendingOffers.TryGetValue(transferId, out var tcs)) tcs.TrySetResult(accept);
    }

    private void OnToast(string action, string id)
    {
        switch (action)
        {
            case "accept": Decide(id, true); break;
            case "decline": Decide(id, false); break;
            default: _ui.InvokeAsync(() => (Application.Current as App)?.ShowMain()); break;
        }
    }

    public void OnText(TrustedDevice peer, string text)
    {
        _ui.InvokeAsync(() =>
        {
            var w = new TextWindow(peer.Name, text);
            w.Show();
            w.Activate();
        });
    }

    private TransferVm? Find(string id) => Transfers.FirstOrDefault(t => t.Id == id);

    public void OnStarted(TrustedDevice peer, Offer offer, long alreadyVerifiedBytes)
    {
        _ui.Invoke(() =>
        {
            var vm = Find(offer.TransferId);
            if (vm == null)
            {
                vm = new TransferVm(offer.TransferId, false, peer.Id, peer.Name, offer.Items.Select(i => (i.Index, i.Path, i.Size)))
                { SaveFolder = Settings.SaveFolder };
                Transfers.Insert(0, vm);
            }
            vm.CancelAction = () => _server?.Session(offer.TransferId)?.Cancel();
            vm.Error = null;
            vm.ResetSpeed(alreadyVerifiedBytes);
            vm.State = TransferState.Transferring;
        });
    }

    public void OnProgress(string transferId, long verifiedBytes, long totalBytes) => _ui.InvokeAsync(() => Find(transferId)?.Report(verifiedBytes));

    public void OnFileReceived(string transferId, int index, string location, string fileHash) =>
        _ui.InvokeAsync(() => Find(transferId)?.MarkDelivered(index, location));

    public void OnComplete(string transferId)
    {
        _ui.InvokeAsync(() =>
        {
            var vm = Find(transferId);
            if (vm == null) return;
            vm.Finish(TransferState.Complete);
            SaveHistory();
            Notifier.Show($"Received from {vm.PeerName}", $"{vm.Title}. Every file was checked and is an exact copy.");
        });
    }

    public void OnFailed(string transferId, string reason, bool resumable)
    {
        _ui.InvokeAsync(() =>
        {
            var vm = Find(transferId);
            if (vm == null) return;
            var text = reason == "cancelled" ? null : DescribeReceiveFailure(reason);
            vm.Finish(reason == "cancelled" ? TransferState.Cancelled : resumable ? TransferState.Paused : TransferState.Failed, text);
            SaveHistory();
            if (text != null) Say($"Receiving from {vm.PeerName} stopped: {text}", true);
        });
    }

    private static string DescribeReceiveFailure(string reason) => reason switch
    {
        ErrorCodes.DiskFull or "disk_full" => "this PC is out of disk space",
        ErrorCodes.PermissionDenied => "Windows denied writing to the save folder",
        _ when reason.StartsWith("connection lost") => "the connection dropped",
        _ => reason,
    };

    // ---------- sending ----------

    public void SendPaths(DeviceVm d, IReadOnlyList<string> paths)
    {
        if (!CanSendTo(d)) return;
        var seen = d.Seen!;
        Task.Run(() =>
        {
            List<FileSendItem> items;
            try { items = FileSendItem.Collect(paths); }
            catch (Exception e) { Say(Errors.Describe(e, d.Name), true); return; }
            if (items.Count == 0) { Say("Nothing to send: the folders you chose are empty.", true); return; }
            if (items.Count > ProtocolConstants.MaxItems) { Say($"That's {items.Count} files; the limit is {ProtocolConstants.MaxItems} per transfer. Send fewer at once, or zip the folder.", true); return; }
            var listener = new SendListener(this);
            var session = _client.NewSend(seen.Host, seen.Port, d.Id, items, listener);
            TransferVm vm = null!;
            _ui.Invoke(() =>
            {
                vm = new TransferVm(session.TransferId, true, d.Id, d.Name, session.Offer.Items.Select(i => (i.Index, i.Path, i.Size)))
                { Items = items, Send = session, CancelAction = session.Cancel };
                Transfers.Insert(0, vm);
            });
            listener.Vm = vm;
            session.Run();
        });
    }

    public void Resume(TransferVm vm)
    {
        var d = Devices.FirstOrDefault(x => x.Id == vm.PeerId);
        if (d == null || !CanSendTo(d) || vm.Items == null) return;
        var seen = d.Seen!;
        var listener = new SendListener(this) { Vm = vm };
        var session = _client.NewSend(seen.Host, seen.Port, d.Id, vm.Items, listener, vm.Id);
        vm.Send = session;
        vm.CancelAction = session.Cancel;
        vm.Error = null;
        vm.State = TransferState.Waiting;
        Task.Run(() => session.Run(resume: true));
    }

    public void Cancel(TransferVm vm)
    {
        if (_pendingOffers.TryGetValue(vm.Id, out var tcs)) tcs.TrySetResult(false);
        var a = vm.CancelAction;
        if (a != null) Task.Run(a);
        if (vm.State == TransferState.Paused) { vm.Finish(TransferState.Cancelled); SaveHistory(); }
    }

    public void SendText(DeviceVm d, string text)
    {
        if (!CanSendTo(d) || string.IsNullOrEmpty(text)) return;
        if (System.Text.Encoding.UTF8.GetByteCount(text) > ProtocolConstants.MaxTextBytes) { Say("That text is too long (64 KB max). Save it to a file and send the file.", true); return; }
        var seen = d.Seen!;
        Task.Run(() =>
        {
            try
            {
                var declined = _client.SendText(seen.Host, seen.Port, d.Id, text);
                Say(declined == null ? $"Text sent to {d.Name}." : Errors.Decline(declined, d.Name), declined != null);
            }
            catch (Exception e) { Say(Errors.Describe(e, d.Name), true); }
        });
    }

    private bool CanSendTo(DeviceVm d)
    {
        if (!d.Paired) { Say($"Pair with {d.Name} first.", true); return false; }
        if (d.IdentityChanged) { Say(Errors.Describe(new ProtocolException(ErrorCodes.IdentityChanged, ""), d.Name), true); return false; }
        if (!d.Online) { Say(Errors.Unreachable(d.Name), true); return false; }
        return true;
    }

    public void ClearHistory()
    {
        foreach (var t in Transfers.Where(t => t.IsFinished).ToList()) Transfers.Remove(t);
        SaveHistory();
    }

    public void SaveHistory() => History.Save(Transfers.Where(t => t.IsFinished || t.State == TransferState.Paused).Select(t => t.ToHistory()));

    private sealed class SendListener(MainViewModel app) : ISendListener
    {
        public TransferVm Vm = null!;
        private Dispatcher Ui => app._ui;

        public void OnWaitingForAccept() => Ui.InvokeAsync(() => Vm.State = TransferState.Waiting);
        public void OnAccepted(long alreadyDeliveredBytes) => Ui.InvokeAsync(() => { Vm.ResetSpeed(alreadyDeliveredBytes); Vm.State = TransferState.Transferring; });
        public void OnProgress(long sentBytes, long totalBytes) => Vm.Report(sentBytes);
        public void OnFileDelivered(int index, string fileHash) => Ui.InvokeAsync(() => Vm.MarkDelivered(index, null));
        public void OnComplete() => Ui.InvokeAsync(() =>
        {
            Vm.Finish(TransferState.Complete);
            app.SaveHistory();
            Notifier.Show($"Sent to {Vm.PeerName}", $"{Vm.Title}. {Vm.PeerName} confirmed every file is an exact copy.");
        });
        public void OnDeclined(string reason) => Ui.InvokeAsync(() =>
        {
            Vm.Finish(TransferState.Declined, Errors.Decline(reason, Vm.PeerName));
            app.SaveHistory();
            if (reason != Decline.User) app.Say(Errors.Decline(reason, Vm.PeerName), true);
        });
        public void OnFailed(string reason, bool resumable) => Ui.InvokeAsync(() =>
        {
            if (reason == "cancelled") Vm.Finish(TransferState.Cancelled);
            else
            {
                var text = reason.StartsWith("connection lost") || reason.Contains("timed out") ? "the connection dropped" : reason;
                Vm.Finish(resumable ? TransferState.Paused : TransferState.Failed, text);
                app.Say($"Sending to {Vm.PeerName} stopped: {text}" + (resumable ? ". Press Resume when it's back." : ""), true);
            }
            app.SaveHistory();
        });
    }

    public void Dispose()
    {
        _timer.Stop();
        foreach (var t in Transfers.Where(t => t.IsActive).ToList()) t.CancelAction?.Invoke();
        SaveHistory();
        StopDiscovery();
        _server?.Dispose();
    }
}

/// <summary>Lets the save folder change while the server keeps running.</summary>
internal sealed class StoreProxy : IReceiveStore
{
    public volatile IReceiveStore Inner = null!;
    public long FreeBytes() => Inner.FreeBytes();
    public bool TopLevelExists(string name) => Inner.TopLevelExists(name);
    public IPartialFile OpenPartial(string peerId, string transferId, int index, IReadOnlyList<string> segments, long size) =>
        Inner.OpenPartial(peerId, transferId, index, segments, size);
    public ResumeState? LoadResume(string peerId, string transferId) => Inner.LoadResume(peerId, transferId);
    public void SaveResume(ResumeState state) => Inner.SaveResume(state);
    public void DeleteResume(string peerId, string transferId) => Inner.DeleteResume(peerId, transferId);
}
