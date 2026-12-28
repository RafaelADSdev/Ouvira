using System.Windows;
using System.Windows.Controls;
using Ouvira.Windows.Core;
using Ouvira.Windows.Services;

namespace Ouvira.Windows;

public partial class MainWindow
{
    private sealed record DjSeedChoice(LocalTrack Track)
    {
        public string Label => $"{Track.Title} · {Track.Artist} · {Track.Album}";
    }

    private const string DjStateFile = "dj-state.json";
    private readonly DjEngine _dj = new();
    private DjMode _djMode;
    private string? _djSeedId;
    private DjPlanResult? _djPlan;
    private bool _djDirty;
    private bool _loadingDjOptions;

    private void InitializeDj()
    {
        _dj.LoadDocument(SelectionPersistence.Load<DjDocument>(DjStateFile));
        DjView.DiversityBox.ItemsSource = Enum.GetValues<DjDiversity>().Select(value => new
        {
            Value = value,
            Label = DjCodec.DiversityToLabel(value),
        }).ToArray();
        DjView.DiversityBox.SelectedValuePath = "Value";
        DjView.DiversityBox.DisplayMemberPath = "Label";
        DjView.RadioButton.Click += (_, _) => SelectDjMode(DjMode.Radio);
        DjView.MixButton.Click += (_, _) => SelectDjMode(DjMode.CurrentMix);
        DjView.RediscoveryButton.Click += (_, _) => SelectDjMode(DjMode.Rediscoveries);
        DjView.CurrentTrackButton.Click += (_, _) => SetDjSeed(_queue.Current?.RecordingId);
        DjView.SeedSearchButton.Click += (_, _) =>
        {
            var opening = DjView.SeedSearch.Visibility != Visibility.Visible;
            DjView.SeedSearch.Visibility = opening ? Visibility.Visible : Visibility.Collapsed;
            if (opening)
            {
                RefreshDjSeedSearch();
                DjView.SeedQuery.Focus();
            }
        };
        DjView.SeedQuery.TextChanged += (_, _) => RefreshDjSeedSearch();
        DjView.SeedResults.SelectionChanged += (_, _) => DjView.UseSeedButton.IsEnabled = DjView.SeedResults.SelectedItem is DjSeedChoice;
        DjView.UseSeedButton.Click += (_, _) => SetDjSeed((DjView.SeedResults.SelectedItem as DjSeedChoice)?.Track.RecordingId);
        DjView.DiversityBox.SelectionChanged += (_, _) => UpdateDjOptions();
        DjView.OfflineCheck.Click += (_, _) => UpdateDjOptions();
        DjView.GenerateButton.Click += (_, _) => GenerateDjPlan();
        DjView.Suggestions.SelectionChanged += (_, _) => RefreshDjFeedbackActions();
        DjView.MoreButton.Click += (_, _) => SetDjFeedback(DjFeedbackKind.More);
        DjView.HideButton.Click += (_, _) => SetDjFeedback(DjFeedbackKind.Hide);
        DjView.UndoButton.Click += (_, _) => UndoDjFeedback();
        DjView.PlayButton.Click += (_, _) => PlayDjPlan();
        ResetDjPanel();
    }

    private void ResetDjPanel()
    {
        var key = _activeReplayScope.ScopeKey;
        _loadingDjOptions = true;
        _djMode = DjMode.Radio;
        _djSeedId = null;
        DjView.SeedSearch.Visibility = Visibility.Collapsed;
        DjView.SeedQuery.Clear();
        DjView.SeedResults.ItemsSource = null;
        DjView.DiversityBox.SelectedValue = _dj.GetDiversity(key);
        DjView.OfflineCheck.IsChecked = _dj.GetOfflineOnly(key);
        _loadingDjOptions = false;
        SetDjPlan(null);
        RefreshDjContext();
        DjView.StatusLabel.Text = "";
    }

    private void RefreshDjContext()
    {
        DjView.ScopeLabel.Text = $"Escopo ativo · {_activeReplayScope.DisplayLabel}";
        DjView.CurrentTrackButton.IsEnabled = _queue.Current is { } current && _byRecId.ContainsKey(current.RecordingId);
        DjView.SeedLabel.Text = _djSeedId is not null && _byRecId.TryGetValue(_djSeedId, out var seed)
            ? $"Faixa de partida · {seed.Title} · {seed.Artist}"
            : "Escolha a faixa atual ou busque na biblioteca.";
        DjView.RadioOptions.Visibility = _djMode == DjMode.Radio ? Visibility.Visible : Visibility.Collapsed;
        DjView.RadioButton.Style = DjModeStyle(DjMode.Radio);
        DjView.MixButton.Style = DjModeStyle(DjMode.CurrentMix);
        DjView.RediscoveryButton.Style = DjModeStyle(DjMode.Rediscoveries);
    }

    private Style DjModeStyle(DjMode mode) => (Style)FindResource(_djMode == mode ? "PrimaryButton" : "OuviraButton");

    private void SelectDjMode(DjMode mode)
    {
        _djMode = mode;
        RefreshDjContext();
        GenerateDjPlan();
    }

    private void RefreshDjSeedSearch()
    {
        if (DjView.SeedSearch.Visibility != Visibility.Visible) return;
        var query = DjView.SeedQuery.Text.Trim();
        var found = query.Length == 0 ? [] :
            DjEngine.SearchSeedTracks(_library, query, isPlayableLocal: IsTrackAuthorizedLocal, searchIndex: _librarySearchIndex)
                .Select(track => new DjSeedChoice(track)).ToArray();
        DjView.SeedResults.ItemsSource = found;
        DjView.SeedSearchStatus.Text = query.Length == 0 ? "Digite um termo para buscar." :
            found.Length == 0 ? "Nenhuma faixa local disponível encontrada." : $"{found.Length} resultado(s).";
    }

    private void SetDjSeed(string? id)
    {
        if (id is null || !_byRecId.ContainsKey(id)) return;
        _djSeedId = id;
        DjView.SeedSearch.Visibility = Visibility.Collapsed;
        RefreshDjContext();
        GenerateDjPlan();
    }

    private void UpdateDjOptions()
    {
        if (_loadingDjOptions || DjView.DiversityBox.SelectedValue is not DjDiversity diversity) return;
        var key = _activeReplayScope.ScopeKey;
        _dj.SetDiversity(key, diversity);
        _dj.SetOfflineOnly(key, DjView.OfflineCheck.IsChecked == true);
        GenerateDjPlan();
        SaveDjChanges("");
    }

    private void GenerateDjPlan()
    {
        DjView.StatusLabel.Text = "";
        SetDjPlan(_dj.BuildPlan(_activeReplayScope.ScopeKey, _djMode, _library, _favorites, _replay,
            HasManagedCopy, IsTrackAuthorizedLocal, _djSeedId));
    }

    private void SetDjPlan(DjPlanResult? plan)
    {
        _djPlan = plan;
        var hasTracks = plan?.Tracks.Count > 0;
        DjView.Suggestions.ItemsSource = plan?.Tracks;
        DjView.Suggestions.Visibility = hasTracks ? Visibility.Visible : Visibility.Collapsed;
        DjView.PlayButton.IsEnabled = hasTracks;
        DjView.PlanSummary.Text = plan?.SummaryNote ?? "Gere sugestões para ver as faixas e seus motivos.";
        RefreshDjFeedbackActions();
    }

    private void RefreshDjFeedbackActions()
    {
        var track = DjView.Suggestions.SelectedItem as DjTrackSuggestion;
        DjView.MoreButton.IsEnabled = track is not null && track.Feedback != DjFeedbackKind.More;
        DjView.HideButton.IsEnabled = track is not null;
        var key = _activeReplayScope.ScopeKey;
        DjView.UndoButton.IsEnabled = _dj.CanUndo(key);
        DjView.UndoButton.ToolTip = _dj.GetUndoDescription(key);
    }

    private void SetDjFeedback(DjFeedbackKind kind)
    {
        if (_djPlan is null || !IsSelectionScopeActive(_djPlan.ScopeKey) ||
            DjView.Suggestions.SelectedItem is not DjTrackSuggestion track) return;
        _dj.SetFeedback(_djPlan.ScopeKey, track.RecordingId, track.Title, kind);
        GenerateDjPlan();
        var action = kind == DjFeedbackKind.More ? "Quero mais" : "Não sugerir";
        SaveDjChanges($"\"{action}\" aplicado a \"{track.Title}\".");
    }

    private void UndoDjFeedback()
    {
        var key = _activeReplayScope.ScopeKey;
        if (!IsSelectionScopeActive(key) || _dj.UndoLastFeedback(key) is not { } entry) return;
        GenerateDjPlan();
        SaveDjChanges($"Feedback desfeito em \"{entry.Title}\".");
    }

    private void SaveDjChanges(string message)
    {
        _djDirty = !SelectionPersistence.TrySave(DjStateFile, _dj.ExportDocument());
        DjView.StatusLabel.Text = _djDirty ? "Alteração em memória. Não foi possível gravar as preferências do DJ no disco." : message;
    }

    private void PlayDjPlan()
    {
        if (_djPlan is not { } plan || plan.Tracks.Count == 0) return;
        var name = DjCodec.ModeToLabel(plan.Mode);
        if (!ConfirmSelectionPlayback(name, plan.Tracks.Count)) return;

        if (!ReferenceEquals(plan, _djPlan) || !IsSelectionScopeActive(plan.ScopeKey) ||
            _replay.IsOptIn(plan.ScopeKey) != plan.ReplayOptIn)
        {
            SetDjPlan(null);
            DjView.StatusLabel.Text = "O escopo ou o Replay mudou. Gere novas sugestões.";
            return;
        }

        RefreshOfflineLibraryOverlay();
        var validated = _dj.RevalidateForPlayback(plan.ScopeKey, _activeReplayScope.ScopeKey,
            plan.Tracks.Select(track => track.RecordingId).ToArray(), _library,
            HasManagedCopy, IsTrackAuthorizedLocal, plan.OfflineOnly);
        DjView.StatusLabel.Text = validated.CanPlay
            ? StartSelectionPlayback(validated.ValidTracks, name, validated.DroppedCount, plan.OfflineOnly)
            : validated.Message;
    }
}
