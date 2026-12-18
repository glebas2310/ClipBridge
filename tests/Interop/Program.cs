using Bridge.Core;
using System.Text;
using Windows.Networking.Sockets;

Console.InputEncoding = Console.OutputEncoding = new UTF8Encoding(false);
string root = Directory.CreateTempSubdirectory("ClipBridge-").FullName;
int count = 0, incoming = 0, outgoing = 0;
BridgeServer Start()
{
    var host = new BridgeServer(root, dataFolder: Path.Combine(root, "db"), advertise: false);
    host.Confirm += request =>
    {
        Console.WriteLine(request.Code);
        return Task.FromResult(request.Name == "Interop");
    };
    host.ReceivedClip += clip =>
    {
        Interlocked.Increment(ref count);
        if (clip.Html == "<b>Я</b>") host.SendClip(clip);
    };
    host.ReceivedFile += receipt =>
    {
        if (Path.GetDirectoryName(receipt.Path) != root) Environment.FailFast("Traversal");
        Interlocked.Increment(ref incoming);
        host.SendFile(receipt.Path);
    };
    host.Progress += file =>
    {
        if (file is { Sending: true, Stage: Stage.Complete }) Interlocked.Increment(ref outgoing);
    };
    host.Start();
    return host;
}
var server = Start();
using var serial = new StreamSocketListener();
// Exercise the WinRT stream adapter over an isolated loopback connection.
// Do not require a Bluetooth radio or paired hardware in CI.
serial.ConnectionReceived += async (_, args) =>
{
    using var socket = args.Socket;
    using var stream = new ClipBridge.BluetoothListener.Duplex(socket);
    await server.ServeBluetoothAsync(stream, CancellationToken.None);
};
try
{
    Console.WriteLine(server.ListeningPort);
    while (Console.ReadLine() is { } command)
    {
        if (command == "exit") break;
        switch (command)
        {
            case "serial":
                await serial.BindEndpointAsync(new Windows.Networking.HostName("127.0.0.1"), "");
                Console.WriteLine(serial.Information.LocalPort);
                continue;
            case "pause": server.SetPaused(true); break;
            case "resume": server.SetPaused(false); break;
            case "tie": if (!server.SendClip(new("Windows"))) throw new Exception("Offline"); break;
            case "revoke": server.Revoke(server.Peers.Single().Id); break;
            case "disconnected":
                if (!SpinWait.SpinUntil(() => server.Connected == null, 10000)) throw new TimeoutException();
                break;
            case "restart":
                server.Dispose();
                server = Start();
                Console.WriteLine(server.ListeningPort);
                continue;
            case "batch":
                if (!SpinWait.SpinUntil(() => Volatile.Read(ref outgoing) == 4, 8000)) throw new TimeoutException();
                break;
            case "stats": Console.WriteLine($"{count} {incoming} {outgoing} {server.Peers.Count}"); continue;
            default: throw new InvalidDataException();
        }
        Console.WriteLine("ok");
    }
}
finally
{
    server.Dispose();
    Directory.Delete(root, true);
}
