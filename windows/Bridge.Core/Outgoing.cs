using System.Security.Cryptography;
using System.Text;

namespace Bridge.Core;

public sealed partial class BridgeServer
{
    abstract class Meter(string id, string name, bool sending)
    {
        public string Id => id;
        public string Name => name;
        public long Size = -1, Bytes;
        long _time, _last;
        double _rate;
        public Transfer Status(Stage stage, string? error = null, string? path = null) =>
            new(id, name, sending, Size, Bytes, _rate, stage, error, path);
        public void Update(BridgeServer server, long position, bool reset = false)
        {
            Bytes = position;
            long now = Environment.TickCount64;
            if (!reset && now - _time < 220) return;
            _rate = reset ? 0 : (position - _last) * 1000d / (now - _time);
            _time = now;
            _last = position;
            server.Progress?.Invoke(Status(Stage.Active));
        }
    }

    sealed class Job(string id, string peer, string path, FileKind kind) : Meter(id, Path.GetFileName(path), true)
    {
        public string Peer => peer;
        public string Source => path;
        public FileKind Kind => kind;
        public long Stamp;
        public Guid SessionId;
        public long Sequence;
    }

    static void TryDelete(string path)
    {
        try { File.Delete(path); }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    void Finish(Job job, string? error)
    {
        lock (_gate)
        {
            if (!_jobs.Remove(job)) return;
            if (job.Kind == FileKind.Image) TryDelete(job.Source);
            if (job.Kind == FileKind.File) TryDelete(Ticket(job.Id));
            if (error == null) job.Bytes = job.Size;
            Progress?.Invoke(job.Status(error == null ? Stage.Complete : Stage.Failed, error));
        }
    }

    sealed partial class Session
    {
        sealed class Sending(Job job, CancellationTokenSource cancellation)
        {
            public Job Job => job;
            public CancellationTokenSource Cancellation => cancellation;
            public readonly TaskCompletionSource<long> Offset = new(TaskCreationOptions.RunContinuationsAsynchronously);
            public readonly TaskCompletionSource<bool> Done = new(TaskCreationOptions.RunContinuationsAsynchronously);
        }

        readonly Dictionary<string, Sending> _out = [];
        readonly Guid _sessionId = Guid.NewGuid();

        // A queued clipboard file must not displace a more recent text copied while it waited.
        public void Reserve(Job job)
        {
            if (job.Kind == FileKind.File || job.SessionId == _sessionId) return;
            job.SessionId = _sessionId;
            job.Sequence = ++_seq;
        }

        bool Transferring => _out.Count != 0 || !_in.IsEmpty;

        // Caller holds the server gate.
        public void Cancel(string id, bool notify = true)
        {
            if (_out.TryGetValue(id, out var sending))
            {
                sending.Cancellation.Cancel();
                owner.Finish(sending.Job, notify ? "Отменено" : "Отклонено на телефоне");
            }
            else if (_in.TryRemove(id, out var file))
            {
                file.Halt.Cancel();
                file.Stream.Dispose();
                TryDelete(file.Temp);
                owner.Progress?.Invoke(file.Status(Stage.Failed, "Отменено"));
            }
            else return;
            if (notify) _ = Guard(() => wire.Send(new { t = "cancel", id, message = "cancelled" }, Token));
        }

        async Task Outgoing()
        {
            while (!Stopped)
            {
                await _wake.WaitAsync(Token);
                while (owner.CanSend && !Stopped)
                {
                    using var active = CancellationTokenSource.CreateLinkedTokenSource(Token);
                    Sending sending;
                    lock (owner._gate)
                    {
                        if (_out.Count >= _streams || !owner.CanSend) break;
                        var next = owner._jobs.FirstOrDefault(j => j.Peer == peerId && !_out.ContainsKey(j.Id));
                        if (next == null) break;
                        Reserve(next);
                        sending = new(next, active);
                        _out.Add(next.Id, sending);
                    }
                    var job = sending.Job;
                    try
                    {
                        await Transmit(sending, active.Token);
                        owner.Finish(job, null);
                    }
                    catch (OperationCanceledException) when (active.IsCancellationRequested) { }
                    catch (Exception ex) when (ex is FileNotFoundException or DirectoryNotFoundException or
                        UnauthorizedAccessException or InvalidDataException or FileLoadException)
                    {
                        owner.Finish(job, "Файл изменился или недоступен");
                        await wire.Send(new { t = "cancel", id = job.Id, message = "file unavailable" }, Token);
                    }
                    finally
                    {
                        lock (owner._gate)
                        {
                            _out.Remove(job.Id);
                            if (owner._jobs.Contains(job)) owner.Progress?.Invoke(job.Status(Stage.Queued));
                        }
                    }
                }
            }
        }

        async Task Transmit(Sending sending, CancellationToken ct)
        {
            Job job = sending.Job;
            FileStream file;
            try { file = new FileStream(job.Source, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete,
                131072, FileOptions.Asynchronous | FileOptions.SequentialScan); }
            catch (IOException e) { throw new FileLoadException(null, e); }
            await using var stream = file;
            long stamp = File.GetLastWriteTimeUtc(job.Source).Ticks;
            if (job.Size >= 0 && (job.Size != stream.Length || job.Stamp != stamp)) throw new InvalidDataException();
            job.Stamp = stamp;
            job.Size = stream.Length;
            ct.ThrowIfCancellationRequested();
            long seq = job.Sequence;
            var id = job.Id;
            await wire.Send(new { t = "offer", id, name = job.Name, size = job.Size, kind = job.Kind.ToString().ToLowerInvariant(), seq }, Token);
            var done = sending.Done.Task;
            var offset = sending.Offset.Task;
            if (await Task.WhenAny(offset, done).WaitAsync(ct) == done) return;
            long start = await offset;
            if (start < 0 || start > job.Size) throw new InvalidDataException();
            var buffer = new byte[37 + 131072];
            Encoding.ASCII.GetBytes(id, buffer.AsSpan(5));
            using var digest = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            job.Update(owner, start, true);
            while (stream.Position < job.Size)
            {
                long pos = stream.Position;
                int length = (int)Math.Min(131072, (pos < start ? start : job.Size) - pos);
                try { await stream.ReadExactlyAsync(buffer.AsMemory(37, length), ct); }
                catch (IOException e) { throw new FileLoadException(null, e); }
                digest.AppendData(buffer, 37, length);
                if (pos < start) continue;
                ct.ThrowIfCancellationRequested();
                Wire.Prefix(buffer, length + 32, 2);
                await wire.Write(buffer.AsMemory(0, 37 + length), Token);
                ct.ThrowIfCancellationRequested();
                job.Update(owner, stream.Position);
            }
            ct.ThrowIfCancellationRequested();
            job.Bytes = job.Size;
            owner.Progress?.Invoke(job.Status(Stage.Verifying));
            string sha256 = Fields.Hex(digest.GetHashAndReset());
            await wire.Send(new { t = "end", id, size = job.Size, sha256 }, Token);
            await done.WaitAsync(ct);
        }
    }
}
