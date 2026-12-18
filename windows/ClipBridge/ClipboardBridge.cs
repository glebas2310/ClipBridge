using System.Globalization;
using System.Buffers.Binary;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Interop;
using System.Windows.Media.Imaging;

namespace ClipBridge;

/// <summary>
/// Only native, known clipboard formats are read. Keep clipboard transactions short:
/// capture on the STA and move image encoding to a worker with a frozen bitmap.
/// </summary>
internal sealed class ClipboardBridge : IDisposable
{
    private const int WmClipboardUpdate = 0x031D, WmHotkey = 0x0312;
    private const int ShowId = 61, PauseId = 62;
    private const uint Modifiers = 0x4003; // MOD_NOREPEAT | MOD_CONTROL | MOD_ALT
    private const uint CfText = 13, CfHDrop = 15, CfDib = 8, CfBitmap = 2, CfDibV5 = 17;
    private const string Suppress = "ExcludeClipboardContentFromMonitorProcessing";
    private static readonly uint Private = RegisterClipboardFormat(Suppress);
    private static readonly uint History = RegisterClipboardFormat("CanIncludeInClipboardHistory");
    private static readonly uint Cloud = RegisterClipboardFormat("CanUploadToCloudClipboard");
    private static readonly uint Html = RegisterClipboardFormat("HTML Format");
    private static readonly uint Png = RegisterClipboardFormat("PNG");
    private readonly BridgeServer _server;
    private readonly Preferences _prefs;
    private readonly HwndSource _source;
    private readonly nint _handle;
    private uint _lastSequence;
    private int _readToken, _writeToken;
    private bool _disposed;

    public event Action? Show, Pause;
    public event Action<string>? Error;
    public event Action<Clip, bool>? Copied;

    public ClipboardBridge(Window window, BridgeServer server, Preferences prefs)
    {
        _server = server;
        _prefs = prefs;
        _handle = new WindowInteropHelper(window).EnsureHandle();
        _source = HwndSource.FromHwnd(_handle)!;
        _source.AddHook(WndProc);
        _lastSequence = GetClipboardSequenceNumber();
    }

    public void Start()
    {
        if (!AddClipboardFormatListener(_handle))
            Error?.Invoke("Windows не разрешила отслеживать изменения буфера обмена.");
        UpdateHotkeys();
    }

    public void UpdateHotkeys()
    {
        UnregisterHotKey(_handle, ShowId);
        UnregisterHotKey(_handle, PauseId);
        if (!_prefs.Hotkeys) return;
        bool show = RegisterHotKey(_handle, ShowId, Modifiers, 'B');
        bool pause = RegisterHotKey(_handle, PauseId, Modifiers, 'P');
        if (!show || !pause) Error?.Invoke("Некоторые сочетания клавиш заняты другими программами.");
    }

    private nint WndProc(nint hwnd, int msg, nint wParam, nint lParam, ref bool handled)
    {
        if (msg == WmClipboardUpdate && _server.CanSend)
        {
            var token = ++_readToken;
            var peer = _server.Connected?.Id;
            _source.Dispatcher.InvokeAsync(() => ReadAsync(token, peer));
        }
        if (msg == WmHotkey)
        {
            if (wParam == ShowId) Show?.Invoke();
            if (wParam == PauseId) Pause?.Invoke();
            handled = true;
        }
        return 0;
    }

    private async Task ReadAsync(int token, string? peer)
    {
        if (peer == null || _disposed || _lastSequence == GetClipboardSequenceNumber()) return;
        bool Current() => !_disposed && _readToken == token && _server.CanSend && _server.Connected?.Id == peer;
        try
        {
            for (int i = 0; i < 8; i++)
            {
                if (!Current()) return;
                if (!OpenClipboard(_handle))
                {
                    await Task.Delay(12 + i * 4);
                    continue;
                }

                string[]? files = null;
                Clip? clip = null;
                byte[]? png = null;
                bool hasBitmap = false;
                try
                {
                    if (IsClipboardFormatAvailable(Private) || !AllowsSharing(History) || !AllowsSharing(Cloud))
                        return;
                    if (IsClipboardFormatAvailable(CfHDrop))
                    {
                        if (_prefs.CopyFiles) files = ReadPaths();
                    }
                    else if (IsClipboardFormatAvailable(CfText))
                    {
                        var bytes = ReadBytes(CfText, 10 * 1024 * 1024);
                        if (bytes != null)
                        {
                            string text = Encoding.Unicode.GetString(bytes).Split('\0', 2)[0];
                            if (text.Length > 0)
                                clip = new Clip(text, ClipboardHtml.Unwrap(ReadBytes(Html, 4 * 1024 * 1024)));
                        }
                    }
                    else
                    {
                        png = ReadBytes(Png, int.MaxValue);
                        hasBitmap = IsClipboardFormatAvailable(CfDib) || IsClipboardFormatAvailable(CfBitmap)
                            || IsClipboardFormatAvailable(CfDibV5);
                    }
                }
                finally
                {
                    _lastSequence = GetClipboardSequenceNumber();
                    CloseClipboard();
                }

                if (!Current()) return;
                if (files != null)
                {
                    foreach (var file in files.Where(f => !f.StartsWith(@"\\", StringComparison.Ordinal)).Where(File.Exists))
                        if (!_server.SendFile(file, FileKind.Clipboard))
                            Error?.Invoke("Не удалось отправить файл из буфера.");
                }
                else if (clip != null)
                {
                    if (_server.SendClip(clip)) Copied?.Invoke(clip, true);
                    else Error?.Invoke("Текст не отправлен. Проверьте соединение и размер текста.");
                }
                else if (png != null || hasBitmap)
                {
                    var sequence = _lastSequence;
                    // GlobalSize is allocation size, not the number of PNG bytes.
                    int length = png != null ? PngLength(png) : 0;
                    if (length == 0) png = null;
                    BitmapSource? bitmap = png == null ? Clipboard.GetImage() : null;
                    if (bitmap == null && png == null) return;
                    bitmap?.Freeze();
                    var path = Path.Combine(Path.GetTempPath(), $"ClipBridge-{Guid.NewGuid():N}.png");
                    bool accepted = false;
                    try
                    {
                        await Task.Run(() =>
                        {
                            using var output = new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None);
                            if (png != null) output.Write(png, 0, length);
                            else
                            {
                                var encoder = new PngBitmapEncoder();
                                encoder.Frames.Add(BitmapFrame.Create(bitmap!));
                                encoder.Save(output);
                            }
                        });
                        if (Current() && GetClipboardSequenceNumber() == sequence)
                            accepted = _server.SendFile(path, FileKind.Image);
                    }
                    finally
                    {
                        if (!accepted) File.Delete(path);
                    }
                }
                return;
            }
            Error?.Invoke("Буфер обмена занят другой программой.");
        }
        catch (Exception)
        {
            Error?.Invoke("Не удалось обработать данные из буфера обмена.");
        }
    }

    internal static int PngLength(ReadOnlySpan<byte> data)
    {
        ReadOnlySpan<byte> signature = [137, 80, 78, 71, 13, 10, 26, 10];
        if (!data.StartsWith(signature)) return 0;
        for (var pos = 8; pos <= data.Length - 12;)
        {
            int length = BinaryPrimitives.ReadInt32BigEndian(data[pos..]);
            if (length < 0 || length > data.Length - pos - 12) return 0;
            var type = data.Slice(pos + 4, 4);
            if (pos == 8 && (!type.SequenceEqual("IHDR"u8) || length != 13)) return 0;
            if (type.SequenceEqual("IEND"u8)) return length == 0 ? pos + 12 : 0;
            pos += length + 12;
        }
        return 0;
    }

    private static bool AllowsSharing(uint format)
    {
        if (!IsClipboardFormatAvailable(format)) return true;
        var flag = ReadBytes(format, 64);
        return flag is { Length: >= 4 } && BitConverter.ToInt32(flag) == 1;
    }

    private static byte[]? ReadBytes(uint format, int maxLength)
    {
        if (!IsClipboardFormatAvailable(format)) return null;
        var handle = GetClipboardData(format);
        var size = GlobalSize(handle);
        if (size == 0 || size > (nuint)maxLength) return null;
        var ptr = GlobalLock(handle);
        if (ptr == 0) return null;
        try
        {
            byte[] bytes = new byte[(int)size];
            Marshal.Copy(ptr, bytes, 0, bytes.Length);
            return bytes;
        }
        finally { GlobalUnlock(handle); }
    }

    private static string[] ReadPaths()
    {
        var drop = GetClipboardData(CfHDrop);
        var count = DragQueryFile(drop, uint.MaxValue, null, 0);
        var paths = new List<string>();
        for (uint i = 0; i < count; i++)
        {
            uint length = DragQueryFile(drop, i, null, 0);
            if (length == 0 || length > 32767) continue;
            var path = new StringBuilder((int)length + 1);
            if (DragQueryFile(drop, i, path, length + 1) == length)
                paths.Add(path.ToString());
        }
        return paths.ToArray();
    }

    public void PutText(Clip clip, bool localOnly = false)
    {
        if (_disposed || (!localOnly && !_server.CanSend)) return;
        _writeToken++;
        try
        {
            Publish(TextData(clip));
            if (!localOnly) Copied?.Invoke(clip, false);
        }
        catch (Exception) { Error?.Invoke("Windows не удалось обновить буфер обмена."); }
    }

    public async Task PutFileAsync(Receipt file)
    {
        if (_disposed || !_server.CanSend || file.Kind == FileKind.File) return;
        var token = ++_writeToken;
        var sequence = GetClipboardSequenceNumber();
        var peer = _server.Connected?.Id;
        var data = LocalData();
        try
        {
            if (file.Kind == FileKind.Image)
            {
                var image = await Task.Run(() =>
                {
                    using var input = File.OpenRead(file.Path);
                    var decoder = BitmapDecoder.Create(input, BitmapCreateOptions.PreservePixelFormat,
                        BitmapCacheOption.OnDemand);
                    var frame = decoder.Frames[0];
                    if ((long)frame.PixelWidth * frame.PixelHeight > 64_000_000)
                        throw new InvalidDataException();
                    var bitmap = new WriteableBitmap(frame);
                    bitmap.Freeze();
                    return bitmap;
                });
                data.SetImage(image);
            }
            else
            {
                data.SetFileDropList(new System.Collections.Specialized.StringCollection { file.Path });
            }
            if (!_disposed && _server.CanSend && _server.Connected?.Id == peer &&
                token == _writeToken && sequence == GetClipboardSequenceNumber())
                Publish(data);
        }
        catch (Exception) { Error?.Invoke("Файл сохранён, но его не удалось поместить в буфер обмена."); }
    }

    internal static DataObject TextData(Clip clip)
    {
        var data = LocalData();
        data.SetText(clip.Text, TextDataFormat.UnicodeText);
        if (!string.IsNullOrEmpty(clip.Html))
            data.SetData(DataFormats.Html, new MemoryStream(ClipboardHtml.Wrap(clip.Html)), false);
        return data;
    }

    private static DataObject LocalData()
    {
        // Block echo and Windows cloud clipboard/history, even after this process exits.
        var data = new DataObject();
        data.SetData(Suppress, new MemoryStream(new byte[] { 1, 0, 0, 0 }), false);
        return data;
    }

    private static void Publish(DataObject data) => Clipboard.SetDataObject(data, true);

    public void Dispose()
    {
        _disposed = true;
        UnregisterHotKey(_handle, ShowId);
        UnregisterHotKey(_handle, PauseId);
        RemoveClipboardFormatListener(_handle);
        _source.RemoveHook(WndProc);
    }

    [DllImport("user32")] private static extern bool AddClipboardFormatListener(nint window);
    [DllImport("user32")] private static extern bool RemoveClipboardFormatListener(nint window);
    [DllImport("user32")] private static extern bool RegisterHotKey(nint window, int id, uint flags, uint vk);
    [DllImport("user32")] private static extern bool UnregisterHotKey(nint window, int id);
    [DllImport("user32")] private static extern uint GetClipboardSequenceNumber();
    [DllImport("user32")] private static extern bool OpenClipboard(nint window);
    [DllImport("user32")] private static extern bool CloseClipboard();
    [DllImport("user32")] private static extern bool IsClipboardFormatAvailable(uint format);
    [DllImport("user32", CharSet = CharSet.Unicode)] private static extern uint RegisterClipboardFormat(string format);
    [DllImport("user32")] private static extern nint GetClipboardData(uint format);
    [DllImport("kernel32")] private static extern nuint GlobalSize(nint handle);
    [DllImport("kernel32")] private static extern nint GlobalLock(nint handle);
    [DllImport("kernel32")] private static extern bool GlobalUnlock(nint handle);
    [DllImport("shell32", CharSet = CharSet.Unicode)] private static extern uint DragQueryFile(nint drop,
        uint index, StringBuilder? path, uint length);
}

internal static class ClipboardHtml
{
    public static string? Unwrap(byte[]? raw)
    {
        if (raw == null) return null;
        var header = Encoding.ASCII.GetString(raw, 0, Math.Min(1024, raw.Length));
        int Offset(string token)
        {
            int p = header.IndexOf(token, StringComparison.Ordinal);
            if (p < 0) return -1;
            p += token.Length;
            int end = header.IndexOfAny(['\r','\n'], p);
            return end >= p && int.TryParse(header.AsSpan(p, end - p), out var value) ? value : -1;
        }
        int start = Offset("StartFragment:"), end = Offset("EndFragment:");
        return start >= 0 && end > start && end <= raw.Length ? Encoding.UTF8.GetString(raw, start, end - start) : null;
    }

    public static byte[] Wrap(string html)
    {
        const string prefix = "<html><body><!--StartFragment-->";
        const string suffix = "<!--EndFragment--></body></html>";
        static string Header(int a, int b, int c, int d) => string.Create(CultureInfo.InvariantCulture,
            $"Version:1.0\r\nStartHTML:{a:D10}\r\nEndHTML:{b:D10}\r\nStartFragment:{c:D10}\r\nEndFragment:{d:D10}\r\n");
        int begin = Header(0, 0, 0, 0).Length;
        int start = begin + prefix.Length, end = start + Encoding.UTF8.GetByteCount(html);
        return Encoding.UTF8.GetBytes(Header(begin, end + suffix.Length, start, end) + prefix + html + suffix + "\0");
    }
}
