using System.Text.Json.Nodes;
using Hopa.Windows.Ui.Dialogs;
using Xunit;

namespace Hopa.Windows.Tests;

/// <summary>The phone-link panel's five states and their transitions.</summary>
public sealed class PhoneLinkPanelStateTests
{
    [Fact]
    public void StartsIdle()
    {
        Assert.Equal(PhoneLinkPhase.Idle, new PhoneLinkPanelState().Phase);
    }

    [Fact]
    public void IdleToPairingToConnected()
    {
        var state = new PhoneLinkPanelState();

        state.BeginPairing();
        Assert.Equal(PhoneLinkPhase.Pairing, state.Phase);

        state.ShowQr(new JsonObject
        {
            ["fingerprint"] = "a1b2",
            ["png"] = "AAAA",
            ["expiresAt"] = "2026-11-26T12:00:00Z",
        });
        Assert.Equal(PhoneLinkPhase.Pairing, state.Phase);
        Assert.Equal("a1b2", state.Fingerprint);

        state.Finish(new JsonObject { ["ok"] = true, ["deviceId"] = "d1", ["householdId"] = "h1" });
        Assert.Equal(PhoneLinkPhase.Connected, state.Phase);
        Assert.Equal("d1", state.DeviceId);
        Assert.Equal("h1", state.HouseholdId);
    }

    [Fact]
    public void PairingToFailedThenRetry()
    {
        var state = new PhoneLinkPanelState();
        state.BeginPairing();

        state.Finish(new JsonObject { ["ok"] = false, ["error"] = "IllegalStateException" });
        Assert.Equal(PhoneLinkPhase.Failed, state.Phase);
        Assert.Equal("IllegalStateException", state.FailureReason);

        state.BeginPairing();
        Assert.Equal(PhoneLinkPhase.Pairing, state.Phase);
    }

    [Fact]
    public void PairingToExpiredThenRetry()
    {
        var state = new PhoneLinkPanelState();
        state.BeginPairing();

        state.Expire();
        Assert.Equal(PhoneLinkPhase.Expired, state.Phase);

        state.BeginPairing();
        Assert.Equal(PhoneLinkPhase.Pairing, state.Phase);
    }

    [Fact]
    public void APairedAndOnlineStatusOpensConnected()
    {
        var state = new PhoneLinkPanelState();

        state.ShowStatus(new JsonObject
        {
            ["paired"] = true,
            ["online"] = true,
            ["deviceId"] = "d1",
            ["householdId"] = "h1",
        });

        Assert.Equal(PhoneLinkPhase.Connected, state.Phase);
        Assert.Equal("d1", state.DeviceId);
    }

    [Fact]
    public void AnUnpairedStatusOpensIdle()
    {
        var state = new PhoneLinkPanelState();

        state.ShowStatus(new JsonObject { ["paired"] = false, ["online"] = false });

        Assert.Equal(PhoneLinkPhase.Idle, state.Phase);
    }

    [Fact]
    public void AConnectedStatusDoesNotHideTheLastFailure()
    {
        var state = new PhoneLinkPanelState();
        state.Fail("IllegalStateException");

        state.ShowStatus(new JsonObject { ["paired"] = false, ["online"] = false });

        Assert.Equal(PhoneLinkPhase.Failed, state.Phase);
    }

    [Fact]
    public void CancelReturnsToIdleAndClearsTheQr()
    {
        var state = new PhoneLinkPanelState();
        state.BeginPairing();
        state.ShowQr(new JsonObject
        {
            ["fingerprint"] = "a1b2",
            ["png"] = "AAAA",
            ["expiresAt"] = "2026-11-26T12:00:00Z",
        });
        state.Cancel();

        Assert.Equal(PhoneLinkPhase.Idle, state.Phase);
        Assert.Equal("", state.QrPngBase64);
        Assert.Equal("", state.Fingerprint);
        Assert.Equal("", state.ExpiresAt);
    }
}
