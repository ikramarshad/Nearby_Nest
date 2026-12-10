using System.Collections.Concurrent;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using NearbyNest.Core.Crypto;
using NearbyNest.Core.Protocol;

namespace NearbyNest.Core.Net;

/// <summary>This device: ID, display name, and a self-signed ECDSA P-256 certificate with its private key.</summary>
public sealed class DeviceIdentity
{
    public required string Id { get; init; }
    public required string Name { get; set; }
    public string DeviceType { get; init; } = "pc";
    public string AppVersion { get; init; } = "1.0.0";
    public required X509Certificate2 Certificate { get; init; }
    public string Fingerprint => NearbyNest.Core.Crypto.Fingerprint.Of(Certificate.RawData);

    public static X509Certificate2 CreateCertificate(string id)
    {
        using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var req = new CertificateRequest($"CN=NearbyNest {id}", key, HashAlgorithmName.SHA256);
        req.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, false));
        var cert = req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(20));
        // Re-import so the key is usable by SslStream on Windows (ephemeral keys are not).
        return new X509Certificate2(cert.Export(X509ContentType.Pkcs12), (string?)null,
            X509KeyStorageFlags.Exportable | X509KeyStorageFlags.UserKeySet);
    }

    public static DeviceIdentity CreateNew(string name, string deviceType = "pc", string appVersion = "1.0.0")
    {
        var id = Guid.NewGuid().ToString();
        return new DeviceIdentity { Id = id, Name = name, DeviceType = deviceType, AppVersion = appVersion, Certificate = CreateCertificate(id) };
    }

    /// <summary>Loads or creates an identity stored as a PKCS#12 file plus a small JSON file. [protect]/[unprotect] wrap the PFX bytes (DPAPI on Windows).</summary>
    public static DeviceIdentity LoadOrCreate(string dir, string defaultName, string deviceType = "pc", string appVersion = "1.0.0",
        Func<byte[], byte[]>? protect = null, Func<byte[], byte[]>? unprotect = null)
    {
        Directory.CreateDirectory(dir);
        var meta = Path.Combine(dir, "identity.json");
        var pfx = Path.Combine(dir, "identity.pfx");
        if (File.Exists(meta) && File.Exists(pfx))
        {
            var m = JsonSerializer.Deserialize<Dictionary<string, string>>(File.ReadAllText(meta))!;
            var bytes = File.ReadAllBytes(pfx);
            if (unprotect != null) bytes = unprotect(bytes);
            var cert = new X509Certificate2(bytes, (string?)null, X509KeyStorageFlags.Exportable | X509KeyStorageFlags.UserKeySet);
            return new DeviceIdentity { Id = m["id"], Name = m["name"], DeviceType = deviceType, AppVersion = appVersion, Certificate = cert };
        }
        var id = CreateNew(defaultName, deviceType, appVersion);
        var data = id.Certificate.Export(X509ContentType.Pkcs12);
        File.WriteAllBytes(pfx, protect != null ? protect(data) : data);
        File.WriteAllText(meta, JsonSerializer.Serialize(new Dictionary<string, string> { ["id"] = id.Id, ["name"] = id.Name }));
        return id;
    }

    public void SaveName(string dir, string name)
    {
        Name = name;
        File.WriteAllText(Path.Combine(dir, "identity.json"),
            JsonSerializer.Serialize(new Dictionary<string, string> { ["id"] = Id, ["name"] = Name }));
    }

    public Hello Hello() => new(ProtocolConstants.Version, ProtocolConstants.MinVersion, Id, Name, DeviceType, AppVersion);
}

public sealed record TrustedDevice(string Id, string Name, string DeviceType, string Fingerprint, bool AutoAccept = false, long PairedAt = 0);

public interface ITrustStore
{
    TrustedDevice? ById(string id);
    void Put(TrustedDevice device);
    void Remove(string id);
    IReadOnlyList<TrustedDevice> All();
    event Action? Changed;
}

public class MemoryTrustStore : ITrustStore
{
    protected readonly ConcurrentDictionary<string, TrustedDevice> Map = new();
    public event Action? Changed;
    public TrustedDevice? ById(string id) => Map.TryGetValue(id, out var d) ? d : null;
    public virtual void Put(TrustedDevice device) { Map[device.Id] = device; Changed?.Invoke(); }
    public virtual void Remove(string id) { Map.TryRemove(id, out _); Changed?.Invoke(); }
    public IReadOnlyList<TrustedDevice> All() => Map.Values.OrderBy(d => d.Name, StringComparer.OrdinalIgnoreCase).ToList();
}

/// <summary>Trusted devices saved as JSON.</summary>
public sealed class FileTrustStore : MemoryTrustStore
{
    private readonly string _file;
    private readonly object _lock = new();

    public FileTrustStore(string file)
    {
        _file = file;
        if (File.Exists(file))
            foreach (var d in JsonSerializer.Deserialize<List<TrustedDevice>>(File.ReadAllText(file), MessageCodec.Options) ?? [])
                Map[d.Id] = d;
    }

    private void Save()
    {
        lock (_lock)
        {
            Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(_file))!);
            var tmp = _file + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(Map.Values.ToList(), MessageCodec.Options));
            File.Move(tmp, _file, true);
        }
    }

    public override void Put(TrustedDevice device) { Map[device.Id] = device; Save(); base.Put(device); }
    public override void Remove(string id) { Map.TryRemove(id, out _); Save(); base.Remove(id); }
}
