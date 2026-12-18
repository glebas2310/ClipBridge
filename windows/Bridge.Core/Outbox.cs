using System.Security.Cryptography;
using System.Text.Json;
using static Bridge.Core.Fields;

namespace Bridge.Core;

public sealed partial class BridgeServer
{
    // Only explicitly selected files can resume after app exit. Never spool clipboard data.
    sealed record SavedJob(string Id, string Peer, long Paired, string Source, long Size, long Stamp);
    string Outbox => Path.Combine(_stateDir, "outbox");
    string Ticket(string id) => Path.Combine(Outbox, id + ".job");
    static readonly byte[] Purpose = "ClipBridge explicit transfer v1"u8.ToArray();

    void Remember(Job job)
    {
        if (job.Kind != FileKind.File || job.Source.StartsWith(@"\\", StringComparison.Ordinal)) return;
        try
        {
            var file = new FileInfo(job.Source);
            var peer = Peers.Single(p => p.Id == job.Peer);
            job.Size = file.Length;
            job.Stamp = file.LastWriteTimeUtc.Ticks;
            var saved = new SavedJob(job.Id, peer.Id, peer.Added.UtcTicks, file.FullName, job.Size, job.Stamp);
            var data = ProtectedData.Protect(JsonSerializer.SerializeToUtf8Bytes(saved), Purpose, DataProtectionScope.CurrentUser);
            Directory.CreateDirectory(Outbox);
            string path = Ticket(job.Id);
            File.WriteAllBytes(path + ".tmp", data);
            File.Move(path + ".tmp", path, true);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or CryptographicException)
        {
            Error?.Invoke("Не удалось сохранить задание. До завершения передачи оставьте приложение открытым.");
        }
    }

    void RestoreJobs()
    {
        if (!Directory.Exists(Outbox)) return;
        try
        {
            var files = new DirectoryInfo(Outbox).GetFiles("*.job").OrderBy(f => f.LastWriteTimeUtc);
            var peers = Peers;
            foreach (var file in files)
            {
                try
                {
                    var data = ProtectedData.Unprotect(File.ReadAllBytes(file.FullName), Purpose, DataProtectionScope.CurrentUser);
                    var saved = JsonSerializer.Deserialize<SavedJob>(data);
                    if (saved == null || !ValidHex(saved.Id, 32) || saved.Id + ".job" != file.Name ||
                        file.LastWriteTimeUtc < DateTime.UtcNow.AddDays(-7) ||
                        !peers.Any(p => p.Id == saved.Peer && p.Added.UtcTicks == saved.Paired))
                    {
                        TryDelete(file.FullName);
                        continue;
                    }
                    var job = new Job(saved.Id, saved.Peer, saved.Source, FileKind.File)
                        { Size = saved.Size, Stamp = saved.Stamp };
                    _jobs.Add(job);
                    Progress?.Invoke(job.Status(Stage.Queued));
                }
                catch (Exception ex) when (ex is JsonException or CryptographicException or IOException or UnauthorizedAccessException)
                {
                    Error?.Invoke("Не удалось восстановить одно из заданий отправки.");
                }
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Error?.Invoke("Очередь отправки недоступна.");
        }
    }
}
