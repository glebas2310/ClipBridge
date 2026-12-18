using System;
using System.IO;
using System.Threading;
using System.Threading.Tasks;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Networking.Sockets;

namespace ClipBridge;

// Only enabled by the user. No Bluetooth scans and no request to make the PC discoverable.
internal sealed class BluetoothListener : IDisposable
{
    static readonly Guid ServiceId = new("666cce1b-4797-4a2c-b8fd-f9271cf612cd");
    readonly StreamSocketListener _listener = new();
    readonly CancellationTokenSource _shutdown = new();
    readonly Func<Stream, CancellationToken, Task> _serve;
    RfcommServiceProvider? _provider;
    int _disposed;

    internal BluetoothListener(Func<Stream, CancellationToken, Task> serve)
    {
        _serve = serve;
        _listener.ConnectionReceived += OnConnection;
    }

    internal async Task StartAsync()
    {
        var provider = await RfcommServiceProvider.CreateAsync(RfcommServiceId.FromUuid(ServiceId))
            ?? throw new IOException("Bluetooth unavailable");
        await _listener.BindServiceNameAsync(provider.ServiceId.AsString(),
            SocketProtectionLevel.BluetoothEncryptionWithAuthentication);
        lock (_listener)
        {
            ObjectDisposedException.ThrowIf(_disposed != 0, this);
            provider.StartAdvertising(_listener, false);
            _provider = provider;
        }
    }

    async void OnConnection(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
    {
        using var socket = args.Socket;
        try
        {
            var token = _shutdown.Token;
            if (token.IsCancellationRequested || socket.Information.ProtectionLevel !=
                SocketProtectionLevel.BluetoothEncryptionWithAuthentication) return;
            using var cancel = token.Register(socket.Dispose);
            using var stream = new Duplex(socket);
            await _serve(stream, token).ConfigureAwait(false);
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            // Peer disconnected before TLS started, or the radio was disabled.
        }
    }

    public void Dispose()
    {
        lock (_listener)
        {
            if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
            _listener.ConnectionReceived -= OnConnection;
            try { _provider?.StopAdvertising(); }
            catch (Exception) { /* The radio may already have gone away. */ }
            _listener.Dispose();
        }
        _shutdown.Cancel();
        _shutdown.Dispose();
    }

    // SslStream expects a full-duplex transport, whereas WinRT exposes two streams.
    // No buffering here: even the smallest TLS record must be forwarded immediately.
    internal sealed class Duplex(StreamSocket socket) : Stream
    {
        readonly Stream _input = socket.InputStream.AsStreamForRead(0);
        readonly Stream _output = socket.OutputStream.AsStreamForWrite(0);

        public override bool CanRead => true;
        public override bool CanWrite => true;
        public override bool CanSeek => false;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Flush() => _output.Flush();
        public override Task FlushAsync(CancellationToken token) => _output.FlushAsync(token);
        // SslStream issues a zero-length read before acquiring its TLS frame buffer.
        // WinRT rejects a zero count, so handle these probes inside the adapter.
        public override int Read(byte[] buffer, int offset, int count) => count == 0 ? 0 : _input.Read(buffer, offset, count);
        public override void Write(byte[] buffer, int offset, int count)
        {
            if (count != 0) _output.Write(buffer, offset, count);
        }
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken token = default)
            => buffer.IsEmpty ? ValueTask.FromResult(0) : _input.ReadAsync(buffer, token);
        public override ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken token = default)
            => buffer.IsEmpty ? ValueTask.CompletedTask : _output.WriteAsync(buffer, token);

        protected override void Dispose(bool disposing)
        {
            if (disposing) { _input.Dispose(); _output.Dispose(); }
            base.Dispose(disposing);
        }
    }
}
