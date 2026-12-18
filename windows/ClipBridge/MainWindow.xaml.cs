using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Diagnostics;
using System.Windows.Interop;
using System.Windows.Media.Imaging;
using Microsoft.Win32;
using QRCoder;
using Forms = System.Windows.Forms;

namespace ClipBridge;

public partial class MainWindow : Window
{
    private readonly Preferences _prefs;
    private readonly BridgeServer _server;
    private readonly ObservableCollection<HistoryRow> _history = [];
    private readonly ObservableCollection<TransferRow> _transfers = [];
    private ClipboardBridge? _clipboard;
    private Forms.NotifyIcon? _tray;
    private Forms.ToolStripMenuItem? _trayPause;
    private PairDialog? _pair;
    private BluetoothListener? _bluetooth;
    private string? _selectedAddress, _qr;
    private bool _closing;
    private record HistoryRow(Clip Content, string Preview, string Details);
    private record TrustRow(string Id, string Name, string Details);

    public MainWindow() : this(Preferences.Load()) { }

    internal MainWindow(Preferences prefs, string? dataDirectory = null)
    {
        _prefs = prefs;
        _server = new BridgeServer(prefs.Folder, prefs.Paused, dataDirectory, advertise: dataDirectory == null);
        InitializeComponent();
        PcName.Text = _server.Name;
        VersionLabel.Text = "ClipBridge  " + typeof(App).Assembly.GetName().Version?.ToString(3);
        HistoryList.ItemsSource = _history;
        TransfersList.ItemsSource = _transfers;
        KeepHistory.IsChecked = prefs.History;
        FilesClipboard.IsChecked = prefs.CopyFiles;
        NotificationToggle.IsChecked = prefs.Notify;
        Shortcuts.IsChecked = prefs.Hotkeys;
        FolderPath.Text = prefs.Folder;
        try { Boot.IsChecked = Preferences.AutoStart; }
        catch (Exception) { Boot.IsEnabled = false; }
        DevicesNav.IsChecked = true;
        RefreshHistory();
        Refresh();
        _server.Changed += () => Dispatcher.InvokeAsync(Refresh);
        _server.Error += message => Dispatcher.InvokeAsync(() => Report(message));
        _server.Confirm += request => Dispatcher.InvokeAsync(() => Confirm(request)).Task;
        _server.ReceivedClip += clip => Dispatcher.InvokeAsync(() => _clipboard?.PutText(clip));
        _server.ReceivedFile += file => Dispatcher.InvokeAsync(() => Receive(file));
        _server.Progress += value => Dispatcher.InvokeAsync(() => Progress(value));
    }

    internal void Start(bool tray, bool diagnostic = false)
    {
        _clipboard = new ClipboardBridge(this, _server, _prefs);
        _clipboard.Show += Restore;
        _clipboard.Pause += Pause;
        _clipboard.Error += Report;
        _clipboard.Copied += Record;
        _clipboard.Start();
        CreateTray();
        _server.Start();
        if (_prefs.Bluetooth && !diagnostic) _ = SetBluetooth(true);
        Refresh();
        if (!diagnostic && (!tray || Banner.Visibility == Visibility.Visible)) Restore();
    }

    private void CreateTray()
    {
        var menu = new Forms.ContextMenuStrip();
        menu.Items.Add("Открыть ClipBridge", null, (_, _) => Restore());
        _trayPause = new Forms.ToolStripMenuItem();
        _trayPause.Click += (_, _) => Pause();
        menu.Items.Add(_trayPause);
        menu.Items.Add("Полученные файлы", null, (_, _) => BrowseFolder());
        menu.Items.Add(new Forms.ToolStripSeparator());
        menu.Items.Add("Выйти", null, (_, _) => Exit());
        using var stream = Application.GetResourceStream(new Uri("pack://application:,,,/ClipBridge;component/ClipBridge.ico")).Stream;
        _tray = new Forms.NotifyIcon
        {
            Text = "ClipBridge",
            Icon = new System.Drawing.Icon(stream, 32, 32),
            ContextMenuStrip = menu,
            Visible = true
        };
        _tray.MouseClick += (_, e) => { if (e.Button == Forms.MouseButtons.Left) Restore(); };
        _tray.BalloonTipClicked += (_, _) => { FilesNav.IsChecked = true; Restore(); };
    }

    private void Refresh()
    {
        if (_closing) return;
        var phone = _server.Connected;
        bool online = phone != null, send = _server.CanSend;
        bool paused = _server.Paused, remote = phone?.RemotePaused == true;
        string status = paused ? "На паузе" : remote ? "Пауза на телефоне" : online ? "Подключено" : "Нет подключения";
        StatusDot.Fill = (Brush)FindResource(paused || remote ? "Warn" : online ? "Mint" : "Muted");
        StatusTitle.Text = status;
        StatusNote.Text = phone?.Name ?? _server.Name;
        PauseIcon.Text = paused ? "\uE768" : "\uE769";
        PauseText.Text = paused ? "Продолжить" : "Пауза";
        PauseButton.ToolTip = paused ? "Возобновить синхронизацию" : "Приостановить синхронизацию и передачу файлов";
        if (_tray != null)
        {
            _tray.Text = "ClipBridge · " + status;
            _trayPause!.Text = paused ? "Продолжить" : "Приостановить";
        }

        ConnectedCard.Visibility = VisibleIf(online);
        PairCard.Visibility = VisibleIf(!online);
        ConnectedSend.IsEnabled = SelectButton.IsEnabled = send;
        SendHint.Text = send ? "Получатель — " + phone?.Name : paused
            ? "Возобновите синхронизацию для отправки." : remote
            ? "Возобновите синхронизацию на телефоне." : "Сначала подключите телефон.";
        if (phone != null)
        {
            ActiveName.Text = phone.Name;
            string latency = phone.LatencyMs is int ms ? $"  ·  {ms} мс" : "";
            ActiveNetwork.Text = phone.Network + (phone.Ip.Length > 0 ? "  ·  " + phone.Ip : "") + latency;
            SyncText.Text = send ? "Буфер синхронизируется" : status;
        }
        var peers = _server.Peers.Select(p => new TrustRow(p.Id, p.Name,
            p.Id == phone?.Id ? status : $"Первое подключение  ·  {p.Added.LocalDateTime:dd.MM.yyyy}")).ToList();
        EmptyTrust.Visibility = VisibleIf(peers.Count == 0);
        if (TrustList.ItemsSource is not IEnumerable<TrustRow> old || !old.SequenceEqual(peers))
            TrustList.ItemsSource = peers;
        RefreshAddress();
    }

    private void RefreshAddress()
    {
        var addresses = _server.Addresses;
        var address = addresses.FirstOrDefault(a => a.Ip == _selectedAddress) ?? addresses.FirstOrDefault();
        if (_selectedAddress != address?.Ip) _selectedAddress = null;
        AddressLabel.Text = address == null
            ? "Нет доступной сети. Подключите компьютер к роутеру или точке доступа телефона."
            : $"IP компьютера   {address.Ip}  ·  {address.Network}";
        NextAddress.Visibility = VisibleIf(addresses.Count > 1);
        QrBox.Visibility = VisibleIf(address != null);
        if (_qr == address?.Qr) return;
        _qr = address?.Qr;
        if (address == null) { QrCode.Source = null; return; }
        using var qr = QRCodeGenerator.GenerateQrCode(address.Qr, QRCodeGenerator.ECCLevel.M);
        using var code = new PngByteQRCode(qr);
        using var stream = new MemoryStream(code.GetGraphic(8));
        QrCode.Source = BitmapFrame.Create(stream, BitmapCreateOptions.None, BitmapCacheOption.OnLoad);
    }

    private void ChangeNetwork(object sender, RoutedEventArgs e)
    {
        var addresses = _server.Addresses.Select(a => a.Ip).ToList();
        if (addresses.Count == 0) return;
        int current = Math.Max(0, addresses.IndexOf(_selectedAddress ?? ""));
        _selectedAddress = current + 1 == addresses.Count ? null : addresses[current + 1];
        RefreshAddress();
    }

    private bool Confirm(PairRequest request)
    {
        if (_pair != null || _closing) return false;
        Restore();
        _pair = new PairDialog(request) { Owner = this };
        try { return _pair.ShowDialog() == true; }
        finally { _pair = null; }
    }

    private void Forget(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { DataContext: TrustRow peer }) return;
        if (MessageBox.Show(this, $"Отключить «{peer.Name}» и отозвать доступ? Для нового подключения понадобится подтверждение.",
            "ClipBridge", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) != MessageBoxResult.Yes) return;
        try { _server.Revoke(peer.Id); ClearHistory(sender, e); Refresh(); }
        catch (Exception) { Report("Не удалось сохранить изменения списка доверенных устройств."); }
    }

    private void Pause()
    {
        if (_closing) return;
        _prefs.Paused = !_server.Paused;
        _server.SetPaused(_prefs.Paused);
        Save();
        Refresh();
    }

    private void TogglePause(object sender, RoutedEventArgs e) => Pause();

    private void Receive(Receipt file)
    {
        if (_closing) return;
        if (_clipboard != null) _ = _clipboard.PutFileAsync(file);
        if (_prefs.Notify && _tray != null)
            _tray.ShowBalloonTip(4000, "Файл получен", Path.GetFileName(file.Path), Forms.ToolTipIcon.Info);
    }

    private void Progress(Transfer transfer)
    {
        if (_closing) return;
        int i = 0;
        while (i < _transfers.Count && _transfers[i].Transfer.Id != transfer.Id) ++i;
        var update = new TransferRow(transfer);
        if (i == _transfers.Count) _transfers.Insert(0, update);
        else
        {
            var previous = _transfers[i];
            _transfers[i] = update;
            if (i > 0 && previous.Transfer.Stage == Stage.Queued && transfer.Stage == Stage.Active)
                _transfers.Move(i, 0);
        }
        if (_transfers.Count > 120)
        {
            var last = _transfers.LastOrDefault(t => t.Finished);
            if (last != null) _transfers.Remove(last);
        }
        EmptyTransfers.Visibility = VisibleIf(_transfers.Count == 0);
        int n = _transfers.Count(t => !t.Finished);
        CountLabel.Text = n == 0 ? "" : n.ToString();
        if (transfer.Stage == Stage.Failed && transfer.Error != null) Report(transfer.Error);
    }

    private void CancelTransfer(object sender, RoutedEventArgs e)
    {
        if (sender is Button { DataContext: TransferRow row }) _server.Cancel(row.Transfer.Id);
    }

    private void Record(Clip clip, bool sending)
    {
        if (!_prefs.History || clip.Text.Length > 48_000 || clip.Html?.Length > 96_000) return;
        if (_history.FirstOrDefault()?.Content == clip) return;
        string preview = clip.Text[..Math.Min(clip.Text.Length, 280)];
        string source = sending ? "С компьютера" : "С телефона";
        _history.Insert(0, new HistoryRow(clip, preview, $"{source}  ·  {DateTime.Now:HH:mm}"));
        while (_history.Count > 40) _history.RemoveAt(_history.Count - 1);
        RefreshHistory();
    }

    private void RefreshHistory()
    {
        EmptyHistory.Text = _prefs.History ? "Переданные тексты появятся здесь." : "История отключена. Синхронизация работает независимо от неё.";
        EmptyHistory.Visibility = VisibleIf(_history.Count == 0);
        ClearButton.Visibility = VisibleIf(_history.Count > 0);
    }

    private void CopyPrevious(object sender, RoutedEventArgs e)
    {
        if (sender is Button { DataContext: HistoryRow row }) _clipboard?.PutText(row.Content, true);
    }

    private void ClearHistory(object sender, RoutedEventArgs e)
    {
        _history.Clear();
        RefreshHistory();
    }

    private async void ChangeBluetooth(object sender, RoutedEventArgs e)
    {
        await SetBluetooth(BluetoothToggle.IsChecked == true);
        if (_closing) return;
        _prefs.Bluetooth = _bluetooth != null;
        Save();
    }

    private async Task SetBluetooth(bool enabled)
    {
        _bluetooth?.Dispose();
        _bluetooth = null;
        BluetoothToggle.IsChecked = enabled;
        if (!enabled)
        {
            BluetoothHint.Text = "Если VPN мешает соединению по Wi-Fi, свяжите устройства в настройках Bluetooth.";
            return;
        }
        BluetoothToggle.IsEnabled = false;
        BluetoothHint.Text = "Подготовка Bluetooth…";
        try
        {
            _bluetooth = new BluetoothListener(_server.ServeBluetoothAsync);
            await _bluetooth.StartAsync();
            BluetoothHint.Text = "Приём включён. После сопряжения в системе выберите этот ПК в ClipBridge на телефоне.";
        }
        catch (Exception)
        {
            _bluetooth?.Dispose();
            _bluetooth = null;
            BluetoothToggle.IsChecked = false;
            BluetoothHint.Text = "Не удалось запустить Bluetooth. Проверьте, включён ли адаптер, и повторите попытку.";
        }
        finally { BluetoothToggle.IsEnabled = true; }
    }

    private void SavePreferences(object sender, RoutedEventArgs e)
    {
        _prefs.CopyFiles = FilesClipboard.IsChecked == true;
        _prefs.Notify = NotificationToggle.IsChecked == true;
        _prefs.History = KeepHistory.IsChecked == true;
        _prefs.Hotkeys = Shortcuts.IsChecked == true;
        if (sender == Shortcuts) _clipboard?.UpdateHotkeys();
        if (!_prefs.History) _history.Clear();
        RefreshHistory();
        Save();
    }

    private void ChangeAutoStart(object sender, RoutedEventArgs e)
    {
        try { Preferences.AutoStart = Boot.IsChecked == true; }
        catch (Exception)
        {
            Boot.IsChecked = Boot.IsChecked != true;
            Report("Windows не разрешила изменить автозапуск.");
        }
    }

    private void Save()
    {
        try { _prefs.Save(); }
        catch (Exception) { Report("Изменения действуют только до выхода. Не удалось сохранить настройки."); }
    }

    private void ChangeFolder(object sender, RoutedEventArgs e)
    {
        var chooser = new OpenFolderDialog { Title = "Папка для полученных файлов", InitialDirectory = _prefs.Folder };
        if (chooser.ShowDialog(this) != true) return;
        _server.SaveFolder = _prefs.Folder = FolderPath.Text = chooser.FolderName;
        Save();
    }

    private void OpenFolder(object sender, RoutedEventArgs e) => BrowseFolder();
    private void BrowseFolder()
    {
        try
        {
            Directory.CreateDirectory(_prefs.Folder);
            Process.Start(new ProcessStartInfo("explorer.exe") { ArgumentList = { _prefs.Folder } });
        }
        catch (Exception) { Report("Не удалось открыть папку. Выберите другую папку в настройках."); }
    }

    private void SelectFiles(object sender, RoutedEventArgs e)
    {
        var picker = new OpenFileDialog { Title = "Отправить на телефон", Multiselect = true, DereferenceLinks = false };
        if (picker.ShowDialog(this) == true) Send(picker.FileNames);
    }

    private void Send(string[] paths)
    {
        FilesNav.IsChecked = true;
        if (!_server.CanSend) { Report(SendHint.Text); return; }
        try
        {
            foreach (var file in paths)
            {
                if (!File.Exists(file)) Report("Выберите отдельные файлы. Для папок сначала создайте архив.");
                else if (!_server.SendFile(file)) Report($"Не удалось отправить «{Path.GetFileName(file)}».");
            }
        }
        catch (Exception) { Report("Не удалось открыть файл для отправки."); }
    }

    private void WindowDragOver(object sender, DragEventArgs e)
    {
        bool allow = _server.CanSend && e.Data.GetDataPresent(DataFormats.FileDrop);
        e.Effects = allow ? DragDropEffects.Copy : DragDropEffects.None;
        DropTarget.Visibility = VisibleIf(allow);
        e.Handled = true;
    }

    private void WindowDrop(object sender, DragEventArgs e)
    {
        DropTarget.Visibility = Visibility.Collapsed;
        if (e.Data.GetData(DataFormats.FileDrop) is string[] files) Send(files);
        e.Handled = true;
    }

    private void WindowDragLeave(object sender, DragEventArgs e) => DropTarget.Visibility = Visibility.Collapsed;

    private void Navigate(object sender, RoutedEventArgs e)
    {
        TitleText.Text = sender == DevicesNav ? "Устройства" : sender == ClipboardNav ? "Буфер обмена"
            : sender == FilesNav ? "Передача файлов" : "Настройки";
        DevicesPage.Visibility = VisibleIf(sender == DevicesNav);
        ClipboardPage.Visibility = VisibleIf(sender == ClipboardNav);
        FilesPage.Visibility = VisibleIf(sender == FilesNav);
        SettingsPage.Visibility = VisibleIf(sender == SettingsNav);
        ContentScroll.ScrollToTop();
    }

    private void Report(string message)
    {
        BannerText.Text = message;
        Banner.Visibility = Visibility.Visible;
    }
    private void Dismiss(object sender, RoutedEventArgs e) => Banner.Visibility = Visibility.Collapsed;
    private static Visibility VisibleIf(bool value) => value ? Visibility.Visible : Visibility.Collapsed;
    private void Maximize(object sender, RoutedEventArgs e) =>
        WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;
    private void Minimize(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;
    private void ToTray(object sender, RoutedEventArgs e) => Hide();
    private void Quit(object sender, RoutedEventArgs e) => Exit();
    private void OnWindowStateChanged(object sender, EventArgs e)
    {
        bool maximized = WindowState == WindowState.Maximized;
        RootGrid.Margin = maximized ? SystemParameters.WindowResizeBorderThickness : new Thickness(0);
        MaxButton.Content = maximized ? "\uE923" : "\uE922";
        MaxButton.ToolTip = maximized ? "Восстановить" : "Развернуть";
    }

    internal void Restore()
    {
        if (_closing) return;
        if (_pair != null) { _pair.Activate(); return; }
        if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
        Show();
        Activate();
    }

    private void OnClosing(object? sender, CancelEventArgs e)
    {
        if (_closing || Application.Current.Dispatcher.HasShutdownStarted) return;
        e.Cancel = true;
        Hide();
    }

    internal void Cleanup()
    {
        _bluetooth?.Dispose();
        _bluetooth = null;
        if (_closing) return;
        _closing = true;
        _pair?.Close();
        _clipboard?.Dispose();
        if (_tray != null)
        {
            _tray.Visible = false;
            _tray.ContextMenuStrip?.Dispose();
            _tray.Icon?.Dispose();
            _tray.Dispose();
        }
        _server.Dispose();
    }

    private void Exit()
    {
        Cleanup();
        Application.Current.Shutdown();
    }
}

internal record TransferRow(Transfer Transfer)
{
    public string Icon => Transfer.Sending ? "\uE898" : "\uE896";
    public string Name => Transfer.Name;
    public bool Finished => Transfer.Stage is Stage.Complete or Stage.Failed;
    public Visibility CancelVisibility => Finished || !Transfer.Sending && Transfer.Stage == Stage.Queued
        ? Visibility.Collapsed : Visibility.Visible;
    public Visibility BarVisibility => Transfer.Stage == Stage.Active ? Visibility.Visible : Visibility.Collapsed;
    public bool Indeterminate => Transfer.Size <= 0;
    public double Percent => Indeterminate ? 0 : Math.Clamp(100.0 * Transfer.Bytes / Transfer.Size, 0, 100);
    public string Details
    {
        get
        {
            string size = Transfer.Size >= 0 ? Format(Transfer.Size) : "размер неизвестен";
            string direction = Transfer.Sending ? "Отправлено" : "Получено";
            return Transfer.Stage switch
            {
                Stage.Queued => $"В очереди  ·  {size}",
                Stage.Verifying => $"Проверка SHA-256  ·  {size}",
                Stage.Complete => $"{direction}  ·  {size}",
                Stage.Failed => Transfer.Error ?? "Прервано",
                _ => ProgressText(size)
            };
        }
    }

    private string ProgressText(string size)
    {
        double speed = Transfer.BytesPerSecond;
        string count = Indeterminate ? Format(Transfer.Bytes) : $"{Percent:F0}%  ·  {Format(Transfer.Bytes)} из {size}";
        if (speed <= 0) return count;
        count += $"  ·  {Format(speed)}/с";
        if (Indeterminate) return count;
        double seconds = Math.Max(0, Math.Ceiling((Transfer.Size - Transfer.Bytes) / speed));
        string eta = seconds < 60 ? $"{seconds:F0} с" : seconds < 3600 ?
            $"{Math.Ceiling(seconds / 60):F0} мин" : $"{seconds / 3600:F1} ч";
        return $"{count}  ·  осталось {eta}";
    }

    private static string Format(double bytes)
    {
        string[] units = ["Б", "КБ", "МБ", "ГБ", "ТБ", "ПБ", "ЭБ"];
        int i = 0;
        while (bytes >= 1024 && i < units.Length - 1) { bytes /= 1024; i++; }
        return $"{bytes:0.#} {units[i]}";
    }
}
