using System.Text.Json.Nodes;

namespace Hopa.Windows.Ui.Dialogs;

/// <summary>The five states of the phone-link panel.</summary>
public enum PhoneLinkPhase
{
    Idle,
    Pairing,
    Connected,
    Failed,
    Expired,
}

/// <summary>
/// The phone-link panel's state machine, driven by engine events. Pure — no WPF —
/// so the transitions are testable headless.
/// </summary>
public sealed class PhoneLinkPanelState
{
    public PhoneLinkPhase Phase { get; private set; } = PhoneLinkPhase.Idle;

    public string Fingerprint { get; private set; } = "";

    public string DeviceId { get; private set; } = "";

    public string HouseholdId { get; private set; } = "";

    public string FailureReason { get; private set; } = "";

    public string QrPngBase64 { get; private set; } = "";

    public string ExpiresAt { get; private set; } = "";

    /// <summary>Opening the panel: Connected when paired and online, else Idle (or the last failure).</summary>
    public void ShowStatus(JsonObject status)
    {
        var paired = status["paired"]?.GetValue<bool>() == true;
        var online = status["online"]?.GetValue<bool>() == true;
        if (paired && online)
        {
            Phase = PhoneLinkPhase.Connected;
            DeviceId = status["deviceId"]?.GetValue<string>() ?? "";
            HouseholdId = status["householdId"]?.GetValue<string>() ?? "";
            FailureReason = "";
        }
        else if (Phase is not (PhoneLinkPhase.Failed or PhoneLinkPhase.Expired))
        {
            Phase = PhoneLinkPhase.Idle;
        }
    }

    public void BeginPairing()
    {
        Phase = PhoneLinkPhase.Pairing;
        Fingerprint = "";
        QrPngBase64 = "";
        ExpiresAt = "";
    }

    public void ShowQr(JsonObject qr)
    {
        Phase = PhoneLinkPhase.Pairing;
        Fingerprint = qr["fingerprint"]?.GetValue<string>() ?? "";
        QrPngBase64 = qr["png"]?.GetValue<string>() ?? "";
        ExpiresAt = qr["expiresAt"]?.GetValue<string>() ?? "";
    }

    public void Finish(JsonObject result)
    {
        if (result["ok"]?.GetValue<bool>() == true)
        {
            Phase = PhoneLinkPhase.Connected;
            DeviceId = result["deviceId"]?.GetValue<string>() ?? "";
            HouseholdId = result["householdId"]?.GetValue<string>() ?? "";
            FailureReason = "";
        }
        else
        {
            Fail(result["error"]?.GetValue<string>() ?? "");
        }
    }

    public void Fail(string reason)
    {
        Phase = PhoneLinkPhase.Failed;
        FailureReason = reason;
    }

    public void Expire()
    {
        Phase = PhoneLinkPhase.Expired;
    }

    public void Cancel()
    {
        Phase = PhoneLinkPhase.Idle;
        Fingerprint = "";
        QrPngBase64 = "";
        ExpiresAt = "";
    }
}
