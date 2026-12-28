using System.Windows;
using System.Windows.Controls;
using Ouvira.Windows.Core;
using Ouvira.Windows.Services;

namespace Ouvira.Windows;

public partial class MainWindow
{
    private const string SmartStateFile = "smart-playlists.json";
    private readonly SmartPlaylistEngine _smartPlaylists = new();
    private bool _loadingSmartEditor;
    private bool _smartDirty;
    private SmartPlaylistPreview? _smartPreview;

    private void InitializeSmartPlaylists()
    {
        _smartPlaylists.LoadDocument(SelectionPersistence.Load<SmartPlaylistDocument>(SmartStateFile));
        SmartView.MatchBox.ItemsSource = new[]
        {
            new { Code = SmartPlaylistCodec.MatchAll, Label = "Todos os campos preenchidos" },
            new { Code = SmartPlaylistCodec.MatchAny, Label = "Qualquer campo preenchido" },
        };
        SmartView.SortBox.ItemsSource = new[]
        {
            SmartPlaylistCodec.SortTitleAsc, SmartPlaylistCodec.SortArtistAsc, SmartPlaylistCodec.SortAlbumAsc,
            SmartPlaylistCodec.SortDurationDesc, SmartPlaylistCodec.SortDurationAsc,
            SmartPlaylistCodec.SortReplayMostPlayed, SmartPlaylistCodec.SortReplayLeastRecent,
        }.Select(code => new { Code = code, Label = SmartPlaylistCodec.SortLabel(code) }).ToArray();
        foreach (var box in new[] { SmartView.MatchBox, SmartView.SortBox })
        {
            box.DisplayMemberPath = "Label";
            box.SelectedValuePath = "Code";
            box.SelectionChanged += (_, _) => InvalidateSmartPreview();
        }
        foreach (var box in new[] { SmartView.NameBox, SmartView.ArtistBox, SmartView.AlbumBox,
                     SmartView.TextBoxFilter, SmartView.FolderBox, SmartView.LimitBox })
        {
            box.TextChanged += (_, _) => InvalidateSmartPreview();
        }
        foreach (var check in new[] { SmartView.FavoritesCheck, SmartView.OfflineCheck, SmartView.LyricsCheck })
        {
            check.Click += (_, _) => InvalidateSmartPreview();
        }
        SmartView.SavedLists.SelectionChanged += (_, _) =>
        {
            if (_loadingSmartEditor) return;
            var selected = SmartView.SavedLists.SelectedItem as SmartPlaylistRule;
            LoadSmartEditor(selected);
            if (selected is not null) EvaluateSmartPreview();
        };
        SmartView.NewButton.Click += (_, _) =>
        {
            SmartView.SavedLists.SelectedIndex = -1;
            LoadSmartEditor(null);
            SmartView.NameBox.Focus();
        };
        SmartView.PreviewButton.Click += (_, _) => EvaluateSmartPreview();
        SmartView.SaveButton.Click += (_, _) => SaveSmartPlaylist();
        SmartView.DeleteButton.Click += (_, _) => DeleteSmartPlaylist();
        SmartView.PlayButton.Click += (_, _) => PlaySmartPreview();
        ResetSmartPlaylists();
    }

    private void ResetSmartPlaylists()
    {
        SmartView.ScopeLabel.Text = $"Escopo ativo · {_activeReplayScope.DisplayLabel}";
        ReloadSmartPlaylists();
    }

    private void ReloadSmartPlaylists(string? id = null)
    {
        _loadingSmartEditor = true;
        SmartView.SavedLists.ItemsSource = _smartPlaylists.List(_activeReplayScope.ScopeKey);
        SmartView.SavedLists.SelectedValue = id;
        _loadingSmartEditor = false;
        LoadSmartEditor(SmartView.SavedLists.SelectedItem as SmartPlaylistRule);
    }

    private void LoadSmartEditor(SmartPlaylistRule? selection)
    {
        _loadingSmartEditor = true;
        var rule = selection ?? new SmartPlaylistRule();
        SmartView.EditorLabel.Text = selection is null ? "Nova playlist" : "Editar regras";
        SmartView.DeleteButton.IsEnabled = selection is not null;
        SmartView.NameBox.Text = rule.Name;
        SmartView.ArtistBox.Text = rule.ArtistContains;
        SmartView.AlbumBox.Text = rule.AlbumContains;
        SmartView.TextBoxFilter.Text = rule.TextContains;
        SmartView.FolderBox.Text = rule.FolderContains;
        SmartView.FavoritesCheck.IsChecked = rule.FavoritesOnly;
        SmartView.OfflineCheck.IsChecked = rule.OfflineOnly;
        SmartView.LyricsCheck.IsChecked = rule.WithLyricsOnly;
        SmartView.MatchBox.SelectedValue = rule.MatchMode;
        SmartView.SortBox.SelectedValue = rule.SortBy;
        SmartView.LimitBox.Text = rule.Limit.ToString();
        _loadingSmartEditor = false;
        InvalidateSmartPreview();
    }

    private SmartPlaylistRule? ReadSmartDraft()
    {
        if (!int.TryParse(SmartView.LimitBox.Text, out var limit) ||
            limit is < SmartPlaylistEngine.MinLimit or > SmartPlaylistEngine.MaxLimit)
        {
            SmartView.StatusLabel.Text = "Informe um limite de 1 a 500 faixas.";
            return null;
        }

        return new SmartPlaylistRule
        {
            Name = SmartView.NameBox.Text,
            ArtistContains = SmartView.ArtistBox.Text,
            AlbumContains = SmartView.AlbumBox.Text,
            TextContains = SmartView.TextBoxFilter.Text,
            FolderContains = SmartView.FolderBox.Text,
            FavoritesOnly = SmartView.FavoritesCheck.IsChecked == true,
            OfflineOnly = SmartView.OfflineCheck.IsChecked == true,
            WithLyricsOnly = SmartView.LyricsCheck.IsChecked == true,
            MatchMode = (string)SmartView.MatchBox.SelectedValue,
            SortBy = (string)SmartView.SortBox.SelectedValue,
            Limit = limit,
        };
    }

    private void InvalidateSmartPreview()
    {
        if (_loadingSmartEditor) return;
        ShowSmartPreview(null);
        SmartView.StatusLabel.Text = "";
    }

    private void ShowSmartPreview(SmartPlaylistPreview? preview)
    {
        _smartPreview = preview;
        var hasTracks = preview?.Items.Count > 0;
        SmartView.PreviewList.ItemsSource = preview?.Items;
        SmartView.PreviewList.Visibility = hasTracks ? Visibility.Visible : Visibility.Collapsed;
        SmartView.PlayButton.IsEnabled = hasTracks;
        SmartView.PreviewSummary.Text = preview?.SummaryNote ?? "Ajuste as regras e atualize a prévia.";
    }

    private void EvaluateSmartPreview()
    {
        var rule = ReadSmartDraft();
        if (rule is null) return;
        ShowSmartPreview(BuildSmartPreview(rule, _library));
    }

    private SmartPlaylistPreview BuildSmartPreview(SmartPlaylistRule rule, IReadOnlyList<LocalTrack> tracks) =>
        _smartPlaylists.EvaluatePreview(_activeReplayScope.ScopeKey, rule, tracks, _favorites, _replay,
            HasManagedCopy, IsTrackAuthorizedLocal);

    private void SaveSmartPlaylist()
    {
        var key = _activeReplayScope.ScopeKey;
        var draft = ReadSmartDraft();
        if (draft is null || !IsSelectionScopeActive(key)) return;
        var result = SmartView.SavedLists.SelectedValue is string id
            ? _smartPlaylists.Update(key, id, draft)
            : _smartPlaylists.Create(key, draft);
        if (result.Playlist is not null)
        {
            ReloadSmartPlaylists(result.Playlist.Id);
            EvaluateSmartPreview();
        }
        ReportSmartMutation(result);
    }

    private void DeleteSmartPlaylist()
    {
        var key = _activeReplayScope.ScopeKey;
        if (SmartView.SavedLists.SelectedItem is not SmartPlaylistRule rule) return;
        var confirmed = MessageBox.Show(this, $"Excluir a playlist \"{rule.Name}\"?", "Excluir playlist",
            MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) == MessageBoxResult.Yes;
        if (!confirmed || !IsSelectionScopeActive(key)) return;
        var result = _smartPlaylists.Delete(key, rule.Id);
        if (result.Ok) ReloadSmartPlaylists();
        ReportSmartMutation(result);
    }

    private void ReportSmartMutation(SmartPlaylistCrudResult result)
    {
        if (result.Ok) _smartDirty = !SelectionPersistence.TrySave(SmartStateFile, _smartPlaylists.ExportDocument());
        SmartView.StatusLabel.Text = result.Ok && _smartDirty
            ? "Alteração em memória. Não foi possível gravar as playlists no disco."
            : result.Message;
    }

    private void PlaySmartPreview()
    {
        if (_smartPreview is not { Items.Count: > 0 } preview || ReadSmartDraft() is not { } draft) return;
        if (!ConfirmSelectionPlayback(preview.RuleName, preview.Items.Count)) return;
        if (!IsSelectionScopeActive(preview.ScopeKey) ||
            (preview.ReplayRequested && _replay.IsOptIn(preview.ScopeKey) != preview.ReplayOptIn))
        {
            ShowSmartPreview(null);
            SmartView.StatusLabel.Text = "O escopo ou o Replay mudou. Atualize a prévia.";
            return;
        }

        RefreshOfflineLibraryOverlay();
        var displayedIds = preview.Items.Select(item => item.Track.RecordingId).ToArray();
        var candidates = displayedIds.Where(_byRecId.ContainsKey).Select(id => _byRecId[id]).ToArray();
        var fresh = BuildSmartPreview(draft, candidates);
        var validIds = fresh.Items.Select(item => item.Track.RecordingId).ToHashSet(StringComparer.Ordinal);
        var validTracks = candidates.Where(track => validIds.Contains(track.RecordingId)).ToArray();
        SmartView.StatusLabel.Text = validTracks.Length == 0
            ? "Nenhuma das faixas da prévia atende às regras e está disponível no disco."
            : StartSelectionPlayback(validTracks, preview.RuleName, displayedIds.Length - validTracks.Length, draft.OfflineOnly);
    }
}
