using System.Buffers.Binary;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Text;
using static Bridge.Core.Fields;

namespace Bridge.Core;

public sealed partial class BridgeServer
{
    readonly Identity _identity;
    readonly string _stateDir;
    readonly object _gate = new();
    readonly CancellationTokenSource _stop = new();
    readonly TcpListener _listener;
    readonly SemaphoreSlim _slots = new(8);
    readonly SemaphoreSlim _exclusive = new(1);
    readonly List<Job> _jobs = [];
    readonly Queue<long> _prompts = new();
    readonly bool _advertise;
    readonly Dictionary<uint, Mdns> _dns = [];
    readonly object _networkGate = new();
    bool _started;
    volatile bool _paused;
    volatile Connection? _connection;
    volatile Address[] _addresses = [];
    Session? _live;
    int _disposed;

    public BridgeServer(string saveFolder, bool paused = false, string? dataFolder = null, bool advertise = true)
    {
        SaveFolder = saveFolder;
        _paused = paused;
        _stateDir = dataFolder ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ClipBridge");
        _identity = new(_stateDir);
        _advertise = advertise;
        _listener = advertise ? new(IPAddress.Any, Port) : new(IPAddress.Loopback, 0);
        Refresh(null, EventArgs.Empty);
    }

    public void Start()
    {
        _listener.Server.ExclusiveAddressUse = true;
        _listener.Start(12);
        RestoreJobs();
        if (_advertise)
        {
            _started = true;
            NetworkChange.NetworkAddressChanged += Refresh;
            Refresh(null, EventArgs.Empty);
        }
        _ = AcceptLoop();
        _ = Task.Run(Cleanup);
    }

    void Refresh(object? sender, EventArgs _)
    {
        try
        {
            lock (_networkGate)
            {
                if (_disposed != 0) return;
                var adapters = LanAdapter.Current();
                _addresses = adapters.Select(a => new Address(a.Address.ToString(), a.Label,
                    $"clipbridge://pair?v=1&ip={a.Address}&port={Port}&pin={_identity.Pin}")).ToArray();
                if (_started)
                {
                    var local = adapters.Where(a => a.Advertise).Select(a => a.Index).ToHashSet();
                    foreach (var index in _dns.Keys.Except(local).ToArray())
                    {
                        _dns[index].Dispose();
                        _dns.Remove(index);
                    }
                    foreach (var index in local)
                    {
                        if (_dns.ContainsKey(index)) continue;
                        _dns[index] = new Mdns($"{Name}-{_identity.Pin[..6]}", Port,
                            () => Error?.Invoke("Поиск в одной из сетей недоступен. Используйте QR или IP."), index);
                    }
                }
            }
            Changed?.Invoke();
        }
        catch (NetworkInformationException) { Error?.Invoke("Не удалось обновить список сетей"); }
    }

    async Task AcceptLoop()
    {
        var ct = _stop.Token;
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var client = await _listener.AcceptTcpClientAsync(ct);
                _ = ServeTcp(client, ct);
            }
            catch (Exception) when (ct.IsCancellationRequested) { break; }
            catch (SocketException) { await Task.Delay(1000); }
        }
    }

    async Task ServeTcp(TcpClient client, CancellationToken ct)
    {
        using (client)
        {
            try
            {
                var remote = ((IPEndPoint)client.Client.RemoteEndPoint!).Address;
                if (!LanAdapter.Local(remote) || (!_advertise && !IPAddress.IsLoopback(remote))) return;
                client.NoDelay = true;
                string local = ((IPEndPoint)client.Client.LocalEndPoint!).Address.ToString();
                string network = Addresses.FirstOrDefault(a => a.Ip == local)?.Network ?? "LAN";
                await Handle(client.GetStream(), remote.ToString(), network, ct);
            }
            catch (Exception ex) when (ex is SocketException or IOException or InvalidOperationException) { }
        }
    }

    public async Task ServeBluetoothAsync(Stream transport, CancellationToken disconnected)
    {
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(_stop.Token, disconnected);
        await Handle(transport, "", "Bluetooth", stop.Token).ConfigureAwait(false);
    }

    async Task Handle(Stream transport, string ip, string network, CancellationToken stop)
    {
        bool acquired = false;
        Session? session = null;
        if (stop.IsCancellationRequested || !_slots.Wait(0)) return;
        try
        {
            using var tls = new SslStream(transport);
            using var close = stop.Register(transport.Dispose);
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
            timeout.CancelAfter(TimeSpan.FromSeconds(12));
            var ct = timeout.Token;
            await tls.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
            {
                ServerCertificate = _identity.Certificate,
                EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13,
                AllowRenegotiation = false,
                AllowTlsResume = false
            }, ct);
            var wire = new Wire(tls);
            var nonce = RandomHex(32);
            await wire.Send(new { t = "challenge", v = 1, nonce, name = Name }, ct);
            var hello = await wire.Expect("hello", ct);
            var key = hello.Str("key");
            var der = Convert.FromBase64String(key);
            string id = Hash(der);
            var commit = hello.Str("commit");
            if (hello.GetProperty("v").GetInt32() != 1 || !ValidHex(commit, 64) || der.Length != 91) return;
            using var publicKey = ECDsa.Create();
            publicKey.ImportSubjectPublicKeyInfo(der, out var used);
            if (used != der.Length || publicKey.ExportParameters(false).Curve.Oid.Value != "1.2.840.10045.3.1.7" ||
                !publicKey.VerifyData(Encoding.UTF8.GetBytes($"CB1|{_identity.Pin}|{nonce}|{commit}|{key}"),
                    Convert.FromBase64String(hello.Str("sig")), HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence)) return;
            bool pair = hello.GetProperty("pair").GetBoolean();
            Peer? peer = Peers.FirstOrDefault(p => p.Id == id);
            var name = pair ? Clean(hello.Str("name"), 80).Trim() : peer?.Name;
            if (string.IsNullOrWhiteSpace(name) || !(acquired = _exclusive.Wait(0)) || pair && !AllowPrompt())
            {
                await wire.Send(new { t = "error", message = "denied" }, ct);
                return;
            }
            var salt = RandomHex(32);
            await wire.Send(new { t = "identity", salt, known = !pair }, ct);
            var reveal = (await wire.Expect("reveal", ct)).Str("salt");
            if (!ValidHex(reveal, 64) || Hash(Convert.FromHexString(reveal)) != commit) return;
            timeout.CancelAfter(TimeSpan.FromSeconds(90));
            Task<bool> approval = Task.FromResult(!pair);
            if (pair && Confirm != null)
            {
                var transcript = $"CB1|{_identity.Pin}|{nonce}|{key}|{salt}|{reveal}";
                uint value = BinaryPrimitives.ReadUInt32BigEndian(SHA256.HashData(Encoding.UTF8.GetBytes(transcript)));
                approval = Confirm(new(name, (value % 1000000).ToString("D6"), id));
            }
            if (!await approval.WaitAsync(ct))
            {
                await wire.Send(new { t = "error", message = "denied" }, ct);
                return;
            }
            await wire.Expect("accept", ct);
            lock (_gate)
            {
                stop.ThrowIfCancellationRequested();
                if (pair) _identity.Change(id, name);
                else if (!_identity.Peers.Contains(peer!)) return;
                session = _live = new Session(this, wire, id);
                _connection = new(id, name, ip, network, null, true);
            }
            await wire.Send(new { t = "ready" }, ct);
            await session.Run();
        }
        catch (Exception ex) when (ex is not OutOfMemoryException)
        {
            // Never include exception messages or frame bodies in diagnostics.
            if (session != null && !stop.IsCancellationRequested && !session.Stopped)
                Error?.Invoke("Связь прервана. Ожидание повторного подключения.");
        }
        finally
        {
            if (session != null)
            {
                session.Stop();
                lock (_gate) { _live = null; _connection = null; }
            }
            if (acquired) _exclusive.Release();
            _slots.Release();
            if (session != null) Changed?.Invoke();
        }
    }

    bool AllowPrompt()
    {
        long now = Environment.TickCount64;
        while (_prompts.TryPeek(out long first) && now - first >= 60000) _prompts.Dequeue();
        if (_prompts.Count >= 5) return false;
        _prompts.Enqueue(now);
        return true;
    }

    public void Revoke(string id)
    {
        lock (_gate)
        {
            if (!_identity.Peers.Any(p => p.Id == id)) return;
            _identity.Change(id, null);
            if (_connection?.Id == id) _live?.Stop();
            foreach (var job in _jobs.Where(j => j.Peer == id).ToArray()) Finish(job, "Доверие отозвано");
            RemovePartials(id);
        }
        Changed?.Invoke();
    }

    public void SetPaused(bool value)
    {
        lock (_gate)
        {
            if (_paused == value) return;
            _paused = value;
            _live?.LocalPause();
        }
        Changed?.Invoke();
    }

    public bool SendClip(Clip clip)
    {
        lock (_gate) return CanSend && _live != null && _live.SendClip(clip);
    }

    public bool SendFile(string path, FileKind kind = FileKind.File)
    {
        lock (_gate)
        {
            if (!CanSend || _live == null || _live.Stopped || !File.Exists(path)) return false;
            var job = new Job(RandomHex(16), _live.PeerId, path, kind);
            Remember(job);
            _live.Reserve(job);
            _jobs.Add(job);
            Progress?.Invoke(job.Status(Stage.Queued));
            _live.Wake();
            return true;
        }
    }

    public void Cancel(string id)
    {
        lock (_gate)
        {
            var job = _jobs.FirstOrDefault(j => j.Id == id);
            if (job != null) Finish(job, "Отменено");
            _live?.Cancel(id);
        }
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
        NetworkChange.NetworkAddressChanged -= Refresh;
        lock (_networkGate)
        {
            foreach (var service in _dns.Values) service.Dispose();
            _dns.Clear();
        }
        _stop.Cancel();
        _listener.Stop();
        lock (_gate)
        {
            _live?.Stop();
            foreach (var job in _jobs.Where(j => j.Kind != FileKind.File).ToArray()) Finish(job, "Закрыто");
            _identity.Dispose();
        }
    }
}
