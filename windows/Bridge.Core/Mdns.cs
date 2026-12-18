using System.Runtime.InteropServices;

namespace Bridge.Core;

/// <summary>Use the system responder so the application never competes for UDP port 5353.</summary>
internal sealed class Mdns : IDisposable
{
    [StructLayout(LayoutKind.Sequential)]
    struct Request
    {
        public uint Version, Index;
        public IntPtr Instance, Callback, Context, Credentials;
        public int Unicast;
    }
    delegate void Callback(uint status, IntPtr context, IntPtr instance);
    static readonly Callback Registered = OnResult;
    static readonly Callback Removed = (_, _, ptr) => { if (ptr != IntPtr.Zero) DnsServiceFreeInstance(ptr); };
    [DllImport("dnsapi.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    static extern IntPtr DnsServiceConstructInstance(string service, string host, IntPtr v4, IntPtr v6,
        ushort port, ushort priority, ushort weight, uint count, IntPtr keys, IntPtr values);
    [DllImport("dnsapi.dll")] static extern uint DnsServiceRegister(ref Request request, IntPtr cancel);
    [DllImport("dnsapi.dll")] static extern uint DnsServiceDeRegister(ref Request request, IntPtr cancel);
    [DllImport("dnsapi.dll")] static extern void DnsServiceFreeInstance(IntPtr instance);
    readonly Action _failed;
    readonly uint _index;
    internal TaskCompletionSource<uint> Result { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    IntPtr _registered;
    bool _closing;

    public Mdns(string name, ushort port, Action failed, uint interfaceIndex)
    {
        _index = interfaceIndex;
        _failed = failed;
        try
        {
            var instance = DnsServiceConstructInstance(name + "._clipbridge._tcp.local", Environment.MachineName + ".local",
                0, 0, port, 0, 0, 0, 0, 0);
            if (instance == IntPtr.Zero) { failed(); return; }
            var handle = GCHandle.Alloc(this);
            var request = new Request { Version = 1, Index = _index, Instance = instance,
                Callback = Marshal.GetFunctionPointerForDelegate(Registered), Context = GCHandle.ToIntPtr(handle) };
            try
            {
                var status = DnsServiceRegister(ref request, 0);
                if (status != 9506) { handle.Free(); Result.TrySetResult(status); failed(); }
            }
            finally { DnsServiceFreeInstance(instance); }
        }
        catch (EntryPointNotFoundException) { failed(); }
    }

    static void OnResult(uint status, IntPtr context, IntPtr instance)
    {
        var handle = GCHandle.FromIntPtr(context);
        var owner = (Mdns)handle.Target!;
        handle.Free();
        lock (owner)
        {
            owner.Result.TrySetResult(status);
            if (status != 0 || instance == IntPtr.Zero)
            {
                if (instance != IntPtr.Zero) DnsServiceFreeInstance(instance);
                if (!owner._closing) owner._failed();
                return;
            }
            owner._registered = instance;
            if (owner._closing) owner.Dispose();
        }
    }

    public void Dispose()
    {
        lock (this)
        {
            _closing = true;
            if (_registered == IntPtr.Zero) return;
            var request = new Request { Version = 1, Index = _index, Instance = _registered, Callback = Marshal.GetFunctionPointerForDelegate(Removed) };
            DnsServiceDeRegister(ref request, 0);
            DnsServiceFreeInstance(_registered);
            _registered = IntPtr.Zero;
        }
    }
}
