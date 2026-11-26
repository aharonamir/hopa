using System.Text.Json.Nodes;
using Hopa.Windows.Integrations.Engine;

namespace Hopa.Windows.Host;

/// <summary>
/// The phone half of approval, now over the engine's gateway. The engine owns the
/// socket, so this asks it to put the question to the phone and denies on any
/// failure: a null, a timeout or a no-phone answer is a deny, never an allow.
/// </summary>
public sealed class EngineApprovalPhone : IApprovalPhone
{
    private readonly EngineHostClient client;
    private bool isLive;
    private string phoneDeviceId = "";

    public EngineApprovalPhone(EngineHostClient client)
    {
        this.client = client;
        client.BackendStatusChanged += OnStatusChanged;
    }

    public bool IsLive => isLive;

    public string PhoneDeviceId => phoneDeviceId;

    /// <summary>Refreshes the cached status on demand; also happens on every engine event.</summary>
    public async Task RefreshAsync()
    {
        try
        {
            OnStatusChanged(await client.BackendStatusAsync());
        }
        catch (Exception)
        {
            // A failed refresh leaves the last cached status; the router denies on failure.
        }
    }

    public async Task<JsonObject?> RequestApprovalAsync(
        JsonObject approval,
        string phoneDeviceId,
        TimeSpan timeout)
    {
        JsonObject reply;
        try
        {
            reply = await client.RequestAsync(
                "gateway.approval.ask",
                new JsonObject
                {
                    ["request"] = approval.DeepClone(),
                    ["timeoutMs"] = (long)timeout.TotalMilliseconds,
                },
                timeout + TimeSpan.FromSeconds(5));
        }
        catch (Exception)
        {
            return null;
        }

        if (reply["reason"]?.GetValue<string>() == "no-phone" ||
            reply["allow"] is not JsonValue)
        {
            return null;
        }

        return new JsonObject
        {
            ["body"] = new JsonObject
            {
                ["approval"] = new JsonObject
                {
                    ["allow"] = reply["allow"]!.GetValue<bool>(),
                },
            },
        };
    }

    private void OnStatusChanged(JsonObject status)
    {
        isLive = status["phoneOnline"]?.GetValue<bool>() == true;
        phoneDeviceId = status["phoneDeviceId"]?.GetValue<string>() ?? "";
    }
}
