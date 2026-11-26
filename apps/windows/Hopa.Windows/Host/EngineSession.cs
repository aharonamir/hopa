using System.Text.Json.Nodes;
using Hopa.Windows.Integrations.Engine;

namespace Hopa.Windows.Host;

/// <summary>
/// The engine host client of one host session. It owns construction, events and
/// shutdown; the window owns the UI reactions. The gateway socket now lives in
/// the engine, so there is no second socket here.
/// </summary>
public sealed class EngineSession : IAsyncDisposable
{
    public EngineSession()
    {
        Client = new EngineHostClient();
        Client.LogReceived += line => Log?.Invoke(line);
        Client.DeviceRequested += message => DeviceRequested?.Invoke(message);
        Client.BrowserRequested += message => BrowserRequested?.Invoke(message);
        Client.ApprovalRequested += message => ApprovalRequested?.Invoke(message);
        Client.SessionUpdated += message => SessionUpdated?.Invoke(message);
        Client.StepReceived += message => StepReceived?.Invoke(message);
    }

    public EngineHostClient Client { get; }

    public event Action<string>? Log;

    public event Action<JsonObject>? DeviceRequested;

    public event Action<JsonObject>? BrowserRequested;

    public event Action<JsonObject>? ApprovalRequested;

    public event Action<JsonObject>? SessionUpdated;

    public event Action<JsonObject>? StepReceived;

    public async ValueTask DisposeAsync()
    {
        await Client.DisposeAsync();
    }
}
