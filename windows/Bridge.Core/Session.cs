using System.Text;
using System.Text.Json;
using static Bridge.Core.Fields;

namespace Bridge.Core;

public sealed partial class BridgeServer
{
    sealed partial class Session(BridgeServer owner, Wire wire, string peerId)
    {
        readonly CancellationTokenSource _life = new();
        const int MaxStreams = 2;
        int _streams = 1;
        readonly SemaphoreSlim _wake = new(0, MaxStreams);
        CancellationToken Token => _life.Token;
        public string PeerId => peerId;
        public bool Stopped => _life.IsCancellationRequested;
        long _seq;
        long _ping;
        bool _ready;
        public void Stop() => _life.Cancel();

        public async Task Run()
        {
            await wire.Send(new { t = "pause", value = owner.Paused, streams = MaxStreams }, Token);
            var keep = Guard(KeepAlive);
            var sends = Task.WhenAll(Enumerable.Range(0, MaxStreams).Select(_ => Guard(Outgoing)));
            try
            {
                while (!Stopped)
                {
                    var (json, binary) = await wire.Read(Token);
                    if (!binary.IsEmpty)
                    {
                        if (owner.CanSend) await Chunk(binary);
                        continue;
                    }
                    switch (json.Str("t"))
                    {
                        case "ping":
                            await wire.Send(new { t = "pong", id = json.GetProperty("id").GetInt64() }, Token);
                            break;
                        case "pong":
                            if (json.GetProperty("id").GetInt64() == _ping)
                            {
                                lock (owner._gate) owner._connection = owner._connection! with
                                    { LatencyMs = (int)Math.Max(0, Environment.TickCount64 - _ping) };
                                owner.Changed?.Invoke();
                            }
                            break;
                        case "pause":
                            lock (owner._gate)
                            {
                                _ready = true;
                                if (json.TryGetProperty("streams", out var streams))
                                    _streams = Math.Clamp(streams.GetInt32(), 1, MaxStreams);
                                bool value = json.GetProperty("value").GetBoolean();
                                owner._connection = owner._connection! with { RemotePaused = value };
                                if (value && Transferring) Stop();
                                if (!value) Wake();
                            }
                            owner.Changed?.Invoke();
                            break;
                        case "clip":
                            if (!owner.CanSend) break;
                            var text = json.Str("text");
                            var html = json.TryGetProperty("html", out var h) ? h.GetString() : null;
                            if (text.Length != 0 && !text.Contains('\0') && Newer(json))
                                owner.ReceivedClip?.Invoke(new(text, html));
                            break;
                        case "offer": if (owner.CanSend) await Offer(json); break;
                        case "end": if (owner.CanSend) await End(json); break;
                        case "offset":
                            lock (owner._gate) _out.GetValueOrDefault(json.Id())?.Offset.TrySetResult(json.GetProperty("offset").GetInt64());
                            break;
                        case "done":
                            lock (owner._gate) _out.GetValueOrDefault(json.Id())?.Done.TrySetResult(true);
                            break;
                        case "cancel":
                            var id = json.Id();
                            lock (owner._gate) Cancel(id, false);
                            break;
                        default: throw new InvalidDataException();
                    }
                }
            }
            finally
            {
                Stop();
                await Task.WhenAll(sends, keep);
                await Task.WhenAll(_verify);
                var revoked = !owner.Peers.Any(p => p.Id == peerId);
                foreach (var file in _in.Values)
                {
                    file.Stream.Dispose();
                    if (revoked) TryDelete(file.Temp);
                    owner.Progress?.Invoke(revoked ? file.Status(Stage.Failed, "Доверие отозвано") : file.Status(Stage.Queued));
                }
            }
        }

        bool Newer(JsonElement json)
        {
            long n = json.GetProperty("seq").GetInt64();
            lock (owner._gate)
            {
                if (n <= _seq || n >= long.MaxValue - 1) return false;
                _seq = n;
                return true;
            }
        }

        async Task Guard(Func<Task> action)
        {
            try { await action(); }
            catch (Exception) when (Stopped) { }
            catch (Exception)
            {
                owner.Error?.Invoke("Не удалось передать данные. Переподключение…");
                Stop();
            }
        }

        async Task KeepAlive()
        {
            while (!Stopped)
            {
                _ping = Environment.TickCount64;
                await wire.Send(new { t = "ping", id = _ping }, Token);
                await Task.Delay(10000, Token);
            }
        }

        public void LocalPause()
        {
            if (Stopped) return;
            if (Transferring && owner.Paused) { Stop(); return; }
            _ = Guard(() => wire.Send(new { t = "pause", value = owner.Paused, streams = MaxStreams }, Token));
            if (!owner.Paused) Wake();
        }

        public void Wake()
        {
            // Every caller holds the server gate, so concurrent releases cannot overflow.
            int wake = MaxStreams - _wake.CurrentCount;
            if (wake > 0) _wake.Release(wake);
        }

        public bool SendClip(Clip clip)
        {
            if (Stopped || !_ready || clip.Text.Length == 0 || clip.Text.Length > 4194304) return false;
            try
            {
                byte[] frame = Wire.Encode(new { t = "clip", seq = _seq + 1, text = clip.Text, html = clip.Html ?? "" });
                ++_seq;
                _ = Guard(() => wire.Write(frame, Token));
                return true;
            }
            catch (ArgumentException) { return false; }
        }
    }
}
