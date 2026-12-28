using System.Windows;
using System.Windows.Automation.Peers;
using Ouvira.Windows.Core;
using Ouvira.Windows.Services;

namespace Ouvira.Windows;

public partial class MainWindow
{
    private sealed record QueueRow(Guid? Id, string Label);
    private sealed record SoundMode(Guid? Id, string Label);

    private readonly Dictionary<string, QueueWorkspace> _queueWorkspaces = new(StringComparer.Ordinal);
    private QueueWorkspace _queueWorkspace = new(ReplayScope.GuestScopeKey);
    private AudioPreferences _audioPreferences = new(ReplayScope.GuestScopeKey);
    private AudioEndpoint? _audioEndpoint;
    private Guid? _editingSoundProfile;
    private string? _loadedOccurrenceId;
    private int? _blockedQueueVersion;
    private int _blockedQueueCount;
    private long _nextOutputProbe;
    private bool _probingOutput;
    private bool _refreshingAudioQueues;
    private bool _closingAudioQueueCenter;

    private static string QueueFile(string key) => $"queues-{key}.json";
    private static string AudioFile(string key) => $"audio-{key}.json";

    private void InitializeAudioQueueCenter()
    {
        var view = AudioQueueCenterView;
        view.UniformVolume.Click += (_, _) => SaveAudioPreferences(
            _audioPreferences with { UniformVolume = view.UniformVolume.IsChecked == true });
        view.ProfileMode.SelectionChanged += (_, _) =>
        {
            if (!_refreshingAudioQueues && view.ProfileMode.SelectedItem is SoundMode mode)
                SaveAudioPreferences(_audioPreferences with { ManualProfileId = mode.Id });
        };
        view.Profiles.SelectionChanged += (_, _) =>
        {
            if (!_refreshingAudioQueues) EditSoundProfile(view.Profiles.SelectedItem as SoundProfile);
        };
        view.NewProfile.Click += (_, _) =>
        {
            view.Profiles.SelectedIndex = -1;
            EditSoundProfile(null);
            view.ProfileName.Focus();
        };
        view.SaveProfile.Click += (_, _) => SaveSoundProfile();
        view.DeleteProfile.Click += (_, _) => DeleteSoundProfile();
        view.BindOutput.Click += (_, _) => SetOutputBinding(bind: true);
        view.UnbindOutput.Click += (_, _) => SetOutputBinding(bind: false);

        view.Queues.SelectionChanged += (_, _) =>
        {
            if (_refreshingAudioQueues) return;
            if (view.Queues.SelectedItem is QueueRow row)
                view.QueueName.Text = _queueWorkspace.Queues.FirstOrDefault(queue => queue.Id == row.Id)?.Name ?? "";
            UpdateQueueButtons();
        };
        view.OpenQueue.Click += (_, _) => OpenSavedQueue();
        view.SeeCurrentQueue.Click += (_, _) => Nav_Click(NavQueue, new RoutedEventArgs());
        view.SaveAsQueue.Click += (_, _) => CreateSavedQueue(empty: false);
        view.CreateEmptyQueue.Click += (_, _) => CreateSavedQueue(empty: true);
        view.RenameQueue.Click += (_, _) => RenameSavedQueue();
        view.DeleteQueue.Click += (_, _) => DeleteSavedQueue();
        _audio.ProcessingChanged += RefreshAudioOutputStatus;
    }

    private void LoadAudioQueueScope(QueueContents? legacyGuest = null)
    {
        var key = _activeReplayScope.ScopeKey;
        if (!_queueWorkspaces.TryGetValue(key, out var workspace))
        {
            workspace = SelectionPersistence.Load<QueueWorkspace>(QueueFile(key));
            if (workspace?.ScopeKey != key)
                workspace = new QueueWorkspace(key) { Draft = legacyGuest ?? QueueContents.Empty };
            _queueWorkspaces[key] = workspace;
        }
        _queueWorkspace = workspace;
        var preferences = SelectionPersistence.Load<AudioPreferences>(AudioFile(key));
        _audioPreferences = preferences?.ScopeKey == key ? preferences : new AudioPreferences(key);
        _editingSoundProfile = null;
        AudioQueueCenterView.QueueName.Clear();
        EditSoundProfile(null);
        SetAudioQueueStatus("");
        ApplyAudioPreferences();

        var contents = workspace.Current;
        _blockedQueueCount = contents.CountUnavailable(key, CanRestoreQueueItem);
        _blockedQueueVersion = null;
        if (_blockedQueueCount > 0)
        {
            _queue.RestoreContents(QueueContents.Empty);
            _blockedQueueVersion = _queue.QueueVersion;
            SetAudioQueueStatus($"Retomada bloqueada. {_blockedQueueCount} ocorrência(s) indisponível(is) neste escopo.");
        }
        else
        {
            RestoreQueuePaused(contents);
        }
        RefreshAudioQueueCenter(selectActive: true);
    }

    private bool CanRestoreQueueItem(QueueOccurrence item) =>
        _byRecId.TryGetValue(item.RecordingId, out var track) && ResolveQueuePath(item, track) is not null;

    private bool QueueResumeIsBlocked => _blockedQueueVersion == _queue.QueueVersion;

    private QueueContents CaptureLiveQueue()
    {
        if (_audio.LoadedPath is not null && _loadedOccurrenceId == _queue.Current?.OccurrenceId)
            _queue.PositionMs = _audio.PositionMs;
        return _queue.CaptureContents();
    }

    private QueueWorkspace CaptureWorkspace()
    {
        if (QueueResumeIsBlocked) return _queueWorkspace;
        var workspace = _queueWorkspace;
        if (_blockedQueueVersion is not null)
            workspace = workspace with { ActiveId = null };
        return workspace.Capture(CaptureLiveQueue());
    }

    private void SaveLiveQueue()
    {
        var next = CaptureWorkspace();
        _queueWorkspaces[next.ScopeKey] = _queueWorkspace = next;
        if (!QueueResumeIsBlocked) _blockedQueueVersion = null;
        if (!SelectionPersistence.TrySave(QueueFile(next.ScopeKey), next))
            SetAudioQueueStatus("Não foi possível gravar a fila atual no disco.");
    }

    private void StopAudioForQueueChange()
    {
        if (_audio.IsPlaying && _audio.LoadedPath is not null &&
            _replayTracker.OnPause(_audio.PositionMs, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()) > 0)
            _replayDirty = true;
        _audio.Unload();
        _loadedOccurrenceId = null;
        _replayTracker.ClearTrack();
    }

    private void RestoreQueuePaused(QueueContents contents)
    {
        _queue.RestoreContents(contents);
        if (_queue.Current is { } current && _byRecId.TryGetValue(current.RecordingId, out var track) &&
            ResolveQueuePath(current, track) is { } path && _audio.Load(path, _queue.PositionMs))
        {
            _loadedOccurrenceId = current.OccurrenceId;
        }
    }

    private bool ValidateAudioQueueScope(LibraryScopeStamp scope)
    {
        if (scope.Generation == _libraryScopeGeneration && IsSelectionScopeActive(scope.Key)) return true;
        SetAudioQueueStatus("O perfil mudou. Selecione a fila ou o perfil de som novamente.");
        return false;
    }

    private bool CommitQueueWorkspace(LibraryScopeStamp scope, QueueWorkspace next, bool load)
    {
        if (!ValidateAudioQueueScope(scope) || next.ScopeKey != scope.Key) return false;
        var missing = load ? next.Current.CountUnavailable(scope.Key, CanRestoreQueueItem) : 0;
        if (missing > 0)
        {
            SetAudioQueueStatus($"Retomada bloqueada. {missing} ocorrência(s) deixaram de estar disponíveis.");
            return false;
        }
        if (!SelectionPersistence.TrySave(QueueFile(scope.Key), next))
        {
            SetAudioQueueStatus("Não foi possível gravar as filas. A operação foi cancelada.");
            return false;
        }
        _queueWorkspaces[scope.Key] = _queueWorkspace = next;
        if (load)
        {
            _blockedQueueVersion = null;
            StopAudioForQueueChange();
            PersistReplay(force: true);
            RestoreQueuePaused(next.Current);
        }
        RefreshQueueUi();
        RefreshSessionsUi();
        RefreshNowPlayingUi();
        RefreshAudioQueueCenter(selectActive: load);
        SyncConnectState();
        return true;
    }

    private void OpenSavedQueue()
    {
        if (AudioQueueCenterView.Queues.SelectedItem is not QueueRow row) return;
        var scope = CaptureLibraryScope();
        if (!ValidateAudioQueueScope(scope)) return;
        var workspace = CaptureWorkspace();
        var next = workspace.TrySwitch(row.Id, scope.Key, workspace.Current, CanRestoreQueueItem, out var unavailable);
        if (next is null)
        {
            SetAudioQueueStatus(unavailable > 0
                ? $"Retomada bloqueada. {unavailable} ocorrência(s) indisponível(is) neste escopo. A fila atual foi mantida."
                : "A fila selecionada deixou de estar disponível.");
            return;
        }
        if (CommitQueueWorkspace(scope, next, load: true))
        {
            var name = next.Queues.FirstOrDefault(queue => queue.Id == row.Id)?.Name ?? "Sem nome";
            SetAudioQueueStatus($"Fila \"{name}\" aberta em pausa.");
        }
    }

    private void CreateSavedQueue(bool empty)
    {
        var scope = CaptureLibraryScope();
        if (!ValidateAudioQueueScope(scope)) return;
        var name = AudioQueueCenterView.QueueName.Text.Trim();
        var workspace = CaptureWorkspace();
        if (!workspace.CanUseName(name))
        {
            SetAudioQueueStatus("Informe um nome diferente, de 1 a 80 caracteres.");
            return;
        }
        if (!empty && _queue.Queue.Count == 0)
        {
            SetAudioQueueStatus("A fila atual está vazia. Use Criar fila vazia.");
            return;
        }
        var next = workspace.Create(name, empty ? QueueContents.Empty : workspace.Current);
        if (CommitQueueWorkspace(scope, next, load: empty))
        {
            RefreshAudioQueueCenter(selectActive: true);
            SetAudioQueueStatus($"Fila \"{name}\" criada.");
        }
    }

    private void RenameSavedQueue()
    {
        if (AudioQueueCenterView.Queues.SelectedItem is not QueueRow { Id: { } id }) return;
        var scope = CaptureLibraryScope();
        var name = AudioQueueCenterView.QueueName.Text.Trim();
        var workspace = CaptureWorkspace();
        if (!workspace.CanUseName(name, id))
        {
            SetAudioQueueStatus("Informe um nome diferente, de 1 a 80 caracteres.");
            return;
        }
        if (CommitQueueWorkspace(scope, workspace.Rename(id, name), load: false))
            SetAudioQueueStatus($"Fila renomeada para \"{name}\".");
    }

    private void DeleteSavedQueue()
    {
        if (AudioQueueCenterView.Queues.SelectedItem is not QueueRow { Id: { } id } ||
            _queueWorkspace.Queues.FirstOrDefault(queue => queue.Id == id) is not { } item) return;
        var scope = CaptureLibraryScope();
        if (MessageBox.Show(this, $"Excluir a fila \"{item.Name}\"?", "Excluir fila", MessageBoxButton.YesNo,
                MessageBoxImage.Warning, MessageBoxResult.No) != MessageBoxResult.Yes ||
            !ValidateAudioQueueScope(scope)) return;
        var workspace = CaptureWorkspace();
        var deletingBlockedActive = QueueResumeIsBlocked && workspace.ActiveId == id;
        var next = workspace.Remove(id, deletingBlockedActive ? QueueContents.Empty : workspace.Current);
        if (CommitQueueWorkspace(scope, next, load: deletingBlockedActive))
            SetAudioQueueStatus($"Fila \"{item.Name}\" excluída.");
    }

    private void RefreshAudioQueueCenter(bool selectActive = false)
    {
        var view = AudioQueueCenterView;
        var selected = selectActive ? _queueWorkspace.ActiveId : (view.Queues.SelectedItem as QueueRow)?.Id;
        var active = _queueWorkspace.Queues.FirstOrDefault(queue => queue.Id == _queueWorkspace.ActiveId);
        _refreshingAudioQueues = true;
        try
        {
            view.ScopeText.Text = _activeReplayScope.DisplayLabel;
            view.ActiveQueue.Text = $"Fila ativa · {active?.Name ?? "Sem nome"}";
            view.QueueResume.Text = QueueResumeIsBlocked
                ? $"Retomada bloqueada · {_blockedQueueCount} ocorrência(s) indisponível(is)."
                : $"{_queue.Queue.Count} ocorrência(s) na fila atual";
            var rows = new List<QueueRow> { new(null, "Fila sem nome") };
            rows.AddRange(_queueWorkspace.Queues.Select(queue => new QueueRow(queue.Id,
                $"{queue.Name} · {(queue.Id == _queueWorkspace.ActiveId && !QueueResumeIsBlocked ? _queue.Queue.Count : queue.Contents.Items.Count)} ocorrência(s)")));
            view.Queues.ItemsSource = rows;
            view.Queues.SelectedItem = rows.FirstOrDefault(row => row.Id == selected) ?? rows[0];
            if (selectActive) view.QueueName.Text = active?.Name ?? "";
            view.UniformVolume.IsChecked = _audioPreferences.UniformVolume;
            var modes = new List<SoundMode> { new(null, "Automático por saída") };
            modes.AddRange(_audioPreferences.Profiles.Select(profile => new SoundMode(profile.Id, $"Manual · {profile.Name}")));
            view.ProfileMode.ItemsSource = modes;
            view.ProfileMode.SelectedItem = modes.FirstOrDefault(mode => mode.Id == _audioPreferences.ManualProfileId) ?? modes[0];
            view.Profiles.ItemsSource = _audioPreferences.Profiles;
            view.Profiles.SelectedItem = _audioPreferences.Profiles.FirstOrDefault(profile => profile.Id == _editingSoundProfile);
        }
        finally { _refreshingAudioQueues = false; }
        UpdateQueueButtons();
        RefreshAudioOutputStatus();
    }

    private void UpdateQueueButtons()
    {
        var view = AudioQueueCenterView;
        var row = view.Queues.SelectedItem as QueueRow;
        view.OpenQueue.IsEnabled = row is not null && (row.Id != _queueWorkspace.ActiveId || QueueResumeIsBlocked);
        view.RenameQueue.IsEnabled = view.DeleteQueue.IsEnabled = row?.Id is not null;
        view.SaveAsQueue.IsEnabled = _queue.Queue.Count > 0;
    }

    private void EditSoundProfile(SoundProfile? profile)
    {
        _editingSoundProfile = profile?.Id;
        var view = AudioQueueCenterView;
        view.ProfileName.Text = profile?.Name ?? "";
        var equalizer = profile?.Equalizer.Clamp() ?? new EqualizerSettings();
        view.Bass.Value = equalizer.Bass;
        view.Mid.Value = equalizer.Mid;
        view.Treble.Value = equalizer.Treble;
        RefreshAudioOutputStatus();
    }

    private void SaveSoundProfile()
    {
        var view = AudioQueueCenterView;
        var name = view.ProfileName.Text.Trim();
        if (name.Length is < 1 or > 80 || _audioPreferences.Profiles.Any(profile => profile.Id != _editingSoundProfile &&
            string.Equals(profile.Name, name, StringComparison.OrdinalIgnoreCase)))
        {
            SetAudioQueueStatus("Informe um nome de perfil diferente, de 1 a 80 caracteres.");
            return;
        }
        var id = _editingSoundProfile ?? Guid.NewGuid();
        var profile = new SoundProfile(id, name, new EqualizerSettings(view.Bass.Value, view.Mid.Value, view.Treble.Value));
        var profiles = _audioPreferences.Profiles.ToList();
        var index = profiles.FindIndex(item => item.Id == id);
        if (index < 0) profiles.Add(profile);
        else profiles[index] = profile;
        if (!SaveAudioPreferences(_audioPreferences with { Profiles = profiles })) return;
        EditSoundProfile(profile);
        RefreshAudioQueueCenter();
        SetAudioQueueStatus($"Perfil de som \"{profile.Name}\" salvo.");
    }

    private void DeleteSoundProfile()
    {
        if (_editingSoundProfile is not { } id ||
            _audioPreferences.Profiles.FirstOrDefault(profile => profile.Id == id) is not { } item) return;
        var scope = CaptureLibraryScope();
        if (MessageBox.Show(this, $"Excluir o perfil de som \"{item.Name}\"?", "Excluir perfil de som",
                MessageBoxButton.YesNo, MessageBoxImage.Warning, MessageBoxResult.No) != MessageBoxResult.Yes ||
            !ValidateAudioQueueScope(scope)) return;
        var next = _audioPreferences with
        {
            Profiles = _audioPreferences.Profiles.Where(profile => profile.Id != id).ToArray(),
            ManualProfileId = _audioPreferences.ManualProfileId == id ? null : _audioPreferences.ManualProfileId,
            OutputProfiles = _audioPreferences.OutputProfiles.Where(binding => binding.Value != id).ToDictionary(),
        };
        if (!SaveAudioPreferences(next)) return;
        EditSoundProfile(null);
        SetAudioQueueStatus($"Perfil de som \"{item.Name}\" excluído.");
    }

    private void SetOutputBinding(bool bind)
    {
        if (_audioEndpoint is not { } output || (bind && _editingSoundProfile is null)) return;
        var bindings = new Dictionary<string, Guid>(_audioPreferences.OutputProfiles);
        if (bind) bindings[output.Id] = _editingSoundProfile!.Value;
        else bindings.Remove(output.Id);
        if (SaveAudioPreferences(_audioPreferences with { OutputProfiles = bindings, ManualProfileId = bind ? null : _audioPreferences.ManualProfileId }))
            SetAudioQueueStatus(bind ? $"Perfil vinculado a \"{output.Name}\"." : "Vínculo da saída removido.");
    }

    private bool SaveAudioPreferences(AudioPreferences next)
    {
        var scope = CaptureLibraryScope();
        if (!ValidateAudioQueueScope(scope) || next.ScopeKey != scope.Key) return false;
        if (!SelectionPersistence.TrySave(AudioFile(scope.Key), next))
        {
            RefreshAudioQueueCenter();
            SetAudioQueueStatus("Não foi possível gravar os ajustes de áudio.");
            return false;
        }
        _audioPreferences = next;
        ApplyAudioPreferences();
        RefreshAudioQueueCenter();
        return true;
    }

    private void ApplyAudioPreferences() => _audio.SetProcessing(_audioPreferences.UniformVolume,
        _audioPreferences.ResolveProfile(_audioEndpoint?.Id)?.Equalizer ?? new EqualizerSettings(), _audioEndpoint?.Id);

    private async void ProbeAudioOutput()
    {
        if (_closingAudioQueueCenter || _probingOutput || Environment.TickCount64 < _nextOutputProbe) return;
        _nextOutputProbe = Environment.TickCount64 + 2000;
        _probingOutput = true;
        try
        {
            var output = await Task.Run(WasapiOutput.FindDefault);
            if (_closingAudioQueueCenter || output == _audioEndpoint) return;
            _audioEndpoint = output;
            ApplyAudioPreferences();
            RefreshAudioOutputStatus();
        }
        finally { _probingOutput = false; }
    }

    private void RefreshAudioOutputStatus()
    {
        var view = AudioQueueCenterView;
        var profile = _audioPreferences.ResolveProfile(_audioEndpoint?.Id);
        view.OutputText.Text = _audioEndpoint is { } output
            ? $"Saída padrão · {output.Name}"
            : "Saída automática indisponível. É possível escolher um perfil manual.";
        var processing = profile is null ? _audio.ProcessingStatus : $"Perfil ativo · {profile.Name}. {_audio.ProcessingStatus}";
        if (view.ProcessingText.Text != processing)
        {
            view.ProcessingText.Text = processing;
            AnnounceAudioQueueText(view.ProcessingText);
        }
        view.DeleteProfile.IsEnabled = _editingSoundProfile is not null;
        view.BindOutput.IsEnabled = _audioEndpoint is not null && _editingSoundProfile is not null;
        view.UnbindOutput.IsEnabled = _audioEndpoint is not null && _audioPreferences.OutputProfiles.ContainsKey(_audioEndpoint.Id);
    }

    private void SetAudioQueueStatus(string message)
    {
        var status = AudioQueueCenterView.Status;
        if (status.Text == message) return;
        status.Text = message;
        AnnounceAudioQueueText(status);
        if (message.Length > 0) SetStatus(message);
    }

    private static void AnnounceAudioQueueText(System.Windows.Controls.TextBlock text)
    {
        if (text.IsVisible)
            FrameworkElementAutomationPeer.CreatePeerForElement(text)?.RaiseAutomationEvent(AutomationEvents.LiveRegionChanged);
    }
}
