using System.IO;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Bridge.Core;
using ClipBridge;

internal static class Program
{
    [STAThread]
    private static void Main(string[] args)
    {
        foreach (var fragment in new[] { "Привет, 🦋!", "<b>Код</b><br/>行", "<i>a</i> &amp; b" })
            Require(ClipboardHtml.Unwrap(ClipboardHtml.Wrap(fragment)) == fragment, "CF_HTML UTF-8 offsets");
        Require(ClipboardHtml.Unwrap("StartFragment:9\r\nEndFragment:12345\r\n"u8.ToArray()) == null, "CF_HTML bounds");
        var transfer = new TransferRow(new Transfer("test", "большой файл", true, 5L << 30, 1L << 30, 1L << 20, Stage.Active));
        Require(transfer.Percent == 20 && transfer.Details.Contains("1 ГБ из 5 ГБ") && transfer.Details.Contains("осталось"),
            "Large-file size, progression and ETA");
        Require((transfer with { Transfer = transfer.Transfer with { Size = -1 } }).Indeterminate, "Unknown length");
        Console.WriteLine("Passed CF_HTML and transfer presentation");

        var directory = Directory.CreateTempSubdirectory("ClipBridge-DesktopChecks-");
        var app = new App();
        app.InitializeComponent();
        CheckNativeClipboard();
        var window = new MainWindow(new Preferences { Folder = directory.FullName }, directory.FullName);
        try
        {
            foreach (var page in new[] { window.DevicesNav, window.ClipboardNav, window.FilesNav, window.SettingsNav })
            {
                page.IsChecked = true;
                Render(window.RootGrid, (int)window.Width, (int)window.Height, page.Name, args.FirstOrDefault());
                Require(!string.IsNullOrEmpty(window.TitleText.Text), "Navigation title missing");
                Console.WriteLine("Rendered " + page.Name);
            }
            Require(!window.KeepHistory.IsChecked.GetValueOrDefault(), "History defaults to off");
            var pair = new PairDialog(new PairRequest("Android", "012345", "test"));
            Require(pair.Code.Text == "012 345" && !pair.Allow.IsEnabled, "Pairing code and unintentional click protection");
            Render((FrameworkElement)pair.Content, 422, 480, "Pair", args.FirstOrDefault());
            pair.Close();
            var handle = new WindowInteropHelper(window).EnsureHandle();
            Require(handle != 0, "Windows handle");
            using var stream = Application.GetResourceStream(new Uri("pack://application:,,,/ClipBridge;component/ClipBridge.ico")).Stream;
            using var icon = new System.Drawing.Icon(stream, 32, 32);
            Require(icon.Handle != 0, "Tray icon");
            Console.WriteLine("Passed pairing, navigation and privacy defaults");
        }
        finally
        {
            window.Cleanup();
            window.Close();
            app.Shutdown();
            directory.Delete(true);
        }
    }

    // Use the same OLE serialization Windows requests, without changing the user's clipboard.
    private static void CheckNativeClipboard()
    {
        var clip = new Clip("Привет, 🦋!", "<b>Привет, 🦋!</b>");
        var data = ClipboardBridge.TextData(clip);
        var html = ReadOle(data, DataFormats.Html);
        Require(ClipboardHtml.Unwrap(html) == clip.Html, "OLE HTML format");
        var flag = ReadOle(data, "ExcludeClipboardContentFromMonitorProcessing");
        Require(flag.Length >= 4 && BitConverter.ToInt32(flag, 0) == 1, "OLE suppression marker");
        Require(data.GetText() == clip.Text, "OLE plain text");
        var image = BitmapSource.Create(1, 1, 96, 96, PixelFormats.Bgra32, null, new byte[4], 4);
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(image));
        using var stream = new MemoryStream();
        encoder.Save(stream);
        int length = (int)stream.Length;
        stream.Write("padding"u8);
        Require(ClipboardBridge.PngLength(stream.GetBuffer()) == length, "Ignore PNG allocation padding");
        Require(ClipboardBridge.PngLength(stream.GetBuffer().AsSpan(0, length - 1)) == 0, "Reject truncated PNG");
        Console.WriteLine("Passed native OLE text, HTML, suppression marker and PNG bounds");
    }

    private static byte[] ReadOle(DataObject data, string format)
    {
        var value = new FORMATETC
        {
            cfFormat = unchecked((short)DataFormats.GetDataFormat(format).Id),
            dwAspect = DVASPECT.DVASPECT_CONTENT,
            lindex = -1,
            tymed = TYMED.TYMED_HGLOBAL
        };
        ((System.Runtime.InteropServices.ComTypes.IDataObject)data).GetData(ref value, out var medium);
        try
        {
            var bytes = new byte[(int)GlobalSize(medium.unionmember)];
            var pointer = GlobalLock(medium.unionmember);
            try { Marshal.Copy(pointer, bytes, 0, bytes.Length); }
            finally { GlobalUnlock(medium.unionmember); }
            return bytes;
        }
        finally { ReleaseStgMedium(ref medium); }
    }

    [DllImport("ole32")] private static extern void ReleaseStgMedium(ref STGMEDIUM medium);
    [DllImport("kernel32")] private static extern nuint GlobalSize(nint handle);
    [DllImport("kernel32")] private static extern nint GlobalLock(nint handle);
    [DllImport("kernel32")] private static extern bool GlobalUnlock(nint handle);

    private static void Render(FrameworkElement surface, int width, int height, string name, string? output)
    {
        surface.Measure(new Size(width, height));
        surface.Arrange(new Rect(0, 0, width, height));
        surface.UpdateLayout();
        var image = new RenderTargetBitmap(width, height, 96, 96, PixelFormats.Pbgra32);
        var visual = new DrawingVisual();
        using (var context = visual.RenderOpen())
            context.DrawRectangle(new SolidColorBrush(Color.FromRgb(18, 20, 24)), null, new Rect(0, 0, width, height));
        image.Render(visual);
        image.Render(surface);
        if (output == null) return;
        Directory.CreateDirectory(output);
        using var stream = File.Create(Path.Combine(output, name + ".png"));
        var png = new PngBitmapEncoder();
        png.Frames.Add(BitmapFrame.Create(image));
        png.Save(stream);
    }

    private static void Require(bool condition, string label)
    {
        if (!condition) throw new InvalidOperationException(label);
    }
}
