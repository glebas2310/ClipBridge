using System.Windows.Threading;

namespace ClipBridge;

public partial class PairDialog : Window
{
    public PairDialog(PairRequest request)
    {
        InitializeComponent();
        PhoneName.Text = request.Name;
        Code.Text = request.Code.Insert(3, " ");
        // A keypress or click already in progress must never approve a new peer.
        var timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        timer.Tick += (_, _) =>
        {
            if (Allow.IsEnabled) Close();
            else
            {
                Allow.IsEnabled = true;
                timer.Interval = TimeSpan.FromSeconds(84);
            }
        };
        Closed += (_, _) => timer.Stop();
        timer.Start();
    }

    private void Accept(object sender, RoutedEventArgs e) => DialogResult = true;
}
