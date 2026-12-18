using System.Collections.Concurrent;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using static Bridge.Core.Fields;

namespace Bridge.Core;

public sealed partial class BridgeServer
{
    string Staging => Path.Combine(_stateDir, "transfers");

    void Cleanup()
    {
        try
        {
            if (!Directory.Exists(Staging)) return;
            foreach (var path in Directory.EnumerateFiles(Staging))
                if (File.GetLastWriteTimeUtc(path) < DateTime.UtcNow.AddDays(-7)) TryDelete(path);
        }
        catch (Exception e) when (e is UnauthorizedAccessException or IOException) { }
    }

    void RemovePartials(string peerId)
    {
        try
        {
            if (Directory.Exists(Staging) && ValidHex(peerId, 64))
                foreach (var path in Directory.EnumerateFiles(Staging, peerId + "-*")) TryDelete(path);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
    }

    static string SafeName(string raw)
    {
        var invalid = Path.GetInvalidFileNameChars();
        string name = new string(Clean(raw, 180).Select(c => invalid.Contains(c) ? '_' : c).ToArray()).Trim(' ', '.');
        if (string.IsNullOrWhiteSpace(name)) return "file";
        var first = name.Split('.')[0].TrimEnd().ToUpperInvariant();
        if (first is "CON" or "AUX" or "NUL" or "PRN" or "CONIN$" or "CONOUT$" ||
            first.Length == 4 && (first[..3] is "COM" or "LPT") && "0123456789¹²³".Contains(first[3]))
            name = "_" + name;
        return name;
    }

    static string Publish(string partial, string directory, string name)
    {
        Directory.CreateDirectory(directory);
        for (int n = 0; ; n++)
        {
            string file = n == 0 ? name : $"{Path.GetFileNameWithoutExtension(name)} ({n}){Path.GetExtension(name)}";
            string destination = Path.Combine(directory, file);
            try { File.Move(partial, destination, false); return destination; }
            catch (IOException) when (File.Exists(destination) || Directory.Exists(destination)) { }
        }
    }

    sealed class Incoming(string id, string name, FileKind kind, long seq, string temp, FileStream stream) : Meter(id, name, false)
    {
        public string Temp => temp;
        public FileKind Kind => kind;
        public long Sequence => seq;
        public FileStream Stream => stream;
        public CancellationTokenSource Halt { get; } = new();
        public bool Finalizing;
    }

    sealed partial class Session
    {
        readonly ConcurrentDictionary<string, Incoming> _in = new();
        readonly List<Task> _verify = [];
        string BasePath(string id) => Path.Combine(owner.Staging, peerId + "-" + id);

        Task Decline(string id) => wire.Send(new { t = "cancel", id, message = "invalid or unavailable" }, Token);

        async Task Offer(JsonElement message)
        {
            string id = message.Id();
            if (_in.Count >= MaxStreams || _in.ContainsKey(id)) { await Decline(id); return; }
            lock (owner._gate)
                if (_out.ContainsKey(id)) throw new InvalidDataException();
            string name = SafeName(message.Str("name"));
            long size = message.GetProperty("size").GetInt64();
            if (size < -1) throw new InvalidDataException();
            FileKind kind = message.Str("kind") switch
            {
                "image" => FileKind.Image,
                "clipboard" => FileKind.Clipboard,
                "file" => FileKind.File,
                _ => throw new InvalidDataException()
            };
            string stem = BasePath(id);
            if (File.Exists(stem + ".done"))
            {
                await wire.Send(new { t = "done", id }, Token);
                return;
            }
            long seq = kind != FileKind.File && Newer(message) ? message.GetProperty("seq").GetInt64() : -1;
            string temp = stem + ".part";
            long offset;
            try
            {
                Directory.CreateDirectory(owner.Staging);
                var file = new FileStream(temp, FileMode.OpenOrCreate, FileAccess.Write, FileShare.None, 131072, FileOptions.Asynchronous);
                var incoming = new Incoming(id, name, kind, seq, temp, file) { Size = size };
                _in[id] = incoming;
                if (size >= 0 && file.Length > size) file.SetLength(0);
                offset = file.Seek(0, SeekOrigin.End);
                incoming.Update(owner, offset, true);
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                if (_in.TryRemove(id, out var pending)) pending.Stream.Dispose();
                owner.Error?.Invoke("Не удалось создать временный файл");
                await Decline(id);
                return;
            }
            await wire.Send(new { t = "offset", id, offset }, Token);
        }

        async Task Chunk(ReadOnlyMemory<byte> frame)
        {
            string id = Encoding.ASCII.GetString(frame.Span[..32]);
            if (!_in.TryGetValue(id, out var file) || file.Finalizing) return;
            try
            {
                if (file.Size >= 0 && file.Bytes + frame.Length - 32 > file.Size) throw new InvalidDataException();
                await file.Stream.WriteAsync(frame[32..], Token);
                if (!file.Halt.IsCancellationRequested) file.Update(owner, file.Bytes + frame.Length - 32);
            }
            catch (Exception ex) when (ex is IOException or InvalidDataException or UnauthorizedAccessException or ObjectDisposedException)
            {
                await Fail(file, "Не удалось записать файл");
            }
        }

        async Task Fail(Incoming file, string message)
        {
            file.Stream.Dispose();
            lock (owner._gate)
            {
                if (!_in.TryRemove(new KeyValuePair<string, Incoming>(file.Id, file))) return;
                TryDelete(file.Temp);
                owner.Progress?.Invoke(file.Status(Stage.Failed, message));
            }
            await Decline(file.Id);
        }

        Task End(JsonElement json)
        {
            if (_in.TryGetValue(json.Id(), out var file) && !file.Finalizing)
            {
                file.Finalizing = true;
                _verify.RemoveAll(t => t.IsCompleted);
                _verify.Add(Guard(() => Verify(file, json.GetProperty("size").GetInt64(), json.Str("sha256"))));
            }
            return Task.CompletedTask;
        }

        async Task Verify(Incoming file, long size, string expected)
        {
            using var life = CancellationTokenSource.CreateLinkedTokenSource(Token, file.Halt.Token);
            string path;
            try
            {
                await file.Stream.DisposeAsync();
                owner.Progress?.Invoke(file.Status(Stage.Verifying));
                byte[] hash;
                await using (var stream = new FileStream(file.Temp, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete, 131072, true))
                    hash = await SHA256.HashDataAsync(stream, life.Token);
                if (file.Bytes != size || file.Size >= 0 && file.Size != size || Hex(hash) != expected)
                {
                    await Fail(file, "Ошибка проверки SHA-256");
                    return;
                }
                life.Token.ThrowIfCancellationRequested();
                path = Publish(file.Temp, owner.SaveFolder, file.Name);
                File.WriteAllText(BasePath(file.Id) + ".done", expected);
            }
            catch (OperationCanceledException) when (life.IsCancellationRequested) { return; }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException or ArgumentException or ObjectDisposedException)
            {
                await Fail(file, "Ошибка сохранения. Проверьте папку и место на диске.");
                return;
            }
            lock (owner._gate)
            {
                if (!_in.TryRemove(new KeyValuePair<string, Incoming>(file.Id, file))) return;
                file.Size = size;
                owner.Progress?.Invoke(file.Status(Stage.Complete, path: path));
                var kind = owner.CanSend && file.Sequence == _seq ? file.Kind : FileKind.File;
                owner.ReceivedFile?.Invoke(new(path, kind));
            }
            await wire.Send(new { t = "done", id = file.Id }, Token);
        }
    }
}
