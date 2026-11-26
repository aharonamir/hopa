using System.Text.Json.Nodes;
using Hopa.Windows.Host;
using Hopa.Windows.Integrations.Engine;
using Xunit;

namespace Hopa.Windows.Tests;

/// <summary>The approval bridge over the engine: an allow passes through, and every failure is a deny.</summary>
public sealed class EngineApprovalPhoneTests
{
    [Fact]
    public async Task AllowTruePassesThrough()
    {
        var (phone, writer, reader) = Setup();

        var result = await AskAsync(phone, writer, reader, reply => reply["allow"] = true);

        Assert.True(result!["body"]!["approval"]!["allow"]!.GetValue<bool>());
    }

    [Fact]
    public async Task AllowFalsePassesThrough()
    {
        var (phone, writer, reader) = Setup();

        var result = await AskAsync(phone, writer, reader, reply => reply["allow"] = false);

        Assert.False(result!["body"]!["approval"]!["allow"]!.GetValue<bool>());
    }

    [Fact]
    public async Task NoPhoneYieldsDeny()
    {
        var (phone, writer, reader) = Setup();

        var result = await AskAsync(phone, writer, reader, reply =>
        {
            reply["allow"] = false;
            reply["reason"] = "no-phone";
        });

        Assert.Null(result);
    }

    [Fact]
    public async Task AMissingAllowYieldsDeny()
    {
        var (phone, writer, reader) = Setup();

        var result = await AskAsync(phone, writer, reader, _ => { });

        Assert.Null(result);
    }

    [Fact]
    public async Task ATimeoutYieldsDeny()
    {
        var reader = new QueueReader();
        var client = new EngineHostClient(new EngineTransport(new LineWriter(), reader));
        var phone = new EngineApprovalPhone(client);

        // No reply: a timeout shorter than the 5 s buffer makes RequestAsync give up immediately.
        var result = await phone.RequestApprovalAsync(
            new JsonObject { ["title"] = "Pay the bill?" },
            "p1",
            TimeSpan.FromSeconds(-5));

        Assert.Null(result);
    }

    [Fact]
    public async Task AStatusEventPopulatesTheLiveState()
    {
        var reader = new QueueReader();
        var client = new EngineHostClient(new EngineTransport(new LineWriter(), reader));
        var phone = new EngineApprovalPhone(client);
        var received = new TaskCompletionSource<JsonObject>(TaskCreationOptions.RunContinuationsAsynchronously);
        client.BackendStatusChanged += message => received.TrySetResult(message);

        Assert.False(phone.IsLive);

        reader.Push("{\"type\":\"backend.status\",\"phoneOnline\":true,\"phoneDeviceId\":\"p1\"}");

        await received.Task.WaitAsync(TimeSpan.FromSeconds(1));
        Assert.True(phone.IsLive);
        Assert.Equal("p1", phone.PhoneDeviceId);
    }

    private static (EngineApprovalPhone Phone, LineWriter Writer, QueueReader Reader) Setup()
    {
        var reader = new QueueReader();
        var writer = new LineWriter();
        var client = new EngineHostClient(new EngineTransport(writer, reader));
        return (new EngineApprovalPhone(client), writer, reader);
    }

    private static async Task<JsonObject?> AskAsync(
        EngineApprovalPhone phone,
        LineWriter writer,
        QueueReader reader,
        Action<JsonObject> fillReply)
    {
        string? sent = null;
        writer.OnLine = line =>
        {
            sent = line;
            var id = JsonNode.Parse(line)!["id"]!.GetValue<string>();
            var reply = new JsonObject { ["type"] = "gateway.approval.ask", ["id"] = id };
            fillReply(reply);
            reader.Push(reply.ToJsonString());
        };

        var result = await phone.RequestApprovalAsync(
            new JsonObject { ["title"] = "Pay the bill?" },
            "p1",
            TimeSpan.FromSeconds(10));

        var request = JsonNode.Parse(sent!)!.AsObject();
        Assert.Equal("gateway.approval.ask", request["type"]!.GetValue<string>());
        Assert.Equal("Pay the bill?", request["request"]!["title"]!.GetValue<string>());
        Assert.Equal(10_000L, request["timeoutMs"]!.GetValue<long>());

        return result;
    }
}
