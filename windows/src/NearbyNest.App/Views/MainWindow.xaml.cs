using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using Microsoft.Win32;
using NearbyNest.App.Services;
using NearbyNest.App.ViewModels;

namespace NearbyNest.App.Views;

public partial class MainWindow : Window
{
    private readonly MainViewModel _vm;
    private bool _toldAboutTray;

    public MainWindow(MainViewModel vm)
    {
        InitializeComponent();
        this.UseDarkTitleBar();
        DataContext = _vm = vm;
        DragEnter += (_, e) => { if (UiHelpers.DroppedPaths(e) != null) DropHint.Visibility = Visibility.Visible; };
        DragLeave += (_, _) => DropHint.Visibility = Visibility.Collapsed;
        Drop += Window_Drop;
    }

    /// <summary>Closing hides to the tray; Quit is in the tray menu.</summary>
    protected override void OnClosing(CancelEventArgs e)
    {
        if ((Application.Current as App)?.Quitting == true) return;
        e.Cancel = true;
        Hide();
        if (!_toldAboutTray)
        {
            _toldAboutTray = true;
            Notifier.Show("Nearby Nest is still running", "It stays in the tray so devices can find this PC. Right-click the tray icon to quit.");
        }
    }

    private static DeviceVm Device(object sender) => (DeviceVm)((FrameworkElement)sender).DataContext;

    // ---------- choosing files ----------

    public static string[]? PickFiles(Window owner)
    {
        var d = new OpenFileDialog { Multiselect = true, Title = "Choose files to send" };
        return d.ShowDialog(owner) == true ? d.FileNames : null;
    }

    public static string[]? PickFolders(Window owner)
    {
        var d = new OpenFolderDialog { Multiselect = true, Title = "Choose folders to send" };
        return d.ShowDialog(owner) == true ? d.FolderNames : null;
    }

    /// <summary>Asks which device when there is more than one; returns null if none or cancelled.</summary>
    private DeviceVm? ChooseTarget(string what)
    {
        var targets = _vm.SendTargets;
        if (targets.Count == 0)
        {
            _vm.Say("No paired device is nearby. Open Nearby Nest on your phone (same Wi-Fi), then pair it here.", true);
            return null;
        }
        return targets.Count == 1 ? targets[0] : DevicePickerWindow.Pick(this, targets, what);
    }

    private void SendFiles_Click(object sender, RoutedEventArgs e)
    {
        if (ChooseTarget("Send files to") is not { } d) return;
        if (PickFiles(this) is { } p) _vm.SendPaths(d, p);
    }

    private void SendFolder_Click(object sender, RoutedEventArgs e)
    {
        if (ChooseTarget("Send a folder to") is not { } d) return;
        if (PickFolders(this) is { } p) _vm.SendPaths(d, p);
    }

    private void SendText_Click(object sender, RoutedEventArgs e)
    {
        if (ChooseTarget("Send text to") is not { } d) return;
        if (SendTextWindow.Ask(this, d.Name) is { } t) _vm.SendText(d, t);
    }

    private void Window_Drop(object sender, DragEventArgs e)
    {
        DropHint.Visibility = Visibility.Collapsed;
        if (e.Handled || UiHelpers.DroppedPaths(e) is not { } paths) return;
        if (ChooseTarget("Send to") is { } d) _vm.SendPaths(d, paths);
    }

    // ---------- device cards ----------

    private void Card_DragEnter(object sender, DragEventArgs e)
    {
        var d = Device(sender);
        var ok = UiHelpers.DroppedPaths(e) != null && d.Paired && d.Online;
        e.Effects = ok ? DragDropEffects.Copy : DragDropEffects.None;
        d.DropTarget = ok;
        DropHint.Visibility = Visibility.Collapsed;
        e.Handled = true;
    }

    private void Card_DragLeave(object sender, DragEventArgs e) => Device(sender).DropTarget = false;

    private void Card_Drop(object sender, DragEventArgs e)
    {
        var d = Device(sender);
        d.DropTarget = false;
        DropHint.Visibility = Visibility.Collapsed;
        e.Handled = true;
        if (UiHelpers.DroppedPaths(e) is { } paths) _vm.SendPaths(d, paths);
    }

    private void Card_Click(object sender, MouseButtonEventArgs e)
    {
        if (e.OriginalSource is DependencyObject o && FindParent<Button>(o) != null) return;
        CardAction(Device(sender));
    }

    private void CardAction_Click(object sender, RoutedEventArgs e) => CardAction(Device(sender));

    private void CardAction(DeviceVm d)
    {
        if (!d.Paired) { _vm.Pair(d, this); return; }
        if (PickFiles(this) is { } p) _vm.SendPaths(d, p);
    }

    private static DeviceVm MenuDevice(object sender) => (DeviceVm)((MenuItem)sender).DataContext;
    private void CardSendFiles_Click(object sender, RoutedEventArgs e) { if (PickFiles(this) is { } p) _vm.SendPaths(MenuDevice(sender), p); }
    private void CardSendFolder_Click(object sender, RoutedEventArgs e) { if (PickFolders(this) is { } p) _vm.SendPaths(MenuDevice(sender), p); }
    private void CardSendText_Click(object sender, RoutedEventArgs e)
    {
        var d = MenuDevice(sender);
        if (SendTextWindow.Ask(this, d.Name) is { } t) _vm.SendText(d, t);
    }
    private void CardSendClipboard_Click(object sender, RoutedEventArgs e)
    {
        var d = MenuDevice(sender);
        if (Clipboard.ContainsFileDropList()) { _vm.SendPaths(d, Clipboard.GetFileDropList().Cast<string>().ToList()); return; }
        var text = Clipboard.ContainsText() ? Clipboard.GetText() : null;
        if (string.IsNullOrEmpty(text)) { _vm.Say("The clipboard has no text or files.", true); return; }
        _vm.SendText(d, text);
    }
    private void CardPair_Click(object sender, RoutedEventArgs e) => _vm.Pair(MenuDevice(sender), this);
    private void CardUnpair_Click(object sender, RoutedEventArgs e)
    {
        var d = MenuDevice(sender);
        if (d.Paired && Confirm.Ask(this, $"Unpair {d.Name}?", "It won't be able to send to this PC until you pair again.", "Unpair")) _vm.Unpair(d);
    }

    // ---------- transfers ----------

    private static TransferVm Transfer(object sender) => (TransferVm)((FrameworkElement)sender).DataContext;
    private void Cancel_Click(object sender, RoutedEventArgs e) => _vm.Cancel(Transfer(sender));
    private void Resume_Click(object sender, RoutedEventArgs e) => _vm.Resume(Transfer(sender));
    private void Show_Click(object sender, RoutedEventArgs e)
    {
        var t = Transfer(sender);
        var first = t.Files.FirstOrDefault(f => f.Location != null)?.Location;
        if (first != null) Shell.OpenFolder(first);
    }
    private void ClearHistory_Click(object sender, RoutedEventArgs e) => _vm.ClearHistory();
    private void OpenSaveFolder_Click(object sender, RoutedEventArgs e)
    {
        System.IO.Directory.CreateDirectory(_vm.SaveFolder);
        Shell.OpenFolder(_vm.SaveFolder);
    }

    private void Settings_Click(object sender, RoutedEventArgs e) => new SettingsWindow(_vm) { Owner = this }.ShowDialog();
    private void Firewall_Click(object sender, RoutedEventArgs e) => _vm.FixFirewall();

    private static T? FindParent<T>(DependencyObject o) where T : DependencyObject
    {
        while (o != null && o is not T) o = System.Windows.Media.VisualTreeHelper.GetParent(o);
        return o as T;
    }
}
