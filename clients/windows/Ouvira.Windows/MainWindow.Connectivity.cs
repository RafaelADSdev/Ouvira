using System.IO;
using System.Net;
using System.Text;
using System.Windows;
using System.Windows.Automation.Peers;
using Microsoft.Win32;
using Ouvira.Windows.Core;
using Ouvira.Windows.Services;

namespace Ouvira.Windows;

public partial class MainWindow
{
    private readonly PcLibraryServer _pcLibraryServer = new();
    private readonly List<PcLibraryTrackInput> _pcSelectedFiles = [];
    private readonly HashSet<string> _pcSelectedPaths = new(StringComparer.OrdinalIgnoreCase);

    private FriendSelectionExportPreview? _friendExportPreview;
    private int _friendExportQueueVersion = -1;
    private LibraryScopeStamp? _friendExportScope;

    private FriendSelection? _friendImportSelection;
    private SharedSelectionPreview? _friendImportPreview;
    private string? _friendImportJson;
    private LibraryScopeStamp? _friendImportScope;
    private bool _pcServerClosing;

    private void InitializeConnectivity()
    {
        var view = ConnectivityView;

        _pcLibraryServer.StateChanged += reason => Dispatcher.BeginInvoke(() =>
        {
            if (_pcServerClosing) return;
            RefreshPcLibraryUi();
            if (reason == "paired") SetConnectivityStatus("Dispositivo pareado com a Biblioteca do PC.");
            else if (reason == "left") SetConnectivityStatus("Um dispositivo encerrou o vínculo.");
        });

        view.PickFilesBtn.Click += (_, _) => PickPcLibraryFiles();
        view.ClearFilesBtn.Click += (_, _) => ClearPcLibraryFiles();
        view.RefreshIpsBtn.Click += (_, _) => RefreshPrivateIps();
        view.ConsentCheck.Click += (_, _) => UpdatePcLibraryButtons();
        view.PrivateIpCombo.SelectionChanged += (_, _) => UpdatePcLibraryButtons();
        view.StartServerBtn.Click += async (_, _) => await StartPcLibraryServerAsync();
        view.NewCodeBtn.Click += (_, _) => RegeneratePcLibraryCode();
        view.DisconnectAllBtn.Click += (_, _) => DisconnectAllPcLibraryClients();
        view.RevokeStopBtn.Click += async (_, _) => await StopPcLibraryServerAsync("Compartilhamento revogado e encerrado.");

        view.CopyUrlBtn.Click += (_, _) => CopyToClipboard(view.ShareUrlBox.Text, "Endereço HTTPS com impressão SHA-256 copiado.");
        view.CopyFingerprintBtn.Click += (_, _) => CopyToClipboard(view.FingerprintBox.Text, "Impressão SHA-256 copiada.");
        view.CopyCodeBtn.Click += (_, _) => CopyToClipboard(view.PairCodeBox.Text, "Código temporário copiado.");

        view.PreviewExportBtn.Click += (_, _) => PreviewFriendSelectionExport();
        view.ConfirmExportBtn.Click += (_, _) => ConfirmFriendSelectionExport();
        view.ClearExportPreviewBtn.Click += (_, _) => ClearFriendExportPreview("Prévia de exportação limpa.");

        view.OpenImportFileBtn.Click += (_, _) => OpenFriendSelectionFile();
        view.ApplyImportBtn.Click += (_, _) => ApplyFriendSelectionImport();
        view.ClearImportPreviewBtn.Click += (_, _) => ClearFriendImportPreview("Prévia de importação limpa.");

        RefreshPrivateIps();
        RefreshPcLibraryUi();
        RefreshConnectivityScope();
    }

    private void OnConnectivityTick()
    {
        if (!_pcLibraryServer.IsRunning && ConnectivityView.RevokeStopBtn.IsEnabled)
        {
            RefreshPcLibraryUi();
            SetConnectivityStatus("Sessão da Biblioteca do PC encerrada ou expirada.");
            return;
        }
        if (_activeSection == "connectivity" && _pcLibraryServer.IsRunning)
        {
            RefreshPcLibraryTimersOnly();
        }
    }

    private void RefreshConnectivityUi()
    {
        RefreshConnectivityScope();
        RefreshPcLibraryUi();
    }

    private void RefreshConnectivityScope()
    {
        ConnectivityView.ScopeText.Text = $"Escopo ativo: {_activeReplayScope.DisplayLabel} (seleções funcionam também no modo visitante e sem servidor)";
    }

    private void ResetConnectivityForScopeChange()
    {
        ClearFriendExportPreview("Prévia limpa após mudança de perfil.");
        ClearFriendImportPreview("Prévia limpa após mudança de perfil.");
        RefreshConnectivityScope();

        if (_pcLibraryServer.IsRunning)
        {
            _ = _pcLibraryServer.StopAsync();
            ConnectivityView.ConsentCheck.IsChecked = false;
            RefreshPcLibraryUi();
            SetConnectivityStatus("Biblioteca do PC desativada automaticamente pela mudança de perfil.");
        }
    }

    private async Task ShutdownConnectivityAsync()
    {
        _pcServerClosing = true;
        _pcSelectedFiles.Clear();
        _pcSelectedPaths.Clear();
        try { await _pcLibraryServer.DisposeAsync(); } catch { }
    }

    private void RefreshPrivateIps()
    {
        var combo = ConnectivityView.PrivateIpCombo;
        var previous = combo.SelectedItem as string;
        var ips = PcLibraryNetwork.ListPrivateIpv4Addresses().Select(ip => ip.ToString()).ToList();
        combo.ItemsSource = ips;
        if (ips.Count == 0)
        {
            combo.SelectedIndex = -1;
            SetConnectivityStatus("Nenhum IPv4 privado (RFC1918) encontrado em interfaces ativas.");
        }
        else
        {
            combo.SelectedItem = previous is not null && ips.Contains(previous) ? previous : ips[0];
        }
        UpdatePcLibraryButtons();
    }

    private void PickPcLibraryFiles()
    {
        var dlg = new OpenFileDialog
        {
            Title = "Escolher arquivos de áudio locais para compartilhar",
            Multiselect = true,
            CheckFileExists = true,
            DereferenceLinks = false,
            Filter = "Áudio local (*.mp3;*.wav;*.m4a;*.aac;*.flac;*.wma;*.ogg;*.opus)|*.mp3;*.wav;*.m4a;*.aac;*.flac;*.wma;*.ogg;*.opus",
        };
        if (dlg.ShowDialog(this) != true) return;

        var added = 0;
        var skipped = 0;
        foreach (var path in dlg.FileNames)
        {
            if (_pcSelectedFiles.Count >= PcLibraryServer.MaxTracks)
            {
                skipped++;
                continue;
            }
            string full;
            try { full = Path.GetFullPath(path); }
            catch { skipped++; continue; }

            if (!_pcSelectedPaths.Add(full)) continue;

            try
            {
                var attrs = File.GetAttributes(full);
                if ((attrs & FileAttributes.ReparsePoint) != 0 || TrackSourceClassifier.IsCloudOnly(attrs))
                {
                    _pcSelectedPaths.Remove(full);
                    skipped++;
                    continue;
                }
            }
            catch
            {
                _pcSelectedPaths.Remove(full);
                skipped++;
                continue;
            }

            var scanned = LibraryScanner.TryCreateTrack(full, StorageSourceKind.Local);
            if (scanned is not null)
            {
                _pcSelectedFiles.Add(new PcLibraryTrackInput(
                    full,
                    scanned.Title,
                    scanned.Artist,
                    scanned.Album,
                    scanned.DurationMs));
            }
            else
            {
                var folder = Path.GetFileName(Path.GetDirectoryName(full) ?? string.Empty);
                var (title, artist, album) = TextLogic.ParseTrackFilename(Path.GetFileName(full), folder);
                _pcSelectedFiles.Add(new PcLibraryTrackInput(full, title, artist, album, 0));
            }
            added++;
        }

        // Alterar o escopo de arquivos encerra sessão ativa por segurança.
        if (added > 0 && _pcLibraryServer.IsRunning)
        {
            _ = _pcLibraryServer.StopAsync();
            ConnectivityView.ConsentCheck.IsChecked = false;
            SetConnectivityStatus("Lista alterada: compartilhamento anterior desativado.");
        }
        else
        {
            SetConnectivityStatus(skipped > 0
                ? $"{added} arquivo(s) adicionado(s). {skipped} ignorado(s) (limite, atalho/link simbólico ou somente na nuvem)."
                : $"{added} arquivo(s) selecionado(s).");
        }

        RefreshPcSelectedFilesList();
        RefreshPcLibraryUi();
    }

    private void ClearPcLibraryFiles()
    {
        _pcSelectedFiles.Clear();
        _pcSelectedPaths.Clear();
        if (_pcLibraryServer.IsRunning)
        {
            _ = _pcLibraryServer.StopAsync();
            ConnectivityView.ConsentCheck.IsChecked = false;
            SetConnectivityStatus("Lista limpa: compartilhamento desativado.");
        }
        RefreshPcSelectedFilesList();
        RefreshPcLibraryUi();
    }

    private void RefreshPcSelectedFilesList()
    {
        var view = ConnectivityView;
        view.SelectedFilesList.ItemsSource = _pcSelectedFiles
            .Select(f => $"{f.Title}{(string.IsNullOrWhiteSpace(f.Artist) ? "" : $" · {f.Artist}")} ({Path.GetFileName(f.FilePath)})")
            .ToList();
        view.FilesSummaryText.Text = _pcSelectedFiles.Count == 0
            ? "Nenhum arquivo escolhido."
            : $"{_pcSelectedFiles.Count} de {PcLibraryServer.MaxTracks} arquivo(s) local(is) selecionado(s).";
    }

    private async Task StartPcLibraryServerAsync()
    {
        var view = ConnectivityView;
        if (view.ConsentCheck.IsChecked != true)
        {
            SetConnectivityStatus("Marque o consentimento antes de ativar o compartilhamento.");
            return;
        }
        if (_pcSelectedFiles.Count == 0)
        {
            SetConnectivityStatus("Escolha pelo menos um arquivo de áudio local.");
            return;
        }
        if (view.PrivateIpCombo.SelectedItem is not string ipText || !IPAddress.TryParse(ipText, out var ip) ||
            !PcLibraryNetwork.IsRfc1918PrivateIpv4(ip))
        {
            SetConnectivityStatus("Selecione um IPv4 privado válido da rede local (RFC1918).");
            return;
        }

        try
        {
            view.StartServerBtn.IsEnabled = false;
            var snap = await _pcLibraryServer.StartAsync(ip, _pcSelectedFiles, PcLibraryServer.DefaultPort);
            RefreshPcLibraryUi();
            SetConnectivityStatus($"Biblioteca do PC ativa em {snap.IpAddress}:{snap.Port} com {snap.TrackCount} faixa(s).");
        }
        catch (Exception ex)
        {
            RefreshPcLibraryUi();
            SetConnectivityStatus(ex.Message);
        }
    }

    private void RegeneratePcLibraryCode()
    {
        try
        {
            _pcLibraryServer.RegeneratePairCode();
            RefreshPcLibraryUi();
            SetConnectivityStatus("Novo código temporário gerado (uso único em até 120 s).");
        }
        catch (Exception ex)
        {
            SetConnectivityStatus(ex.Message);
        }
    }

    private void DisconnectAllPcLibraryClients()
    {
        var count = _pcLibraryServer.RevokeAllTokens();
        RefreshPcLibraryUi();
        SetConnectivityStatus(count > 0
            ? $"{count} aparelho(s) desconectado(s) imediatamente."
            : "Nenhum aparelho pareado no momento.");
    }

    private async Task StopPcLibraryServerAsync(string message)
    {
        await _pcLibraryServer.StopAsync();
        ConnectivityView.ConsentCheck.IsChecked = false;
        RefreshPcLibraryUi();
        SetConnectivityStatus(message);
    }

    private void RefreshPcLibraryUi()
    {
        var view = ConnectivityView;
        var snap = _pcLibraryServer.GetSnapshot();
        if (snap.IsRunning)
        {
            view.ServerStateText.Text = $"Estado: Ativa em https://{snap.IpAddress}:{snap.Port}";
            view.ServerClientsText.Text = $"Dispositivos pareados: {snap.ActiveTokenCount} · Arquivos autorizados: {snap.TrackCount}";
            view.ShareUrlBox.Text = snap.ShareUrl;
            view.FingerprintBox.Text = snap.FingerprintSha256;
            view.PairCodeBox.Text = snap.PairCode ?? "Expirado/usado";
            view.CopyUrlBtn.IsEnabled = true;
            view.CopyFingerprintBtn.IsEnabled = true;
            view.CopyCodeBtn.IsEnabled = snap.PairCode is not null;
            view.NewCodeBtn.IsEnabled = true;
            view.DisconnectAllBtn.IsEnabled = snap.ActiveTokenCount > 0;
            view.RevokeStopBtn.IsEnabled = true;
        }
        else
        {
            view.ServerStateText.Text = "Estado: Desligada";
            view.ServerExpiryText.Text = "Vencimento: —";
            view.ServerClientsText.Text = $"Dispositivos pareados: 0 · Arquivos autorizados: 0";
            view.ShareUrlBox.Text = string.Empty;
            view.FingerprintBox.Text = string.Empty;
            view.PairCodeBox.Text = string.Empty;
            view.PairCodeExpiryText.Text = "Código: inativo";
            view.CopyUrlBtn.IsEnabled = false;
            view.CopyFingerprintBtn.IsEnabled = false;
            view.CopyCodeBtn.IsEnabled = false;
            view.NewCodeBtn.IsEnabled = false;
            view.DisconnectAllBtn.IsEnabled = false;
            view.RevokeStopBtn.IsEnabled = false;
        }

        RefreshPcLibraryTimersOnly();
        UpdatePcLibraryButtons();
    }

    private void RefreshPcLibraryTimersOnly()
    {
        var snap = _pcLibraryServer.GetSnapshot();
        if (!snap.IsRunning) return;

        var now = DateTimeOffset.UtcNow;
        var sessionLeft = snap.ExpiresAtUtc - now;
        ConnectivityView.ServerExpiryText.Text = sessionLeft > TimeSpan.Zero
            ? $"Vencimento da sessão: em {(int)sessionLeft.TotalMinutes} min {sessionLeft.Seconds:D2} s (às {snap.ExpiresAtUtc.ToLocalTime():HH:mm:ss})"
            : "Vencimento da sessão: expirada";

        if (snap.PairCode is not null && snap.PairCodeExpiresAtUtc.HasValue)
        {
            var codeLeft = snap.PairCodeExpiresAtUtc.Value - now;
            ConnectivityView.PairCodeExpiryText.Text = codeLeft > TimeSpan.Zero
                ? $"Código válido por mais {(int)codeLeft.TotalSeconds} s (uso único)"
                : "Código expirado — clique em Gerar novo código.";
        }
        else
        {
            ConnectivityView.PairCodeExpiryText.Text = "Código usado ou expirado — clique em Gerar novo código se precisar parear outro aparelho.";
            ConnectivityView.CopyCodeBtn.IsEnabled = false;
        }
    }

    private void UpdatePcLibraryButtons()
    {
        var view = ConnectivityView;
        var hasIp = view.PrivateIpCombo.SelectedItem is string ip &&
                    IPAddress.TryParse(ip, out var parsed) &&
                    PcLibraryNetwork.IsRfc1918PrivateIpv4(parsed);
        view.StartServerBtn.IsEnabled = !_pcLibraryServer.IsRunning &&
                                        _pcSelectedFiles.Count > 0 &&
                                        hasIp &&
                                        view.ConsentCheck.IsChecked == true;
    }

    private void CopyToClipboard(string text, string okMessage)
    {
        if (string.IsNullOrEmpty(text)) return;
        try
        {
            Clipboard.SetText(text);
            SetConnectivityStatus(okMessage);
        }
        catch
        {
            SetConnectivityStatus("Não foi possível copiar para a área de transferência.");
        }
    }

    // ===== Seleção para amigos v1 (.ouvira.json) =====

    private void PreviewFriendSelectionExport()
    {
        var view = ConnectivityView;
        var scope = CaptureLibraryScope();
        try
        {
            var preview = FriendSelectionCodec.BuildExportPreview(view.ExportNameBox.Text, _queue.Queue);
            _friendExportPreview = preview;
            _friendExportQueueVersion = _queue.QueueVersion;
            _friendExportScope = scope;

            view.ExportPreviewList.ItemsSource = preview.Selection.Body.Items
                .Select((item, idx) => $"{idx + 1}. {item.Title}" +
                    (string.IsNullOrWhiteSpace(item.Artist) ? "" : $" — {item.Artist}") +
                    $" ({TextLogic.MillisText(item.DurationMs)})")
                .ToList();
            view.ExportSummaryText.Text =
                $"Prévia pronta: \"{preview.Selection.Name}\" · {preview.Selection.Body.Items.Count} ocorrência(s) · {preview.ByteCount} bytes (máx. 262144). Revise e clique em Confirmar e exportar...";
            view.ConfirmExportBtn.IsEnabled = true;
            SetConnectivityStatus("Prévia da seleção gerada. Confirme para salvar o arquivo .ouvira.json.");
        }
        catch (SyncValidationException ex)
        {
            ClearFriendExportPreview(ex.Message);
        }
    }

    private void ConfirmFriendSelectionExport()
    {
        if (_friendExportPreview is null || _friendExportScope is null)
        {
            SetConnectivityStatus("Gere a prévia antes de exportar.");
            return;
        }
        if (_friendExportScope.Generation != _libraryScopeGeneration || !IsSelectionScopeActive(_friendExportScope.Key))
        {
            ClearFriendExportPreview("O perfil mudou desde a prévia. Gere uma nova prévia.");
            return;
        }
        if (_friendExportQueueVersion != _queue.QueueVersion)
        {
            ClearFriendExportPreview("A fila mudou desde a prévia. Gere uma nova prévia.");
            return;
        }

        // Revalida o nome atual com o pré-visualizado.
        var currentName = ConnectivityView.ExportNameBox.Text.Trim();
        if (!string.Equals(currentName, _friendExportPreview.Selection.Name, StringComparison.Ordinal))
        {
            ClearFriendExportPreview("O nome mudou desde a prévia. Gere uma nova prévia antes de exportar.");
            return;
        }

        var dlg = new SaveFileDialog
        {
            Title = "Exportar seleção para amigos (.ouvira.json)",
            Filter = "Seleção Ouvira (*.ouvira.json)|*.ouvira.json",
            DefaultExt = ".ouvira.json",
            FileName = SanitizeSuggestedFileName(_friendExportPreview.Selection.Name) + ".ouvira.json",
            OverwritePrompt = true,
        };
        if (dlg.ShowDialog(this) != true) return;

        var confirm = MessageBox.Show(
            this,
            $"Exportar \"{_friendExportPreview.Selection.Name}\" com {_friendExportPreview.Selection.Body.Items.Count} ocorrência(s) ({_friendExportPreview.ByteCount} bytes)?\n\nO arquivo conterá apenas título, artista, álbum e duração.",
            "Confirmar exportação",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question,
            MessageBoxResult.No);
        if (confirm != MessageBoxResult.Yes) return;

        try
        {
            var utf8NoBom = new UTF8Encoding(encoderShouldEmitUTF8Identifier: false);
            File.WriteAllText(dlg.FileName, _friendExportPreview.Json, utf8NoBom);
            SetConnectivityStatus($"Seleção exportada para {Path.GetFileName(dlg.FileName)}.");
        }
        catch (Exception ex)
        {
            SetConnectivityStatus($"Falha ao gravar arquivo: {ex.Message}");
        }
    }

    private void ClearFriendExportPreview(string message)
    {
        _friendExportPreview = null;
        _friendExportQueueVersion = -1;
        _friendExportScope = null;
        var view = ConnectivityView;
        view.ExportPreviewList.ItemsSource = null;
        view.ExportSummaryText.Text = message;
        view.ConfirmExportBtn.IsEnabled = false;
        if (!string.IsNullOrEmpty(message)) SetConnectivityStatus(message);
    }

    private void OpenFriendSelectionFile()
    {
        var dlg = new OpenFileDialog
        {
            Title = "Abrir seleção para amigos (.ouvira.json)",
            Filter = "Seleção Ouvira (*.ouvira.json)|*.ouvira.json|Todos os arquivos (*.*)|*.*",
            CheckFileExists = true,
            DereferenceLinks = false,
        };
        if (dlg.ShowDialog(this) != true) return;

        try
        {
            var selection = FriendSelectionCodec.ParseFile(dlg.FileName);
            var preview = FriendSelectionCodec.MatchAgainstLibrary(selection, _library, IsTrackAuthorizedLocal);
            _friendImportSelection = selection;
            _friendImportPreview = preview;
            _friendImportJson = FriendSelectionCodec.Serialize(selection);
            _friendImportScope = CaptureLibraryScope();
            RenderFriendImportPreview(selection, preview);
            SetConnectivityStatus(ConnectivityView.ImportSummaryText.Text);
        }
        catch (SyncValidationException ex)
        {
            ClearFriendImportPreview($"Arquivo recusado: {ex.Message}");
        }
        catch
        {
            ClearFriendImportPreview("Não foi possível ler o arquivo selecionado.");
        }
    }

    private void RenderFriendImportPreview(FriendSelection selection, SharedSelectionPreview preview)
    {
        var view = ConnectivityView;
        view.ImportSummaryText.Text =
            $"\"{selection.Name}\" · {selection.Body.Items.Count} ocorrência(s): " +
            $"{preview.MatchedCount} OK · {preview.UnavailableCount} ausente(s) · " +
            $"{preview.AmbiguousCount} ambígua(s) · {preview.UnauthorizedCount} não autorizada(s).";

        view.ImportPreviewList.ItemsSource = preview.Items
            .Select((m, idx) =>
            {
                var label = m.Status switch
                {
                    "matched" => "OK",
                    "ambiguous" => "AMBÍGUA",
                    "unauthorized" => "NÃO AUTORIZADA",
                    _ => "AUSENTE",
                };
                var artist = string.IsNullOrWhiteSpace(m.Item.Artist) ? "" : $" — {m.Item.Artist}";
                return $"{idx + 1}. [{label}] {m.Item.Title}{artist} ({TextLogic.MillisText(m.Item.DurationMs)}) · {m.Detail}";
            })
            .ToList();

        view.ApplyImportBtn.IsEnabled = true;
    }

    private void ApplyFriendSelectionImport()
    {
        if (_friendImportSelection is null || _friendImportScope is null || _friendImportJson is null)
        {
            SetConnectivityStatus("Abra um arquivo .ouvira.json primeiro.");
            return;
        }

        // Revalida o perfil/escopo atual.
        if (_friendImportScope.Generation != _libraryScopeGeneration || !IsSelectionScopeActive(_friendImportScope.Key))
        {
            ClearFriendImportPreview("O perfil mudou desde a prévia. Abra o arquivo novamente no perfil atual.");
            return;
        }

        // Revalida todas as ocorrências contra a biblioteca atual.
        var freshPreview = FriendSelectionCodec.MatchAgainstLibrary(_friendImportSelection, _library, IsTrackAuthorizedLocal);
        _friendImportPreview = freshPreview;
        RenderFriendImportPreview(_friendImportSelection, freshPreview);

        if (!freshPreview.CanApplyCleanly)
        {
            SetConnectivityStatus(
                $"Fila atual preservada: {freshPreview.UnavailableCount} ausente(s), {freshPreview.AmbiguousCount} ambígua(s), {freshPreview.UnauthorizedCount} não autorizada(s).");
            return;
        }

        var confirm = MessageBox.Show(
            this,
            $"Substituir a fila atual por \"{_friendImportSelection.Name}\" ({freshPreview.MatchedCount} ocorrência(s) na ordem original)?\n\nA fila atual será guardada em Sessões e retomada.",
            "Confirmar reprodução da seleção",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question,
            MessageBoxResult.No);
        if (confirm != MessageBoxResult.Yes) return;

        // Segunda checagem imediata pós-diálogo caso o perfil tenha mudado.
        if (_friendImportScope.Generation != _libraryScopeGeneration || !IsSelectionScopeActive(_friendImportScope.Key))
        {
            ClearFriendImportPreview("O perfil mudou durante a confirmação. A fila atual foi preservada.");
            return;
        }

        if (_audio.LoadedPath is not null) _queue.PositionMs = _audio.PositionMs;
        var result = _queue.ApplySharedSelection(
            _friendImportSelection.ToSelectionDetail(),
            _library,
            confirmed: true,
            isAuthorizedLocal: IsTrackAuthorizedLocal,
            saveCurrentLabel: "Antes de importar seleção para amigos");

        if (result.Applied)
        {
            LoadCurrent(autoPlay: true, startPositionMs: 0);
            RefreshAllUi();
            SyncConnectState();
        }
        SetConnectivityStatus(result.Message);
    }

    private void ClearFriendImportPreview(string message)
    {
        _friendImportSelection = null;
        _friendImportPreview = null;
        _friendImportJson = null;
        _friendImportScope = null;
        var view = ConnectivityView;
        view.ImportPreviewList.ItemsSource = null;
        view.ImportSummaryText.Text = message;
        view.ApplyImportBtn.IsEnabled = false;
        if (!string.IsNullOrEmpty(message)) SetConnectivityStatus(message);
    }

    private static string SanitizeSuggestedFileName(string name)
    {
        var invalid = Path.GetInvalidFileNameChars();
        var sb = new StringBuilder(name.Length);
        foreach (var ch in name)
        {
            if (Array.IndexOf(invalid, ch) >= 0) sb.Append('_');
            else sb.Append(ch);
        }
        var cleaned = sb.ToString().Trim(' ', '.');
        return string.IsNullOrWhiteSpace(cleaned) ? "selecao" : cleaned;
    }

    private void SetConnectivityStatus(string message)
    {
        var status = ConnectivityView.Status;
        status.Text = message;
        if (status.IsVisible)
        {
            FrameworkElementAutomationPeer.CreatePeerForElement(status)?.RaiseAutomationEvent(AutomationEvents.LiveRegionChanged);
        }
        if (message.Length > 0) SetStatus(message);
    }
}
