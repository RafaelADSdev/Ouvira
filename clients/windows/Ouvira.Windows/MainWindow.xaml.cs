using System.ComponentModel;
using System.IO;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Threading;
using Microsoft.Win32;
using Ouvira.Windows.Core;
using Ouvira.Windows.Services;

namespace Ouvira.Windows;

public partial class MainWindow : Window
{
    private sealed class TrackListRow
    {
        public required string RecordingId { get; init; }
        public string? OccurrenceId { get; init; }
        public required string DisplayTitle { get; init; }
        public required string Subtitle { get; init; }
        public required string DurationLabel { get; init; }
    }

    private readonly AudioHost _audio = new();
    private readonly PlayerQueueEngine _queue = new();
    private readonly ConnectEngine _connect = new("Ouvira Windows");
    private readonly LocalConnectServer _connectServer;
    private readonly HttpClient _http = new();
    private readonly HttpClient _syncHttp = SupabaseSyncClient.CreateHttpClient();
    private readonly SupabaseSyncConfig _syncConfig;
    private readonly SyncStateCoordinator _sync;
    private readonly DispatcherTimer _tickTimer = new() { Interval = TimeSpan.FromMilliseconds(500) };

    private QueueRestorePreview? _lastRestorePreview;
    private Guid? _lastPreviewDocId;
    private SharedSelectionPreview? _lastSharePreview;
    private Guid? _lastPreviewShareId;
    private string? _lastPreviewShareBodyJson;
    private readonly SyncedFolderDetector _folderDetector = new();
    private List<SyncedFolderCandidate> _sourceCandidates = [];
    private bool _syncBusy;

    private readonly ReplayEngine _replay = new();
    private readonly ListeningTracker _replayTracker;
    private ReplayPeriod _replayPeriod = ReplayPeriod.Last7Days;
    private ReplayScope _activeReplayScope = ReplayScope.Guest;
    private ReplaySuggestion? _lastReplaySuggestion;
    private bool _replayDirty;
    private long _lastReplaySave;
    private bool _updatingReplayCheck;

    // Integrações e busca (0.2.6)
    private readonly ImportLibraryEngine _imports = new();
    private ImportMatcher _importMatcher = new([]);
    private ImportCsv? _pendingCsv;
    private List<ImportedPlaylist>? _pendingImportLists;
    private bool _pendingIsBackupRestore;
    private string? _selectedImportPlaylistId;
    private int _selectedImportEntryPosition = -1;
    private List<int> _displayedImportEntryPositions = [];
    private List<LocalTrack> _importSearchResults = [];
    private bool _updatingImportsUi;

    // Downloads e Modo Viagem 2.0 (0.3.0)
    private readonly OfflineDownloadsEngine _offline;
    private CancellationTokenSource? _offlineWorkerCts;
    private bool _updatingDownloadsUi;
    private List<OfflineQueueItem> _displayedDlQueue = [];
    private List<OfflinePlaylistStatus> _displayedDlPlaylists = [];
    private List<OfflineCopyView> _displayedDlCopies = [];
    private string _lastOfflineProgressMsg = "Nenhuma cópia em andamento.";
    private double _lastOfflineProgressPct;

    private readonly List<LocalTrack> _library = [];
    private readonly Dictionary<string, LocalTrack> _byRecId = new(StringComparer.Ordinal);
    private readonly HashSet<string> _knownPaths = new(StringComparer.OrdinalIgnoreCase);
    private readonly ScopeTransitionState _scopeTransition = new(ReplayScope.GuestScopeKey);

    private string _activeSection = "songs";
    private string _currentTheme = "escuro";
    private bool _isSeeking;
    private long _lastCheckpointSave;
    private PairingCodeInfo? _latestPairCode;

    // Cliente remoto embutido (Windows controlando outro aparelho, ex.: Ouvira Web)
    private string? _remoteBaseUrl;
    private string? _remoteToken;
    private string? _remoteTargetSessionId;
    private string? _remoteTargetName;

    public MainWindow()
    {
        InitializeComponent();

        var webDir = TryLocateWebDir();
        _connectServer = new LocalConnectServer(_connect, ExecuteConnectCommandAsync, webDir);
        _connect.OnEvent += HandleConnectEvent;

        _syncConfig = SupabaseSyncConfig.FromEnvironment();
        _sync = new SyncStateCoordinator(new SupabaseSyncClient(_syncConfig, _syncHttp));

        _replay.LoadDocument(ReplayPersistence.Load());
        _replayTracker = new ListeningTracker(_replay, _activeReplayScope.ScopeKey);
        _imports.LoadDocument(ImportPersistence.Load());

        _offline = new OfflineDownloadsEngine(
            OfflinePersistence.OfflineBaseDirectory,
            onSave: doc => OfflinePersistence.Save(doc));
        _offline.LoadDocument(OfflinePersistence.Load());
        _offline.ProgressChanged += snap => Dispatcher.BeginInvoke(() => OnOfflineProgress(snap));
        InitializeDj();
        InitializeSmartPlaylists();
        InitializeLibraryCenter();
        InitializeAudioQueueCenter();
        InitializeConnectivity();
        _musicBrainz = CreateMusicBrainzClient();
        _coverArt = CreateCoverArtClient();
        InitializeRecognition();

        _audio.MediaEnded += () => Dispatcher.Invoke(() => NextTrack(automatic: true));
        _audio.MediaOpened += durMs => Dispatcher.Invoke(() => OnMediaOpened(durMs));
        _audio.MediaFailed += msg => Dispatcher.Invoke(() => SetStatus($"Erro de reprodução: {msg}"));

        _tickTimer.Tick += (_, _) => OnPlaybackTick();
        _tickTimer.Start();

        RestorePreviousState();
        InitializeNavigationAndSearch();
        StartLocalConnectServer();
        RefreshAllUi();
    }

    private static string? TryLocateWebDir()
    {
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        for (var i = 0; i < 7 && dir is not null; i++, dir = dir.Parent)
        {
            var candidate = Path.Combine(dir.FullName, "web");
            if (File.Exists(Path.Combine(candidate, "remote.html"))) return candidate;
            var nested = Path.Combine(dir.FullName, "clients", "web");
            if (File.Exists(Path.Combine(nested, "remote.html"))) return nested;
        }
        return null;
    }

    private void StartLocalConnectServer()
    {
        try
        {
            _connectServer.Start(47822);
            ConnectStatusPill.Text = "● 127.0.0.1";
            ConnectPortLabel.Text = $"Connect local em {_connectServer.BaseUrl}";
            SyncConnectState();
        }
        catch (Exception ex)
        {
            ConnectStatusPill.Text = "● Offline";
            ConnectPortLabel.Text = $"Falha ao abrir porta local: {ex.Message}";
        }
    }

    private void RestorePreviousState()
    {
        var cp = StatePersistence.Load();
        LoadLibraryScope(_activeReplayScope.ScopeKey, cp);
        if (cp is not null)
        {
            _currentTheme = cp.Theme;
            App.ApplyTheme(_currentTheme);
            _audio.Volume = cp.Volume;
            VolumeSlider.Value = Math.Round(cp.Volume * 100);
            VolumeLabel.Text = $"{Math.Round(cp.Volume * 100)}%";

            foreach (var path in cp.KnownPaths)
            {
                _knownPaths.Add(path);
                if (File.Exists(path) || Directory.Exists(path))
                    AddScannedTracks(LibraryScanner.ScanFiles([path]));
            }
        }

        RefreshOfflineLibraryOverlay();
        LoadAudioQueueScope(cp is null ? null : QueueContents.FromCheckpoint(cp));
        ProbeAudioOutput();
    }

    private void PersistState(bool force = false)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (!force && now - _lastCheckpointSave < 2000) return;
        _lastCheckpointSave = now;

        SaveLiveQueue();
        PersistLibrarySessions(_activeReplayScope.ScopeKey);
        var cp = _queue.ExportCheckpoint(_audio.Volume, _currentTheme, "Ouvira Windows", [], _knownPaths);
        var guestQueue = _queueWorkspaces.GetValueOrDefault(ReplayScope.GuestScopeKey)?.Current ?? QueueContents.Empty;
        cp.Queue = guestQueue.Items.ToList();
        cp.CurrentIndex = guestQueue.CurrentIndex;
        cp.PositionMs = guestQueue.PositionMs;
        cp.Shuffle = guestQueue.Shuffle;
        cp.ShuffleOrder = guestQueue.ShuffleOrder.ToList();
        cp.Repeat = guestQueue.Repeat;
        if (!_activeReplayScope.IsGuest) cp.QueueVersion = 1;
        cp.SavedSessions.Clear();
        if (_unsavedLibraryScopes.Contains(ReplayScope.GuestScopeKey) &&
            _libraryStates.TryGetValue(ReplayScope.GuestScopeKey, out var guest))
        {
            cp.FavoriteIds = [.. guest.Favorites];
            cp.SavedSessions = [.. guest.SavedSessions];
        }
        StatePersistence.Save(cp);
    }

    private void AddScannedTracks(IEnumerable<LocalTrack> tracks)
    {
        foreach (var t in tracks)
        {
            if (_byRecId.TryGetValue(t.RecordingId, out var existing))
            {
                if (!existing.IsOfflineOnlyEntry)
                {
                    if (t.FilePath is { } path && !string.Equals(path, existing.FilePath, StringComparison.OrdinalIgnoreCase))
                        _duplicateSources[path] = t;
                    continue;
                }
                _library.Remove(existing);
            }
            t.MetadataEdit = _libraryState.Edits.GetValueOrDefault(t.RecordingId);
            _library.Add(t);
            _byRecId[t.RecordingId] = t;
        }
    }

    private void SyncConnectState()
    {
        var cur = _queue.Current;
        var state = new PublicSessionState
        {
            QueueVersion = _queue.QueueVersion,
            Queue = _queue.Queue.Select(x => x.Clone(includeLocalPlayback: false)).ToList(),
            CurrentIndex = _queue.CurrentIndex,
            CurrentOccurrenceId = cur?.OccurrenceId,
            CurrentRecordingId = cur?.RecordingId,
            Playing = _audio.IsPlaying,
            PlaybackStatus = _audio.IsPlaying ? "playing" : (cur is null ? "idle" : "paused"),
            PositionMs = _audio.LoadedPath is not null ? _audio.PositionMs : _queue.PositionMs,
            DurationMs = _audio.DurationMs > 0 ? _audio.DurationMs : (cur?.DurationMs ?? 0),
            Volume = _audio.Volume,
            Shuffle = _queue.Shuffle,
            ShuffleOrder = [.. _queue.ShuffleOrder],
            Repeat = _queue.Repeat,
            AvailableRecordingIds = _library.Select(x => x.RecordingId).ToList(),
            SavedSessionCount = _queue.SavedSessions.Count,
        };
        _connect.UpdateState(state);
    }

    private void HandleConnectEvent(string eventName, object _)
    {
        if (eventName is "pairing_created" or "pairing_revoked")
        {
            Dispatcher.Invoke(() =>
            {
                if (eventName == "pairing_created") _latestPairCode = null;
                RefreshPairingsUi();
                SetStatus(eventName == "pairing_created" ? "Novo controlador pareado via Ouvira Connect." : "Pareamento revogado.");
            });
        }
    }

    private async Task<CommandExecutionResult> ExecuteConnectCommandAsync(ConnectCommandEnvelope cmd, PublicPairingInfo pairing)
    {
        return await Dispatcher.InvokeAsync(() =>
        {
            string message;
            var status = "executed";

            switch (cmd.Type)
            {
                case "play":
                    PlayCurrent();
                    message = "Reprodução iniciada no Ouvira Windows.";
                    break;
                case "pause":
                    PauseCurrent();
                    message = "Reprodução pausada.";
                    break;
                case "toggle":
                    TogglePlayPause();
                    message = _audio.IsPlaying ? "Tocando no Windows." : "Pausado no Windows.";
                    break;
                case "next":
                    NextTrack(automatic: false);
                    message = $"Avançado para \"{_queue.Current?.Title ?? "fim da fila"}\".";
                    break;
                case "previous":
                    PreviousTrack();
                    message = $"Voltou para \"{_queue.Current?.Title ?? "início"}\".";
                    break;
                case "seek":
                    var pos = ReadPayloadLong(cmd, "positionMs", 0);
                    SeekTo(pos);
                    message = $"Posição ajustada para {TextLogic.MillisText(pos)}.";
                    break;
                case "set_volume":
                    var vol = ReadPayloadDouble(cmd, "volume", _audio.Volume);
                    _audio.Volume = vol;
                    VolumeSlider.Value = Math.Round(_audio.Volume * 100);
                    VolumeLabel.Text = $"{Math.Round(_audio.Volume * 100)}%";
                    message = $"Volume ajustado para {Math.Round(_audio.Volume * 100)}%.";
                    break;
                case "set_shuffle":
                    var shuf = ReadPayloadBool(cmd, "enabled", !_queue.Shuffle);
                    _queue.SetShuffle(shuf);
                    message = shuf ? "Aleatório ativado." : "Aleatório desativado.";
                    break;
                case "set_repeat":
                    var mode = ReadPayloadString(cmd, "mode", "off");
                    _queue.SetRepeat(mode);
                    message = $"Repetição: {_queue.Repeat}.";
                    break;
                case "play_occurrence":
                    var occId = ReadPayloadString(cmd, "occurrenceId", "");
                    var selected = _queue.SelectOccurrence(occId);
                    if (selected is null)
                    {
                        status = "rejected";
                        message = "Ocorrência não encontrada na fila.";
                    }
                    else
                    {
                        LoadCurrent(autoPlay: true);
                        message = $"Tocando \"{selected.Title}\".";
                    }
                    break;
                case "queue_remove":
                    _queue.RemoveOccurrence(ReadPayloadString(cmd, "occurrenceId", ""));
                    message = "Item removido da fila.";
                    break;
                case "queue_move":
                    _queue.MoveOccurrence(ReadPayloadString(cmd, "occurrenceId", ""), (int)ReadPayloadLong(cmd, "delta", 0));
                    message = "Fila reordenada.";
                    break;
                case "restore_previous_session":
                    var snap = _queue.RestoreSnapshot(ReadPayloadString(cmd, "snapshotId", ""));
                    if (snap is null)
                    {
                        status = "rejected";
                        message = "Não há sessão anterior salva.";
                    }
                    else
                    {
                        LoadCurrent(autoPlay: false, startPositionMs: snap.PositionMs);
                        message = $"Sessão \"{snap.Label}\" restaurada.";
                    }
                    break;
                default:
                    status = "rejected";
                    message = $"Comando não suportado: {cmd.Type}.";
                    break;
            }

            PersistState(force: true);
            RefreshAllUi();
            SyncConnectState();
            SetStatus($"Connect ({pairing.ControllerName}): {message}");
            return new CommandExecutionResult(status, message, _connect.GetSessionSnapshot().State);
        });
    }

    private static long ReadPayloadLong(ConnectCommandEnvelope cmd, string key, long fallback) =>
        cmd.Payload is not null && cmd.Payload.TryGetValue(key, out var el) && el.TryGetInt64(out var v) ? v : fallback;

    private static double ReadPayloadDouble(ConnectCommandEnvelope cmd, string key, double fallback) =>
        cmd.Payload is not null && cmd.Payload.TryGetValue(key, out var el) && el.TryGetDouble(out var v) ? v : fallback;

    private static bool ReadPayloadBool(ConnectCommandEnvelope cmd, string key, bool fallback) =>
        cmd.Payload is not null && cmd.Payload.TryGetValue(key, out var el) && (el.ValueKind == JsonValueKind.True || el.ValueKind == JsonValueKind.False)
            ? el.GetBoolean()
            : fallback;

    private static string ReadPayloadString(ConnectCommandEnvelope cmd, string key, string fallback) =>
        cmd.Payload is not null && cmd.Payload.TryGetValue(key, out var el) && el.ValueKind == JsonValueKind.String
            ? el.GetString() ?? fallback
            : fallback;

    // ===== Reprodução =====
    private void LoadCurrent(bool autoPlay, long startPositionMs = 0)
    {
        var nowWall = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (_audio.IsPlaying && _audio.LoadedPath is not null)
        {
            if (_replayTracker.OnPause(_audio.PositionMs, nowWall) > 0) _replayDirty = true;
        }
        else
        {
            _replayTracker.ClearTrack();
        }

        var cur = _queue.Current;
        _loadedOccurrenceId = null;
        if (cur is null)
        {
            _audio.Unload();
            PersistReplay(force: false);
            RefreshNowPlayingUi();
            return;
        }
        if (!_byRecId.TryGetValue(cur.RecordingId, out var track))
        {
            _audio.Unload();
            RefreshNowPlayingUi();
            SyncConnectState();
            SetStatus($"Arquivo de \"{cur.Title}\" não encontrado no disco nem em cópias offline.");
            return;
        }
        var playablePath = ResolveQueuePath(cur, track);
        if (playablePath is null)
        {
            _audio.Unload();
            RefreshNowPlayingUi();
            SyncConnectState();
            SetStatus(cur.ManagedCopyScopeKey is not null
                ? $"A cópia offline de \"{cur.Title}\" está indisponível no escopo ativo."
                : string.Equals(track.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase)
                ? $"\"{cur.Title}\" está somente na nuvem. Disponibilize-o no provedor antes de tocar ou copiar."
                : $"Reprodução local indisponível para \"{cur.Title}\".");
            return;
        }
        if (!_audio.Load(playablePath, startPositionMs, autoPlay))
        {
            _audio.Unload();
            RefreshNowPlayingUi();
            SyncConnectState();
            SetStatus("O arquivo deixou de estar disponível.");
            return;
        }
        _loadedOccurrenceId = cur.OccurrenceId;
        _queue.PositionMs = startPositionMs;
        _replayTracker.BeginTrack(cur, startPositionMs, autoPlay, nowWall, cur.DurationMs);
        RefreshAllUi();
        PersistState(force: true);
        PersistReplay(force: false);
        SyncConnectState();
    }

    private void PlayCurrent()
    {
        SyncReplayScope();
        if (_queue.Current is null)
        {
            if (_library.Count == 0)
            {
                SetStatus("Adicione músicas locais ou gere faixas de teste primeiro.");
                return;
            }
            _queue.SetQueue(_library, 0);
            LoadCurrent(autoPlay: true);
            return;
        }
        if (_audio.LoadedPath is null ||
            (_queue.Current is { ManagedCopyScopeKey: not null } current &&
                (_offline.TryResolvePlayableCopyPath(_activeReplayScope.ScopeKey, current.RecordingId) != _audio.LoadedPath ||
                 !IsSelectionScopeActive(current.ManagedCopyScopeKey))))
        {
            LoadCurrent(autoPlay: true, startPositionMs: _queue.PositionMs);
            return;
        }
        _audio.Play();
        var nowWall = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var dur = _audio.DurationMs > 0 ? _audio.DurationMs : (_queue.Current?.DurationMs ?? 0);
        _replayTracker.OnPlay(_queue.Current, _audio.PositionMs, nowWall, dur);
        RefreshNowPlayingUi();
        SyncConnectState();
    }

    private void PauseCurrent()
    {
        var nowWall = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (_audio.IsPlaying && _audio.LoadedPath is not null)
        {
            if (_replayTracker.OnPause(_audio.PositionMs, nowWall) > 0) _replayDirty = true;
        }
        else
        {
            _replayTracker.OnPause(_queue.PositionMs, nowWall);
        }
        _audio.Pause();
        PersistState(force: true);
        PersistReplay(force: true);
        RefreshNowPlayingUi();
        if (_activeSection == "replay") RefreshReplayUi();
        SyncConnectState();
    }

    private void TogglePlayPause()
    {
        if (_audio.IsPlaying) PauseCurrent();
        else PlayCurrent();
    }

    private void NextTrack(bool automatic)
    {
        var nowWall = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (automatic)
        {
            var finalPos = _audio.DurationMs > 0 ? _audio.DurationMs : _queue.PositionMs;
            if (_replayTracker.OnTrackEnded(finalPos, nowWall) > 0) _replayDirty = true;
            else if (_replay.IsOptIn(_activeReplayScope.ScopeKey)) _replayDirty = true;
            PersistReplay(force: true);
        }
        else if (_audio.IsPlaying && _audio.LoadedPath is not null)
        {
            if (_replayTracker.OnPause(_audio.PositionMs, nowWall) > 0) _replayDirty = true;
        }

        var wasPlaying = _audio.IsPlaying || automatic;
        var next = _queue.Next(automatic);
        if (next is null)
        {
            PauseCurrent();
            SetStatus("Fim da fila de reprodução.");
            return;
        }
        LoadCurrent(autoPlay: wasPlaying);
    }

    private void PreviousTrack()
    {
        var wasPlaying = _audio.IsPlaying;
        _queue.PositionMs = _audio.PositionMs;
        var beforeId = _queue.Current?.OccurrenceId;
        var prev = _queue.Previous();
        if (prev is null) return;
        if (prev.OccurrenceId == beforeId)
        {
            SeekTo(0);
            return;
        }
        LoadCurrent(autoPlay: wasPlaying);
    }

    private void SeekTo(long positionMs)
    {
        _audio.Seek(positionMs);
        _queue.PositionMs = positionMs;
        // Seek nunca adiciona tempo ouvido ao Replay.
        _replayTracker.OnSeek(positionMs, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
        RefreshProgressUi();
        PersistState(force: true);
        SyncConnectState();
    }

    private void OnMediaOpened(long durationMs)
    {
        if (durationMs > 0 && _queue.Current is not null)
        {
            _queue.Current.DurationMs = durationMs;
            if (_byRecId.TryGetValue(_queue.Current.RecordingId, out var t)) t.DurationMs = durationMs;
            RefreshProgressUi();
            SyncConnectState();
        }
    }

    private void OnPlaybackTick()
    {
        ProbeAudioOutput();
        OnConnectivityTick();
        if (_audio.IsPlaying && !_isSeeking)
        {
            var pos = _audio.PositionMs;
            _queue.PositionMs = pos;
            var credited = _replayTracker.Sample(pos, isPlaying: true, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            if (credited > 0)
            {
                _replayDirty = true;
                PersistReplay(force: false);
                if (_activeSection == "replay") RefreshReplayUi();
            }
            RefreshProgressUi();
            RefreshLyricsHighlight();
            PersistState(force: false);
        }
    }

    // ===== UI Refresh =====
    private string? ResolvePlayablePath(LocalTrack track)
    {
        if (track is null) return null;
        var managedPath = _offline.TryResolvePlayableCopyPath(_activeReplayScope.ScopeKey, track.RecordingId);
        if (!string.IsNullOrWhiteSpace(managedPath))
        {
            track.HasOfflineCopy = true;
            track.OfflineCopyPath = managedPath;
        }
        else
        {
            track.HasOfflineCopy = false;
            track.OfflineCopyPath = null;
        }

        // Prefere cópia gerenciada quando o original sumiu, está cloud-only ou é entrada offline-only.
        if (track.IsOfflineOnlyEntry || !track.Available ||
            string.Equals(track.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase))
        {
            return managedPath;
        }

        if (!string.IsNullOrWhiteSpace(track.FilePath) && Path.IsPathRooted(track.FilePath))
        {
            try
            {
                if (File.Exists(track.FilePath) && !TrackSourceClassifier.IsCloudOnly(File.GetAttributes(track.FilePath)))
                {
                    return track.FilePath;
                }
            }
            catch
            {
                // Cai para cópia offline se o original ficou inacessível.
            }
        }

        return managedPath;
    }

    private bool IsTrackAuthorizedLocal(LocalTrack track) => ResolvePlayablePath(track) is not null;

    private void ClearShareUiState(string? message = null)
    {
        _lastSharePreview = null;
        _lastPreviewShareId = null;
        _lastPreviewShareBodyJson = null;
        SharePreviewList.ItemsSource = null;
        SharePreviewSummaryText.Text = message ?? "Selecione uma seleção compartilhada para consultar metadados e verificar correspondência local.";
    }

    private void RefreshSourcesUi()
    {
        SourcesCandidatesList.ItemsSource = _sourceCandidates
            .Select(c =>
            {
                var badge = c.Available ? "[DISPONÍVEL]" : "[INDISPONÍVEL]";
                var pathPart = string.IsNullOrEmpty(c.SuggestedPath) ? "" : $" · {c.SuggestedPath}";
                return $"{badge} {c.Label}{pathPart} — {c.StatusText} ({c.AccessNote})";
            })
            .ToList();

        KnownFoldersList.ItemsSource = _knownPaths
            .OrderBy(p => p, StringComparer.OrdinalIgnoreCase)
            .Select(p =>
            {
                var kind = StorageSourceKind.ShortLabel(TrackSourceClassifier.InferSourceKind(p));
                var ok = false;
                try { ok = Directory.Exists(p) || File.Exists(p); } catch { ok = false; }
                return $"[{kind}] {(ok ? "Acessível" : "Indisponível/desconectado")} · {p}";
            })
            .ToList();
    }

    private void RefreshAllUi()
    {
        SyncReplayScope();
        RefreshOfflineLibraryOverlay();
        RefreshLibraryUi();
        RefreshSourcesUi();
        RefreshDownloadsUi();
        RefreshQueueUi();
        RefreshSessionsUi();
        RefreshReplayUi();
        RefreshImportsUi();
        RefreshPairingsUi();
        RefreshSyncUi();
        RefreshNowPlayingUi();
        RefreshSelectionsUi();
        RefreshLibraryCenter();
        if (_activeSection == "audio-queues") RefreshAudioQueueCenter();
        RefreshConnectivityUi();
        if (_activeSection == "recognition") RefreshRecognitionUi();
    }

    private void RefreshLibraryUi()
    {
        var previousSelectedId = (LibraryList.SelectedItem as TrackListRow)?.RecordingId;
        var favOnly = _activeSection == "favorites";
        var filtered = _librarySearchIndex.Filter(
            _library,
            SearchBox.Text,
            predicate: favOnly ? t => _favorites.Contains(t.RecordingId) : null,
            includeOriginalTitle: false);

        var rows = new List<TrackListRow>(filtered.Count);
        TrackListRow? toSelect = null;
        for (var i = 0; i < filtered.Count; i++)
        {
            var t = filtered[i];
            var sourceBadge = string.Equals(t.SourceKind, StorageSourceKind.Local, StringComparison.OrdinalIgnoreCase)
                ? ""
                : $" · {StorageSourceKind.ShortLabel(t.SourceKind)}";
            var cloudBadge = string.Equals(t.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase) && !t.HasOfflineCopy
                ? " · (somente na nuvem)"
                : "";
            var offlineBadge = t.IsOfflineOnlyEntry
                ? " · (cópia offline · sem original)"
                : (t.HasOfflineCopy ? " · Offline" : "");
            var row = new TrackListRow
            {
                RecordingId = t.RecordingId,
                DisplayTitle = (_favorites.Contains(t.RecordingId) ? "★ " : "") + t.Title,
                Subtitle = $"{t.Artist} · {t.Album}{(t.HasLyrics ? " · LRC" : "")}{sourceBadge}{offlineBadge}{cloudBadge}",
                DurationLabel = TextLogic.MillisText(t.DurationMs),
            };
            rows.Add(row);
            if (previousSelectedId is not null && string.Equals(t.RecordingId, previousSelectedId, StringComparison.Ordinal))
            {
                toSelect = row;
            }
        }

        LibraryList.ItemsSource = rows;
        if (toSelect is not null) LibraryList.SelectedItem = toSelect;

        UpdateNavBadges();
    }

    private void RefreshQueueUi()
    {
        var prevOccId = (QueueList.SelectedItem as TrackListRow)?.OccurrenceId;
        var curOcc = _queue.Current?.OccurrenceId;
        var rows = new List<TrackListRow>(_queue.Queue.Count);
        TrackListRow? toSelect = null;
        for (var i = 0; i < _queue.Queue.Count; i++)
        {
            var q = _queue.Queue[i];
            var edits = _byRecId.GetValueOrDefault(q.RecordingId)?.MetadataEdit;
            var row = new TrackListRow
            {
                RecordingId = q.RecordingId,
                OccurrenceId = q.OccurrenceId,
                DisplayTitle = $"{(q.OccurrenceId == curOcc ? "▶ " : $"{i + 1}. ")}{edits?.Title ?? q.Title}",
                Subtitle = $"{edits?.Artist ?? q.Artist} · ocorrência {q.OccurrenceId[..Math.Min(14, q.OccurrenceId.Length)]}",
                DurationLabel = TextLogic.MillisText(q.DurationMs),
            };
            rows.Add(row);
            if (prevOccId is not null && string.Equals(q.OccurrenceId, prevOccId, StringComparison.Ordinal))
            {
                toSelect = row;
            }
        }
        QueueList.ItemsSource = rows;
        if (toSelect is not null) QueueList.SelectedItem = toSelect;
    }

    private void RefreshSessionsUi()
    {
        SessionsList.ItemsSource = _queue.SavedSessions
            .Select(s => $"{s.SnapshotId} · {s.Label} ({s.Queue.Count} faixas · {TextLogic.MillisText(s.PositionMs)})")
            .ToList();
        CheckpointSummaryText.Text = _queue.Current is not null
            ? $"Checkpoint ativo: \"{_queue.Current.Title}\" em {TextLogic.MillisText(_queue.PositionMs)} · {_queue.Queue.Count} na fila · arquivo: {StatePersistence.StateFilePath}"
            : $"Nenhum checkpoint de fila ainda · destino: {StatePersistence.StateFilePath}";
    }

    private void RefreshPairingsUi()
    {
        if (_latestPairCode is not null)
        {
            PairCodeText.Text = _latestPairCode.Code;
            RemoteUrlBox.Text = _latestPairCode.RemoteUrl;
        }
        var items = _connect.ListPairings();
        PairingsList.ItemsSource = items.Select(p =>
            $"{p.PairingId} | {p.ControllerName} ({p.ControllerPlatform}) · {(p.Active ? "ATIVO" : (p.RevokedAt.HasValue ? "REVOGADO" : "EXPIRADO"))}"
        ).ToList();
    }

    private void RefreshNowPlayingUi()
    {
        var cur = _queue.Current;
        var track = cur is null ? null : _byRecId.GetValueOrDefault(cur.RecordingId);
        var edits = track?.MetadataEdit;
        NowTitle.Text = edits?.Title ?? cur?.Title ?? "Escolha uma música";
        NowArtist.Text = cur is not null ? $"{edits?.Artist ?? cur.Artist} · {edits?.Album ?? cur.Album}" : "Abra uma pasta ou gere faixas locais";
        NowCover.Source = GetLibraryCover(track?.RecordingId);
        NowCover.Visibility = NowCover.Source is null ? Visibility.Collapsed : Visibility.Visible;
        NowCoverPlaceholder.Visibility = NowCover.Source is null ? Visibility.Visible : Visibility.Collapsed;
        BtnPlayPause.Content = _audio.IsPlaying ? "⏸" : "▶";
        BtnShuffle.Opacity = _queue.Shuffle ? 1.0 : 0.6;
        BtnRepeat.Content = _queue.Repeat == "one" ? "🔂" : "🔁";
        BtnRepeat.Opacity = _queue.Repeat == "off" ? 0.6 : 1.0;

        RefreshProgressUi();

        if (cur is not null && _byRecId.TryGetValue(cur.RecordingId, out var t) && t.Lyrics.Count > 0)
        {
            LyricsList.ItemsSource = t.Lyrics.Select(l => l.Text).ToList();
            RefreshLyricsHighlight();
        }
        else
        {
            LyricsList.ItemsSource = new[] { "Sem letra sincronizada (.lrc) ao lado desta música." };
        }
    }

    private void RefreshProgressUi()
    {
        var dur = _audio.DurationMs > 0 ? _audio.DurationMs : (_queue.Current?.DurationMs ?? 0);
        var pos = _audio.LoadedPath is not null ? _audio.PositionMs : _queue.PositionMs;
        TimeCurrent.Text = TextLogic.MillisText(pos);
        TimeTotal.Text = TextLogic.MillisText(dur);
        if (!_isSeeking)
        {
            SeekSlider.Value = dur > 0 ? Math.Clamp(pos * 1000.0 / dur, 0, 1000) : 0;
        }
    }

    private void RefreshLyricsHighlight()
    {
        var cur = _queue.Current;
        if (cur is null || !_byRecId.TryGetValue(cur.RecordingId, out var t) || t.Lyrics.Count == 0) return;
        var idx = TextLogic.ActiveLyricIndex(t.Lyrics, _audio.PositionMs);
        if (idx >= 0 && idx < LyricsList.Items.Count && LyricsList.SelectedIndex != idx)
        {
            LyricsList.SelectedIndex = idx;
            LyricsList.ScrollIntoView(LyricsList.SelectedItem);
        }
    }

    private void SetStatus(string msg) => StatusFooter.Text = msg;

    // ===== Eventos de UI =====
    private void Nav_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button btn || btn.Tag is not string section) return;
        if (_activeSection == "recognition" && section != "recognition") LeaveRecognitionSection();
        _activeSection = section;

        if (NavigationCatalog.FindGroupId(section) is { } groupId) EnsureNavGroupExpanded(groupId);
        UpdateNavButtonStyles(section);

        LibraryPanel.Visibility = section is "songs" or "favorites" ? Visibility.Visible : Visibility.Collapsed;
        SearchBarRow.Visibility = section is "songs" or "favorites" ? Visibility.Visible : Visibility.Collapsed;
        SourcesPanel.Visibility = section == "sources" ? Visibility.Visible : Visibility.Collapsed;
        DownloadsPanel.Visibility = section == "downloads" ? Visibility.Visible : Visibility.Collapsed;
        QueuePanel.Visibility = section == "queue" ? Visibility.Visible : Visibility.Collapsed;
        SessionsPanel.Visibility = section == "sessions" ? Visibility.Visible : Visibility.Collapsed;
        ReplayPanel.Visibility = section == "replay" ? Visibility.Visible : Visibility.Collapsed;
        IntegrationsPanel.Visibility = section == "integrations" ? Visibility.Visible : Visibility.Collapsed;
        ConnectPanel.Visibility = section == "connect" ? Visibility.Visible : Visibility.Collapsed;
        SyncPanel.Visibility = section == "sync" ? Visibility.Visible : Visibility.Collapsed;
        DjView.Visibility = section == "dj" ? Visibility.Visible : Visibility.Collapsed;
        SmartView.Visibility = section == "smart" ? Visibility.Visible : Visibility.Collapsed;
        LibraryCenterView.Visibility = section == "library-center" ? Visibility.Visible : Visibility.Collapsed;
        AudioQueueCenterView.Visibility = section == "audio-queues" ? Visibility.Visible : Visibility.Collapsed;
        ConnectivityView.Visibility = section == "connectivity" ? Visibility.Visible : Visibility.Collapsed;
        RecognitionView.Visibility = section == "recognition" ? Visibility.Visible : Visibility.Collapsed;
        LibraryActions.Visibility = section is "dj" or "smart" or "library-center" or "audio-queues" or "connectivity" or "recognition" ? Visibility.Collapsed : Visibility.Visible;

        var meta = NavigationCatalog.FindBySection(section);
        HeaderTitle.Text = meta?.HeaderTitle ?? "Músicas";
        HeaderSubtitle.Text = meta?.HeaderSubtitle ?? "Biblioteca local independente · arraste arquivos ou pastas para cá";

        SyncReplayScope();
        RefreshSection(section);
    }

    private void Theme_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button btn || btn.Tag is not string theme) return;
        _currentTheme = theme;
        App.ApplyTheme(theme);
        PersistState(force: true);
    }

    private void SearchBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        SearchPlaceholder.Visibility = string.IsNullOrEmpty(SearchBox.Text) ? Visibility.Visible : Visibility.Collapsed;
        if (_library.Count > 500)
        {
            _searchDebounceTimer.Stop();
            _searchDebounceTimer.Start();
        }
        else
        {
            _searchDebounceTimer.Stop();
            RefreshLibraryUi();
        }
    }

    private void BtnAddFolder_Click(object sender, RoutedEventArgs e) => OpenFolderAndImport(initialDirectory: null, sourceKind: null);

    private void OpenFolderAndImport(string? initialDirectory, string? sourceKind)
    {
        var label = sourceKind is null ? "pasta com músicas locais" : StorageSourceKind.DisplayName(sourceKind);
        var dialog = new OpenFolderDialog { Title = $"Escolha uma {label}" };
        if (!string.IsNullOrEmpty(initialDirectory))
        {
            try
            {
                if (Directory.Exists(initialDirectory)) dialog.InitialDirectory = initialDirectory;
            }
            catch { }
        }
        if (dialog.ShowDialog() != true) return;
        var resolvedKind = string.IsNullOrWhiteSpace(sourceKind)
            ? TrackSourceClassifier.InferSourceKind(dialog.FolderName)
            : sourceKind;
        _knownPaths.Add(dialog.FolderName);
        var found = LibraryScanner.ScanFolder(dialog.FolderName, resolvedKind);
        AddScannedTracks(found);
        if (_queue.Queue.Count == 0 && _library.Count > 0)
        {
            _queue.SetQueue(_library, 0);
            LoadCurrent(autoPlay: false);
        }
        PersistState(force: true);
        RefreshAllUi();
        NotifyLibraryChangedForOffline();
        SyncConnectState();
        var cloudOnlyCount = found.Count(t => string.Equals(t.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase));
        var cloudNote = cloudOnlyCount > 0 ? $" ({cloudOnlyCount} somente na nuvem; não baixadas automaticamente)." : "";
        SetStatus($"{StorageSourceKind.ShortLabel(resolvedKind)}: {found.Count} faixa(s) encontrada(s){cloudNote}");
    }

    private void BtnSourcesRefresh_Click(object sender, RoutedEventArgs e)
    {
        _sourceCandidates = _folderDetector.DetectCandidates().ToList();
        var availableCount = _sourceCandidates.Count(c => c.Available);
        SourcesStatusText.Text = $"{availableCount} fonte(s) disponível(is) detectada(s). Nenhuma pasta é importada automaticamente — selecione a fonte desejada para escolher a pasta.";
        RefreshSourcesUi();
        SetStatus($"Disponibilidade verificada: {availableCount} fonte(s) acessível(is).");
    }

    private void SourcesCandidatesList_DoubleClick(object sender, MouseButtonEventArgs e) => BtnSourceSelectCandidate_Click(sender, e);

    private void BtnSourceSelectCandidate_Click(object sender, RoutedEventArgs e)
    {
        var idx = SourcesCandidatesList.SelectedIndex;
        if (idx < 0 || idx >= _sourceCandidates.Count)
        {
            SetStatus("Clique em 'Verificar disponibilidade' e selecione uma fonte na lista.");
            return;
        }
        var candidate = _sourceCandidates[idx];
        OpenFolderAndImport(candidate.Available ? candidate.SuggestedPath : null, candidate.Kind);
    }

    private void BtnRemoveKnownFolder_Click(object sender, RoutedEventArgs e)
    {
        if (KnownFoldersList.SelectedItem is not string line || !line.Contains(" · "))
        {
            SetStatus("Selecione uma pasta na lista para remover da biblioteca.");
            return;
        }
        var sepIdx = line.IndexOf(" · ", StringComparison.Ordinal);
        if (sepIdx < 0) return;
        var path = line[(sepIdx + 3)..];
        if (!_knownPaths.Remove(path)) return;

        var prefix = path.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;
        foreach (var duplicatePath in _duplicateSources.Keys.Where(p =>
                     p.Equals(path, StringComparison.OrdinalIgnoreCase) || p.StartsWith(prefix, StringComparison.OrdinalIgnoreCase)).ToArray())
            _duplicateSources.Remove(duplicatePath);
        var toRemove = _library
            .Where(t => !string.IsNullOrEmpty(t.FilePath) &&
                (string.Equals(t.FilePath, path, StringComparison.OrdinalIgnoreCase) ||
                 t.FilePath.StartsWith(prefix, StringComparison.OrdinalIgnoreCase)))
            .ToList();
        foreach (var t in toRemove)
        {
            _library.Remove(t);
            _byRecId.Remove(t.RecordingId);
        }
        _librarySearchIndex.Prune(_byRecId.Keys.ToHashSet(StringComparer.Ordinal));
        PersistState(force: true);
        RefreshAllUi();
        NotifyLibraryChangedForOffline();
        SyncConnectState();
        SetStatus($"Pasta removida da biblioteca ({toRemove.Count} faixa(s)). Os arquivos originais não foram excluídos.");
    }

    private void BtnAddFiles_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog
        {
            Title = "Escolha músicas locais",
            Multiselect = true,
            Filter = "Áudio compatível|*.mp3;*.wav;*.m4a;*.wma;*.aac;*.flac|Todos os arquivos|*.*",
        };
        if (dialog.ShowDialog() != true) return;
        foreach (var f in dialog.FileNames) _knownPaths.Add(f);
        var found = LibraryScanner.ScanFiles(dialog.FileNames);
        AddScannedTracks(found);
        if (_queue.Queue.Count == 0 && _library.Count > 0)
        {
            _queue.SetQueue(_library, 0);
            LoadCurrent(autoPlay: false);
        }
        PersistState(force: true);
        RefreshAllUi();
        NotifyLibraryChangedForOffline();
        SyncConnectState();
        SetStatus($"{found.Count} arquivo(s) importado(s).");
    }

    private void BtnDemoTracks_Click(object sender, RoutedEventArgs e)
    {
        var demos = LibraryScanner.CreateLocalDemoTracks();
        foreach (var d in demos)
        {
            if (d.FilePath is not null) _knownPaths.Add(d.FilePath);
        }
        AddScannedTracks(demos);
        if (_queue.Queue.Count == 0 && _library.Count > 0)
        {
            _queue.SetQueue(_library, 0);
            LoadCurrent(autoPlay: false);
        }
        PersistState(force: true);
        RefreshAllUi();
        NotifyLibraryChangedForOffline();
        SyncConnectState();
        SetStatus($"{demos.Count} faixas locais de teste (WAV sintetizado + .lrc) prontas.");
    }

    private void Window_DragOver(object sender, DragEventArgs e)
    {
        e.Effects = e.Data.GetDataPresent(DataFormats.FileDrop) ? DragDropEffects.Copy : DragDropEffects.None;
        e.Handled = true;
    }

    private void Window_Drop(object sender, DragEventArgs e)
    {
        if (!e.Data.GetDataPresent(DataFormats.FileDrop)) return;
        var paths = (string[])e.Data.GetData(DataFormats.FileDrop);
        foreach (var p in paths) _knownPaths.Add(p);
        var found = LibraryScanner.ScanFiles(paths);
        AddScannedTracks(found);
        PersistState(force: true);
        RefreshAllUi();
        NotifyLibraryChangedForOffline();
        SyncConnectState();
        SetStatus($"Arrastado: {found.Count} faixa(s) adicionada(s).");
    }

    private void LibraryList_DoubleClick(object sender, MouseButtonEventArgs e) => BtnPlaySelectedTrack_Click(sender, e);

    private void BtnPlaySelectedTrack_Click(object sender, RoutedEventArgs e)
    {
        if (LibraryList.SelectedItem is not TrackListRow row) return;
        var idx = _library.FindIndex(t => t.RecordingId == row.RecordingId);
        if (idx < 0) return;
        _queue.SetQueue(_library, idx);
        LoadCurrent(autoPlay: true);
    }

    private void BtnPlayNextSelected_Click(object sender, RoutedEventArgs e)
    {
        if (LibraryList.SelectedItem is not TrackListRow row || !_byRecId.TryGetValue(row.RecordingId, out var t)) return;
        _queue.PlayNext(t);
        PersistState(force: true);
        RefreshAllUi();
        SyncConnectState();
        SetStatus($"\"{t.Title}\" tocará a seguir.");
    }

    private void BtnAppendSelected_Click(object sender, RoutedEventArgs e)
    {
        if (LibraryList.SelectedItem is not TrackListRow row || !_byRecId.TryGetValue(row.RecordingId, out var t)) return;
        _queue.Append(t);
        PersistState(force: true);
        RefreshAllUi();
        SyncConnectState();
        SetStatus($"\"{t.Title}\" adicionada à fila (permite repetições A, B, A).");
    }

    private void BtnToggleFavoriteSelected_Click(object sender, RoutedEventArgs e)
    {
        if (LibraryList.SelectedItem is not TrackListRow row) return;
        var next = _libraryState.Copy();
        if (!next.Favorites.Add(row.RecordingId)) next.Favorites.Remove(row.RecordingId);
        if (!SaveLibraryChange(CaptureLibraryScope(), next))
        {
            SetStatus("Não foi possível salvar as favoritas deste perfil.");
            return;
        }
        RefreshLibraryUi();
    }

    private void QueueList_DoubleClick(object sender, MouseButtonEventArgs e) => BtnPlayQueueItem_Click(sender, e);

    private void BtnPlayQueueItem_Click(object sender, RoutedEventArgs e)
    {
        if (QueueList.SelectedItem is not TrackListRow row || row.OccurrenceId is null) return;
        _queue.SelectOccurrence(row.OccurrenceId);
        LoadCurrent(autoPlay: true);
    }

    private void BtnMoveQueueUp_Click(object sender, RoutedEventArgs e)
    {
        if (QueueList.SelectedItem is not TrackListRow row || row.OccurrenceId is null) return;
        _queue.MoveOccurrence(row.OccurrenceId, -1);
        PersistState(force: true);
        RefreshQueueUi();
        SyncConnectState();
    }

    private void BtnMoveQueueDown_Click(object sender, RoutedEventArgs e)
    {
        if (QueueList.SelectedItem is not TrackListRow row || row.OccurrenceId is null) return;
        _queue.MoveOccurrence(row.OccurrenceId, 1);
        PersistState(force: true);
        RefreshQueueUi();
        SyncConnectState();
    }

    private void BtnRemoveQueueItem_Click(object sender, RoutedEventArgs e)
    {
        if (QueueList.SelectedItem is not TrackListRow row || row.OccurrenceId is null) return;
        var wasCurrent = _queue.Current?.OccurrenceId == row.OccurrenceId;
        var wasPlaying = _audio.IsPlaying;
        _queue.RemoveOccurrence(row.OccurrenceId);
        if (wasCurrent) LoadCurrent(autoPlay: wasPlaying);
        PersistState(force: true);
        RefreshAllUi();
        SyncConnectState();
    }

    private void BtnSaveSession_Click(object sender, RoutedEventArgs e)
    {
        var snap = _queue.SaveSnapshot($"Sessão {DateTime.Now:HH:mm}");
        if (snap is null)
        {
            SetStatus("Fila vazia; nada para salvar.");
            return;
        }
        PersistState(force: true);
        RefreshAllUi();
        SyncConnectState();
        SetStatus($"Sessão \"{snap.Label}\" salva para restauração.");
    }

    private void BtnRestoreSession_Click(object sender, RoutedEventArgs e)
    {
        string? snapId = null;
        if (SessionsList.SelectedItem is string line && line.Contains(" · "))
        {
            snapId = line.Split(" · ")[0].Trim();
        }
        var scope = CaptureLibraryScope();
        var snap = snapId is null ? _queue.SavedSessions.FirstOrDefault()
            : _queue.SavedSessions.FirstOrDefault(session => session.SnapshotId == snapId);
        if (snap is null)
        {
            SetStatus("Nenhuma sessão salva para restaurar.");
            return;
        }
        if (!ValidateAudioQueueScope(scope)) return;
        var unavailable = snap.Queue.Count(item => !CanRestoreQueueItem(item));
        if (unavailable > 0)
        {
            SetStatus($"Retomada bloqueada. {unavailable} ocorrência(s) indisponível(is) neste escopo.");
            return;
        }
        _queue.RestoreSnapshot(snap.SnapshotId);
        LoadCurrent(autoPlay: false, startPositionMs: snap.PositionMs);
        SetStatus($"Sessão \"{snap.Label}\" restaurada.");
    }

    private void BtnPlayPause_Click(object sender, RoutedEventArgs e) => TogglePlayPause();
    private void BtnNext_Click(object sender, RoutedEventArgs e) => NextTrack(automatic: false);
    private void BtnPrev_Click(object sender, RoutedEventArgs e) => PreviousTrack();

    private void BtnShuffle_Click(object sender, RoutedEventArgs e)
    {
        _queue.SetShuffle(!_queue.Shuffle);
        PersistState(force: true);
        RefreshNowPlayingUi();
        SyncConnectState();
    }

    private void BtnRepeat_Click(object sender, RoutedEventArgs e)
    {
        _queue.CycleRepeat();
        PersistState(force: true);
        RefreshNowPlayingUi();
        SyncConnectState();
    }

    private void SeekSlider_MouseDown(object sender, MouseButtonEventArgs e) => _isSeeking = true;

    private void SeekSlider_MouseUp(object sender, MouseButtonEventArgs e)
    {
        _isSeeking = false;
        var dur = _audio.DurationMs > 0 ? _audio.DurationMs : (_queue.Current?.DurationMs ?? 0);
        if (dur > 0)
        {
            SeekTo((long)(SeekSlider.Value / 1000.0 * dur));
        }
    }

    private void VolumeSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (!IsLoaded) return;
        _audio.Volume = VolumeSlider.Value / 100.0;
        VolumeLabel.Text = $"{Math.Round(VolumeSlider.Value)}%";
        SyncConnectState();
    }

    // ===== Connect UI =====
    private void BtnGeneratePairCode_Click(object sender, RoutedEventArgs e)
    {
        if (!_connectServer.IsRunning)
        {
            SetStatus("Servidor Connect local não está ativo.");
            return;
        }
        _latestPairCode = _connect.CreatePairCode(_connectServer.BaseUrl);
        RefreshPairingsUi();
        SetStatus($"Código {_latestPairCode.Code} gerado (expira em 5 minutos).");
    }

    private void BtnCopyRemoteUrl_Click(object sender, RoutedEventArgs e)
    {
        if (_latestPairCode is null)
        {
            SetStatus("Gere um código de pareamento primeiro.");
            return;
        }
        Clipboard.SetText(_latestPairCode.RemoteUrl);
        SetStatus("URL segura copiada para a área de transferência.");
    }

    private void BtnRevokeSelectedPairing_Click(object sender, RoutedEventArgs e)
    {
        if (PairingsList.SelectedItem is not string line || !line.Contains(" | ")) return;
        var id = line.Split(" | ")[0].Trim();
        _connect.RevokePairing(id);
        RefreshPairingsUi();
    }

    private void BtnRevokeAllPairings_Click(object sender, RoutedEventArgs e)
    {
        var count = _connect.RevokeAllPairings();
        _latestPairCode = null;
        PairCodeText.Text = "--- ---";
        RemoteUrlBox.Text = "Todos os códigos e pareamentos foram revogados.";
        RefreshPairingsUi();
        SetStatus($"{count} pareamento(s) revogado(s).");
    }

    private async void BtnPairRemoteTarget_Click(object sender, RoutedEventArgs e)
    {
        var baseUrl = RemoteTargetUrlBox.Text.Trim().TrimEnd('/');
        var code = RemoteTargetCodeBox.Text.Trim();
        if (string.IsNullOrEmpty(baseUrl) || string.IsNullOrEmpty(code))
        {
            RemoteTargetStatus.Text = "Informe endereço e código de pareamento.";
            return;
        }
        try
        {
            var payload = JsonSerializer.Serialize(new
            {
                code,
                controllerName = "Ouvira Windows",
                controllerPlatform = "windows",
            }, ConnectJson.Options);
            using var content = new StringContent(payload, Encoding.UTF8, "application/json");
            using var resp = await _http.PostAsync($"{baseUrl}/api/v1/pairings/claim", content);
            var raw = await resp.Content.ReadAsStringAsync();
            using var doc = JsonDocument.Parse(raw);
            if (!resp.IsSuccessStatusCode || !doc.RootElement.GetProperty("ok").GetBoolean())
            {
                RemoteTargetStatus.Text = doc.RootElement.TryGetProperty("message", out var m) ? m.GetString() : "Falha ao parear.";
                return;
            }
            _remoteBaseUrl = baseUrl;
            _remoteToken = doc.RootElement.GetProperty("controlToken").GetString();
            var target = doc.RootElement.GetProperty("targetSession");
            _remoteTargetSessionId = target.GetProperty("sessionId").GetString();
            _remoteTargetName = target.GetProperty("deviceName").GetString();
            RemoteTargetStatus.Text = $"Pareado com \"{_remoteTargetName}\" ({_remoteTargetSessionId}).";
            SetStatus($"Windows agora controla \"{_remoteTargetName}\".");
        }
        catch (Exception ex)
        {
            RemoteTargetStatus.Text = $"Erro de conexão: {ex.Message}";
        }
    }

    private async void BtnRemoteCmd_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button btn || btn.Tag is not string type) return;
        if (string.IsNullOrEmpty(_remoteBaseUrl) || string.IsNullOrEmpty(_remoteToken) || string.IsNullOrEmpty(_remoteTargetSessionId))
        {
            RemoteTargetStatus.Text = "Pareie com um cliente antes de enviar comandos.";
            return;
        }
        try
        {
            var cmdId = $"win_{Guid.NewGuid():N}";
            var payload = JsonSerializer.Serialize(new
            {
                commandId = cmdId,
                targetSessionId = _remoteTargetSessionId,
                type,
                ttlMs = 30_000,
                issuedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            }, ConnectJson.Options);
            using var req = new HttpRequestMessage(HttpMethod.Post, $"{_remoteBaseUrl}/api/v1/commands")
            {
                Content = new StringContent(payload, Encoding.UTF8, "application/json"),
            };
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", _remoteToken);
            using var resp = await _http.SendAsync(req);
            var raw = await resp.Content.ReadAsStringAsync();
            using var doc = JsonDocument.Parse(raw);
            if (!resp.IsSuccessStatusCode || !doc.RootElement.GetProperty("ok").GetBoolean())
            {
                var msg = doc.RootElement.TryGetProperty("message", out var m) ? m.GetString() : "Comando recusado.";
                RemoteTargetStatus.Text = $"Recusado: {msg}";
                return;
            }
            RemoteTargetStatus.Text = $"Comando '{type}' confirmado ({cmdId[..12]}...) em \"{_remoteTargetName}\".";
        }
        catch (Exception ex)
        {
            RemoteTargetStatus.Text = $"Falha ao enviar comando: {ex.Message}";
        }
    }

    private async void BtnUnpairRemoteTarget_Click(object sender, RoutedEventArgs e)
    {
        if (!string.IsNullOrEmpty(_remoteBaseUrl) && !string.IsNullOrEmpty(_remoteToken))
        {
            try
            {
                using var req = new HttpRequestMessage(HttpMethod.Delete, $"{_remoteBaseUrl}/api/v1/pairings/current");
                req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", _remoteToken);
                await _http.SendAsync(req);
            }
            catch { }
        }
        _remoteBaseUrl = null;
        _remoteToken = null;
        _remoteTargetSessionId = null;
        _remoteTargetName = null;
        RemoteTargetStatus.Text = "Pareamento remoto encerrado e revogado.";
    }

    // ===== Conta Supabase e Sincronização de Filas (docs/sync-v1.md) =====
    private void RefreshSyncUi()
    {
        SyncReplayScope();
        var configured = _syncConfig.IsConfigured;
        var signedIn = _sync.IsSignedIn;
        var hasProfile = _sync.SelectedProfile is not null;
        var hasDevice = _sync.DeviceId.HasValue;
        var canSync = configured && signedIn && hasProfile && hasDevice && !_syncBusy;

        var modeBadge = OuviraVersionInfo.FormatModeBadge(
            configured,
            signedIn,
            _sync.Session?.AccountLabel,
            _sync.SelectedProfile?.Name);
        SyncSidebarBadge.Text = modeBadge;
        System.Windows.Automation.AutomationProperties.SetHelpText(
            SyncSidebarBadge,
            $"{modeBadge}. Dados locais em {OuviraVersionInfo.DefaultDataLocationLabel}, preservados ao desinstalar.");
        BtnAboutPrivacy.ToolTip = $"Ouvira Windows {OuviraVersionInfo.Current} · {modeBadge} · Dados locais preservados em {OuviraVersionInfo.DefaultDataLocationLabel}";

        if (!configured)
        {
            SyncStatePill.Text = "● Visitante offline";
            SyncStatePill.Foreground = (System.Windows.Media.Brush)FindResource("TextDim");
            SyncConfigStatusText.Text = _syncConfig.DisabledReason ?? "Integração desativada.";
        }
        else if (!signedIn)
        {
            SyncStatePill.Text = "● Visitante offline";
            SyncStatePill.Foreground = (System.Windows.Media.Brush)FindResource("AccentPrimary");
            SyncConfigStatusText.Text = $"Servidor de testes configurado ({_syncConfig.Url}). Entre para sincronizar ou continue como visitante.";
        }
        else
        {
            SyncStatePill.Text = hasDevice ? "● Vinculado" : "● Conectado";
            SyncStatePill.Foreground = (System.Windows.Media.Brush)FindResource("OkBrush");
            SyncConfigStatusText.Text = $"Conectado ao servidor de testes ({_syncConfig.Url}) · sessão em memória.";
        }

        SyncAccountText.Text = signedIn
            ? $"Conta: {_sync.Session!.AccountLabel} ({_sync.Session.Provider}) · usuário {_sync.Session.UserId.ToString("D")[..8]}..."
            : "Nenhuma conta conectada. Você continua ouvindo localmente como visitante.";

        BtnSyncCheckServer.IsEnabled = configured && !_syncBusy;

        var settings = _sync.AuthSettings;
        var emailAllowed = configured && settings?.EmailEnabled != false;
        SyncEmailBox.IsEnabled = emailAllowed && !_syncBusy;
        SyncPasswordBox.IsEnabled = emailAllowed && !_syncBusy;
        BtnSyncSignInEmail.IsEnabled = emailAllowed && !_syncBusy;

        var googleVisible = configured && _sync.IsGoogleConfirmed;
        var azureVisible = configured && _sync.IsAzureConfirmed;
        BtnSyncGooglePkce.Visibility = googleVisible ? Visibility.Visible : Visibility.Collapsed;
        BtnSyncGooglePkce.IsEnabled = googleVisible && !_syncBusy;
        BtnSyncAzurePkce.Visibility = azureVisible ? Visibility.Visible : Visibility.Collapsed;
        BtnSyncAzurePkce.IsEnabled = azureVisible && !_syncBusy;

        if (!configured)
        {
            SyncDiagnosticText.Text = "Diagnóstico indisponível sem OUVIRA_SUPABASE_URL e OUVIRA_SUPABASE_KEY válidos.";
            SyncProvidersHintText.Text = "Modo visitante offline ativo. Nenhuma chamada de rede é realizada.";
        }
        else if (settings is null)
        {
            SyncProvidersHintText.Text = "Entre com e-mail e senha preexistentes. Google e Microsoft aparecem somente após confirmação no diagnóstico (/auth/v1/settings).";
        }
        else
        {
            var confirmed = new List<string>();
            if (settings.GoogleEnabled) confirmed.Add("Google");
            if (settings.AzureEnabled) confirmed.Add("Microsoft");
            var extPart = confirmed.Count > 0
                ? $"Provedores externos confirmados: {string.Join(", ", confirmed)}."
                : "Nenhum provedor externo confirmado; use e-mail e senha preexistentes.";
            var emailPart = settings.EmailEnabled ? "" : " Login por e-mail desativado no servidor.";
            var signupPart = settings.DisableSignup switch
            {
                true => " Modo privado por convite confirmado.",
                false => " Atenção: cadastro público ativo no servidor.",
                null => "",
            };
            SyncProvidersHintText.Text = $"{extPart}{emailPart}{signupPart}";
        }

        BtnSyncSignOut.IsEnabled = signedIn && !_syncBusy;

        BtnSyncLoadProfiles.IsEnabled = configured && signedIn && !_syncBusy;
        BtnSyncSelectProfile.IsEnabled = configured && signedIn && _sync.Profiles.Count > 0 && !_syncBusy;
        BtnSyncLinkSelectedProfile.IsEnabled = configured && signedIn && hasProfile && !_syncBusy;
        BtnSyncCreateProfile.IsEnabled = configured && signedIn && !_syncBusy;
        BtnSyncLoadDevices.IsEnabled = configured && signedIn && hasProfile && !_syncBusy;
        BtnSyncRevokeDevice.IsEnabled = configured && signedIn && hasProfile && _sync.Devices.Count > 0 && !_syncBusy;

        CloudControls.IsEnabled = canSync;
        BtnSyncPushNew.IsEnabled = canSync;
        BtnSyncPushUpdate.IsEnabled = canSync && _sync.RemoteDocuments.Count > 0;
        BtnSyncPull.IsEnabled = canSync;
        BtnSyncRetryPending.IsEnabled = canSync && _sync.PendingPush is not null;
        BtnSyncDiscardPending.IsEnabled = _sync.PendingPush is not null && !_syncBusy;
        BtnSyncDeleteRemote.IsEnabled = canSync && _sync.RemoteDocuments.Count > 0;

        BtnSyncPreviewRestore.IsEnabled = _sync.RemoteDocuments.Count > 0 && !_syncBusy;
        BtnSyncApplyRestore.IsEnabled = _sync.RemoteDocuments.Count > 0 && !_syncBusy;

        SyncCursorText.Text = $"Cursor: {_sync.Cursor}";

        if (hasProfile && hasDevice)
        {
            SyncProfileStatusText.Text = $"Perfil: {_sync.SelectedProfile!.Name} ({_sync.SelectedProfile.Id.ToString("D")[..8]}...) · Dispositivo vinculado: {_sync.DeviceId!.Value.ToString("D")[..8]}... ({_sync.DeviceLabel})";
        }
        else if (hasProfile)
        {
            SyncProfileStatusText.Text = $"Perfil selecionado: {_sync.SelectedProfile!.Name} ({_sync.SelectedProfile.Id.ToString("D")[..8]}...) · ainda sem vínculo ativo neste Windows.";
        }
        else
        {
            SyncProfileStatusText.Text = signedIn
                ? "Carregue e selecione um perfil pessoal ou crie um novo para vincular este Windows."
                : "Nenhum perfil selecionado.";
        }

        var selectedProfileLine = SyncProfilesList.SelectedItem as string;
        SyncProfilesList.ItemsSource = _sync.Profiles
            .Select(p => $"{p.Id:D} | {p.Name}{(hasProfile && _sync.SelectedProfile!.Id == p.Id ? " (ativo)" : "")}")
            .ToList();
        if (selectedProfileLine is not null)
        {
            var idPrefix = selectedProfileLine.Split(" | ")[0];
            SyncProfilesList.SelectedItem = (SyncProfilesList.ItemsSource as List<string>)?.FirstOrDefault(x => x.StartsWith(idPrefix, StringComparison.Ordinal));
        }

        var deviceLine = SyncDevicesList.SelectedItem as string;
        SyncDevicesList.ItemsSource = _sync.Devices
            .Select(d => $"{d.Id:D} | {d.Label} · {(d.Revoked ? "REVOGADO" : (hasDevice && _sync.DeviceId == d.Id ? "ATIVO (este Windows)" : "ATIVO"))}")
            .ToList();

        if (deviceLine != null && SyncDevicesList.Items.Contains(deviceLine)) SyncDevicesList.SelectedItem = deviceLine;
        var selectedRemoteLine = SyncRemoteDocsList.SelectedItem as string;
        SyncRemoteDocsList.ItemsSource = _sync.RemoteDocuments
            .Where(d => !d.Deleted && d.Body is not null)
            .OrderByDescending(d => d.Seq)
            .Select(d => $"{d.Id:D} | {d.Body!.Name} ({d.Body.Items.Count} faixa(s) · v{d.Version} · seq {d.Seq})")
            .ToList();
        if (selectedRemoteLine is not null)
        {
            var idPrefix = selectedRemoteLine.Split(" | ")[0];
            SyncRemoteDocsList.SelectedItem = (SyncRemoteDocsList.ItemsSource as List<string>)?.FirstOrDefault(x => x.StartsWith(idPrefix, StringComparison.Ordinal));
        }

        if (_sync.PendingPush is not null)
        {
            SyncPendingBanner.Visibility = Visibility.Visible;
            SyncPendingText.Text = $"Envio pendente para reenvio seguro com o mesmo p_op ({_sync.PendingPush.OpId.ToString("D")[..8]}...) · doc {_sync.PendingPush.DocId.ToString("D")[..8]}... · base v{_sync.PendingPush.BaseVersion}.";
        }
        else
        {
            SyncPendingBanner.Visibility = Visibility.Collapsed;
        }

        if (_sync.ActiveConflict is not null)
        {
            SyncConflictBanner.Visibility = Visibility.Visible;
            var remoteInfo = _sync.ActiveConflict.RemoteDocument is not null
                ? $"Versão remota atual: v{_sync.ActiveConflict.RemoteDocument.Version}."
                : "Documento remoto não existe mais.";
            SyncConflictText.Text = $"{_sync.ActiveConflict.Message} {remoteInfo}";
        }
        else
        {
            SyncConflictBanner.Visibility = Visibility.Collapsed;
        }

        // ===== Grupos e seleções compartilhadas (0.2.4) =====
        var hasGroup = _sync.SelectedGroup is not null;
        BtnShareLoadGroups.IsEnabled = canSync;
        BtnShareSelectGroup.IsEnabled = canSync && _sync.Groups.Count > 0;
        BtnShareLoadList.IsEnabled = canSync && hasGroup;
        BtnSharePublish.IsEnabled = canSync && hasGroup;
        BtnShareRetryPending.IsEnabled = canSync && hasGroup && _sync.PendingSharePublish is not null;
        BtnShareDiscardPending.IsEnabled = _sync.PendingSharePublish is not null && !_syncBusy;

        var selectedShareId = SelectedGuidFromList(SyncSharesList);
        var selectedShareSummary = selectedShareId.HasValue
            ? _sync.Shares.FirstOrDefault(s => s.Id == selectedShareId.Value)
            : null;
        BtnSharePreview.IsEnabled = canSync && hasGroup && _sync.Shares.Count > 0;
        BtnSharePlayConfirmed.IsEnabled = canSync && hasGroup && _sync.Shares.Count > 0;
        BtnShareRemove.IsEnabled = canSync && hasGroup && (selectedShareSummary?.CanRemove == true || _sync.Shares.Any(s => s.CanRemove));

        ShareGroupStatusText.Text = hasGroup
            ? $"Grupo ativo: {_sync.SelectedGroup!.Name} ({_sync.SelectedGroup.Id.ToString("D")[..8]}...) · {_sync.SelectedGroup.MemberCount} membro(s)."
            : canSync
                ? "Clique em 'Carregar grupos' e selecione um grupo para ver ou publicar seleções."
                : "Vincule este Windows a um perfil pessoal para acessar grupos.";

        var selectedGroupLine = SyncGroupsList.SelectedItem as string;
        SyncGroupsList.ItemsSource = _sync.Groups
            .Select(g =>
            {
                var active = hasGroup && _sync.SelectedGroup!.Id == g.Id ? " (ativo)" : "";
                var role = string.IsNullOrWhiteSpace(g.Role) ? "" : $" · {g.Role}";
                return $"{g.Id:D} | {g.Name}{active}{role} · {g.MemberCount} membro(s)";
            })
            .ToList();
        if (selectedGroupLine is not null)
        {
            var idPrefix = selectedGroupLine.Split(" | ")[0];
            SyncGroupsList.SelectedItem = (SyncGroupsList.ItemsSource as List<string>)?.FirstOrDefault(x => x.StartsWith(idPrefix, StringComparison.Ordinal));
        }

        var selectedShareLine = SyncSharesList.SelectedItem as string;
        SyncSharesList.ItemsSource = _sync.Shares
            .Select(s =>
            {
                var mine = s.Mine ? " · minha" : "";
                var rem = s.CanRemove ? " · removível" : "";
                return $"{s.Id:D} | {s.Name} ({s.Count} faixa(s){mine}{rem})";
            })
            .ToList();
        if (selectedShareLine is not null)
        {
            var idPrefix = selectedShareLine.Split(" | ")[0];
            SyncSharesList.SelectedItem = (SyncSharesList.ItemsSource as List<string>)?.FirstOrDefault(x => x.StartsWith(idPrefix, StringComparison.Ordinal));
        }

        if (_sync.PendingSharePublish is not null)
        {
            SharePendingBanner.Visibility = Visibility.Visible;
            SharePendingText.Text = $"Publicação pendente para reenvio idempotente (p_id {_sync.PendingSharePublish.ShareId.ToString("D")[..8]}...) · \"{_sync.PendingSharePublish.Name}\".";
        }
        else
        {
            SharePendingBanner.Visibility = Visibility.Collapsed;
        }
        RefreshReplayUi();
    }

    private Guid? SelectedGuidFromList(ListBox list)
    {
        if (list.SelectedItem is not string line || !line.Contains(" | ")) return null;
        return Guid.TryParse(line.Split(" | ")[0].Trim(), out var id) ? id : null;
    }

    private async void CloudCommand_Click(object sender, RoutedEventArgs e)
    {
        if (_syncBusy || sender is not Button { Tag: string action }) return;
        if (SelectedGuidFromList(SyncDevicesList) is not Guid target)
        {
            SetStatus("Selecione o aparelho que deve receber o comando.");
            return;
        }
        await RunSyncActionAsync(async () =>
        {
            var result = await _sync.ControlAsync(target, action);
            SetStatus(result switch {
                "executed" => "Comando executado no outro aparelho.",
                "awaiting_interaction" => "Libere a reprodução no aparelho de destino.",
                "rejected" => "O aparelho recusou o comando.",
                "expired" => "O comando expirou.",
                _ => "O destino ainda não confirmou o comando. Ele expira em 15 segundos."
            });
        });
    }

    private async Task RunSyncActionAsync(Func<Task> action, Action<string>? onError = null)
    {
        _syncBusy = true;
        RefreshSyncUi();
        try
        {
            await action();
        }
        catch (Exception ex)
        {
            var msg = ex is SyncValidationException or SyncTransportException
                ? ex.Message
                : "Não foi possível concluir a operação agora.";
            onError?.Invoke(msg);
            SetStatus($"Sincronização: {msg}");
        }
        finally
        {
            _syncBusy = false;
            RefreshSyncUi();
        }
    }

    private async void BtnSyncCheckServer_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            var settings = await _sync.CheckAuthSettingsAsync();
            SyncDiagnosticText.Text = settings.FormatSummary();
            SetStatus("Diagnóstico do servidor concluído.");
        }, onError: msg =>
        {
            SyncDiagnosticText.Text = $"Falha no diagnóstico: {msg}";
        });
    }

    private async void BtnSyncSignInEmail_Click(object sender, RoutedEventArgs e)
    {
        _connectServer.CancelLogin();
        var email = SyncEmailBox.Text.Trim();
        var password = SyncPasswordBox.Password;
        SyncPasswordBox.Clear();
        await RunSyncActionAsync(async () =>
        {
            var session = await _sync.SignInWithPasswordAsync(email, password);
            _lastRestorePreview = null;
            _lastPreviewDocId = null;
            SyncPreviewList.ItemsSource = null;
            ClearShareUiState();
            try
            {
                await _sync.LoadProfilesAsync();
                SetStatus($"Conta conectada: {session.AccountLabel}. Selecione ou crie um perfil pessoal.");
            }
            catch (Exception ex)
            {
                var detail = ex is SyncValidationException or SyncTransportException
                    ? ex.Message
                    : "falha ao consultar perfis.";
                SetStatus($"Conta conectada ({session.AccountLabel}), mas não foi possível carregar perfis: {detail}");
            }
        });
    }

    private void BtnSyncGooglePkce_Click(object sender, RoutedEventArgs e) => StartPkce("google");
    private void BtnSyncAzurePkce_Click(object sender, RoutedEventArgs e) => StartPkce("azure");

    private void StartPkce(string provider)
    {
        try
        {
            if (!_sync.IsProviderConfirmed(provider))
            {
                SetStatus("Provedor não confirmado pelo servidor. Execute o diagnóstico antes de entrar.");
                return;
            }
            if (!_connectServer.IsRunning || _connectServer.Port != 47822)
            {
                SetStatus("A porta local de entrada está ocupada. Feche a outra instância e abra o Ouvira novamente.");
                return;
            }
            var pkce = _sync.BeginPkceSignIn(provider, _connectServer.BaseUrl + "/auth/callback", requireServerConfirmation: true);
            _connectServer.ExpectLogin(pkce.State, code => Dispatcher.InvokeAsync(async () =>
            {
                if (_sync.ActivePkceRequest != pkce || _syncBusy || _sync.IsSignedIn) return;
                await RunSyncActionAsync(async () =>
                {
                    var session = await _sync.CompletePkceSignInAsync(code, pkce.State);
                    try
                    {
                        await _sync.LoadProfilesAsync();
                        SetStatus("Conta conectada. Selecione ou crie um perfil pessoal.");
                    }
                    catch (Exception ex)
                    {
                        var detail = ex is SyncValidationException or SyncTransportException
                            ? ex.Message
                            : "falha ao consultar perfis.";
                        SetStatus($"Conta conectada ({session.AccountLabel}), mas não foi possível carregar perfis: {detail}");
                    }
                });
            }));
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(pkce.AuthorizationUrl) { UseShellExecute = true });
            SetStatus("Conclua a entrada no navegador em até cinco minutos e volte ao Ouvira.");
        }
        catch
        {
            _connectServer.CancelLogin();
            SetStatus("Não foi possível iniciar a entrada no navegador.");
        }
    }
    private async void BtnSyncSignOut_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            await _sync.SignOutAsync();
            _lastRestorePreview = null;
            _lastPreviewDocId = null;
            SyncPreviewList.ItemsSource = null;
            SyncPreviewSummaryText.Text = "Sessão encerrada. Modo visitante offline ativo.";
            ClearShareUiState("Sessão encerrada. Nenhum metadado de grupo permanece em memória.");
            SetStatus("Sessão encerrada e dados remotos removidos da memória.");
        });
    }

    private async void BtnSyncLoadProfiles_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            var profiles = await _sync.LoadProfilesAsync();
            SetStatus($"{profiles.Count} perfil(is) pessoal(is) carregado(s).");
        });
    }

    private void BtnSyncSelectProfile_Click(object sender, RoutedEventArgs e)
    {
        var id = SelectedGuidFromList(SyncProfilesList);
        if (!id.HasValue)
        {
            SetStatus("Selecione um perfil na lista primeiro.");
            return;
        }
        var profile = _sync.Profiles.FirstOrDefault(p => p.Id == id.Value);
        if (profile is null) return;
        _sync.SelectProfile(profile);
        _lastRestorePreview = null;
        _lastPreviewDocId = null;
        SyncPreviewList.ItemsSource = null;
        SyncPreviewSummaryText.Text = "Perfil trocado. Vincule este Windows e busque atualizações (pull).";
        ClearShareUiState("Perfil trocado. Grupos e seleções anteriores foram limpos.");
        RefreshSyncUi();
        SetStatus($"Perfil \"{profile.Name}\" selecionado. Cursor e fila remota isolados.");
    }

    private async void BtnSyncLinkSelectedProfile_Click(object sender, RoutedEventArgs e)
    {
        var profile = _sync.SelectedProfile;
        if (profile is null)
        {
            SetStatus("Selecione um perfil pessoal antes de vincular este Windows.");
            return;
        }
        await RunSyncActionAsync(async () =>
        {
            var res = await _sync.RegisterNewDeviceLinkAsync(profile.Name, profile.Id, "Windows");
            await _sync.LoadDevicesAsync();
            SetStatus($"Windows vinculado ao perfil \"{res.Profile.Name}\" (novo UUID {res.DeviceId.ToString("D")[..8]}...).");
        });
    }

    private async void BtnSyncCreateProfile_Click(object sender, RoutedEventArgs e)
    {
        var name = SyncNewProfileNameBox.Text.Trim();
        await RunSyncActionAsync(async () =>
        {
            var res = await _sync.RegisterNewDeviceLinkAsync(name, existingProfileId: null, "Windows");
            await _sync.LoadDevicesAsync();
            SetStatus($"Perfil \"{res.Profile.Name}\" criado e vinculado a este Windows.");
        });
    }

    private async void BtnSyncLoadDevices_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            var devices = await _sync.LoadDevicesAsync();
            SetStatus($"{devices.Count} dispositivo(s) listado(s) no perfil.");
        });
    }

    private async void BtnSyncRevokeDevice_Click(object sender, RoutedEventArgs e)
    {
        var id = SelectedGuidFromList(SyncDevicesList);
        if (!id.HasValue)
        {
            SetStatus("Selecione um dispositivo na lista para revogar.");
            return;
        }
        var confirm = MessageBox.Show(
            "Deseja revogar este vínculo? Dispositivos revogados não são reativados; para usar novamente será gerado um novo UUID.",
            "Revogar dispositivo",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.Yes) return;

        await RunSyncActionAsync(async () =>
        {
            var revoked = await _sync.RevokeDeviceAsync(id.Value);
            if (revoked && !_sync.DeviceId.HasValue)
            {
                ClearShareUiState("Dispositivo revogado. Vincule novamente para acessar grupos.");
            }
            SetStatus(revoked
                ? "Dispositivo revogado com sucesso."
                : "O servidor informou que o dispositivo não foi revogado.");
        });
    }

    // ===== Grupos e seleções compartilhadas (docs/contrato-0.2.4.md) =====
    private async void BtnShareLoadGroups_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            var groups = await _sync.LoadGroupsAsync();
            if (_sync.SelectedGroup is null) ClearShareUiState();
            SetStatus($"{groups.Count} grupo(s) acessível(is) carregado(s).");
        }, onError: msg =>
        {
            ClearShareUiState($"Não foi possível carregar grupos: {msg}");
        });
    }

    private void BtnShareSelectGroup_Click(object sender, RoutedEventArgs e)
    {
        var id = SelectedGuidFromList(SyncGroupsList);
        if (!id.HasValue)
        {
            SetStatus("Selecione um grupo na lista primeiro.");
            return;
        }
        var group = _sync.Groups.FirstOrDefault(g => g.Id == id.Value);
        if (group is null) return;
        _sync.SelectGroup(group);
        ClearShareUiState("Grupo selecionado. Clique em 'Carregar seleções do grupo' quando desejar.");
        RefreshSyncUi();
        SetStatus($"Grupo \"{group.Name}\" selecionado.");
    }

    private async void BtnShareLoadList_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            var list = await _sync.LoadSharesAsync();
            if (_lastPreviewShareId.HasValue && list.All(s => s.Id != _lastPreviewShareId.Value))
            {
                ClearShareUiState("Seleção anterior não está mais disponível no grupo.");
            }
            SetStatus($"{list.Count} seleção(ões) compartilhada(s) carregada(s).");
        }, onError: msg =>
        {
            ClearShareUiState($"Falha ao listar seleções: {msg}");
        });
    }

    private async void BtnSharePublish_Click(object sender, RoutedEventArgs e)
    {
        var group = _sync.SelectedGroup;
        if (group is null)
        {
            SetStatus("Selecione um grupo antes de publicar a fila atual.");
            return;
        }

        string name;
        SharedSelectionBody body;
        try
        {
            name = (SyncShareNameBox.Text ?? string.Empty).Trim();
            ShareBodyCodec.ValidateShareName(name);
            body = ShareBodyCodec.BuildFromQueue(_queue.Queue);
        }
        catch (SyncValidationException ex)
        {
            SetStatus($"Publicação bloqueada: {ex.Message}");
            return;
        }

        var confirm = MessageBox.Show(
            $"Publicar \"{name}\" ({body.Items.Count} faixa(s)) no grupo \"{group.Name}\"?\n\n" +
            "Serão enviados SOMENTE metadados revisados (título, artista, álbum e duração).\n" +
            "Nenhum link, endereço, caminho local, ID de arquivo, token ou áudio será enviado.",
            "Confirmar publicação de seleção",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question);
        if (confirm != MessageBoxResult.Yes) return;

        await RunSyncActionAsync(async () =>
        {
            var id = await _sync.PublishQueueShareAsync(name, body);
            SetStatus($"Seleção \"{name}\" publicada (p_id {id.ToString("D")[..8]}...). Clique em 'Carregar seleções do grupo' para atualizar.");
        });
    }

    private async void BtnShareRetryPending_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            var id = await _sync.RetryPendingSharePublishAsync();
            SetStatus($"Reenvio idempotente confirmado (p_id {id.ToString("D")[..8]}...).");
        });
    }

    private void BtnShareDiscardPending_Click(object sender, RoutedEventArgs e)
    {
        _sync.DiscardPendingSharePublish();
        RefreshSyncUi();
        SetStatus("Publicação pendente descartada localmente.");
    }

    private void RenderSharePreview(SharedSelectionPreview preview)
    {
        _lastSharePreview = preview;
        _lastPreviewShareId = preview.Selection.Id;
        _lastPreviewShareBodyJson = ShareBodyCodec.SerializeBody(preview.Selection.Body);

        if (preview.CanApplyCleanly)
        {
            SharePreviewSummaryText.Text =
                $"Prévia completa: {preview.MatchedCount}/{preview.Selection.Body.Items.Count} faixa(s) disponível(is) e autorizada(s) localmente. Clique em 'Revalidar e reproduzir seleção' para confirmar.";
        }
        else
        {
            SharePreviewSummaryText.Text =
                $"BLOQUEADO: {preview.MatchedCount} OK, {preview.UnavailableCount} indisponível(is), {preview.AmbiguousCount} ambígua(s), {preview.UnauthorizedCount} não autorizada(s). A fila atual será preservada.";
        }

        SharePreviewList.ItemsSource = preview.Items
            .Select((m, i) =>
            {
                var tag = m.Status switch
                {
                    "matched" => "OK",
                    "ambiguous" => "AMBÍGUA",
                    "unauthorized" => "NÃO AUTORIZADA",
                    _ => "INDISPONÍVEL",
                };
                return $"{i + 1}. [{tag}] {m.Item.Title} — {m.Item.Artist} ({m.Detail})";
            })
            .ToList();
    }

    private async void BtnSharePreview_Click(object sender, RoutedEventArgs e)
    {
        var shareId = SelectedGuidFromList(SyncSharesList);
        if (!shareId.HasValue)
        {
            SetStatus("Selecione uma seleção compartilhada para pré-visualizar.");
            return;
        }

        await RunSyncActionAsync(async () =>
        {
            var detail = await _sync.GetShareAsync(shareId.Value);
            var preview = ShareBodyCodec.MatchAgainstLibrary(detail, _library, IsTrackAuthorizedLocal);
            RenderSharePreview(preview);
            SetStatus(SharePreviewSummaryText.Text);
        }, onError: msg =>
        {
            ClearShareUiState($"Falha ao consultar seleção: {msg}");
        });
    }

    private async void BtnSharePlayConfirmed_Click(object sender, RoutedEventArgs e)
    {
        var shareId = SelectedGuidFromList(SyncSharesList);
        if (!shareId.HasValue)
        {
            SetStatus("Selecione uma seleção compartilhada antes de reproduzir.");
            return;
        }

        // Revalida sempre no servidor antes de confirmar a substituição da fila.
        SharedSelectionDetail? detail = null;
        var revalidated = false;
        await RunSyncActionAsync(async () =>
        {
            detail = await _sync.GetShareAsync(shareId.Value);
            revalidated = true;
        }, onError: msg =>
        {
            ClearShareUiState($"Revalidação recusada pelo servidor: {msg}");
        });

        if (!revalidated || detail is null) return;

        var freshBodyJson = ShareBodyCodec.SerializeBody(detail.Body);
        var preview = ShareBodyCodec.MatchAgainstLibrary(detail, _library, IsTrackAuthorizedLocal);
        var hadMatchingPreview =
            _lastPreviewShareId == shareId.Value &&
            string.Equals(_lastPreviewShareBodyJson, freshBodyJson, StringComparison.Ordinal);

        RenderSharePreview(preview);

        if (!preview.CanApplyCleanly)
        {
            SetStatus($"Reprodução bloqueada para preservar sua fila atual ({preview.UnavailableCount} indisponível(is), {preview.AmbiguousCount} ambígua(s), {preview.UnauthorizedCount} não autorizada(s)).");
            return;
        }

        if (!hadMatchingPreview)
        {
            SetStatus("Prévia atualizada após revalidação no servidor. Revise os itens e clique novamente em 'Revalidar e reproduzir seleção' para confirmar.");
            return;
        }

        var confirm = MessageBox.Show(
            $"Substituir a fila atual por \"{detail.Name}\" ({preview.MatchedCount} faixa(s) verificada(s) localmente)?\n" +
            "A fila atual será salva em \"Sessões e retomada\" sem gravar metadados do grupo no disco.",
            "Confirmar reprodução da seleção",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question);
        if (confirm != MessageBoxResult.Yes) return;

        var result = _queue.ApplySharedSelection(
            detail,
            _library,
            confirmed: true,
            isAuthorizedLocal: IsTrackAuthorizedLocal,
            saveCurrentLabel: "Antes de reproduzir seleção");
        if (result.Applied)
        {
            LoadCurrent(autoPlay: true, startPositionMs: 0);
            RefreshAllUi();
            SyncConnectState();
        }
        SetStatus(result.Message);
    }

    private async void BtnShareRemove_Click(object sender, RoutedEventArgs e)
    {
        var shareId = SelectedGuidFromList(SyncSharesList);
        if (!shareId.HasValue)
        {
            SetStatus("Selecione uma seleção na lista para remover.");
            return;
        }
        var summary = _sync.Shares.FirstOrDefault(s => s.Id == shareId.Value);
        if (summary is not null && !summary.CanRemove)
        {
            SetStatus("Você não tem permissão para remover esta seleção.");
            return;
        }

        var confirm = MessageBox.Show(
            $"Remover a publicação \"{summary?.Name ?? shareId.Value.ToString()}\" do grupo?\nSeus arquivos de áudio locais não serão excluídos.",
            "Remover seleção compartilhada",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.Yes) return;

        await RunSyncActionAsync(async () =>
        {
            var removed = await _sync.RemoveShareAsync(shareId.Value);
            if (removed && _lastPreviewShareId == shareId.Value)
            {
                ClearShareUiState("Seleção removida do grupo.");
            }
            SetStatus(removed
                ? "Seleção removida do grupo. Nenhum arquivo local foi excluído."
                : "O servidor informou que a seleção não foi removida.");
        });
    }

    private async void BtnSyncPushNew_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            var name = string.IsNullOrWhiteSpace(SyncQueueNameBox.Text) ? "Fila Windows" : SyncQueueNameBox.Text.Trim();
            var doc = SyncQueueCodec.BuildFromQueue(
                _queue.Queue,
                name,
                _queue.CurrentIndex,
                _audio.LoadedPath is not null ? _audio.PositionMs : _queue.PositionMs,
                _queue.Shuffle,
                _queue.Repeat);
            var res = await _sync.PushQueueAsync(doc, docId: null, baseVersion: 0);
            SetStatus(res.Status == "applied"
                ? $"Fila \"{doc.Name}\" enviada (v{res.Document!.Version}). Cursor de pull mantido em {_sync.Cursor}."
                : "Conflito ao enviar fila. Sua fila local foi preservada.");
        });
    }

    private async void BtnSyncPushUpdate_Click(object sender, RoutedEventArgs e)
    {
        var id = SelectedGuidFromList(SyncRemoteDocsList);
        if (!id.HasValue)
        {
            SetStatus("Selecione uma fila remota na lista para atualizar.");
            return;
        }
        var existing = _sync.GetRemoteDocument(id.Value);
        if (existing is null || existing.Deleted || existing.Body is null)
        {
            SetStatus("Fila remota selecionada não está mais disponível.");
            return;
        }

        await RunSyncActionAsync(async () =>
        {
            var name = string.IsNullOrWhiteSpace(SyncQueueNameBox.Text) ? existing.Body.Name : SyncQueueNameBox.Text.Trim();
            var doc = SyncQueueCodec.BuildFromQueue(
                _queue.Queue,
                name,
                _queue.CurrentIndex,
                _audio.LoadedPath is not null ? _audio.PositionMs : _queue.PositionMs,
                _queue.Shuffle,
                _queue.Repeat);
            var res = await _sync.PushQueueAsync(doc, docId: existing.Id, baseVersion: existing.Version);
            SetStatus(res.Status == "applied"
                ? $"Fila \"{doc.Name}\" atualizada para v{res.Document!.Version}. Cursor mantido em {_sync.Cursor}."
                : "Conflito detectado: o servidor tinha uma versão mais recente. Sua fila local foi preservada.");
        });
    }

    private async void BtnSyncPull_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            var received = await _sync.PullAllAsync();
            SetStatus($"Pull concluído: {received.Count} alteração(ões) recebida(s) · cursor em {_sync.Cursor}.");
        });
    }

    private async void BtnSyncRetryPending_Click(object sender, RoutedEventArgs e)
    {
        await RunSyncActionAsync(async () =>
        {
            var res = await _sync.RetryPendingPushAsync();
            SetStatus(res.Status == "applied"
                ? $"Reenvio confirmado com o mesmo p_op (v{res.Document!.Version})."
                : "Reenvio retornou conflito. Sua fila local foi preservada.");
        });
    }

    private void BtnSyncDiscardPending_Click(object sender, RoutedEventArgs e)
    {
        _sync.DiscardPendingPush();
        RefreshSyncUi();
        SetStatus("Envio pendente descartado localmente.");
    }

    private async void BtnSyncDeleteRemote_Click(object sender, RoutedEventArgs e)
    {
        var id = SelectedGuidFromList(SyncRemoteDocsList);
        if (!id.HasValue)
        {
            SetStatus("Selecione uma fila remota para remover.");
            return;
        }
        var existing = _sync.GetRemoteDocument(id.Value);
        if (existing is null) return;

        var confirm = MessageBox.Show(
            $"Enviar tombstone para remover a fila remota \"{existing.Body?.Name ?? existing.Id.ToString()}\"? Sua fila local não será alterada.",
            "Remover fila remota",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.Yes) return;

        await RunSyncActionAsync(async () =>
        {
            var res = await _sync.PushTombstoneAsync(existing.Id, existing.Version);
            SetStatus(res.Status == "applied"
                ? "Tombstone enviado. Sua fila local permaneceu intacta."
                : "Conflito ao remover fila remota. Sua fila local foi preservada.");
        });
    }

    private void BtnSyncDismissConflict_Click(object sender, RoutedEventArgs e)
    {
        _sync.ClearConflict();
        RefreshSyncUi();
    }

    private void BtnSyncPreviewRestore_Click(object sender, RoutedEventArgs e)
    {
        var id = SelectedGuidFromList(SyncRemoteDocsList);
        if (!id.HasValue)
        {
            SetStatus("Selecione uma fila remota para pré-visualizar a restauração.");
            return;
        }
        var remote = _sync.GetRemoteDocument(id.Value);
        if (remote is null || remote.Deleted || remote.Body is null)
        {
            SetStatus("Fila remota indisponível.");
            return;
        }

        var preview = SyncQueueCodec.MatchAgainstLibrary(remote.Body, _library);
        _lastRestorePreview = preview;
        _lastPreviewDocId = remote.Id;

        SyncPreviewSummaryText.Text = preview.CanRestoreCleanly
            ? $"Correspondência completa: {preview.MatchedCount}/{preview.Document.Items.Count} faixa(s) pronta(s) para restaurar com confirmação."
            : $"Atenção: {preview.MatchedCount} encontrada(s), {preview.UnavailableCount} indisponível(is), {preview.AmbiguousCount} ambígua(s). A restauração NÃO sobrescreverá sua fila atual nem itens indisponíveis.";

        SyncPreviewList.ItemsSource = preview.Items
            .Select((m, i) =>
            {
                var tag = m.Status switch
                {
                    "matched" => "OK",
                    "ambiguous" => "AMBÍGUA",
                    _ => "INDISPONÍVEL",
                };
                return $"{i + 1}. [{tag}] {m.Item.Title} — {m.Item.Artist} ({m.Detail})";
            })
            .ToList();
        SetStatus(SyncPreviewSummaryText.Text);
    }

    private void BtnSyncApplyRestore_Click(object sender, RoutedEventArgs e)
    {
        var id = SelectedGuidFromList(SyncRemoteDocsList);
        if (!id.HasValue)
        {
            SetStatus("Selecione uma fila remota antes de restaurar.");
            return;
        }
        var remote = _sync.GetRemoteDocument(id.Value);
        if (remote is null || remote.Deleted || remote.Body is null)
        {
            SetStatus("Fila remota indisponível.");
            return;
        }

        if (_lastPreviewDocId != remote.Id || _lastRestorePreview is null)
        {
            BtnSyncPreviewRestore_Click(sender, e);
        }

        var preview = _lastRestorePreview!;
        if (!preview.CanRestoreCleanly)
        {
            SetStatus($"Restauração bloqueada para preservar sua fila atual e itens indisponíveis ({preview.UnavailableCount} indisponível(is), {preview.AmbiguousCount} ambígua(s)).");
            return;
        }

        var confirm = MessageBox.Show(
            $"Restaurar a fila remota \"{remote.Body.Name}\" ({preview.MatchedCount} ocorrência(s))?\nA fila atual será salva em \"Sessões e retomada\" antes da troca.",
            "Confirmar restauração de fila",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question);
        if (confirm != MessageBoxResult.Yes) return;

        var result = _queue.ApplySyncedQueue(
            remote.Body,
            _library,
            confirmed: true,
            saveCurrentLabel: $"Antes de restaurar \"{remote.Body.Name}\"");
        if (result.Applied)
        {
            LoadCurrent(autoPlay: false, startPositionMs: _queue.PositionMs);
            RefreshAllUi();
            SyncConnectState();
        }
        SetStatus(result.Message);
    }

    // ===== Estatísticas / Replay local (0.2.5) =====
    private ReplayScope ComputeCurrentReplayScope()
    {
        if (!_sync.IsSignedIn || _sync.Session is null)
        {
            return ReplayScope.Guest;
        }
        var profile = _sync.SelectedProfile;
        return ReplayScope.ForAccount(
            _sync.Session.UserId,
            profile?.Id,
            profile?.Name,
            _sync.Session.AccountLabel);
    }

    private void SyncReplayScope()
    {
        var next = ComputeCurrentReplayScope();
        if (!_scopeTransition.TryBegin(next.ScopeKey, out var targetGeneration))
        {
            return;
        }

        var committedKey = _activeReplayScope.ScopeKey;
        string? pendingKey = null;
        try
        {
            SaveLiveQueue();
            StopAudioForQueueChange();
            PersistReplay(force: true);
            PersistLibrarySessions(_activeReplayScope.ScopeKey);
            CancelOfflineWorker();
            _activeReplayScope = next;
            committedKey = next.ScopeKey;
            _libraryScopeGeneration = targetGeneration;
            ChangeLibraryScope(next.ScopeKey);
            _libraryScopeGeneration = targetGeneration;
            _replayTracker.SetScope(next.ScopeKey);
            ClearPendingImportUi();
            _selectedImportPlaylistId = null;
            _selectedImportEntryPosition = -1;
            RefreshOfflineLibraryOverlay();
            LoadAudioQueueScope();
            ResetDjPanel();
            ResetSmartPlaylists();
            RefreshSection(_activeSection);
            RefreshNowPlayingUi();
            ResetConnectivityForScopeChange();
            ResetRecognitionForScopeChange();
            SyncConnectState();
            pendingKey = _scopeTransition.Complete(committedKey);
        }
        catch
        {
            pendingKey = _scopeTransition.Abort();
            throw;
        }
        finally
        {
            if (pendingKey is not null)
            {
                Dispatcher.BeginInvoke(SyncReplayScope);
            }
        }
    }

    private void PersistReplay(bool force)
    {
        if (!_replayDirty) return;
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (!force && now - _lastReplaySave < 5000) return;
        _lastReplaySave = now;
        _replayDirty = false;
        ReplayPersistence.Save(_replay.ExportDocument());
    }

    private void RefreshReplayUi()
    {
        var summary = _replay.BuildSummary(_activeReplayScope.ScopeKey, _replayPeriod, _library);
        ReplayScopeText.Text = $"Escopo ativo: {_activeReplayScope.DisplayLabel}";

        _updatingReplayCheck = true;
        try
        {
            ReplayOptInCheck.IsChecked = summary.OptIn;
        }
        finally
        {
            _updatingReplayCheck = false;
        }

        ReplayOptInBadge.Text = summary.OptIn ? "● Opt-in ativo" : "● Opt-in desligado";
        ReplayOptInBadge.Foreground = (System.Windows.Media.Brush)FindResource(summary.OptIn ? "OkBrush" : "TextDim");

        BtnReplay7d.Style = (Style)FindResource(_replayPeriod == ReplayPeriod.Last7Days ? "PrimaryButton" : "OuviraButton");
        BtnReplay30d.Style = (Style)FindResource(_replayPeriod == ReplayPeriod.Last30Days ? "PrimaryButton" : "OuviraButton");
        BtnReplay365d.Style = (Style)FindResource(_replayPeriod == ReplayPeriod.Annual ? "PrimaryButton" : "OuviraButton");

        ReplayTotalTimeText.Text = TextLogic.MillisText(summary.TotalListenedMs);
        ReplayTotalPlaysText.Text = summary.TotalPlays.ToString();
        ReplayDistinctTracksText.Text = summary.DistinctTracks.ToString();
        ReplayDistinctArtistsText.Text = summary.DistinctArtists.ToString();

        var entryCount = _replay.GetEntryCount(_activeReplayScope.ScopeKey);
        BtnReplayClearScope.IsEnabled = entryCount > 0 || summary.OptIn;

        _lastReplaySuggestion = summary.Suggestion;
        if (summary.Suggestion is not null)
        {
            ReplaySuggestionTitleText.Text = summary.Suggestion.RecordingId is not null
                ? $"{summary.Suggestion.Title} — {summary.Suggestion.Artist}"
                : summary.Suggestion.Title;
            ReplaySuggestionReasonText.Text = summary.Suggestion.Explanation;
            BtnReplayPlaySuggestion.IsEnabled = summary.Suggestion.CanPlayNow;
        }
        else
        {
            ReplaySuggestionTitleText.Text = "Sem sugestão disponível";
            ReplaySuggestionReasonText.Text = "Ouça músicas com o opt-in ativo para receber sugestões locais explicáveis.";
            BtnReplayPlaySuggestion.IsEnabled = false;
        }

        ReplayTopTracksList.ItemsSource = summary.TopTracks.Count > 0
            ? summary.TopTracks.Select(t =>
                $"#{t.Rank} {t.Title} — {t.Artist} · {TextLogic.MillisText(t.ListenedMs)} ({t.PlayCount} reprodução(ões) · {t.SharePercent:0.0}%)").ToList()
            : [summary.OptIn ? "Nenhum registro neste período ainda." : "Ative o opt-in acima para registrar seu tempo real de escuta."];

        ReplayTopArtistsList.ItemsSource = summary.TopArtists.Count > 0
            ? summary.TopArtists.Select(a =>
                $"#{a.Rank} {a.Artist} · {TextLogic.MillisText(a.ListenedMs)} ({a.DistinctTracks} faixa(s) · {a.SharePercent:0.0}%)").ToList()
            : [summary.OptIn ? "Nenhum artista neste período ainda." : "Ative o opt-in acima para acompanhar seus artistas."];
    }

    private void ReplayOptInCheck_Click(object sender, RoutedEventArgs e)
    {
        if (_updatingReplayCheck) return;
        var enabled = ReplayOptInCheck.IsChecked == true;
        _replay.SetOptIn(_activeReplayScope.ScopeKey, enabled);
        SetDjPlan(null);
        ShowSmartPreview(null);
        _replayTracker.OnScopeOrOptInChanged();
        if (enabled && _audio.IsPlaying && _queue.Current is not null)
        {
            var dur = _audio.DurationMs > 0 ? _audio.DurationMs : _queue.Current.DurationMs;
            _replayTracker.BeginTrack(_queue.Current, _audio.PositionMs, isPlaying: true, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), dur);
        }
        _replayDirty = true;
        PersistReplay(force: true);
        RefreshReplayUi();
        SetStatus(enabled
            ? $"Replay opt-in ativado para {_activeReplayScope.DisplayLabel}. Somente tempo real ouvido será contado."
            : $"Replay pausado para {_activeReplayScope.DisplayLabel}. Nenhum novo registro será gravado.");
    }

    private void BtnReplayPeriod_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button btn || btn.Tag is not string tag) return;
        _replayPeriod = tag switch
        {
            "30d" => ReplayPeriod.Last30Days,
            "365d" => ReplayPeriod.Annual,
            _ => ReplayPeriod.Last7Days,
        };
        RefreshReplayUi();
    }

    private void BtnReplayRefresh_Click(object sender, RoutedEventArgs e)
    {
        SyncReplayScope();
        RefreshReplayUi();
        SetStatus("Estatísticas locais atualizadas.");
    }

    private void BtnReplayClearScope_Click(object sender, RoutedEventArgs e)
    {
        var count = _replay.GetEntryCount(_activeReplayScope.ScopeKey);
        var confirm = MessageBox.Show(
            $"Apagar permanentemente {count} registro(s) de estatísticas do escopo \"{_activeReplayScope.DisplayLabel}\"?\n\n" +
            "O opt-in também será desligado neste escopo. Outros perfis e seus arquivos de música não serão afetados.",
            "Confirmar limpeza de estatísticas",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.Yes) return;

        _replay.ClearScope(_activeReplayScope.ScopeKey, resetOptIn: true);
        SetDjPlan(null);
        ShowSmartPreview(null);
        _replayTracker.OnScopeOrOptInChanged();
        _replayDirty = true;
        PersistReplay(force: true);
        RefreshReplayUi();
        SetStatus($"Estatísticas apagadas e opt-in desligado para {_activeReplayScope.DisplayLabel}.");
    }

    private void BtnReplayPlaySuggestion_Click(object sender, RoutedEventArgs e)
    {
        var recId = _lastReplaySuggestion?.RecordingId;
        if (string.IsNullOrEmpty(recId)) return;
        var idx = _library.FindIndex(t => t.RecordingId == recId || ReplaySanitizer.SanitizeRecordingId(t.RecordingId) == recId);
        if (idx < 0)
        {
            SetStatus("A faixa sugerida não está disponível na biblioteca local atual.");
            return;
        }
        _queue.SetQueue(_library, idx);
        LoadCurrent(autoPlay: true);
        SetStatus($"Tocando sugestão local: \"{_library[idx].Title}\".");
    }

    // ===== Integrações e busca (0.2.6) =====
    private void ClearPendingImportUi()
    {
        _pendingCsv = null;
        _pendingImportLists = null;
        _pendingIsBackupRestore = false;
        ImportCsvMappingCard.Visibility = Visibility.Collapsed;
        ImportPreviewCard.Visibility = Visibility.Collapsed;
        ImportPreviewPlaylistBox.Visibility = Visibility.Collapsed;
        ImportPreviewEntriesList.ItemsSource = null;
        ImportPreviewSummaryText.Text = string.Empty;
    }

    private void PersistImports()
    {
        try
        {
            ImportPersistence.Save(_imports.ExportDocument());
        }
        catch (Exception ex)
        {
            SetImportStatus($"Não foi possível salvar playlists importadas: {ex.Message}");
        }
    }

    private void SetImportStatus(string message)
    {
        ImportsActionStatusText.Text = message;
        SetStatus(message);
    }

    private static string MatchStatusLabel(ImportMatchKind kind) => kind switch
    {
        ImportMatchKind.Found => "ENCONTRADA",
        ImportMatchKind.Review => "DÚVIDA",
        ImportMatchKind.Unavailable => "INDISPONÍVEL",
        _ => "AUSENTE",
    };

    private static string FormatImportEntryLine(int position, ImportEntry entry, ImportMatch match)
    {
        var label = entry.Track.Label;
        var artist = string.IsNullOrWhiteSpace(entry.Track.Artist) ? string.Empty : $" — {entry.Track.Artist}";
        var detail = match.Kind switch
        {
            ImportMatchKind.Found when match.Track is not null =>
                entry.Choice is not null
                    ? $"Associada manualmente: {match.Track.Title} · {match.Track.Artist}"
                    : $"Local: {match.Track.Title} · {match.Track.Artist}",
            ImportMatchKind.Review =>
                $"Correspondência incerta ({match.Suggestions?.Count ?? 0} sugestão(ões))",
            ImportMatchKind.Unavailable =>
                "Associação anterior indisponível localmente",
            _ => "Não encontrada na biblioteca local",
        };
        return $"{position + 1}. [{MatchStatusLabel(match.Kind)}] {label}{artist} — {detail}";
    }

    private void RefreshImportsUi()
    {
        _importMatcher = new ImportMatcher(_library);
        var scopeLists = _imports.Load(_activeReplayScope.ScopeKey);
        ImportsScopeBadge.Text = $"Escopo: {_activeReplayScope.DisplayLabel}";
        BtnExportBackup.IsEnabled = scopeLists.Count > 0;
        var intBase = _isCompactNav ? "Integrações" : "Integrações e busca";
        NavIntegrations.Content = scopeLists.Count > 0
            ? $"Integrações ({scopeLists.Count})"
            : intBase;

        _updatingImportsUi = true;
        try
        {
            var prevPlaylistId = _selectedImportPlaylistId;
            if (prevPlaylistId is null || scopeLists.All(p => p.Id != prevPlaylistId))
            {
                _selectedImportPlaylistId = scopeLists.FirstOrDefault()?.Id;
                _selectedImportEntryPosition = -1;
            }

            ImportedPlaylistsList.ItemsSource = scopeLists.Select(p =>
            {
                var plan = _importMatcher.BuildQueuePlan(p, IsTrackAuthorizedLocal);
                return $"{p.Name} ({p.Entries.Count} na lista · {plan.PlayableTracks.Count} local(is) · {plan.SkippedCount} pendente(s))";
            }).ToList();

            var selectedIdx = _selectedImportPlaylistId is null
                ? -1
                : scopeLists.ToList().FindIndex(p => p.Id == _selectedImportPlaylistId);
            ImportedPlaylistsList.SelectedIndex = selectedIdx;

            var selectedPlaylist = selectedIdx >= 0 ? scopeLists[selectedIdx] : null;
            BtnImportRemovePlaylist.IsEnabled = selectedPlaylist is not null;
            ImportAlwaysOfflineCheck.IsEnabled = selectedPlaylist is not null;
            ImportAlwaysOfflineCheck.IsChecked = selectedPlaylist is not null &&
                _offline.IsPlaylistAlwaysOffline(_activeReplayScope.ScopeKey, selectedPlaylist.Id);

            if (selectedPlaylist is null)
            {
                _displayedImportEntryPositions = [];
                ImportedEntriesList.ItemsSource = null;
                ImportPlaylistSummaryText.Text = "Nenhuma playlist importada neste escopo. Importe um arquivo acima.";
                BtnImportPlayMatched.IsEnabled = false;
                BtnImportResetAuto.IsEnabled = false;
                BtnImportAssociate.IsEnabled = false;
                ImportAssocTargetText.Text = "Use a busca abaixo para procurar faixas na biblioteca local (sem acentos).";
            }
            else
            {
                var matches = _importMatcher.MatchAll(selectedPlaylist);
                var plan = _importMatcher.BuildQueuePlan(selectedPlaylist, IsTrackAuthorizedLocal);
                var pendingOnly = ImportPendingOnlyCheck.IsChecked == true;
                _displayedImportEntryPositions = Enumerable.Range(0, selectedPlaylist.Entries.Count)
                    .Where(i => !pendingOnly || plan.SkippedCount == 0 || matches[i].Kind != ImportMatchKind.Found)
                    .ToList();

                ImportPlaylistSummaryText.Text =
                    $"\"{selectedPlaylist.Name}\": {plan.TotalEntries} ocorrência(s) · {plan.PlayableTracks.Count} local(is) válida(s) · {plan.ReviewCount} dúvida(s) · {plan.MissingCount} ausente(s) · {plan.UnavailableCount} indisponível(is).";
                BtnImportPlayMatched.IsEnabled = plan.PlayableTracks.Count > 0;

                ImportedEntriesList.ItemsSource = _displayedImportEntryPositions
                    .Select(pos => FormatImportEntryLine(pos, selectedPlaylist.Entries[pos], matches[pos]))
                    .ToList();

                var dispIdx = _displayedImportEntryPositions.IndexOf(_selectedImportEntryPosition);
                ImportedEntriesList.SelectedIndex = dispIdx;

                if (_selectedImportEntryPosition >= 0 && _selectedImportEntryPosition < selectedPlaylist.Entries.Count)
                {
                    var entry = selectedPlaylist.Entries[_selectedImportEntryPosition];
                    var match = matches[_selectedImportEntryPosition];
                    var detail = string.Join(" · ", new[] { entry.Track.Artist, entry.Track.Album, entry.Track.Reference }
                        .Where(s => !string.IsNullOrWhiteSpace(s)));
                    ImportAssocTargetText.Text =
                        $"Editando ocorrência #{_selectedImportEntryPosition + 1}: {entry.Track.Label}{(detail.Length > 0 ? $" ({detail})" : "")} · Status: {MatchStatusLabel(match.Kind)}";
                    BtnImportResetAuto.IsEnabled = entry.Choice is not null;
                    BtnImportAssociate.IsEnabled = true;
                }
                else
                {
                    ImportAssocTargetText.Text = "Selecione uma ocorrência acima para associar manualmente, ou use a busca abaixo para tocar faixas locais.";
                    BtnImportResetAuto.IsEnabled = false;
                    BtnImportAssociate.IsEnabled = false;
                }
            }

            RefreshImportSearchResults(selectedPlaylist);
            if (_pendingImportLists is { Count: > 0 })
            {
                RefreshImportPreviewCard();
            }
        }
        finally
        {
            _updatingImportsUi = false;
        }
    }

    private void RefreshImportSearchResults(ImportedPlaylist? selectedPlaylist)
    {
        var query = ImportSearchBox.Text;
        IReadOnlyList<LocalTrack>? suggestions = null;

        if (string.IsNullOrWhiteSpace(query) &&
            selectedPlaylist is not null &&
            _selectedImportEntryPosition >= 0 &&
            _selectedImportEntryPosition < selectedPlaylist.Entries.Count)
        {
            var match = _importMatcher.Match(selectedPlaylist.Entries[_selectedImportEntryPosition]);
            if (match.Suggestions is { Count: > 0 }) suggestions = match.Suggestions;
        }

        _importSearchResults = suggestions is not null
            ? suggestions.ToList()
            : _importMatcher.Search(query);

        if (_importSearchResults.Count == 0)
        {
            ImportSearchResultsList.ItemsSource = new[] { "Nenhuma faixa local disponível corresponde a esta busca." };
            BtnImportAssociate.IsEnabled = false;
            return;
        }

        ImportSearchResultsList.ItemsSource = _importSearchResults.Select(t =>
        {
            var sourceBadge = string.Equals(t.SourceKind, StorageSourceKind.Local, StringComparison.OrdinalIgnoreCase)
                ? "Local"
                : StorageSourceKind.ShortLabel(t.SourceKind);
            var dur = t.DurationMs > 0 ? $" · {TextLogic.MillisText(t.DurationMs)}" : string.Empty;
            return $"{t.Title} — {t.Artist} · {t.Album} ({sourceBadge}{dur})";
        }).ToList();

        BtnImportAssociate.IsEnabled =
            selectedPlaylist is not null &&
            _selectedImportEntryPosition >= 0 &&
            _selectedImportEntryPosition < selectedPlaylist.Entries.Count;
    }

    private void PopulateCsvComboBox(ComboBox box, IReadOnlyList<string> columns, int defaultIndex)
    {
        var items = new List<string>(columns.Count + 1) { "Ignorar" };
        for (var i = 0; i < columns.Count; i++)
        {
            items.Add(string.IsNullOrWhiteSpace(columns[i]) ? $"Coluna {i + 1}" : columns[i]);
        }
        box.ItemsSource = items;
        box.SelectedIndex = defaultIndex >= 0 && defaultIndex < columns.Count ? defaultIndex + 1 : 0;
    }

    private void ShowCsvMappingCard(ImportCsv csv)
    {
        ClearPendingImportUi();
        _pendingCsv = csv;
        ImportCsvInfoText.Text =
            $"Playlist \"{csv.Name}\" · {csv.RowCount} linha(s) · {csv.Columns.Count} coluna(s). Confirme ou ajuste o mapeamento antes de ver a prévia.";
        PopulateCsvComboBox(CsvMapTitleBox, csv.Columns, csv.Defaults.GetValueOrDefault(CsvField.Title, -1));
        PopulateCsvComboBox(CsvMapArtistBox, csv.Columns, csv.Defaults.GetValueOrDefault(CsvField.Artist, -1));
        PopulateCsvComboBox(CsvMapAlbumBox, csv.Columns, csv.Defaults.GetValueOrDefault(CsvField.Album, -1));
        PopulateCsvComboBox(CsvMapVideoIdBox, csv.Columns, csv.Defaults.GetValueOrDefault(CsvField.VideoId, -1));
        ImportCsvMappingCard.Visibility = Visibility.Visible;
        SetImportStatus($"CSV carregado ({csv.RowCount} linha(s)). Mapeie as colunas e clique em \"Ver prévia do CSV\".");
    }

    private void ShowImportPreview(List<ImportedPlaylist> lists, bool isBackupRestore)
    {
        _pendingCsv = null;
        ImportCsvMappingCard.Visibility = Visibility.Collapsed;
        _pendingImportLists = lists;
        _pendingIsBackupRestore = isBackupRestore;

        ImportPreviewHeaderText.Text = isBackupRestore
            ? $"Prévia de restauração do backup ({lists.Count} playlist(s))"
            : $"Prévia antes de salvar ({lists.Count} playlist(s))";
        BtnImportConfirm.Content = isBackupRestore
            ? $"Confirmar restauração ({lists.Count} playlist(s))"
            : (lists.Count > 1 ? $"Confirmar e salvar ({lists.Count} playlists)" : "Confirmar e salvar playlist");

        _updatingImportsUi = true;
        try
        {
            ImportPreviewPlaylistBox.ItemsSource = lists.Select((l, i) => $"{i + 1}. {l.Name} ({l.Entries.Count})").ToList();
            ImportPreviewPlaylistBox.SelectedIndex = lists.Count > 0 ? 0 : -1;
            ImportPreviewPlaylistBox.Visibility = lists.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
        }
        finally
        {
            _updatingImportsUi = false;
        }

        ImportPreviewCard.Visibility = Visibility.Visible;
        RefreshImportPreviewCard();
    }

    private void RefreshImportPreviewCard()
    {
        if (_pendingImportLists is null || _pendingImportLists.Count == 0) return;
        var idx = Math.Clamp(ImportPreviewPlaylistBox.SelectedIndex, 0, _pendingImportLists.Count - 1);
        var list = _pendingImportLists[idx];
        var matches = _importMatcher.MatchAll(list);
        var plan = _importMatcher.BuildQueuePlan(list, IsTrackAuthorizedLocal);

        ImportPreviewSummaryText.Text =
            $"\"{list.Name}\" · {plan.TotalEntries} ocorrência(s) (ordem e repetições preservadas): {plan.PlayableTracks.Count} encontrada(s) localmente · {plan.ReviewCount} dúvida(s) · {plan.MissingCount} ausente(s) · {plan.UnavailableCount} indisponível(is). Nada foi salvo ainda.";

        ImportPreviewEntriesList.ItemsSource = list.Entries
            .Select((entry, i) => FormatImportEntryLine(i, entry, matches[i]))
            .ToList();
    }

    private void BtnImportFile_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog
        {
            Title = "Importar playlist (Spotify JSON, YouTube Takeout CSV ou M3U/M3U8 local)",
            Filter = "Playlists suportadas|*.json;*.csv;*.m3u;*.m3u8|Spotify JSON|*.json|YouTube Takeout CSV|*.csv|M3U / M3U8 local|*.m3u;*.m3u8|Todos os arquivos|*.*",
        };
        if (dialog.ShowDialog() != true) return;

        try
        {
            var bytes = PlaylistImportParser.ReadImportFile(dialog.FileName);
            var doc = PlaylistImportParser.ParseImport(Path.GetFileName(dialog.FileName), bytes);
            if (doc.Csv is not null)
            {
                ShowCsvMappingCard(doc.Csv);
                return;
            }
            var drafts = doc.Lists.Select(l => l.ToDraft()).ToList();
            ShowImportPreview(drafts, isBackupRestore: false);
            SetImportStatus($"Prévia pronta: {drafts.Count} playlist(s) e {drafts.Sum(d => d.Entries.Count)} ocorrência(s). Confirme para salvar.");
        }
        catch (ImportFileException ex)
        {
            SetImportStatus($"Importação recusada: {ex.Message}");
        }
        catch (Exception)
        {
            SetImportStatus("Não foi possível ler o arquivo selecionado.");
        }
    }

    private void BtnRestoreBackup_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog
        {
            Title = "Restaurar backup portátil Ouvira (JSON v1)",
            Filter = "Backup Ouvira (JSON)|*.json|Todos os arquivos|*.*",
        };
        if (dialog.ShowDialog() != true) return;

        try
        {
            var bytes = PlaylistImportParser.ReadImportFile(dialog.FileName);
            var restored = ImportBackupCodec.ReadPortable(bytes);
            ShowImportPreview(restored, isBackupRestore: true);
            SetImportStatus($"Backup válido: {restored.Count} playlist(s) prontas na prévia. Confirme para restaurar neste escopo.");
        }
        catch (ImportFileException ex)
        {
            SetImportStatus($"Backup recusado: {ex.Message}");
        }
        catch (Exception)
        {
            SetImportStatus("Não foi possível ler o arquivo de backup.");
        }
    }

    private void BtnExportBackup_Click(object sender, RoutedEventArgs e)
    {
        var lists = _imports.Load(_activeReplayScope.ScopeKey);
        if (lists.Count == 0)
        {
            SetImportStatus("Não há playlists importadas neste escopo para exportar.");
            return;
        }

        var dialog = new SaveFileDialog
        {
            Title = "Exportar backup portátil Ouvira (JSON v1)",
            FileName = "ouvira-playlists-backup-v1.json",
            Filter = "Backup Ouvira (JSON)|*.json",
        };
        if (dialog.ShowDialog() != true) return;

        try
        {
            var json = ImportBackupCodec.WritePortable(lists);
            File.WriteAllText(dialog.FileName, json, new UTF8Encoding(encoderShouldEmitUTF8Identifier: false));
            SetImportStatus($"Backup portátil exportado ({lists.Count} playlist(s), formato ouvira-imported-playlists v1, sem IDs locais nem caminhos).");
        }
        catch (ImportFileException ex)
        {
            SetImportStatus($"Exportação bloqueada: {ex.Message}");
        }
        catch (Exception)
        {
            SetImportStatus("Não foi possível gravar o arquivo de backup.");
        }
    }

    private void BtnCsvBuildPreview_Click(object sender, RoutedEventArgs e)
    {
        if (_pendingCsv is null) return;
        try
        {
            var mapping = new Dictionary<CsvField, int>
            {
                [CsvField.Title] = CsvMapTitleBox.SelectedIndex - 1,
                [CsvField.Artist] = CsvMapArtistBox.SelectedIndex - 1,
                [CsvField.Album] = CsvMapAlbumBox.SelectedIndex - 1,
                [CsvField.VideoId] = CsvMapVideoIdBox.SelectedIndex - 1,
            };
            var list = _pendingCsv.BuildPlaylist(mapping);
            ShowImportPreview([list.ToDraft()], isBackupRestore: false);
            SetImportStatus($"Prévia do CSV pronta: \"{list.Name}\" com {list.Tracks.Count} ocorrência(s).");
        }
        catch (ImportFileException ex)
        {
            SetImportStatus($"Mapeamento inválido: {ex.Message}");
        }
    }

    private void BtnImportCancelPending_Click(object sender, RoutedEventArgs e)
    {
        ClearPendingImportUi();
        SetImportStatus("Prévia cancelada. Nenhuma alteração foi salva.");
    }

    private void ImportPreviewPlaylistBox_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_updatingImportsUi) return;
        RefreshImportPreviewCard();
    }

    private void BtnImportConfirm_Click(object sender, RoutedEventArgs e)
    {
        if (_pendingImportLists is null || _pendingImportLists.Count == 0) return;

        try
        {
            if (_pendingIsBackupRestore)
            {
                var before = _imports.Load(_activeReplayScope.ScopeKey).Count;
                var after = _imports.Restore(_activeReplayScope.ScopeKey, _pendingImportLists);
                PersistImports();
                _selectedImportPlaylistId = after.LastOrDefault()?.Id;
                _selectedImportEntryPosition = -1;
                ClearPendingImportUi();
                RefreshImportsUi();
                NotifyLibraryChangedForOffline();
                var added = after.Count - before;
                SetImportStatus($"Backup restaurado neste escopo: {added} nova(s) playlist(s) adicionada(s) ({after.Count} no total).");
            }
            else
            {
                var before = _imports.Load(_activeReplayScope.ScopeKey).Count;
                string? lastId = null;
                foreach (var list in _pendingImportLists)
                {
                    _imports.Add(_activeReplayScope.ScopeKey, list);
                    lastId = list.Id;
                }
                PersistImports();
                var total = _imports.Load(_activeReplayScope.ScopeKey).Count;
                var added = total - before;
                _selectedImportPlaylistId = lastId;
                _selectedImportEntryPosition = -1;
                ClearPendingImportUi();
                RefreshImportsUi();
                NotifyLibraryChangedForOffline();
                SetImportStatus(added > 0
                    ? $"Confirmado: {added} playlist(s) salva(s) neste escopo de Replay."
                    : "Estas playlists já estavam salvas neste escopo.");
            }
        }
        catch (ImportFileException ex)
        {
            SetImportStatus($"Não foi possível salvar: {ex.Message}");
        }
    }

    private void ImportedPlaylistsList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_updatingImportsUi) return;
        var lists = _imports.Load(_activeReplayScope.ScopeKey);
        var idx = ImportedPlaylistsList.SelectedIndex;
        _selectedImportPlaylistId = idx >= 0 && idx < lists.Count ? lists[idx].Id : null;
        _selectedImportEntryPosition = -1;
        RefreshImportsUi();
    }

    private void ImportedEntriesList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_updatingImportsUi) return;
        var idx = ImportedEntriesList.SelectedIndex;
        _selectedImportEntryPosition = idx >= 0 && idx < _displayedImportEntryPositions.Count
            ? _displayedImportEntryPositions[idx]
            : -1;
        RefreshImportsUi();
    }

    private void ImportPendingOnlyCheck_Click(object sender, RoutedEventArgs e)
    {
        RefreshImportsUi();
    }

    private void BtnImportsRematch_Click(object sender, RoutedEventArgs e)
    {
        RefreshImportsUi();
        NotifyLibraryChangedForOffline();
        SetImportStatus($"Busca refeita contra {_library.Count} faixa(s) da biblioteca local.");
    }

    private void BtnImportRemovePlaylist_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedImportPlaylistId is null) return;
        var lists = _imports.Load(_activeReplayScope.ScopeKey);
        var target = lists.FirstOrDefault(p => p.Id == _selectedImportPlaylistId);
        if (target is null) return;

        var confirm = MessageBox.Show(
            $"Remover a playlist importada \"{target.Name}\" ({target.Entries.Count} ocorrência(s)) deste escopo?\nOs arquivos de música originais nunca são apagados.",
            "Remover playlist importada",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.Yes) return;

        _imports.Remove(_activeReplayScope.ScopeKey, target.Id);
        _offline.SetPlaylistAlwaysOffline(_activeReplayScope.ScopeKey, target.Id, enabled: false);
        PersistImports();
        _selectedImportPlaylistId = null;
        _selectedImportEntryPosition = -1;
        RefreshImportsUi();
        SetImportStatus($"Playlist \"{target.Name}\" removida deste escopo.");
    }

    private void BtnImportPlayMatched_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedImportPlaylistId is null) return;
        var lists = _imports.Load(_activeReplayScope.ScopeKey);
        var target = lists.FirstOrDefault(p => p.Id == _selectedImportPlaylistId);
        if (target is null) return;

        _importMatcher = new ImportMatcher(_library);
        var plan = _importMatcher.BuildQueuePlan(target, IsTrackAuthorizedLocal);
        if (plan.PlayableTracks.Count == 0)
        {
            SetImportStatus("Nenhuma correspondência local válida foi encontrada para tocar.");
            return;
        }

        var skippedNote = plan.SkippedCount > 0
            ? $"\n{plan.SkippedCount} ocorrência(s) pendente(s)/ausente(s)/incerta(s) serão puladas, mas continuarão preservadas na playlist."
            : string.Empty;

        var confirm = MessageBox.Show(
            $"Substituir a fila atual por {plan.PlayableTracks.Count} correspondência(s) local(is) válida(s) de \"{target.Name}\"?{skippedNote}\n\nA fila atual será salva em \"Sessões e retomada\" antes da troca.",
            "Confirmar fila de reprodução",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question);
        if (confirm != MessageBoxResult.Yes) return;

        _queue.SetQueue(plan.PlayableTracks, 0, saveCurrentLabel: "Antes de tocar playlist importada");
        LoadCurrent(autoPlay: true);
        RefreshAllUi();
        SyncConnectState();
        SetImportStatus($"Tocando {plan.PlayableTracks.Count} correspondência(s) local(is) válida(s) ({plan.SkippedCount} pendente(s) preservada(s)).");
    }

    private void ImportSearchBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        if (_updatingImportsUi) return;
        var selectedPlaylist = _selectedImportPlaylistId is null
            ? null
            : _imports.Load(_activeReplayScope.ScopeKey).FirstOrDefault(p => p.Id == _selectedImportPlaylistId);
        RefreshImportSearchResults(selectedPlaylist);
    }

    private void BtnImportClearSearch_Click(object sender, RoutedEventArgs e)
    {
        ImportSearchBox.Text = string.Empty;
    }

    private void BtnImportAssociate_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedImportPlaylistId is null || _selectedImportEntryPosition < 0)
        {
            SetImportStatus("Selecione uma ocorrência da playlist importada antes de associar.");
            return;
        }
        var idx = ImportSearchResultsList.SelectedIndex;
        if (idx < 0 || idx >= _importSearchResults.Count)
        {
            SetImportStatus("Selecione uma faixa nos resultados da busca local.");
            return;
        }

        var chosenTrack = _importSearchResults[idx];
        var choice = ImportMatcher.AsChoice(chosenTrack);
        _imports.Choose(_activeReplayScope.ScopeKey, _selectedImportPlaylistId, _selectedImportEntryPosition, choice);
        PersistImports();
        RefreshImportsUi();
        NotifyLibraryChangedForOffline();
        SetImportStatus($"Ocorrência #{_selectedImportEntryPosition + 1} associada a \"{chosenTrack.Title}\".");
    }

    private void BtnImportResetAuto_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedImportPlaylistId is null || _selectedImportEntryPosition < 0) return;
        _imports.Choose(_activeReplayScope.ScopeKey, _selectedImportPlaylistId, _selectedImportEntryPosition, null);
        PersistImports();
        RefreshImportsUi();
        NotifyLibraryChangedForOffline();
        SetImportStatus($"Ocorrência #{_selectedImportEntryPosition + 1} voltou à busca automática.");
    }

    private void BtnImportPreviewSong_Click(object sender, RoutedEventArgs e)
    {
        var idx = ImportSearchResultsList.SelectedIndex;
        if (idx < 0 || idx >= _importSearchResults.Count)
        {
            SetImportStatus("Selecione uma faixa nos resultados da busca para tocar.");
            return;
        }
        var track = _importSearchResults[idx];
        if (!IsTrackAuthorizedLocal(track))
        {
            SetImportStatus($"\"{track.Title}\" não está disponível localmente para reprodução.");
            return;
        }
        _queue.SetQueue([track], 0, saveCurrentLabel: "Antes de ouvir faixa da busca");
        LoadCurrent(autoPlay: true);
        RefreshAllUi();
        SyncConnectState();
        SetImportStatus($"Tocando faixa local: \"{track.Title}\".");
    }

    // ===== Downloads e Modo Viagem 2.0 (0.3.0) =====
    private void ReleaseManagedAudio()
    {
        if (!OfflinePathGuard.IsStrictlyInsideRoot(_audio.LoadedPath, _offline.GetScopeDirectory(_activeReplayScope.ScopeKey)))
            return;
        _queue.PositionMs = _audio.PositionMs;
        _audio.Unload();
        _replayTracker.ClearTrack();
    }

    private void RefreshOfflineLibraryOverlay()
    {
        var scopeKey = _activeReplayScope.ScopeKey;

        // Remove entradas puramente offline pertencentes a outro escopo ao alternar perfil/conta.
        var removedOffline = false;
        for (var i = _library.Count - 1; i >= 0; i--)
        {
            if (_library[i].IsOfflineOnlyEntry)
            {
                _byRecId.Remove(_library[i].RecordingId);
                _library.RemoveAt(i);
                removedOffline = true;
            }
        }
        if (removedOffline) _librarySearchIndex.Prune(_byRecId.Keys.ToHashSet(StringComparer.Ordinal));

        // Atualiza sinalização de cópia offline para faixas já presentes na biblioteca.
        foreach (var track in _library)
        {
            var copyPath = _offline.TryResolvePlayableCopyPath(scopeKey, track.RecordingId);
            track.HasOfflineCopy = !string.IsNullOrWhiteSpace(copyPath);
            track.OfflineCopyPath = copyPath;
        }

        // Materializa cópias offline válidas cujos arquivos originais desapareceram (ex.: após reinício).
        var existingIds = new HashSet<string>(_library.Select(t => t.RecordingId), StringComparer.Ordinal);
        var fallbacks = _offline.BuildOfflineFallbackTracks(scopeKey, existingIds);
        foreach (var fb in fallbacks)
        {
            fb.MetadataEdit = _libraryState.Edits.GetValueOrDefault(fb.RecordingId);
            _library.Add(fb);
            _byRecId[fb.RecordingId] = fb;
        }
    }

    private void NotifyLibraryChangedForOffline()
    {
        var scopeKey = _activeReplayScope.ScopeKey;
        var scopeLists = _imports.Load(scopeKey);
        var res = _offline.ReconcileAlwaysOffline(scopeKey, scopeLists, _library);
        if (res.Changed)
        {
            SetStatus(res.Message);
            StartOfflineWorkerIfNeeded();
        }
        RefreshDownloadsUi();
    }

    private bool EnsureOfflineConsentWithPrompt(string contextDescription, IReadOnlyList<LocalTrack>? tracksToCopy = null)
    {
        var scopeKey = _activeReplayScope.ScopeKey;
        if (_offline.HasConsent(scopeKey)) return true;

        var disk = _offline.GetDiskSpace(scopeKey);
        var destDir = _offline.GetScopeDirectory(scopeKey);
        long estBytes = 0;
        var countText = "arquivos locais selecionados";
        if (tracksToCopy is not null && tracksToCopy.Count > 0)
        {
            var unique = tracksToCopy.GroupBy(t => t.RecordingId, StringComparer.Ordinal).Select(g => g.First()).ToList();
            foreach (var t in unique)
            {
                if (!string.IsNullOrWhiteSpace(t.FilePath) && File.Exists(t.FilePath) && !_offline.IsCloudOnlyPath(t.FilePath))
                {
                    try { estBytes += new FileInfo(t.FilePath).Length; } catch { }
                }
            }
            countText = $"{unique.Count} faixa(s) (~{OfflinePathGuard.FormatBytesPtBr(estBytes)})";
        }

        var msg =
            $"Autorizar cópia local para o Modo Viagem neste escopo?\n\n" +
            $"• Escopo: {_activeReplayScope.DisplayLabel}\n" +
            $"• Ação: {contextDescription} ({countText})\n" +
            $"• Destino privado: {destDir}\n" +
            $"• Espaço livre utilizável: {OfflinePathGuard.FormatBytesPtBr(disk.UsableBytes)} (margem de segurança: {OfflinePathGuard.FormatBytesPtBr(disk.SafetyMarginBytes)})\n\n" +
            $"Somente arquivos próprios já selecionados localmente serão copiados com verificação SHA-256. Nenhum áudio é baixado da internet e os originais nunca são apagados.";

        var confirm = MessageBox.Show(msg, "Consentimento · Downloads e Modo Viagem 2.0", MessageBoxButton.YesNo, MessageBoxImage.Question);
        if (confirm != MessageBoxResult.Yes) return false;

        _offline.GrantConsent(scopeKey);
        RefreshDownloadsUi();
        return true;
    }

    private void StartOfflineWorkerIfNeeded()
    {
        var scopeKey = _activeReplayScope.ScopeKey;
        if (_offline.IsRunning || !_offline.HasConsent(scopeKey) || _offline.IsQueuePaused(scopeKey)) return;
        var queue = _offline.ListQueueItems(scopeKey);
        if (!queue.Any(q => q.Status == OfflineStatus.Pending)) return;

        _offlineWorkerCts?.Dispose();
        _offlineWorkerCts = new CancellationTokenSource();
        var ct = _offlineWorkerCts.Token;

        _ = Task.Run(async () =>
        {
            try
            {
                await _offline.ProcessQueueAsync(scopeKey, ct);
            }
            finally
            {
                _ = Dispatcher.BeginInvoke(() =>
                {
                    RefreshOfflineLibraryOverlay();
                    RefreshLibraryUi();
                    RefreshDownloadsUi();
                    RefreshImportsUi();
                    RefreshSelectionsUi();
                    RefreshLibraryCenter();
                });
            }
        });
    }

    private void CancelOfflineWorker()
    {
        try { _offlineWorkerCts?.Cancel(); } catch { }
        _offlineWorkerCts?.Dispose();
        _offlineWorkerCts = null;
    }

    private void OnOfflineProgress(OfflineProgressSnapshot snap)
    {
        if (!string.Equals(snap.ScopeKey, _activeReplayScope.ScopeKey, StringComparison.Ordinal)) return;
        _lastOfflineProgressMsg = snap.StatusMessage;
        _lastOfflineProgressPct = snap.CurrentTotalBytes > 0
            ? Math.Clamp(snap.CurrentBytesCopied * 100.0 / snap.CurrentTotalBytes, 0, 100)
            : (snap.IsRunning ? 0 : 100);
        if (_activeSection == "downloads")
        {
            RefreshDownloadsUi();
        }
        else
        {
            UpdateDownloadsNavBadge();
        }
    }

    private void UpdateDownloadsNavBadge()
    {
        var summary = _offline.BuildSummary(_activeReplayScope.ScopeKey, _library);
        var active = summary.PendingCount + summary.CopyingCount;
        var baseLabel = _isCompactNav ? "Downloads" : "Downloads e viagem";
        if (active > 0)
        {
            NavDownloads.Content = $"Downloads ({active} na fila)";
        }
        else if (summary.OfflineReadyCount > 0)
        {
            NavDownloads.Content = $"Downloads ({summary.OfflineReadyCount})";
        }
        else
        {
            NavDownloads.Content = baseLabel;
        }
    }

    private void RefreshDownloadsUi()
    {
        var scopeKey = _activeReplayScope.ScopeKey;
        var summary = _offline.BuildSummary(scopeKey, _library);
        var scopeLists = _imports.Load(scopeKey);
        var playlistStatuses = _offline.BuildPlaylistStatuses(scopeKey, _library, scopeLists);
        var queueItems = _offline.ListQueueItems(scopeKey);
        var copies = _offline.ListCopies(scopeKey, _byRecId);

        _updatingDownloadsUi = true;
        try
        {
            DownloadsScopeText.Text = $"Escopo ativo: {_activeReplayScope.DisplayLabel}";
            DownloadsConsentBadge.Text = summary.ConsentGranted
                ? "● Autorizado neste escopo"
                : "● Consentimento pendente";
            DownloadsConsentBadge.Foreground = (System.Windows.Media.Brush)FindResource(
                summary.ConsentGranted ? "OkBrush" : "TextDim");
            BtnDlGrantConsent.Visibility = summary.ConsentGranted ? Visibility.Collapsed : Visibility.Visible;
            BtnDlRevokeConsent.Visibility = summary.ConsentGranted ? Visibility.Visible : Visibility.Collapsed;

            DlStatReadyText.Text = summary.OfflineReadyCount.ToString();
            DlStatUsedText.Text = OfflinePathGuard.FormatBytesPtBr(summary.ManagedBytes);
            DlStatOrphanOkText.Text = summary.SourceMissingButPlayableCount.ToString();
            DlStatQueueFailText.Text = $"{summary.PendingCount + summary.CopyingCount + summary.PausedCount} / {summary.FailedCount + summary.CloudUnavailableCount}";

            var diskStatus = summary.Disk.HasSufficientSpace ? "OK" : "INSUFICIENTE COM MARGEM";
            DownloadsDiskText.Text =
                $"Espaço livre: {OfflinePathGuard.FormatBytesPtBr(summary.Disk.TotalFreeBytes)} · " +
                $"Margem de segurança: {OfflinePathGuard.FormatBytesPtBr(summary.Disk.SafetyMarginBytes)} · " +
                $"Utilizável: {OfflinePathGuard.FormatBytesPtBr(summary.Disk.UsableBytes)} · " +
                $"Na fila: {OfflinePathGuard.FormatBytesPtBr(summary.Disk.PendingRequiredBytes)} ({diskStatus})";
            if (summary.CorruptOrMissingCopiesCount > 0)
            {
                DownloadsDiskText.Text += $" · Atenção: {summary.CorruptOrMissingCopiesCount} cópia(s) ausente(s)/corrompida(s).";
            }

            DownloadsDirText.Text = $"Pasta privada gerenciada: {_offline.GetScopeDirectory(scopeKey)}";

            var marginBytes = summary.Disk.SafetyMarginBytes;
            foreach (ComboBoxItem item in DlMarginBox.Items)
            {
                if (item.Tag is string tag && long.TryParse(tag, out var val) && val == marginBytes)
                {
                    DlMarginBox.SelectedItem = item;
                    break;
                }
            }

            DownloadsQueueStatePill.Text = summary.IsCopying
                ? "● Copiando..."
                : (summary.QueuePaused ? "● Pausada" : (summary.PendingCount > 0 ? "● Pronta para copiar" : "● Parada"));
            DownloadsQueueStatePill.Foreground = (System.Windows.Media.Brush)FindResource(
                summary.IsCopying ? "OkBrush" : (summary.QueuePaused ? "DangerBrush" : "TextDim"));
            BtnDlPauseResume.Content = summary.QueuePaused ? "Continuar fila" : "Pausar fila";

            DownloadsProgressBar.Value = _lastOfflineProgressPct;
            DownloadsProgressText.Text = _lastOfflineProgressMsg;

            _displayedDlQueue = queueItems;
            DownloadsQueueList.ItemsSource = queueItems.Select(q =>
            {
                var pct = q.SourceSizeBytes > 0 ? Math.Clamp(q.BytesCopied * 100.0 / q.SourceSizeBytes, 0, 100) : 0;
                var sizePart = q.SourceSizeBytes > 0
                    ? $"{OfflinePathGuard.FormatBytesPtBr(q.BytesCopied)} / {OfflinePathGuard.FormatBytesPtBr(q.SourceSizeBytes)} ({pct:0}%)"
                    : "Aguardando arquivo local";
                var attemptPart = q.AttemptCount > 1 ? $" · tentativa {q.AttemptCount}" : "";
                var errPart = string.IsNullOrWhiteSpace(q.ErrorMessage) ? "" : $" — {q.ErrorMessage}";
                return $"[{OfflineStatus.LabelPtBr(q.Status)}] {q.Title} · {sizePart}{attemptPart}{errPart}";
            }).ToList();

            _displayedDlPlaylists = playlistStatuses;
            DownloadsPlaylistsList.ItemsSource = playlistStatuses.Select(p =>
            {
                var flag = p.AlwaysOffline ? "[SEMPRE OFFLINE]" : "[Manual]";
                return $"{flag} {p.PlaylistName} — {p.TotalOccurrences} ocorrência(s) · {p.UniqueMatchedTracks} local(is) · {p.ReadyOffline} pronta(s) · {p.PendingOrActive} na fila · {p.FailedOrCancelled} falha(s) · {p.CloudUnavailable} nuvem · {p.UnmatchedOrDoubt} pendente(s)";
            }).ToList();

            _displayedDlCopies = copies;
            DownloadsCopiesList.ItemsSource = copies.Select(c =>
            {
                var badge = !c.Playable
                    ? "[AUSENTE/CORROMPIDA]"
                    : (c.OriginalAccessible ? "[OK · Original ativo]" : "[OK · Somente cópia offline]");
                var hashShort = c.Record.Sha256.Length >= 8 ? c.Record.Sha256[..8] : c.Record.Sha256;
                var errPart = string.IsNullOrWhiteSpace(c.Record.LastError) ? "" : $" — {c.Record.LastError}";
                return $"{badge} {c.Record.Title} · {c.Record.Artist} · {OfflinePathGuard.FormatBytesPtBr(c.Record.SizeBytes)} · SHA {hashShort}{errPart}";
            }).ToList();

            UpdateDownloadsNavBadge();
        }
        finally
        {
            _updatingDownloadsUi = false;
        }
    }

    private void BtnDownloadSelected_Click(object sender, RoutedEventArgs e)
    {
        if (LibraryList.SelectedItem is not TrackListRow row || !_byRecId.TryGetValue(row.RecordingId, out var track))
        {
            SetStatus("Selecione uma faixa na biblioteca para copiar offline.");
            return;
        }
        if (!EnsureOfflineConsentWithPrompt($"Copiar \"{track.Title}\"", [track])) return;

        var res = _offline.EnqueueTrack(_activeReplayScope.ScopeKey, track, ignoreSuppressed: true);
        _offline.ResumeQueue(_activeReplayScope.ScopeKey);
        StartOfflineWorkerIfNeeded();
        RefreshDownloadsUi();
        SetStatus($"Downloads: {res.Message}");
    }

    private void ImportAlwaysOfflineCheck_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedImportPlaylistId is null) return;
        var enabled = ImportAlwaysOfflineCheck.IsChecked == true;
        TogglePlaylistAlwaysOffline(_selectedImportPlaylistId, enabled);
    }

    private void TogglePlaylistAlwaysOffline(string playlistId, bool enabled)
    {
        var scopeKey = _activeReplayScope.ScopeKey;
        var pl = _imports.Load(scopeKey).FirstOrDefault(p => p.Id == playlistId);
        if (pl is null) return;

        if (enabled && !_offline.HasConsent(scopeKey))
        {
            var matched = new ImportMatcher(_library).MatchAll(pl).Where(m => m.Track is not null).Select(m => m.Track!).ToList();
            if (!EnsureOfflineConsentWithPrompt($"Ativar Sempre offline para \"{pl.Name}\"", matched))
            {
                RefreshImportsUi();
                RefreshDownloadsUi();
                return;
            }
        }

        var recIds = new ImportMatcher(_library).MatchAll(pl).Where(m => m.Track is not null).Select(m => m.Track!.RecordingId).ToList();
        _offline.SetPlaylistAlwaysOffline(scopeKey, playlistId, enabled, clearSuppressedOnEnable: enabled, recordingIdsInPlaylist: recIds);
        if (enabled)
        {
            var recon = _offline.ReconcileAlwaysOffline(scopeKey, _imports.Load(scopeKey), _library);
            StartOfflineWorkerIfNeeded();
            SetStatus($"\"{pl.Name}\" marcada como Sempre offline. {recon.Message}");
            SetImportStatus($"\"{pl.Name}\" marcada como Sempre offline. {recon.Message}");
        }
        else
        {
            SetStatus($"\"{pl.Name}\" desmarcada de Sempre offline. Cópias já prontas permanecem disponíveis até remoção explícita.");
            SetImportStatus($"\"{pl.Name}\" desmarcada de Sempre offline.");
        }
        RefreshImportsUi();
        RefreshDownloadsUi();
    }

    private void BtnDlGrantConsent_Click(object sender, RoutedEventArgs e)
    {
        EnsureOfflineConsentWithPrompt("Autorizar cópias locais gerenciadas", null);
        NotifyLibraryChangedForOffline();
    }

    private void BtnDlRevokeConsent_Click(object sender, RoutedEventArgs e)
    {
        var scopeKey = _activeReplayScope.ScopeKey;
        _offline.RevokeConsentKeepCopies(scopeKey);
        CancelOfflineWorker();
        RefreshDownloadsUi();
        SetStatus("Autorização de novas cópias pausada. Cópias já prontas continuam disponíveis neste escopo.");
    }

    private void DlMarginBox_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_updatingDownloadsUi || _offline is null) return;
        if (DlMarginBox.SelectedItem is ComboBoxItem item && item.Tag is string tag && long.TryParse(tag, out var bytes))
        {
            _offline.SetSafetyMarginBytes(_activeReplayScope.ScopeKey, bytes);
            RefreshDownloadsUi();
            SetStatus($"Margem de segurança de disco ajustada para {OfflinePathGuard.FormatBytesPtBr(bytes)}.");
        }
    }

    private void BtnDlVerifyIntegrity_Click(object sender, RoutedEventArgs e)
    {
        var res = _offline.VerifyCopies(_activeReplayScope.ScopeKey, verifyHashes: true);
        RefreshOfflineLibraryOverlay();
        RefreshLibraryUi();
        RefreshDownloadsUi();
        SetStatus($"Verificação SHA-256: {res.ValidCount}/{res.CheckedCount} válida(s) · {res.MissingCount} ausente(s) · {res.CorruptCount} corrompida(s) · {res.CloudBlockedCount} na nuvem.");
    }

    private void BtnDlRefresh_Click(object sender, RoutedEventArgs e)
    {
        RefreshOfflineLibraryOverlay();
        RefreshLibraryUi();
        RefreshDownloadsUi();
        SetStatus("Resumo de disponibilidade atualizado.");
    }

    private void BtnDlEnqueueLibrary_Click(object sender, RoutedEventArgs e)
    {
        var candidates = _library.Where(t => !t.IsOfflineOnlyEntry).ToList();
        if (candidates.Count == 0)
        {
            SetStatus("Adicione músicas locais antes de copiar para o Modo Viagem.");
            return;
        }
        if (!EnsureOfflineConsentWithPrompt("Copiar toda a biblioteca local selecionada", candidates)) return;

        var res = _offline.EnqueueTracks(_activeReplayScope.ScopeKey, candidates, ignoreSuppressed: true);
        StartOfflineWorkerIfNeeded();
        RefreshDownloadsUi();
        SetStatus($"Downloads: {res.Message}");
    }

    private void BtnDlPauseResume_Click(object sender, RoutedEventArgs e)
    {
        var scopeKey = _activeReplayScope.ScopeKey;
        if (_offline.IsQueuePaused(scopeKey))
        {
            if (!_offline.HasConsent(scopeKey) && !EnsureOfflineConsentWithPrompt("Retomar fila de downloads")) return;
            _offline.ResumeQueue(scopeKey);
            StartOfflineWorkerIfNeeded();
            SetStatus("Fila de downloads retomada.");
        }
        else
        {
            _offline.PauseQueue(scopeKey);
            CancelOfflineWorker();
            SetStatus("Fila de downloads pausada (progresso parcial preservado).");
        }
        RefreshDownloadsUi();
    }

    private void BtnDlRetryAll_Click(object sender, RoutedEventArgs e)
    {
        var scopeKey = _activeReplayScope.ScopeKey;
        var count = _offline.RetryAllFailed(scopeKey);
        if (count > 0)
        {
            if (_offline.HasConsent(scopeKey) && !_offline.IsQueuePaused(scopeKey))
            {
                StartOfflineWorkerIfNeeded();
            }
            SetStatus($"{count} falha(s)/pendência(s) recolocada(s) na fila.");
        }
        else
        {
            SetStatus("Nenhuma falha ou item cancelado para repetir.");
        }
        RefreshDownloadsUi();
    }

    private void BtnDlCancelAll_Click(object sender, RoutedEventArgs e)
    {
        var count = _offline.CancelAllPending(_activeReplayScope.ScopeKey);
        CancelOfflineWorker();
        RefreshDownloadsUi();
        SetStatus(count > 0 ? $"{count} item(ns) cancelado(s) e temporários removidos." : "Nenhum item pendente para cancelar.");
    }

    private void BtnDlClearFinished_Click(object sender, RoutedEventArgs e)
    {
        var removed = _offline.ClearFinishedQueueItems(_activeReplayScope.ScopeKey);
        RefreshDownloadsUi();
        SetStatus(removed > 0 ? $"{removed} item(ns) concluído(s)/cancelado(s) limpo(s) da lista." : "Nada para limpar na fila.");
    }

    private void BtnDlRetrySelected_Click(object sender, RoutedEventArgs e)
    {
        var idx = DownloadsQueueList.SelectedIndex;
        if (idx < 0 || idx >= _displayedDlQueue.Count)
        {
            SetStatus("Selecione um item na fila de downloads.");
            return;
        }
        var item = _displayedDlQueue[idx];
        if (_offline.RetryItem(_activeReplayScope.ScopeKey, item.ItemId))
        {
            StartOfflineWorkerIfNeeded();
            RefreshDownloadsUi();
            SetStatus($"\"{item.Title}\" recolocado na fila.");
        }
        else
        {
            SetStatus("Este item não está em estado de falha/cancelado/nuvem.");
        }
    }

    private void BtnDlCancelSelected_Click(object sender, RoutedEventArgs e)
    {
        var idx = DownloadsQueueList.SelectedIndex;
        if (idx < 0 || idx >= _displayedDlQueue.Count)
        {
            SetStatus("Selecione um item na fila de downloads.");
            return;
        }
        var item = _displayedDlQueue[idx];
        if (_offline.CancelItem(_activeReplayScope.ScopeKey, item.ItemId))
        {
            RefreshDownloadsUi();
            SetStatus($"Cópia de \"{item.Title}\" cancelada.");
        }
        else
        {
            SetStatus("Não foi possível cancelar este item (pode já estar concluído).");
        }
    }

    private void BtnDlReconcilePlaylists_Click(object sender, RoutedEventArgs e)
    {
        _offline.InvalidateReconcileCache(_activeReplayScope.ScopeKey);
        NotifyLibraryChangedForOffline();
    }

    private void BtnDlToggleAlwaysOffline_Click(object sender, RoutedEventArgs e)
    {
        var idx = DownloadsPlaylistsList.SelectedIndex;
        if (idx < 0 || idx >= _displayedDlPlaylists.Count)
        {
            SetStatus("Selecione uma playlist importada na lista.");
            return;
        }
        var plStatus = _displayedDlPlaylists[idx];
        TogglePlaylistAlwaysOffline(plStatus.PlaylistId, !plStatus.AlwaysOffline);
    }

    private void BtnDlPlayCopy_Click(object sender, RoutedEventArgs e)
    {
        var idx = DownloadsCopiesList.SelectedIndex;
        if (idx < 0 || idx >= _displayedDlCopies.Count)
        {
            SetStatus("Selecione uma cópia gerenciada para tocar.");
            return;
        }
        var copy = _displayedDlCopies[idx];
        if (!copy.Playable)
        {
            SetStatus("Esta cópia está ausente ou corrompida. Verifique a integridade ou copie novamente.");
            return;
        }
        if (!_byRecId.TryGetValue(copy.Record.RecordingId, out var track))
        {
            RefreshOfflineLibraryOverlay();
            if (!_byRecId.TryGetValue(copy.Record.RecordingId, out track)) return;
        }
        _queue.SetQueue([track], 0, saveCurrentLabel: "Antes de tocar cópia offline");
        LoadCurrent(autoPlay: true);
        RefreshAllUi();
        SyncConnectState();
        SetStatus($"Tocando cópia offline local: \"{track.Title}\".");
    }

    private void BtnDlRemoveCopy_Click(object sender, RoutedEventArgs e)
    {
        var idx = DownloadsCopiesList.SelectedIndex;
        if (idx < 0 || idx >= _displayedDlCopies.Count)
        {
            SetStatus("Selecione uma cópia gerenciada para remover.");
            return;
        }
        var copy = _displayedDlCopies[idx];
        var confirm = MessageBox.Show(
            $"Remover apenas a cópia offline gerenciada de \"{copy.Record.Title}\" ({OfflinePathGuard.FormatBytesPtBr(copy.Record.SizeBytes)}) neste escopo?\n\nO arquivo original nunca será apagado. Se pertencer a uma playlist 'Sempre offline', ela não será re-copiada automaticamente até você reativá-la ou clicar em 'Baixar offline'.",
            "Remover cópia gerenciada",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.Yes) return;

        if (_queue.Current?.RecordingId == copy.Record.RecordingId) ReleaseManagedAudio();
        var res = _offline.RemoveManagedCopy(_activeReplayScope.ScopeKey, copy.Record.RecordingId, suppressForAutoUpdate: true);
        RefreshOfflineLibraryOverlay();
        RefreshAllUi();
        SyncConnectState();
        SetStatus(res.Message);
    }

    private void BtnDlRemoveAllCopies_Click(object sender, RoutedEventArgs e)
    {
        var summary = _offline.BuildSummary(_activeReplayScope.ScopeKey, _library);
        if (summary.OfflineReadyCount == 0 && summary.CorruptOrMissingCopiesCount == 0)
        {
            SetStatus("Nenhuma cópia gerenciada para remover neste escopo.");
            return;
        }
        var confirm = MessageBox.Show(
            $"Remover TODAS as cópias offline gerenciadas ({OfflinePathGuard.FormatBytesPtBr(summary.ManagedBytes)}) do escopo \"{_activeReplayScope.DisplayLabel}\"?\n\nNenhum arquivo original será apagado.",
            "Remover todas as cópias gerenciadas",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.Yes) return;

        ReleaseManagedAudio();
        var res = _offline.RemoveAllManagedCopies(_activeReplayScope.ScopeKey, suppressForAutoUpdate: true);
        RefreshOfflineLibraryOverlay();
        RefreshAllUi();
        SyncConnectState();
        SetStatus(res.Message);
    }

    private async void Window_Closing(object? sender, CancelEventArgs e)
    {
        _closingAudioQueueCenter = true;
        _connectServer.CancelLogin();
        _tickTimer.Stop();
        if (_audio.IsPlaying && _audio.LoadedPath is not null)
        {
            if (_replayTracker.OnPause(_audio.PositionMs, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()) > 0)
            {
                _replayDirty = true;
            }
        }
        PersistState(force: true);
        PersistReplay(force: true);
        if (_djDirty) SaveDjChanges("");
        if (_smartDirty) SelectionPersistence.TrySave(SmartStateFile, _smartPlaylists.ExportDocument());
        CancelOfflineWorker();
        OfflinePersistence.Save(_offline.ExportDocument());
        if (_sync.IsSignedIn)
        {
            using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(400));
            try { await _sync.SignOutAsync(cts.Token); } catch { }
        }
        _audio.Dispose();
        _http.Dispose();
        _syncHttp.Dispose();
        ShutdownRecognition();
        await ShutdownConnectivityAsync();
        await _connectServer.DisposeAsync();
    }
}
