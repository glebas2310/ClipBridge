namespace Bridge.Core;

public record Peer(string Id, string Name, DateTimeOffset Added);
public record Address(string Ip, string Network, string Qr);
public record PairRequest(string Name, string Code, string Id);
public record Connection(string Id, string Name, string Ip, string Network, int? LatencyMs, bool RemotePaused);
public record Clip(string Text, string? Html = null);
public enum FileKind { File, Image, Clipboard }
public record Receipt(string Path, FileKind Kind);
public enum Stage { Queued, Active, Verifying, Complete, Failed }
public record Transfer(string Id, string Name, bool Sending, long Size, long Bytes, double BytesPerSecond, Stage Stage, string? Error = null, string? Path = null);
public sealed partial class BridgeServer : IDisposable
{
    // Network events can run on background threads. Marshal to the dispatcher.
    public event Action? Changed; // addresses, connection, paused, peers, latency
    public event Action<string>? Error;
    public event Func<PairRequest,Task<bool>>? Confirm;
    public event Action<Clip>? ReceivedClip;
    public event Action<Receipt>? ReceivedFile; // for every file. Kind indicates clipboard action.
    public event Action<Transfer>? Progress;

    public const int Port = 45731;
    public int ListeningPort => ((System.Net.IPEndPoint)_listener.LocalEndpoint).Port;
    public string Name => Environment.MachineName;
    public Connection? Connected => _connection;
    public IReadOnlyList<Peer> Peers => _identity.Peers;
    public IReadOnlyList<Address> Addresses => _addresses;
    public bool Paused => _paused;
    public bool CanSend => Connected is {RemotePaused:false} && !Paused && _live is {Stopped:false};
    public string SaveFolder { get; set; }
}
