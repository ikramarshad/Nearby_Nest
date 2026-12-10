using Microsoft.Toolkit.Uwp.Notifications;

namespace NearbyNest.App.Services;

/// <summary>Windows toasts. Button presses come back through Activated (on a background thread).</summary>
public static class Notifier
{
    public static event Action<string, string>? Activated; // action, id

    public static void Init()
    {
        try
        {
            ToastNotificationManagerCompat.OnActivated += e =>
            {
                var a = ToastArguments.Parse(e.Argument);
                a.TryGetValue("action", out var action);
                a.TryGetValue("id", out var id);
                Activated?.Invoke(action ?? "open", id ?? "");
            };
        }
        catch { }
    }

    public static void Show(string title, string body, string? tag = null)
    {
        try
        {
            var b = new ToastContentBuilder().AddArgument("action", "open").AddText(title).AddText(body);
            b.Show(t => { if (tag != null) t.Tag = tag; });
        }
        catch { }
    }

    public static void ShowIncoming(string id, string title, string body)
    {
        try
        {
            new ToastContentBuilder()
                .AddArgument("action", "open").AddArgument("id", id)
                .AddText(title).AddText(body)
                .AddButton(new ToastButton().SetContent("Accept").AddArgument("action", "accept").AddArgument("id", id))
                .AddButton(new ToastButton().SetContent("Decline").AddArgument("action", "decline").AddArgument("id", id))
                .SetToastScenario(ToastScenario.Reminder)
                .Show(t => t.Tag = Tag(id));
        }
        catch { }
    }

    public static void Remove(string id)
    {
        try { ToastNotificationManagerCompat.History.Remove(Tag(id)); } catch { }
    }

    /// <summary>Toast tags are limited to 64 characters.</summary>
    private static string Tag(string id) => id.Length > 60 ? id[..60] : id;
}
