using System.Windows;
using NearbyNest.App.ViewModels;
using Forms = System.Windows.Forms;

namespace NearbyNest.App.Views;

/// <summary>Tray icon: open, receive on/off, quit.</summary>
public sealed class Tray : IDisposable
{
    private readonly Forms.NotifyIcon _icon;

    public Tray(App app, MainViewModel vm)
    {
        System.Drawing.Icon ico;
        try
        {
            using var s = Application.GetResourceStream(new Uri("pack://application:,,,/Assets/nearbynest.ico"))!.Stream;
            ico = new System.Drawing.Icon(s);
        }
        catch { ico = System.Drawing.SystemIcons.Application; }

        var menu = new Forms.ContextMenuStrip();
        menu.Items.Add("Open Nearby Nest", null, (_, _) => app.ShowMain());
        menu.Items.Add("Send files…", null, (_, _) => app.SendFromTray());
        var receive = new Forms.ToolStripMenuItem("Receiving") { CheckOnClick = true, Checked = vm.Receiving };
        receive.CheckedChanged += (_, _) => vm.Receiving = receive.Checked;
        vm.PropertyChanged += (_, e) => { if (e.PropertyName == nameof(MainViewModel.Receiving)) receive.Checked = vm.Receiving; };
        menu.Items.Add(receive);
        menu.Items.Add(new Forms.ToolStripSeparator());
        menu.Items.Add("Quit", null, (_, _) => app.Quit());

        _icon = new Forms.NotifyIcon { Icon = ico, Text = "Nearby Nest", ContextMenuStrip = menu, Visible = true };
        _icon.MouseClick += (_, e) => { if (e.Button == Forms.MouseButtons.Left) app.ShowMain(); };
    }

    public void Dispose()
    {
        _icon.Visible = false;
        _icon.Dispose();
    }
}
