using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using NearbyNest.App.ViewModels;

namespace NearbyNest.App.Views;

/// <summary>Small dark dialogs built in code: a title, some content and a row of buttons.</summary>
public class Dialog : Window
{
    protected readonly StackPanel Body = new() { Margin = new Thickness(24, 20, 24, 20) };
    protected readonly StackPanel Buttons = new() { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 18, 0, 0) };

    public Dialog(string title, double width = 420)
    {
        Title = title;
        Width = width;
        SizeToContent = SizeToContent.Height;
        ResizeMode = ResizeMode.NoResize;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        ShowInTaskbar = false;
        this.UseDarkTitleBar();
        Content = Body;
        Loaded += (_, _) => Body.Children.Add(Buttons);
        try { Icon = new System.Windows.Media.Imaging.BitmapImage(new Uri("pack://application:,,,/Assets/nearbynest.ico")); } catch { }
    }

    protected TextBlock Heading(string text)
    {
        var t = new TextBlock { Text = text, FontSize = 17, FontWeight = FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 0, 0, 8) };
        Body.Children.Add(t);
        return t;
    }

    protected TextBlock Line(string text, bool muted = true)
    {
        var t = new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 2, 0, 2), TextTrimming = TextTrimming.None };
        if (muted) t.Style = (Style)FindResource("MutedText");
        Body.Children.Add(t);
        return t;
    }

    protected Button AddButton(string text, Action onClick, bool primary = false, bool isDefault = false, bool isCancel = false)
    {
        var b = new Button { Content = text, Margin = new Thickness(8, 0, 0, 0), IsDefault = isDefault, IsCancel = isCancel, MinWidth = 88 };
        if (primary) b.Style = (Style)FindResource("Primary");
        b.Click += (_, _) => onClick();
        Buttons.Children.Add(b);
        return b;
    }

    protected static Brush Res(string key) => (Brush)Application.Current.FindResource(key);

    /// <summary>Activates a window that may sit behind others (pop-ups from the tray).</summary>
    public void BringToFront()
    {
        Topmost = true;
        Show();
        Activate();
        Dispatcher.InvokeAsync(() => Topmost = false, DispatcherPriority.ApplicationIdle);
    }
}

/// <summary>Shown on this PC when another device asks to pair: the 6-digit PIN to type there.</summary>
public sealed class PinDisplayWindow : Dialog
{
    private readonly TextBlock _status;
    private readonly DispatcherTimer _timer = new() { Interval = TimeSpan.FromSeconds(1) };
    private int _left = (int)(NearbyNest.Core.Protocol.ProtocolConstants.PinTtlMs / 1000);

    public PinDisplayWindow(string peer, string pin) : base("Pair a device", 400)
    {
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        ShowInTaskbar = true;
        Heading($"{peer} wants to pair");
        Line($"Type this PIN on {peer}. Only pair with devices you own or trust.");
        Body.Children.Add(new TextBlock
        {
            Text = $"{pin[..3]} {pin[3..]}", FontSize = 44, FontWeight = FontWeights.SemiBold, HorizontalAlignment = HorizontalAlignment.Center,
            Margin = new Thickness(0, 16, 0, 8), Foreground = Res("Accent"), FontFamily = new FontFamily("Cascadia Mono, Consolas"),
        });
        _status = Line("");
        _status.HorizontalAlignment = HorizontalAlignment.Center;
        AddButton("Cancel", Close, isCancel: true);
        _timer.Tick += (_, _) =>
        {
            if (--_left <= 0) { Close(); return; }
            if (!_wrong) _status.Text = $"Expires in {_left} s";
        };
        _timer.Start();
        Closed += (_, _) => _timer.Stop();
    }

    private bool _wrong;
    public void ShowWrongPin()
    {
        _wrong = true;
        _status.Text = "A wrong PIN was entered. Try again on the other device.";
        _status.Foreground = Res("Danger");
    }
}

/// <summary>Asks for the PIN shown on the other device.</summary>
public sealed class PinEntryWindow : Dialog
{
    private readonly TextBox _box = new() { FontSize = 28, MaxLength = 6, HorizontalContentAlignment = HorizontalAlignment.Center, Margin = new Thickness(0, 14, 0, 4) };
    private string? _result;

    private PinEntryWindow(string peer) : base("Pair", 400)
    {
        Heading($"Enter the PIN shown on {peer}");
        Line("A 6-digit PIN is now on its screen. It proves both devices are yours and protects against eavesdroppers.");
        _box.FontFamily = new FontFamily("Cascadia Mono, Consolas");
        _box.PreviewTextInput += (_, e) => e.Handled = !e.Text.All(char.IsDigit);
        DataObject.AddPastingHandler(_box, (_, e) =>
        {
            var t = e.DataObject.GetData(typeof(string)) as string ?? "";
            var digits = new string(t.Where(char.IsDigit).ToArray());
            e.CancelCommand();
            _box.Text = digits.Length > 6 ? digits[..6] : digits;
        });
        Body.Children.Add(_box);
        var pair = AddButton("Pair", Submit, primary: true, isDefault: true);
        AddButton("Cancel", Close, isCancel: true);
        pair.IsEnabled = false;
        _box.TextChanged += (_, _) => pair.IsEnabled = _box.Text.Length == 6;
        Loaded += (_, _) => _box.Focus();
    }

    private void Submit()
    {
        if (_box.Text.Length != 6) return;
        // Arabic-Indic and other keyboard digits become ASCII, the form both apps use for the PIN.
        _result = new string(_box.Text.Select(c => (char)('0' + (int)char.GetNumericValue(c))).ToArray());
        Close();
    }

    public static string? Ask(Window? owner, string peer)
    {
        var w = new PinEntryWindow(peer);
        if (owner is { IsVisible: true }) w.Owner = owner; else w.WindowStartupLocation = WindowStartupLocation.CenterScreen;
        w.ShowDialog();
        return w._result;
    }
}

/// <summary>An incoming transfer: who, how many files, how big. Accept or decline.</summary>
public sealed class IncomingWindow : Dialog
{
    private readonly Action<bool> _decide;
    private bool _decided;

    public IncomingWindow(string peer, string title, string summary, IReadOnlyList<string> paths, string saveFolder, Action<bool> decide, Action<bool> alwaysAccept)
        : base("Incoming files", 460)
    {
        _decide = decide;
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        ShowInTaskbar = true;
        Heading($"{peer} wants to send you files");
        Line(title, muted: false);
        Line(summary);
        var list = new TextBlock
        {
            Text = string.Join("\n", paths.Take(8)) + (paths.Count > 8 ? $"\n… and {paths.Count - 8} more" : ""),
            Style = (Style)FindResource("MutedText"), Margin = new Thickness(0, 8, 0, 8), TextWrapping = TextWrapping.Wrap,
        };
        Body.Children.Add(list);
        Line($"Saves to {saveFolder}. Nothing is overwritten.");
        var always = new CheckBox { Content = $"Always accept from {peer}", Margin = new Thickness(0, 12, 0, 0) };
        Body.Children.Add(always);
        AddButton("Decline", () => Decide(false), isCancel: true);
        AddButton("Accept", () => { alwaysAccept(always.IsChecked == true); Decide(true); }, primary: true, isDefault: true);
        Closed += (_, _) => { if (!_decided) { _decided = true; _decide(false); } };
        Loaded += (_, _) => BringToFront();
    }

    private void Decide(bool ok)
    {
        _decided = true;
        _decide(ok);
        Close();
    }

    /// <summary>Closes without deciding (it was decided elsewhere, for example from the toast).</summary>
    public void CloseQuietly()
    {
        _decided = true;
        if (IsLoaded) Close();
    }
}

/// <summary>Text received from another device.</summary>
public sealed class TextWindow : Dialog
{
    public TextWindow(string peer, string text) : base("Text received", 480)
    {
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        ShowInTaskbar = true;
        Heading($"Text from {peer}");
        var box = new TextBox
        {
            Text = text, IsReadOnly = true, TextWrapping = TextWrapping.Wrap, MaxHeight = 320, MinHeight = 80,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto, Margin = new Thickness(0, 6, 0, 0),
        };
        Body.Children.Add(box);
        var copy = AddButton("Copy", () => { }, primary: true, isDefault: true);
        copy.Click += (_, _) =>
        {
            try { Clipboard.SetText(text); copy.Content = "Copied"; } catch { copy.Content = "Clipboard busy, try again"; }
        };
        if (Uri.TryCreate(text.Trim(), UriKind.Absolute, out var uri) && (uri.Scheme == "http" || uri.Scheme == "https"))
            AddButton("Open link", () => { Services.Shell.Open(uri.AbsoluteUri); Close(); });
        AddButton("Close", Close, isCancel: true);
        Loaded += (_, _) => BringToFront();
    }
}

/// <summary>Type or paste text to send.</summary>
public sealed class SendTextWindow : Dialog
{
    private readonly TextBox _box = new()
    {
        AcceptsReturn = true, TextWrapping = TextWrapping.Wrap, MinHeight = 120, MaxHeight = 320,
        VerticalScrollBarVisibility = ScrollBarVisibility.Auto, Margin = new Thickness(0, 6, 0, 0),
    };
    private string? _result;

    private SendTextWindow(string peer) : base("Send text", 480)
    {
        Heading($"Send text to {peer}");
        Line("Paste a link, a code or a note. It appears on the other device ready to copy.");
        try { if (Clipboard.ContainsText()) _box.Text = Clipboard.GetText(); } catch { }
        Body.Children.Add(_box);
        AddButton("Cancel", Close, isCancel: true);
        AddButton("Send", () => { _result = _box.Text; Close(); }, primary: true);
        Loaded += (_, _) => { _box.Focus(); _box.SelectAll(); };
    }

    public static string? Ask(Window owner, string peer)
    {
        var w = new SendTextWindow(peer) { Owner = owner };
        w.ShowDialog();
        return string.IsNullOrEmpty(w._result) ? null : w._result;
    }
}

/// <summary>Choose a paired, nearby device.</summary>
public sealed class DevicePickerWindow : Dialog
{
    private DeviceVm? _result;

    private DevicePickerWindow(IReadOnlyList<DeviceVm> devices, string what, string? detail) : base(what, 400)
    {
        Heading(what);
        if (detail != null) Line(detail);
        foreach (var d in devices)
        {
            var b = new Button { HorizontalContentAlignment = HorizontalAlignment.Left, Margin = new Thickness(0, 8, 0, 0), Padding = new Thickness(14, 10, 14, 10) };
            var row = new StackPanel { Orientation = Orientation.Horizontal };
            row.Children.Add(new TextBlock { Text = d.Glyph, FontFamily = (FontFamily)FindResource("Icons"), FontSize = 18, Margin = new Thickness(0, 0, 12, 0), VerticalAlignment = VerticalAlignment.Center });
            row.Children.Add(new TextBlock { Text = d.Name, VerticalAlignment = VerticalAlignment.Center });
            b.Content = row;
            b.HorizontalAlignment = HorizontalAlignment.Stretch;
            b.Click += (_, _) => { _result = d; Close(); };
            Body.Children.Add(b);
        }
        AddButton("Cancel", Close, isCancel: true);
    }

    public static DeviceVm? Pick(Window? owner, IReadOnlyList<DeviceVm> devices, string what, string? detail = null)
    {
        var w = new DevicePickerWindow(devices, what, detail);
        if (owner is { IsVisible: true }) w.Owner = owner;
        else { w.WindowStartupLocation = WindowStartupLocation.CenterScreen; w.ShowInTaskbar = true; w.Topmost = true; }
        w.ShowDialog();
        return w._result;
    }
}

public sealed class Confirm : Dialog
{
    private bool _ok;

    private Confirm(string heading, string text, string action) : base(heading, 400)
    {
        Heading(heading);
        Line(text);
        AddButton("Cancel", Close, isCancel: true);
        AddButton(action, () => { _ok = true; Close(); }, primary: true, isDefault: true);
    }

    public static bool Ask(Window owner, string heading, string text, string action)
    {
        var w = new Confirm(heading, text, action) { Owner = owner };
        w.ShowDialog();
        return w._ok;
    }
}
