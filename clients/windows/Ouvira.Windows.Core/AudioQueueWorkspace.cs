using System.Text.Json.Serialization;

namespace Ouvira.Windows.Core;

public sealed record QueueContents(
    IReadOnlyList<QueueOccurrence> Items,
    int CurrentIndex,
    long PositionMs,
    bool Shuffle,
    IReadOnlyList<string> ShuffleOrder,
    string Repeat)
{
    public static QueueContents Empty { get; } = new([], -1, 0, false, [], "off");

    public static QueueContents FromCheckpoint(PlayerCheckpoint state) => new(
        state.Queue, state.CurrentIndex, state.PositionMs, state.Shuffle, state.ShuffleOrder, state.Repeat);

    public int CountUnavailable(string scopeKey, Func<QueueOccurrence, bool> isPlayable) =>
        Items.Count(item => (item.ManagedCopyScopeKey is { } owner && owner != scopeKey) || !isPlayable(item));
}

public sealed record NamedQueue(Guid Id, string Name, QueueContents Contents);

public sealed record QueueWorkspace(string ScopeKey)
{
    public Guid? ActiveId { get; init; }
    public QueueContents Draft { get; init; } = QueueContents.Empty;
    public IReadOnlyList<NamedQueue> Queues { get; init; } = [];
    [JsonIgnore]
    public QueueContents Current => Queues.FirstOrDefault(queue => queue.Id == ActiveId)?.Contents ?? Draft;

    public QueueWorkspace Capture(QueueContents contents) => ActiveId is null
        ? this with { Draft = contents }
        : this with
        {
            Queues = Queues.Select(queue => queue.Id == ActiveId ? queue with { Contents = contents } : queue).ToArray(),
        };

    public bool CanUseName(string name, Guid? except = null) =>
        name.Trim().Length is > 0 and <= 80 &&
        !Queues.Any(queue => queue.Id != except && string.Equals(queue.Name, name.Trim(), StringComparison.OrdinalIgnoreCase));

    public QueueWorkspace Create(string name, QueueContents contents)
    {
        if (!CanUseName(name)) return this;
        var item = new NamedQueue(Guid.NewGuid(), name.Trim(), contents);
        return this with { ActiveId = item.Id, Queues = [.. Queues, item] };
    }

    public QueueWorkspace Rename(Guid id, string name) => !CanUseName(name, id)
        ? this
        : this with
        {
            Queues = Queues.Select(queue => queue.Id == id ? queue with { Name = name.Trim() } : queue).ToArray(),
        };

    public QueueWorkspace Remove(Guid id, QueueContents liveContents) => this with
    {
        Queues = Queues.Where(queue => queue.Id != id).ToArray(),
        ActiveId = ActiveId == id ? null : ActiveId,
        Draft = ActiveId == id ? liveContents : Draft,
    };

    public QueueWorkspace? TrySwitch(Guid? id, string scopeKey, QueueContents liveContents,
        Func<QueueOccurrence, bool> isPlayable, out int unavailable)
    {
        unavailable = 0;
        if (scopeKey != ScopeKey) return null;
        var selected = Queues.FirstOrDefault(queue => queue.Id == id);
        if (id is not null && selected is null) return null;
        var target = ActiveId == id ? liveContents : selected?.Contents ?? Draft;
        unavailable = target.CountUnavailable(scopeKey, isPlayable);
        return unavailable == 0 ? Capture(liveContents) with { ActiveId = id } : null;
    }
}
