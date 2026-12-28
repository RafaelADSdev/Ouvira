using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Windows;
using System.Windows.Automation.Peers;
using System.Windows.Controls;
using System.Windows.Media.Imaging;
using Microsoft.Win32;
using Ouvira.Windows.Core;
using Ouvira.Windows.Services;

namespace Ouvira.Windows;

public partial class MainWindow
{
    private sealed record RecognitionTrackOption(string RecordingId, string Label);

    private readonly RecognitionScopePolicy _recognitionPolicy = new();
    private readonly Dictionary<string, Dictionary<string, byte[]>> _scopeFingerprints = new(StringComparer.Ordinal);
    private readonly HttpClient _metadataHttp = MusicBrainzClient.CreateHttpClient();
    private readonly MusicBrainzClient _musicBrainz;
    private readonly CoverArtClient _coverArt;

    private CancellationTokenSource? _recognitionCts;
    private CancellationTokenSource? _metadataRequestCts;
    private AcousticMatch? _lastAcousticMatch;
    private List<MusicBrainzSuggestion> _mbSuggestions = [];
    private BitmapSource? _pendingExternalCover;
    private string? _pendingExternalCoverTrackId;
    private OfficialServiceLinkPreview? _pendingServicePreview;
    private OfficialMusicService _selectedOfficialService = OfficialMusicService.MusicBrainz;
    private bool _updatingRecognitionUi;

    private void InitializeRecognition()
    {
        var view = RecognitionView;

        view.ReferenceCandidatesList.SelectionChanged += (_, _) =>
        {
            if (!_updatingRecognitionUi) UpdateRecognitionButtons();
        };
        Deactivated += (_, _) =>
        {
            if (_activeSection == "recognition" && _recognitionCts != null)
                CancelActiveRecognition("Operação interrompida ao sair da janela.");
        };
        view.ProtectedScopeCheck.Click += (_, _) => OnProtectedScopeToggled();

        view.IndexSelectedRefBtn.Click += async (_, _) => await IndexSelectedReferenceAsync();
        view.IndexAllRefsBtn.Click += async (_, _) => await IndexAllAuthorizedReferencesAsync();
        view.ClearRefsBtn.Click += (_, _) => ClearScopeReferences();

        view.IdentifyFileBtn.Click += async (_, _) => await IdentifyFromFileAsync();
        view.MicConsentCheck.Click += (_, _) => UpdateRecognitionButtons();
        view.StartMicBtn.Click += async (_, _) => await IdentifyFromMicrophoneAsync();
        view.CancelCaptureBtn.Click += (_, _) => CancelActiveRecognition("Operação cancelada. Microfone liberado.");

        view.PlayMatchBtn.Click += (_, _) => PlayMatchedRecognitionTrack();
        view.SendMatchToMetadataBtn.Click += (_, _) => SendMatchedTrackToMetadataTab();
        view.SendMatchToServicesBtn.Click += (_, _) => SendMatchedTrackToServicesTab();

        view.MetaTrackCombo.SelectionChanged += (_, _) => { if (!_updatingRecognitionUi) LoadSelectedMetadataTrack(); };
        view.SuggestFromFilenameBtn.Click += (_, _) => SuggestMetadataFromFilename();
        view.SaveMetaBtn.Click += (_, _) => SaveRecognitionMetadataEdit();
        view.ResetMetaBtn.Click += (_, _) => ResetRecognitionMetadataEdit();
        view.OpenLibraryEditorBtn.Click += (_, _) => NavigateToSection("library-center");

        view.MbQueryBox.TextChanged += (_, _) => UpdateMusicBrainzPreview();
        view.MbConsentCheck.Click += (_, _) => UpdateRecognitionButtons();
        view.MbSearchBtn.Click += async (_, _) => await SearchMusicBrainzAsync();
        view.MbCancelBtn.Click += (_, _) => CancelMetadataRequest("Consulta cancelada.");
        view.MbResultsList.SelectionChanged += (_, _) => UpdateRecognitionButtons();
        view.MbApplySuggestionBtn.Click += (_, _) => ApplySelectedMusicBrainzSuggestion();
        view.FetchCoverBtn.Click += async (_, _) => await FetchCoverArtForSelectionAsync();

        view.ApplyCoverBtn.Click += (_, _) => ApplyPendingExternalCover();
        view.DiscardCoverBtn.Click += (_, _) => ClearPendingExternalCover("Prévia de capa descartada.");

        view.ServiceQueryBox.TextChanged += (_, _) => RebuildServiceLinkPreview();
        view.UseSelectedTrackQueryBtn.Click += (_, _) => FillServiceQueryFromTrack();
        view.SvcMusicBrainzBtn.Click += ServiceButton_Click;
        view.SvcSpotifyBtn.Click += ServiceButton_Click;
        view.SvcYouTubeMusicBtn.Click += ServiceButton_Click;
        view.SvcDeezerBtn.Click += ServiceButton_Click;
        view.SvcAppleMusicBtn.Click += ServiceButton_Click;
        view.SvcBandcampBtn.Click += ServiceButton_Click;
        view.OpenServiceLinkBtn.Click += (_, _) => OpenPreviewedServiceLink();
        view.CopyServiceLinkBtn.Click += (_, _) => CopyServicePreviewLink();
        view.GoIntegrationsBtn.Click += (_, _) => NavigateToSection("integrations");
        view.GoLibraryCenterBtn.Click += (_, _) => NavigateToSection("library-center");

        view.RecognitionTabs.SelectionChanged += (_, e) =>
        {
            if (e.Source == view.RecognitionTabs && _recognitionCts is not null)
            {
                CancelActiveRecognition("Captura encerrada ao trocar de aba.");
            }
        };

        RefreshRecognitionUi();
    }

    private MusicBrainzClient CreateMusicBrainzClient() => new(_metadataHttp);
    private CoverArtClient CreateCoverArtClient() => new(_metadataHttp);

    private void NavigateToSection(string section)
    {
        var btn = section switch
        {
            "library-center" => NavLibraryCenter,
            "integrations" => NavIntegrations,
            "recognition" => NavRecognition,
            _ => NavSongs,
        };
        Nav_Click(btn, new RoutedEventArgs());
    }

    private void LeaveRecognitionSection()
    {
        CancelActiveRecognition(null);
        CancelMetadataRequest(null);
        RecognitionView.MicConsentCheck.IsChecked = false;
        RecognitionView.MbConsentCheck.IsChecked = false;
    }

    private void ResetRecognitionForScopeChange()
    {
        CancelActiveRecognition(null);
        CancelMetadataRequest(null);
        _lastAcousticMatch = null;
        _mbSuggestions = [];
        _pendingServicePreview = null;
        ClearPendingExternalCover(string.Empty);

        var view = RecognitionView;
        view.MicConsentCheck.IsChecked = false;
        view.MbConsentCheck.IsChecked = false;
        view.MbResultsList.ItemsSource = null;
        view.MatchCandidatesList.ItemsSource = null;
        view.MatchResultTitleText.Text = "Nenhuma comparação realizada neste perfil.";
        view.MatchResultDetailText.Text = "Indexe referências e forneça uma amostra local.";
        view.ServiceQueryBox.Clear();
        view.ServicePreviewUrlBox.Text = string.Empty;
        view.ServiceDisclosureText.Text = "Selecione um serviço acima para revisar exatamente o que será enviado e para qual domínio.";
        view.ServiceWarningText.Visibility = Visibility.Collapsed;
        RefreshRecognitionUi();
    }

    private void ShutdownRecognition()
    {
        CancelActiveRecognition(null);
        CancelMetadataRequest(null);
        _scopeFingerprints.Clear();
        _metadataHttp.Dispose();
    }

    private Dictionary<string, byte[]> GetScopeFingerprintMap(string scopeKey)
    {
        if (!_scopeFingerprints.TryGetValue(scopeKey, out var map))
        {
            map = new Dictionary<string, byte[]>(StringComparer.Ordinal);
            _scopeFingerprints[scopeKey] = map;
        }
        return map;
    }

    private bool IsCurrentScopeProtected() => _recognitionPolicy.IsProtected(_activeReplayScope.ScopeKey);

    private void OnProtectedScopeToggled()
    {
        var isProtected = RecognitionView.ProtectedScopeCheck.IsChecked == true;
        _recognitionPolicy.SetProtected(_activeReplayScope.ScopeKey, isProtected);
        if (isProtected)
        {
            CancelActiveRecognition(null);
            CancelMetadataRequest(null);
            RecognitionView.MicConsentCheck.IsChecked = false;
            RecognitionView.MbConsentCheck.IsChecked = false;
            _pendingServicePreview = null;
            RecognitionView.ServicePreviewUrlBox.Text = string.Empty;
            ClearPendingExternalCover("Prévia removida: perfil marcado como protegido.");
            SetRecognitionStatus("Perfil protegido ativado. Reconhecimento local e consultas externas foram bloqueados.");
        }
        else
        {
            SetRecognitionStatus("Perfil desbloqueado. Nenhuma captura ou consulta começa sem consentimento explícito.");
        }
        RefreshRecognitionUi();
    }

    private void RefreshRecognitionUi()
    {
        var view = RecognitionView;
        var scopeKey = _activeReplayScope.ScopeKey;
        var isProtected = _recognitionPolicy.IsProtected(scopeKey);

        _updatingRecognitionUi = true;
        try
        {
            view.ScopeText.Text = $"Escopo ativo: {_activeReplayScope.DisplayLabel}";
            view.ProtectedScopeCheck.IsChecked = isProtected;
            view.ProtectedBanner.Visibility = isProtected ? Visibility.Visible : Visibility.Collapsed;

            var authorized = AuthorizedLibraryTracks()
                .Where(t => ResolvePlayablePath(t) is not null)
                .OrderBy(t => t.Title, StringComparer.CurrentCultureIgnoreCase)
                .Select(t => new RecognitionTrackOption(t.RecordingId, $"{t.Title} — {t.Artist} ({TextLogic.MillisText(t.DurationMs)})"))
                .ToList();

            var prevRef = (view.ReferenceCandidatesList.SelectedItem as RecognitionTrackOption)?.RecordingId;
            view.ReferenceCandidatesList.ItemsSource = authorized;
            view.ReferenceCandidatesList.DisplayMemberPath = nameof(RecognitionTrackOption.Label);
            view.ReferenceCandidatesList.SelectedItem = authorized.FirstOrDefault(x => x.RecordingId == prevRef);

            var map = GetScopeFingerprintMap(scopeKey);
            view.ReferenceSummaryText.Text = $"{map.Count} referência(s) indexada(s) neste perfil (em memória, máx. 120 s por faixa).";

            var allTracks = _library
                .OrderBy(t => t.Title, StringComparer.CurrentCultureIgnoreCase)
                .Select(t => new RecognitionTrackOption(t.RecordingId, $"{t.Title} — {t.Artist}"))
                .ToList();
            var prevMeta = (view.MetaTrackCombo.SelectedItem as RecognitionTrackOption)?.RecordingId;
            view.MetaTrackCombo.ItemsSource = allTracks;
            view.MetaTrackCombo.DisplayMemberPath = nameof(RecognitionTrackOption.Label);
            view.MetaTrackCombo.SelectedItem = allTracks.FirstOrDefault(x => x.RecordingId == prevMeta) ?? allTracks.FirstOrDefault();
        }
        finally
        {
            _updatingRecognitionUi = false;
        }

        LoadSelectedMetadataTrack();
        UpdateMusicBrainzPreview();
        UpdateRecognitionButtons();
    }

    private void UpdateRecognitionButtons()
    {
        var view = RecognitionView;
        var isProtected = IsCurrentScopeProtected();
        var busyRec = _recognitionCts is not null;
        var busyMeta = _metadataRequestCts is not null;
        var hasMatch = _lastAcousticMatch is not null && _byRecId.ContainsKey(_lastAcousticMatch.Id);
        var hasMbSel = view.MbResultsList.SelectedIndex >= 0 && view.MbResultsList.SelectedIndex < _mbSuggestions.Count;
        var selectedMb = hasMbSel ? _mbSuggestions[view.MbResultsList.SelectedIndex] : null;

        view.IndexSelectedRefBtn.IsEnabled = !isProtected && !busyRec && view.ReferenceCandidatesList.SelectedItem is RecognitionTrackOption;
        view.IndexAllRefsBtn.IsEnabled = !isProtected && !busyRec && view.ReferenceCandidatesList.Items.Count > 0;
        view.ClearRefsBtn.IsEnabled = !busyRec && GetScopeFingerprintMap(_activeReplayScope.ScopeKey).Count > 0;

        view.IdentifyFileBtn.IsEnabled = !isProtected && !busyRec;
        view.MicConsentCheck.IsEnabled = !isProtected && !busyRec;
        view.StartMicBtn.IsEnabled = !isProtected && !busyRec && view.MicConsentCheck.IsChecked == true;
        view.CancelCaptureBtn.IsEnabled = busyRec;

        view.PlayMatchBtn.IsEnabled = hasMatch && !isProtected;
        view.SendMatchToMetadataBtn.IsEnabled = hasMatch && !isProtected;
        view.SendMatchToServicesBtn.IsEnabled = hasMatch && !isProtected;

        view.MbConsentCheck.IsEnabled = !isProtected && !busyMeta;
        view.MbSearchBtn.IsEnabled = !isProtected && !busyMeta && view.MbConsentCheck.IsChecked == true &&
            !string.IsNullOrWhiteSpace(RecognitionPrivacySanitizer.SanitizeQuery(view.MbQueryBox.Text).Query);
        view.MbCancelBtn.IsEnabled = busyMeta;
        view.MbApplySuggestionBtn.IsEnabled = hasMbSel;
        view.FetchCoverBtn.IsEnabled = !isProtected && !busyMeta && selectedMb?.ReleaseMbid is not null;

        view.ApplyCoverBtn.IsEnabled = !isProtected && _pendingExternalCover is not null && SelectedRecognitionMetaTrack() is not null;
        view.DiscardCoverBtn.IsEnabled = _pendingExternalCover is not null;

        view.OpenServiceLinkBtn.IsEnabled = !isProtected && _pendingServicePreview is not null;
        view.CopyServiceLinkBtn.IsEnabled = !isProtected && _pendingServicePreview is not null;
        view.SvcMusicBrainzBtn.IsEnabled = !isProtected;
        view.SvcSpotifyBtn.IsEnabled = !isProtected;
        view.SvcYouTubeMusicBtn.IsEnabled = !isProtected;
        view.SvcDeezerBtn.IsEnabled = !isProtected;
        view.SvcAppleMusicBtn.IsEnabled = !isProtected;
        view.SvcBandcampBtn.IsEnabled = !isProtected;
    }

    private LocalTrack? SelectedRecognitionMetaTrack() =>
        RecognitionView.MetaTrackCombo.SelectedItem is RecognitionTrackOption opt
            ? _byRecId.GetValueOrDefault(opt.RecordingId)
            : null;

    // ===== Reconhecimento local =====

    private async Task IndexSelectedReferenceAsync()
    {
        if (IsCurrentScopeProtected())
        {
            SetRecognitionStatus("Reconhecimento bloqueado em perfil protegido.");
            return;
        }
        if (RecognitionView.ReferenceCandidatesList.SelectedItem is not RecognitionTrackOption opt ||
            !_byRecId.TryGetValue(opt.RecordingId, out var track))
        {
            SetRecognitionStatus("Selecione uma faixa autorizada para indexar.");
            return;
        }
        await IndexTracksAsync([track]);
    }

    private async Task IndexAllAuthorizedReferencesAsync()
    {
        if (IsCurrentScopeProtected())
        {
            SetRecognitionStatus("Reconhecimento bloqueado em perfil protegido.");
            return;
        }
        var tracks = AuthorizedLibraryTracks().Where(t => ResolvePlayablePath(t) is not null).ToList();
        if (tracks.Count == 0)
        {
            SetRecognitionStatus("Nenhuma faixa local autorizada disponível para indexar.");
            return;
        }
        await IndexTracksAsync(tracks);
    }

    private async Task IndexTracksAsync(IReadOnlyList<LocalTrack> tracks)
    {
        var scope = CaptureLibraryScope();
        CancelActiveRecognition(null);
        var cts = new CancellationTokenSource();
        _recognitionCts = cts;
        UpdateRecognitionButtons();

        try
        {
            var map = GetScopeFingerprintMap(scope.Key);
            var indexed = 0;
            var skipped = 0;
            foreach (var track in tracks)
            {
                cts.Token.ThrowIfCancellationRequested();
                if (!ValidateLibraryScope(scope) || IsCurrentScopeProtected()) break;

                var path = ResolvePlayablePath(track);
                if (path is null) { skipped++; continue; }

                SetRecognitionStatus($"Indexando \"{track.Title}\" ({indexed + skipped + 1}/{tracks.Count})...");
                try
                {
                    var fp = await Task.Run(() =>
                    {
                        var pcm = RecognitionAudioService.DecodeLocalToMono11025(path, AcousticMatcher.MaxReferenceSeconds, cts.Token);
                        var bytes = AcousticMatcher.Fingerprint(pcm);
                        Array.Clear(pcm, 0, pcm.Length);
                        return bytes;
                    }, cts.Token);

                    cts.Token.ThrowIfCancellationRequested();
                    if (fp.Length > 0 && ValidateLibraryScope(scope) && !IsCurrentScopeProtected())
                    {
                        map[track.RecordingId] = fp;
                        indexed++;
                    }
                    else
                    {
                        skipped++;
                    }
                }
                catch (OperationCanceledException) { throw; }
                catch { skipped++; }
            }

            if (ValidateLibraryScope(scope))
            {
                RecognitionView.ReferenceSummaryText.Text =
                    $"{map.Count} referência(s) indexada(s) neste perfil (em memória, máx. 120 s por faixa).";
                SetRecognitionStatus($"Indexação concluída: {indexed} adicionada(s), {skipped} ignorada(s) (curtas, silenciosas ou indisponíveis).");
            }
        }
        catch (OperationCanceledException)
        {
            SetRecognitionStatus("Indexação cancelada.");
        }
        finally
        {
            if (_recognitionCts == cts) _recognitionCts = null;
            cts.Dispose();
            UpdateRecognitionButtons();
        }
    }

    private void ClearScopeReferences()
    {
        GetScopeFingerprintMap(_activeReplayScope.ScopeKey).Clear();
        _lastAcousticMatch = null;
        RecognitionView.ReferenceSummaryText.Text = "0 referência(s) indexada(s) neste perfil.";
        RecognitionView.MatchCandidatesList.ItemsSource = null;
        RecognitionView.MatchResultTitleText.Text = "Referências limpas.";
        RecognitionView.MatchResultDetailText.Text = "Indexe novas faixas do perfil atual para identificar trechos.";
        SetRecognitionStatus("Índice em memória deste perfil foi limpo.");
        UpdateRecognitionButtons();
    }

    private async Task IdentifyFromFileAsync()
    {
        if (IsCurrentScopeProtected())
        {
            SetRecognitionStatus("Reconhecimento bloqueado em perfil protegido.");
            return;
        }
        var refs = GetScopeFingerprintMap(_activeReplayScope.ScopeKey);
        if (refs.Count == 0)
        {
            SetRecognitionStatus("Indexe pelo menos uma música de referência primeiro.");
            return;
        }

        var dlg = new OpenFileDialog
        {
            Title = "Escolher amostra local de áudio para reconhecer",
            Filter = "Áudio local (*.wav;*.mp3;*.m4a;*.aac;*.flac;*.wma)|*.wav;*.mp3;*.m4a;*.aac;*.flac;*.wma",
            CheckFileExists = true,
            DereferenceLinks = false,
        };
        var scope = CaptureLibraryScope();
        if (dlg.ShowDialog(this) != true || !ValidateLibraryScope(scope) || IsCurrentScopeProtected()) return;
        var refSnapshot = new Dictionary<string, byte[]>(refs, StringComparer.Ordinal);
        CancelActiveRecognition(null);
        var cts = new CancellationTokenSource();
        _recognitionCts = cts;
        UpdateRecognitionButtons();
        SetRecognitionStatus("Analisando amostra local (nenhum dado sai deste computador)...");

        try
        {
            var result = await Task.Run(() =>
            {
                var pcm = RecognitionAudioService.DecodeLocalToMono11025(dlg.FileName, AcousticMatcher.MaxFileSampleSeconds, cts.Token);
                var match = AcousticMatcher.Recognize(pcm, refSnapshot);
                Array.Clear(pcm, 0, pcm.Length);
                return match;
            }, cts.Token);

            if (!ValidateLibraryScope(scope) || IsCurrentScopeProtected()) return;
            cts.Token.ThrowIfCancellationRequested();
            ShowRecognitionResult(result);
        }
        catch (OperationCanceledException)
        {
            SetRecognitionStatus("Análise cancelada.");
        }
        catch (Exception ex)
        {
            SetRecognitionStatus($"Não foi possível ler a amostra: {ex.Message}");
        }
        finally
        {
            if (_recognitionCts == cts) _recognitionCts = null;
            cts.Dispose();
            UpdateRecognitionButtons();
        }
    }

    private async Task IdentifyFromMicrophoneAsync()
    {
        if (IsCurrentScopeProtected())
        {
            SetRecognitionStatus("Microfone bloqueado em perfil protegido.");
            return;
        }
        if (RecognitionView.MicConsentCheck.IsChecked != true)
        {
            SetRecognitionStatus("Marque o consentimento explícito antes de usar o microfone.");
            return;
        }
        var refs = GetScopeFingerprintMap(_activeReplayScope.ScopeKey);
        if (refs.Count == 0)
        {
            SetRecognitionStatus("Indexe pelo menos uma música de referência primeiro.");
            return;
        }

        var scope = CaptureLibraryScope();
        var refSnapshot = new Dictionary<string, byte[]>(refs, StringComparer.Ordinal);
        CancelActiveRecognition(null);
        var cts = new CancellationTokenSource();
        _recognitionCts = cts;
        RecognitionView.CaptureProgressBar.Value = 0;
        RecognitionView.CaptureProgressText.Text = "Abrindo microfone...";
        UpdateRecognitionButtons();

        try
        {
            if (_audio.IsPlaying) PauseCurrent();
            var pcm = await MicrophoneCapture.CaptureAsync(
                AcousticMatcher.MicSampleSeconds,
                sec => Dispatcher.BeginInvoke(() =>
                {
                    if (_recognitionCts == cts)
                    {
                        RecognitionView.CaptureProgressBar.Value = sec;
                        RecognitionView.CaptureProgressText.Text = $"Ouvindo localmente: {sec} / {AcousticMatcher.MicSampleSeconds} s (em RAM)";
                    }
                }),
                cts.Token);

            if (!ValidateLibraryScope(scope) || IsCurrentScopeProtected())
            {
                Array.Clear(pcm, 0, pcm.Length);
                return;
            }

            RecognitionView.CaptureProgressText.Text = "Microfone liberado. Comparando sinal localmente...";
            var result = await Task.Run(() =>
            {
                var match = AcousticMatcher.Recognize(pcm, refSnapshot);
                Array.Clear(pcm, 0, pcm.Length);
                return match;
            }, cts.Token);

            if (!ValidateLibraryScope(scope) || IsCurrentScopeProtected()) return;
            cts.Token.ThrowIfCancellationRequested();
            ShowRecognitionResult(result);
            RecognitionView.CaptureProgressText.Text = "Microfone desligado.";
        }
        catch (OperationCanceledException)
        {
            RecognitionView.CaptureProgressText.Text = "Microfone liberado (cancelado).";
            SetRecognitionStatus("Captura pelo microfone cancelada e dispositivo liberado.");
        }
        catch (Exception ex)
        {
            RecognitionView.CaptureProgressText.Text = "Microfone desligado.";
            SetRecognitionStatus(ex.Message);
        }
        finally
        {
            RecognitionView.MicConsentCheck.IsChecked = false;
            RecognitionView.CaptureProgressBar.Value = 0;
            if (_recognitionCts == cts) _recognitionCts = null;
            cts.Dispose();
            UpdateRecognitionButtons();
        }
    }

    private void CancelActiveRecognition(string? statusMessage)
    {
        var cts = _recognitionCts;
        _recognitionCts = null;
        if (cts is not null)
        {
            cts.Cancel(); // The operation owns disposal in its finally block.
        }
        RecognitionView.CaptureProgressBar.Value = 0;
        if (!string.IsNullOrEmpty(statusMessage)) SetRecognitionStatus(statusMessage);
        UpdateRecognitionButtons();
    }

    private void ShowRecognitionResult(AcousticRecognitionResult result)
    {
        var view = RecognitionView;
        _lastAcousticMatch = result.Status == AcousticRecognitionStatus.Matched && result.Matches.Count > 0
            ? result.Matches[0]
            : null;

        view.MatchResultTitleText.Text = result.Status switch
        {
            AcousticRecognitionStatus.Matched => $"Correspondência: {DescribeTrack(result.Matches[0].Id)}",
            AcousticRecognitionStatus.Ambiguous => "Resultado ambíguo (abstenção)",
            AcousticRecognitionStatus.InsufficientAudio => "Áudio insuficiente ou silencioso",
            AcousticRecognitionStatus.ProtectedScope => "Bloqueado em perfil protegido",
            _ => "Sem correspondência confiável",
        };
        view.MatchResultDetailText.Text = result.Message;
        view.MatchCandidatesList.ItemsSource = result.Matches
            .Select(m => $"{DescribeTrack(m.Id)} · pontuação {m.Score}/100 · deslocamento {TextLogic.MillisText(m.OffsetMs)}")
            .ToList();
        SetRecognitionStatus(view.MatchResultTitleText.Text);
        UpdateRecognitionButtons();
    }

    private string DescribeTrack(string recordingId) =>
        _byRecId.TryGetValue(recordingId, out var t) ? $"{t.Title} — {t.Artist}" : recordingId;

    private void PlayMatchedRecognitionTrack()
    {
        if (_lastAcousticMatch is null || !_byRecId.TryGetValue(_lastAcousticMatch.Id, out var track)) return;
        if (IsCurrentScopeProtected() || ResolvePlayablePath(track) is null)
        {
            SetRecognitionStatus("A faixa não está disponível neste perfil.");
            return;
        }
        _queue.SetQueue([track], 0, saveCurrentLabel: "Antes de tocar faixa reconhecida");
        LoadCurrent(autoPlay: true, startPositionMs: 0);
        RefreshAllUi();
    }

    private void SendMatchedTrackToMetadataTab()
    {
        if (_lastAcousticMatch is null) return;
        var items = RecognitionView.MetaTrackCombo.ItemsSource as IEnumerable<RecognitionTrackOption>;
        var target = items?.FirstOrDefault(x => x.RecordingId == _lastAcousticMatch.Id);
        if (target is not null) RecognitionView.MetaTrackCombo.SelectedItem = target;
        RecognitionView.RecognitionTabs.SelectedIndex = 1;
    }

    private void SendMatchedTrackToServicesTab()
    {
        if (_lastAcousticMatch is null || !_byRecId.TryGetValue(_lastAcousticMatch.Id, out var track)) return;
        RecognitionView.ServiceQueryBox.Text = RecognitionPrivacySanitizer.BuildTrackQuery(track.Title, track.Artist);
        RecognitionView.RecognitionTabs.SelectedIndex = 2;
        RebuildServiceLinkPreview();
    }

    // ===== Metadados e capas =====

    private void LoadSelectedMetadataTrack()
    {
        var view = RecognitionView;
        var track = SelectedRecognitionMetaTrack();
        if (track is null)
        {
            view.MetaOriginalText.Text = "Original: selecione uma faixa.";
            view.MetaTitleBox.Text = string.Empty;
            view.MetaArtistBox.Text = string.Empty;
            view.MetaAlbumBox.Text = string.Empty;
            view.MbQueryBox.Text = string.Empty;
            return;
        }

        var orig = track.OriginalMetadata;
        view.MetaOriginalText.Text = $"Original: {orig.Title} — {orig.Artist} · {orig.Album}";
        view.MetaTitleBox.Text = track.Title;
        view.MetaArtistBox.Text = track.Artist;
        view.MetaAlbumBox.Text = track.Album;
        view.MbQueryBox.Text = RecognitionPrivacySanitizer.BuildTrackQuery(track.Title, track.Artist);
        UpdateMusicBrainzPreview();
    }

    private void SuggestMetadataFromFilename()
    {
        var track = SelectedRecognitionMetaTrack();
        if (track is null) return;
        var sourceName = track.FilePath ?? track.OriginalMetadata.Title;
        var suggestion = FilenameMetadataSuggester.Suggest(sourceName, track.Folder);
        RecognitionView.MetaTitleBox.Text = suggestion.Title;
        RecognitionView.MetaArtistBox.Text = suggestion.Artist;
        RecognitionView.MetaAlbumBox.Text = suggestion.Album;
        SetRecognitionStatus("Sugestão local preenchida pelo nome do arquivo. Revise antes de salvar.");
    }

    private void SaveRecognitionMetadataEdit()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope) || SelectedRecognitionMetaTrack() is not { } track) return;
        try
        {
            var next = _libraryState.Copy();
            var edit = LibraryBackupCodec.ValidateMetadata(new(
                RecognitionView.MetaTitleBox.Text,
                RecognitionView.MetaArtistBox.Text,
                RecognitionView.MetaAlbumBox.Text));
            if (edit == track.OriginalMetadata) next.Edits.Remove(track.RecordingId);
            else next.Edits[track.RecordingId] = edit;

            if (!SaveLibraryChange(scope, next)) return;
            RefreshAllUi();
            SetRecognitionStatus("Metadados salvos neste perfil (arquivo original preservado).");
        }
        catch (LibraryBackupException ex)
        {
            SetRecognitionStatus(ex.Message);
        }
    }

    private void ResetRecognitionMetadataEdit()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope) || SelectedRecognitionMetaTrack() is not { } track) return;
        var next = _libraryState.Copy();
        next.Edits.Remove(track.RecordingId);
        if (!SaveLibraryChange(scope, next)) return;
        RefreshAllUi();
        LoadSelectedMetadataTrack();
        SetRecognitionStatus("Metadados originais restaurados neste perfil.");
    }

    private void UpdateMusicBrainzPreview()
    {
        var sanitized = RecognitionPrivacySanitizer.SanitizeQuery(RecognitionView.MbQueryBox.Text);
        if (string.IsNullOrEmpty(sanitized.Query))
        {
            RecognitionView.MbPreviewText.Text = "Prévia do que será enviado: informe título ou artista público.";
        }
        else
        {
            var warn = sanitized.HadRemovedData ? $" · Atenção: {sanitized.Warning}" : "";
            RecognitionView.MbPreviewText.Text = $"Destino: musicbrainz.org · Termo sanitizado: \"{sanitized.Query}\"{warn}";
        }
        UpdateRecognitionButtons();
    }

    private async Task SearchMusicBrainzAsync()
    {
        if (IsCurrentScopeProtected())
        {
            SetRecognitionStatus("Consultas externas bloqueadas em perfil protegido.");
            return;
        }
        if (RecognitionView.MbConsentCheck.IsChecked != true)
        {
            SetRecognitionStatus("Marque o consentimento antes de consultar o MusicBrainz.");
            return;
        }

        var scope = CaptureLibraryScope();
        var query = RecognitionView.MbQueryBox.Text;
        CancelMetadataRequest(null);
        var cts = new CancellationTokenSource();
        _metadataRequestCts = cts;
        UpdateRecognitionButtons();
        SetRecognitionStatus("Consultando MusicBrainz (HTTPS, 1 req/s, sem repetição automática)...");

        try
        {
            var results = await _musicBrainz.SearchRecordingsAsync(query, limit: 5, cts.Token);
            if (!ValidateLibraryScope(scope) || IsCurrentScopeProtected()) return;

            _mbSuggestions = results.ToList();
            RecognitionView.MbResultsList.ItemsSource = _mbSuggestions
                .Select(s =>
                {
                    var albumPart = string.IsNullOrWhiteSpace(s.Album) ? "" : $" · {s.Album}";
                    var yearPart = string.IsNullOrWhiteSpace(s.ReleaseYear) ? "" : $" ({s.ReleaseYear})";
                    var coverPart = s.ReleaseMbid is not null ? " · [capa disponível]" : "";
                    return $"{s.Title} — {s.Artist}{albumPart}{yearPart}{coverPart}";
                })
                .ToList();

            SetRecognitionStatus(_mbSuggestions.Count == 0
                ? "Nenhum resultado encontrado no MusicBrainz."
                : $"{_mbSuggestions.Count} sugestão(ões) encontrada(s). Nada foi aplicado automaticamente.");
        }
        catch (OperationCanceledException)
        {
            SetRecognitionStatus("Consulta ao MusicBrainz cancelada.");
        }
        catch (MusicBrainzException ex)
        {
            SetRecognitionStatus(ex.Message);
        }
        finally
        {
            RecognitionView.MbConsentCheck.IsChecked = false;
            if (_metadataRequestCts == cts) _metadataRequestCts = null;
            cts.Dispose();
            UpdateRecognitionButtons();
        }
    }

    private void CancelMetadataRequest(string? message)
    {
        var cts = _metadataRequestCts;
        _metadataRequestCts = null;
        if (cts is not null)
        {
            cts.Cancel(); // The operation owns disposal in its finally block.
        }
        if (!string.IsNullOrEmpty(message)) SetRecognitionStatus(message);
        UpdateRecognitionButtons();
    }

    private void ApplySelectedMusicBrainzSuggestion()
    {
        var idx = RecognitionView.MbResultsList.SelectedIndex;
        if (idx < 0 || idx >= _mbSuggestions.Count) return;
        var s = _mbSuggestions[idx];
        RecognitionView.MetaTitleBox.Text = s.Title;
        RecognitionView.MetaArtistBox.Text = s.Artist;
        if (!string.IsNullOrWhiteSpace(s.Album)) RecognitionView.MetaAlbumBox.Text = s.Album;
        SetRecognitionStatus("Campos preenchidos com a sugestão. Revise e clique em Salvar metadados neste perfil.");
    }

    private async Task FetchCoverArtForSelectionAsync()
    {
        if (IsCurrentScopeProtected())
        {
            SetRecognitionStatus("Busca de capas bloqueada em perfil protegido.");
            return;
        }
        var idx = RecognitionView.MbResultsList.SelectedIndex;
        if (idx < 0 || idx >= _mbSuggestions.Count || _mbSuggestions[idx].ReleaseMbid is not { } releaseMbid)
        {
            SetRecognitionStatus("Selecione um resultado com lançamento válido para buscar a capa.");
            return;
        }
        var targetTrack = SelectedRecognitionMetaTrack();
        if (targetTrack is null)
        {
            SetRecognitionStatus("Selecione a faixa da biblioteca que receberá a capa.");
            return;
        }

        var scope = CaptureLibraryScope();
        CancelMetadataRequest(null);
        var cts = new CancellationTokenSource();
        _metadataRequestCts = cts;
        UpdateRecognitionButtons();
        SetRecognitionStatus("Baixando capa frontal validada do Cover Art Archive (HTTPS)...");

        try
        {
            var art = await _coverArt.FetchFrontCoverAsync(releaseMbid, cts.Token);
            if (!ValidateLibraryScope(scope) || IsCurrentScopeProtected()) return;

            cts.Token.ThrowIfCancellationRequested();
            if (SelectedRecognitionMetaTrack()?.RecordingId != targetTrack.RecordingId) return;
            var bitmap = LibraryFiles.ReadCoverBytes(art.Bytes);
            _pendingExternalCover = bitmap;
            _pendingExternalCoverTrackId = targetTrack.RecordingId;
            RecognitionView.ExternalCoverPreview.Source = bitmap;
            RecognitionView.ExternalCoverPreview.Visibility = Visibility.Visible;
            RecognitionView.CoverStatusText.Text =
                $"Capa validada ({art.Width}×{art.Height} px, {art.ContentType}). Revise e clique em Aplicar capa neste perfil.";
            SetRecognitionStatus("Prévia da capa pronta. Nada foi salvo ainda.");
        }
        catch (OperationCanceledException)
        {
            SetRecognitionStatus("Download da capa cancelado.");
        }
        catch (Exception ex) when (ex is MusicBrainzException or LibraryBackupException)
        {
            SetRecognitionStatus(ex.Message);
        }
        catch
        {
            SetRecognitionStatus("Não foi possível validar a imagem recebida do Cover Art Archive.");
        }
        finally
        {
            if (_metadataRequestCts == cts) _metadataRequestCts = null;
            cts.Dispose();
            UpdateRecognitionButtons();
        }
    }

    private void ApplyPendingExternalCover()
    {
        var scope = CaptureLibraryScope();
        if (!ValidateLibraryScope(scope) || IsCurrentScopeProtected()) return;
        if (_pendingExternalCover is null || SelectedRecognitionMetaTrack() is not { } track) return;
        if (_pendingExternalCoverTrackId is not null && _pendingExternalCoverTrackId != track.RecordingId)
        {
            SetRecognitionStatus("A faixa selecionada mudou. Busque a capa novamente para esta faixa.");
            return;
        }
        try
        {
            LibraryFiles.SaveCover(scope.Key, track.RecordingId, _pendingExternalCover);
            _coverCache[track.RecordingId] = _pendingExternalCover;
            ClearPendingExternalCover("Capa salva neste perfil pelo editor existente.");
            ShowLibraryTrackEditor();
            RefreshNowPlayingUi();
        }
        catch (Exception ex) when (LibraryFiles.IsFileError(ex))
        {
            SetRecognitionStatus("Não foi possível salvar a capa no perfil atual.");
        }
    }

    private void ClearPendingExternalCover(string statusMessage)
    {
        _pendingExternalCover = null;
        _pendingExternalCoverTrackId = null;
        RecognitionView.ExternalCoverPreview.Source = null;
        RecognitionView.ExternalCoverPreview.Visibility = Visibility.Collapsed;
        if (!string.IsNullOrEmpty(statusMessage))
        {
            RecognitionView.CoverStatusText.Text = statusMessage;
            SetRecognitionStatus(statusMessage);
        }
        UpdateRecognitionButtons();
    }

    // ===== Serviços oficiais =====

    private void FillServiceQueryFromTrack()
    {
        var track = SelectedRecognitionMetaTrack()
            ?? (_queue.Current is not null ? _byRecId.GetValueOrDefault(_queue.Current.RecordingId) : null);
        if (track is null)
        {
            SetRecognitionStatus("Selecione uma faixa primeiro.");
            return;
        }
        RecognitionView.ServiceQueryBox.Text = RecognitionPrivacySanitizer.BuildTrackQuery(track.Title, track.Artist);
        RebuildServiceLinkPreview();
    }

    private void ServiceButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button btn || btn.Tag is not string raw ||
            !Enum.TryParse<OfficialMusicService>(raw, ignoreCase: true, out var service))
        {
            return;
        }
        _selectedOfficialService = service;
        RebuildServiceLinkPreview();
    }

    private void RebuildServiceLinkPreview()
    {
        var view = RecognitionView;
        if (IsCurrentScopeProtected())
        {
            _pendingServicePreview = null;
            view.ServicePreviewUrlBox.Text = string.Empty;
            view.ServiceDisclosureText.Text = "Links externos estão bloqueados em perfil protegido.";
            view.ServiceWarningText.Visibility = Visibility.Collapsed;
            UpdateRecognitionButtons();
            return;
        }

        if (string.IsNullOrWhiteSpace(view.ServiceQueryBox.Text))
        {
            _pendingServicePreview = null;
            view.ServicePreviewUrlBox.Text = string.Empty;
            view.ServiceDisclosureText.Text = "Digite um título ou artista público para visualizar a prévia do link oficial.";
            view.ServiceWarningText.Visibility = Visibility.Collapsed;
            UpdateRecognitionButtons();
            return;
        }

        try
        {
            var preview = OfficialServiceLinks.BuildPreview(_selectedOfficialService, view.ServiceQueryBox.Text);
            _pendingServicePreview = preview;
            view.ServiceDisclosureText.Text = preview.DisclosureText;
            view.ServicePreviewUrlBox.Text = preview.Url;
            view.ServiceWarningText.Text = preview.Warning;
            view.ServiceWarningText.Visibility = preview.HadRemovedData ? Visibility.Visible : Visibility.Collapsed;
        }
        catch (ArgumentException ex)
        {
            _pendingServicePreview = null;
            view.ServicePreviewUrlBox.Text = string.Empty;
            view.ServiceDisclosureText.Text = ex.Message;
            view.ServiceWarningText.Visibility = Visibility.Collapsed;
        }
        UpdateRecognitionButtons();
    }

    private void OpenPreviewedServiceLink()
    {
        if (IsCurrentScopeProtected() || _pendingServicePreview is not { } preview) return;
        if (!OfficialServiceLinks.IsAllowedOfficialHttpsUrl(preview.Url))
        {
            SetRecognitionStatus("URL bloqueada pela lista oficial HTTPS.");
            return;
        }

        var confirm = MessageBox.Show(
            this,
            $"{preview.DisclosureText}\n\nURL: {preview.Url}\n\nDeseja abrir no navegador padrão?",
            $"Abrir {preview.ServiceName}",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question,
            MessageBoxResult.No);
        if (confirm != MessageBoxResult.Yes) return;

        if (IsCurrentScopeProtected()) return;
        try
        {
            Process.Start(new ProcessStartInfo(preview.Url) { UseShellExecute = true });
            SetRecognitionStatus($"Link oficial de {preview.ServiceName} aberto no navegador.");
        }
        catch
        {
            SetRecognitionStatus("Não foi possível abrir o navegador padrão. Use Copiar link oficial.");
        }
    }

    private void CopyServicePreviewLink()
    {
        if (IsCurrentScopeProtected() || _pendingServicePreview is not { } preview) return;
        CopyToClipboard(preview.Url, $"Link oficial de {preview.ServiceName} copiado.");
    }

    private void SetRecognitionStatus(string message)
    {
        var status = RecognitionView.StatusText;
        status.Text = message;
        if (status.IsVisible)
        {
            FrameworkElementAutomationPeer.CreatePeerForElement(status)?.RaiseAutomationEvent(AutomationEvents.LiveRegionChanged);
        }
        if (message.Length > 0) SetStatus(message);
    }
}
