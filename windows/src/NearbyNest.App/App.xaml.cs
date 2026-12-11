using System.IO;
using System.Windows;
using System.Windows.Threading;
using NearbyNest.App.Services;
using NearbyNest.App.ViewModels;
using NearbyNest.App.Views;

namespace NearbyNest.App;

/// <summary>
/// Command line:
///   --minimized              start in the tray (used by "Start with Windows")
///   --send &lt;path&gt;...      send these files/folders (used by Explorer's "Send to phone")
///   --add-firewall-rule exe  internal: runs elevated to add the firewall rule
/// </summary>
public partial class App : Application
{
    private SingleInstance? _single;
    private MainViewModel? _vm;
    private Tray? _tray;
    private readonly List<string> _batch = [];
    private DispatcherTimer? _batchTimer;
    public bool Quitting { get; private set; }

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        var args = e.Args;
        if (args.Length > 0 && args[0] == "--add-firewall-rule")
        {
            Shutdown(Firewall.AddRuleElevated(args.Length > 1 ? args[1] : AppPaths.Exe));
            return;
        }

        if (args.Length > 1 && args[0] == "--screenshot")
        {
            // README image: the main window with sample data, rendered at 2x. Touches no settings or network.
            try
            {
                var vm = new MainViewModel(new Settings());
                vm.LoadSample();
                var w = new MainWindow(vm) { Width = 1000, Height = 640, Left = 0, Top = 0, WindowStartupLocation = WindowStartupLocation.Manual };
                w.Show();
                w.Dispatcher.Invoke(() => { }, DispatcherPriority.ApplicationIdle);
                var root = (FrameworkElement)w.Content;
                var bmp = new System.Windows.Media.Imaging.RenderTargetBitmap(
                    (int)(root.ActualWidth * 2 + 96), (int)(root.ActualHeight * 2 + 72), 192, 192, System.Windows.Media.PixelFormats.Pbgra32);
                var dv = new System.Windows.Media.DrawingVisual();
                using (var dc = dv.RenderOpen())
                {
                    dc.DrawRectangle(w.Background, null, new Rect(0, 0, root.ActualWidth + 48, root.ActualHeight + 36));
                    dc.DrawRectangle(new System.Windows.Media.VisualBrush(root), null, new Rect(24, 18, root.ActualWidth, root.ActualHeight));
                }
                bmp.Render(dv);
                var enc = new System.Windows.Media.Imaging.PngBitmapEncoder();
                enc.Frames.Add(System.Windows.Media.Imaging.BitmapFrame.Create(bmp));
                using (var f = File.Create(args[1])) enc.Save(f);
                w.Hide();
                Shutdown(0);
            }
            catch (Exception ex)
            {
                Log(ex);
                Console.Error.WriteLine(ex);
                Shutdown(1);
            }
            return;
        }

        if (args.Length > 0 && args[0] == "--smoke-test")
        {
            // CI check: load every window's XAML and resources, then exit 0 (any exception exits non-zero).
            try
            {
                var vm = new MainViewModel(new Settings());
                var w = new MainWindow(vm);
                w.Show();
                RequireDark(w);
                Window[] dialogs =
                [
                    new PinDisplayWindow("Phone", "123456"),
                    new IncomingWindow("Phone", "a.jpg · 1 KB", "1 file · 1 KB", ["a.jpg"], "C:\\Downloads", _ => { }, _ => { }),
                    new TextWindow("Phone", "https://example.com"),
                ];
                foreach (var d in dialogs) { d.Show(); RequireDark(d); d.Close(); }
                w.Hide();
                Shutdown(0);
            }
            catch (Exception ex)
            {
                Log(ex);
                Console.Error.WriteLine(ex);
                Shutdown(1);
            }
            return;
        }

        _single = new SingleInstance();
        if (!_single.IsFirst)
        {
            SingleInstance.Forward(args);
            Shutdown();
            return;
        }

        DispatcherUnhandledException += (_, ex) =>
        {
            Log(ex.Exception);
            _vm?.Say("Something went wrong: " + ex.Exception.Message, true);
            ex.Handled = true;
        };
        AppDomain.CurrentDomain.UnhandledException += (_, ex) => Log(ex.ExceptionObject as Exception);
        TaskScheduler.UnobservedTaskException += (_, ex) => { Log(ex.Exception); ex.SetObserved(); };

        Notifier.Init();
        var settings = Settings.Load();
        _vm = new MainViewModel(settings);
        try { _vm.Start(); }
        catch (Exception ex)
        {
            Log(ex);
            MessageBox.Show("Nearby Nest couldn't start: " + ex.Message, "Nearby Nest", MessageBoxButton.OK, MessageBoxImage.Error);
            Shutdown(1);
            return;
        }

        MainWindow = new MainWindow(_vm);
        _tray = new Tray(this, _vm);
        _single.Listen(a => Dispatcher.InvokeAsync(() => HandleArgs(a, startup: false)));

        if (!settings.FirstRunDone)
        {
            ShowMain();
            new FirstRunWindow(_vm) { Owner = MainWindow }.ShowDialog();
        }
        else
        {
            // Keep registry entries pointing at this exe (it may have moved after an update).
            try { Autostart.Set(settings.StartWithWindows); ExplorerMenu.Set(settings.ExplorerMenu); } catch { }
            _vm.CheckFirewall();
        }
        HandleArgs(args, startup: true);
    }

    private void HandleArgs(string[] args, bool startup)
    {
        var paths = new List<string>();
        bool minimized = false;
        for (int i = 0; i < args.Length; i++)
        {
            if (args[i] == "--minimized") minimized = true;
            else if (args[i] == "--send") { while (i + 1 < args.Length && !args[i + 1].StartsWith("--")) paths.Add(args[++i]); }
        }
        if (paths.Count > 0) { QueueSend(paths); return; }
        if (!(startup && minimized)) ShowMain();
    }

    /// <summary>Explorer starts one process per selected item; gather them for half a second into one transfer.</summary>
    private void QueueSend(IEnumerable<string> paths)
    {
        _batch.AddRange(paths.Where(p => File.Exists(p) || Directory.Exists(p)));
        _batchTimer ??= new DispatcherTimer(TimeSpan.FromMilliseconds(600), DispatcherPriority.Normal, (_, _) => FlushSend(), Dispatcher);
        _batchTimer.Stop();
        _batchTimer.Start();
    }

    private void FlushSend()
    {
        _batchTimer?.Stop();
        var paths = _batch.Distinct(StringComparer.OrdinalIgnoreCase).ToList();
        _batch.Clear();
        if (paths.Count == 0 || _vm == null) return;
        var targets = _vm.SendTargets;
        if (targets.Count == 0)
        {
            ShowMain();
            _vm.Say("No paired device is nearby. Open Nearby Nest on your phone (same Wi-Fi), pair it, then try again.", true);
            return;
        }
        var what = paths.Count == 1 ? Path.GetFileName(paths[0].TrimEnd('\\')) : $"{paths.Count} items";
        var d = DevicePickerWindow.Pick(MainWindow, targets, $"Send {what} to", "Choose a device.");
        if (d != null) _vm.SendPaths(d, paths);
    }

    public void SendFromTray()
    {
        if (_vm == null) return;
        var targets = _vm.SendTargets;
        if (targets.Count == 0) { ShowMain(); _vm.Say("No paired device is nearby.", true); return; }
        var d = targets.Count == 1 ? targets[0] : DevicePickerWindow.Pick(null, targets, "Send files to");
        if (d == null) return;
        var picker = new Microsoft.Win32.OpenFileDialog { Multiselect = true, Title = $"Send to {d.Name}" };
        if (picker.ShowDialog() == true) _vm.SendPaths(d, picker.FileNames);
    }

    public void ShowMain()
    {
        var w = MainWindow;
        if (w == null) return;
        if (!w.IsVisible) w.Show();
        if (w.WindowState == WindowState.Minimized) w.WindowState = WindowState.Normal;
        w.Activate();
        w.Topmost = true;
        w.Topmost = false;
        w.Focus();
    }

    public void Quit()
    {
        if (_vm != null && _vm.Transfers.Any(t => t.IsActive) && MainWindow is { } w)
        {
            ShowMain();
            if (!Confirm.Ask(w, "Quit Nearby Nest?", "Transfers in progress will stop and will need to be sent again.", "Quit")) return;
        }
        Quitting = true;
        _tray?.Dispose();
        _vm?.Dispose();
        _single?.Dispose();
        Shutdown();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _tray?.Dispose();
        base.OnExit(e);
    }

    /// <summary>Smoke-test check: a window must paint the dark theme background, not the system white.</summary>
    private static void RequireDark(Window w)
    {
        var bg = (w.Background as System.Windows.Media.SolidColorBrush)?.Color;
        if (bg is not { } c || c.R + c.G + c.B > 150)
            throw new InvalidOperationException($"{w.GetType().Name} background is {bg?.ToString() ?? "unset"}, expected the dark theme");
    }

    private static void Log(Exception? e)
    {
        if (e == null) return;
        try
        {
            Directory.CreateDirectory(AppPaths.Local);
            File.AppendAllText(Path.Combine(AppPaths.Local, "error.log"), $"{DateTime.Now:O} {e}\n\n");
        }
        catch { }
    }
}
