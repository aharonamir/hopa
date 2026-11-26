using System.Text.Json.Nodes;
using Hopa.Windows.Integrations.Engine;
using Xunit;

namespace Hopa.Windows.Tests;

/// <summary>The backend frames arrive as events, and the four client methods serialise the right type and fields.</summary>
public sealed class EngineHostClientBackendTests
{
    [Fact]
    public async Task BackendQrIsDeliveredAsAnEvent()
    {
        var reader = new QueueReader();
        var client = new EngineHostClient(new EngineTransport(new LineWriter(), reader));
        var received = new TaskCompletionSource<JsonObject>(TaskCreationOptions.RunContinuationsAsynchronously);
        client.BackendQrReceived += message => received.TrySetResult(message);

        reader.Push(
            "{\"type\":\"backend.qr\",\"link\":\"hopa://pair\",\"png\":\"AAAA\",\"fingerprint\":\"a1b2\",\"expiresAt\":\"2026-11-26T12:00:00Z\"}");

        var qr = await received.Task.WaitAsync(TimeSpan.FromSeconds(1));
        Assert.Equal("a1b2", qr["fingerprint"]!.GetValue<string>());
        Assert.Equal("AAAA", qr["png"]!.GetValue<string>());
    }

    [Fact]
    public async Task BackendPairResultIsDeliveredAsAnEvent()
    {
        var reader = new QueueReader();
        var client = new EngineHostClient(new EngineTransport(new LineWriter(), reader));
        var received = new TaskCompletionSource<JsonObject>(TaskCreationOptions.RunContinuationsAsynchronously);
        client.BackendPairFinished += message => received.TrySetResult(message);

        reader.Push("{\"type\":\"backend.pair.result\",\"ok\":true,\"deviceId\":\"d\",\"householdId\":\"h\"}");

        var result = await received.Task.WaitAsync(TimeSpan.FromSeconds(1));
        Assert.True(result["ok"]!.GetValue<bool>());
        Assert.Equal("d", result["deviceId"]!.GetValue<string>());
    }

    [Fact]
    public async Task BackendStatusEventIsDeliveredAsAnEvent()
    {
        var reader = new QueueReader();
        var client = new EngineHostClient(new EngineTransport(new LineWriter(), reader));
        var received = new TaskCompletionSource<JsonObject>(TaskCreationOptions.RunContinuationsAsynchronously);
        client.BackendStatusChanged += message => received.TrySetResult(message);

        reader.Push("{\"type\":\"backend.status\",\"paired\":true,\"online\":true,\"phoneOnline\":true,\"phoneDeviceId\":\"p1\"}");

        var status = await received.Task.WaitAsync(TimeSpan.FromSeconds(1));
        Assert.True(status["paired"]!.GetValue<bool>());
        Assert.Equal("p1", status["phoneDeviceId"]!.GetValue<string>());
    }

    [Fact]
    public async Task BackendStatusReplyStillCompletesTheRequest()
    {
        var reader = new QueueReader();
        var writer = new LineWriter();
        var client = new EngineHostClient(new EngineTransport(writer, reader));
        writer.OnLine = line =>
        {
            var id = JsonNode.Parse(line)!["id"]!.GetValue<string>();
            reader.Push(
                $"{{\"type\":\"backend.status\",\"id\":\"{id}\",\"paired\":true,\"online\":true,\"deviceId\":\"d\",\"householdId\":\"h\"}}");
        };

        var status = await client.BackendStatusAsync();

        Assert.True(status["paired"]!.GetValue<bool>());
        Assert.Equal("d", status["deviceId"]!.GetValue<string>());
    }

    [Fact]
    public async Task PairBackendAsyncSerializesTheUrlAndName()
    {
        var reader = new QueueReader();
        var writer = new LineWriter();
        var client = new EngineHostClient(new EngineTransport(writer, reader));
        string? sent = null;
        writer.OnLine = line =>
        {
            sent = line;
            var id = JsonNode.Parse(line)!["id"]!.GetValue<string>();
            reader.Push($"{{\"type\":\"backend.pair\",\"id\":\"{id}\",\"accepted\":true}}");
        };

        var reply = await client.PairBackendAsync("http://127.0.0.1:8080", "Studio PC");

        var message = JsonNode.Parse(sent!)!.AsObject();
        Assert.Equal("backend.pair", message["type"]!.GetValue<string>());
        Assert.Equal("http://127.0.0.1:8080", message["url"]!.GetValue<string>());
        Assert.Equal("Studio PC", message["name"]!.GetValue<string>());
        Assert.True(reply["accepted"]!.GetValue<bool>());
    }

    [Fact]
    public async Task CancelPairingAsyncSerializesTheType()
    {
        var reader = new QueueReader();
        var writer = new LineWriter();
        var client = new EngineHostClient(new EngineTransport(writer, reader));
        string? sent = null;
        writer.OnLine = line =>
        {
            sent = line;
            var id = JsonNode.Parse(line)!["id"]!.GetValue<string>();
            reader.Push($"{{\"type\":\"backend.pair.cancel\",\"id\":\"{id}\",\"cancelled\":true}}");
        };

        var reply = await client.CancelPairingAsync();

        Assert.Equal("backend.pair.cancel", JsonNode.Parse(sent!)!["type"]!.GetValue<string>());
        Assert.True(reply["cancelled"]!.GetValue<bool>());
    }

    [Fact]
    public async Task BackendStatusAsyncSerializesTheType()
    {
        var reader = new QueueReader();
        var writer = new LineWriter();
        var client = new EngineHostClient(new EngineTransport(writer, reader));
        string? sent = null;
        writer.OnLine = line =>
        {
            sent = line;
            var id = JsonNode.Parse(line)!["id"]!.GetValue<string>();
            reader.Push($"{{\"type\":\"backend.status\",\"id\":\"{id}\",\"paired\":false,\"online\":false}}");
        };

        await client.BackendStatusAsync();

        Assert.Equal("backend.status", JsonNode.Parse(sent!)!["type"]!.GetValue<string>());
    }
}
