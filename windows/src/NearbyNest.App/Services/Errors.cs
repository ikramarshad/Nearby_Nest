using System.IO;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Authentication;
using NearbyNest.Core.Net;
using NearbyNest.Core.Protocol;
using NearbyNest.Core.Transfer;

namespace NearbyNest.App.Services;

/// <summary>Turns exceptions and protocol reasons into sentences a person can act on.</summary>
public static class Errors
{
    public static string Unreachable(string peer) =>
        $"Can't reach {peer}. Make sure it's on the same Wi-Fi network and Nearby Nest is open on it.";

    public static string Describe(Exception e, string peer) => e switch
    {
        PairingException p => Pairing(p.Reason, peer),
        ProtocolException { Code: ErrorCodes.IncompatibleVersion } =>
            $"{peer} runs a version of Nearby Nest that can't talk to this one. Update both apps.",
        ProtocolException { Code: ErrorCodes.IdentityChanged } =>
            $"{peer} now shows a different security identity than when you paired (it may have been reinstalled). Unpair it and pair again.",
        ProtocolException { Code: ErrorCodes.NotPaired } => $"{peer} no longer trusts this PC. Pair again.",
        ProtocolException { Code: ErrorCodes.DiskFull } => $"{peer} is out of storage.",
        ProtocolException { Code: ErrorCodes.PermissionDenied } => $"{peer} couldn't save the files (permission denied).",
        SocketException or OperationCanceledException or TimeoutException => Unreachable(peer),
        AuthenticationException => $"The secure connection to {peer} failed. Try again.",
        UnauthorizedAccessException => "Windows denied access to a file or folder. Check its permissions.",
        IOException io when ReceiveSession.IsDiskFull(io) => "This PC is out of disk space.",
        IOException { InnerException: SocketException } => Unreachable(peer),
        _ => e.Message,
    };

    public static string Pairing(string reason, string peer) => reason switch
    {
        PairingException.WrongPin => $"Wrong PIN. Check the 6 digits shown on {peer} and try again.",
        PairingException.PinExpired => $"The PIN expired or was entered wrong too many times. Start pairing again to get a new one on {peer}.",
        PairingException.Mitm => "Pairing stopped: the connection doesn't match the devices that agreed on the PIN. Someone may be interfering. Try again on a network you trust.",
        PairingException.Refused => $"{peer} refused to pair.",
        PairingException.Cancelled => "Pairing was cancelled.",
        _ => reason,
    };

    public static string Decline(string reason, string peer) => reason switch
    {
        NearbyNest.Core.Protocol.Decline.DiskFull => $"{peer} doesn't have enough free space.",
        NearbyNest.Core.Protocol.Decline.Busy => $"{peer} is busy or not receiving right now.",
        NearbyNest.Core.Protocol.Decline.TooLarge => $"{peer} can't take that many files at once.",
        _ => $"{peer} declined.",
    };

    /// <summary>Null when the PC has a usable network; otherwise what to tell the user.</summary>
    public static string? NetworkProblem()
    {
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;
                if (ni.GetIPProperties().UnicastAddresses.Any(a => a.Address.AddressFamily == AddressFamily.InterNetwork && !a.Address.ToString().StartsWith("169.254.")))
                    return null;
            }
            return "This PC isn't connected to a network. Turn on Wi-Fi or plug in a cable; devices on the same network will appear here.";
        }
        catch { return null; }
    }
}
