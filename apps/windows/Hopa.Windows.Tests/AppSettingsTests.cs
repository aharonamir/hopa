using Hopa.Windows.Storage;
using Xunit;

namespace Hopa.Windows.Tests;

/// <summary>The backend address resolution: the environment wins, the local default fills the gap.</summary>
public sealed class AppSettingsTests
{
    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("   ")]
    public void TheBackendUrlDefaultsWhenTheEnvIsUnsetOrBlank(string? envValue)
    {
        Assert.Equal(AppSettings.DefaultBackendUrl, AppSettings.ResolveBackendUrl(envValue));
    }

    [Fact]
    public void TheEnvValueBeatsTheDefault()
    {
        Assert.Equal("https://example.test", AppSettings.ResolveBackendUrl("https://example.test"));
        Assert.Equal("ws://127.0.0.1:9999", AppSettings.ResolveBackendUrl("  ws://127.0.0.1:9999  "));
    }
}
