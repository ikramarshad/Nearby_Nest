using System.IO;
using System.IO.Pipes;
using System.Security.Principal;
using System.Text.Json;

namespace NearbyNest.App.Services;

/// <summary>
/// One running copy per user. A second launch (for example from Explorer's "Send to phone", which starts one
/// process per selected file) passes its arguments to the running copy over a named pipe and exits.
/// </summary>
public sealed class SingleInstance : IDisposable
{
    private static readonly string Id = "NearbyNest-" + (WindowsIdentity.GetCurrent().User?.Value ?? Environment.UserName);
    private readonly Mutex _mutex;
    private readonly CancellationTokenSource _cts = new();
    public bool IsFirst { get; }

    public SingleInstance()
    {
        _mutex = new Mutex(true, Id, out var created);
        IsFirst = created;
    }

    /// <summary>Sends args to the running copy. Returns false if it could not be reached.</summary>
    public static bool Forward(string[] args)
    {
        try
        {
            using var c = new NamedPipeClientStream(".", Id, PipeDirection.Out);
            c.Connect(3000);
            using var w = new StreamWriter(c);
            w.WriteLine(JsonSerializer.Serialize(args));
            w.Flush();
            return true;
        }
        catch { return false; }
    }

    public void Listen(Action<string[]> onArgs)
    {
        var token = _cts.Token;
        Task.Run(async () =>
        {
            while (!token.IsCancellationRequested)
            {
                try
                {
                    await using var s = new NamedPipeServerStream(Id, PipeDirection.In, NamedPipeServerStream.MaxAllowedServerInstances,
                        PipeTransmissionMode.Byte, PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);
                    await s.WaitForConnectionAsync(token);
                    using var r = new StreamReader(s);
                    var line = await r.ReadLineAsync(token);
                    if (line != null && JsonSerializer.Deserialize<string[]>(line) is { } a) onArgs(a);
                }
                catch (OperationCanceledException) { break; }
                catch { await Task.Delay(200, CancellationToken.None); }
            }
        }, token);
    }

    public void Dispose()
    {
        _cts.Cancel();
        if (IsFirst) try { _mutex.ReleaseMutex(); } catch { }
        _mutex.Dispose();
    }
}
