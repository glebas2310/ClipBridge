using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text.Json;

namespace Bridge.Core;

internal sealed class Identity : IDisposable
{
    private record State(byte[] Pfx, Peer[] Peers);
    private readonly object _gate = new();
    private readonly string _path;
    private State _state;
    public X509Certificate2 Certificate { get; }
    public string Pin { get; }
    public Peer[] Peers { get { lock (_gate) return _state.Peers.ToArray(); } }

    public Identity(string directory)
    {
        Directory.CreateDirectory(directory);
        _path = Path.Combine(directory, "identity.dpapi");
        if (!File.Exists(_path))
        {
            using var rsa = RSA.Create(3072);
            var request = new CertificateRequest("CN=ClipBridge", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            request.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
            request.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyEncipherment, true));
            request.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(new OidCollection { new("1.3.6.1.5.5.7.3.1") }, false));
            using var cert = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(10));
            _state = new(cert.Export(X509ContentType.Pfx), []);
            Write(_state);
        }
        else
        {
            var data = ProtectedData.Unprotect(File.ReadAllBytes(_path), null, DataProtectionScope.CurrentUser);
            try { _state = JsonSerializer.Deserialize<State>(data) ?? throw new InvalidDataException(); }
            finally { CryptographicOperations.ZeroMemory(data); }
        }
#if NET9_0_OR_GREATER
        Certificate = X509CertificateLoader.LoadPkcs12(_state.Pfx, null, X509KeyStorageFlags.UserKeySet);
#else
        Certificate = new X509Certificate2(_state.Pfx, (string?)null, X509KeyStorageFlags.UserKeySet);
#endif
        Pin = Certificate.GetCertHashString(HashAlgorithmName.SHA256).ToLowerInvariant();
    }

    public void Change(string id, string? name)
    {
        lock (_gate)
        {
            var peers = _state.Peers.Where(p => p.Id != id).ToList();
            if (name != null) peers.Add(new(id, name, DateTimeOffset.Now));
            var next = _state with { Peers = peers.ToArray() };
            Write(next);
            _state = next;
        }
    }

    private void Write(State state)
    {
        var data = JsonSerializer.SerializeToUtf8Bytes(state);
        try
        {
            var encrypted = ProtectedData.Protect(data, null, DataProtectionScope.CurrentUser);
            File.WriteAllBytes(_path + ".tmp", encrypted);
            File.Move(_path + ".tmp", _path, true);
        }
        finally { CryptographicOperations.ZeroMemory(data); }
    }

    public void Dispose()
    {
        Certificate.Dispose();
        CryptographicOperations.ZeroMemory(_state.Pfx);
    }
}
