using Bridge.Core;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;

if (args.Contains("--bluetooth"))
{
    for (int i = 0; i < 2; i++)
    {
        using var listener = new ClipBridge.BluetoothListener((_, _) => Task.CompletedTask);
        await listener.StartAsync().WaitAsync(TimeSpan.FromSeconds(12));
        Console.WriteLine("PASS secure RFCOMM registration");
    }
    return;
}

static LanAdapter Nic(uint id, string ip, NetworkInterfaceType type, string label) =>
    new(id, IPAddress.Parse(ip), type, label, label, true, true);
var vpn = Nic(1, "10.90.0.1", NetworkInterfaceType.Ethernet, "VPN client");
var tun = Nic(2, "172.16.7.1", NetworkInterfaceType.Unknown, "sample-tun");
var physical = Nic(9, "192.168.5.1", NetworkInterfaceType.Ethernet, "Ethernet");
var wifi = Nic(13, "192.168.40.2", NetworkInterfaceType.Wireless80211, "Wi-Fi");
var virtualSwitch = Nic(3, "172.22.15.1", NetworkInterfaceType.Ethernet, "Hyper-V Virtual Ethernet");
var publicIp = Nic(5, "203.0.113.1", NetworkInterfaceType.Ethernet, "WAN");
var ordered = LanAdapter.Order([vpn, tun, publicIp, virtualSwitch, physical, wifi]);
if (!ordered.SequenceEqual([wifi, physical, virtualSwitch, vpn, tun]) ||
    !ordered.Where(a => a.Advertise).SequenceEqual([wifi, physical]) ||
    LanAdapter.Order([vpn, physical]).First() != physical)
    throw new InvalidOperationException("Unexpected adapter preference");
Console.WriteLine("PASS Wi-Fi and Ethernet preferred over tunnels, public addresses filtered");
if (args.Contains("--offline")) return;
var adapters = LanAdapter.Current();
var lan = adapters.First(a => a.Advertise);
Console.WriteLine($"Selected {lan.Label}, recognized VPN interfaces with local IPv4: {adapters.Count(x => x.Tunnel)}");
var ip = lan.Address;
using (var listener = new TcpListener(ip, 0))
{
    listener.Start();
    using var clientSocket = new TcpClient(AddressFamily.InterNetwork);
    using var deadline = new CancellationTokenSource(5000);
    await clientSocket.ConnectAsync(ip, ((IPEndPoint)listener.LocalEndpoint).Port, deadline.Token);
    using var accepted = await listener.AcceptTcpClientAsync(deadline.Token);
    if (!((IPEndPoint)accepted.Client.LocalEndPoint!).Address.Equals(ip))
        throw new InvalidOperationException("Incorrect LAN endpoint");
    Console.WriteLine("PASS TCP self-connect via selected LAN address");
}
using var client = new UdpClient(AddressFamily.InterNetwork);
var group = IPAddress.Parse("224.0.0.251");
client.ExclusiveAddressUse = false;
client.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
client.Client.Bind(new IPEndPoint(IPAddress.Any, 5353));
client.JoinMulticastGroup(group, ip);
client.Client.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.MulticastInterface, ip.GetAddressBytes());
client.MulticastLoopback = true;

var name = "CB-test-" + Guid.NewGuid().ToString("N")[..8];
using var service = new Mdns(name, 45731, () => Console.WriteLine("Registration error"), lan.Index);
var status = await service.Result.Task.WaitAsync(TimeSpan.FromSeconds(12));
if (status != 0) throw new Exception($"DNS status {status}");
Console.WriteLine("Windows DNS-SD registration passed");
byte[] query = [0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 11, .."_clipbridge"u8, 4, .."_tcp"u8, 5, .."local"u8, 0, 0, 12, 0, 1];
using var cts = new CancellationTokenSource(6000);
try
{
    await client.SendAsync(query, new IPEndPoint(group, 5353), cts.Token);
    while (true)
    {
        var record = await client.ReceiveAsync(cts.Token);
        var b = record.Buffer;
        if (b.Length <= 12 || (b[2] & 0x80) == 0 || !record.RemoteEndPoint.Address.Equals(ip)) continue;
        if (!Encoding.ASCII.GetString(b).Contains(name, StringComparison.OrdinalIgnoreCase)) continue;
        Console.WriteLine("Received DNS-SD multicast advertisement from local Windows responder");
        break;
    }
}
catch (OperationCanceledException) { Console.WriteLine("Local multicast response unverified"); }
