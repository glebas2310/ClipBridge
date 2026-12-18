using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text.RegularExpressions;

namespace Bridge.Core;

internal sealed record LanAdapter(
    uint Index, IPAddress Address, NetworkInterfaceType Type, string Name, string Description,
    bool Gateway, bool Multicast)
{
    // Some VPNs present themselves as Ethernet. Their private address is still
    // selectable explicitly, but it shouldn't be advertised as the PC's LAN IP.
    static readonly Regex TunnelName = new(
        @"vpn|wireguard|wintun|tailscale|zerotier|openconnect|sing[- ]?tun|netbird|(^|[^a-z])(tun|tap|wg)\d*([^a-z]|$)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    static readonly Regex VirtualName = new(
        @"hyper-v|vethernet|vmware|virtualbox|host-only|docker|loopback|wsl",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    public bool Tunnel => Type is NetworkInterfaceType.Tunnel or NetworkInterfaceType.Ppp ||
        TunnelName.IsMatch($"{Name} {Description}");
    bool Virtual => VirtualName.IsMatch($"{Name} {Description}");
    bool Wifi => Type == NetworkInterfaceType.Wireless80211;
    bool Pan => Description.Contains("bluetooth", StringComparison.OrdinalIgnoreCase);
    public string Label => Tunnel ? "VPN" : Wifi ? "Wi-Fi" : Pan ? "Bluetooth PAN" :
        Type == NetworkInterfaceType.Ethernet && !Virtual ? "Ethernet" : Name;
    public bool Advertise => !Tunnel && !Virtual && Multicast && Index > 0;

    public static bool Local(IPAddress address)
    {
        if (address.AddressFamily != AddressFamily.InterNetwork) return false;
        byte[] b = address.GetAddressBytes();
        return IPAddress.IsLoopback(address) || b[0] == 10 || b[0] == 192 && b[1] == 168 ||
               b[0] == 169 && b[1] == 254 || b[0] == 172 && b[1] is >= 16 and <= 31;
    }

    public static LanAdapter[] Order(IEnumerable<LanAdapter> adapters) => adapters
        .Where(a => Local(a.Address) && !IPAddress.IsLoopback(a.Address))
        .OrderBy(a => a.Tunnel)
        .ThenBy(a => a.Virtual)
        .ThenBy(a => a.Address.GetAddressBytes()[0] == 169)
        .ThenByDescending(a => a.Wifi)
        .ThenByDescending(a => a.Gateway)
        .ThenBy(a => a.Index)
        .DistinctBy(a => a.Address).ToArray();

    public static LanAdapter[] Current()
    {
        var result = new List<LanAdapter>();
        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (nic.OperationalStatus != OperationalStatus.Up || nic.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                !nic.Supports(NetworkInterfaceComponent.IPv4)) continue;
            try
            {
                var props = nic.GetIPProperties();
                uint index = (uint)props.GetIPv4Properties().Index;
                foreach (var entry in props.UnicastAddresses)
                {
                    if (entry.Address.AddressFamily != AddressFamily.InterNetwork ||
                        entry.DuplicateAddressDetectionState is DuplicateAddressDetectionState.Duplicate
                            or DuplicateAddressDetectionState.Invalid or DuplicateAddressDetectionState.Tentative) continue;
                    result.Add(new(index, entry.Address, nic.NetworkInterfaceType, nic.Name, nic.Description,
                        props.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork),
                        nic.SupportsMulticast));
                }
            }
            catch (NetworkInformationException) { /* A VPN adapter disappeared during enumeration. */ }
        }
        return Order(result);
    }
}
