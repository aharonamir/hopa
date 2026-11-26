using System.IO;
using System.Text;
using System.Threading.Channels;

namespace Hopa.Windows.Tests;

/// <summary>A bounded in-memory line source for the transport's read loop.</summary>
internal sealed class QueueReader : TextReader
{
    private readonly Channel<string> lines = Channel.CreateUnbounded<string>();

    public void Push(string line) => lines.Writer.TryWrite(line);

    public override async Task<string?> ReadLineAsync() =>
        await lines.Reader.ReadAsync();
}

/// <summary>Captures the lines a transport writes, and lets a test answer them.</summary>
internal sealed class LineWriter : TextWriter
{
    public Action<string>? OnLine { get; set; }

    public override Encoding Encoding => Encoding.UTF8;

    public override void WriteLine(string? value) => OnLine?.Invoke(value ?? "");

    public override void Flush()
    {
    }
}
