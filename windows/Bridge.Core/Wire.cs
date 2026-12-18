using System.Buffers.Binary;
using System.Net.Security;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace Bridge.Core;

internal static class Fields
{
    public static string Str(this JsonElement json, string key) => json.GetProperty(key).GetString() ?? throw new InvalidDataException();
    public static string Hex(ReadOnlySpan<byte> bytes) => Convert.ToHexString(bytes).ToLowerInvariant();
    public static string RandomHex(int length) => Hex(RandomNumberGenerator.GetBytes(length));
    public static string Hash(byte[] data) => Hex(SHA256.HashData(data));
    public static bool ValidHex(string id, int length) => id.Length == length && id.All(c => char.IsAsciiDigit(c) || c is >= 'a' and <= 'f');
    public static string Id(this JsonElement json)
    {
        string id = json.Str("id");
        return ValidHex(id, 32) ? id : throw new InvalidDataException();
    }
    public static string Clean(string text, int length) =>
        new(text.Where(c => !char.IsControl(c) && char.GetUnicodeCategory(c) != System.Globalization.UnicodeCategory.Format).Take(length).ToArray());
}

internal sealed class Wire(SslStream tls)
{
    const int Limit = 4 * 1024 * 1024;
    readonly SemaphoreSlim _write = new(1, 1);
    readonly byte[] _prefix = new byte[5];
    byte[] _buffer = new byte[131104];
    static readonly JsonSerializerOptions JsonOptions = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping, MaxDepth = 12 };

    // The backing memory of binary frames is borrowed until the next read.
    public async Task<(JsonElement Json, ReadOnlyMemory<byte> Binary)> Read(CancellationToken ct, bool hello = false)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        if (!hello) timeout.CancelAfter(TimeSpan.FromSeconds(45));
        await tls.ReadExactlyAsync(_prefix, timeout.Token);
        var count = BinaryPrimitives.ReadInt32BigEndian(_prefix) - 1;
        byte type = _prefix[4];
        if (count < 1 || count >= (hello ? 8192 : Limit) ||
            (type == 2 && (hello || count is <= 32 or > 131104)) || type is not (1 or 2))
            throw new InvalidDataException();
        if (_buffer.Length < count) _buffer = new byte[count];
        Memory<byte> data = _buffer.AsMemory(0, count);
        await tls.ReadExactlyAsync(data, timeout.Token);
        return type == 1 ? (JsonSerializer.Deserialize<JsonElement>(data.Span, JsonOptions), default) : (default, data);
    }

    public async Task<JsonElement> Expect(string type, CancellationToken ct)
    {
        var json = (await Read(ct, true)).Json;
        if (json.Str("t") != type) throw new InvalidDataException();
        return json;
    }

    public static byte[] Encode(object message)
    {
        byte[] data = JsonSerializer.SerializeToUtf8Bytes(message, JsonOptions);
        if (data.Length >= Limit) throw new ArgumentException("Сообщение больше 4 МиБ");
        var frame = new byte[data.Length + 5];
        data.CopyTo(frame, 5);
        Prefix(frame, data.Length, 1);
        return frame;
    }

    public static void Prefix(byte[] frame, int size, byte type)
    {
        BinaryPrimitives.WriteInt32BigEndian(frame, size + 1);
        frame[4] = type;
    }

    public Task Send(object message, CancellationToken ct) => Write(Encode(message), ct);

    public async Task Write(ReadOnlyMemory<byte> frame, CancellationToken ct)
    {
        await _write.WaitAsync(ct);
        try
        {
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(35));
            await tls.WriteAsync(frame, timeout.Token);
        }
        finally { _write.Release(); }
    }
}
