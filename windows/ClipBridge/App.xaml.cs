global using System;
global using System.Collections.Generic;
global using System.IO;
global using System.Linq;
global using System.Threading.Tasks;
global using System.Windows;
global using System.Windows.Controls;
global using System.Windows.Media;
global using Bridge.Core;
using System.Security.Principal;
using System.Threading;
using System.Text.Json;
using Microsoft.Win32;

namespace ClipBridge;

public partial class App : Application
{
    private Mutex? _instance;
    private EventWaitHandle? _show;
    private RegisteredWaitHandle? _registration;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        if (e.Args.Contains("--self-check"))
        {
            CheckPackage();
            return;
        }
        var tray = e.Args.Contains("--tray");
        using var user = WindowsIdentity.GetCurrent();
        var key = @"Local\ClipBridge-" + user.User!.Value;
        _instance = new Mutex(false, key, out var first);
        _show = new EventWaitHandle(false, EventResetMode.AutoReset, key + "-open");
        if (!first)
        {
            if (!tray) _show.Set();
            Shutdown();
            return;
        }

        try
        {
            var window = new MainWindow();
            MainWindow = window;
            _registration = ThreadPool.RegisterWaitForSingleObject(_show, (_, _) =>
                Dispatcher.InvokeAsync(window.Restore), null, Timeout.Infinite, false);
            window.Start(tray);
        }
        catch (Exception ex)
        {
            MessageBox.Show("Не удалось запустить ClipBridge.\n\n" + ex.GetBaseException().Message,
                "ClipBridge", MessageBoxButton.OK, MessageBoxImage.Error);
            Shutdown(1);
        }
    }

    // Exercise the packaged UI resources, DPAPI, tray, clipboard listener and socket
    // without reading the clipboard or touching the user's trust store.
    private void CheckPackage()
    {
        var temp = Directory.CreateTempSubdirectory("ClipBridge-check-");
        MainWindow? window = null;
        int result = 1;
        try
        {
            window = new MainWindow(new Preferences
            {
                Folder = temp.FullName, Paused = true, Notify = false, Hotkeys = false
            }, temp.FullName);
            window.Start(true, diagnostic: true);
            if (window.Banner.Visibility != Visibility.Visible) result = 0;
        }
        catch (Exception) { result = 1; }
        finally
        {
            window?.Cleanup();
            temp.Delete(true);
        }
        Shutdown(result);
    }

    protected override void OnExit(ExitEventArgs e)
    {
        (MainWindow as MainWindow)?.Cleanup();
        _registration?.Unregister(null);
        _show?.Dispose();
        _instance?.Dispose();
        base.OnExit(e);
    }
}

internal sealed class Preferences
{
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private static readonly string SettingsDirectory =
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ClipBridge");
    private static readonly string FilePath = Path.Combine(SettingsDirectory, "desktop.json");
    public string Folder { get; set; } = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "ClipBridge");
    public bool Paused { get; set; }
    public bool History { get; set; }
    public bool CopyFiles { get; set; }
    public bool Notify { get; set; } = true;
    public bool Hotkeys { get; set; } = true;
    public bool Bluetooth { get; set; }

    public static Preferences Load()
    {
        try
        {
            var prefs = JsonSerializer.Deserialize<Preferences>(File.ReadAllBytes(FilePath));
            if (prefs != null && Path.IsPathFullyQualified(prefs.Folder)) return prefs;
            return new Preferences { Paused = true };
        }
        catch (FileNotFoundException) { }
        catch (DirectoryNotFoundException) { }
        catch (Exception ex) when (ex is JsonException or IOException or UnauthorizedAccessException or ArgumentException)
        {
            // Do not resume sync when the last user preference is unknown.
            return new Preferences { Paused = true };
        }
        return new Preferences();
    }

    public void Save()
    {
        Directory.CreateDirectory(SettingsDirectory);
        File.WriteAllBytes(FilePath + ".tmp", JsonSerializer.SerializeToUtf8Bytes(this));
        File.Move(FilePath + ".tmp", FilePath, true);
    }

    public static bool AutoStart
    {
        get
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKey);
            return key?.GetValue("ClipBridge") is string;
        }
        set
        {
            using var key = Registry.CurrentUser.CreateSubKey(RunKey);
            if (value) key.SetValue("ClipBridge", $"\"{Environment.ProcessPath}\" --tray");
            else key.DeleteValue("ClipBridge", false);
        }
    }
}
