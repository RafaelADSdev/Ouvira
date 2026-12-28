using System.IO;
using System.Windows;
using System.Windows.Automation.Peers;
using System.Windows.Media.Imaging;
using Microsoft.Win32;
using Ouvira.Windows.Core;
using Ouvira.Windows.Services;

namespace Ouvira.Windows;

public partial class MainWindow
{
    private sealed record LibraryTrackRow(string Id, string Label);
    private sealed record LibraryCollectionRow(LibraryCollection Collection, string Label);
    private sealed record LibraryScopeStamp(string Key, int Generation);
    private sealed record PendingLibraryRestore(LibraryScopeStamp Scope, LibraryBackup Backup, LibraryRestorePlan Plan);

    private readonly Dictionary<string, LibraryScopeState> _libraryStates = new(StringComparer.Ordinal);
    private readonly HashSet<string> _unsavedLibraryScopes = new(StringComparer.Ordinal);
    private readonly Dictionary<string, LocalTrack> _duplicateSources = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<string, BitmapSource?> _coverCache = new(StringComparer.Ordinal);
    private LibraryScopeState _libraryState = new();
    private HashSet<string> _favorites => _libraryState.Favorites;
    private int _libraryScopeGeneration;
    private bool _refreshingLibraryCenter;
    private PendingLibraryRestore? _pendingLibraryRestore;

    private void InitializeLibraryCenter()
    {
        var view = LibraryCenterView;
        view.TrackSearch.TextChanged += (_, _) => RefreshLibraryTrackList();
        view.Tracks.SelectionChanged += (_, _) => { if (!_refreshingLibraryCenter) ShowLibraryTrackEditor(); };
        view.SaveEdit.Click += (_, _) => UpdateLibraryMetadata(reset: false);
        view.ResetEdit.Click += (_, _) => UpdateLibraryMetadata(reset: true);
        view.ChooseCover.Click += (_, _) => ChooseLibraryCover();
        view.RemoveCover.Click += (_, _) => RemoveLibraryCover();
        view.ExportBackup.Click += (_, _) => ExportLibraryBackup();
        view.OpenBackup.Click += (_, _) => OpenLibraryBackup();
        view.ConfirmRestore.Click += (_, _) => ConfirmLibraryRestore();
        view.CancelRestore.Click += (_, _) => ClearLibraryRestore();
        view.ReviewDuplicates.Click += (_, _) => ReviewLibraryDuplicates();
        view.Collections.SelectionChanged += (_, _) => ShowLibraryCollection();
        view.OpenCollection.Click += (_, _) => OpenLibraryCollection();
        view.RemoveCollection.Click += (_, _) => RemoveLibraryCollection();
    }

    private LibraryScopeStamp CaptureLibraryScope() => new(_activeReplayScope.ScopeKey, _libraryScopeGeneration);

    private bool ValidateLibraryScope(LibraryScopeStamp scope)
    {
        if (scope.Generation == _libraryScopeGeneration && IsSelectionScopeActive(scope.Key)) return true;
        SetLibraryStatus("O perfil mudou. Abra a operação novamente no perfil atual.");
        return false;
    }

    private void LoadLibraryScope(string key, PlayerCheckpoint? legacy = null)
    {
        if (!_libraryStates.TryGetValue(key, out var state))
        {
            state = SelectionPersistence.Load<LibraryScopeState>(LibraryFiles.StateName(key));
            if (state is null)
            {
                state = new LibraryScopeState();
                if (key == ReplayScope.GuestScopeKey && legacy is not null)
                {
                    state.Favorites.UnionWith(legacy.FavoriteIds);
                    state.SavedSessions = [.. legacy.SavedSessions];
                    _unsavedLibraryScopes.Add(key);
                }
            }
            _libraryStates[key] = state;
        }
        _libraryState = state;
        _queue.SetSavedSessions(state.SavedSessions);
    }

    private void PersistLibrarySessions(string key)
    {
        if (!_libraryState.SavedSessions.SequenceEqual(_queue.SavedSessions))
        {
            _libraryState.SavedSessions = [.. _queue.SavedSessions];
            _unsavedLibraryScopes.Add(key);
        }
        if (_unsavedLibraryScopes.Contains(key) && SelectionPersistence.TrySave(LibraryFiles.StateName(key), _libraryState))
            _unsavedLibraryScopes.Remove(key);
    }

    private void ChangeLibraryScope(string key)
    {
        _libraryScopeGeneration++;
        LoadLibraryScope(key);
        _coverCache.Clear();
        ClearLibraryRestore();
        LibraryCenterView.Tracks.SelectedIndex = -1;
        LibraryCenterView.TrackSearch.Clear();
        LibraryCenterView.Collections.SelectedIndex = -1;
        LibraryCenterView.Duplicates.ItemsSource = null;
        SetLibraryStatus(string.Empty);
        ApplyLibraryMetadata();
    }

    private bool SaveLibraryChange(LibraryScopeStamp scope, LibraryScopeState next)
    {
        if (!ValidateLibraryScope(scope)) return false;
        next.SavedSessions = [.. _queue.SavedSessions];
        if (!SelectionPersistence.TrySave(LibraryFiles.StateName(scope.Key), next))
        {
            SetLibraryStatus("Não foi possível gravar a biblioteca. As alterações ainda não foram aplicadas.");
            return false;
        }
        _libraryStates[scope.Key] = _libraryState = next;
        _unsavedLibraryScopes.Remove(scope.Key);
        ApplyLibraryMetadata();
        return true;
    }

    private void ApplyLibraryMetadata()
    {
        foreach (var track in _library)
            track.MetadataEdit = _libraryState.Edits.GetValueOrDefault(track.RecordingId);
    }

    private void SetLibraryStatus(string message)
    {
        var status = LibraryCenterView.Status;
        status.Text = message;
        if (_activeSection != "library-center") return;
        var peer = UIElementAutomationPeer.FromElement(status) ?? UIElementAutomationPeer.CreatePeerForElement(status);
        peer?.RaiseAutomationEvent(AutomationEvents.LiveRegionChanged);
    }

    private void RefreshLibraryCenter()
    {
        if (_activeSection != "library-center") return;
        LibraryCenterView.ScopeText.Text = _activeReplayScope.DisplayLabel;
        RefreshLibraryTrackList();
        var list = LibraryCenterView.Collections;
        var selected = (list.SelectedItem as LibraryCollectionRow)?.Collection.Id;
        var rows = _libraryState.Collections.Select(c => new LibraryCollectionRow(c,
            $"{(c.Current.HasValue ? "Sessão" : "Playlist")} · {c.Name} · {c.RecordingIds.Length} faixa(s)")).ToArray();
        list.ItemsSource = rows;
        list.SelectedItem = rows.FirstOrDefault(row => row.Collection.Id == selected);
        ShowLibraryCollection();
    }

    private void RefreshLibraryTrackList()
    {
        if (_activeSection != "library-center") return;
        var view = LibraryCenterView;
        var selected = (view.Tracks.SelectedItem as LibraryTrackRow)?.Id;
        var search = LibraryBackupCodec.Normalize(view.TrackSearch.Text);
        var rows = _library.Where(t => search.Length == 0 ||
                LibraryBackupCodec.Normalize($"{t.Title} {t.Artist} {t.Album} {t.OriginalMetadata.Title}").Contains(search, StringComparison.Ordinal))
            .OrderBy(t => t.Title, StringComparer.CurrentCultureIgnoreCase)
            .Select(t => new LibraryTrackRow(t.RecordingId, $"{t.Title} — {t.Artist} · {t.Album}")).ToArray();
        _refreshingLibraryCenter = true;
        view.Tracks.ItemsSource = rows;
        view.Tracks.SelectedItem = rows.FirstOrDefault(row => row.Id == selected);
        _refreshingLibraryCenter = false;
        if (view.Tracks.SelectedItem is null || !view.TrackEditor.IsEnabled) ShowLibraryTrackEditor();
    }

    private LocalTrack? SelectedLibraryTrack() => LibraryCenterView.Tracks.SelectedItem is LibraryTrackRow row
        ? _byRecId.GetValueOrDefault(row.Id) : null;

    private void ShowLibraryTrackEditor()
    {
        var view = LibraryCenterView;
        var track = SelectedLibraryTrack();
        view.TrackEditor.IsEnabled = track is not null;
        var original = track?.OriginalMetadata;
        view.OriginalText.Text = original is null ? "Selecione uma faixa para editar." : $"Original · {original.Title} — {original.Artist} · {original.Album}";
        view.TrackTitle.Text = track?.Title ?? "";
        view.TrackArtist.Text = track?.Artist ?? "";
        view.TrackAlbum.Text = track?.Album ?? "";
        view.ResetEdit.IsEnabled = track?.MetadataEdit is not null;
        var cover = GetLibraryCover(track?.RecordingId);
        view.CoverPreview.Source = cover;
        view.CoverPreview.Visibility = cover is null ? Visibility.Collapsed : Visibility.Visible;
        view.RemoveCover.IsEnabled = cover is not null;
    }

    private void UpdateLibraryMetadata(bool reset)
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope) || SelectedLibraryTrack() is not { } track) return;
        var next = _libraryState.Copy();
        try
        {
            if (reset) next.Edits.Remove(track.RecordingId);
            else
            {
                var view = LibraryCenterView;
                var edit = LibraryBackupCodec.ValidateMetadata(new(view.TrackTitle.Text, view.TrackArtist.Text, view.TrackAlbum.Text));
                if (edit == track.OriginalMetadata) next.Edits.Remove(track.RecordingId);
                else next.Edits[track.RecordingId] = edit;
            }
            if (!SaveLibraryChange(scope, next)) return;
            RefreshAllUi();
            ShowLibraryTrackEditor();
            SetLibraryStatus(reset ? "Metadados originais restaurados." : "Metadados salvos neste perfil.");
        }
        catch (LibraryBackupException error) { SetLibraryStatus(error.Message); }
    }

    private BitmapSource? GetLibraryCover(string? id)
    {
        if (id is null || !_byRecId.ContainsKey(id)) return null;
        if (_coverCache.TryGetValue(id, out var source)) return source;
        if (_coverCache.Count >= 24) _coverCache.Clear();
        return _coverCache[id] = LibraryFiles.LoadCover(_activeReplayScope.ScopeKey, id);
    }

    private void ChooseLibraryCover()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope) || SelectedLibraryTrack() is not { } track) return;
        var dialog = new OpenFileDialog { Title = "Escolher capa da faixa", Filter = "Imagem PNG ou JPEG|*.png;*.jpg;*.jpeg", CheckFileExists = true };
        if (dialog.ShowDialog(this) != true || !ValidateLibraryScope(scope) || SelectedLibraryTrack()?.RecordingId != track.RecordingId) return;
        try
        {
            var cover = LibraryFiles.ReadCoverSelection(dialog.FileName);
            LibraryFiles.SaveCover(scope.Key, track.RecordingId, cover);
            _coverCache[track.RecordingId] = cover;
            ShowLibraryTrackEditor();
            RefreshNowPlayingUi();
            SetLibraryStatus("Capa salva neste perfil.");
        }
        catch (LibraryBackupException error) { SetLibraryStatus(error.Message); }
        catch (Exception error) when (LibraryFiles.IsFileError(error)) { SetLibraryStatus("Não foi possível validar ou salvar a imagem PNG ou JPEG."); }
    }

    private void RemoveLibraryCover()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope) || SelectedLibraryTrack() is not { } track) return;
        try
        {
            LibraryFiles.RemoveCover(scope.Key, track.RecordingId);
            _coverCache.Remove(track.RecordingId);
            ShowLibraryTrackEditor();
            RefreshNowPlayingUi();
            SetLibraryStatus("Capa personalizada removida.");
        }
        catch (Exception error) when (LibraryFiles.IsFileError(error)) { SetLibraryStatus("Não foi possível remover a capa personalizada."); }
    }

    private static bool HasLocalLibraryOriginal(LocalTrack track) =>
        !track.IsOfflineOnlyEntry && track.SourceKind != StorageSourceKind.Nas && LibraryFiles.IsLocalFile(track.FilePath, track.RecordingId);

    private bool CanUseLibraryTrack(LocalTrack track)
    {
        if (HasLocalLibraryOriginal(track)) return true;
        if (track.SourceKind != StorageSourceKind.Nas && track.FilePath is { } original && LibraryFiles.IsHiddenLocalFile(original)) return false;
        return HasManagedCopy(track);
    }

    private LocalTrack[] AuthorizedLibraryTracks() => _library.Where(CanUseLibraryTrack).ToArray();

    private IEnumerable<LibraryCollection> ExistingLibraryCollections(string key, LocalTrack[] tracks)
    {
        var available = tracks.Select(t => t.RecordingId).ToHashSet(StringComparer.Ordinal);
        var matcher = new ImportMatcher(tracks, isAvailable: t => available.Contains(t.RecordingId));
        foreach (var list in _imports.Load(key))
        {
            var items = matcher.MatchAll(list).Select(m => m.Kind == ImportMatchKind.Found ? m.Track?.RecordingId : null).ToArray();
            yield return new(list.Id, list.Name, items.All(i => i is not null) ? items.Select(i => i!).ToArray() : []);
        }
        foreach (var rule in _smartPlaylists.List(key))
        {
            var preview = _smartPlaylists.EvaluatePreview(key, rule, tracks, _favorites, _replay, HasManagedCopy,
                t => available.Contains(t.RecordingId));
            yield return new(rule.Id, rule.Name, preview.Items.Where(i => i.IsPlayable).Select(i => i.Track.RecordingId).ToArray());
        }
        foreach (var session in _queue.SavedSessions)
        {
            var allowed = session.Queue.All(o => o.ManagedCopyScopeKey is null || o.ManagedCopyScopeKey == key);
            yield return new(session.SnapshotId, session.Label, allowed ? session.Queue.Select(o => o.RecordingId).ToArray() : [],
                session.CurrentIndex, session.PositionMs);
        }
    }

    private void ExportLibraryBackup()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope)) return;
        var dialog = new SaveFileDialog { Title = "Exportar backup da biblioteca", Filter = "Backup Ouvira (*.json)|*.json",
            FileName = "Ouvira-biblioteca.json", DefaultExt = ".json", AddExtension = true };
        if (dialog.ShowDialog(this) != true || !ValidateLibraryScope(scope)) return;
        try
        {
            var authorized = AuthorizedLibraryTracks();
            var tracks = new List<LibraryBackupTrack>();
            var indices = new Dictionary<string, int>(StringComparer.Ordinal);
            foreach (var t in authorized)
            {
                var original = t.OriginalMetadata;
                if (!LibraryBackupCodec.IsPortableMetadata(original)) continue;
                original = LibraryBackupCodec.ValidateMetadata(original);
                indices.Add(t.RecordingId, tracks.Count);
                tracks.Add(new(original.Title, original.Artist, original.Album, t.DurationMs,
                    _favorites.Contains(t.RecordingId), t.MetadataEdit));
            }

            var playlists = new List<LibraryBackupPlaylist>();
            var sessions = new List<LibraryBackupSession>();
            var skippedCollections = 0;
            foreach (var collection in ExistingLibraryCollections(scope.Key, authorized).Concat(_libraryState.Collections))
            {
                if (collection.RecordingIds.Length == 0 || collection.RecordingIds.Any(id => !indices.ContainsKey(id)))
                {
                    skippedCollections++;
                    continue;
                }
                var items = collection.RecordingIds.Select(id => indices[id]).ToArray();
                if (collection.Current is { } current)
                    sessions.Add(new(LibraryBackupCodec.ValidateName(collection.Name), items, current, collection.PositionMs));
                else playlists.Add(new(LibraryBackupCodec.ValidateName(collection.Name), items));
            }

            var bytes = LibraryBackupCodec.Encode(new([.. tracks], [.. playlists], [.. sessions]));
            LibraryFiles.WriteBackup(dialog.FileName, bytes);
            SetLibraryStatus($"Backup salvo com {tracks.Count} faixa(s), {playlists.Count} playlist(s) e {sessions.Count} sessão(ões). " +
                $"Fora do backup: {_library.Count - tracks.Count} faixa(s) indisponível(is) ou com metadados privados e {skippedCollections} coleção(ões) vazia(s) ou incompleta(s).");
        }
        catch (LibraryBackupException error) { SetLibraryStatus(error.Message); }
        catch (Exception error) when (LibraryFiles.IsFileError(error)) { SetLibraryStatus("Não foi possível salvar o backup no destino escolhido."); }
    }

    private void OpenLibraryBackup()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope)) return;
        var dialog = new OpenFileDialog { Title = "Selecionar backup da biblioteca", Filter = "Backup Ouvira (*.json)|*.json", CheckFileExists = true };
        if (dialog.ShowDialog(this) != true || !ValidateLibraryScope(scope)) return;
        ClearLibraryRestore();
        try
        {
            var backup = LibraryBackupCodec.Decode(LibraryFiles.ReadBackup(dialog.FileName));
            ShowLibraryRestore(new(scope, backup, BuildLibraryRestore(scope.Key, backup)));
            LibraryCenterView.BackupReview.Focus();
            SetLibraryStatus("Prévia pronta. Confira os detalhes antes de confirmar.");
        }
        catch (LibraryBackupException error) { SetLibraryStatus(error.Message); }
        catch (Exception error) when (LibraryFiles.IsFileError(error)) { SetLibraryStatus("Não foi possível abrir o JSON escolhido."); }
    }

    private LibraryRestorePlan BuildLibraryRestore(string key, LibraryBackup backup)
    {
        var tracks = AuthorizedLibraryTracks();
        return LibraryRestore.Preview(backup, tracks, _libraryState, ExistingLibraryCollections(key, tracks));
    }

    private void ShowLibraryRestore(PendingLibraryRestore pending)
    {
        _pendingLibraryRestore = pending;
        var view = LibraryCenterView;
        var plan = pending.Plan;
        var missing = plan.Tracks.Count(t => t.Match == LibraryMatchKind.Missing);
        var ambiguous = plan.Tracks.Count(t => t.Match == LibraryMatchKind.Ambiguous);
        var conflicts = plan.Tracks.Count(t => t.EditConflict);
        view.BackupSummary.Text = $"{plan.Tracks.Length - missing - ambiguous} correspondência(s), {missing} ausente(s), {ambiguous} ambígua(s), " +
            $"{conflicts} conflito(s) de edição. A aplicar: {plan.Tracks.Count(t => t.AddFavorite)} favorita(s), " +
            $"{plan.Tracks.Count(t => t.AddEdit is not null)} edição(ões) e {plan.Collections.Count(c => c.Action == LibraryCollectionAction.Create)} coleção(ões).";
        var trackRows = plan.Tracks.Select((review, i) =>
        {
            var entry = pending.Backup.Tracks[i];
            var label = review.Match switch
            {
                LibraryMatchKind.Missing => "Ausente ou sem metadados suficientes",
                LibraryMatchKind.Ambiguous => "Correspondência ambígua",
                _ when review.EditConflict => "Conflito de edição · a edição do perfil será mantida",
                _ => "Correspondência única",
            };
            var duration = entry.DurationMs > 0 ? TextLogic.MillisText(entry.DurationMs) : "duração desconhecida";
            var favorite = review.AddFavorite ? " · adicionar às favoritas" : "";
            var edit = review.AddEdit is { } change ? $" · editar para {change.Title} — {change.Artist} · {change.Album}" : "";
            return $"{entry.Title} — {entry.Artist} · {entry.Album} · {duration} · {label}{favorite}{edit}";
        });
        var collections = plan.Collections.Select(c =>
        {
            var action = c.Action switch
            {
                LibraryCollectionAction.Incomplete => "incompleta · será ignorada",
                LibraryCollectionAction.AlreadyExists => $"já existe como {c.ResultName}",
                _ => $"será criada como {c.ResultName}",
            };
            return $"{(c.IsSession ? "Sessão" : "Playlist")} {c.Name} · {action}";
        });
        view.BackupReview.ItemsSource = collections.Concat(trackRows).ToArray();
        view.BackupReview.Visibility = Visibility.Visible;
        view.BackupActions.Visibility = Visibility.Visible;
        view.ConfirmRestore.IsEnabled = plan.HasChanges;
    }

    private void ClearLibraryRestore()
    {
        _pendingLibraryRestore = null;
        var view = LibraryCenterView;
        view.BackupSummary.Text = "Escolha um arquivo para ver a prévia da restauração.";
        view.BackupReview.ItemsSource = null;
        view.BackupReview.Visibility = Visibility.Collapsed;
        view.BackupActions.Visibility = Visibility.Collapsed;
    }

    private void ConfirmLibraryRestore()
    {
        if (_pendingLibraryRestore is not { } pending || !ValidateLibraryScope(pending.Scope)) return;
        var fresh = BuildLibraryRestore(pending.Scope.Key, pending.Backup);
        if (!fresh.AgreesWith(pending.Plan))
        {
            ShowLibraryRestore(pending with { Plan = fresh });
            SetLibraryStatus("A biblioteca mudou. Confira a nova prévia antes de confirmar.");
            return;
        }
        if (!fresh.HasChanges || !SaveLibraryChange(pending.Scope, fresh.Result)) return;
        ClearLibraryRestore();
        RefreshAllUi();
        ShowLibraryTrackEditor();
        LibraryCenterView.OpenBackup.Focus();
        SetLibraryStatus("Restauração concluída neste perfil. As coleções adicionadas estão na aba Coleções.");
    }

    private void ReviewLibraryDuplicates()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope)) return;
        var tracks = _library.Concat(_duplicateSources.Values)
            .DistinctBy(t => t.FilePath ?? t.RecordingId, StringComparer.OrdinalIgnoreCase)
            .Where(t => t.IsOfflineOnlyEntry || HasLocalLibraryOriginal(t));
        var groups = tracks.GroupBy(t => (Title: LibraryBackupCodec.Normalize(t.OriginalMetadata.Title),
                                          Artist: LibraryBackupCodec.Normalize(t.OriginalMetadata.Artist)))
            .Where(g => g.Key.Title.Length > 0 && g.Skip(1).Any()).OrderBy(g => g.Key.Title).ToArray();
        LibraryCenterView.Duplicates.ItemsSource = groups.SelectMany(group => group.Select(t =>
            $"{group.First().OriginalMetadata.Title} — {group.First().OriginalMetadata.Artist} · " +
            $"{t.OriginalMetadata.Album} · {(t.DurationMs == 0 ? "duração desconhecida" : TextLogic.MillisText(t.DurationMs))} · " +
            (t.IsOfflineOnlyEntry ? "Cópia offline neste perfil" : t.FilePath))).ToArray();
        SetLibraryStatus(groups.Length == 0 ? "Nenhuma possível duplicata nas fontes locais disponíveis." :
            $"{groups.Length} grupo(s) para revisar. Todos os arquivos foram mantidos.");
    }

    private LibraryCollection? SelectedLibraryCollection() =>
        (LibraryCenterView.Collections.SelectedItem as LibraryCollectionRow)?.Collection;

    private void ShowLibraryCollection()
    {
        var view = LibraryCenterView;
        var collection = SelectedLibraryCollection();
        view.CollectionSummary.Text = collection?.Current is { } current
            ? $"Retomada na ocorrência {current + 1}, em {TextLogic.MillisText(collection.PositionMs)}."
            : collection is null ? "Selecione uma coleção para ver as faixas." : "Ordem de reprodução";
        view.CollectionTracks.ItemsSource = collection?.RecordingIds.Select((id, i) =>
            $"{i + 1}. {(_byRecId.TryGetValue(id, out var track) ? $"{track.Title} — {track.Artist}" : "Faixa indisponível")}").ToArray();
        view.OpenCollection.IsEnabled = collection is not null;
        view.RemoveCollection.IsEnabled = collection is not null;
    }

    private void OpenLibraryCollection()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope) || SelectedLibraryCollection() is not { } collection) return;
        var confirmed = MessageBox.Show(this,
            $"Abrir {collection.RecordingIds.Length} faixa(s) de \"{collection.Name}\"? A fila atual será guardada em Sessões e retomada.",
            "Abrir coleção na fila", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
        if (confirmed != MessageBoxResult.Yes || !ValidateLibraryScope(scope) || !_libraryState.Collections.Contains(collection)) return;
        var available = AuthorizedLibraryTracks().ToDictionary(t => t.RecordingId);
        var tracks = collection.RecordingIds.Select(id => available.GetValueOrDefault(id)).ToArray();
        if (tracks.Any(t => t is null))
        {
            SetLibraryStatus("A coleção tem faixas indisponíveis. A fila atual foi mantida.");
            return;
        }
        if (_audio.LoadedPath is not null) _queue.PositionMs = _audio.PositionMs;
        _queue.SetQueue(tracks.Select(t => t!), collection.Current ?? 0, saveCurrentLabel: "Antes de abrir coleção restaurada");
        for (var index = 0; index < tracks.Length; index++)
        {
            if (!HasLocalLibraryOriginal(tracks[index]!)) _queue.Queue[index].ManagedCopyScopeKey = scope.Key;
        }
        LoadCurrent(autoPlay: collection.Current is null, startPositionMs: collection.PositionMs);
        PersistState(force: true);
        SetLibraryStatus($"Coleção \"{collection.Name}\" aberta na fila.");
    }

    private void RemoveLibraryCollection()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope) || SelectedLibraryCollection() is not { } collection) return;
        var confirmed = MessageBox.Show(this, $"Remover a coleção \"{collection.Name}\" deste perfil?",
            "Remover coleção", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
        if (confirmed != MessageBoxResult.Yes || !ValidateLibraryScope(scope)) return;
        var next = _libraryState.Copy();
        if (!next.Collections.Remove(collection) || !SaveLibraryChange(scope, next)) return;
        RefreshLibraryCenter();
        SetLibraryStatus("Coleção removida deste perfil.");
    }
}
