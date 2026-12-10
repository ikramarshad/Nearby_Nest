using System.Net;
using System.Runtime.InteropServices;
using NearbyNest.Core.Discovery;
using NearbyNest.Core.Protocol;

namespace NearbyNest.App.Services;

/// <summary>
/// mDNS / DNS-SD through the DNS service API built into Windows 10 1809 and later (dnsapi.dll).
/// Announces this device as _nearbynest._tcp and browses for others. Best effort: UDP beacons run alongside.
/// </summary>
public sealed class Mdns : IDisposable
{
    private const uint Version1 = 1;
    private const ushort DnsTypePtr = 12;

    [StructLayout(LayoutKind.Sequential)]
    private struct DNS_SERVICE_CANCEL { public IntPtr reserved; }

    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate void RegisterComplete(uint status, IntPtr context, IntPtr instance);
    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate void BrowseCallback(uint status, IntPtr context, IntPtr dnsRecord);
    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate void ResolveComplete(uint status, IntPtr context, IntPtr instance);

    [StructLayout(LayoutKind.Sequential)]
    private struct DNS_SERVICE_REGISTER_REQUEST
    {
        public uint Version;
        public uint InterfaceIndex;
        public IntPtr pServiceInstance;
        public IntPtr pRegisterCompletionCallback;
        public IntPtr pQueryContext;
        public IntPtr hCredentials;
        public int unicastEnabled;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DNS_SERVICE_BROWSE_REQUEST
    {
        public uint Version;
        public uint InterfaceIndex;
        public IntPtr QueryName;
        public IntPtr pBrowseCallback;
        public IntPtr pQueryContext;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DNS_SERVICE_RESOLVE_REQUEST
    {
        public uint Version;
        public uint InterfaceIndex;
        public IntPtr QueryName;
        public IntPtr pResolveCompletionCallback;
        public IntPtr pQueryContext;
    }

    [DllImport("dnsapi.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr DnsServiceConstructInstance(string pServiceName, string pHostName, IntPtr pIp4, IntPtr pIp6,
        ushort wPort, ushort wPriority, ushort wWeight, uint dwPropertiesCount, string[] keys, string[] values);
    [DllImport("dnsapi.dll")] private static extern void DnsServiceFreeInstance(IntPtr instance);
    [DllImport("dnsapi.dll")] private static extern uint DnsServiceRegister(ref DNS_SERVICE_REGISTER_REQUEST req, IntPtr cancel);
    [DllImport("dnsapi.dll")] private static extern uint DnsServiceDeRegister(ref DNS_SERVICE_REGISTER_REQUEST req, IntPtr cancel);
    [DllImport("dnsapi.dll")] private static extern uint DnsServiceBrowse(ref DNS_SERVICE_BROWSE_REQUEST req, ref DNS_SERVICE_CANCEL cancel);
    [DllImport("dnsapi.dll")] private static extern uint DnsServiceBrowseCancel(ref DNS_SERVICE_CANCEL cancel);
    [DllImport("dnsapi.dll")] private static extern uint DnsServiceResolve(ref DNS_SERVICE_RESOLVE_REQUEST req, ref DNS_SERVICE_CANCEL cancel);
    [DllImport("dnsapi.dll")] private static extern void DnsRecordListFree(IntPtr list, int freeType);

    private const uint DNS_REQUEST_PENDING = 9506;

    // Delegates are kept in fields so the GC cannot collect them while Windows holds the pointers.
    private readonly RegisterComplete _onRegistered = (_, _, _) => { };
    private readonly BrowseCallback _onBrowse;
    private readonly ResolveComplete _onResolve;
    private readonly string _ownId;
    private readonly Action<NearbyDevice> _onDevice;
    private IntPtr _instance;
    private DNS_SERVICE_REGISTER_REQUEST _reg;
    private DNS_SERVICE_CANCEL _browseCancel;
    private IntPtr _queryName;
    private bool _browsing;
    private readonly HashSet<string> _resolving = [];

    public Mdns(string ownId, Action<NearbyDevice> onDevice)
    {
        _ownId = ownId;
        _onDevice = onDevice;
        _onBrowse = OnBrowse;
        _onResolve = OnResolve;
    }

    public static string ServiceDomain => ProtocolConstants.ServiceType + ".local";

    public void Register(string name, string id, string deviceType, string fingerprint, int port)
    {
        try
        {
            var safe = new string(name.Select(c => c == '.' ? '-' : c).ToArray());
            var txt = Beacon.Txt(id, deviceType, fingerprint);
            _instance = DnsServiceConstructInstance($"{safe}.{ServiceDomain}", Environment.MachineName + ".local",
                IntPtr.Zero, IntPtr.Zero, (ushort)port, 0, 0, (uint)txt.Count, txt.Keys.ToArray(), txt.Values.ToArray());
            if (_instance == IntPtr.Zero) return;
            _reg = new DNS_SERVICE_REGISTER_REQUEST
            {
                Version = Version1,
                pServiceInstance = _instance,
                pRegisterCompletionCallback = Marshal.GetFunctionPointerForDelegate(_onRegistered),
            };
            DnsServiceRegister(ref _reg, IntPtr.Zero);
        }
        catch (Exception) { /* older Windows: UDP discovery still works */ }
    }

    public void StartBrowsing()
    {
        if (_browsing) return;
        try
        {
            _queryName = Marshal.StringToHGlobalUni(ServiceDomain);
            var req = new DNS_SERVICE_BROWSE_REQUEST
            {
                Version = Version1,
                QueryName = _queryName,
                pBrowseCallback = Marshal.GetFunctionPointerForDelegate(_onBrowse),
            };
            _browseCancel = default;
            _browsing = DnsServiceBrowse(ref req, ref _browseCancel) == DNS_REQUEST_PENDING;
        }
        catch { _browsing = false; }
    }

    public void StopBrowsing()
    {
        if (!_browsing) return;
        try { DnsServiceBrowseCancel(ref _browseCancel); } catch { }
        _browsing = false;
        lock (_resolving) _resolving.Clear();
    }

    private void OnBrowse(uint status, IntPtr context, IntPtr record)
    {
        try
        {
            for (var r = record; r != IntPtr.Zero; r = Marshal.ReadIntPtr(r))
            {
                // DNS_RECORDW: pNext, pName, wType (ushort) at 2*IntPtr.Size, Data at 32 on 64-bit / 24 on 32-bit.
                ushort type = (ushort)Marshal.ReadInt16(r, 2 * IntPtr.Size);
                if (type != DnsTypePtr) continue;
                int dataOffset = IntPtr.Size == 8 ? 32 : 24;
                var instanceName = Marshal.PtrToStringUni(Marshal.ReadIntPtr(r, dataOffset));
                if (string.IsNullOrEmpty(instanceName)) continue;
                lock (_resolving) if (!_resolving.Add(instanceName)) continue;
                Resolve(instanceName);
            }
        }
        catch { }
        finally
        {
            if (record != IntPtr.Zero) try { DnsRecordListFree(record, 1); } catch { }
        }
    }

    private void Resolve(string instanceName)
    {
        var name = Marshal.StringToHGlobalUni(instanceName);
        var req = new DNS_SERVICE_RESOLVE_REQUEST
        {
            Version = Version1,
            QueryName = name,
            pResolveCompletionCallback = Marshal.GetFunctionPointerForDelegate(_onResolve),
            pQueryContext = name,
        };
        var cancel = new DNS_SERVICE_CANCEL();
        if (DnsServiceResolve(ref req, ref cancel) != DNS_REQUEST_PENDING) Marshal.FreeHGlobal(name);
    }

    private void OnResolve(uint status, IntPtr context, IntPtr inst)
    {
        string? instanceName = null;
        try
        {
            instanceName = Marshal.PtrToStringUni(context);
            if (status != 0 || inst == IntPtr.Zero) return;
            int p = IntPtr.Size;
            // DNS_SERVICE_INSTANCE: name, host, ip4*, ip6*, wPort, wPriority, wWeight, dwPropertyCount, keys, values, ifIndex
            var ip4Ptr = Marshal.ReadIntPtr(inst, 2 * p);
            ushort port = (ushort)Marshal.ReadInt16(inst, 4 * p);
            int countOffset = 4 * p + 8;
            uint count = (uint)Marshal.ReadInt32(inst, countOffset);
            int keysOffset = p == 8 ? 48 : 28;
            var keys = Marshal.ReadIntPtr(inst, keysOffset);
            var values = Marshal.ReadIntPtr(inst, keysOffset + p);
            var txt = new Dictionary<string, string>();
            for (int i = 0; i < count; i++)
            {
                var k = Marshal.PtrToStringUni(Marshal.ReadIntPtr(keys, i * p));
                var v = Marshal.PtrToStringUni(Marshal.ReadIntPtr(values, i * p));
                if (k != null) txt[k] = v ?? "";
            }
            if (ip4Ptr == IntPtr.Zero || !txt.TryGetValue("id", out var id) || id == _ownId) return;
            var ip = new IPAddress(BitConverter.GetBytes(Marshal.ReadInt32(ip4Ptr)));
            var name = instanceName?.Split('.')[0] ?? "Device";
            _onDevice(new NearbyDevice(id, name, txt.GetValueOrDefault("t", "phone"), ip.ToString(), port,
                txt.GetValueOrDefault("fp", ""), int.TryParse(txt.GetValueOrDefault("v"), out var v2) ? v2 : 1, DateTime.UtcNow));
        }
        catch { }
        finally
        {
            if (inst != IntPtr.Zero) try { DnsServiceFreeInstance(inst); } catch { }
            if (context != IntPtr.Zero) Marshal.FreeHGlobal(context);
            // Allow a fresh resolve on the next announcement, so address changes are picked up.
            if (instanceName != null) lock (_resolving) _resolving.Remove(instanceName);
        }
    }

    public void Dispose()
    {
        StopBrowsing();
        try
        {
            if (_instance != IntPtr.Zero)
            {
                DnsServiceDeRegister(ref _reg, IntPtr.Zero);
                DnsServiceFreeInstance(_instance);
                _instance = IntPtr.Zero;
            }
        }
        catch { }
        if (_queryName != IntPtr.Zero) { Marshal.FreeHGlobal(_queryName); _queryName = IntPtr.Zero; }
    }
}
