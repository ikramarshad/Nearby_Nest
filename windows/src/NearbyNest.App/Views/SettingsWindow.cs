using System.IO;
using System.Windows;
using System.Windows.Controls;
using Microsoft.Win32;
using NearbyNest.App.Services;
using NearbyNest.App.ViewModels;

namespace NearbyNest.App.Views;

public sealed class SettingsWindow : Dialog
{
    private readonly MainViewModel _vm;
    private readonly StackPanel _trusted = new();

    public SettingsWindow(MainViewModel vm) : base("Settings", 520)
    {
        _vm = vm;
        var s = vm.Settings;

        Heading("Settings");

        Section("THIS PC");
        Line("Name other devices see");
        var name = new TextBox { Text = vm.Identity.Name, MaxLength = 40, Margin = new Thickness(0, 4, 0, 0) };
        Body.Children.Add(name);

        Section("SAVING");
        Line("Received files go to");
        var folderRow = new DockPanel { Margin = new Thickness(0, 4, 0, 0) };
        var change = new Button { Content = "Change…", Margin = new Thickness(8, 0, 0, 0) };
        DockPanel.SetDock(change, Dock.Right);
        var folder = new TextBox { Text = s.SaveFolder, IsReadOnly = true };
        folderRow.Children.Add(change);
        folderRow.Children.Add(folder);
        Body.Children.Add(folderRow);
        change.Click += (_, _) =>
        {
            var d = new OpenFolderDialog { Title = "Where should received files go?", InitialDirectory = Directory.Exists(folder.Text) ? folder.Text : null };
            if (d.ShowDialog(this) == true) folder.Text = d.FolderName;
        };
        Line("Applies to new transfers. Files are never overwritten; duplicates get “ (1)”.");

        Section("WINDOWS");
        var autostart = new CheckBox { Content = "Start with Windows (in the tray)", IsChecked = s.StartWithWindows };
        var explorer = new CheckBox { Content = "Show “Send to phone” when right-clicking files in Explorer", IsChecked = s.ExplorerMenu };
        Body.Children.Add(autostart);
        Body.Children.Add(explorer);

        Section("PAIRED DEVICES");
        Body.Children.Add(_trusted);
        FillTrusted();

        Line($"This PC's security fingerprint: {Group(vm.Identity.Fingerprint[..32])}").Margin = new Thickness(0, 14, 0, 0);

        AddButton("Cancel", Close, isCancel: true);
        AddButton("Save", () =>
        {
            try
            {
                vm.Rename(name.Text);
                if (!string.Equals(folder.Text, s.SaveFolder, StringComparison.OrdinalIgnoreCase))
                {
                    vm.UseSaveFolder(folder.Text);
                    s.SaveFolder = folder.Text;
                }
                s.StartWithWindows = autostart.IsChecked == true;
                s.ExplorerMenu = explorer.IsChecked == true;
                s.Save();
                Autostart.Set(s.StartWithWindows);
                ExplorerMenu.Set(s.ExplorerMenu);
                Close();
            }
            catch (UnauthorizedAccessException) { vm.Say("Windows denied access to that folder. Choose another one.", true); }
            catch (Exception e) { vm.Say(e.Message, true); }
        }, primary: true, isDefault: true);
    }

    private static string Group(string hex) => string.Join(" ", Enumerable.Range(0, hex.Length / 4).Select(i => hex.Substring(i * 4, 4)));

    private void Section(string text) =>
        Body.Children.Add(new TextBlock { Text = text, Style = (Style)FindResource("Section") });

    private void FillTrusted()
    {
        _trusted.Children.Clear();
        var all = _vm.Trust.All();
        if (all.Count == 0) { _trusted.Children.Add(new TextBlock { Text = "None yet.", Style = (Style)FindResource("MutedText") }); return; }
        var online = _vm.Devices.Where(d => d.Online).Select(d => d.Id).ToHashSet();
        foreach (var t in all)
        {
            var isOnline = online.Contains(t.Id);
            var card = new Border { Style = (Style)FindResource("Card"), Margin = new Thickness(0, 0, 0, 8), Padding = new Thickness(12, 8, 12, 8) };
            var row = new DockPanel();
            var unpair = new Button { Content = isOnline ? "Unpair" : "Remove", Padding = new Thickness(10, 4, 10, 4), VerticalAlignment = VerticalAlignment.Center };
            DockPanel.SetDock(unpair, Dock.Right);
            unpair.Click += (_, _) =>
            {
                if (!Confirm.Ask(this, isOnline ? $"Unpair {t.Name}?" : $"Remove {t.Name}?",
                        isOnline ? "It won't be able to send to this PC until you pair again." : "It's not on this network right now. To use it again, pair again.",
                        isOnline ? "Unpair" : "Remove")) return;
                var d = _vm.Devices.FirstOrDefault(x => x.Id == t.Id);
                if (d != null) _vm.Unpair(d); else _vm.Trust.Remove(t.Id);
                _vm.LastSeen?.Forget([t.Id]);
                Dispatcher.InvokeAsync(FillTrusted, System.Windows.Threading.DispatcherPriority.Background);
            };
            var info = new StackPanel();
            info.Children.Add(new TextBlock { Text = t.Name, FontWeight = FontWeights.SemiBold });
            info.Children.Add(new TextBlock { Text = SeenText(isOnline, _vm.LastSeen?.Get(t.Id)), Style = (Style)FindResource("MutedText") });
            info.Children.Add(new TextBlock { Text = $"Paired {DateTimeOffset.FromUnixTimeMilliseconds(t.PairedAt).LocalDateTime:MMM d, yyyy} · {Group(t.Fingerprint[..16])}", Style = (Style)FindResource("MutedText") });
            var auto = new CheckBox { Content = "Accept files automatically", IsChecked = t.AutoAccept, Margin = new Thickness(0, 4, 0, 0), FontSize = 12.5 };
            auto.Checked += (_, _) => _vm.SetAutoAccept(t.Id, true);
            auto.Unchecked += (_, _) => _vm.SetAutoAccept(t.Id, false);
            info.Children.Add(auto);
            row.Children.Add(unpair);
            row.Children.Add(info);
            card.Child = row;
            _trusted.Children.Add(card);
        }
        var offline = all.Count(t => !online.Contains(t.Id));
        if (offline > 0)
        {
            var removeAll = new Button
            {
                Content = offline == 1 ? "Remove 1 offline device" : $"Remove all {offline} offline devices",
                HorizontalAlignment = HorizontalAlignment.Left, Padding = new Thickness(10, 4, 10, 4), Margin = new Thickness(0, 2, 0, 0),
            };
            removeAll.Click += (_, _) =>
            {
                if (!Confirm.Ask(this, "Remove offline devices?",
                        $"Removes {offline} paired {(offline == 1 ? "device" : "devices")} that aren't on this network right now. Pair again to use them.", "Remove")) return;
                _vm.RemoveOffline();
                Dispatcher.InvokeAsync(FillTrusted, System.Windows.Threading.DispatcherPriority.Background);
            };
            _trusted.Children.Add(removeAll);
        }
    }

    private static string SeenText(bool online, long? at)
    {
        if (online) return "Online now";
        if (at is not { } ms || ms <= 0) return "Not seen since pairing";
        var ago = DateTimeOffset.UtcNow - DateTimeOffset.FromUnixTimeMilliseconds(ms);
        return ago.TotalMinutes < 1 ? "Last seen just now"
            : ago.TotalHours < 1 ? $"Last seen {(int)ago.TotalMinutes} min ago"
            : ago.TotalDays < 1 ? $"Last seen {(int)ago.TotalHours} h ago"
            : ago.TotalDays < 7 ? $"Last seen {(int)ago.TotalDays} {((int)ago.TotalDays == 1 ? "day" : "days")} ago"
            : $"Last seen {DateTimeOffset.FromUnixTimeMilliseconds(ms).LocalDateTime:MMM d, yyyy}";
    }
}

/// <summary>First launch: explains the firewall prompt and sets up Windows integration.</summary>
public sealed class FirstRunWindow : Dialog
{
    public FirstRunWindow(MainViewModel vm) : base("Welcome to Nearby Nest", 500)
    {
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        ShowInTaskbar = true;
        var s = vm.Settings;
        Heading("Welcome to Nearby Nest");
        Line("Send files, folders and text between this PC and your phones and PCs on the same Wi-Fi. Nothing goes through the internet.", muted: false);
        Line("");
        Line("One-time setup: Windows Firewall blocks incoming connections by default. Nearby Nest needs one rule so your phone can find this PC " +
             "and send to it. Windows will ask for administrator permission once. Only devices you pair with a PIN can send anything, and all traffic is encrypted.");
        var autostart = new CheckBox { Content = "Start with Windows (in the tray)", IsChecked = true, Margin = new Thickness(0, 14, 0, 0) };
        var explorer = new CheckBox { Content = "Add “Send to phone” to Explorer's right-click menu", IsChecked = true };
        Body.Children.Add(autostart);
        Body.Children.Add(explorer);

        void Finish(bool firewall)
        {
            s.StartWithWindows = autostart.IsChecked == true;
            s.ExplorerMenu = explorer.IsChecked == true;
            s.FirstRunDone = true;
            s.Save();
            try { Autostart.Set(s.StartWithWindows); ExplorerMenu.Set(s.ExplorerMenu); } catch { }
            Close();
            if (firewall) vm.FixFirewall(); else vm.CheckFirewall();
        }

        AddButton("Skip firewall", () => Finish(false));
        AddButton("Allow and continue", () => Finish(true), primary: true, isDefault: true);
    }
}
