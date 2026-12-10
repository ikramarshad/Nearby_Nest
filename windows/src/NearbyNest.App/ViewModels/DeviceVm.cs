using NearbyNest.Core.Discovery;
using NearbyNest.Core.Net;

namespace NearbyNest.App.ViewModels;

/// <summary>A device card: a nearby device, a paired device, or both.</summary>
public sealed class DeviceVm(string id) : Observable
{
    public string Id { get; } = id;

    private string _name = "";
    public string Name { get => _name; set => Set(ref _name, value); }

    private string _type = "phone";
    public string DeviceType { get => _type; set { if (Set(ref _type, value)) Raise(nameof(Glyph)); } }
    /// <summary>Segoe MDL2 / Fluent icon: phone, PC or tablet.</summary>
    public string Glyph => DeviceType switch { "pc" => "", "tablet" => "", _ => "" };

    private NearbyDevice? _seen;
    public NearbyDevice? Seen
    {
        get => _seen;
        set { if (Set(ref _seen, value)) { Raise(nameof(Online)); Raise(nameof(Subtitle)); Raise(nameof(IdentityChanged)); } }
    }

    private TrustedDevice? _trusted;
    public TrustedDevice? Trusted
    {
        get => _trusted;
        set { if (Set(ref _trusted, value)) { Raise(nameof(Paired)); Raise(nameof(Subtitle)); Raise(nameof(IdentityChanged)); Raise(nameof(ActionText)); } }
    }

    public bool Online => Seen != null;
    public bool Paired => Trusted != null;

    /// <summary>The device on the network shows a different certificate than the one we paired with.</summary>
    public bool IdentityChanged => Trusted != null && Seen != null && !string.IsNullOrEmpty(Seen.FingerprintPrefix) &&
                                   !Trusted.Fingerprint.StartsWith(Seen.FingerprintPrefix, StringComparison.OrdinalIgnoreCase);

    public string Subtitle => (Paired, Online) switch
    {
        _ when IdentityChanged => "Identity changed · unpair and pair again",
        (true, true) => "Paired · nearby",
        (true, false) => "Paired · not on this network right now",
        (false, true) => "Nearby · not paired",
        _ => "",
    };

    public string ActionText => Paired ? "Send files" : "Pair";

    private bool _busy;
    public bool Busy { get => _busy; set => Set(ref _busy, value); }

    private bool _dropTarget;
    public bool DropTarget { get => _dropTarget; set => Set(ref _dropTarget, value); }
}
