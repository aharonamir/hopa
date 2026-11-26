using Hopa.Windows.Storage;

namespace Hopa.Windows.Host;

/// <summary>
/// The retired window gateway's credential. The engine now owns the gateway
/// socket, so the credential the old window client stored is deleted once, at
/// startup. `hopa.gateway` is allowed to appear only here.
/// </summary>
public static class LegacyGatewayCredential
{
    private const string Name = "hopa.gateway";

    /// <summary>Deletes the credential once, logging a single line only when something was removed.</summary>
    public static void DeleteOnce(Action<string> log)
    {
        if (CredentialStore.Delete(Name))
        {
            log("removed the retired window-gateway credential; the engine owns the gateway now");
        }
    }
}
