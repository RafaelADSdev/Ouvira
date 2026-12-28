using System.Windows;
using Ouvira.Windows.Core;

namespace Ouvira.Windows;

public partial class MainWindow
{
    private bool HasManagedCopy(LocalTrack track) =>
        _offline.HasValidCopy(_activeReplayScope.ScopeKey, track.RecordingId);

    private string? ResolveQueuePath(QueueOccurrence occurrence, LocalTrack track)
    {
        if (occurrence.ManagedCopyScopeKey is not { } scopeKey) return ResolvePlayablePath(track);
        return IsSelectionScopeActive(scopeKey)
            ? _offline.TryResolvePlayableCopyPath(scopeKey, track.RecordingId)
            : null;
    }

    private void RefreshSelectionsUi()
    {
        if (_activeSection == "dj") RefreshDjContext();
        if (_activeSection == "smart" && _smartPreview is not null) EvaluateSmartPreview();
    }

    private bool IsSelectionScopeActive(string scopeKey) =>
        scopeKey == _activeReplayScope.ScopeKey && scopeKey == ComputeCurrentReplayScope().ScopeKey;

    private bool ConfirmSelectionPlayback(string name, int count) => MessageBox.Show(
        this,
        $"Tocar {count} faixa(s) de \"{name}\"? A fila atual será guardada em Sessões e retomada.",
        "Confirmar reprodução",
        MessageBoxButton.YesNo,
        MessageBoxImage.Question,
        MessageBoxResult.No) == MessageBoxResult.Yes;

    private string StartSelectionPlayback(IReadOnlyList<LocalTrack> tracks, string name, int skipped, bool offlineOnly)
    {
        if (_audio.LoadedPath is not null) _queue.PositionMs = _audio.PositionMs;
        _queue.SetQueue(tracks, 0, saveCurrentLabel: "Antes de tocar seleção local",
            managedCopyScopeKey: offlineOnly ? _activeReplayScope.ScopeKey : null);
        LoadCurrent(autoPlay: true);
        if (_audio.LoadedPath is null)
        {
            PersistState(force: true);
            RefreshAllUi();
            SyncConnectState();
            return "O primeiro arquivo deixou de estar disponível. Se havia uma fila anterior, ela está em Sessões e retomada.";
        }

        var message = $"Tocando {tracks.Count} faixa(s) de \"{name}\".";
        return skipped > 0 ? $"{message} {skipped} faixa(s) foram retiradas na revalidação." : message;
    }
}
