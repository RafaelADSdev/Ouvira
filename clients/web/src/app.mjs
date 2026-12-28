import {
  QueueEngine,
  activeLyricIndex,
  filterTracks,
  folded,
  makeRecordingId,
  millisText,
  parseLyrics,
  parseTrackFilename,
} from './logic.mjs';
import {
  AudioEngine,
  synthesizeDemoWavBlob,
} from './audio-engine.mjs';
import {
  listSavedDirectoryHandles,
  loadCheckpoint,
  loadHostSessionMeta,
  loadPrefs,
  removeDirectoryHandle,
  saveDirectoryHandle,
  saveHostSessionMeta,
  savePrefs,
} from './storage.mjs';
import {
  ConnectHostClient,
  ConnectRemoteClient,
  makeCommandId,
} from './connect-client.mjs';
import { renderQrSvg } from './qr.mjs';
import {
  applyConfirmedQueueRecovery,
  WEB_VERSION,
  buildQueueDocumentFromEngine,
  planQueueRecovery,
  redactSecrets,
  repeatFromMedia3,
} from './sync-contract.mjs';
import {
  OuviraSyncClient,
  loadTrustedSyncConfig,
} from './sync-client.mjs';
import {
  OuviraCloudRemoteClient,
  buildCloudPlaybackState,
} from './cloud-remote.mjs';
import {
  OuviraGroupShareClient,
  SHARE_MAX_BODY_BYTES,
  SHARE_MAX_NAME_LEN,
  buildShareDraftFromQueue,
  formatShareErrorPt,
  groupRoleLabel,
  isTrackLocallyAuthorized,
  planShareRecovery,
  validateShareBody,
  validateShareName,
} from './group-share.mjs';
import {
  ListeningInsightsManager,
  formatDurationPt,
} from './listening-insights.mjs';
import {
  CSV_FIELDS,
  ImportFileError,
  ImportMatchKind,
  ImportMatcher,
  PlaylistIntegrationsStore,
  applyConfirmedImportPlayback,
  filterPlaylistEntries,
  filterSavedPlaylists,
  parseImportFile,
  planImportedPlaylistPlayback,
  readImportBackup,
  sanitizeImportFileName,
  songAsImportChoice,
  trackDisplayLabel,
} from './playlist-integrations.mjs';
import {
  AvailabilityStatus,
  BatchStatus,
  DownloadItemStatus,
  OfflineDownloadError,
  OfflineDownloadsManager,
  applyConfirmedOfflinePlayback,
  filterManagedCopies,
  formatBytesPt,
  isLocalAuthorizedAudioSource,
  planOfflineOnlyPlayback,
} from './offline-downloads.mjs';
import { DjStore } from './dj-store.mjs';
import { DjView } from './dj-view.mjs';
import { applyDjPlayback, DjAudio, prepareDjPlayback, restoreBeforeDj } from './dj-playback.mjs';
import { LibraryStore } from './library-store.mjs';
import { LibraryView } from './library-view.mjs';
import { AudioCenter } from './audio-center.mjs';
import { NamedQueues, captureNamedQueue, prepareNamedPlayback } from './named-queues.mjs';
import { NamedQueueView } from './named-queue-view.mjs';
import { FriendSelectionView } from './friend-selection-view.mjs';
import { RemotePlaybackController } from './remote-playback.mjs';
import { RecognitionView } from './recognition-view.mjs';
import {
  describeEmptyState,
  filterNavGroups,
  findNavItem,
  nextNavFocusIndex,
} from './nav-catalog.mjs';
import {
  DEFAULT_GROUP_PAGE_SIZE,
  DEFAULT_QUEUE_PAGE_SIZE,
  DEFAULT_TRACK_PAGE_SIZE,
  DurationProbeQueue,
  TrackSearchIndex,
  pageForItemIndex,
  slicePage,
} from './list-window.mjs';
import {
  buildAboutDiagnosticsModel,
  buildFirstUseGuide,
  isWelcomeDismissed,
  probeLocalCapabilities,
  setWelcomeDismissed,
  shouldShowFirstUseGuide,
} from './welcome-diagnostics.mjs';

const AUDIO_EXTS = new Set(['.mp3', '.wav', '.ogg', '.m4a', '.aac', '.flac', '.opus', '.webm']);
const COVER_GRADIENTS = [
  'linear-gradient(135deg,#5a3e9e,#1f1b38)',
  'linear-gradient(135deg,#8d5fb5,#2c234d)',
  'linear-gradient(135deg,#3e649e,#1c213c)',
  'linear-gradient(135deg,#9b4d7c,#2b1c39)',
  'linear-gradient(135deg,#4f7a85,#1b2833)',
  'linear-gradient(135deg,#7658c7,#21183c)',
];

function escapeHtml(text) {
  return String(text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function tintFor(id) {
  let n = 0;
  for (const ch of String(id || 'o')) n = (n * 31 + ch.charCodeAt(0)) >>> 0;
  return COVER_GRADIENTS[n % COVER_GRADIENTS.length];
}

function extOf(name) {
  const idx = String(name || '').lastIndexOf('.');
  return idx >= 0 ? name.slice(idx).toLowerCase() : '';
}

function baseNameOf(name) {
  const clean = String(name || '').replace(/^.*[\\/]/, '');
  const idx = clean.lastIndexOf('.');
  return idx >= 0 ? clean.slice(0, idx) : clean;
}

export class OuviraWebApp {
  constructor() {
    this.prefs = loadPrefs();
    this.savedCheckpoint = loadCheckpoint();

    this.library = [];            // { recordingId, title, artist, album, folder, durationMs, file, lyrics, coverTint }
    this.byRecordingId = new Map();
    this.pendingLrc = new Map();  // foldedBaseName -> lrcText
    this.savedDirs = [];

    this.activeView = 'songs';
    this.selectedGroup = null;    // { kind: 'album'|'artist'|'folder', key }
    this.searchQuery = '';
    this.navFilterQuery = '';
    this.collapsedNavGroups = new Set();
    this.mobileNavOpen = false;
    this.trackSearchIndex = new TrackSearchIndex();
    this.trackListPage = 0;
    this.groupListPage = 0;
    this.queueListPage = 0;
    this.playbackLoadSeq = 0;
    this._pendingAutoplay = false;
    this._lyricsCache = null;
    this.localDiagnostics = null;
    this._indexedDbFailed = false;
    this._aboutReturnFocus = null;
    this.durationProbeQueue = new DurationProbeQueue({
      concurrency: 4,
      batchSize: 8,
      batchDelayMs: 120,
      probeFn: (track, ctrl) => this._probeTrackDurationOnce(track, ctrl),
      onDuration: (track, durationMs) => {
        const current = this.byRecordingId.get(track.recordingId);
        if (current?.file === track.file) {
          current.durationMs = durationMs;
          for (const item of this.queue.queue) {
            if (item.recordingId === current.recordingId) item.durationMs = durationMs;
          }
        }
      },
      onBatchFlush: () => {
        this.reevaluateIntegrations({ render: false });
        this.renderView();
        this.renderNowPlaying();
        this.pushConnectState(false);
      },
    });
    this.playbackStatus = 'idle';
    this.sleepTimeout = null;
    this.sleepEndOfTrack = false;
    this.lastCheckpointSave = 0;
    this.lastStatePush = 0;

    // Connect Host (este player recebe controle remoto)
    this.hostClient = null;
    this.currentPairCode = null;
    this.pairings = [];
    this.commandLog = [];

    // Connect Remote embutido (este player também pode controlar outro aparelho, ex.: Windows)
    this.remoteClient = null;
    this.remoteSession = null;

    // Conta Supabase e sincronização de filas pessoais (0.3.0 · desativada por padrão)
    this.syncClient = new OuviraSyncClient({
      config: null,
      onChange: () => this.handleSyncStateChange(),
    });
    this.libraryStore = new LibraryStore({ snapshot: this.syncClient.getPublicSnapshot() });
    const savedSessions = this.libraryStore.loadNativeSessions(this.savedCheckpoint?.savedSessions);
    this.namedQueues = new NamedQueues({ snapshot: this.syncClient.getPublicSnapshot(), legacy: this.savedCheckpoint });
    this.savedCheckpoint = this.namedQueues.read().queues.find(({ id }) => id === this.namedQueues.activeId)?.checkpoint;
    this.queue = new QueueEngine({ ...this.savedCheckpoint, savedSessions });
    if (savedSessions.length) this.libraryStore.saveNativeSessions(savedSessions);
    this.syncBusy = false;
    this.syncEmailDraft = '';
    this.syncSelectedProfileId = '';
    this.syncPushTargetDocId = '';
    this.syncQueueNameDraft = 'Fila Web';
    this.syncRecoveryPreview = null; // { docId, resolutions: {} }

    // Grupos e compartilhamento de seleções por metadados revisados (0.2.4 preservada · somente em memória)
    this.groupShare = new OuviraGroupShareClient({
      syncClient: this.syncClient,
      onChange: () => this.handleGroupShareChange(),
    });
    this.groupShareBusy = false;
    this.shareDraft = null; // { name, items: [{ title, artist, album, durationMs }], confirmed: false }
    this.sharePreviewResolutions = {}; // index -> recordingId

    // Minha escuta e Replay local (0.2.5 preservada · opt-in explícito desativado por padrão, isolado por perfil/visitante)
    this.listeningPeriod = '7d';
    this.listeningClearConfirmOpen = false;
    this.listening = new ListeningInsightsManager({
      initialScope: this.syncClient.getPublicSnapshot(),
      onChange: () => this.handleListeningChange(),
    });

    // Integrações e importação/exportação de playlists por arquivo (0.2.6 preservada · 100% local e isolado por escopo)
    this.integrations = new PlaylistIntegrationsStore({
      initialScope: this.syncClient.getPublicSnapshot(),
      onChange: () => this.handleIntegrationsChange(),
    });
    this.integrationMatcher = new ImportMatcher(this.library);
    this.integrationDrafts = [];
    this.integrationCsv = null;
    this.integrationCsvMapping = null;
    this.integrationCsvName = '';
    this.integrationRestorePending = null;
    this.integrationSelectedId = null;
    this.integrationReviewPosition = null;
    this.integrationReviewQuery = '';
    this.integrationPendingOnly = false;
    this.integrationPlayConfirmOpen = false;
    this.integrationDeleteConfirmId = null;
    this.integrationNote = '';
    this.integrationScopeWhenPicked = null;

    // Downloads gerenciados no IndexedDB e Modo Viagem 2.0 (0.3.0 · 100% local, consentimento e isolamento por escopo)
    this.offlineDownloads = new OfflineDownloadsManager({
      initialScope: this.syncClient.getPublicSnapshot(),
      onChange: () => this.handleOfflineDownloadsChange(),
    });
    this.currentPlaybackFromOffline = false;
    this.currentPlaybackScopeId = null;
    this.downloadsConsentConfirmOpen = false;
    this.downloadsRevokeConfirmOpen = false;
    this.downloadsPlaylistConfirm = null; // { playlistId, name, enable }
    this.downloadsRemoveConfirmId = null;
    this.downloadsClearAllConfirmOpen = false;
    this.downloadsPlayOfflineConfirmOpen = false;
    this.downloadsNote = '';

    this.djStore = new DjStore({ initialScope: this.syncClient.getPublicSnapshot() });
    this.djAudio = new DjAudio({
      store: this.djStore,
      downloads: this.offlineDownloads,
      getTrack: (id) => this.byRecordingId.get(id),
    });
    this.djView = new DjView({
      store: this.djStore,
      context: (token) => this.getDjContext(token),
      play: (selection) => this.playDjSelection(selection),
      restore: () => this.restoreDjQueue(),
      toast: (message) => this.toast(message),
      escape: escapeHtml,
    });

    // Ouvira Connect Remoto pela Conta (0.2.2 · frente Neon · opt-in voluntário em 1º plano)
    this.cloudRemote = new OuviraCloudRemoteClient({
      syncClient: this.syncClient,
      platform: 'web',
      getPlaybackState: () => this.buildCloudPlaybackState(),
      onExecuteCommand: (cmd) => this.handleCloudRemoteCommand(cmd),
      onChange: () => this.handleCloudRemoteChange(),
      onError: (msg) => this.toast(msg),
      onRevoked: (msg) => this.toast(msg),
    });
    this.cloudRemoteBusy = false;

    this.audio = new AudioEngine({
      onTimeUpdate: (posMs, durMs) => this.handleTimeUpdate(posMs, durMs),
      onEnded: () => this.handleTrackEnded(),
      onPlayState: (state) => this.handlePlayState(state),
      onMetadata: (durMs) => this.handleMetadata(durMs),
      onError: (msg) => this.toast(msg),
      onSeeking: (posMs) => this.listening.onSeekStart(posMs),
      onSeeked: (posMs) => this.listening.onSeekEnd(posMs),
      onBuffering: (isBuffering, posMs) => this.listening.onBuffering(isBuffering, posMs),
      onLevel: () => this.audioCenter?.updateLevel(),
    });
    this.remotePlayback = new RemotePlaybackController({
      audioElement: this.audio.audio,
      onChange: () => this.renderRemotePlayback(),
    });

    this.bindDom();
    this.libraryView = new LibraryView(this, escapeHtml);
    this.namedQueueView = new NamedQueueView(this, escapeHtml);
    this.friendSelectionView = new FriendSelectionView(this, escapeHtml);
    this.recognitionView = new RecognitionView(this, escapeHtml);
    this.audioCenter = new AudioCenter({
      audio: this.audio, prefs: this.prefs, escape: escapeHtml,
      token: this.namedQueues.token, navigate: (view) => this.navigateTo(view),
      railPreset: this.el.eqPreset, railSliders: this.el.eqSliders,
      remotePlayback: this.remotePlayback,
      onPromptRemote: () => this.promptRemotePlayback(),
    });
    this.applyTheme(this.prefs.theme);
    this.audio.setVolume(this.prefs.volume);
    this.el.volumeBar.value = String(Math.round(this.prefs.volume * 100));
    this.el.volumeLabel.textContent = `${Math.round(this.prefs.volume * 100)}%`;

    this.loadSavedFolders();
    this.initOfflineDownloads();
    this.checkResumeBanner();
    this.renderAll();
    void this.refreshLocalDiagnostics();
    this.initConnectHost();
    this.initSync();
  }

  bindDom() {
    const q = (id) => document.getElementById(id);
    this.el = {
      mainArea: q('main-area'),
      viewGroupLabel: q('view-group-label'),
      viewTitle: q('view-title'),
      viewMeta: q('view-meta'),
      viewContent: q('view-content'),
      searchWrap: q('search-wrap'),
      searchInput: q('search-input'),
      btnClearSearch: q('btn-clear-search'),
      btnNavToggle: q('btn-nav-toggle'),
      mobileNavCurrent: q('mobile-nav-current'),
      navPanel: q('nav-panel'),
      navList: q('nav-list'),
      navFilter: q('nav-filter'),
      navFilterEmpty: q('nav-filter-empty'),
      navFilterEmptyText: q('nav-filter-empty-text'),
      btnNavFilterClear: q('btn-nav-filter-clear'),
      filePicker: q('file-picker'),
      folderPicker: q('folder-picker'),
      importPlaylistPicker: q('import-playlist-picker'),
      importBackupPicker: q('import-backup-picker'),
      lrcPicker: q('lrc-picker'),
      autoplayBanner: q('autoplay-banner'),
      btnUnlockAudio: q('btn-unlock-audio'),
      resumeBanner: q('resume-banner'),
      resumeBannerText: q('resume-banner-text'),
      btnResumeNow: q('btn-resume-now'),
      nowCover: q('now-cover'),
      nowTitle: q('now-title'),
      nowArtist: q('now-artist'),
      btnNowFav: q('btn-now-fav'),
      seekBar: q('seek-bar'),
      timeCurrent: q('time-current'),
      timeTotal: q('time-total'),
      btnShuffle: q('btn-shuffle'),
      btnPrev: q('btn-prev'),
      btnPlayPause: q('btn-play-pause'),
      playPauseIcon: q('play-pause-icon'),
      btnNext: q('btn-next'),
      btnRepeat: q('btn-repeat'),
      volumeBar: q('volume-bar'),
      volumeLabel: q('volume-label'),
      remotePlaybackPill: q('remote-playback-pill'),
      remotePlaybackStatus: q('remote-playback-status'),
      btnRemotePlayback: q('btn-remote-playback'),
      remotePlaybackNote: q('remote-playback-note'),
      sleepTimer: q('sleep-timer'),
      lyricsBox: q('lyrics-box'),
      eqPreset: q('eq-preset'),
      eqSliders: q('eq-sliders'),
      statsBox: q('stats-box'),
      miniTitle: q('mini-title'),
      miniArtist: q('mini-artist'),
      miniToggle: q('mini-toggle'),
      miniPrev: q('mini-prev'),
      miniNext: q('mini-next'),
      sidebarConnectPill: q('sidebar-connect-pill'),
      btnBrandAbout: q('btn-brand-about'),
      btnOpenAbout: q('btn-open-about'),
      btnCloseAbout: q('btn-close-about'),
      aboutDialog: q('about-diagnostics-dialog'),
      aboutDialogBody: q('about-dialog-body'),
      toast: q('toast'),
      badges: {
        songs: q('badge-songs'),
        albums: q('badge-albums'),
        artists: q('badge-artists'),
        folders: q('badge-folders'),
        favorites: q('badge-favorites'),
        listening: q('badge-listening'),
        queue: q('badge-queue'),
        sessions: q('badge-sessions'),
        connect: q('badge-connect'),
        sync: q('badge-sync'),
        groups: q('badge-groups'),
        integrations: q('badge-integrations'),
        recognition: q('badge-recognition'),
        downloads: q('badge-downloads'),
      },
    };

    document.querySelectorAll('[data-nav]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.navigateTo(btn.dataset.nav);
      });
    });

    document.querySelectorAll('[data-quick-nav]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.navigateTo(btn.dataset.quickNav);
      });
    });

    document.querySelectorAll('[data-nav-group-toggle]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const groupId = btn.dataset.navGroupToggle;
        const expanded = btn.getAttribute('aria-expanded') !== 'true';
        this.setNavGroupExpanded(groupId, expanded);
      });
    });

    this.el.btnNavToggle?.addEventListener('click', () => {
      this.setMobileNavOpen(!this.mobileNavOpen);
    });

    this.el.navFilter?.addEventListener('input', (e) => {
      this.applyNavFilter(e.target.value);
    });

    this.el.navFilter?.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') {
        if (this.navFilterQuery) {
          e.preventDefault();
          this.applyNavFilter('');
        } else if (this.mobileNavOpen) {
          e.preventDefault();
          this.setMobileNavOpen(false);
          this.el.btnNavToggle?.focus();
        }
      } else if (e.key === 'Enter') {
        const firstVisible = this.getVisibleNavButtons()[0];
        if (firstVisible) {
          e.preventDefault();
          this.navigateTo(firstVisible.dataset.nav);
          this.el.viewTitle?.focus();
        }
      } else if (e.key === 'ArrowDown') {
        const firstVisible = this.getVisibleNavButtons()[0];
        if (firstVisible) {
          e.preventDefault();
          firstVisible.focus();
        }
      }
    });

    this.el.btnNavFilterClear?.addEventListener('click', () => {
      this.applyNavFilter('');
      this.el.navFilter?.focus();
    });

    this.el.navList?.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') {
        if (this.navFilterQuery) {
          e.preventDefault();
          this.applyNavFilter('');
          this.el.navFilter?.focus();
        } else if (this.mobileNavOpen) {
          e.preventDefault();
          this.setMobileNavOpen(false);
          this.el.btnNavToggle?.focus();
        }
        return;
      }
      if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(e.key)) return;
      const visible = this.getVisibleNavButtons();
      if (!visible.length) return;
      const currentIdx = visible.indexOf(document.activeElement);
      const nextIdx = nextNavFocusIndex(currentIdx, e.key, visible.length);
      if (nextIdx >= 0) {
        e.preventDefault();
        visible[nextIdx].focus();
      }
    });

    this.el.btnClearSearch?.addEventListener('click', () => {
      this.clearLibrarySearch({ focusInput: true });
    });

    document.addEventListener('visibilitychange', () => {
      this.cloudRemote?.handleVisibilityChange();
      if (document.hidden) {
        this.listening?.flush();
        this.recognitionView?.handlePageHidden();
      }
    });

    window.addEventListener('pagehide', () => {
      this.persistCheckpoint(true);
      this.listening?.flush();
      this.durationProbeQueue?.cancelAll();
      this.recognitionView?.dispose();
      this.offlineDownloads?.revokeAllObjectUrls();
      this.remotePlayback?.dispose();
    });
    window.addEventListener('storage', (event) => {
      if (event.key === this.libraryStore.token.key) {
        this.libraryStore.reload();
        this.refreshLibraryPresentation();
      }
      if (event.key === this.namedQueues.token.key && this.activeView === 'queue') this.renderView();
    });
    window.addEventListener('beforeunload', () => {
      this.listening?.flush();
      this.durationProbeQueue?.cancelAll();
      this.recognitionView?.dispose();
      this.offlineDownloads?.revokeAllObjectUrls();
    });

    document.querySelectorAll('[data-theme-pick]').forEach((btn) => {
      btn.addEventListener('click', () => this.applyTheme(btn.dataset.themePick));
    });

    this.el.btnBrandAbout?.addEventListener('click', () => this.openAboutDialog(this.el.btnBrandAbout));
    this.el.btnOpenAbout?.addEventListener('click', () => this.openAboutDialog(this.el.btnOpenAbout));
    this.el.btnCloseAbout?.addEventListener('click', () => this.closeAboutDialog());
    this.el.aboutDialog?.addEventListener('close', () => {
      const target = this._aboutReturnFocus;
      this._aboutReturnFocus = null;
      if (target && target.isConnected) target.focus();
    });
    this.el.aboutDialog?.addEventListener('click', (e) => {
      if (e.target === this.el.aboutDialog) this.closeAboutDialog();
    });

    document.querySelectorAll('[data-rail-tab]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const target = btn.dataset.railTab;
        document.querySelectorAll('[data-rail-tab]').forEach((b) => {
          b.setAttribute('aria-selected', String(b === btn));
        });
        q('rail-lyrics').hidden = target !== 'lyrics';
        q('rail-eq').hidden = target !== 'eq';
        q('rail-stats').hidden = target !== 'stats';
        if (target === 'stats') this.renderStats();
      });
    });

    this.el.filePicker.addEventListener('click', () => { this.djFilePickerToken = this.djStore.token; });
    this.el.folderPicker.addEventListener('click', () => { this.djFolderPickerToken = this.djStore.token; });
    q('btn-add-files').addEventListener('click', () => this.el.filePicker.click());
    q('btn-add-folder').addEventListener('click', () => this.pickFolder());
    q('btn-demo-tracks').addEventListener('click', () => this.loadLocalDemoTracks());
    q('btn-load-lrc').addEventListener('click', () => this.el.lrcPicker.click());

    this.el.filePicker.addEventListener('change', (e) => {
      if (e.target.files?.length) this.ingestFiles([...e.target.files], this.djFilePickerToken);
      e.target.value = '';
    });
    this.el.folderPicker.addEventListener('change', (e) => {
      if (e.target.files?.length) this.ingestFiles([...e.target.files], this.djFolderPickerToken);
      e.target.value = '';
    });
    this.el.importPlaylistPicker?.addEventListener('change', async (e) => {
      const file = e.target.files?.[0];
      e.target.value = '';
      if (file) await this.handleImportPlaylistFile(file);
    });
    this.el.importBackupPicker?.addEventListener('change', async (e) => {
      const file = e.target.files?.[0];
      e.target.value = '';
      if (file) await this.handleImportBackupFile(file);
    });
    this.el.lrcPicker.addEventListener('change', async (e) => {
      const file = e.target.files?.[0];
      if (!file) return;
      const text = await file.text();
      const cur = this.queue.current;
      if (cur && this.byRecordingId.has(cur.recordingId)) {
        const track = this.byRecordingId.get(cur.recordingId);
        track.lyrics = parseLyrics(text);
        this.renderLyrics();
        this.toast(`Letra associada a "${track.title}".`);
      } else {
        this.toast('Escolha uma música antes de carregar uma letra .lrc.');
      }
      e.target.value = '';
    });

    this.el.searchInput.addEventListener('input', (e) => {
      this.searchQuery = e.target.value;
      if (this.el.btnClearSearch) this.el.btnClearSearch.hidden = !this.searchQuery;
      this.trackListPage = 0;
      this.groupListPage = 0;
      if (this.activeView === 'library') this.libraryView.page = 0;
      this.renderView();
    });

    this.el.btnPlayPause.addEventListener('click', () => this.togglePlayPause());
    this.el.miniToggle.addEventListener('click', () => this.togglePlayPause());
    this.el.btnNext.addEventListener('click', () => this.nextTrack());
    this.el.miniNext.addEventListener('click', () => this.nextTrack());
    this.el.btnPrev.addEventListener('click', () => this.previousTrack());
    this.el.miniPrev.addEventListener('click', () => this.previousTrack());
    this.el.btnShuffle.addEventListener('click', () => {
      this.queue.setShuffle(!this.queue.shuffle);
      this.renderNowPlaying();
      this.persistCheckpoint(true);
      this.pushConnectState(true);
    });
    this.el.btnRepeat.addEventListener('click', () => {
      const mode = this.queue.cycleRepeat();
      const label = mode === 'one' ? 'Repetir faixa atual' : mode === 'all' ? 'Repetir fila' : 'Repetição desligada';
      this.toast(label);
      this.renderNowPlaying();
      this.persistCheckpoint(true);
      this.pushConnectState(true);
    });
    this.el.btnNowFav.addEventListener('click', () => {
      const cur = this.queue.current;
      if (cur) this.toggleFavorite(cur.recordingId);
    });

    this.el.seekBar.addEventListener('input', () => {
      const dur = this.audio.durationMs || this.queue.current?.durationMs || 0;
      const pos = Math.round((Number(this.el.seekBar.value) / 1000) * dur);
      this.el.timeCurrent.textContent = millisText(pos);
    });
    this.el.seekBar.addEventListener('change', () => {
      const dur = this.audio.durationMs || this.queue.current?.durationMs || 0;
      const pos = Math.round((Number(this.el.seekBar.value) / 1000) * dur);
      this.seekTo(pos);
    });

    this.el.volumeBar.addEventListener('input', (e) => {
      const vol = Number(e.target.value) / 100;
      this.setVolume(vol);
    });

    this.el.btnRemotePlayback?.addEventListener('click', () => {
      void this.promptRemotePlayback();
    });

    this.el.sleepTimer.addEventListener('change', (e) => this.configureSleepTimer(e.target.value));

    this.el.btnUnlockAudio.addEventListener('click', async () => {
      const res = await this.playCurrent();
      if (res.ok) {
        this.el.autoplayBanner.hidden = true;
        this.toast('Áudio liberado nesta aba.');
        this.pushConnectState(true);
      }
    });

    this.el.btnResumeNow.addEventListener('click', () => this.tryResumeSavedCheckpoint());

    // Drag & Drop de arquivos locais
    window.addEventListener('dragover', (e) => {
      e.preventDefault();
      this.el.mainArea.classList.add('drop-active');
    });
    window.addEventListener('dragleave', (e) => {
      if (e.target === document.documentElement || e.target === document.body) {
        this.el.mainArea.classList.remove('drop-active');
      }
    });
    window.addEventListener('drop', (e) => {
      e.preventDefault();
      this.el.mainArea.classList.remove('drop-active');
      if (e.dataTransfer?.files?.length) {
        this.ingestFiles([...e.dataTransfer.files]);
      }
    });

    // Atalhos de teclado (quando não digitando em input)
    window.addEventListener('keydown', (e) => {
      const inEditable = ['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement?.tagName)
        || document.activeElement?.isContentEditable;
      if (e.altKey && !e.ctrlKey && !e.metaKey && e.key.toLowerCase() === 'n') {
        e.preventDefault();
        this.setMobileNavOpen(true);
        this.el.navFilter?.focus();
        this.el.navFilter?.select?.();
        return;
      }
      if (inEditable) return;
      if (e.code === 'Space') {
        e.preventDefault();
        this.togglePlayPause();
      } else if (e.code === 'ArrowRight' && e.altKey) {
        this.nextTrack();
      } else if (e.code === 'ArrowLeft' && e.altKey) {
        this.previousTrack();
      } else if (e.key === '/' && !e.ctrlKey && !e.metaKey && !e.altKey && !this.el.searchWrap?.hidden) {
        e.preventDefault();
        this.el.searchInput?.focus();
      }
    });

    // MediaSession do navegador / sistema operacional
    if (typeof navigator !== 'undefined' && 'mediaSession' in navigator && navigator.mediaSession) {
      const handlers = [
        ['play', () => this.playCurrent()],
        ['pause', () => this.pauseCurrent()],
        ['nexttrack', () => this.nextTrack()],
        ['previoustrack', () => this.previousTrack()],
        ['seekto', (details) => {
          if (details?.seekTime != null) this.seekTo(details.seekTime * 1000);
        }],
      ];
      for (const [action, handler] of handlers) {
        try {
          navigator.mediaSession.setActionHandler(action, handler);
        } catch {
          // Alguns navegadores não expõem todos os handlers de MediaSession
        }
      }
    }
  }

  applyTheme(theme) {
    const valid = ['escuro', 'amoled', 'claro'].includes(theme) ? theme : 'escuro';
    this.prefs.theme = valid;
    savePrefs(this.prefs);
    document.documentElement.setAttribute('data-theme', valid);
    document.querySelectorAll('[data-theme-pick]').forEach((b) => {
      b.setAttribute('aria-pressed', String(b.dataset.themePick === valid));
    });
    if (this.isAboutDialogOpen()) this.renderAboutDialog();
  }

  async loadSavedFolders() {
    try {
      this.savedDirs = await listSavedDirectoryHandles();
      if (this.savedDirs.length && this.activeView === 'folders') this.renderView();
    } catch {
      this.savedDirs = [];
    }
  }

  async pickFolder() {
    const token = this.djStore.token;
    if (typeof window.showDirectoryPicker === 'function') {
      try {
        const dirHandle = await window.showDirectoryPicker({ mode: 'read' });
        const id = `dir_${folded(dirHandle.name)}_${Date.now().toString(36)}`;
        try {
          await saveDirectoryHandle(id, dirHandle.name, dirHandle);
          await this.loadSavedFolders();
        } catch {
          // Continua lendo a pasta mesmo se o IndexedDB estiver indisponível
        }
        const files = await this.readDirectoryRecursive(dirHandle, dirHandle.name);
        await this.ingestFiles(files, token);
        return;
      } catch (err) {
        if (err?.name === 'AbortError') return;
      }
    }
    this.el.folderPicker.click();
  }

  async reopenSavedFolder(saved) {
    const token = this.djStore.token;
    try {
      const perm = await saved.handle.requestPermission({ mode: 'read' });
      if (perm !== 'granted') {
        this.toast('Permissão de leitura da pasta não concedida.');
        return;
      }
      const files = await this.readDirectoryRecursive(saved.handle, saved.name);
      await this.ingestFiles(files, token);
      this.tryResumeSavedCheckpoint();
    } catch {
      this.toast('Não foi possível reabrir esta pasta; selecione-a novamente.');
    }
  }

  async readDirectoryRecursive(dirHandle, folderPath) {
    const out = [];
    for await (const entry of dirHandle.values()) {
      if (entry.kind === 'file') {
        const ext = extOf(entry.name);
        if (AUDIO_EXTS.has(ext) || ext === '.lrc') {
          const file = await entry.getFile();
          file._ouviraFolder = folderPath;
          out.push(file);
        }
      } else if (entry.kind === 'directory') {
        const nested = await this.readDirectoryRecursive(entry, `${folderPath}/${entry.name}`);
        out.push(...nested);
      }
    }
    return out;
  }

  async ingestFiles(files, token = this.djStore.token) {
    let addedAudio = 0;
    let addedLrc = 0;

    // Primeiro lê arquivos .lrc para associar às faixas
    for (const file of files) {
      if (extOf(file.name) === '.lrc') {
        const text = await file.text().catch(() => '');
        if (text) {
          this.pendingLrc.set(folded(baseNameOf(file.name)), text);
          addedLrc += 1;
        }
      }
    }

    for (const file of files) {
      const ext = extOf(file.name);
      if (!AUDIO_EXTS.has(ext) && !(file.type || '').startsWith('audio/')) continue;
      const rel = file.webkitRelativePath || '';
      const folder = file._ouviraFolder || (rel.includes('/') ? rel.split('/').slice(0, -1).join('/') : 'Arquivos locais');
      const parsed = parseTrackFilename(file.name, folder.split(/[\\/]/).at(-1));
      const recordingId = makeRecordingId(file.name, file.size, file.lastModified);
      const baseKey = folded(baseNameOf(file.name));
      const lrcText = this.pendingLrc.get(baseKey);

      const existing = this.byRecordingId.get(recordingId);
      if (existing) {
        if (!existing.file) Object.assign(existing, parsed, { folder });
        existing.file = file;
        if (lrcText) existing.lyrics = parseLyrics(lrcText);
        this.djAudio.grant(token, existing);
        continue;
      }

      const track = {
        recordingId,
        sourceRefId: `web-local:${recordingId}`,
        title: parsed.title,
        artist: parsed.artist,
        album: parsed.album,
        folder,
        fileName: sanitizeImportFileName(file.name),
        durationMs: 0,
        file,
        lyrics: lrcText ? parseLyrics(lrcText) : [],
        coverTint: tintFor(recordingId),
        available: true,
      };
      this.library.push(track);
      this.byRecordingId.set(recordingId, track);
      this.djAudio.grant(token, track);
      addedAudio += 1;
      this.probeDuration(track);
    }

    // Associa .lrc pendentes a faixas já existentes
    for (const track of this.library) {
      if (!track.lyrics?.length) {
        const lrc = this.pendingLrc.get(folded(track.title));
        if (lrc) track.lyrics = parseLyrics(lrc);
      }
    }

    if (addedAudio > 0 || addedLrc > 0) {
      this.toast(`Importado: ${addedAudio} música(s)${addedLrc ? ` e ${addedLrc} letra(s) .lrc` : ''}.`);
    } else {
      this.toast('Nenhum arquivo de áudio compatível encontrado na seleção.');
    }

    if (this.queue.queue.length === 0 && this.library.length > 0) {
      this.queue.setQueue(this.library.map((t) => this.trackToQueueItem(t)), 0);
      await this.loadCurrentTrack({ autoplay: false });
    } else if (this.savedCheckpoint?.queue?.length) {
      this.tryResumeSavedCheckpoint({ silentIfMissing: true });
    }

    this.reevaluateIntegrations({ render: false });
    this.reevaluateAlwaysOffline({ render: false });
    this.renderAll();
    this.pushConnectState(true);
  }

  probeDuration(track) {
    if (!track?.file) return;
    this.durationProbeQueue.enqueue(track);
  }

  _probeTrackDurationOnce(track, ctrl) {
    return new Promise((resolve) => {
      if (!track?.file || ctrl?.aborted) {
        resolve(0);
        return;
      }
      const temp = new Audio();
      const url = URL.createObjectURL(track.file);
      let settled = false;
      const done = (durationMs = 0) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        temp.removeEventListener('loadedmetadata', onLoaded);
        temp.removeEventListener('error', onError);
        try {
          temp.removeAttribute('src');
          temp.load();
        } catch {
          // Ignora limpeza redundante
        }
        try {
          URL.revokeObjectURL(url);
        } catch {
          // Ignora revogação redundante
        }
        resolve(durationMs);
      };
      const onLoaded = () => {
        done(Number.isFinite(temp.duration) && temp.duration > 0 ? Math.round(temp.duration * 1000) : 0);
      };
      const onError = () => done(0);
      const timer = setTimeout(() => done(0), 12000);
      if (ctrl) ctrl.abort = () => done(0);
      temp.preload = 'metadata';
      temp.addEventListener('loadedmetadata', onLoaded, { once: true });
      temp.addEventListener('error', onError, { once: true });
      temp.src = url;
    });
  }

  /**
   * Cria 4 faixas PCM sintetizadas localmente em memória (zero áudio de terceiros)
   * com letras sincronizadas .lrc para validação completa de fila, retomada e Ouvira Connect.
   */
  async loadLocalDemoTracks() {
    const specs = [
      {
        id: 'rec_demo_aurora',
        title: 'Aurora em Lilás (Teste Local)',
        artist: 'Sintetizador Ouvira',
        album: 'Estúdio Local 0.2.0',
        frequencies: [261.63, 329.63, 392.0, 493.88],
        durationSec: 16,
        lrc: '[00:00.00]Ouvira 0.2.0 · Faixa de teste sintetizada localmente\n[00:04.00]Primeiro acorde em Dó maior (261 Hz)\n[00:08.00]Harmonia lilás pronta para fila e retomada\n[00:12.00]Teste o controle remoto pelo navegador ou Android',
      },
      {
        id: 'rec_demo_estrada',
        title: 'Modo Viagem Offline (Teste Local)',
        artist: 'Sintetizador Ouvira',
        album: 'Estúdio Local 0.2.0',
        frequencies: [293.66, 369.99, 440.0, 587.33],
        durationSec: 16,
        lrc: '[00:00.00]Sem áudio de terceiros · PCM gerado no navegador\n[00:04.00]Segunda faixa independente da fila local\n[00:08.00]Busque sem acentos e teste a repetição A, B, A\n[00:12.00]Retomada salva automaticamente a cada segundo',
      },
      {
        id: 'rec_demo_ondas',
        title: 'Ondas do Connect (Teste Local)',
        artist: 'Laboratório Ouvira',
        album: 'Sessões Pareadas',
        frequencies: [220.0, 277.18, 329.63, 440.0],
        durationSec: 16,
        lrc: '[00:00.00]Pareamento revogável com código temporário\n[00:04.00]Cada comando leva commandId e validade\n[00:08.00]Reenvios na rede móvel não pulam duas faixas\n[00:12.00]Você pode revogar o acesso a qualquer momento',
      },
      {
        id: 'rec_demo_noite',
        title: 'Preto AMOLED (Teste Local)',
        artist: 'Laboratório Ouvira',
        album: 'Sessões Pareadas',
        frequencies: [246.94, 311.13, 369.99, 493.88],
        durationSec: 16,
        lrc: '[00:00.00]Tema Escuro, AMOLED e Claro com fonte Manrope\n[00:04.00]Equalizador real de 5 bandas no navegador\n[00:08.00]Controle pelo celular via URL segura (/remote)\n[00:12.00]Pronto para integrar com Windows, Android e TV',
      },
    ];

    let added = 0;
    for (const spec of specs) {
      const existing = this.byRecordingId.get(spec.id);
      if (existing?.file) {
        this.djAudio.grant(this.djStore.token, existing);
        continue;
      }
      const blob = synthesizeDemoWavBlob({ frequencies: spec.frequencies, durationSec: spec.durationSec });
      const file = new File([blob], `${spec.artist} - ${spec.title}.wav`, { type: 'audio/wav' });
      const track = {
        recordingId: spec.id,
        sourceRefId: `local-synth:${spec.id}`,
        title: spec.title,
        artist: spec.artist,
        album: spec.album,
        folder: 'Demonstração Local',
        fileName: sanitizeImportFileName(file.name),
        durationMs: spec.durationSec * 1000,
        file,
        lyrics: parseLyrics(spec.lrc),
        coverTint: tintFor(spec.id),
        available: true,
      };
      if (existing) this.library.splice(this.library.indexOf(existing), 1, track);
      else this.library.push(track);
      this.byRecordingId.set(spec.id, track);
      this.djAudio.grant(this.djStore.token, track);
      added += 1;
    }

    if (this.queue.queue.length === 0 && this.library.length > 0) {
      this.queue.setQueue(this.library.map((t) => this.trackToQueueItem(t)), 0);
      await this.loadCurrentTrack({ autoplay: false });
    } else if (this.savedCheckpoint?.queue?.length) {
      this.tryResumeSavedCheckpoint({ silentIfMissing: true });
    }

    this.reevaluateIntegrations({ render: false });
    this.reevaluateAlwaysOffline({ render: false });
    this.toast(added ? `${added} faixas locais de teste geradas em memória.` : 'As faixas locais de teste já estão carregadas.');
    this.renderAll();
    this.pushConnectState(true);
  }

  trackToQueueItem(track) {
    track = this.byRecordingId.get(track.recordingId) || track;
    return {
      recordingId: track.recordingId,
      sourceRefId: track.sourceRefId,
      title: track.title,
      artist: track.artist,
      album: track.album,
      durationMs: track.durationMs || 0,
      available: true,
      hasLyrics: Boolean(track.lyrics?.length),
      coverTint: track.coverTint,
    };
  }

  get favorites() {
    return this.libraryStore.state.favorites;
  }

  isLibraryTrack(track) {
    if (!isTrackLocallyAuthorized(track) || track.hidden || track.isHidden || track.blocked) return false;
    return isLocalAuthorizedAudioSource(track)
      || (track.offlineScopeId === this.offlineDownloads.getScope().scopeId && this.offlineDownloads.hasCopy(track.recordingId));
  }

  displayLibraryTrack(track) {
    const original = this.byRecordingId.get(track.recordingId);
    return this.isLibraryTrack(original) ? this.libraryStore.displayTrack(original) : track;
  }

  getLibraryContext() {
    return {
      tracks: this.library.filter((track) => this.isLibraryTrack(track)).map((track) => {
        if (track.file || !track.offlineCopy) return track;
        // Cópias de versões anteriores podem usar a hierarquia da pasta como álbum.
        return { ...track, album: (track.album || '').split(/[\\/]/).at(-1) };
      }),
      playlists: this.integrations.list().map((playlist) => {
        const matches = this.integrationMatcher.matchAll(playlist.entries);
        const plan = planImportedPlaylistPlayback(playlist, matches, this.byRecordingId);
        return {
          name: playlist.name,
          items: plan.foundCount === plan.totalCount ? plan.playable.map(({ song }) => song.recordingId) : [],
        };
      }),
      sessions: this.queue.savedSessions.map((session) => ({
        name: session.label,
        items: session.queue.map(({ recordingId }) => recordingId),
        current: session.currentIndex,
        positionMs: Math.round(session.positionMs || 0),
      })),
    };
  }

  async playLibraryCollection(token, collection) {
    if (token !== this.libraryStore.token || !collection) return;
    const tracks = collection.items.map((id) => this.byRecordingId.get(id));
    if (!tracks.length || tracks.some((track) => !this.isLibraryTrack(track))) {
      this.toast('Abra todas as faixas da coleção antes de reproduzi-la.');
      return;
    }
    const isSession = collection.current !== undefined;
    this.queue.setQueue(tracks.map((track) => this.trackToQueueItem(track)), collection.current ?? 0, {
      saveCurrentLabel: 'Antes de abrir a coleção da biblioteca',
    });
    await this.loadCurrentTrack({ autoplay: !isSession, startPositionMs: collection.positionMs ?? 0 });
    this.persistCheckpoint(true);
    this.pushConnectState(true);
  }

  refreshLibraryPresentation() {
    const current = this.queue.current;
    if (current) this.updateMediaSession(current);
    this.renderAll();
  }

  checkResumeBanner() {
    const cp = this.savedCheckpoint;
    this.el.resumeBanner.hidden = true;
    if (!cp || !cp.queue?.length) return;
    const item = cp.queue[cp.currentIndex] || cp.queue[0];
    if (!item) return;
    this.el.resumeBannerText.textContent =
      `Última sessão: "${item.title}" em ${millisText(cp.positionMs || 0)} (${cp.queue.length} na fila).`;
    this.el.resumeBanner.hidden = false;
  }

  getDjContext(token) {
    const library = this.djAudio.eligible(this.library, token);
    const measured = this.listening.getDjHistory(token.scopeId);
    const history = measured && new Map(library.flatMap(({ recordingId }) =>
      measured.has(recordingId) ? [[recordingId, measured.get(recordingId)]] : []));
    return {
      library,
      history,
      favorites: this.favorites,
      currentId: this.queue.current?.recordingId,
      temporaryPlayback: this.queue.temporaryPlayback,
    };
  }

  async playDjSelection({ token, picks, label, offlineOnly, usesHistory, isPreviewCurrent }) {
    const request = {};
    this.djRequest = request;
    const queue = this.queue;
    const version = queue.queueVersion;
    const current = queue.current;
    const isCurrent = () => this.djRequest === request && this.djAudio.canAccess(token)
      && this.queue === queue && queue.queueVersion === version && queue.current === current
      && this.activeView === 'dj' && isPreviewCurrent()
      && (!usesHistory || this.listening.enabled);
    const plan = await prepareDjPlayback(picks.map(({ track }) => track.recordingId), {
      audio: this.djAudio, token, offlineOnly, isCurrent,
    });
    if (!plan || !isCurrent()) return;
    const tracks = plan.tracks.filter(({ recordingId }) => this.djAudio.getSource(token, recordingId, { offlineOnly }));
    let firstSource = null;
    while (tracks.length && !firstSource) {
      firstSource = await this.djAudio.resolve(token, tracks[0].recordingId, { offlineOnly });
      if (!isCurrent()) return;
      if (!firstSource) tracks.shift();
    }
    if (!tracks.length) {
      this.toast('Nenhuma faixa desta prévia está disponível para tocar.');
      return;
    }
    const positionMs = this.audio.currentUrl ? this.audio.positionMs : queue.positionMs;
    if (!queue.temporaryPlayback && current) {
      queue.positionMs = positionMs;
      this.persistCheckpoint(true);
    }
    this.listening.onPause(positionMs);
    applyDjPlayback(queue, tracks.map((track) => this.trackToQueueItem(track)), {
      token, offlineOnly, positionMs, label,
    });
    const session = queue.temporaryPlayback;
    const started = queue.current;
    const result = await this.loadCurrentTrack({ autoplay: true, djSource: firstSource });
    if (this.queue !== queue || queue.temporaryPlayback !== session || queue.current !== started) return;
    if (!result.ok && !['aborted', 'awaiting_interaction'].includes(result.status)) {
      await this.restoreDjQueue();
      this.toast(session.snapshotId
        ? 'O DJ não conseguiu tocar esta seleção. A fila anterior foi recuperada.'
        : 'O DJ não conseguiu tocar esta seleção.');
    }
  }

  async restoreDjQueue({ load = true } = {}) {
    if (!this.queue.temporaryPlayback) return;
    this.listening.onPause(this.audio.positionMs);
    const restored = restoreBeforeDj(this.queue);
    this.audio.clear();
    this.currentPlaybackFromOffline = false;
    this.currentPlaybackScopeId = null;
    this.djLoadedOccurrence = null;
    const current = this.queue.current;
    if (current) this.updateMediaSession(current);
    else if (navigator.mediaSession) navigator.mediaSession.metadata = null;
    this.renderAll();
    if (load && restored) {
      await this.loadCurrentTrack({ startPositionMs: this.queue.positionMs });
    }
  }

  async tryResumeSavedCheckpoint({ silentIfMissing = false } = {}) {
    if (silentIfMissing && this.queue.temporaryPlayback) return;
    const cp = this.savedCheckpoint;
    if (!cp?.queue?.length) return;
    const token = this.namedQueues.token;
    const targetItem = cp.queue[cp.currentIndex] || cp.queue[0];
    const hasFile = targetItem && this.offlineDownloads.getScope().scopeId === token.scopeId && (
      (!cp.offlineOnly && isLocalAuthorizedAudioSource(this.byRecordingId.get(targetItem.recordingId)))
      || this.offlineDownloads?.hasCopy(targetItem.recordingId)
    );
    if (!hasFile) {
      if (!silentIfMissing) {
        this.toast('Carregue a pasta/arquivos originais (ou use uma cópia salva em Downloads) para retomar o áudio.');
      }
      return;
    }
    this.queue = new QueueEngine({ ...cp, savedSessions: this.queue.savedSessions });
    this.el.resumeBanner.hidden = true;
    const resumed = await this.loadCurrentTrack({ autoplay: false, startPositionMs: cp.positionMs || 0 });
    if (!resumed.ok || token !== this.namedQueues.token) return;
    this.renderAll();
    this.toast(`Retomado em "${targetItem.title}" (${millisText(cp.positionMs || 0)}).`);
    this.pushConnectState(true);
  }

  async resolveNamedQueueSource(id, token, offlineOnly) {
    const track = this.byRecordingId.get(id);
    const file = track?.file;
    if (!offlineOnly && file && isLocalAuthorizedAudioSource(track)) {
      try {
        await file.slice(0, 1).arrayBuffer();
        return { blob: file, fromOffline: false };
      } catch {
        // Se o original saiu do disco, tenta a cópia gerenciada.
      }
    }
    if (!this.offlineDownloads.hasCopy(id)) return null;
    try {
      const copy = await this.offlineDownloads.getPlayableBlob(id, { expectedScopeId: token.scopeId });
      if (copy?.meta?.scopeId === token.scopeId && copy.meta.recordingId === id
          && copy.meta.managed && isLocalAuthorizedAudioSource({ file: copy.blob })) {
        return { blob: copy.blob, fromOffline: true };
      }
    } catch {
      // A troca valida o escopo novamente antes de aplicar qualquer alteração.
    }
    return null;
  }

  captureActiveQueue() {
    const position = this.audio.currentUrl && this.playbackOccurrence === this.queue.current
      ? this.audio.positionMs : this.queue.positionMs;
    return captureNamedQueue(this.queue, position);
  }

  resetQueuePlayback(nextQueue) {
    this.playbackLoadSeq = (this.playbackLoadSeq || 0) + 1;
    this._pendingAutoplay = false;
    this.listening.onPause(this.audio.positionMs);
    this.playbackOccurrence = null;
    this.queue = nextQueue;
    this.currentPlaybackFromOffline = false;
    this.currentPlaybackScopeId = null;
    this.djLoadedOccurrence = null;
    this.audio.clear();
    this.remotePlayback?.syncFromAudio();
    if (navigator.mediaSession) navigator.mediaSession.metadata = null;
  }

  async switchNamedQueue(plan) {
    const { token, target } = plan;
    const queue = this.queue;
    if (queue.temporaryPlayback) throw new Error('Volte à fila anterior antes de trocar as filas nomeadas.');
    const isCurrent = () => this.namedQueues.token === token && this.queue === queue
      && !queue.temporaryPlayback && this.activeView === 'queue'
      && this.offlineDownloads.getScope().scopeId === token.scopeId;
    const source = await prepareNamedPlayback(target.checkpoint, {
      isCurrent,
      resolve: (id) => this.resolveNamedQueueSource(id, token, target.checkpoint?.offlineOnly),
      stillAvailable: (id, resolved) => {
        if (!resolved) return false;
        if (resolved.fromOffline) return this.offlineDownloads.hasCopy(id);
        const track = this.byRecordingId.get(id);
        return track?.file === resolved.blob && isLocalAuthorizedAudioSource(track);
      },
    });
    if (!isCurrent()) throw new Error('A conta, o perfil ou a fila mudou durante a troca.');
    const outgoing = this.captureActiveQueue();
    const destination = this.namedQueues.commit(plan, outgoing);
    this.savedCheckpoint = destination.checkpoint;
    this.resetQueuePlayback(new QueueEngine({
      ...destination.checkpoint,
      queueVersion: queue.queueVersion + 1,
      savedSessions: queue.savedSessions,
    }));
    this.el.resumeBanner.hidden = true;
    if (source) {
      await this.loadCurrentTrack({ startPositionMs: this.queue.positionMs, namedSource: source });
    } else {
      this.renderAll();
    }
    if (this.namedQueues.token === token && this.namedQueues.activeId === destination.id) this.pushConnectState(true);
  }

  async loadCurrentTrack({ autoplay = false, startPositionMs = 0, djSource = null, namedSource = null } = {}) {
    const loadSeq = (this.playbackLoadSeq = (this.playbackLoadSeq || 0) + 1);
    this._pendingAutoplay = Boolean(autoplay);
    const expectedQueue = this.queue;
    const expectedScope = this.namedQueues?.token;
    const cur = this.queue.current;
    const isCurrent = () => this.playbackLoadSeq === loadSeq
      && this.queue === expectedQueue
      && cur === this.queue.current
      && expectedScope === this.namedQueues?.token;
    if (!cur) {
      this._pendingAutoplay = false;
      this.playbackStatus = 'idle';
      this.renderNowPlaying();
      return { ok: false, status: 'idle', message: 'Fila vazia.' };
    }
    const track = this.byRecordingId.get(cur.recordingId);
    let playableBlob = this.queue.offlineOnly ? null : (track?.file || null);
    let fromOffline = false;
    const expectedScopeId = this.offlineDownloads.getScope().scopeId;
    const dj = this.queue.temporaryPlayback;

    if (dj) {
      if (this.djLoadedOccurrence !== cur && this.audio.currentUrl && !this.audio.paused) this.audio.pause();
      const resolved = djSource || await this.djAudio.resolve(dj.token, cur.recordingId, dj);
      if (!isCurrent() || this.queue.temporaryPlayback !== dj || !this.djAudio.canAccess(dj.token)) {
        return { ok: false, status: 'aborted', message: 'A faixa ou o perfil do DJ mudou.' };
      }
      playableBlob = resolved?.blob;
      fromOffline = Boolean(resolved?.fromOffline);
      if (fromOffline && !this.offlineDownloads.hasCopy(cur.recordingId)) playableBlob = null;
    } else if (namedSource) {
      playableBlob = namedSource.blob;
      fromOffline = namedSource.fromOffline;
    } else if (!playableBlob && this.offlineDownloads.hasCopy(cur.recordingId)) {
      try {
        const loaded = await this.offlineDownloads.getPlayableBlob(cur.recordingId, { expectedScopeId });
        if (this.offlineDownloads.getScope().scopeId !== expectedScopeId || !isCurrent()) {
          return { ok: false, status: 'aborted', message: 'A faixa ou o escopo mudou durante o carregamento offline.' };
        }
        if (loaded?.blob) {
          playableBlob = loaded.blob;
          fromOffline = true;
        }
      } catch {
        playableBlob = null;
      }
    }

    if (!isCurrent()) return { ok: false, status: 'aborted', message: 'A faixa ou o perfil mudou.' };
    if (!playableBlob) {
      this._pendingAutoplay = false;
      this.playbackOccurrence = null;
      this.audio.clear();
      this.remotePlayback?.syncFromAudio();
      this.currentPlaybackFromOffline = false;
      this.currentPlaybackScopeId = null;
      this.playbackStatus = 'unavailable';
      this.renderNowPlaying();
      if (dj) this.toast('O áudio desta faixa deixou de estar disponível para o DJ.');
      return {
        ok: false,
        status: 'unavailable',
        message: `Arquivo local de "${cur.title}" precisa ser reaberto ou salvo em Downloads offline.`,
      };
    }

    this.currentPlaybackFromOffline = fromOffline;
    this.currentPlaybackScopeId = fromOffline ? expectedScopeId : null;
    this.djLoadedOccurrence = dj ? cur : null;
    this.playbackOccurrence = cur;
    const loading = this.audio.loadBlobOrFile(playableBlob, startPositionMs);
    const source = this.audio.currentUrl;
    await loading;
    if (source !== this.audio.currentUrl || !isCurrent() ||
        (dj && (this.queue.temporaryPlayback !== dj || !this.djAudio.canAccess(dj.token))) ||
        (fromOffline && this.offlineDownloads.getScope().scopeId !== expectedScopeId)) {
      return { ok: false, status: 'aborted', message: 'A reprodução foi substituída.' };
    }
    this.queue.positionMs = startPositionMs;
    const metaTrack = track || cur;
    this.listening.onTrackChange(metaTrack, { startPositionMs, isPlaying: false });
    this.remotePlayback?.syncFromAudio();
    this.updateMediaSession(metaTrack);
    this.renderAll();

    if (autoplay) {
      const playRes = await this.playCurrent();
      if (this.playbackLoadSeq === loadSeq) this._pendingAutoplay = false;
      return playRes;
    }
    this._pendingAutoplay = false;
    this.playbackStatus = 'paused';
    this.renderNowPlaying();
    this.persistCheckpoint(true);
    return { ok: true, status: 'paused' };
  }

  async playCurrent() {
    const expectedQueue = this.queue;
    const expectedScope = this.namedQueues?.token;
    const cur = this.queue.current;
    if (!cur) {
      if (!this.queue.temporaryPlayback && this.library.length > 0) {
        this.queue.setQueue(this.library.map((t) => this.trackToQueueItem(t)), 0);
        return this.loadCurrentTrack({ autoplay: true });
      }
      return { ok: false, status: 'idle', message: 'Adicione músicas locais antes de reproduzir.' };
    }
    const dj = this.queue.temporaryPlayback;
    if (!this.audio.currentUrl || this.playbackOccurrence !== cur || (dj && this.djLoadedOccurrence !== cur)) {
      return this.loadCurrentTrack({ autoplay: true, startPositionMs: this.queue.positionMs });
    }
    const expectedUrl = this.audio.currentUrl;
    const isCurrent = () => this.queue === expectedQueue && this.queue.current === cur
      && this.audio.currentUrl === expectedUrl && this.namedQueues?.token === expectedScope
      && (!dj || (this.queue.temporaryPlayback === dj && this.djAudio.canAccess(dj.token)))
      && (!this.currentPlaybackFromOffline || this.offlineDownloads.hasCopy(cur.recordingId));
    const res = await this.audio.play(isCurrent);
    if (!isCurrent()) return { ok: false, status: 'aborted' };
    this.el.autoplayBanner.hidden = res.status !== 'awaiting_interaction';
    this.playbackStatus = res.status;
    this.renderNowPlaying();
    this.pushConnectState(true);
    return res;
  }

  pauseCurrent() {
    this.listening.onPause(this.audio.positionMs);
    this.audio.pause();
    this.el.autoplayBanner.hidden = true;
    this.playbackStatus = 'paused';
    this.persistCheckpoint(true);
    this.renderNowPlaying();
    this.pushConnectState(true);
  }

  async togglePlayPause() {
    if (this.playbackStatus === 'playing' && !this.audio.paused) {
      this.pauseCurrent();
      return { ok: true, status: 'paused' };
    }
    return this.playCurrent();
  }

  async nextTrack({ automatic = false } = {}) {
    const expectedQueue = this.queue;
    const expectedScope = this.namedQueues?.token;
    const wasPlaying = this.playbackStatus === 'playing' || this._pendingAutoplay || automatic;
    const item = this.queue.next({ automatic });
    if (!item) {
      this.pauseCurrent();
      return { ok: true, status: 'paused', message: 'Fim da fila.' };
    }
    const res = await this.loadCurrentTrack({ autoplay: wasPlaying });
    if (res?.status === 'aborted' || this.queue !== expectedQueue || this.namedQueues?.token !== expectedScope) {
      return res;
    }
    this.persistCheckpoint(true);
    this.pushConnectState(true);
    return res;
  }

  async previousTrack() {
    const expectedQueue = this.queue;
    const expectedScope = this.namedQueues?.token;
    const wasPlaying = this.playbackStatus === 'playing' || this._pendingAutoplay;
    this.queue.positionMs = this.audio.positionMs;
    const prevId = this.queue.current?.occurrenceId;
    const item = this.queue.previous();
    if (!item) return { ok: false, status: 'idle' };
    if (item.occurrenceId === prevId) {
      this.seekTo(0);
      return { ok: true, status: this.playbackStatus };
    }
    const res = await this.loadCurrentTrack({ autoplay: wasPlaying });
    if (res?.status === 'aborted' || this.queue !== expectedQueue || this.namedQueues?.token !== expectedScope) {
      return res;
    }
    this.persistCheckpoint(true);
    this.pushConnectState(true);
    return res;
  }

  seekTo(positionMs) {
    const clamped = Math.max(0, Math.round(Number(positionMs) || 0));
    this.listening.onSeekStart(this.audio.positionMs);
    this.audio.seek(clamped);
    this.listening.onSeekEnd(clamped);
    this.queue.positionMs = clamped;
    this.renderProgress();
    this.persistCheckpoint(true);
    this.pushConnectState(true);
  }

  setVolume(vol) {
    const clamped = Math.max(0, Math.min(1, Number(vol) || 0));
    this.prefs.volume = clamped;
    this.audio.setVolume(clamped);
    this.el.volumeBar.value = String(Math.round(clamped * 100));
    this.el.volumeLabel.textContent = `${Math.round(clamped * 100)}%`;
    savePrefs(this.prefs);
    this.pushConnectState(false);
  }

  toggleFavorite(recordingId) {
    try {
      this.libraryStore.toggleFavorite(recordingId);
      this.renderAll();
    } catch (error) {
      this.toast(error.message);
    }
  }

  syncListeningScope() {
    const snap = this.syncClient.getPublicSnapshot();
    const queueChanged = this.namedQueues.setScope(snap, () => this.persistCheckpoint(true));
    const djChanged = this.djStore.setScope(snap);
    const libraryChanged = this.libraryStore.setScope(snap);
    const savedSessions = libraryChanged
      ? this.libraryStore.loadNativeSessions(this.namedQueues.legacy?.savedSessions)
      : this.queue.savedSessions;
    if (libraryChanged) this.libraryView.changeScope();
    if (queueChanged || libraryChanged || djChanged) {
      this.friendSelectionView?.resetForScopeChange();
    }
    this.recognitionView?.handleScopeChange(snap);
    if (queueChanged) {
      clearTimeout(this.sleepTimeout);
      this.sleepTimeout = null;
      this.sleepEndOfTrack = false;
      if (this.el?.sleepTimer) this.el.sleepTimer.value = '0';
      this.trackListPage = 0;
      this.groupListPage = 0;
      this.queueListPage = 0;
      this.namedQueueView.close();
      this.savedCheckpoint = this.namedQueues.read().queues.find(({ id }) => id === this.namedQueues.activeId)?.checkpoint;
      this.resetQueuePlayback(new QueueEngine({
        ...this.savedCheckpoint,
        queueVersion: this.queue.queueVersion + 1,
        savedSessions,
      }));
      this.audioCenter.setScope(this.namedQueues.token);
      this.checkResumeBanner();
    } else if ((djChanged || libraryChanged) && this.queue.temporaryPlayback) {
      this.restoreDjQueue({ load: false });
    }
    if (libraryChanged) {
      this.queue.savedSessions = savedSessions;
      this.selectedGroup = null;
      if (this.activeView === 'library') {
        this.searchQuery = '';
        this.el.searchInput.value = '';
      }
    }
    const cur = this.queue.current;
    const track = cur ? (this.byRecordingId.get(cur.recordingId) || cur) : null;
    const isPlaying = this.playbackStatus === 'playing' && !this.audio.paused;
    const posMs = this.audio.currentUrl ? this.audio.positionMs : (this.queue.positionMs || 0);
    const res = this.listening.setScope(snap, {
      currentTrack: track,
      isPlaying,
      positionMs: posMs,
    });
    if (res.changed) {
      this.listeningClearConfirmOpen = false;
    }
    const intRes = this.integrations.setScope(snap);
    if (intRes.changed) {
      this.resetIntegrationTransientState();
    }
    this.syncOfflineScope(snap);
    if (libraryChanged) this.refreshLibraryPresentation();
  }

  async initOfflineDownloads() {
    try {
      const snap = this.syncClient.getPublicSnapshot();
      const res = await this.offlineDownloads.loadScope(snap);
      if (res.stale) return;
      this.reconcileLibraryWithOfflineCopies();
      if (this.savedCheckpoint?.queue?.length && this.library.length > 0 && !this.audio.currentUrl) {
        await this.tryResumeSavedCheckpoint({ silentIfMissing: true });
      }
      this.updateBadges();
      this.renderView();
      this.renderNowPlaying();
    } catch {
      // Permanece funcional mesmo sem IndexedDB
      this._indexedDbFailed = true;
      void this.refreshLocalDiagnostics();
    }
  }

  async syncOfflineScope(syncSnapshot) {
    const prevScopeId = this.offlineDownloads.getScope().scopeId;
    const nextScopeId = this.integrations.getScope().scopeId;
    const willChange = prevScopeId !== nextScopeId;

    if (willChange) {
      this.clearOfflinePlaybackAndUrls();
      this.resetDownloadsTransientState();
    }

    const res = await this.offlineDownloads.setScope(syncSnapshot);
    if (res.stale) return;
    if (res.changed) {
      this.clearOfflinePlaybackAndUrls();
      this.resetDownloadsTransientState();
      this.reconcileLibraryWithOfflineCopies();
      this.reevaluateIntegrations({ render: false });
      this.updateBadges();
      this.renderNowPlaying();
      if (['songs', 'albums', 'artists', 'folders', 'favorites', 'queue', 'groups', 'integrations', 'downloads', 'dj', 'library'].includes(this.activeView)) {
        this.renderView();
      }
    }
  }

  clearOfflinePlaybackAndUrls() {
    this.offlineDownloads.revokeAllObjectUrls();
    const cur = this.queue.current;
    const curTrack = cur ? this.byRecordingId.get(cur.recordingId) : null;
    const isPlayingOfflineOnly = this.currentPlaybackFromOffline || (curTrack && !isLocalAuthorizedAudioSource(curTrack));
    if (isPlayingOfflineOnly) {
      this.playbackLoadSeq = (this.playbackLoadSeq || 0) + 1;
      this._pendingAutoplay = false;
      this.audio.clear();
      this.remotePlayback?.syncFromAudio();
      this.currentPlaybackFromOffline = false;
      this.currentPlaybackScopeId = null;
      this.playbackStatus = 'idle';
      this.el.autoplayBanner.hidden = true;
    }
  }

  reconcileLibraryWithOfflineCopies() {
    const reconciled = this.offlineDownloads.reconcileLibraryTracks(this.library, {
      tintFor: (id) => tintFor(id),
    });
    this.library = reconciled.library;
    this.byRecordingId = reconciled.byRecordingId;
    this.integrationMatcher = new ImportMatcher(this.library);
  }

  resetDownloadsTransientState() {
    this.downloadsConsentConfirmOpen = false;
    this.downloadsRevokeConfirmOpen = false;
    this.downloadsPlaylistConfirm = null;
    this.downloadsRemoveConfirmId = null;
    this.downloadsClearAllConfirmOpen = false;
    this.downloadsPlayOfflineConfirmOpen = false;
    this.downloadsNote = '';
  }

  async reevaluateAlwaysOffline({ render = true, allowRetryFailed = false } = {}) {
    try {
      const scopeId = this.offlineDownloads.getScope().scopeId;
      const res = await this.offlineDownloads.reevaluateAlwaysOfflinePlaylists({
        playlists: this.integrations.list(),
        library: this.library,
        matcher: this.integrationMatcher,
        expectedScopeId: scopeId,
        allowRetryFailed,
      });
      if (res.queuedCount > 0) {
        this.reconcileLibraryWithOfflineCopies();
        this.updateBadges();
        if (render && (this.activeView === 'downloads' || this.activeView === 'integrations')) {
          this.renderView();
        }
      }
      return res;
    } catch {
      return { ran: false, reason: 'error', queuedCount: 0 };
    }
  }

  handleOfflineDownloadsChange() {
    this.reconcileLibraryWithOfflineCopies();
    this.updateBadges();
    if (['downloads', 'songs', 'integrations', 'dj', 'library'].includes(this.activeView)) {
      this.renderView();
    }
  }

  resetIntegrationTransientState() {
    this.integrationDrafts = [];
    this.integrationCsv = null;
    this.integrationCsvMapping = null;
    this.integrationCsvName = '';
    this.integrationRestorePending = null;
    this.integrationSelectedId = null;
    this.integrationReviewPosition = null;
    this.integrationReviewQuery = '';
    this.integrationPendingOnly = false;
    this.integrationPlayConfirmOpen = false;
    this.integrationDeleteConfirmId = null;
    this.integrationNote = '';
    this.integrationScopeWhenPicked = null;
  }

  reevaluateIntegrations({ render = true } = {}) {
    this.integrationMatcher = new ImportMatcher(this.library);
    this.integrationPlayConfirmOpen = false;
    this.updateBadges();
    if (render && this.activeView === 'integrations') {
      this.renderView();
    }
  }

  handleIntegrationsChange() {
    this.updateBadges();
    if (this.activeView === 'integrations') {
      this.renderView();
    }
  }

  handleListeningChange() {
    this.updateBadges();
    this.renderStats();
    if (this.activeView === 'listening' && !this.listeningClearConfirmOpen) {
      this.renderView();
    }
  }

  configureSleepTimer(val) {
    clearTimeout(this.sleepTimeout);
    this.sleepTimeout = null;
    this.sleepEndOfTrack = false;
    if (val === '0') {
      this.toast('Temporizador para dormir desligado.');
    } else if (val === 'track') {
      this.sleepEndOfTrack = true;
      this.toast('A reprodução pausará ao fim desta faixa.');
    } else {
      const minutes = Number(val);
      this.sleepTimeout = setTimeout(() => {
        this.pauseCurrent();
        this.el.sleepTimer.value = '0';
        this.toast('Temporizador para dormir concluído.');
      }, minutes * 60 * 1000);
      this.toast(`Temporizador definido para ${minutes} min.`);
    }
  }

  handleTimeUpdate(posMs, durMs) {
    if (!this.audio.currentUrl || !this.playbackOccurrence || this.queue.current !== this.playbackOccurrence) return;
    this.queue.positionMs = posMs;
    if (durMs > 0 && this.queue.current && !this.queue.current.durationMs) {
      this.queue.current.durationMs = durMs;
    }
    this.listening.onTimeUpdate(posMs, durMs || this.queue.current?.durationMs || 0);
    this.renderProgress();
    this.renderLyrics();
    const now = Date.now();
    if (now - this.lastCheckpointSave > 2000) {
      this.persistCheckpoint(false);
    }
    if (now - this.lastStatePush > 4000) {
      this.pushConnectState(false);
    }
  }

  handleMetadata(durMs) {
    if (durMs > 0 && this.playbackOccurrence && this.queue.current === this.playbackOccurrence) {
      this.queue.current.durationMs = durMs;
      const track = this.byRecordingId.get(this.queue.current.recordingId);
      if (track) track.durationMs = durMs;
      this.renderProgress();
      this.pushConnectState(false);
    }
  }

  handlePlayState(state) {
    this.playbackStatus = state;
    if (state === 'playing') {
      const cur = this.queue.current;
      const track = cur ? (this.byRecordingId.get(cur.recordingId) || cur) : null;
      if (track) {
        this.listening.onPlay(track, this.audio.positionMs);
      }
    } else if (state === 'paused' || state === 'awaiting_interaction') {
      this.listening.onPause(this.audio.positionMs);
    }
    this.el.autoplayBanner.hidden = state !== 'awaiting_interaction';
    this.renderNowPlaying();
    this.pushConnectState(true);
  }

  handleTrackEnded() {
    this.listening.onEnded(this.audio.durationMs || this.audio.positionMs);
    if (this.sleepEndOfTrack) {
      this.sleepEndOfTrack = false;
      this.el.sleepTimer.value = '0';
      this.pauseCurrent();
      this.toast('Reprodução pausada ao fim da faixa.');
      return;
    }
    this.nextTrack({ automatic: true });
  }

  persistCheckpoint(force) {
    if (this.queue.temporaryPlayback) return;
    const now = Date.now();
    if (!force && now - this.lastCheckpointSave < 1800) return;
    this.lastCheckpointSave = now;
    this.libraryStore.saveNativeSessions(this.queue.savedSessions);
    this.savedCheckpoint = this.captureActiveQueue();
    try {
      if (!this.namedQueues.capture(this.savedCheckpoint)) throw new Error('A fila ativa foi excluída em outra aba.');
      this.queueStorageFailed = false;
    } catch (error) {
      if (!this.queueStorageFailed) this.toast(error.message);
      this.queueStorageFailed = true;
    }
  }

  updateMediaSession(track) {
    if (!('mediaSession' in navigator) || typeof MediaMetadata === 'undefined') return;
    track = this.displayLibraryTrack(track);
    const cover = this.isLibraryTrack(this.byRecordingId.get(track.recordingId)) ? this.libraryView.cover(track.recordingId) : null;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title,
      artist: track.artist,
      album: track.album,
      ...(cover ? { artwork: [{ src: cover }] } : {}),
    });
  }

  // ===== Ouvira Connect (Host + Remote) =====
  buildPublicState() {
    const cur = this.queue.current;
    return {
      queueVersion: this.queue.queueVersion,
      queue: this.queue.queue.map((item) => ({
        occurrenceId: item.occurrenceId,
        recordingId: item.recordingId,
        sourceRefId: item.sourceRefId,
        title: item.title,
        artist: item.artist,
        album: item.album,
        durationMs: item.durationMs || 0,
        available: this.byRecordingId.has(item.recordingId),
        hasLyrics: Boolean(this.byRecordingId.get(item.recordingId)?.lyrics?.length),
        coverTint: item.coverTint || null,
      })),
      currentIndex: this.queue.currentIndex,
      playing: this.playbackStatus === 'playing',
      playbackStatus: this.playbackStatus,
      positionMs: this.audio.positionMs || this.queue.positionMs || 0,
      durationMs: this.audio.durationMs || cur?.durationMs || 0,
      volume: this.prefs.volume,
      shuffle: this.queue.shuffle,
      shuffleOrder: this.queue.shuffleOrder,
      repeat: this.queue.repeat,
      availableRecordingIds: this.library.map((t) => t.recordingId),
    };
  }

  async initConnectHost(customBaseUrl = null) {
    if (this.hostClient) {
      this.hostClient.stopListening();
    }
    const baseUrl = customBaseUrl || this.prefs.connectBaseUrl || (typeof window !== 'undefined' && window.location?.origin && window.location.origin !== 'null' ? window.location.origin : '');
    if (!baseUrl.startsWith('http')) {
      this.updateConnectBadge(false, 'Arquivo local');
      return;
    }

    const client = new ConnectHostClient(baseUrl);
    try {
      await client.checkHealth();
      const savedMeta = loadHostSessionMeta();
      const reg = await client.register({
        sessionId: savedMeta?.sessionId,
        deviceName: this.prefs.deviceName || 'Ouvira Web',
        platform: 'web',
        profileId: 'visitante',
        profileName: 'Visitante local',
        state: this.buildPublicState(),
      });
      saveHostSessionMeta({ sessionId: reg.session.sessionId });
      this.hostClient = client;
      this.prefs.connectBaseUrl = baseUrl;
      savePrefs(this.prefs);

      const pairingsData = await client.listPairings();
      this.pairings = pairingsData.pairings || [];

      client.startListening({
        onCommand: (cmd) => this.handleRemoteCommand(cmd),
        onPairingChange: async (evName, pairing) => {
          const data = await client.listPairings();
          this.pairings = data.pairings || [];
          if (evName === 'pairing_created') {
            this.currentPairCode = null;
            this.toast(`Pareado com "${pairing.controllerName}".`);
          } else if (evName === 'pairing_revoked') {
            this.toast(`Pareamento revogado: ${pairing.controllerName}.`);
          }
          if (this.activeView === 'connect') this.renderView();
        },
        onTransfer: async ({ targetState }) => {
          await this.applyTransferredState(targetState);
        },
        onStatusChange: (ok) => {
          this.updateConnectBadge(ok, ok ? 'Online' : 'Reconectando');
        },
      });

      this.updateConnectBadge(true, 'Online');
      if (this.activeView === 'connect') this.renderView();
    } catch {
      this.hostClient = null;
      this.updateConnectBadge(false, 'Offline');
      if (this.activeView === 'connect') this.renderView();
    }
  }

  updateConnectBadge(online, label) {
    this.el.badges.connect.textContent = label;
    this.el.sidebarConnectPill.className = `status-pill ${online ? 'ok' : ''}`;
    this.el.sidebarConnectPill.innerHTML = `<span class="dot"></span><span>${escapeHtml(label)}</span>`;
  }

  async pushConnectState(force = false) {
    if (this.cloudRemote?.hostEnabled) {
      this.cloudRemote.scheduleStatePush(force ? 350 : 2500);
    }
    if (!this.hostClient?.connected) return;
    const now = Date.now();
    if (!force && now - this.lastStatePush < 1200) return;
    this.lastStatePush = now;
    try {
      await this.hostClient.pushState(this.buildPublicState());
    } catch {
      // Silencioso em quedas momentâneas
    }
  }

  buildCloudPlaybackState() {
    const cur = this.queue.current;
    return buildCloudPlaybackState({
      playing: this.playbackStatus === 'playing',
      playbackStatus: this.playbackStatus,
      title: cur?.title || '',
      artist: cur?.artist || '',
      album: cur?.album || '',
      positionMs: this.audio.currentUrl ? this.audio.positionMs : (this.queue.positionMs || 0),
      durationMs: this.audio.durationMs || cur?.durationMs || 0,
      volumePct: Math.round((this.prefs.volume ?? 0.85) * 100),
      shuffle: this.queue.shuffle,
      repeat: this.queue.repeat,
      queueSize: this.queue.queue.length,
      currentIndex: this.queue.queue.length ? this.queue.currentIndex : -1,
    });
  }

  async handleCloudRemoteCommand(cmd) {
    let status = 'executed';
    let message = 'Executado com sucesso.';
    try {
      switch (cmd.type) {
        case 'play': {
          const res = await this.playCurrent();
          status = res.status === 'awaiting_interaction' ? 'awaiting_interaction' : (res.ok ? 'executed' : 'rejected');
          message = res.message || 'Reprodução iniciada.';
          break;
        }
        case 'pause':
          this.pauseCurrent();
          message = 'Reprodução pausada.';
          break;
        case 'toggle': {
          const res = await this.togglePlayPause();
          status = res.status === 'awaiting_interaction' ? 'awaiting_interaction' : (res.ok ? 'executed' : 'rejected');
          message = res.message || (this.playbackStatus === 'playing' ? 'Tocando.' : 'Pausado.');
          break;
        }
        case 'next': {
          const res = await this.nextTrack();
          status = res.status === 'awaiting_interaction' ? 'awaiting_interaction' : 'executed';
          message = `Avançado para "${this.queue.current?.title || 'fim da fila'}".`;
          break;
        }
        case 'previous': {
          const res = await this.previousTrack();
          status = res.status === 'awaiting_interaction' ? 'awaiting_interaction' : 'executed';
          message = `Voltou para "${this.queue.current?.title || 'início'}".`;
          break;
        }
        case 'seek':
          this.seekTo(cmd.payload?.positionMs ?? 0);
          message = `Posição ajustada para ${millisText(cmd.payload?.positionMs ?? 0)}.`;
          break;
        case 'set_volume': {
          const pct = Math.max(0, Math.min(100, Math.round(Number(cmd.payload?.volumePct ?? 85))));
          this.setVolume(pct / 100);
          message = `Volume ajustado para ${pct}%.`;
          break;
        }
        case 'set_shuffle':
          this.queue.setShuffle(Boolean(cmd.payload?.enabled));
          this.renderNowPlaying();
          this.persistCheckpoint(true);
          message = this.queue.shuffle ? 'Aleatório ligado.' : 'Aleatório desligado.';
          break;
        case 'set_repeat': {
          const mode = repeatFromMedia3(cmd.payload?.mode);
          this.queue.setRepeat(mode);
          this.renderNowPlaying();
          this.persistCheckpoint(true);
          message = `Repetição: ${this._repeatLabel(cmd.payload?.mode)}.`;
          break;
        }
        default:
          status = 'rejected';
          message = `Comando não suportado: ${cmd.type}`;
      }
    } catch (err) {
      status = 'rejected';
      message = err?.message || 'Erro ao executar comando remoto.';
    }

    this.commandLog.unshift({
      commandId: cmd.id,
      type: cmd.type,
      controllerName: 'Conta (Remoto)',
      status,
      message,
      at: Date.now(),
    });
    if (this.commandLog.length > 30) this.commandLog.length = 30;
    if (this.activeView === 'connect') this.renderView();
    return { status, message };
  }

  handleCloudRemoteChange() {
    if (this.activeView === 'connect') {
      this.renderView();
    }
  }

  async handleRemoteCommand(cmd) {
    let status = 'executed';
    let message = 'Executado com sucesso.';
    try {
      switch (cmd.type) {
        case 'play': {
          const res = await this.playCurrent();
          status = res.status === 'awaiting_interaction' ? 'awaiting_interaction' : (res.ok ? 'executed' : 'rejected');
          message = res.message || 'Reprodução iniciada.';
          break;
        }
        case 'pause':
          this.pauseCurrent();
          message = 'Reprodução pausada.';
          break;
        case 'toggle': {
          const res = await this.togglePlayPause();
          status = res.status === 'awaiting_interaction' ? 'awaiting_interaction' : (res.ok ? 'executed' : 'rejected');
          message = res.message || (this.playbackStatus === 'playing' ? 'Tocando.' : 'Pausado.');
          break;
        }
        case 'next': {
          const res = await this.nextTrack();
          status = res.status === 'awaiting_interaction' ? 'awaiting_interaction' : 'executed';
          message = `Avançado para "${this.queue.current?.title || 'fim da fila'}".`;
          break;
        }
        case 'previous': {
          const res = await this.previousTrack();
          status = res.status === 'awaiting_interaction' ? 'awaiting_interaction' : 'executed';
          message = `Voltou para "${this.queue.current?.title || 'início'}".`;
          break;
        }
        case 'seek':
          this.seekTo(cmd.payload?.positionMs ?? 0);
          message = `Posição ajustada para ${millisText(cmd.payload?.positionMs ?? 0)}.`;
          break;
        case 'set_volume':
          this.setVolume(cmd.payload?.volume ?? this.prefs.volume);
          message = `Volume ajustado para ${Math.round(this.prefs.volume * 100)}%.`;
          break;
        case 'set_shuffle':
          this.queue.setShuffle(Boolean(cmd.payload?.enabled));
          this.renderNowPlaying();
          this.persistCheckpoint(true);
          message = this.queue.shuffle ? 'Aleatório ligado.' : 'Aleatório desligado.';
          break;
        case 'set_repeat':
          this.queue.setRepeat(cmd.payload?.mode || 'off');
          this.renderNowPlaying();
          this.persistCheckpoint(true);
          message = `Repetição: ${this.queue.repeat}.`;
          break;
        case 'play_occurrence': {
          const selected = this.queue.selectOccurrence(cmd.payload?.occurrenceId);
          if (!selected) {
            status = 'rejected';
            message = 'Ocorrência não encontrada na fila.';
          } else {
            const res = await this.loadCurrentTrack({ autoplay: true });
            status = res.status === 'awaiting_interaction' ? 'awaiting_interaction' : (res.ok ? 'executed' : 'rejected');
            message = res.message || `Tocando "${selected.title}".`;
          }
          break;
        }
        case 'queue_remove':
          this.queue.removeOccurrence(cmd.payload?.occurrenceId);
          this.renderAll();
          this.persistCheckpoint(true);
          message = 'Ocorrência removida da fila.';
          break;
        case 'queue_move':
          this.queue.moveOccurrence(cmd.payload?.occurrenceId, Number(cmd.payload?.delta) || 0);
          this.renderAll();
          this.persistCheckpoint(true);
          message = 'Fila reordenada.';
          break;
        case 'restore_previous_session':
          if (cmd.payload?.restoredState) {
            await this.applyTransferredState(cmd.payload.restoredState);
            message = 'Sessão anterior restaurada.';
          } else if (this.queue.restoreSnapshot(cmd.payload?.snapshotId)) {
            await this.loadCurrentTrack({ autoplay: false, startPositionMs: this.queue.positionMs });
            message = 'Sessão anterior restaurada localmente.';
          } else {
            status = 'rejected';
            message = 'Nenhuma sessão anterior disponível.';
          }
          break;
        default:
          status = 'rejected';
          message = `Comando não tratado: ${cmd.type}`;
      }
    } catch (err) {
      status = 'error';
      message = err?.message || 'Erro ao executar comando remoto.';
    }

    this.commandLog.unshift({
      commandId: cmd.commandId,
      type: cmd.type,
      controllerName: cmd.controllerName || 'Remoto',
      status,
      message,
      at: Date.now(),
    });
    if (this.commandLog.length > 30) this.commandLog.length = 30;

    await this.hostClient?.acknowledgeCommand(cmd.commandId, {
      status,
      message,
      state: this.buildPublicState(),
    });
    if (this.activeView === 'connect') this.renderView();
  }

  async applyTransferredState(targetState) {
    if (!targetState) return;
    if (this.queue.queue.length > 0) {
      this.queue.saveSnapshot('Antes da transferência');
    }
    this.queue = new QueueEngine({
      queueVersion: targetState.queueVersion,
      queue: targetState.queue,
      currentIndex: targetState.currentIndex,
      positionMs: targetState.positionMs,
      shuffle: targetState.shuffle,
      shuffleOrder: targetState.shuffleOrder,
      repeat: targetState.repeat,
      savedSessions: this.queue.savedSessions,
    });
    const res = await this.loadCurrentTrack({
      autoplay: Boolean(targetState.playing),
      startPositionMs: targetState.positionMs || 0,
    });
    this.toast(
      res.status === 'awaiting_interaction'
        ? 'Sessão recebida! Clique em "Liberar áudio nesta aba" para tocar.'
        : 'Sessão recebida via Ouvira Connect.',
    );
    this.renderAll();
    this.pushConnectState(true);
  }

  // ===== Renderização =====
  renderAll() {
    this.updateBadges();
    this.renderNowPlaying();
    this.renderRemotePlayback();
    this.renderView();
    if (this.isAboutDialogOpen()) this.renderAboutDialog();
  }

  renderRemotePlayback() {
    const snap = this.remotePlayback?.getSnapshot();
    if (snap && this.el?.remotePlaybackPill && this.el?.remotePlaybackStatus) {
      const tone = snap.state === 'connected'
        ? 'ok'
        : (snap.state === 'connecting' ? 'warn' : '');
      this.el.remotePlaybackPill.className = `status-pill ${tone}`.trim();
      this.el.remotePlaybackStatus.textContent = `Reprodução remota: ${snap.statusLabel.toLowerCase()}`;
    }
    if (snap && this.el?.btnRemotePlayback) {
      this.el.btnRemotePlayback.disabled = !snap.canPrompt;
    }
    if (snap && this.el?.remotePlaybackNote) {
      if (snap.lastError) {
        this.el.remotePlaybackNote.textContent = snap.lastError;
      } else if (!snap.supported) {
        this.el.remotePlaybackNote.textContent = 'API Remote Playback indisponível neste navegador. Arquivos locais não são expostos na rede; para Chromecast, use o Ouvira no Android.';
      } else if (!snap.hasTrack) {
        this.el.remotePlaybackNote.textContent = 'Carregue uma faixa local para escolher um receptor. Arquivos locais (blob:) podem exigir Chromecast no Ouvira Android.';
      } else if (snap.state === 'connected') {
        this.el.remotePlaybackNote.textContent = 'Conectado ao receptor escolhido pela Remote Playback API do navegador.';
      } else {
        this.el.remotePlaybackNote.textContent = `${snap.availabilityLabel} Arquivos locais permanecem privados nesta aba; para Chromecast, use o Ouvira no Android.`;
      }
    }
    this.audioCenter?.updateRemotePlayback();
  }

  async promptRemotePlayback() {
    if (!this.remotePlayback) return null;
    const res = await this.remotePlayback.promptReceiver();
    if (res?.message) this.toast(res.message);
    this.renderRemotePlayback();
    return res;
  }

  updateBadges() {
    const catalog = this.library.map((track) => this.displayLibraryTrack(track));
    const albums = new Set(catalog.map((t) => t.album));
    const artists = new Set(catalog.map((t) => t.artist));
    const folders = new Set(this.library.map((t) => t.folder));
    this.el.badges.songs.textContent = String(this.library.length);
    this.el.badges.albums.textContent = String(albums.size);
    this.el.badges.artists.textContent = String(artists.size);
    this.el.badges.folders.textContent = String(folders.size + this.savedDirs.length);
    this.el.badges.favorites.textContent = String(this.favorites.size);
    if (this.el.badges.listening) {
      const lSnap = this.listening.getStatusSnapshot();
      this.el.badges.listening.textContent = !lSnap.enabled
        ? 'Desativada'
        : (lSnap.totalMsAll > 0 ? formatDurationPt(lSnap.totalMsAll) : 'Ativa');
    }
    this.el.badges.queue.textContent = String(this.queue.queue.length);
    this.el.badges.sessions.textContent = String(this.queue.savedSessions.length);
    if (this.el.badges.sync) {
      const snap = this.syncClient.getPublicSnapshot();
      if (!snap.configured || !snap.authenticated) {
        this.el.badges.sync.textContent = 'Visitante';
      } else if (!snap.linked) {
        this.el.badges.sync.textContent = 'Sem vínculo';
      } else {
        const label = snap.activeProfile?.name || 'Ativa';
        this.el.badges.sync.textContent = label.length > 10 ? `${label.slice(0, 9)}…` : label;
      }
    }
    if (this.el.badges.groups) {
      const snap = this.syncClient.getPublicSnapshot();
      const gSnap = this.groupShare.getPublicSnapshot();
      if (!snap.configured || !snap.authenticated) {
        this.el.badges.groups.textContent = 'Visitante';
      } else if (!snap.linked) {
        this.el.badges.groups.textContent = 'Sem vínculo';
      } else if (gSnap.groupsLoaded) {
        this.el.badges.groups.textContent = String(gSnap.groups.length);
      } else {
        this.el.badges.groups.textContent = 'Manual';
      }
    }
    if (this.el.badges.integrations) {
      const iSnap = this.integrations.getSnapshot();
      this.el.badges.integrations.textContent = String(iSnap.count);
    }
    if (this.el.badges.recognition && this.recognitionView) {
      this.el.badges.recognition.textContent = this.recognitionView.badgeText;
    }
    if (this.el.badges.downloads) {
      const dSnap = this.offlineDownloads.getSnapshot();
      if (dSnap.batch && dSnap.batch.status === BatchStatus.RUNNING) {
        this.el.badges.downloads.textContent = `${dSnap.batch.progressPct}%`;
      } else if (dSnap.batch && dSnap.batch.status === BatchStatus.PAUSED) {
        this.el.badges.downloads.textContent = 'Pausado';
      } else {
        this.el.badges.downloads.textContent = String(dSnap.managedCount);
      }
    }
  }

  renderNowPlaying() {
    const cur = this.queue.current;
    const isPlaying = this.playbackStatus === 'playing';
    this.el.playPauseIcon.innerHTML = `<use href="${isPlaying ? '#ic-pause' : '#ic-play'}"/>`;
    this.el.miniToggle.textContent = isPlaying ? 'Pausar' : 'Tocar';

    this.el.btnShuffle.classList.toggle('active', this.queue.shuffle);
    this.el.btnShuffle.setAttribute('aria-pressed', String(this.queue.shuffle));
    this.el.btnRepeat.classList.toggle('active', this.queue.repeat !== 'off');
    this.el.btnRepeat.title = this.queue.repeat === 'one'
      ? 'Repetir 1 faixa'
      : this.queue.repeat === 'all' ? 'Repetir fila' : 'Repetição desligada';

    if (!cur) {
      this.el.nowTitle.textContent = 'Escolha uma música';
      this.el.nowArtist.textContent = 'Arraste arquivos locais ou gere faixas de teste';
      this.el.miniTitle.textContent = 'Ouvira Web';
      this.el.miniArtist.textContent = 'Pronto para tocar';
      this.el.nowCover.style.background = 'linear-gradient(135deg,#332559,#171622)';
      this.renderNowCover(null);
      this.el.btnNowFav.innerHTML = '<svg width="22" height="22"><use href="#ic-heart"/></svg>';
      this.renderProgress();
      this.renderLyrics();
      return;
    }

    const track = this.displayLibraryTrack(cur);
    const fav = this.favorites.has(cur.recordingId);
    this.el.nowTitle.textContent = track.title;
    this.el.nowArtist.textContent = [track.artist, track.album].filter(Boolean).join(' · ');
    this.el.miniTitle.textContent = track.title;
    this.el.miniArtist.textContent = track.artist;
    this.el.nowCover.style.background = track?.coverTint || cur.coverTint || tintFor(cur.recordingId);
    this.renderNowCover(this.isLibraryTrack(this.byRecordingId.get(cur.recordingId)) ? this.libraryView.cover(cur.recordingId) : null);
    this.el.btnNowFav.classList.toggle('active', fav);
    this.el.btnNowFav.innerHTML = `<svg width="22" height="22"><use href="${fav ? '#ic-heart-fill' : '#ic-heart'}"/></svg>`;
    this.renderProgress();
    this.renderLyrics();
  }

  renderNowCover(cover) {
    const image = this.el.nowCover.querySelector('img');
    if (cover && image.getAttribute('src') !== cover) image.src = cover;
    if (!cover && image.hasAttribute('src')) image.removeAttribute('src');
    image.hidden = !cover;
    this.el.nowCover.querySelector('svg').classList.toggle('library-default-cover-hidden', Boolean(cover));
  }

  renderProgress() {
    const dur = this.audio.durationMs || this.queue.current?.durationMs || 0;
    const pos = this.audio.currentUrl ? this.audio.positionMs : (this.queue.positionMs || 0);
    this.el.timeCurrent.textContent = millisText(pos);
    this.el.timeTotal.textContent = millisText(dur);
    this.el.seekBar.value = dur > 0 ? String(Math.min(1000, Math.round((pos / dur) * 1000))) : '0';
  }

  renderLyrics() {
    const cur = this.queue.current;
    const track = cur ? this.byRecordingId.get(cur.recordingId) : null;
    const lines = track?.lyrics || [];
    const recId = cur?.recordingId || null;
    if (!lines.length) {
      if (this._lyricsCache?.empty && this._lyricsCache.recordingId === recId) return;
      this._lyricsCache = { recordingId: recId, lines: null, activeIdx: -1, empty: true };
      this.el.lyricsBox.innerHTML =
        '<span style="color:var(--dim);font-size:12.5px">Nenhuma letra sincronizada (.lrc) associada à faixa atual.</span>';
      return;
    }
    const pos = this.audio.currentUrl ? this.audio.positionMs : this.queue.positionMs;
    const activeIdx = activeLyricIndex(lines, pos);
    if (this._lyricsCache && !this._lyricsCache.empty
      && this._lyricsCache.recordingId === recId
      && this._lyricsCache.lines === lines) {
      if (this._lyricsCache.activeIdx === activeIdx) return;
      const nodes = this.el.lyricsBox.querySelectorAll('.lyric-line');
      if (nodes.length === lines.length) {
        if (this._lyricsCache.activeIdx >= 0 && nodes[this._lyricsCache.activeIdx]) {
          nodes[this._lyricsCache.activeIdx].classList.remove('active');
        }
        if (activeIdx >= 0 && nodes[activeIdx]) {
          nodes[activeIdx].classList.add('active');
          nodes[activeIdx].scrollIntoView({ block: 'nearest', behavior: 'smooth' });
        }
        this._lyricsCache.activeIdx = activeIdx;
        return;
      }
    }
    this._lyricsCache = { recordingId: recId, lines, activeIdx, empty: false };
    this.el.lyricsBox.innerHTML = lines
      .map((l, idx) => `<div class="lyric-line ${idx === activeIdx ? 'active' : ''}">${escapeHtml(l.line)}</div>`)
      .join('');
    const activeEl = this.el.lyricsBox.querySelector('.lyric-line.active');
    if (activeEl) activeEl.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
  }

  renderStats() {
    const report = this.listening.buildReport({
      period: '7d',
      library: this.library,
      favorites: this.favorites,
    });
    if (!report.enabled) {
      this.el.statsBox.innerHTML = `
        <div style="font-size:12.5px;color:var(--dim);display:flex;flex-direction:column;gap:8px">
          <span><strong style="color:var(--text)">Minha escuta desativada por padrão</strong> (${escapeHtml(report.scope.label)}). Nenhum tempo está sendo registrado.</span>
          <button type="button" class="btn btn-sm btn-primary" id="btn-rail-open-listening">Abrir Minha escuta e Replay</button>
        </div>
      `;
      document.getElementById('btn-rail-open-listening')?.addEventListener('click', () => this.navigateTo('listening'));
      return;
    }
    if (!report.topTracks.length) {
      this.el.statsBox.innerHTML = `
        <div style="font-size:12.5px;color:var(--dim);display:flex;flex-direction:column;gap:8px">
          <span>Escuta ativa em <strong style="color:var(--text)">${escapeHtml(report.scope.label)}</strong>. Ouça faixas sem pular para preencher seu Replay local.</span>
          <button type="button" class="btn btn-sm" id="btn-rail-open-listening">Ver Minha escuta e Replay</button>
        </div>
      `;
      document.getElementById('btn-rail-open-listening')?.addEventListener('click', () => this.navigateTo('listening'));
      return;
    }
    this.el.statsBox.innerHTML = `
      <div style="font-size:12px;color:var(--dim);margin-bottom:4px;display:flex;justify-content:space-between;gap:8px;flex-wrap:wrap">
        <span>${escapeHtml(report.scope.label)} · 7 dias</span>
        <strong style="color:var(--text)">${escapeHtml(formatDurationPt(report.summary.totalMs))}</strong>
      </div>
      ${report.topTracks.slice(0, 4).map((t, i) => `
        <div class="log-item">
          <span><strong>#${i + 1}</strong> ${escapeHtml(t.title)} · ${escapeHtml(t.artist)}</span>
          <span style="color:var(--primary);font-weight:750">${escapeHtml(formatDurationPt(t.listenedMs))}</span>
        </div>
      `).join('')}
      <button type="button" class="btn btn-sm" id="btn-rail-open-listening" style="margin-top:4px">Abrir Replay completo</button>
    `;
    document.getElementById('btn-rail-open-listening')?.addEventListener('click', () => this.navigateTo('listening'));
  }

  renderView() {
    this.updateNavContext(this.activeView);
    const showSearch = ['songs', 'albums', 'artists', 'folders', 'favorites', 'downloads', 'library'].includes(this.activeView)
      || (this.activeView === 'integrations' && this.integrationReviewPosition === null && !this.integrationCsv);
    this.el.searchWrap.hidden = !showSearch;
    if (this.el.btnClearSearch) this.el.btnClearSearch.hidden = !this.searchQuery;
    this.el.searchInput.placeholder = this.activeView === 'integrations'
      ? 'Buscar em playlists importadas, faixas ou pendências (ignora acentos)'
      : (this.activeView === 'downloads'
        ? 'Buscar em cópias offline gerenciadas no IndexedDB (ignora acentos)'
        : 'Buscar por música, artista, álbum ou pasta (ignora acentos)');

    if (this.activeView === 'favorites' || this.activeView === 'songs') {
      const favOnly = this.activeView === 'favorites';
      this.el.viewTitle.textContent = favOnly ? 'Favoritas' : 'Músicas';
      const list = this.trackSearchIndex.filter(this.library, this.searchQuery, {
        favoritesOnly: favOnly,
        favoriteIds: this.favorites,
        displayFn: (track) => this.displayLibraryTrack(track),
      });
      this.el.viewMeta.textContent = `${list.length} ${list.length === 1 ? 'música' : 'músicas'} · 100% local neste navegador`;
      this.renderTrackList(list, { emptyKind: favOnly ? 'favorites' : 'songs' });
      return;
    }

    if (this.activeView === 'library') {
      this.libraryView.render();
      return;
    }

    if (this.activeView === 'dj') {
      this.el.viewTitle.textContent = 'Ouvira DJ';
      this.el.viewMeta.textContent = `${this.djStore.scope.label} · Recomendações neste navegador`;
      this.djView.render(this.el.viewContent);
      return;
    }

    if (this.activeView === 'listening') {
      this.renderListeningView();
      return;
    }

    if (this.activeView === 'albums' || this.activeView === 'artists' || this.activeView === 'folders') {
      this.renderGroupedView(this.activeView);
      return;
    }

    if (this.activeView === 'queue') {
      this.renderQueueView();
      return;
    }

    if (this.activeView === 'audio') {
      this.el.viewTitle.textContent = 'Central de áudio';
      this.el.viewMeta.textContent = 'Ajustes de reprodução neste navegador';
      this.audioCenter.render(this.el.viewContent);
      return;
    }

    if (this.activeView === 'sessions') {
      this.renderSessionsView();
      return;
    }

    if (this.activeView === 'connect') {
      this.renderConnectView();
      return;
    }

    if (this.activeView === 'sync') {
      this.renderSyncView();
      return;
    }

    if (this.activeView === 'groups') {
      this.renderGroupsView();
      return;
    }

    if (this.activeView === 'integrations') {
      this.renderIntegrationsView();
      return;
    }

    if (this.activeView === 'recognition') {
      this.recognitionView.render();
      return;
    }

    if (this.activeView === 'downloads') {
      this.renderDownloadsView();
    }
  }

  buildEmptyStateHtml(spec, { badge = '' } = {}) {
    return `
      <div class="panel empty-state" role="status">
        ${badge ? `<span class="empty-state-badge">${escapeHtml(badge)}</span>` : ''}
        <h3>${escapeHtml(spec.title)}</h3>
        <p>${escapeHtml(spec.body)}</p>
        ${spec.actions?.length ? `
          <div class="action-row">
            ${spec.actions.map((action) => `
              <button type="button" class="btn ${action.primary ? 'btn-primary' : ''}" data-empty-action="${escapeHtml(action.id)}">
                ${escapeHtml(action.label)}
              </button>
            `).join('')}
          </div>
        ` : ''}
      </div>
    `;
  }

  bindEmptyStateActions(container) {
    container.querySelectorAll('[data-empty-action]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const action = btn.dataset.emptyAction;
        if (action === 'files') this.el.filePicker.click();
        else if (action === 'folder') this.pickFolder();
        else if (action === 'demo') this.loadLocalDemoTracks();
        else if (action === 'clear-search') this.clearLibrarySearch({ focusInput: true });
        else if (action === 'go-songs') this.navigateTo('songs');
        else if (action === 'go-downloads') this.navigateTo('downloads');
        else if (action === 'go-audio') this.navigateTo('audio');
        else if (action === 'go-library') this.navigateTo('library');
        else if (action === 'go-sync') this.navigateTo('sync');
        else if (action === 'open-about') this.openAboutDialog(btn);
        else if (action === 'dismiss-welcome') this.setCurrentScopeWelcomeDismissed(true);
      });
    });
  }

  getActiveScopeMeta() {
    const scope = this.listening?.scope || this.offlineDownloads?.getScope?.() || { scopeId: 'guest', label: 'Visitante local' };
    return {
      scopeId: scope.scopeId || 'guest',
      label: scope.label || 'Visitante local',
    };
  }

  isCurrentScopeWelcomeDismissed() {
    return isWelcomeDismissed(this.prefs, this.getActiveScopeMeta().scopeId);
  }

  setCurrentScopeWelcomeDismissed(dismissed, { announce = true } = {}) {
    const { scopeId } = this.getActiveScopeMeta();
    this.prefs.welcomeDismissedByScope = setWelcomeDismissed(this.prefs, scopeId, dismissed);
    savePrefs(this.prefs);
    if (this.activeView === 'songs') this.renderView();
    if (this.isAboutDialogOpen()) this.renderAboutDialog();
    if (announce) {
      this.toast(dismissed
        ? 'Guia de primeiro uso ocultado. Reabra quando quiser em Versão, privacidade e diagnóstico.'
        : 'Guia de primeiro uso reativado para a biblioteca vazia.');
    }
  }

  buildFirstUseHtml(guide) {
    return `
      <section class="first-use-hero" id="first-use-guide" aria-labelledby="first-use-title">
        <div class="first-use-head">
          <div class="first-use-heading-wrap">
            <span class="empty-state-badge">${escapeHtml(guide.eyebrow)}</span>
            <h2 class="first-use-title" id="first-use-title">${escapeHtml(guide.title)}</h2>
            <p class="first-use-subtitle">${escapeHtml(guide.subtitle)}</p>
          </div>
          <button type="button" class="btn btn-sm" id="btn-dismiss-welcome" data-empty-action="dismiss-welcome">
            ${escapeHtml(guide.dismissLabel)}
          </button>
        </div>
        ${guide.storageNotice ? `<div class="first-use-notice" role="status">${escapeHtml(guide.storageNotice)}</div>` : ''}
        <div class="first-use-grid">
          ${guide.cards.map((card) => `
            <article class="first-use-card" data-first-use-card="${escapeHtml(card.id)}">
              <div class="first-use-card-top">
                <span class="first-use-step" aria-hidden="true">${escapeHtml(card.step)}</span>
                <h4>${escapeHtml(card.title)}</h4>
                <p>${escapeHtml(card.body)}</p>
              </div>
              <div class="action-row">
                ${card.actions.map((action) => `
                  <button type="button" class="btn btn-sm ${action.primary ? 'btn-primary' : ''}" data-empty-action="${escapeHtml(action.id)}">
                    ${escapeHtml(action.label)}
                  </button>
                `).join('')}
              </div>
            </article>
          `).join('')}
        </div>
        <div class="first-use-footer">
          <span>Zero telemetria · Zero upload silencioso · Reprodução 100% local</span>
          <button type="button" class="btn btn-sm" data-empty-action="open-about">
            Sobre, privacidade e diagnóstico (${escapeHtml(guide.version)})
          </button>
        </div>
      </section>
    `;
  }

  isAboutDialogOpen() {
    return Boolean(this.el?.aboutDialog && (this.el.aboutDialog.open || this.el.aboutDialog.hasAttribute('open')));
  }

  async refreshLocalDiagnostics() {
    try {
      const remoteSnap = this.remotePlayback?.getSnapshot?.();
      this.localDiagnostics = await probeLocalCapabilities({
        indexedDbFailed: this._indexedDbFailed,
        supportsWebAudio: this.audio?.supportsWebAudio,
        supportsOutputSelection: this.audio?.supportsOutputSelection,
        supportsRemotePlayback: Boolean(remoteSnap?.supported),
      });
    } catch {
      this.localDiagnostics = null;
    }
    if (this.isAboutDialogOpen()) {
      this.renderAboutDialog();
    } else if (this.activeView === 'songs' && this.library.length === 0 && !this.searchQuery && !this.isCurrentScopeWelcomeDismissed()) {
      this.renderView();
    }
    return this.localDiagnostics;
  }

  openAboutDialog(triggerEl = null) {
    const dialog = this.el?.aboutDialog;
    if (!dialog) return;
    this._aboutReturnFocus = triggerEl || document.activeElement;
    this.setMobileNavOpen(false);
    this.renderAboutDialog();
    if (!this.isAboutDialogOpen()) {
      if (typeof dialog.showModal === 'function') {
        try {
          dialog.showModal();
        } catch {
          dialog.setAttribute('open', '');
        }
      } else {
        dialog.setAttribute('open', '');
      }
    }
    void this.refreshLocalDiagnostics();
  }

  closeAboutDialog() {
    const dialog = this.el?.aboutDialog;
    if (!dialog || !this.isAboutDialogOpen()) return;
    if (typeof dialog.close === 'function') {
      try {
        dialog.close();
      } catch {
        dialog.removeAttribute('open');
      }
    } else {
      dialog.removeAttribute('open');
    }
  }

  renderAboutDialog() {
    const body = this.el?.aboutDialogBody;
    if (!body) return;
    const scope = this.getActiveScopeMeta();
    const model = buildAboutDiagnosticsModel({
      diagnostics: this.localDiagnostics,
      scopeLabel: scope.label,
      libraryCount: this.library.length,
      offlineCount: this.offlineDownloads?.listManagedCopies?.().length || 0,
      welcomeDismissed: this.isCurrentScopeWelcomeDismissed(),
      theme: this.prefs.theme,
    });
    const diag = model.diagnostics;
    body.innerHTML = `
      <section class="about-section" aria-labelledby="about-version-heading">
        <div class="about-section-head">
          <h3 id="about-version-heading">${escapeHtml(model.appName)} ${escapeHtml(model.version)}</h3>
          <span class="empty-state-badge">100% local · Sem telemetria</span>
        </div>
        <div class="about-summary-grid">
          <div class="about-kpi">
            <span class="about-kpi-label">Versão Web</span>
            <span class="about-kpi-value">${escapeHtml(model.version)}</span>
          </div>
          <div class="about-kpi">
            <span class="about-kpi-label">Escopo ativo</span>
            <span class="about-kpi-value">${escapeHtml(model.scopeLabel)}</span>
          </div>
          <div class="about-kpi">
            <span class="about-kpi-label">Biblioteca na aba</span>
            <span class="about-kpi-value">${model.libraryCount} ${model.libraryCount === 1 ? 'faixa' : 'faixas'}</span>
          </div>
          <div class="about-kpi">
            <span class="about-kpi-label">Cópias offline</span>
            <span class="about-kpi-value">${model.offlineCount} ${model.offlineCount === 1 ? 'cópia' : 'cópias'}</span>
          </div>
        </div>
        ${diag?.storageDegraded ? `
          <div class="first-use-notice" role="status">
            Armazenamento local parcialmente indisponível neste navegador. A reprodução de arquivos segue ativa em memória durante esta sessão.
          </div>
        ` : ''}
      </section>

      <section class="about-section" aria-labelledby="about-privacy-heading">
        <h3 id="about-privacy-heading">Privacidade e transparência</h3>
        <ul class="privacy-list">
          ${model.privacy.map((item) => `
            <li class="privacy-item">
              <strong>${escapeHtml(item.title)}</strong>
              <span>${escapeHtml(item.detail)}</span>
            </li>
          `).join('')}
        </ul>
      </section>

      <section class="about-section" aria-labelledby="about-diag-heading">
        <div class="about-section-head">
          <div>
            <h3 id="about-diag-heading">Diagnóstico local de recursos</h3>
            <p class="sync-note" style="margin:2px 0 0">
              ${diag
                ? `${diag.summary.availableCount} disponíveis · ${diag.summary.fallbackCount} com alternativa · ${diag.summary.unavailableCount} indisponíveis (sem rede, sem dados pessoais).`
                : 'Verificando recursos locais neste navegador…'}
            </p>
          </div>
          <button type="button" class="btn btn-sm" id="btn-about-rerun-diag">Reexecutar diagnóstico local</button>
        </div>
        ${diag ? `
          <ul class="diag-list">
            ${diag.items.map((item) => `
              <li class="diag-item" data-diag-id="${escapeHtml(item.id)}">
                <div class="diag-item-head">
                  <span class="diag-item-title">${escapeHtml(item.label)}</span>
                  <span class="diag-badge is-${escapeHtml(item.status)}">${escapeHtml(item.statusLabel)}</span>
                </div>
                <span class="diag-item-detail">${escapeHtml(item.detail)}</span>
              </li>
            `).join('')}
          </ul>
        ` : ''}
      </section>

      <section class="about-section" aria-labelledby="about-actions-heading">
        <h3 id="about-actions-heading">Ações rápidas (arquivos, offline e configurações)</h3>
        <div class="action-row">
          ${model.quickActions.map((action) => `
            <button type="button" class="btn btn-sm ${action.primary ? 'btn-primary' : ''}" data-about-action="${escapeHtml(action.id)}">
              ${escapeHtml(action.label)}
            </button>
          `).join('')}
          <button type="button" class="btn btn-sm" id="btn-about-toggle-welcome">
            ${model.welcomeDismissed ? 'Mostrar guia de primeiro uso' : 'Ocultar guia de primeiro uso'}
          </button>
        </div>
        <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap;padding-top:6px;border-top:1px solid var(--line)">
          <span style="font-size:12.5px;font-weight:750;color:var(--dim)">Tema visual</span>
          <div class="theme-pills" role="group" aria-label="Escolher tema no painel de configurações" style="min-width:210px">
            <button type="button" data-about-theme="escuro" aria-pressed="${model.theme === 'escuro'}">Escuro</button>
            <button type="button" data-about-theme="amoled" aria-pressed="${model.theme === 'amoled'}">AMOLED</button>
            <button type="button" data-about-theme="claro" aria-pressed="${model.theme === 'claro'}">Claro</button>
          </div>
        </div>
      </section>
    `;

    body.querySelector('#btn-about-rerun-diag')?.addEventListener('click', async () => {
      await this.refreshLocalDiagnostics();
      this.toast('Diagnóstico local atualizado (sem uso de rede).');
    });
    body.querySelector('#btn-about-toggle-welcome')?.addEventListener('click', () => {
      this.setCurrentScopeWelcomeDismissed(!this.isCurrentScopeWelcomeDismissed());
    });
    body.querySelectorAll('[data-about-theme]').forEach((btn) => {
      btn.addEventListener('click', () => this.applyTheme(btn.dataset.aboutTheme));
    });
    body.querySelectorAll('[data-about-action]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const action = btn.dataset.aboutAction;
        this.closeAboutDialog();
        if (action === 'files') this.el.filePicker.click();
        else if (action === 'folder') this.pickFolder();
        else if (action === 'demo') this.loadLocalDemoTracks();
        else if (action === 'go-downloads') this.navigateTo('downloads');
        else if (action === 'go-audio') this.navigateTo('audio');
        else if (action === 'go-library') this.navigateTo('library');
        else if (action === 'go-sync') this.navigateTo('sync');
      });
    });
  }

  buildListPagerHtml(win, { kind, label, extraHtml = '', footer = false } = {}) {
    if (win.pageCount <= 1 && !extraHtml) return '';
    return `
      <div class="list-window-bar ${footer ? 'is-footer' : ''}" role="navigation" aria-label="${escapeHtml(label)}">
        <span class="list-window-summary">
          Exibindo ${win.startIndex + 1}–${win.endIndex} de ${win.total}
        </span>
        <div class="list-pager">
          ${extraHtml}
          ${win.pageCount > 1 ? `
            <button type="button" class="btn btn-sm" data-list-page="${escapeHtml(kind)}:${win.page - 1}" ${win.hasPrev ? '' : 'disabled'}>Anterior</button>
            <span class="list-pager-status">Página ${win.page + 1} de ${win.pageCount}</span>
            <button type="button" class="btn btn-sm" data-list-page="${escapeHtml(kind)}:${win.page + 1}" ${win.hasNext ? '' : 'disabled'}>Próxima</button>
          ` : ''}
        </div>
      </div>
    `;
  }

  bindListPager(container) {
    container.querySelectorAll('[data-list-page]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const [kind, rawPage] = btn.dataset.listPage.split(':');
        const nextPage = Math.max(0, Number(rawPage) || 0);
        if (kind === 'tracks') this.trackListPage = nextPage;
        else if (kind === 'groups') this.groupListPage = nextPage;
        else if (kind === 'queue') this.queueListPage = nextPage;
        this.renderView();
        this.el.viewTitle?.focus();
      });
    });
  }

  renderTrackList(tracks, { emptyKind = 'songs', emptyTitle = '', groupLabel = '', headerExtra = '' } = {}) {
    if (!tracks.length) {
      if (emptyKind === 'songs' && shouldShowFirstUseGuide({
        libraryCount: this.library.length,
        searchQuery: this.searchQuery,
        activeView: this.activeView,
        dismissed: this.isCurrentScopeWelcomeDismissed(),
      })) {
        const guide = buildFirstUseGuide({
          scopeLabel: this.getActiveScopeMeta().label,
          storageDegraded: Boolean(this.localDiagnostics?.storageDegraded),
        });
        this.el.viewContent.innerHTML = `${headerExtra}${this.buildFirstUseHtml(guide)}`;
        this.bindEmptyStateActions(this.el.viewContent);
        return;
      }
      const spec = describeEmptyState(emptyKind, {
        query: this.searchQuery,
        libraryCount: this.library.length,
        groupLabel,
      });
      if (emptyTitle && spec.kind === 'library-empty') spec.title = emptyTitle;
      const badge = spec.kind === 'search-empty' ? 'Busca sem correspondência' : '100% local';
      this.el.viewContent.innerHTML = `${headerExtra}${this.buildEmptyStateHtml(spec, { badge })}`;
      this.bindEmptyStateActions(this.el.viewContent);
      return;
    }

    const win = slicePage(tracks, this.trackListPage, DEFAULT_TRACK_PAGE_SIZE);
    this.trackListPage = win.page;
    const currentRecId = this.queue.current?.recordingId;
    const pagerTop = this.buildListPagerHtml(win, { kind: 'tracks', label: 'Paginação da lista de músicas' });
    const pagerBottom = win.pageCount > 1
      ? this.buildListPagerHtml(win, { kind: 'tracks', label: 'Paginação inferior da lista de músicas', footer: true })
      : '';

    this.el.viewContent.innerHTML = `
      ${headerExtra}
      <div class="panel">
        ${pagerTop}
        <ul class="track-list" data-track-list-delegated="true">
          ${win.items.map((t, localIdx) => {
            const globalIdx = win.startIndex + localIdx;
            const isCur = t.recordingId === currentRecId;
            const fav = this.favorites.has(t.recordingId);
            const isOffline = this.offlineDownloads.hasCopy(t.recordingId);
            const editable = this.isLibraryTrack(t);
            const cover = editable ? this.libraryView.cover(t.recordingId) : null;
            return `
              <li class="track-row ${isCur ? 'current' : ''} ${editable ? 'library-editable-track' : ''}">
                <div class="cover-tile" style="background:${t.coverTint}">${cover
                  ? `<img class="library-cover-image" src="${escapeHtml(cover)}" alt="" loading="lazy">`
                  : escapeHtml((t.title[0] || 'O').toUpperCase())}</div>
                <div class="track-info" data-play-idx="${globalIdx}">
                  <div class="track-title">${escapeHtml(t.title)} ${isOffline ? '<span class="offline-pill">Offline</span>' : ''}</div>
                  <div class="track-sub">${escapeHtml(t.artist)} · ${escapeHtml(t.album)}${t.lyrics?.length ? ' · LRC' : ''}${isOffline && !t.file ? ' · Cópia no IndexedDB' : ''}</div>
                </div>
                <span class="track-time">${millisText(t.durationMs)}</span>
                <div class="track-actions">
                  ${editable ? `<button type="button" class="btn btn-sm" data-edit-track="${escapeHtml(t.recordingId)}"
                    data-library-focus="edit-${escapeHtml(t.recordingId)}" aria-label="Editar ${escapeHtml(t.title)}">Editar</button>` : ''}
                  <button type="button" class="btn btn-sm" data-next-rec="${escapeHtml(t.recordingId)}" title="Tocar a seguir">A seguir</button>
                  <button type="button" class="btn btn-sm" data-add-rec="${escapeHtml(t.recordingId)}" title="Adicionar à fila (permite repetições A, B, A)">+ Fila</button>
                  <button type="button" class="icon-btn ${fav ? 'active' : ''}" data-fav-rec="${escapeHtml(t.recordingId)}" aria-label="Favoritar">
                    <svg width="18" height="18"><use href="${fav ? '#ic-heart-fill' : '#ic-heart'}"/></svg>
                  </button>
                </div>
              </li>
            `;
          }).join('')}
        </ul>
        ${pagerBottom}
      </div>
    `;

    this.bindListPager(this.el.viewContent);

    const listEl = this.el.viewContent.querySelector('[data-track-list-delegated]');
    listEl?.addEventListener('click', async (event) => {
      const target = event.target.closest('[data-edit-track], [data-next-rec], [data-add-rec], [data-fav-rec], [data-play-idx]');
      if (!target) return;
      if (target.dataset.editTrack) {
        this.libraryView.openEditor(target.dataset.editTrack, target);
        return;
      }
      if (target.dataset.nextRec) {
        const track = this.byRecordingId.get(target.dataset.nextRec);
        if (!track) return;
        this.queue.playNext(this.trackToQueueItem(track));
        this.toast(`"${track.title}" tocará a seguir.`);
        this.updateBadges();
        this.persistCheckpoint(true);
        this.pushConnectState(true);
        return;
      }
      if (target.dataset.addRec) {
        const track = this.byRecordingId.get(target.dataset.addRec);
        if (!track) return;
        this.queue.append(this.trackToQueueItem(track));
        this.toast(`"${track.title}" adicionada à fila (ocorrência própria).`);
        this.updateBadges();
        this.persistCheckpoint(true);
        this.pushConnectState(true);
        return;
      }
      if (target.dataset.favRec) {
        this.toggleFavorite(target.dataset.favRec);
        return;
      }
      if (target.dataset.playIdx !== undefined) {
        const idx = Number(target.dataset.playIdx);
        this.queue.setQueue(tracks.map((t) => this.trackToQueueItem(t)), idx);
        const res = await this.loadCurrentTrack({ autoplay: true });
        if (res?.status !== 'aborted') {
          this.persistCheckpoint(true);
          this.pushConnectState(true);
        }
      }
    });
  }

  renderGroupedView(kind) {
    const field = kind === 'albums' ? 'album' : kind === 'artists' ? 'artist' : 'folder';
    const titles = { albums: 'Álbuns', artists: 'Artistas', folders: 'Pastas' };
    this.el.viewTitle.textContent = this.selectedGroup ? this.selectedGroup.key : titles[kind];

    if (this.selectedGroup) {
      const subset = this.trackSearchIndex.filter(this.library, this.searchQuery, {
        displayFn: (track) => this.displayLibraryTrack(track),
      }).filter((t) => (t[field] || 'Sem categoria') === this.selectedGroup.key);
      this.el.viewMeta.textContent = `${subset.length} música(s) em ${this.selectedGroup.key}`;
      const backBar = `<div style="margin-bottom:10px"><button type="button" class="btn btn-sm" id="btn-back-groups">← Voltar para ${titles[kind]}</button></div>`;
      this.renderTrackList(subset, {
        emptyKind: 'group-tracks',
        groupLabel: this.selectedGroup.key,
        headerExtra: backBar,
      });
      document.getElementById('btn-back-groups')?.addEventListener('click', () => {
        this.selectedGroup = null;
        this.trackListPage = 0;
        this.renderView();
      });
      return;
    }

    const groups = new Map();
    const filteredCatalog = this.trackSearchIndex.filter(this.library, this.searchQuery, {
      displayFn: (track) => this.displayLibraryTrack(track),
    });
    for (const t of filteredCatalog) {
      const k = t[field] || 'Sem categoria';
      const arr = groups.get(k) || [];
      arr.push(t);
      groups.set(k, arr);
    }
    this.el.viewMeta.textContent = `${groups.size} ${titles[kind].toLowerCase()} na biblioteca atual`;

    const hybridStorageHtml = kind === 'folders'
      ? `
        <div class="connect-card" style="margin-bottom:14px">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
            <h3>Armazenamento híbrido: pastas sincronizadas e seletor do SO</h3>
            <span class="sync-tag">Leitura local · sem OAuth direto</span>
          </div>
          <p class="sync-note">
            Abra músicas de <strong>arquivos locais</strong>, <strong>Google Drive</strong>, <strong>Dropbox</strong>, <strong>OneDrive</strong> e <strong>NAS</strong> montados na rede apontando para as <strong>pastas sincronizadas</strong> no seu sistema operacional ou escolhendo faixas pelo <strong>seletor de documentos do SO</strong>.
          </p>
          <p class="sync-note">
            Este acesso pelo sistema operacional é distinto do OAuth direto: o Ouvira Web não pede tokens de nuvem, nunca exclui arquivos originais e nunca inicia upload silencioso.
          </p>
          <div class="action-row">
            <button type="button" class="btn btn-primary btn-sm" id="btn-hybrid-open-folder">Abrir pasta sincronizada / NAS</button>
            <button type="button" class="btn btn-sm" id="btn-hybrid-open-files">Selecionar arquivos pelo SO</button>
          </div>
        </div>
      `
      : '';

    const savedFolderHtml = kind === 'folders' && this.savedDirs.length
      ? `
        <div class="connect-card" style="margin-bottom:14px">
          <h3>Pastas lembradas neste navegador (IndexedDB)</h3>
          <div class="action-row">
            ${this.savedDirs.map((d) => `
              <button type="button" class="btn btn-sm" data-reopen-dir="${escapeHtml(d.id)}">Reabrir "${escapeHtml(d.name)}"</button>
              <button type="button" class="btn btn-sm btn-danger" data-del-dir="${escapeHtml(d.id)}" title="Esquecer pasta">×</button>
            `).join('')}
          </div>
        </div>
      `
      : '';

    if (!groups.size) {
      const emptySpec = describeEmptyState(kind, {
        query: this.searchQuery,
        libraryCount: this.library.length,
        sectionTitle: titles[kind],
      });
      this.el.viewContent.innerHTML = `${hybridStorageHtml}${savedFolderHtml}${this.buildEmptyStateHtml(emptySpec, {
        badge: emptySpec.kind === 'search-empty' ? 'Busca sem correspondência' : titles[kind],
      })}`;
      this.bindEmptyStateActions(this.el.viewContent);
    } else {
      const entries = [...groups.entries()];
      const win = slicePage(entries, this.groupListPage, DEFAULT_GROUP_PAGE_SIZE);
      this.groupListPage = win.page;
      const pagerTop = this.buildListPagerHtml(win, { kind: 'groups', label: `Paginação de ${titles[kind]}` });
      const pagerBottom = win.pageCount > 1
        ? this.buildListPagerHtml(win, { kind: 'groups', label: `Paginação inferior de ${titles[kind]}`, footer: true })
        : '';

      this.el.viewContent.innerHTML = `
        ${hybridStorageHtml}
        ${savedFolderHtml}
        ${pagerTop}
        <div class="card-grid" data-group-grid-delegated="true">
          ${win.items.map(([name, items]) => `
            <button type="button" class="group-card" data-open-group="${escapeHtml(name)}">
              <div class="cover-tile" style="background:${items[0].coverTint}">${escapeHtml((name[0] || 'O').toUpperCase())}</div>
              <h4>${escapeHtml(name)}</h4>
              <p>${items.length} ${items.length === 1 ? 'música' : 'músicas'}</p>
            </button>
          `).join('')}
        </div>
        ${pagerBottom}
      `;
      this.bindListPager(this.el.viewContent);
    }

    document.getElementById('btn-hybrid-open-folder')?.addEventListener('click', () => this.pickFolder());
    document.getElementById('btn-hybrid-open-files')?.addEventListener('click', () => this.el.filePicker.click());

    this.el.viewContent.querySelector('[data-group-grid-delegated]')?.addEventListener('click', (event) => {
      const card = event.target.closest('[data-open-group]');
      if (!card) return;
      this.selectedGroup = { kind, key: card.dataset.openGroup };
      this.trackListPage = 0;
      this.renderView();
    });
    this.el.viewContent.querySelectorAll('[data-reopen-dir]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const found = this.savedDirs.find((d) => d.id === btn.dataset.reopenDir);
        if (found) this.reopenSavedFolder(found);
      });
    });
    this.el.viewContent.querySelectorAll('[data-del-dir]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        await removeDirectoryHandle(btn.dataset.delDir);
        await this.loadSavedFolders();
        this.renderView();
      });
    });
  }

  renderQueueView() {
    this.el.viewTitle.textContent = 'Filas de reprodução';
    this.el.viewMeta.textContent = this.queue.temporaryPlayback
      ? `${this.queue.temporaryPlayback.label} · ${this.queue.queue.length} faixa(s) · Ouvira DJ`
      : `${this.queue.queue.length} faixa(s) na fila atual`;

    const controls = `
      ${this.namedQueueView.markup()}
      <div class="action-row" style="margin-bottom:12px">
        ${this.queue.temporaryPlayback
          ? '<button type="button" class="btn btn-sm btn-primary" id="btn-restore-dj-queue">Voltar à fila anterior</button>'
          : '<button type="button" class="btn btn-sm btn-primary" id="btn-save-session">Salvar fila como sessão</button>'}
        <button type="button" class="btn btn-sm" id="btn-open-sync-from-queue">Sincronizar fila</button>
        <button type="button" class="btn btn-sm" id="btn-open-friend-selection-from-queue">Seleção para amigos (.ouvira.json)</button>
        <button type="button" class="btn btn-sm" id="btn-open-groups-from-queue">Compartilhar em grupo</button>
        <button type="button" class="btn btn-sm" id="btn-clear-queue">Limpar fila</button>
      </div>
    `;

    if (!this.queue.queue.length) {
      const emptySpec = describeEmptyState('queue', { libraryCount: this.library.length });
      this.el.viewContent.innerHTML = `${controls}${this.buildEmptyStateHtml(emptySpec, { badge: 'Fila atual' })}`;
      this.bindEmptyStateActions(this.el.viewContent);
    } else {
      const curOcc = this.queue.current?.occurrenceId;
      const win = slicePage(this.queue.queue, this.queueListPage, DEFAULT_QUEUE_PAGE_SIZE);
      this.queueListPage = win.page;
      const currentPage = this.queue.currentIndex >= 0
        ? pageForItemIndex(this.queue.currentIndex, this.queue.queue.length, DEFAULT_QUEUE_PAGE_SIZE)
        : 0;
      const jumpBtnHtml = win.pageCount > 1 && this.queue.currentIndex >= 0 && currentPage !== win.page
        ? `<button type="button" class="btn btn-sm" id="btn-queue-jump-current">Ir para a faixa atual (#${this.queue.currentIndex + 1})</button>`
        : '';
      const pagerTop = this.buildListPagerHtml(win, {
        kind: 'queue',
        label: 'Paginação da fila de reprodução',
        extraHtml: jumpBtnHtml,
      });
      const pagerBottom = win.pageCount > 1
        ? this.buildListPagerHtml(win, { kind: 'queue', label: 'Paginação inferior da fila de reprodução', footer: true })
        : '';

      this.el.viewContent.innerHTML = `
        ${controls}
        <div class="panel">
          ${pagerTop}
          <ul class="track-list" data-queue-list-delegated="true">
            ${win.items.map((item, localIdx) => {
              const idx = win.startIndex + localIdx;
              const shown = this.displayLibraryTrack(item);
              return `
                <li class="track-row ${item.occurrenceId === curOcc ? 'current' : ''}">
                  <span style="min-width:24px;color:var(--dim);font-variant-numeric:tabular-nums;font-weight:700">${idx + 1}</span>
                  <button type="button" class="track-info queue-track-select" data-sel-occ="${escapeHtml(item.occurrenceId)}" ${item.occurrenceId === curOcc ? 'aria-current="true"' : ''}>
                    <span class="track-title">${escapeHtml(shown.title)}</span>
                    <span class="track-sub">${escapeHtml(shown.artist)}</span>
                  </button>
                  <span class="track-time">${millisText(item.durationMs)}</span>
                  <div class="track-actions">
                    <button type="button" class="btn btn-sm" data-move-up="${escapeHtml(item.occurrenceId)}" aria-label="Subir a faixa ${idx + 1}" ${idx === 0 ? 'disabled' : ''}>↑</button>
                    <button type="button" class="btn btn-sm" data-move-down="${escapeHtml(item.occurrenceId)}" aria-label="Descer a faixa ${idx + 1}" ${idx === this.queue.queue.length - 1 ? 'disabled' : ''}>↓</button>
                    <button type="button" class="btn btn-sm btn-danger" data-rem-occ="${escapeHtml(item.occurrenceId)}" aria-label="Remover a faixa ${idx + 1}">Remover</button>
                  </div>
                </li>
              `;
            }).join('')}
          </ul>
          ${pagerBottom}
        </div>
      `;
      this.bindListPager(this.el.viewContent);
      document.getElementById('btn-queue-jump-current')?.addEventListener('click', () => {
        this.queueListPage = currentPage;
        this.renderView();
      });
    }

    this.namedQueueView.bind(this.el.viewContent);
    document.getElementById('btn-restore-dj-queue')?.addEventListener('click', () => this.restoreDjQueue());
    document.getElementById('btn-save-session')?.addEventListener('click', () => {
      if (!this.queue.queue.length) return this.toast('Fila vazia.');
      const label = `Fila ${new Date().toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' })}`;
      this.queue.saveSnapshot(label);
      this.persistCheckpoint(true);
      this.updateBadges();
      this.toast(`Sessão "${label}" salva para restauração.`);
    });
    document.getElementById('btn-open-sync-from-queue')?.addEventListener('click', () => {
      this.navigateTo('sync');
    });
    document.getElementById('btn-open-friend-selection-from-queue')?.addEventListener('click', () => {
      if (this.queue.queue.length > 0) {
        this.friendSelectionView.prepareExportFromCurrentQueue();
      }
      this.navigateTo('groups');
    });
    document.getElementById('btn-open-groups-from-queue')?.addEventListener('click', () => {
      if (this.queue.queue.length > 0) {
        this._prepareShareDraftFromQueue();
      }
      this.navigateTo('groups');
    });
    document.getElementById('btn-clear-queue')?.addEventListener('click', () => {
      this.queue.setQueue([], -1);
      this.queueListPage = 0;
      this.resetQueuePlayback(this.queue);
      this.persistCheckpoint(true);
      this.renderAll();
      this.pushConnectState(true);
    });

    this.el.viewContent.querySelector('[data-queue-list-delegated]')?.addEventListener('click', async (event) => {
      const target = event.target.closest('[data-sel-occ], [data-move-up], [data-move-down], [data-rem-occ]');
      if (!target) return;
      if (target.dataset.selOcc) {
        this.queue.selectOccurrence(target.dataset.selOcc);
        const res = await this.loadCurrentTrack({ autoplay: true });
        if (res?.status !== 'aborted') {
          this.persistCheckpoint(true);
          this.pushConnectState(true);
        }
        return;
      }
      if (target.dataset.moveUp) {
        this.queue.moveOccurrence(target.dataset.moveUp, -1);
        this.persistCheckpoint(true);
        this.renderView();
        this.pushConnectState(true);
        return;
      }
      if (target.dataset.moveDown) {
        this.queue.moveOccurrence(target.dataset.moveDown, 1);
        this.persistCheckpoint(true);
        this.renderView();
        this.pushConnectState(true);
        return;
      }
      if (target.dataset.remOcc) {
        const wasCurrent = this.queue.current?.occurrenceId === target.dataset.remOcc;
        const autoplay = this.playbackStatus === 'playing';
        this.queue.removeOccurrence(target.dataset.remOcc);
        if (wasCurrent) {
          this.resetQueuePlayback(this.queue);
          if (this.queue.current) {
            const res = await this.loadCurrentTrack({ autoplay });
            if (res?.status === 'aborted') return;
          }
        }
        this.persistCheckpoint(true);
        this.renderAll();
        this.pushConnectState(true);
      }
    });
  }

  renderSessionsView() {
    this.el.viewTitle.textContent = 'Sessões e retomada';
    this.el.viewMeta.textContent = 'Filas independentes, checkpoints locais e restauração de sessões anteriores';
    const cp = this.savedCheckpoint;

    this.el.viewContent.innerHTML = `
      <div class="connect-grid">
        <div class="connect-card">
          <h3>Checkpoint de retomada atual</h3>
          <p style="margin:0;color:var(--dim);font-size:13px">
            Salvo automaticamente no navegador para retomar faixa, ocorrência e posição exata após recarregar.
          </p>
          <div class="mono-box">
            ${cp?.queue?.length
              ? `Faixa: ${escapeHtml((cp.queue[cp.currentIndex] || cp.queue[0])?.title)}<br>Posição: ${millisText(cp.positionMs)} · Fila: ${cp.queue.length} itens · Aleatório: ${cp.shuffle ? 'sim' : 'não'} · Repetição: ${cp.repeat}`
              : 'Nenhum checkpoint gravado ainda.'}
          </div>
          <div class="action-row">
            ${this.queue.temporaryPlayback ? '<span class="sync-note">O checkpoint mantém a fila anterior ao DJ.</span>' : `
              <button type="button" class="btn btn-primary btn-sm" id="btn-save-named-snap">Salvar sessão atual com nome</button>
              <button type="button" class="btn btn-sm" id="btn-force-cp">Gravar checkpoint agora</button>`}
          </div>
        </div>

        <div class="connect-card">
          <h3>Sessões anteriores salvas (${this.queue.savedSessions.length})</h3>
          ${!this.queue.savedSessions.length
            ? '<p style="margin:0;color:var(--dim);font-size:13px">Salve uma fila antes de trocar para poder restaurá-la depois.</p>'
            : `<ul class="log-list">
                ${this.queue.savedSessions.map((s) => `
                  <li class="log-item" style="align-items:center">
                    <div>
                      <strong>${escapeHtml(s.label)}</strong><br>
                      <span style="color:var(--dim)">${s.queue.length} faixas · ${millisText(s.positionMs || 0)}</span>
                    </div>
                    <button type="button" class="btn btn-sm btn-primary" data-restore-snap="${escapeHtml(s.snapshotId)}">Restaurar</button>
                  </li>
                `).join('')}
              </ul>`}
        </div>
      </div>
    `;

    document.getElementById('btn-save-named-snap')?.addEventListener('click', () => {
      if (!this.queue.queue.length) return this.toast('Carregue faixas na fila primeiro.');
      const name = window.prompt('Nome para esta sessão:', `Sessão ${new Date().toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' })}`);
      if (!name) return;
      this.queue.saveSnapshot(name);
      this.persistCheckpoint(true);
      this.updateBadges();
      this.renderView();
      this.toast(`Sessão "${name}" salva.`);
    });
    document.getElementById('btn-force-cp')?.addEventListener('click', () => {
      this.persistCheckpoint(true);
      this.renderView();
      this.toast('Checkpoint atualizado.');
    });
    this.el.viewContent.querySelectorAll('[data-restore-snap]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const snap = this.queue.restoreSnapshot(btn.dataset.restoreSnap);
        if (!snap) return;
        await this.loadCurrentTrack({ autoplay: false, startPositionMs: snap.positionMs || 0 });
        this.persistCheckpoint(true);
        this.renderAll();
        this.pushConnectState(true);
        this.toast(`Sessão "${snap.label}" restaurada.`);
      });
    });
  }

  renderConnectView() {
    this.el.viewTitle.textContent = 'Ouvira Connect';
    this.el.viewMeta.textContent = 'Controle local (LAN/pareamento) e controle remoto opcional pela Conta Ouvira';

    const hostOnline = Boolean(this.hostClient?.connected);
    const cloudCardHtml = this._buildCloudConnectCardHtml();
    const pairHtml = this.currentPairCode
      ? `
        <div class="pair-box">
          <div class="qr-frame">${renderQrSvg(this.currentPairCode.remoteUrl, { size: 152 })}</div>
          <div style="flex:1;min-width:210px;display:flex;flex-direction:column;gap:8px">
            <div style="font-size:12px;color:var(--dim);font-weight:700">CÓDIGO TEMPORÁRIO (USO ÚNICO)</div>
            <div class="pair-code">${escapeHtml(this.currentPairCode.code)}</div>
            <div style="font-size:12px;color:var(--dim)">Expira às ${new Date(this.currentPairCode.expiresAt).toLocaleTimeString('pt-BR')}</div>
            <div class="mono-box">${escapeHtml(this.currentPairCode.remoteUrl)}</div>
            <div class="action-row">
              <button type="button" class="btn btn-sm btn-primary" id="btn-copy-remote-url">Copiar URL segura</button>
              <a href="${escapeHtml(this.currentPairCode.remoteUrl)}" target="_blank" rel="noopener" class="btn btn-sm" style="text-decoration:none">Testar em nova aba</a>
            </div>
          </div>
        </div>
      `
      : '';

    const activePairings = this.pairings.filter((p) => p.active);

    this.el.viewContent.innerHTML = `
      <div class="sync-stack">
        ${cloudCardHtml}
        <div class="connect-grid">
        <!-- Cartão 1: Receber controle remoto local (LAN) -->
        <div class="connect-card">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:8px">
            <h3>1. Receber controle neste player</h3>
            <span class="status-pill ${hostOnline ? 'ok' : 'warn'}"><span class="dot"></span><span>${hostOnline ? 'Conectado ao Connect local' : 'Desconectado'}</span></span>
          </div>

          <div class="field-row">
            <input id="connect-url-input" class="text-input" type="url" value="${escapeHtml(this.prefs.connectBaseUrl)}" placeholder="http://127.0.0.1:47821">
            <input id="device-name-input" class="text-input" type="text" value="${escapeHtml(this.prefs.deviceName)}" placeholder="Nome deste player">
            <button type="button" class="btn btn-sm" id="btn-reconnect-host">Reconectar</button>
          </div>

          <div class="action-row">
            <button type="button" class="btn btn-primary" id="btn-gen-pair" ${hostOnline ? '' : 'disabled'}>Gerar código e URL segura</button>
            <button type="button" class="btn btn-danger btn-sm" id="btn-revoke-all" ${hostOnline ? '' : 'disabled'}>Revogar todos</button>
          </div>

          ${pairHtml}

          <div style="font-size:12.5px;color:var(--dim)">
            <strong>Sessão atual:</strong> ${escapeHtml(this.hostClient?.sessionId || 'não registrada')} ·
            <strong>Controladores ativos:</strong> ${activePairings.length}
          </div>

          <ul class="log-list">
            ${this.pairings.length === 0
              ? '<li class="log-item"><span style="color:var(--dim)">Nenhum controlador pareado ainda.</span></li>'
              : this.pairings.map((p) => `
                  <li class="log-item" style="align-items:center">
                    <div>
                      <strong>${escapeHtml(p.controllerName)}</strong> (${escapeHtml(p.controllerPlatform)})<br>
                      <span style="color:var(--dim)">${p.active ? `Ativo até ${new Date(p.expiresAt).toLocaleTimeString('pt-BR')}` : (p.revokedAt ? 'Revogado' : 'Expirado')}</span>
                    </div>
                    ${p.active
                      ? `<button type="button" class="btn btn-sm btn-danger" data-revoke-pair="${escapeHtml(p.pairingId)}">Revogar</button>`
                      : '<span style="color:var(--dim)">Inativo</span>'}
                  </li>
                `).join('')}
          </ul>
        </div>

        <!-- Cartão 2: Controlar outro cliente (ex.: Windows ou outra aba) -->
        <div class="connect-card">
          <h3>2. Controlar outro cliente Ouvira</h3>
          <p style="margin:0;color:var(--dim);font-size:13px">
            Pareie com o cliente <strong>Ouvira Windows</strong> ou outra aba do navegador usando o endereço local e o código temporário.
          </p>
          <div class="field-row">
            <input id="other-base-url" class="text-input" type="url" value="${escapeHtml(this.remoteClient?.baseUrl || this.prefs.connectBaseUrl)}" placeholder="http://127.0.0.1:47821">
            <input id="other-code" class="text-input" type="text" maxlength="9" placeholder="Código (ABC-234)" style="text-transform:uppercase;font-weight:750">
            <button type="button" class="btn btn-primary btn-sm" id="btn-pair-other">Parear</button>
          </div>

          ${this.remoteSession ? `
            <div class="pair-box" style="flex-direction:column;align-items:stretch;gap:10px">
              <div style="display:flex;justify-content:space-between;align-items:center">
                <div>
                  <strong style="color:var(--primary)">${escapeHtml(this.remoteSession.deviceName)}</strong>
                  <div style="font-size:12px;color:var(--dim)">${escapeHtml(this.remoteSession.state.queue[this.remoteSession.state.currentIndex]?.title || 'Sem faixa selecionada')}</div>
                </div>
                <button type="button" class="btn btn-sm btn-danger" id="btn-unpair-other">Desconectar</button>
              </div>
              <div class="action-row">
                <button type="button" class="btn btn-sm" data-remote-cmd="previous">⏮ Anterior</button>
                <button type="button" class="btn btn-sm btn-primary" data-remote-cmd="toggle">${this.remoteSession.state.playing ? '⏸ Pausar' : '▶ Tocar'}</button>
                <button type="button" class="btn btn-sm" data-remote-cmd="next">⏭ Próxima</button>
                ${this.hostClient?.connected && this.remoteClient?.baseUrl === this.hostClient.baseUrl
                  ? '<button type="button" class="btn btn-sm" id="btn-transfer-to-other">Transferir minha fila →</button>'
                  : ''}
              </div>
            </div>
          ` : '<div class="mono-box">Nenhum cliente remoto conectado neste painel. Para controle em tela cheia ou Android, use /remote.</div>'}

          <h3 style="margin-top:6px">Comandos recebidos neste player</h3>
          <ul class="log-list">
            ${this.commandLog.length === 0
              ? '<li class="log-item"><span style="color:var(--dim)">Nenhum comando remoto recebido ainda.</span></li>'
              : this.commandLog.slice(0, 8).map((c) => `
                  <li class="log-item">
                    <span><strong>${escapeHtml(c.type)}</strong> · ${escapeHtml(c.controllerName)}<br><small style="color:var(--dim)">${escapeHtml(c.commandId)} · ${escapeHtml(c.message)}</small></span>
                    <span style="color:var(--primary);font-weight:750">${escapeHtml(c.status)}</span>
                  </li>
                `).join('')}
          </ul>
        </div>
      </div>
      </div>
    `;

    this._bindCloudConnectEvents();

    document.getElementById('btn-reconnect-host')?.addEventListener('click', () => {
      const nextUrl = document.getElementById('connect-url-input').value.trim();
      const nextName = document.getElementById('device-name-input').value.trim();
      if (nextName) this.prefs.deviceName = nextName;
      savePrefs(this.prefs);
      this.initConnectHost(nextUrl);
    });

    document.getElementById('btn-gen-pair')?.addEventListener('click', async () => {
      try {
        this.currentPairCode = await this.hostClient.createPairCode();
        this.renderView();
        this.toast(`Código ${this.currentPairCode.code} gerado (válido por 5 minutos).`);
      } catch (err) {
        this.toast(err.message);
      }
    });

    document.getElementById('btn-copy-remote-url')?.addEventListener('click', async () => {
      try {
        await navigator.clipboard.writeText(this.currentPairCode.remoteUrl);
        this.toast('URL segura copiada!');
      } catch {
        this.toast('Copie manualmente a URL exibida no quadro.');
      }
    });

    document.getElementById('btn-revoke-all')?.addEventListener('click', async () => {
      await this.hostClient?.revokeAllPairings();
      this.currentPairCode = null;
      const data = await this.hostClient.listPairings();
      this.pairings = data.pairings || [];
      this.renderView();
      this.toast('Todos os pareamentos e códigos foram revogados.');
    });

    this.el.viewContent.querySelectorAll('[data-revoke-pair]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        await this.hostClient?.revokePairing(btn.dataset.revokePair);
        const data = await this.hostClient.listPairings();
        this.pairings = data.pairings || [];
        this.renderView();
      });
    });

    document.getElementById('btn-pair-other')?.addEventListener('click', async () => {
      const url = document.getElementById('other-base-url').value.trim();
      const code = document.getElementById('other-code').value.trim();
      if (!url || !code) return this.toast('Informe o endereço local e o código de pareamento.');
      try {
        this.remoteClient?.disconnect();
        const rc = new ConnectRemoteClient(url);
        const res = await rc.claimPairCode({
          code,
          controllerName: this.prefs.deviceName || 'Ouvira Web',
          controllerPlatform: 'web',
        });
        this.remoteClient = rc;
        this.remoteSession = res.targetSession;
        rc.startListening({
          onSessionUpdate: (sess) => {
            this.remoteSession = sess;
            if (this.activeView === 'connect') this.renderView();
          },
          onRevoked: (msg) => {
            this.remoteSession = null;
            this.toast(msg);
            if (this.activeView === 'connect') this.renderView();
          },
        });
        this.toast(`Pareado com "${res.targetSession.deviceName}".`);
        this.renderView();
      } catch (err) {
        this.toast(err.message);
      }
    });

    document.getElementById('btn-unpair-other')?.addEventListener('click', async () => {
      await this.remoteClient?.revokeSelf();
      this.remoteClient = null;
      this.remoteSession = null;
      this.renderView();
    });

    this.el.viewContent.querySelectorAll('[data-remote-cmd]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        try {
          await this.remoteClient.sendCommand(btn.dataset.remoteCmd, {}, { commandId: makeCommandId('web') });
        } catch (err) {
          this.toast(err.message);
        }
      });
    });

    document.getElementById('btn-transfer-to-other')?.addEventListener('click', async () => {
      if (!this.hostClient || !this.remoteClient?.controlToken || !this.remoteSession) return;
      const res = await this.hostClient.transferTo({
        targetSessionId: this.remoteSession.sessionId,
        targetControlToken: this.remoteClient.controlToken,
        mode: 'replace_save_previous',
      });
      if (!res.ok) {
        this.toast(res.message || 'Transferência recusada.');
      } else {
        if (res.transfer?.sourcePaused) this.pauseCurrent();
        this.toast('Transferência enviada ao destino (sessão anterior do destino foi preservada).');
      }
    });
  }

  _buildCloudConnectCardHtml() {
    const syncSnap = this.syncClient.getPublicSnapshot();
    const snap = this.cloudRemote.getPublicSnapshot();

    if (!syncSnap.configured || !syncSnap.authenticated || !syncSnap.linked) {
      return `
        <div class="connect-card">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
            <h3>Ouvira Connect remoto pela conta (Opcional)</h3>
            <span class="status-pill"><span class="dot"></span><span>Conta não vinculada</span></span>
          </div>
          <p class="sync-note">
            Vincule este navegador a uma Conta Ouvira para controlar ou receber comandos de seus outros aparelhos (Android, Web, Windows) pela conta, com ativação voluntária, expiração curta e revogação instantânea.
          </p>
          <p class="sync-note">
            Sem conta, o player e o Ouvira Connect local (LAN) abaixo continuam funcionando normalmente.
          </p>
          <div class="action-row">
            <button type="button" class="btn btn-primary btn-sm" id="btn-cloud-open-sync">Abrir Conta e sincronização</button>
          </div>
        </div>
      `;
    }

    const target = snap.selectedTarget;
    const targetState = target?.state || null;
    const statusLabel = (s) => ({
      pending: 'Aguardando',
      sending: 'Enviando',
      executed: 'Executado',
      awaiting_interaction: 'Aguardando áudio',
      rejected: 'Recusado',
      expired: 'Expirado',
      failed: 'Falhou',
    }[s] || s);

    return `
      <div class="connect-card" style="border-color:var(--line-strong)">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
          <div>
            <h3>Ouvira Connect remoto pela conta · ${escapeHtml(syncSnap.activeProfile.name)}</h3>
            <p class="sync-note">
              Ativação voluntária em 1º plano (pausa automaticamente ao ocultar a aba). Presença expira em 45 s; comandos são idempotentes e expiram em 30 s.
            </p>
          </div>
          <span class="status-pill ${snap.hostEnabled ? 'ok' : ''}">
            <span class="dot"></span>
            <span>${snap.hostEnabled ? 'Aceitando comandos (1º plano)' : 'Recebimento desligado'}</span>
          </span>
        </div>

        <div class="action-row">
          <button type="button" class="btn ${snap.hostEnabled ? 'btn-danger' : 'btn-primary'} btn-sm" id="btn-cloud-toggle-host" ${this.cloudRemoteBusy ? 'disabled' : ''}>
            ${snap.hostEnabled ? 'Desativar controle neste navegador' : 'Aceitar controle neste navegador'}
          </button>
          <button type="button" class="btn btn-sm" id="btn-cloud-refresh-devices" ${this.cloudRemoteBusy ? 'disabled' : ''}>
            Atualizar aparelhos
          </button>
          ${snap.hostEnabled && snap.hostExpiresAt
            ? `<span class="sync-note">Presença renovada até ${new Date(snap.hostExpiresAt).toLocaleTimeString('pt-BR')}</span>`
            : ''}
        </div>

        ${snap.lastError ? `<div class="mono-box" style="color:var(--danger)">${escapeHtml(snap.lastError)}</div>` : ''}

        <ul class="log-list">
          ${snap.devices.length === 0
            ? '<li class="log-item"><span style="color:var(--dim)">Clique em "Atualizar aparelhos" para ver os dispositivos do perfil.</span></li>'
            : snap.devices.map((d) => {
                const isSelected = d.id === snap.selectedTargetId;
                const stateLine = d.online && d.state
                  ? `${d.state.title || 'Sem faixa ativa'}${d.state.artist ? ` · ${d.state.artist}` : ''} (${d.state.playing ? 'Tocando' : 'Pausado'} · Vol ${d.state.volumePct}%)`
                  : (d.revoked ? 'Vínculo revogado' : 'Offline ou recebimento desativado');
                return `
                  <li class="log-item" style="align-items:center">
                    <div style="min-width:0;flex:1">
                      <strong>${escapeHtml(d.label)}</strong>
                      ${d.platform ? ` <span class="sync-tag">${escapeHtml(d.platform)}</span>` : ''}
                      ${d.self ? ' <span class="sync-tag ok">Este navegador</span>' : ''}
                      ${d.online ? ' <span class="sync-tag ok">Online</span>' : (d.revoked ? ' <span class="sync-tag danger">Revogado</span>' : ' <span class="sync-tag">Offline</span>')}
                      <br><span style="color:var(--dim)">${escapeHtml(stateLine)}</span>
                    </div>
                    <div class="action-row">
                      ${!d.self && d.online && d.acceptCommands
                        ? `<button type="button" class="btn btn-sm ${isSelected ? 'btn-primary' : ''}" data-cloud-select="${escapeHtml(d.id)}">${isSelected ? 'Controlando' : 'Controlar'}</button>`
                        : ''}
                      ${!d.revoked
                        ? `<button type="button" class="btn btn-sm btn-danger" data-cloud-revoke="${escapeHtml(d.id)}" ${this.cloudRemoteBusy ? 'disabled' : ''}>Revogar</button>`
                        : ''}
                    </div>
                  </li>
                `;
              }).join('')}
        </ul>

        ${target ? `
          <div class="pair-box" style="flex-direction:column;align-items:stretch;gap:10px">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
              <div>
                <strong style="color:var(--primary)">Controlando: ${escapeHtml(target.label)} (${escapeHtml(target.platform || 'remoto')})</strong>
                <div style="font-size:12.5px;color:var(--dim)">
                  ${target.online && targetState
                    ? `${escapeHtml(targetState.title || 'Fila vazia')}${targetState.artist ? ` · ${escapeHtml(targetState.artist)}` : ''} · ${millisText(targetState.positionMs)} / ${millisText(targetState.durationMs)}`
                    : 'Aparelho ficou offline ou desativou o controle remoto.'}
                </div>
              </div>
              <button type="button" class="btn btn-sm" id="btn-cloud-close-target">Fechar controle</button>
            </div>

            ${targetState?.playbackStatus === 'awaiting_interaction'
              ? '<div class="mono-box" style="color:var(--warn)">O aparelho de destino aguarda interação para liberar o áudio.</div>'
              : ''}

            <div class="action-row">
              <button type="button" class="btn btn-sm" data-cloud-cmd="previous" ${target.online ? '' : 'disabled'}>⏮ Anterior</button>
              <button type="button" class="btn btn-sm btn-primary" data-cloud-cmd="toggle" ${target.online ? '' : 'disabled'}>
                ${targetState?.playing ? '⏸ Pausar' : '▶ Tocar'}
              </button>
              <button type="button" class="btn btn-sm" data-cloud-cmd="next" ${target.online ? '' : 'disabled'}>⏭ Próxima</button>
              <button type="button" class="btn btn-sm" id="btn-cloud-shuffle" ${target.online ? '' : 'disabled'}>
                Aleatório: ${targetState?.shuffle ? 'Ligado' : 'Desligado'}
              </button>
              <button type="button" class="btn btn-sm" id="btn-cloud-repeat" ${target.online ? '' : 'disabled'}>
                ${escapeHtml(this._repeatLabel(targetState?.repeat ?? 0))}
              </button>
            </div>

            ${target.online && targetState ? `
              <div class="field-row" style="align-items:center">
                <label style="font-size:12px;color:var(--dim);display:flex;align-items:center;gap:8px;flex:1">
                  <span>Volume</span>
                  <input id="cloud-vol-slider" class="range-slider" type="range" min="0" max="100" value="${targetState.volumePct ?? 85}">
                  <span style="min-width:34px;text-align:right">${targetState.volumePct ?? 85}%</span>
                </label>
                ${targetState.durationMs > 0 ? `
                  <label style="font-size:12px;color:var(--dim);display:flex;align-items:center;gap:8px;flex:1">
                    <span>Posição</span>
                    <input id="cloud-seek-slider" class="range-slider" type="range" min="0" max="1000" value="${Math.min(1000, Math.round((targetState.positionMs / targetState.durationMs) * 1000))}">
                    <span>${millisText(targetState.positionMs)}</span>
                  </label>
                ` : ''}
              </div>
            ` : ''}

            ${snap.sentCommands.length > 0 ? `
              <ul class="log-list" style="max-height:140px">
                ${snap.sentCommands.slice(0, 6).map((c) => `
                  <li class="log-item" style="align-items:center">
                    <span>
                      <strong>${escapeHtml(c.type)}</strong>${c.deduplicated ? ' <span class="sync-tag">idempotente</span>' : ''}<br>
                      <small style="color:var(--dim)">${escapeHtml(c.id.slice(0, 8))}… · ${escapeHtml(c.message)}</small>
                    </span>
                    <div class="action-row">
                      ${c.retryable ? `<button type="button" class="btn btn-sm" data-cloud-retry="${escapeHtml(c.id)}">Reenviar</button>` : ''}
                      <span style="color:var(--primary);font-weight:750">${escapeHtml(statusLabel(c.status))}</span>
                    </div>
                  </li>
                `).join('')}
              </ul>
            ` : ''}
          </div>
        ` : ''}
      </div>
    `;
  }

  _bindCloudConnectEvents() {
    document.getElementById('btn-cloud-open-sync')?.addEventListener('click', () => {
      this.navigateTo('sync');
    });

    document.getElementById('btn-cloud-toggle-host')?.addEventListener('click', async () => {
      if (this.cloudRemoteBusy) return;
      this.cloudRemoteBusy = true;
      this.renderView();
      try {
        const next = !this.cloudRemote.hostEnabled;
        await this.cloudRemote.setHostEnabled(next);
        await this.cloudRemote.refreshDevices().catch(() => {});
        this.toast(next
          ? 'Controle remoto pela conta ativado neste navegador (somente em 1º plano).'
          : 'Controle remoto pela conta desativado.');
      } catch (err) {
        this.toast(redactSecrets(err?.message || 'Não foi possível alterar o controle remoto.'));
      } finally {
        this.cloudRemoteBusy = false;
        if (this.activeView === 'connect') this.renderView();
      }
    });

    document.getElementById('btn-cloud-refresh-devices')?.addEventListener('click', async () => {
      if (this.cloudRemoteBusy) return;
      this.cloudRemoteBusy = true;
      this.renderView();
      try {
        const res = await this.cloudRemote.refreshDevices();
        this.toast(`${res.devices.length} aparelho(s) verificado(s).`);
      } catch (err) {
        this.toast(redactSecrets(err?.message || 'Erro ao atualizar aparelhos.'));
      } finally {
        this.cloudRemoteBusy = false;
        if (this.activeView === 'connect') this.renderView();
      }
    });

    this.el.viewContent.querySelectorAll('[data-cloud-select]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.cloudRemote.selectTarget(btn.dataset.cloudSelect);
        this.cloudRemote.startControllerPolling();
      });
    });

    document.getElementById('btn-cloud-close-target')?.addEventListener('click', () => {
      this.cloudRemote.selectTarget(null);
      this.cloudRemote.stopControllerPolling();
    });

    this.el.viewContent.querySelectorAll('[data-cloud-revoke]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const id = btn.dataset.cloudRevoke;
        const dev = this.cloudRemote.devices.find((d) => d.id === id);
        const ok = window.confirm(`Revogar "${dev?.label || 'este aparelho'}"? A presença e os comandos pendentes serão encerrados imediatamente.`);
        if (!ok) return;
        this.cloudRemoteBusy = true;
        this.renderView();
        try {
          const res = await this.cloudRemote.revokeDevice(id);
          this.toast(res.selfRevoked
            ? 'Este navegador foi revogado.'
            : 'Aparelho revogado com sucesso.');
        } catch (err) {
          this.toast(redactSecrets(err?.message || 'Erro ao revogar aparelho.'));
        } finally {
          this.cloudRemoteBusy = false;
          if (this.activeView === 'connect') this.renderView();
        }
      });
    });

    const dispatchCloud = async (type, payload = {}) => {
      const target = this.cloudRemote.selectedTarget;
      if (!target) return;
      try {
        const res = await this.cloudRemote.sendCommand(target.id, type, payload);
        if (res.command?.id) {
          setTimeout(() => {
            if (this.activeView === 'connect' && this.cloudRemote.isLinked) {
              this.cloudRemote.checkCommandStatus(res.command.id).catch(() => {});
              this.cloudRemote.refreshDevices().catch(() => {});
            }
          }, 900);
        }
      } catch (err) {
        this.toast(redactSecrets(err?.message || 'Comando remoto recusado.'));
      }
    };

    this.el.viewContent.querySelectorAll('[data-cloud-cmd]').forEach((btn) => {
      btn.addEventListener('click', () => dispatchCloud(btn.dataset.cloudCmd));
    });

    document.getElementById('btn-cloud-shuffle')?.addEventListener('click', () => {
      const cur = Boolean(this.cloudRemote.selectedTarget?.state?.shuffle);
      dispatchCloud('set_shuffle', { enabled: !cur });
    });

    document.getElementById('btn-cloud-repeat')?.addEventListener('click', () => {
      const cur = this.cloudRemote.selectedTarget?.state?.repeat ?? 0;
      const next = cur === 0 ? 2 : cur === 2 ? 1 : 0;
      dispatchCloud('set_repeat', { mode: next });
    });

    document.getElementById('cloud-vol-slider')?.addEventListener('change', (e) => {
      dispatchCloud('set_volume', { volumePct: Number(e.target.value) });
    });

    document.getElementById('cloud-seek-slider')?.addEventListener('change', (e) => {
      const dur = this.cloudRemote.selectedTarget?.state?.durationMs || 0;
      const pos = Math.round((Number(e.target.value) / 1000) * dur);
      dispatchCloud('seek', { positionMs: pos });
    });

    this.el.viewContent.querySelectorAll('[data-cloud-retry]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        try {
          await this.cloudRemote.retrySentCommand(btn.dataset.cloudRetry);
          this.toast('Comando reenviado com o mesmo identificador idempotente.');
        } catch (err) {
          this.toast(redactSecrets(err?.message || 'Falha ao reenviar comando.'));
        }
      });
    });
  }

  setMobileNavOpen(open) {
    this.mobileNavOpen = Boolean(open);
    if (this.el?.navPanel) {
      this.el.navPanel.dataset.mobileOpen = this.mobileNavOpen ? 'true' : 'false';
    }
    this.el?.btnNavToggle?.setAttribute('aria-expanded', String(this.mobileNavOpen));
  }

  setNavGroupExpanded(groupId, expanded) {
    const isExpanded = Boolean(expanded);
    if (isExpanded) this.collapsedNavGroups.delete(groupId);
    else this.collapsedNavGroups.add(groupId);
    const toggle = document.querySelector(`[data-nav-group-toggle="${groupId}"]`);
    const container = document.getElementById(`nav-group-${groupId}`);
    toggle?.setAttribute('aria-expanded', String(isExpanded));
    if (container) container.hidden = !isExpanded;
  }

  getVisibleNavButtons() {
    if (!this.el?.navList) return [];
    return [...this.el.navList.querySelectorAll('.nav-btn')].filter((btn) => {
      if (btn.hidden) return false;
      const itemsWrap = btn.closest('.nav-group-items');
      const groupEl = btn.closest('.nav-group');
      return (!itemsWrap || !itemsWrap.hidden) && (!groupEl || !groupEl.hidden);
    });
  }

  applyNavFilter(query) {
    this.navFilterQuery = String(query ?? '');
    if (this.el?.navFilter && this.el.navFilter.value !== this.navFilterQuery) {
      this.el.navFilter.value = this.navFilterQuery;
    }
    const result = filterNavGroups(this.navFilterQuery);
    const matchedByGroup = new Map(result.groups.map(({ group, items }) => [
      group.id,
      new Set(items.map((item) => item.id)),
    ]));
    const filtering = result.normalized.length > 0;

    document.querySelectorAll('[data-nav-group]').forEach((groupEl) => {
      const groupId = groupEl.dataset.navGroup;
      const matchedIds = matchedByGroup.get(groupId);
      const countEl = groupEl.querySelector(`[data-nav-group-count="${groupId}"]`);
      const itemsWrap = groupEl.querySelector('.nav-group-items');
      const toggle = groupEl.querySelector(`[data-nav-group-toggle="${groupId}"]`);

      if (!matchedIds || matchedIds.size === 0) {
        groupEl.hidden = true;
        return;
      }
      groupEl.hidden = false;
      if (countEl) countEl.textContent = String(matchedIds.size);
      groupEl.querySelectorAll('[data-nav-group-item]').forEach((btn) => {
        btn.hidden = !matchedIds.has(btn.dataset.nav);
      });
      const expanded = filtering ? true : !this.collapsedNavGroups.has(groupId);
      toggle?.setAttribute('aria-expanded', String(expanded));
      if (itemsWrap) itemsWrap.hidden = !expanded;
    });

    if (this.el?.navFilterEmpty) {
      const empty = filtering && result.totalMatches === 0;
      this.el.navFilterEmpty.hidden = !empty;
      if (empty && this.el.navFilterEmptyText) {
        this.el.navFilterEmptyText.textContent = describeEmptyState('nav-filter', { query: this.navFilterQuery }).body;
      }
    }
  }

  updateNavContext(view) {
    const found = findNavItem(view);
    if (this.el?.viewGroupLabel && found) {
      this.el.viewGroupLabel.textContent = found.group.label;
    }
    if (this.el?.mobileNavCurrent && found) {
      this.el.mobileNavCurrent.textContent = found.item.label;
    }
    document.querySelectorAll('[data-quick-nav]').forEach((btn) => {
      btn.setAttribute('aria-current', btn.dataset.quickNav === view ? 'page' : 'false');
    });
  }

  clearLibrarySearch({ focusInput = false } = {}) {
    this.searchQuery = '';
    this.trackListPage = 0;
    this.groupListPage = 0;
    if (this.activeView === 'library') this.libraryView.page = 0;
    if (this.el?.searchInput) this.el.searchInput.value = '';
    if (this.el?.btnClearSearch) this.el.btnClearSearch.hidden = true;
    this.renderView();
    if (focusInput) this.el?.searchInput?.focus();
  }

  navigateTo(view) {
    const prev = this.activeView;
    this.activeView = view;
    this.selectedGroup = null;
    this.trackListPage = 0;
    this.groupListPage = 0;
    if (view === 'queue' && this.queue.currentIndex >= 0) {
      this.queueListPage = pageForItemIndex(this.queue.currentIndex, this.queue.queue.length, DEFAULT_QUEUE_PAGE_SIZE);
    }
    const found = findNavItem(view);
    if (found) {
      this.setNavGroupExpanded(found.group.id, true);
    }
    this.setMobileNavOpen(false);
    if (prev === 'connect' && view !== 'connect') {
      this.cloudRemote.stopControllerPolling();
    }
    if (prev === 'recognition' && view !== 'recognition') {
      this.recognitionView?.stopCapture('Microfone liberado ao sair da seção de reconhecimento.');
    }
    document.querySelectorAll('[data-nav]').forEach((b) => {
      b.setAttribute('aria-current', b.dataset.nav === view ? 'page' : 'false');
    });
    this.updateNavContext(view);
    this.renderView();
    if (['library', 'queue', 'audio', 'recognition'].includes(view)) this.el.viewTitle.focus();
    if (view === 'connect' && this.syncClient.isLinked) {
      this.cloudRemote.refreshDevices().catch(() => {});
      if (this.cloudRemote.selectedTargetId) {
        this.cloudRemote.startControllerPolling();
      }
    }
  }

  // ===== Conta Supabase e Sincronização de Filas (Ouvira 0.2.5 · docs/sync-v1.md) =====

  async initSync() {
    const config = await loadTrustedSyncConfig({ url: '/sync-config.json' });
    this.syncClient.setConfig(config);

    // Conclui callback PKCE se a URL atual trouxe ?code=... ou erro/token
    const callbackResult = await this.syncClient.completeOAuthPkceCallback(window.location.href);
    if (callbackResult.handled) {
      if (callbackResult.ok) {
        this.toast('Sessão Ouvira conectada com PKCE.');
        this.navigateTo('sync');
      } else {
        this.toast(callbackResult.error || 'Não foi possível concluir o login PKCE.');
      }
    }

    if (this.syncClient.isAuthenticated) {
      try {
        await this.syncClient.listProfiles();
        if (this.syncClient.getPublicSnapshot().activeProfile?.id) {
          await this.syncClient.listDevices();
        }
      } catch {
        // Permanece funcional mesmo offline
      }
    }
    this.syncListeningScope();
    this.updateBadges();
    if (['sync', 'listening', 'integrations', 'recognition', 'downloads', 'dj'].includes(this.activeView)) {
      this.renderView();
    }
  }

  handleSyncStateChange() {
    if (!this.syncClient.isLinked) {
      this.cloudRemote.stopAll();
      this.shareDraft = null;
      this.sharePreviewResolutions = {};
    }
    this.groupShare.syncWithAccountState();
    this.syncListeningScope();
    this.updateBadges();
    if (
      this.activeView === 'sync'
      || this.activeView === 'connect'
      || this.activeView === 'groups'
      || this.activeView === 'listening'
      || this.activeView === 'integrations'
      || this.activeView === 'recognition'
      || this.activeView === 'downloads'
      || this.activeView === 'dj'
    ) {
      this.renderView();
    }
  }

  handleGroupShareChange() {
    this.updateBadges();
    if (this.activeView === 'groups') {
      this.renderView();
    }
  }

  _repeatLabel(code) {
    const mode = repeatFromMedia3(code);
    if (mode === 'one') return 'Repetir 1 faixa';
    if (mode === 'all') return 'Repetir fila';
    return 'Repetição desligada';
  }

  _keyKindLabel(kind) {
    if (kind === 'anon_jwt') return 'JWT público (anon)';
    if (kind === 'publishable') return 'Chave publishable';
    if (kind === 'jwt') return 'JWT público';
    return 'Chave pública';
  }

  _buildSyncDiagnosticCardHtml(snap) {
    const diag = snap.diagnostic;
    const pillClass = !diag ? '' : (diag.ok ? 'ok' : 'danger');
    const pillText = !diag
      ? 'Não verificado'
      : (diag.ok ? `Servidor acessível (${diag.latencyMs} ms)` : 'Falha no diagnóstico');

    let detailHtml = '';
    if (diag && diag.ok && diag.settings) {
      const checkedTime = new Date(diag.checkedAt).toLocaleTimeString('pt-BR');
      const googleState = diag.settings.external.google
        ? (snap.providers.google ? 'Habilitado' : 'Bloqueado na config local')
        : 'Desativado no servidor';
      const azureState = diag.settings.external.azure
        ? (snap.providers.azure ? 'Habilitado' : 'Bloqueado na config local')
        : 'Desativado no servidor';

      detailHtml = `
        <div class="sync-stack" style="gap:8px">
          <div class="action-row">
            <span class="sync-tag ok">HTTP ${diag.httpStatus} · ${checkedTime}</span>
            <span class="sync-tag">${escapeHtml(this._keyKindLabel(diag.keyKind))}</span>
            ${diag.keyExpired ? '<span class="sync-tag danger">Chave anon JWT expirada</span>' : ''}
            <span class="sync-tag ${diag.settings.signupAllowed ? 'ok' : ''}">
              ${diag.settings.signupAllowed ? 'Cadastro liberado' : 'Cadastro desativado (somente convidados)'}
            </span>
          </div>
          <p class="sync-note">
            Provedores: E-mail (${diag.settings.external.email ? 'ativo' : 'desativado'}) · Google (${escapeHtml(googleState)}) · Microsoft (${escapeHtml(azureState)}).
          </p>
        </div>
      `;
    } else if (diag && !diag.ok) {
      const checkedTime = new Date(diag.checkedAt).toLocaleTimeString('pt-BR');
      const statusSuffix = diag.httpStatus ? `HTTP ${diag.httpStatus} · ` : '';
      detailHtml = `
        <div class="mono-box" style="color:var(--danger)">
          ${escapeHtml(statusSuffix)}${escapeHtml(diag.error || 'Falha ao consultar /auth/v1/settings.')} (${diag.latencyMs} ms · ${checkedTime})
        </div>
      `;
    }

    return `
      <div class="connect-card">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
          <h3>Diagnóstico do servidor</h3>
          <span class="status-pill ${pillClass}"><span class="dot"></span><span>${escapeHtml(pillText)}</span></span>
        </div>
        <p class="sync-note">
          Consulta manual via <code>GET /auth/v1/settings</code> com chave pública (<code>apikey</code>), sem redirecionamentos e com limite de tempo. Nenhuma chamada é feita automaticamente.
        </p>
        <div class="action-row">
          <button type="button" class="btn btn-sm" id="btn-sync-diagnose" ${this.syncBusy ? 'disabled' : ''}>
            Verificar servidor
          </button>
        </div>
        ${detailHtml}
      </div>
    `;
  }

  async _runManualDiagnostic() {
    await this._runSyncAction(async () => {
      const res = await this.syncClient.diagnoseServer();
      if (res.ok) {
        const signupText = res.settings?.signupAllowed ? 'cadastro liberado' : 'somente convidados';
        this.toast(`Servidor verificado (HTTP ${res.httpStatus}, ${res.latencyMs} ms · ${signupText}).`);
      } else {
        this.toast(res.error || 'Falha no diagnóstico do servidor.');
      }
    });
  }

  renderSyncView() {
    const snap = this.syncClient.getPublicSnapshot();
    this.el.viewTitle.textContent = 'Conta e sincronização';
    this.el.viewMeta.textContent = snap.linked
      ? `Perfil "${snap.activeProfile.name}" · Cursor ${snap.cursor} · Filas pessoais (piloto ${WEB_VERSION})`
      : 'Modo visitante 100% offline ou conta Supabase privada opcional (independente do Google Drive)';

    if (!snap.configured) {
      this.el.viewContent.innerHTML = `
        <div class="sync-stack">
          <div class="connect-card">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
              <h3>Modo visitante</h3>
              <span class="status-pill"><span class="dot"></span><span>Sincronização desativada</span></span>
            </div>
            <p class="sync-note">
              A Conta Ouvira está indisponível nesta instalação. Nenhuma conexão com Supabase é realizada no modo visitante.
            </p>
            ${snap.configError ? `<div class="mono-box" style="color:var(--danger)">${escapeHtml(snap.configError)}</div>` : ''}
            <p class="sync-note">
              Você pode ouvir suas músicas, montar filas e controlar a reprodução pelo Ouvira Connect local sem entrar em uma conta.
            </p>
          </div>
        </div>
      `;
      return;
    }

    if (!snap.authenticated) {
      const {
        canSignInEmail,
        canSignUp,
        canGoogle,
        canMicrosoft,
        serverChecked,
      } = snap.capabilities;

      const oauthCardHtml = (canGoogle || canMicrosoft) ? `
        <div class="connect-card">
          <h3>Entrar com provedor (PKCE)</h3>
          <p class="sync-note">
            Provedores externos confirmados no servidor e permitidos pela configuração local. Autenticação segura com PKCE (S256).
          </p>
          <div class="action-row">
            ${canGoogle ? `<button type="button" class="btn btn-primary" data-sync-oauth="google" ${this.syncBusy ? 'disabled' : ''}>Entrar com Google</button>` : ''}
            ${canMicrosoft ? `<button type="button" class="btn" data-sync-oauth="azure" ${this.syncBusy ? 'disabled' : ''}>Entrar com Microsoft</button>` : ''}
          </div>
        </div>
      ` : '';

      this.el.viewContent.innerHTML = `
        <div class="sync-stack">
          <div class="connect-grid">
            <div class="connect-card">
              <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
                <h3>Entrar na conta Ouvira</h3>
                <span class="status-pill"><span class="dot"></span><span>Modo visitante</span></span>
              </div>
              <p class="sync-note">
                Login de convidado: entre com e-mail e senha já cadastrados no servidor privado. A conta é opcional e independente do Google Drive.
              </p>
              ${canSignInEmail ? `
                <form id="sync-email-form" class="sync-stack" style="gap:10px" autocomplete="off">
                  <input id="sync-email" class="text-input" type="email" autocomplete="username" placeholder="E-mail de convidado" value="${escapeHtml(this.syncEmailDraft)}" required>
                  <input id="sync-password" class="text-input" type="password" autocomplete="current-password" placeholder="Senha cadastrada" required>
                  <div class="action-row">
                    <button type="submit" class="btn btn-primary" id="btn-sync-signin" ${this.syncBusy ? 'disabled' : ''}>Entrar com e-mail</button>
                    ${canSignUp ? `<button type="button" class="btn" id="btn-sync-signup" ${this.syncBusy ? 'disabled' : ''}>Criar conta</button>` : ''}
                  </div>
                </form>
                ${!canSignUp ? `
                  <p class="sync-note">
                    ${serverChecked
                      ? 'Cadastro público desativado neste servidor (somente contas convidadas).'
                      : 'Cadastro e provedores externos só aparecem após o diagnóstico manual confirmar liberação no servidor.'}
                  </p>
                ` : ''}
              ` : '<p class="sync-note">Login por e-mail desativado no servidor ou na configuração local.</p>'}
            </div>

            ${this._buildSyncDiagnosticCardHtml(snap)}
          </div>

          ${oauthCardHtml}
        </div>
      `;

      document.getElementById('sync-email')?.addEventListener('input', (e) => {
        this.syncEmailDraft = e.target.value;
      });

      document.getElementById('sync-email-form')?.addEventListener('submit', async (e) => {
        e.preventDefault();
        const email = document.getElementById('sync-email')?.value || '';
        const password = document.getElementById('sync-password')?.value || '';
        this.syncEmailDraft = email;
        await this._runSyncAction(async () => {
          await this.syncClient.signInWithPassword(email, password);
          this.syncEmailDraft = '';
          try {
            const profRes = await this.syncClient.listProfiles();
            this.toast(`Sessão iniciada (${profRes.profiles.length} perfil(is) disponível(is)).`);
          } catch (profErr) {
            this.toast(`Sessão iniciada. Perfis indisponíveis no momento: ${redactSecrets(profErr?.message || 'erro')}`);
          }
        });
      });

      document.getElementById('btn-sync-signup')?.addEventListener('click', async () => {
        const email = document.getElementById('sync-email')?.value || '';
        const password = document.getElementById('sync-password')?.value || '';
        this.syncEmailDraft = email;
        await this._runSyncAction(async () => {
          const res = await this.syncClient.signUpWithPassword(email, password);
          if (res.needsConfirmation) {
            this.toast(res.message);
          } else {
            this.syncEmailDraft = '';
            await this.syncClient.listProfiles().catch(() => {});
            this.toast('Conta criada e conectada.');
          }
        });
      });

      document.getElementById('btn-sync-diagnose')?.addEventListener('click', () => {
        this._runManualDiagnostic();
      });

      this.el.viewContent.querySelectorAll('[data-sync-oauth]').forEach((btn) => {
        btn.addEventListener('click', async () => {
          const provider = btn.dataset.syncOauth;
          await this._runSyncAction(async () => {
            const { authorizeUrl } = await this.syncClient.beginOAuthPkce(provider);
            window.location.assign(authorizeUrl);
          });
        });
      });
      return;
    }

    // Autenticado: mostra perfil, dispositivos revogáveis, push explícito, falhas, conflitos, pull e pré-visualização confirmada.
    const selectedProfile = this.syncSelectedProfileId || snap.activeProfile?.id || (snap.profiles[0]?.id || '');
    const activeDocs = snap.documents;
    const previewDoc = this.syncRecoveryPreview
      ? snap.allDocumentsById[this.syncRecoveryPreview.docId]
      : null;
    const previewPlan = previewDoc && !previewDoc.deleted
      ? planQueueRecovery(previewDoc, this.library, { resolutions: this.syncRecoveryPreview.resolutions })
      : null;

    const previewHtml = previewPlan ? this._buildRecoveryPreviewHtml(previewPlan) : '';
    const sessionExpiryNote = snap.sessionExpiresAt
      ? ` · Sessão válida até ${new Date(snap.sessionExpiresAt).toLocaleTimeString('pt-BR')}`
      : '';
    const diagLine = snap.diagnostic
      ? (snap.diagnostic.ok
        ? `Diagnóstico: HTTP ${snap.diagnostic.httpStatus} (${snap.diagnostic.latencyMs} ms · ${snap.diagnostic.settings?.signupAllowed ? 'cadastro liberado' : 'somente convidados'}).`
        : `Diagnóstico: ${snap.diagnostic.error}`)
      : '';

    this.el.viewContent.innerHTML = `
      <div class="sync-stack">
        <div class="connect-grid">
          <!-- Cartão 1: Conta e Perfil Pessoal -->
          <div class="connect-card">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
              <h3>1. Conta e perfil pessoal</h3>
              <span class="status-pill ${snap.linked ? 'ok' : 'warn'}">
                <span class="dot"></span>
                <span>${snap.linked ? `Vinculado · ${escapeHtml(snap.activeProfile.name)}` : 'Aguardando vínculo'}</span>
              </span>
            </div>
            <p class="sync-note">
              Conta conectada: <strong>${escapeHtml(snap.user?.email || 'Conta autenticada')}</strong> · Independente do Google Drive${escapeHtml(sessionExpiryNote)}.
            </p>
            ${diagLine ? `<p class="sync-note">${escapeHtml(diagLine)}</p>` : ''}
            <div class="action-row">
              <button type="button" class="btn btn-sm" id="btn-sync-refresh-profiles" ${this.syncBusy ? 'disabled' : ''}>Atualizar perfis</button>
              <button type="button" class="btn btn-sm" id="btn-sync-verify-session" ${this.syncBusy ? 'disabled' : ''}>Validar sessão</button>
              <button type="button" class="btn btn-sm" id="btn-sync-diagnose" ${this.syncBusy ? 'disabled' : ''}>Verificar servidor</button>
              <button type="button" class="btn btn-sm btn-danger" id="btn-sync-logout" ${this.syncBusy ? 'disabled' : ''}>Sair da conta (modo visitante)</button>
            </div>

            <div class="field-row">
              <select id="sync-profile-select" class="select-input" aria-label="Escolher perfil pessoal">
                <option value="">Criar novo perfil pessoal…</option>
                ${snap.profiles.map((p) => `
                  <option value="${escapeHtml(p.id)}" ${p.id === selectedProfile ? 'selected' : ''}>${escapeHtml(p.name)}</option>
                `).join('')}
              </select>
              <input id="sync-new-profile-name" class="text-input" type="text" maxlength="64"
                     placeholder="Nome do novo perfil (ex.: Principal)"
                     value="${selectedProfile ? '' : 'Principal'}"
                     ${selectedProfile ? 'disabled' : ''}>
            </div>

            <div class="field-row">
              <input id="sync-device-label" class="text-input" type="text" maxlength="64"
                     placeholder="Rótulo deste navegador"
                     value="${escapeHtml(snap.activeDeviceLabel || this.prefs.deviceName || 'Ouvira Web')}">
              <button type="button" class="btn btn-primary btn-sm" id="btn-sync-register" ${this.syncBusy ? 'disabled' : ''}>
                ${snap.linked ? 'Novo vínculo / trocar perfil' : 'Vincular este navegador'}
              </button>
            </div>
            <p class="sync-note">
              Cada vínculo gera um UUID próprio de dispositivo. Dispositivos revogados nunca são reativados.
            </p>
          </div>

          <!-- Cartão 2: Dispositivos vinculados -->
          <div class="connect-card">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
              <h3>2. Dispositivos vinculados</h3>
              <button type="button" class="btn btn-sm" id="btn-sync-refresh-devices" ${(!snap.activeProfile || this.syncBusy) ? 'disabled' : ''}>Atualizar lista</button>
            </div>
            <p class="sync-note">
              ${snap.activeDeviceId
                ? `Este navegador: <code>${escapeHtml(snap.activeDeviceId.slice(0, 8))}…</code>`
                : 'Este navegador não possui vínculo ativo no momento.'}
            </p>
            <ul class="log-list">
              ${snap.devices.length === 0
                ? '<li class="log-item"><span style="color:var(--dim)">Nenhum dispositivo carregado para este perfil.</span></li>'
                : snap.devices.map((d) => {
                    const isSelf = snap.activeDeviceId && d.id.toLowerCase() === snap.activeDeviceId.toLowerCase();
                    return `
                      <li class="log-item" style="align-items:center">
                        <div>
                          <strong>${escapeHtml(d.label)}</strong>${isSelf ? ' <span class="sync-tag ok">Este navegador</span>' : ''}<br>
                          <span style="color:var(--dim)">${escapeHtml(d.id.slice(0, 8))}… · ${d.revoked ? 'Revogado' : 'Ativo'}</span>
                        </div>
                        ${d.revoked
                          ? '<span class="sync-tag danger">Revogado</span>'
                          : `<button type="button" class="btn btn-sm btn-danger" data-sync-revoke="${escapeHtml(d.id)}" ${this.syncBusy ? 'disabled' : ''}>Revogar</button>`}
                      </li>
                    `;
                  }).join('')}
            </ul>
          </div>
        </div>

        ${snap.linked ? `
          <div class="connect-grid">
            <!-- Cartão 3: Envio explícito, reenvio seguro e conflitos -->
            <div class="connect-card">
              <h3>3. Enviar fila atual (explícito)</h3>
              <p class="sync-note">
                Envia somente metadados permitidos (título, artista, álbum, duração, ordem, repetições, posição, aleatório e repetição). Nunca envia caminhos locais, e-mails, URIs, tokens ou mídia.
              </p>
              <div class="field-row">
                <input id="sync-queue-name" class="text-input" type="text" maxlength="80"
                       value="${escapeHtml(this.syncQueueNameDraft)}" placeholder="Nome da fila (1 a 80 caracteres)">
                <select id="sync-push-target" class="select-input" aria-label="Destino na nuvem">
                  <option value="">Criar nova fila sincronizada</option>
                  ${activeDocs.map((doc) => `
                    <option value="${escapeHtml(doc.id)}" ${doc.id === this.syncPushTargetDocId ? 'selected' : ''}>
                      Atualizar "${escapeHtml(doc.body.name)}" (v${doc.version})
                    </option>
                  `).join('')}
                </select>
              </div>
              <div class="action-row">
                <button type="button" class="btn btn-primary" id="btn-sync-push" ${(!this.queue.queue.length || this.syncBusy) ? 'disabled' : ''}>
                  Enviar fila atual (${this.queue.queue.length} ${this.queue.queue.length === 1 ? 'faixa' : 'faixas'})
                </button>
              </div>

              ${snap.outbox.length > 0 ? `
                <div class="pair-box" style="flex-direction:column;align-items:stretch;gap:8px">
                  <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
                    <strong>Reenvio seguro de falhas (${snap.outbox.length})</strong>
                    <button type="button" class="btn btn-sm btn-primary" id="btn-sync-retry-all" ${this.syncBusy ? 'disabled' : ''}>Reenviar todas</button>
                  </div>
                  <p class="sync-note">Cada reenvio preserva exatamente o mesmo identificador de operação (p_op) e conteúdo.</p>
                  <ul class="log-list">
                    ${snap.outbox.map((op) => `
                      <li class="log-item" style="align-items:center">
                        <div>
                          <strong>${escapeHtml(op.name)}</strong> (${op.itemCount} itens · tentativas: ${op.attempts})<br>
                          <span style="color:var(--warn)">${escapeHtml(op.lastError || 'Aguardando reenvio')}</span>
                        </div>
                        <div class="action-row">
                          <button type="button" class="btn btn-sm btn-primary" data-sync-retry="${escapeHtml(op.opId)}" ${this.syncBusy ? 'disabled' : ''}>Reenviar</button>
                          <button type="button" class="btn btn-sm btn-danger" data-sync-discard="${escapeHtml(op.opId)}" ${this.syncBusy ? 'disabled' : ''}>Descartar</button>
                        </div>
                      </li>
                    `).join('')}
                  </ul>
                </div>
              ` : ''}

              ${snap.conflicts.length > 0 ? `
                <div class="pair-box" style="flex-direction:column;align-items:stretch;gap:8px;border-color:var(--warn)">
                  <strong style="color:var(--warn)">Conflitos detectados (${snap.conflicts.length})</strong>
                  <p class="sync-note">Um conflito nunca substitui sua fila local automaticamente. Escolha como resolver:</p>
                  <ul class="log-list">
                    ${snap.conflicts.map((c) => `
                      <li class="log-item" style="flex-direction:column;gap:8px">
                        <div>
                          <strong>${escapeHtml(c.localName)}</strong> · Remota: ${
                            c.remoteDocument && !c.remoteDocument.deleted
                              ? `"${escapeHtml(c.remoteDocument.body.name)}" (v${c.remoteDocument.version}, ${c.remoteDocument.body.items.length} itens)`
                              : (c.remoteDocument?.deleted ? `removida na nuvem (v${c.remoteDocument.version})` : 'inexistente na nuvem')
                          }
                        </div>
                        <div class="action-row">
                          <button type="button" class="btn btn-sm btn-primary" data-conflict-keep="${escapeHtml(c.docId)}" ${this.syncBusy ? 'disabled' : ''}>Manter minha fila e reenviar</button>
                          <button type="button" class="btn btn-sm" data-conflict-remote="${escapeHtml(c.docId)}" ${this.syncBusy ? 'disabled' : ''}>Descartar envio e revisar remota</button>
                        </div>
                      </li>
                    `).join('')}
                  </ul>
                </div>
              ` : ''}
            </div>

            <!-- Cartão 4: Pull e Filas Sincronizadas -->
            <div class="connect-card">
              <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
                <h3>4. Filas na nuvem (Pull)</h3>
                <span class="status-pill ok"><span class="dot"></span><span>Cursor ${snap.cursor}</span></span>
              </div>
              <p class="sync-note">
                O cursor avança apenas no Pull (nunca no Push). Aplicar uma fila remota exige correspondência local e confirmação explícita.
              </p>
              <div class="action-row">
                <button type="button" class="btn btn-primary btn-sm" id="btn-sync-pull" ${this.syncBusy ? 'disabled' : ''}>Buscar atualizações (Pull)</button>
                ${snap.lastPullAt ? `<span class="sync-note">Último pull: ${new Date(snap.lastPullAt).toLocaleTimeString('pt-BR')}</span>` : ''}
              </div>

              <ul class="log-list" style="max-height:260px">
                ${activeDocs.length === 0
                  ? '<li class="log-item"><span style="color:var(--dim)">Nenhuma fila sincronizada baixada ainda. Clique em "Buscar atualizações (Pull)".</span></li>'
                  : activeDocs.map((doc) => `
                      <li class="log-item" style="align-items:center">
                        <div>
                          <strong>${escapeHtml(doc.body.name)}</strong><br>
                          <span style="color:var(--dim)">
                            ${doc.body.items.length} ocorrências · v${doc.version} · seq ${doc.seq} · ${escapeHtml(this._repeatLabel(doc.body.repeat))}${doc.body.shuffle ? ' · Aleatório' : ''}
                          </span>
                        </div>
                        <div class="action-row">
                          <button type="button" class="btn btn-sm btn-primary" data-sync-preview="${escapeHtml(doc.id)}" ${this.syncBusy ? 'disabled' : ''}>Pré-visualizar</button>
                          <button type="button" class="btn btn-sm btn-danger" data-sync-delete="${escapeHtml(doc.id)}" ${this.syncBusy ? 'disabled' : ''}>Excluir</button>
                        </div>
                      </li>
                    `).join('')}
              </ul>
            </div>
          </div>
        ` : ''}

        ${previewHtml}
      </div>
    `;

    this._bindSyncAuthenticatedEvents(snap, previewPlan);
  }

  _buildRecoveryPreviewHtml(plan) {
    return `
      <div class="connect-card" style="border-color:var(--line-strong)">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap">
          <div>
            <h3>Pré-visualização de recuperação: "${escapeHtml(plan.name)}"</h3>
            <p class="sync-note">
              ${plan.matchedCount} encontrada(s) · ${plan.ambiguousCount} dúvida(s) · ${plan.missingCount} indisponível(is) · Posição inicial: #${plan.body.current + 1} (${millisText(plan.body.positionMs)})
            </p>
          </div>
          <span class="status-pill ${plan.canApply ? 'ok' : 'warn'}">
            <span class="dot"></span>
            <span>${plan.canApply ? 'Pronta para confirmar' : 'Fila atual protegida'}</span>
          </span>
        </div>

        ${!plan.canApply ? `
          <div class="banner warn">
            <div>
              <strong>Substituição bloqueada por segurança</strong>
              <span>Há faixas indisponíveis ou com dúvida na biblioteca local. O Ouvira não substitui faixas indisponíveis nem apaga a fila atual sem correspondência completa.</span>
            </div>
          </div>
        ` : `
          <p class="sync-note">
            Todas as ocorrências (incluindo repetições) foram correspondidas na sua biblioteca local. Antes de aplicar, sua fila atual será salva nas sessões anteriores.
          </p>
        `}

        <ul class="sync-match-list">
          ${plan.entries.map((entry) => {
            const isCurrent = entry.index === plan.body.current;
            const statusTag = entry.status === 'matched'
              ? '<span class="sync-tag ok">Encontrada</span>'
              : entry.status === 'ambiguous'
                ? '<span class="sync-tag warn">Dúvida</span>'
                : '<span class="sync-tag danger">Indisponível</span>';
            const resolverHtml = entry.status === 'ambiguous'
              ? `
                <select class="select-input" style="max-width:260px;min-height:34px;font-size:12px" data-resolve-occ="${escapeHtml(entry.remoteItemId)}">
                  <option value="">Escolher faixa local…</option>
                  ${entry.candidates.map((cand) => `
                    <option value="${escapeHtml(cand.recordingId)}">
                      ${escapeHtml(cand.title)} — ${escapeHtml(cand.artist)} (${millisText(cand.durationMs)})
                    </option>
                  `).join('')}
                </select>
              `
              : '';

            return `
              <li class="sync-match-row ${isCurrent ? 'is-current' : ''}">
                <div style="min-width:0;flex:1">
                  <div>
                    <strong>#${entry.index + 1} ${escapeHtml(entry.remoteItem.title)}</strong>
                    ${isCurrent ? ' <span class="sync-tag">Faixa atual</span>' : ''}
                  </div>
                  <div style="font-size:12px;color:var(--dim)">
                    Remota: ${escapeHtml(entry.remoteItem.artist || 'Sem artista')} · ${escapeHtml(entry.remoteItem.album || 'Sem álbum')} · ${millisText(entry.remoteItem.durationMs)}
                  </div>
                  <div style="font-size:12px;color:var(--dim)">
                    ${entry.matchedTrack
                      ? `Local: ${escapeHtml(entry.matchedTrack.title)} — ${escapeHtml(entry.matchedTrack.artist)}`
                      : escapeHtml(entry.reason)}
                  </div>
                </div>
                <div class="action-row">
                  ${resolverHtml}
                  ${statusTag}
                </div>
              </li>
            `;
          }).join('')}
        </ul>

        <div class="action-row">
          <button type="button" class="btn btn-primary" id="btn-sync-confirm-apply" ${plan.canApply ? '' : 'disabled'}>
            Confirmar e aplicar fila
          </button>
          <button type="button" class="btn" id="btn-sync-close-preview">Cancelar pré-visualização</button>
        </div>
      </div>
    `;
  }

  _bindSyncAuthenticatedEvents(snap, previewPlan) {
    document.getElementById('btn-sync-refresh-profiles')?.addEventListener('click', async () => {
      await this._runSyncAction(async () => {
        const res = await this.syncClient.listProfiles();
        this.toast(`${res.profiles.length} perfil(is) carregado(s).`);
      });
    });

    document.getElementById('btn-sync-verify-session')?.addEventListener('click', async () => {
      await this._runSyncAction(async () => {
        const res = await this.syncClient.fetchCurrentUser();
        this.toast(`Sessão válida para ${res.user.email || 'a conta conectada'}.`);
      });
    });

    document.getElementById('btn-sync-diagnose')?.addEventListener('click', () => {
      this._runManualDiagnostic();
    });

    document.getElementById('btn-sync-logout')?.addEventListener('click', async () => {
      await this._runSyncAction(async () => {
        this.cloudRemote.stopAll();
        this.groupShare.clearMemory();
        this.shareDraft = null;
        this.sharePreviewResolutions = {};
        this.syncRecoveryPreview = null;
        this.syncEmailDraft = '';
        this.syncSelectedProfileId = '';
        this.syncPushTargetDocId = '';
        await this.syncClient.logout();
        this.toast('Sessão encerrada com segurança. Você voltou ao modo visitante offline.');
      });
    });

    document.getElementById('sync-profile-select')?.addEventListener('change', (e) => {
      this.syncSelectedProfileId = e.target.value;
      const nameInput = document.getElementById('sync-new-profile-name');
      if (nameInput) {
        nameInput.disabled = Boolean(this.syncSelectedProfileId);
        if (!this.syncSelectedProfileId && !nameInput.value.trim()) {
          nameInput.value = 'Principal';
        }
      }
    });

    document.getElementById('btn-sync-register')?.addEventListener('click', async () => {
      const selId = document.getElementById('sync-profile-select')?.value || '';
      const newName = (document.getElementById('sync-new-profile-name')?.value || 'Principal').trim();
      const label = (document.getElementById('sync-device-label')?.value || this.prefs.deviceName || 'Ouvira Web').trim();
      await this._runSyncAction(async () => {
        const chosen = snap.profiles.find((p) => p.id === selId);
        const res = await this.syncClient.registerDevice({
          profileId: selId || null,
          profileName: chosen?.name || newName || 'Principal',
          deviceLabel: label || 'Ouvira Web',
        });
        this.syncSelectedProfileId = res.profile.id;
        this.syncRecoveryPreview = null;
        this.groupShare.clearMemory();
        this.shareDraft = null;
        this.sharePreviewResolutions = {};
        await this.syncClient.listDevices().catch(() => {});
        this.toast(`Navegador vinculado ao perfil "${res.profile.name}".`);
      });
    });

    document.getElementById('btn-sync-refresh-devices')?.addEventListener('click', async () => {
      await this._runSyncAction(async () => {
        const res = await this.syncClient.listDevices();
        this.toast(`${res.devices.length} dispositivo(s) listado(s).`);
      });
    });

    this.el.viewContent.querySelectorAll('[data-sync-revoke]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const devId = btn.dataset.syncRevoke;
        await this._runSyncAction(async () => {
          const res = await this.syncClient.revokeDevice(devId);
          this.toast(res.selfRevoked
            ? 'Vínculo deste navegador revogado. Gere um novo vínculo se desejar reconectar.'
            : 'Dispositivo revogado com sucesso.');
        });
      });
    });

    document.getElementById('sync-queue-name')?.addEventListener('input', (e) => {
      this.syncQueueNameDraft = e.target.value;
    });
    document.getElementById('sync-push-target')?.addEventListener('change', (e) => {
      this.syncPushTargetDocId = e.target.value;
    });

    document.getElementById('btn-sync-push')?.addEventListener('click', async () => {
      const name = (document.getElementById('sync-queue-name')?.value || 'Fila Web').trim();
      this.syncQueueNameDraft = name;
      const targetId = document.getElementById('sync-push-target')?.value || '';
      const targetDoc = targetId ? snap.allDocumentsById[targetId] : null;
      const built = buildQueueDocumentFromEngine(this.queue, {
        name,
        positionMs: this.audio.currentUrl ? this.audio.positionMs : this.queue.positionMs,
      });
      if (!built.ok) {
        this.toast(built.errors[0] || 'Fila inválida para sincronização.');
        return;
      }
      await this._runSyncAction(async () => {
        const res = await this.syncClient.pushQueueDocument({
          docId: targetDoc ? targetDoc.id : null,
          baseVersion: targetDoc ? targetDoc.version : 0,
          body: built.document,
          deleted: false,
        });
        if (res.status === 'applied') {
          this.syncPushTargetDocId = res.document.id;
          this.toast(`Fila "${res.document.body.name}" enviada (v${res.document.version}).`);
        } else if (res.status === 'conflict') {
          this.toast('Conflito detectado: sua fila local foi preservada. Revise abaixo.');
        } else if (res.status === 'retry_pending') {
          this.toast(`Envio falhou temporariamente e foi salvo para reenvio seguro: ${res.error}`);
        }
      });
    });

    document.getElementById('btn-sync-retry-all')?.addEventListener('click', async () => {
      await this._runSyncAction(async () => {
        const results = await this.syncClient.retryAllPendingOps();
        const okCount = results.filter((r) => r.status === 'applied').length;
        this.toast(`Reenvio concluído: ${okCount} de ${results.length} aplicada(s).`);
      });
    });

    this.el.viewContent.querySelectorAll('[data-sync-retry]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        await this._runSyncAction(async () => {
          const res = await this.syncClient.retryPendingOp(btn.dataset.syncRetry);
          if (res.status === 'applied') this.toast('Operação pendente reenviada com sucesso.');
          else if (res.status === 'conflict') this.toast('Conflito detectado ao reenviar; revise abaixo.');
          else this.toast(`Ainda pendente: ${res.error || 'sem conexão'}`);
        });
      });
    });

    this.el.viewContent.querySelectorAll('[data-sync-discard]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.syncClient.discardPendingOp(btn.dataset.syncDiscard);
        this.toast('Operação pendente descartada.');
      });
    });

    this.el.viewContent.querySelectorAll('[data-conflict-keep]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        await this._runSyncAction(async () => {
          const res = await this.syncClient.resolveConflictKeepLocal(btn.dataset.conflictKeep);
          if (res.status === 'applied') this.toast('Sua fila local foi enviada como nova revisão.');
          else if (res.status === 'conflict') this.toast('Novo conflito detectado; revise novamente.');
          else this.toast('Reenvio salvo na fila de pendências.');
        });
      });
    });

    this.el.viewContent.querySelectorAll('[data-conflict-remote]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const res = this.syncClient.resolveConflictAcceptRemote(btn.dataset.conflictRemote);
        if (res.remoteDocument && !res.remoteDocument.deleted) {
          this.syncRecoveryPreview = { docId: res.remoteDocument.id, resolutions: {} };
          this.toast('Fila remota pronta para pré-visualização e confirmação.');
        } else {
          this.toast('Conflito encerrado; a fila remota foi removida na nuvem.');
        }
        this.renderView();
      });
    });

    document.getElementById('btn-sync-pull')?.addEventListener('click', async () => {
      await this._runSyncAction(async () => {
        const res = await this.syncClient.pull();
        this.toast(`Pull concluído: ${res.receivedCount} atualização(ões), cursor ${res.cursor}.`);
      });
    });

    this.el.viewContent.querySelectorAll('[data-sync-preview]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.syncRecoveryPreview = { docId: btn.dataset.syncPreview, resolutions: {} };
        this.renderView();
      });
    });

    this.el.viewContent.querySelectorAll('[data-sync-delete]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const doc = snap.allDocumentsById[btn.dataset.syncDelete];
        if (!doc) return;
        const ok = window.confirm(`Excluir a fila "${doc.body?.name || 'sincronizada'}" da nuvem? Sua fila local não será apagada.`);
        if (!ok) return;
        await this._runSyncAction(async () => {
          const res = await this.syncClient.pushQueueDocument({
            docId: doc.id,
            baseVersion: doc.version,
            body: null,
            deleted: true,
          });
          if (res.status === 'applied') {
            if (this.syncRecoveryPreview?.docId === doc.id) this.syncRecoveryPreview = null;
            this.toast('Fila removida na nuvem (tombstone enviado).');
          } else if (res.status === 'conflict') {
            this.toast('Conflito ao excluir: revise as alterações remotas.');
          } else {
            this.toast('Exclusão salva para reenvio seguro.');
          }
        });
      });
    });

    this.el.viewContent.querySelectorAll('[data-resolve-occ]').forEach((sel) => {
      sel.addEventListener('change', () => {
        if (!this.syncRecoveryPreview) return;
        const occId = sel.dataset.resolveOcc;
        if (sel.value) {
          this.syncRecoveryPreview.resolutions[occId] = sel.value;
        } else {
          delete this.syncRecoveryPreview.resolutions[occId];
        }
        this.renderView();
      });
    });

    document.getElementById('btn-sync-confirm-apply')?.addEventListener('click', async () => {
      if (!previewPlan) return;
      const applied = applyConfirmedQueueRecovery(this.queue, previewPlan, {
        confirmed: true,
        trackToQueueItem: (track) => this.trackToQueueItem(track),
      });
      if (!applied.ok) {
        this.toast(applied.message);
        return;
      }
      this.syncRecoveryPreview = null;
      await this.loadCurrentTrack({ autoplay: false, startPositionMs: applied.positionMs });
      this.persistCheckpoint(true);
      this.renderAll();
      this.pushConnectState(true);
      this.toast(`Fila "${previewPlan.name}" aplicada (${applied.appliedCount} ocorrências).`);
    });

    document.getElementById('btn-sync-close-preview')?.addEventListener('click', () => {
      this.syncRecoveryPreview = null;
      this.renderView();
    });
  }

  async _runSyncAction(fn) {
    if (this.syncBusy) return;
    this.syncBusy = true;
    if (this.activeView === 'sync') this.renderView();
    try {
      await fn();
    } catch (err) {
      this.toast(redactSecrets(err?.message || 'Erro na operação de sincronização.'));
    } finally {
      this.syncBusy = false;
      if (this.activeView === 'sync') this.renderView();
    }
  }

  // ===== Grupos e Compartilhamento por Metadados Revisados (Ouvira 0.2.4 · docs/contrato-0.2.4.md) =====

  _prepareShareDraftFromQueue() {
    const built = buildShareDraftFromQueue(this.queue, {
      name: this.shareDraft?.name || 'Seleção da fila',
    });
    this.shareDraft = {
      name: built.name || 'Seleção da fila',
      items: (built.body?.items || []).map((item) => ({ ...item })),
      confirmed: false,
    };
  }

  renderGroupsView() {
    const snap = this.syncClient.getPublicSnapshot();
    const gSnap = this.groupShare.getPublicSnapshot();

    this.el.viewTitle.textContent = 'Grupos e compartilhamento';
    this.el.viewMeta.textContent = snap.linked
      ? `Perfil "${snap.activeProfile.name}" · Seleção para amigos (.ouvira.json) e metadados em memória (piloto ${WEB_VERSION})`
      : 'Seleção para amigos (.ouvira.json) sem servidor e grupos sob demanda · Sem consultas em segundo plano';

    const friendSelectionHtml = this.friendSelectionView.markup();

    const hybridNoticeHtml = `
      <div class="connect-card">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
          <h3>Privacidade e armazenamento híbrido</h3>
          <span class="sync-tag">Somente RAM · zero gravação em disco</span>
        </div>
        <p class="sync-note">
          Cada integrante mantém sua própria fonte de áudio autorizada: arquivos locais ou pastas sincronizadas de <strong>Google Drive</strong>, <strong>Dropbox</strong>, <strong>OneDrive</strong> e <strong>NAS</strong> abertas pelo <strong>seletor de documentos do SO</strong> (distinto do OAuth direto).
        </p>
        <p class="sync-note">
          Compartilhar envia apenas metadados revisados (título, artista, álbum e duração), sempre com sua confirmação. Nunca envia links, endereços, áudio, IDs de arquivo, tokens ou caminhos, nem exclui originais ou inicia upload silencioso. Metadados de grupos não são gravados em disco e não há consultas em segundo plano.
        </p>
      </div>
    `;

    if (!snap.configured) {
      this.el.viewContent.innerHTML = `
        <div class="sync-stack">
          ${friendSelectionHtml}
          <div class="connect-card">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
              <h3>Modo visitante sem rede</h3>
              <span class="status-pill"><span class="dot"></span><span>Grupos na nuvem desativados</span></span>
            </div>
            <p class="sync-note">
              Nenhum servidor configurado nesta instalação. Você ainda pode exportar e importar <strong>Seleção para amigos (.ouvira.json)</strong> acima no modo visitante, preservando sua biblioteca, filas e Ouvira Connect local.
            </p>
          </div>
          ${hybridNoticeHtml}
        </div>
      `;
      this.friendSelectionView.bind(this.el.viewContent);
      return;
    }

    if (!snap.authenticated || !snap.linked) {
      this.el.viewContent.innerHTML = `
        <div class="sync-stack">
          ${friendSelectionHtml}
          <div class="connect-card">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
              <h3>Vínculo necessário para consultar grupos</h3>
              <span class="status-pill warn"><span class="dot"></span><span>${snap.authenticated ? 'Sem vínculo ativo' : 'Visitante'}</span></span>
            </div>
            <p class="sync-note">
              Entre na sua conta e vincule um perfil pessoal em <strong>Conta e sincronização</strong> para consultar seus grupos e compartilhar seleções de metadados revisados. A Seleção para amigos (.ouvira.json) acima funciona normalmente sem vínculo.
            </p>
            <div class="action-row">
              <button type="button" class="btn btn-primary btn-sm" id="btn-groups-go-sync">Abrir Conta e sincronização</button>
            </div>
          </div>
          ${hybridNoticeHtml}
        </div>
      `;
      this.friendSelectionView.bind(this.el.viewContent);
      document.getElementById('btn-groups-go-sync')?.addEventListener('click', () => this.navigateTo('sync'));
      return;
    }

    const activeShare = gSnap.activeShare;
    const sharePlan = activeShare
      ? planShareRecovery(activeShare, this.library, {
          resolutions: this.sharePreviewResolutions,
          isTrackAuthorized: isTrackLocallyAuthorized,
        })
      : null;

    const draftCardHtml = gSnap.selectedGroup
      ? this._buildShareDraftCardHtml(gSnap.selectedGroup)
      : '';

    const sharesCardHtml = gSnap.selectedGroup
      ? this._buildGroupSharesCardHtml(gSnap)
      : '';

    const previewCardHtml = sharePlan && activeShare
      ? this._buildSharePreviewCardHtml(activeShare, sharePlan)
      : '';

    this.el.viewContent.innerHTML = `
      <div class="sync-stack">
        ${friendSelectionHtml}
        ${hybridNoticeHtml}

        <div class="connect-grid">
          <!-- Cartão 1: Grupos do perfil (org_list sob demanda) -->
          <div class="connect-card">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
              <h3>1. Grupos do perfil</h3>
              <span class="status-pill ${gSnap.groupsLoaded ? 'ok' : ''}">
                <span class="dot"></span>
                <span>${gSnap.groupsLoaded ? `${gSnap.groups.length} grupo(s)` : 'Consulta manual'}</span>
              </span>
            </div>
            <p class="sync-note">
              Lista sob demanda dos grupos acessíveis ao perfil <strong>${escapeHtml(snap.activeProfile.name)}</strong> (<code>ouvira_org_list</code>). Nenhuma consulta automática em segundo plano.
            </p>
            <div class="action-row">
              <button type="button" class="btn btn-primary btn-sm" id="btn-groups-load" ${this.groupShareBusy ? 'disabled' : ''}>
                ${gSnap.groupsLoaded ? 'Atualizar grupos' : 'Carregar grupos do perfil'}
              </button>
            </div>
            <ul class="log-list" style="max-height:260px">
              ${!gSnap.groupsLoaded
                ? '<li class="log-item"><span style="color:var(--dim)">Clique em "Carregar grupos do perfil" para consultar seus grupos.</span></li>'
                : gSnap.groups.length === 0
                  ? '<li class="log-item"><span style="color:var(--dim)">Nenhum grupo acessível para este perfil.</span></li>'
                  : gSnap.groups.map((g) => {
                      const isSel = g.id === gSnap.selectedGroupId;
                      return `
                        <li class="log-item" style="align-items:center">
                          <div>
                            <strong>${escapeHtml(g.name)}</strong>${isSel ? ' <span class="sync-tag ok">Selecionado</span>' : ''}<br>
                            <span style="color:var(--dim)">
                              ${escapeHtml(groupRoleLabel(g.role))}${g.members != null ? ` · ${g.members} membro(s)` : ''}
                            </span>
                          </div>
                          <button type="button" class="btn btn-sm ${isSel ? 'btn-primary' : ''}" data-group-select="${escapeHtml(g.id)}" ${this.groupShareBusy ? 'disabled' : ''}>
                            ${isSel ? 'Atualizar seleções' : 'Abrir grupo'}
                          </button>
                        </li>
                      `;
                    }).join('')}
            </ul>
          </div>

          ${sharesCardHtml || `
            <div class="connect-card">
              <h3>2. Seleções do grupo</h3>
              <p class="sync-note">
                Carregue e selecione um grupo ao lado para listar seleções compartilhadas, revisar sua fila para publicação ou consultar metadados.
              </p>
            </div>
          `}
        </div>

        ${draftCardHtml}
        ${previewCardHtml}
      </div>
    `;

    this.friendSelectionView.bind(this.el.viewContent);
    this._bindGroupsEvents(gSnap, activeShare, sharePlan);
  }

  _buildGroupSharesCardHtml(gSnap) {
    const group = gSnap.selectedGroup;
    return `
      <div class="connect-card">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
          <h3>2. Seleções em "${escapeHtml(group.name)}"</h3>
          <button type="button" class="btn btn-sm" id="btn-group-shares-refresh" ${this.groupShareBusy ? 'disabled' : ''}>Atualizar seleções</button>
        </div>
        <p class="sync-note">
          Consulta sob demanda (<code>ouvira_share_list</code>). Abrir uma seleção revalida acesso no servidor (<code>ouvira_share_get</code>) e exige correspondência local completa antes de alterar a fila.
        </p>
        <ul class="log-list" style="max-height:260px">
          ${gSnap.shares.length === 0
            ? '<li class="log-item"><span style="color:var(--dim)">Nenhuma seleção publicada neste grupo.</span></li>'
            : gSnap.shares.map((item) => `
                <li class="log-item" style="align-items:center">
                  <div>
                    <strong>${escapeHtml(item.name)}</strong>${item.mine ? ' <span class="sync-tag ok">Minha</span>' : ''}<br>
                    <span style="color:var(--dim)">${item.count} ${item.count === 1 ? 'faixa' : 'faixas'} · ordem e repetições preservadas</span>
                  </div>
                  <div class="action-row">
                    <button type="button" class="btn btn-sm btn-primary" data-share-open="${escapeHtml(item.id)}" ${this.groupShareBusy ? 'disabled' : ''}>Consultar</button>
                    ${item.canRemove
                      ? `<button type="button" class="btn btn-sm btn-danger" data-share-remove="${escapeHtml(item.id)}" ${this.groupShareBusy ? 'disabled' : ''}>Retirar</button>`
                      : ''}
                  </div>
                </li>
              `).join('')}
        </ul>
      </div>
    `;
  }

  _buildShareDraftCardHtml(group) {
    if (!this.shareDraft) {
      return `
        <div class="connect-card">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
            <h3>3. Publicar fila revisada em "${escapeHtml(group.name)}"</h3>
            <span class="sync-tag">Apenas metadados revisados</span>
          </div>
          <p class="sync-note">
            Carregue uma cópia revisável da fila atual (${this.queue.queue.length} ocorrência(s), preservando repetições A, B, A). Você revisa título, artista e álbum antes de confirmar o envio (<code>ouvira_share_publish</code>).
          </p>
          <div class="action-row">
            <button type="button" class="btn btn-primary btn-sm" id="btn-share-prepare-draft" ${(!this.queue.queue.length || this.groupShareBusy) ? 'disabled' : ''}>
              Preparar revisão da fila atual (${this.queue.queue.length})
            </button>
          </div>
        </div>
      `;
    }

    const nameCheck = validateShareName(this.shareDraft.name);
    const bodyCheck = validateShareBody({ items: this.shareDraft.items }, { allowExtraKeys: false });
    const draftErrors = [
      ...(nameCheck.error ? [nameCheck.error] : []),
      ...bodyCheck.errors,
    ];
    const draftValid = nameCheck.ok && bodyCheck.ok;
    const canPublish = draftValid && this.shareDraft.confirmed && !this.groupShareBusy;

    return `
      <div class="connect-card" style="border-color:var(--line-strong)">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
          <h3>3. Revisar metadados antes de publicar em "${escapeHtml(group.name)}"</h3>
          <span id="share-draft-status" class="status-pill ${draftValid ? 'ok' : 'warn'}">
            <span class="dot"></span>
            <span id="share-draft-status-text">${draftValid ? `${bodyCheck.body.items.length} item(ns) · ${bodyCheck.byteLength} B / ${SHARE_MAX_BODY_BYTES} B` : 'Revisão pendente'}</span>
          </span>
        </div>
        <p class="sync-note">
          Confira cada linha abaixo. Artista e álbum podem ficar vazios; título é obrigatório. Links, e-mails, caminhos, IDs de arquivo e tokens são bloqueados. Nunca sobrescreve publicações anteriores.
        </p>

        <div class="field-row">
          <input id="share-draft-name" class="text-input" type="text" maxlength="${SHARE_MAX_NAME_LEN}"
                 placeholder="Nome da seleção (1 a ${SHARE_MAX_NAME_LEN} caracteres)"
                 value="${escapeHtml(this.shareDraft.name)}">
          <button type="button" class="btn btn-sm" id="btn-share-reload-draft" ${(!this.queue.queue.length || this.groupShareBusy) ? 'disabled' : ''}>Recarregar da fila</button>
          <button type="button" class="btn btn-sm" id="btn-share-cancel-draft" ${this.groupShareBusy ? 'disabled' : ''}>Fechar revisão</button>
        </div>

        <div id="share-draft-errors" class="mono-box" style="color:var(--danger)" ${draftErrors.length > 0 ? '' : 'hidden'}>
          ${draftErrors.slice(0, 4).map((err) => `<div>${escapeHtml(err)}</div>`).join('')}
        </div>

        <ul class="sync-match-list">
          ${this.shareDraft.items.map((item, idx) => `
            <li class="sync-match-row" style="flex-direction:column;align-items:stretch;gap:6px">
              <div style="display:flex;justify-content:space-between;align-items:center;gap:8px">
                <strong>#${idx + 1} · Duração: ${millisText(item.durationMs)}</strong>
                <button type="button" class="btn btn-sm btn-danger" data-draft-remove="${idx}" ${this.groupShareBusy ? 'disabled' : ''}>Remover da seleção</button>
              </div>
              <div class="field-row">
                <input class="text-input" type="text" maxlength="200" placeholder="Título (obrigatório)"
                       value="${escapeHtml(item.title)}" data-draft-field="title" data-draft-idx="${idx}">
                <input class="text-input" type="text" maxlength="200" placeholder="Artista (opcional)"
                       value="${escapeHtml(item.artist)}" data-draft-field="artist" data-draft-idx="${idx}">
                <input class="text-input" type="text" maxlength="200" placeholder="Álbum (opcional)"
                       value="${escapeHtml(item.album)}" data-draft-field="album" data-draft-idx="${idx}">
              </div>
            </li>
          `).join('')}
        </ul>

        <label style="display:flex;align-items:flex-start;gap:8px;font-size:13px;cursor:pointer">
          <input type="checkbox" id="share-confirm-publish" ${this.shareDraft.confirmed ? 'checked' : ''} style="margin-top:3px">
          <span>Confirmo que revisei os metadados acima e desejo publicar apenas título, artista, álbum e duração neste grupo (sem áudio, links, caminhos, IDs ou tokens).</span>
        </label>

        <div class="action-row">
          <button type="button" class="btn btn-primary" id="btn-share-publish" ${canPublish ? '' : 'disabled'}>
            Confirmar e publicar seleção no grupo
          </button>
        </div>
      </div>
    `;
  }

  _buildSharePreviewCardHtml(activeShare, plan) {
    return `
      <div class="connect-card" style="border-color:var(--line-strong)">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap">
          <div>
            <h3>Prévia de correspondência local: "${escapeHtml(plan.name)}"</h3>
            <p class="sync-note">
              ${plan.matchedCount} encontrada(s) · ${plan.ambiguousCount} dúvida(s) · ${plan.missingCount} indisponível(is) · ${plan.totalCount} ocorrência(s) (ordem e repetições preservadas)
            </p>
          </div>
          <span class="status-pill ${plan.canApply ? 'ok' : 'warn'}">
            <span class="dot"></span>
            <span>${plan.canApply ? 'Pronta para revalidar e confirmar' : 'Fila atual protegida'}</span>
          </span>
        </div>

        ${!plan.canApply ? `
          <div class="banner warn">
            <div>
              <strong>Substituição da fila bloqueada por segurança</strong>
              <span>Faltam correspondências ou há ambiguidade na biblioteca local autorizada. Carregue suas próprias pastas locais, Drive, Dropbox, OneDrive ou NAS pelo seletor do SO e resolva as dúvidas antes de confirmar.</span>
            </div>
            <div class="action-row">
              <button type="button" class="btn btn-sm" id="btn-share-preview-open-folder">Abrir pasta / NAS</button>
              <button type="button" class="btn btn-sm" id="btn-share-preview-open-files">Abrir arquivos</button>
            </div>
          </div>
        ` : `
          <p class="sync-note">
            Todas as faixas foram correspondidas na sua fonte de áudio local autorizada. Ao confirmar, o Ouvira revalida o acesso no servidor (<code>ouvira_share_get</code>), salva a fila atual nas sessões anteriores e aplica esta seleção.
          </p>
        `}

        <ul class="sync-match-list">
          ${plan.entries.map((entry) => {
            const statusTag = entry.status === 'matched'
              ? '<span class="sync-tag ok">Encontrada</span>'
              : entry.status === 'ambiguous'
                ? '<span class="sync-tag warn">Dúvida</span>'
                : '<span class="sync-tag danger">Indisponível</span>';
            const resolverHtml = entry.status === 'ambiguous'
              ? `
                <select class="select-input" style="max-width:260px;min-height:34px;font-size:12px" data-share-resolve-idx="${entry.index}">
                  <option value="">Escolher faixa local autorizada…</option>
                  ${entry.candidates.map((cand) => `
                    <option value="${escapeHtml(cand.recordingId)}">
                      ${escapeHtml(cand.title)} — ${escapeHtml(cand.artist)} (${millisText(cand.durationMs)})
                    </option>
                  `).join('')}
                </select>
              `
              : '';
            return `
              <li class="sync-match-row">
                <div style="min-width:0;flex:1">
                  <div><strong>#${entry.index + 1} ${escapeHtml(entry.remoteItem.title)}</strong></div>
                  <div style="font-size:12px;color:var(--dim)">
                    Seleção: ${escapeHtml(entry.remoteItem.artist || 'Sem artista')} · ${escapeHtml(entry.remoteItem.album || 'Sem álbum')} · ${millisText(entry.remoteItem.durationMs)}
                  </div>
                  <div style="font-size:12px;color:var(--dim)">
                    ${entry.matchedTrack
                      ? `Local autorizada: ${escapeHtml(entry.matchedTrack.title)} — ${escapeHtml(entry.matchedTrack.artist)}`
                      : escapeHtml(entry.reason)}
                  </div>
                </div>
                <div class="action-row">
                  ${resolverHtml}
                  ${statusTag}
                </div>
              </li>
            `;
          }).join('')}
        </ul>

        <div class="action-row">
          <button type="button" class="btn btn-primary" id="btn-share-confirm-apply" ${(plan.canApply && !this.groupShareBusy) ? '' : 'disabled'}>
            Confirmar, revalidar no servidor e aplicar fila
          </button>
          ${activeShare.canRemove
            ? `<button type="button" class="btn btn-danger" id="btn-share-preview-remove" ${this.groupShareBusy ? 'disabled' : ''}>Retirar publicação do grupo</button>`
            : ''}
          <button type="button" class="btn" id="btn-share-close-preview" ${this.groupShareBusy ? 'disabled' : ''}>Fechar prévia</button>
        </div>
      </div>
    `;
  }

  _bindGroupsEvents(gSnap, activeShare, sharePlan) {
    document.getElementById('btn-groups-load')?.addEventListener('click', async () => {
      await this._runGroupShareAction(async () => {
        const res = await this.groupShare.listGroups();
        this.toast(`${res.groups.length} grupo(s) carregado(s) em memória.`);
      });
    });

    this.el.viewContent.querySelectorAll('[data-group-select]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const groupId = btn.dataset.groupSelect;
        this.sharePreviewResolutions = {};
        await this._runGroupShareAction(async () => {
          const res = await this.groupShare.listShares(groupId);
          this.toast(`${res.items.length} seleção(ões) encontrada(s) no grupo.`);
        });
      });
    });

    document.getElementById('btn-group-shares-refresh')?.addEventListener('click', async () => {
      if (!gSnap.selectedGroupId) return;
      await this._runGroupShareAction(async () => {
        const res = await this.groupShare.listShares(gSnap.selectedGroupId);
        this.toast(`${res.items.length} seleção(ões) atualizada(s).`);
      });
    });

    this.el.viewContent.querySelectorAll('[data-share-open]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        if (!gSnap.selectedGroupId) return;
        const shareId = btn.dataset.shareOpen;
        this.sharePreviewResolutions = {};
        await this._runGroupShareAction(async () => {
          const res = await this.groupShare.getShare(gSnap.selectedGroupId, shareId);
          this.toast(`Seleção "${res.name}" carregada para pré-visualização.`);
        });
      });
    });

    const handleRemoveShare = async (groupId, shareId, label) => {
      const ok = window.confirm(
        `Retirar a publicação "${label || 'selecionada'}" do grupo? Apenas a publicação será removida; seus arquivos locais e sua fila não serão alterados.`,
      );
      if (!ok) return;
      await this._runGroupShareAction(async () => {
        await this.groupShare.removeShare(groupId, shareId, { confirmed: true });
        this.sharePreviewResolutions = {};
        this.toast('Publicação retirada do grupo. Seus arquivos locais foram preservados.');
      });
    };

    this.el.viewContent.querySelectorAll('[data-share-remove]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        if (!gSnap.selectedGroupId) return;
        const shareId = btn.dataset.shareRemove;
        const item = gSnap.shares.find((s) => s.id === shareId);
        await handleRemoveShare(gSnap.selectedGroupId, shareId, item?.name);
      });
    });

    document.getElementById('btn-share-prepare-draft')?.addEventListener('click', () => {
      this._prepareShareDraftFromQueue();
      this.renderView();
    });

    document.getElementById('btn-share-reload-draft')?.addEventListener('click', () => {
      this._prepareShareDraftFromQueue();
      this.renderView();
    });

    document.getElementById('btn-share-cancel-draft')?.addEventListener('click', () => {
      this.shareDraft = null;
      this.renderView();
    });

    document.getElementById('share-draft-name')?.addEventListener('input', (e) => {
      if (!this.shareDraft) return;
      this.shareDraft.name = e.target.value;
      this.shareDraft.confirmed = false;
      this._refreshShareDraftValidityControls();
    });

    this.el.viewContent.querySelectorAll('[data-draft-field]').forEach((input) => {
      input.addEventListener('input', () => {
        if (!this.shareDraft) return;
        const idx = Number(input.dataset.draftIdx);
        const field = input.dataset.draftField;
        if (this.shareDraft.items[idx] && ['title', 'artist', 'album'].includes(field)) {
          this.shareDraft.items[idx][field] = input.value;
          this.shareDraft.confirmed = false;
          this._refreshShareDraftValidityControls();
        }
      });
    });

    this.el.viewContent.querySelectorAll('[data-draft-remove]').forEach((btn) => {
      btn.addEventListener('click', () => {
        if (!this.shareDraft) return;
        const idx = Number(btn.dataset.draftRemove);
        this.shareDraft.items.splice(idx, 1);
        this.shareDraft.confirmed = false;
        this.renderView();
      });
    });

    document.getElementById('share-confirm-publish')?.addEventListener('change', (e) => {
      if (!this.shareDraft) return;
      this.shareDraft.confirmed = Boolean(e.target.checked);
      this._refreshShareDraftValidityControls();
    });

    document.getElementById('btn-share-publish')?.addEventListener('click', async () => {
      if (!gSnap.selectedGroupId || !this.shareDraft) return;
      await this._runGroupShareAction(async () => {
        const res = await this.groupShare.publishShare({
          groupId: gSnap.selectedGroupId,
          name: this.shareDraft.name,
          body: { items: this.shareDraft.items },
          confirmed: this.shareDraft.confirmed === true,
        });
        this.shareDraft = null;
        await this.groupShare.listShares(gSnap.selectedGroupId).catch(() => {});
        this.toast(`Seleção "${res.name}" publicada no grupo (${res.count} faixa(s)).`);
      });
    });

    document.getElementById('btn-share-preview-open-folder')?.addEventListener('click', () => this.pickFolder());
    document.getElementById('btn-share-preview-open-files')?.addEventListener('click', () => this.el.filePicker.click());

    this.el.viewContent.querySelectorAll('[data-share-resolve-idx]').forEach((sel) => {
      sel.addEventListener('change', () => {
        const idx = sel.dataset.shareResolveIdx;
        if (sel.value) {
          this.sharePreviewResolutions[idx] = sel.value;
        } else {
          delete this.sharePreviewResolutions[idx];
        }
        this.renderView();
      });
    });

    document.getElementById('btn-share-confirm-apply')?.addEventListener('click', async () => {
      if (!activeShare || !sharePlan || !sharePlan.canApply) return;
      await this._runGroupShareAction(async () => {
        const applied = await this.groupShare.confirmAndApplyShareSelection({
          groupId: activeShare.groupId,
          shareId: activeShare.id,
          expectedDigest: activeShare.digest,
          queueEngine: this.queue,
          localLibrary: this.library,
          resolutions: this.sharePreviewResolutions,
          confirmed: true,
          trackToQueueItem: (track) => this.trackToQueueItem(track),
          isTrackAuthorized: isTrackLocallyAuthorized,
        });
        if (!applied.ok) {
          this.toast(applied.message || 'Não foi possível aplicar a seleção.');
          return;
        }
        this.groupShare.clearActiveShare();
        this.sharePreviewResolutions = {};
        await this.loadCurrentTrack({ autoplay: false, startPositionMs: 0 });
        this.persistCheckpoint(true);
        this.renderAll();
        this.pushConnectState(true);
        this.toast(`Seleção "${applied.share.name}" revalidada e aplicada (${applied.appliedCount} ocorrência(s)).`);
      });
    });

    document.getElementById('btn-share-preview-remove')?.addEventListener('click', async () => {
      if (!activeShare) return;
      await handleRemoveShare(activeShare.groupId, activeShare.id, activeShare.name);
    });

    document.getElementById('btn-share-close-preview')?.addEventListener('click', () => {
      this.groupShare.clearActiveShare();
      this.sharePreviewResolutions = {};
      this.renderView();
    });
  }

  _refreshShareDraftValidityControls() {
    if (!this.shareDraft) return;
    const nameCheck = validateShareName(this.shareDraft.name);
    const bodyCheck = validateShareBody({ items: this.shareDraft.items }, { allowExtraKeys: false });
    const draftErrors = [
      ...(nameCheck.error ? [nameCheck.error] : []),
      ...bodyCheck.errors,
    ];
    const draftValid = nameCheck.ok && bodyCheck.ok;

    const checkbox = document.getElementById('share-confirm-publish');
    if (checkbox) checkbox.checked = Boolean(this.shareDraft.confirmed);
    const btn = document.getElementById('btn-share-publish');
    if (btn) {
      btn.disabled = !(draftValid && this.shareDraft.confirmed && !this.groupShareBusy);
    }
    const statusPill = document.getElementById('share-draft-status');
    const statusText = document.getElementById('share-draft-status-text');
    if (statusPill && statusText) {
      statusPill.className = `status-pill ${draftValid ? 'ok' : 'warn'}`;
      statusText.textContent = draftValid
        ? `${bodyCheck.body.items.length} item(ns) · ${bodyCheck.byteLength} B / ${SHARE_MAX_BODY_BYTES} B`
        : 'Revisão pendente';
    }
    const errBox = document.getElementById('share-draft-errors');
    if (errBox) {
      errBox.hidden = draftErrors.length === 0;
      errBox.innerHTML = draftErrors.slice(0, 4).map((err) => `<div>${escapeHtml(err)}</div>`).join('');
    }
  }

  async _runGroupShareAction(fn) {
    if (this.groupShareBusy) return;
    this.groupShareBusy = true;
    if (this.activeView === 'groups') this.renderView();
    try {
      await fn();
    } catch (err) {
      this.toast(formatShareErrorPt(err));
    } finally {
      this.groupShareBusy = false;
      if (this.activeView === 'groups') this.renderView();
    }
  }

  // ===== Minha escuta e Replay local (Ouvira 0.2.5) =====

  _trendTagClass(trend) {
    if (trend === 'up' || trend === 'new') return 'ok';
    if (trend === 'down') return 'warn';
    return '';
  }

  renderListeningView() {
    const report = this.listening.buildReport({
      period: this.listeningPeriod,
      library: this.library,
      favorites: this.favorites,
    });
    const status = this.listening.getStatusSnapshot();

    this.el.viewTitle.textContent = 'Minha escuta e Replay';
    this.el.viewMeta.textContent = `${report.scope.label} · ${report.enabled ? 'Medição local ativa' : 'Opt-in desativado por padrão'} · 100% neste navegador (piloto ${WEB_VERSION})`;

    const periodButtonsHtml = [
      { id: '7d', label: 'Últimos 7 dias' },
      { id: '30d', label: 'Últimos 30 dias' },
      { id: 'year', label: 'Último ano' },
    ].map((p) => `
      <button type="button"
              role="tab"
              aria-selected="${String(report.period === p.id)}"
              data-listening-period="${p.id}">
        ${escapeHtml(p.label)}
      </button>
    `).join('');

    const clearConfirmHtml = this.listeningClearConfirmOpen ? `
      <div id="listening-clear-confirm" class="confirm-box" role="alertdialog" aria-label="Confirmar exclusão de Minha escuta">
        <strong>Apagar estatísticas de ${escapeHtml(report.scope.label)}?</strong>
        <p class="sync-note" style="color:var(--text)">
          Esta ação remove definitivamente todo o tempo ouvido e o Replay local gravados para <strong>${escapeHtml(report.scope.label)}</strong>. Outros perfis e o modo visitante permanecem intactos.
        </p>
        <div class="action-row">
          <button type="button" class="btn btn-danger btn-sm" id="btn-listening-confirm-clear">Confirmar e apagar dados</button>
          <button type="button" class="btn btn-sm" id="btn-listening-cancel-clear">Cancelar</button>
        </div>
      </div>
    ` : '';

    const privacyCardHtml = `
      <div class="connect-card">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
          <h3>Privacidade e controle local</h3>
          <span class="status-pill ${report.enabled ? 'ok' : ''}">
            <span class="dot"></span>
            <span>${report.enabled ? 'Medição ativa neste escopo' : 'Desativada por padrão'}</span>
          </span>
        </div>
        <div class="optin-row">
          <div style="flex:1;min-width:220px">
            <strong>Escopo isolado: ${escapeHtml(report.scope.label)}</strong>
            <p class="sync-note" style="margin-top:3px">
              Armazenamento 100% local neste navegador, sem envio a terceiros e sem gravar caminhos de arquivo ou tokens. Cada perfil e o modo visitante ficam isolados em trocas, login e logout.
            </p>
          </div>
          <button type="button"
                  id="btn-listening-toggle-optin"
                  class="optin-switch"
                  role="switch"
                  aria-checked="${String(report.enabled)}"
                  aria-label="Ativar ou desativar medição local de Minha escuta">
            <span class="switch-dot" aria-hidden="true"></span>
            <span>${report.enabled ? 'Minha escuta ligada' : 'Ativar Minha escuta'}</span>
          </button>
        </div>
        <p class="sync-note">
          A medição considera somente reprodução real de áudio: pausas, avanços de faixa, seek na barra e travamentos de buffer são ignorados automaticamente.
        </p>
        <div class="action-row" style="justify-content:space-between">
          <span class="sync-tag">${status.trackingActive ? 'Contando reprodução ativa agora' : 'Aguardando reprodução ativa'}</span>
          <button type="button"
                  class="btn btn-danger btn-sm"
                  id="btn-listening-request-clear"
                  ${status.hasData ? '' : 'disabled'}>
            Apagar dados de ${escapeHtml(report.scope.label)}
          </button>
        </div>
        ${clearConfirmHtml}
      </div>
    `;

    // Série temporal acessível (barras proporcionais ao maior dia/mês do período)
    const maxBarMs = report.series.reduce((acc, item) => Math.max(acc, item.listenedMs), 0);
    const showEvery = report.period === '30d' ? 5 : 1;
    const barsHtml = report.series.map((item, idx) => {
      const pct = maxBarMs > 0 ? Math.max(item.listenedMs > 0 ? 8 : 0, Math.round((item.listenedMs / maxBarMs) * 100)) : 0;
      const showLabel = idx % showEvery === 0 || idx === report.series.length - 1;
      const ariaInfo = `${item.label}: ${formatDurationPt(item.listenedMs)}`;
      return `
        <div class="trend-col" title="${escapeHtml(ariaInfo)}" aria-label="${escapeHtml(ariaInfo)}">
          <div class="trend-bar-wrap">
            <div class="trend-bar-fill ${item.listenedMs > 0 ? 'has-value' : ''}" style="height:${pct}%"></div>
          </div>
          <span class="trend-col-label">${showLabel ? escapeHtml(item.label) : ''}</span>
        </div>
      `;
    }).join('');

    const replayPlayCount = report.replay.playableRecordingIds.length;
    const replayCardHtml = `
      <section class="replay-hero" aria-label="Resumo do Replay local">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap">
          <div>
            <h2 style="margin:0;font-size:21px;font-weight:800;letter-spacing:-0.03em">${escapeHtml(report.replay.headline)}</h2>
            <p class="sync-note" style="margin-top:3px">${escapeHtml(report.replay.focusExplanation)}</p>
          </div>
          <div class="action-row">
            <span class="sync-tag ${this._trendTagClass(report.summary.trend)}">${escapeHtml(report.summary.trendLabel)}</span>
            ${replayPlayCount > 0 ? `
              <button type="button" class="btn btn-primary btn-sm" id="btn-replay-play">
                Tocar Replay na fila (${replayPlayCount})
              </button>
            ` : ''}
          </div>
        </div>

        <div class="insight-kpi-grid">
          <div class="insight-kpi">
            <span class="insight-kpi-label">Tempo real ouvido</span>
            <span class="insight-kpi-value">${escapeHtml(formatDurationPt(report.summary.totalMs))}</span>
            <span class="insight-kpi-sub">${escapeHtml(report.summary.trendDescription)}</span>
          </div>
          <div class="insight-kpi">
            <span class="insight-kpi-label">Faixa nº 1</span>
            <span class="insight-kpi-value">${escapeHtml(report.replay.topTrack ? report.replay.topTrack.title : '—')}</span>
            <span class="insight-kpi-sub">${escapeHtml(report.replay.topTrack ? `${report.replay.topTrack.artist} · ${formatDurationPt(report.replay.topTrack.listenedMs)} (${report.replay.topTrack.sharePct}%)` : 'Sem faixa registrada')}</span>
          </div>
          <div class="insight-kpi">
            <span class="insight-kpi-label">Artista nº 1</span>
            <span class="insight-kpi-value">${escapeHtml(report.replay.topArtist ? report.replay.topArtist.artist : '—')}</span>
            <span class="insight-kpi-sub">${escapeHtml(report.replay.topArtist ? `${formatDurationPt(report.replay.topArtist.listenedMs)} · ${report.replay.topArtist.uniqueTracks} faixa(s)` : 'Sem artista registrado')}</span>
          </div>
          <div class="insight-kpi">
            <span class="insight-kpi-label">Ritmo · ${escapeHtml(report.replay.focusProfile)}</span>
            <span class="insight-kpi-value">${report.summary.activeDays} dia(s) ativo(s)</span>
            <span class="insight-kpi-sub">Sequência: ${report.summary.streakDays} dia(s) · ${report.summary.totalPlays} escuta(s)</span>
          </div>
        </div>
      </section>
    `;

    const trendsCardHtml = `
      <div class="connect-card">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
          <h3>Tendências · ${escapeHtml(report.periodLabel)}</h3>
          <span class="sync-tag">${report.summary.activeDays > 0 ? `Média em dia ativo: ${escapeHtml(formatDurationPt(report.summary.avgActiveDayMs))}` : 'Sem atividade no período'}</span>
        </div>
        <div class="trend-chart">
          <div class="trend-bars" role="region" aria-label="Gráfico de tempo ouvido em ${escapeHtml(report.periodLabel)}">
            ${barsHtml}
          </div>
          ${report.risingArtists.length > 0 ? `
            <div class="action-row">
              <span style="font-size:12px;font-weight:750;color:var(--dim)">Em alta:</span>
              ${report.risingArtists.slice(0, 4).map((a) => `
                <span class="sync-tag ok">${escapeHtml(a.artist)} (+${escapeHtml(formatDurationPt(a.deltaMs))})</span>
              `).join('')}
            </div>
          ` : ''}
        </div>
      </div>
    `;

    const topTracksHtml = report.topTracks.length > 0
      ? `
        <ol class="insight-rank-list">
          ${report.topTracks.map((t, idx) => `
            <li class="insight-rank-row">
              <div class="insight-rank-head">
                <div style="min-width:0;flex:1">
                  <div class="track-title">#${idx + 1} · ${escapeHtml(t.title)}</div>
                  <div class="track-sub">${escapeHtml(t.artist)} · ${escapeHtml(t.album)} · ${t.plays} escuta(s)</div>
                </div>
                <div class="action-row">
                  <span class="sync-tag ${this._trendTagClass(t.trend)}">${escapeHtml(formatDurationPt(t.listenedMs))} · ${t.sharePct}%</span>
                  ${t.inLibrary && t.recordingId ? `
                    <button type="button" class="btn btn-sm" data-listening-play="${escapeHtml(t.recordingId)}">Tocar</button>
                    <button type="button" class="btn btn-sm" data-listening-add="${escapeHtml(t.recordingId)}">+ Fila</button>
                  ` : ''}
                </div>
              </div>
              <div class="share-bar-track" aria-hidden="true">
                <div class="share-bar-fill" style="width:${Math.max(4, t.sharePct)}%"></div>
              </div>
            </li>
          `).join('')}
        </ol>
      `
      : '<p class="sync-note">Nenhuma faixa com tempo real registrado neste período ainda.</p>';

    const topArtistsHtml = report.topArtists.length > 0
      ? `
        <ol class="insight-rank-list">
          ${report.topArtists.map((a, idx) => `
            <li class="insight-rank-row">
              <div class="insight-rank-head">
                <div style="min-width:0;flex:1">
                  <div class="track-title">#${idx + 1} · ${escapeHtml(a.artist)}</div>
                  <div class="track-sub">${a.uniqueTracks} faixa(s) · ${a.plays} escuta(s) · ${escapeHtml(a.trendLabel)}</div>
                </div>
                <span class="sync-tag ${this._trendTagClass(a.trend)}">${escapeHtml(formatDurationPt(a.listenedMs))} · ${a.sharePct}%</span>
              </div>
              <div class="share-bar-track" aria-hidden="true">
                <div class="share-bar-fill" style="width:${Math.max(4, a.sharePct)}%"></div>
              </div>
            </li>
          `).join('')}
        </ol>
      `
      : '<p class="sync-note">Nenhum artista com tempo real registrado neste período ainda.</p>';

    const suggestionsHtml = report.suggestions.length > 0
      ? `
        <div class="suggestion-list">
          ${report.suggestions.map((s) => `
            <article class="suggestion-card">
              <div>
                <div class="track-title">${escapeHtml(s.title)}</div>
                <div class="track-sub">${escapeHtml(s.artist)} · ${escapeHtml(s.album)}</div>
              </div>
              <p class="suggestion-reason"><strong>Por que sugerimos:</strong> ${escapeHtml(s.reason)}</p>
              <div class="action-row">
                ${s.factors.map((f) => `<span class="sync-tag">${escapeHtml(f)}</span>`).join('')}
              </div>
              ${s.inLibrary && s.recordingId ? `
                <div class="action-row">
                  <button type="button" class="btn btn-primary btn-sm" data-listening-play="${escapeHtml(s.recordingId)}">Tocar agora</button>
                  <button type="button" class="btn btn-sm" data-listening-add="${escapeHtml(s.recordingId)}">+ Fila</button>
                </div>
              ` : '<span class="sync-note">Recarregue a pasta local para tocar esta faixa.</span>'}
            </article>
          `).join('')}
        </div>
      `
      : '<p class="sync-note">Ative Minha escuta e reproduza músicas da sua biblioteca local para receber sugestões locais explicáveis.</p>';

    this.el.viewContent.innerHTML = `
      <div class="sync-stack">
        ${privacyCardHtml}
        <div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap">
          <div class="period-pills" role="tablist" aria-label="Período de Minha escuta e Replay">
            ${periodButtonsHtml}
          </div>
          <span class="sync-note">Período selecionado: <strong>${escapeHtml(report.periodLabel)}</strong></span>
        </div>
        ${replayCardHtml}
        ${trendsCardHtml}
        <div class="connect-grid">
          <div class="connect-card">
            <h3>Faixas mais ouvidas</h3>
            ${topTracksHtml}
          </div>
          <div class="connect-card">
            <h3>Artistas mais ouvidos</h3>
            ${topArtistsHtml}
          </div>
        </div>
        <div class="connect-card">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
            <h3>Sugestões explicáveis locais</h3>
            <span class="sync-tag">Cálculo 100% local · sem terceiros</span>
          </div>
          ${suggestionsHtml}
        </div>
      </div>
    `;

    this._bindListeningEvents(report);
  }

  _bindListeningEvents(report) {
    document.getElementById('btn-listening-toggle-optin')?.addEventListener('click', () => {
      const next = !this.listening.enabled;
      const cur = this.queue.current;
      const track = cur ? (this.byRecordingId.get(cur.recordingId) || cur) : null;
      const isPlaying = this.playbackStatus === 'playing' && !this.audio.paused;
      const posMs = this.audio.currentUrl ? this.audio.positionMs : (this.queue.positionMs || 0);
      this.listening.setEnabled(next, { currentTrack: track, isPlaying, positionMs: posMs });
      this.listeningClearConfirmOpen = false;
      this.toast(next
        ? `Minha escuta local ativada para ${this.listening.scope.label}.`
        : `Minha escuta local desativada para ${this.listening.scope.label}.`);
    });

    document.getElementById('btn-listening-request-clear')?.addEventListener('click', () => {
      this.listeningClearConfirmOpen = true;
      this.renderView();
    });

    document.getElementById('btn-listening-cancel-clear')?.addEventListener('click', () => {
      this.listeningClearConfirmOpen = false;
      this.renderView();
    });

    document.getElementById('btn-listening-confirm-clear')?.addEventListener('click', () => {
      const res = this.listening.clearScopeData({ confirmed: true });
      this.listeningClearConfirmOpen = false;
      if (res.ok) {
        this.toast(`Dados de Minha escuta apagados para ${res.scope.label}.`);
      }
      this.renderView();
    });

    this.el.viewContent.querySelectorAll('[data-listening-period]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.listeningPeriod = btn.dataset.listeningPeriod;
        this.renderView();
      });
    });

    document.getElementById('btn-replay-play')?.addEventListener('click', async () => {
      const tracks = report.replay.playableRecordingIds
        .map((id) => this.byRecordingId.get(id))
        .filter(Boolean);
      if (!tracks.length) {
        this.toast('Nenhuma faixa do Replay está carregada na biblioteca atual.');
        return;
      }
      this.queue.setQueue(tracks.map((t) => this.trackToQueueItem(t)), 0, {
        saveCurrentLabel: 'Antes do Replay',
      });
      await this.loadCurrentTrack({ autoplay: true });
      this.persistCheckpoint(true);
      this.pushConnectState(true);
      this.toast(`Replay iniciado com ${tracks.length} faixa(s) locais.`);
    });

    this.el.viewContent.querySelectorAll('[data-listening-play]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const track = this.byRecordingId.get(btn.dataset.listeningPlay);
        if (!track) {
          this.toast('Recarregue a pasta local para tocar esta faixa.');
          return;
        }
        this.queue.setQueue([this.trackToQueueItem(track)], 0, {
          saveCurrentLabel: 'Antes de Minha escuta',
        });
        await this.loadCurrentTrack({ autoplay: true });
        this.persistCheckpoint(true);
        this.pushConnectState(true);
      });
    });

    this.el.viewContent.querySelectorAll('[data-listening-add]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const track = this.byRecordingId.get(btn.dataset.listeningAdd);
        if (!track) return;
        this.queue.append(this.trackToQueueItem(track));
        this.toast(`"${track.title}" adicionada à fila.`);
        this.updateBadges();
        this.persistCheckpoint(true);
        this.pushConnectState(true);
      });
    });
  }

  // ===== Integrações e Importação/Exportação de Playlists (Ouvira 0.2.6) =====

  async handleImportPlaylistFile(file) {
    const pickedScopeId = this.integrationScopeWhenPicked;
    this.integrationScopeWhenPicked = null;
    const currentScopeId = this.integrations.getScope().scopeId;
    if (pickedScopeId && pickedScopeId !== currentScopeId) {
      this.integrationNote = 'O escopo ativo mudou. Selecione o arquivo novamente no escopo atual.';
      this.renderView();
      return;
    }

    try {
      this.integrationNote = '';
      const bytes = new Uint8Array(await file.arrayBuffer());
      const doc = parseImportFile(file.name, bytes);
      this.integrationRestorePending = null;
      this.integrationPlayConfirmOpen = false;
      this.integrationDeleteConfirmId = null;

      if (doc.kind === 'csv' && doc.csv) {
        this.integrationCsv = doc.csv;
        this.integrationCsvMapping = { ...doc.csv.defaults };
        this.integrationCsvName = doc.csv.name;
        this.integrationDrafts = [];
        this.integrationSelectedId = null;
        this.integrationReviewPosition = null;
      } else {
        this.integrationCsv = null;
        this.integrationCsvMapping = null;
        const drafts = [];
        const seen = new Set();
        for (const list of doc.lists) {
          const d = list.draft();
          if (!seen.has(d.id)) {
            seen.add(d.id);
            drafts.push(d);
          }
        }
        this.integrationDrafts = drafts;
        this.integrationReviewPosition = null;
        this.integrationPendingOnly = false;
        if (drafts.length === 1) {
          this.integrationSelectedId = drafts[0].id;
          if (this.integrations.getById(drafts[0].id)) {
            this.integrationNote = 'Esta playlist já foi importada neste escopo. As associações salvas foram mantidas.';
          }
        } else {
          this.integrationSelectedId = null;
        }
      }
      this.reevaluateIntegrations({ render: false });
      this.renderView();
    } catch (err) {
      const msg = err instanceof ImportFileError
        ? err.message
        : 'Não foi possível ler este arquivo. Confira se é Spotify JSON, YouTube Takeout CSV ou M3U/M3U8 de arquivos.';
      this.integrationNote = msg;
      this.toast(msg);
      this.renderView();
    }
  }

  async handleImportBackupFile(file) {
    const pickedScopeId = this.integrationScopeWhenPicked;
    this.integrationScopeWhenPicked = null;
    const currentScopeId = this.integrations.getScope().scopeId;
    if (pickedScopeId && pickedScopeId !== currentScopeId) {
      this.integrationNote = 'O escopo ativo mudou. Escolha o backup novamente no escopo atual.';
      this.renderView();
      return;
    }

    try {
      this.integrationNote = '';
      const bytes = new Uint8Array(await file.arrayBuffer());
      const parsed = readImportBackup(bytes);
      this.integrationRestorePending = parsed;
      this.integrationSelectedId = null;
      this.integrationReviewPosition = null;
      this.integrationCsv = null;
      this.integrationDrafts = [];
      this.renderView();
    } catch (err) {
      const msg = err instanceof ImportFileError
        ? err.message
        : 'Este arquivo não é um backup compatível do Ouvira.';
      this.integrationNote = msg;
      this.toast(msg);
      this.renderView();
    }
  }

  exportIntegrationsBackupFile() {
    try {
      const json = this.integrations.exportBackup();
      const blob = new Blob([json], { type: 'application/json;charset=utf-8' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = 'Ouvira-playlists.json';
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
      this.integrationNote = 'Backup Ouvira JSON v1 exportado sem caminhos locais nem segredos.';
      this.toast('Backup de playlists exportado (Ouvira JSON v1).');
      this.renderView();
    } catch (err) {
      const msg = err instanceof ImportFileError ? err.message : 'Não foi possível exportar o backup.';
      this.integrationNote = msg;
      this.toast(msg);
      this.renderView();
    }
  }

  _getSelectedIntegrationPlaylist() {
    if (!this.integrationSelectedId) return { playlist: null, saved: false };
    const saved = this.integrations.getById(this.integrationSelectedId);
    if (saved) return { playlist: saved, saved: true };
    const draft = this.integrationDrafts.find((d) => d.id === this.integrationSelectedId) || null;
    return { playlist: draft, saved: false };
  }

  _applyIntegrationChoice(position, songOrNull) {
    const { playlist, saved } = this._getSelectedIntegrationPlaylist();
    if (!playlist) return;
    const choice = songOrNull ? songAsImportChoice(songOrNull) : null;
    const scopeId = this.integrations.getScope().scopeId;
    try {
      if (saved) {
        this.integrations.choose(playlist.id, position, choice, { expectedScopeId: scopeId });
      } else {
        this.integrationDrafts = this.integrationDrafts.map((item) => {
          if (item.id !== playlist.id) return item;
          return {
            ...item,
            entries: item.entries.map((entry, idx) => (idx === position ? { ...entry, choice } : entry)),
          };
        });
      }
      this.integrationReviewPosition = null;
      this.integrationReviewQuery = '';
      this.integrationPlayConfirmOpen = false;
      this.integrationNote = songOrNull
        ? `Ocorrência #${position + 1} associada manualmente a "${songOrNull.title}".`
        : `Ocorrência #${position + 1} voltou para correspondência automática.`;
      if (saved && this.offlineDownloads.isPlaylistAlwaysOffline(playlist.id)) {
        this.reevaluateAlwaysOffline({ render: false });
      }
      this.renderView();
    } catch (err) {
      const msg = err instanceof ImportFileError ? err.message : 'Não foi possível atualizar a associação.';
      this.integrationNote = msg;
      this.toast(msg);
      this.renderView();
    }
  }

  renderIntegrationsView() {
    const scope = this.integrations.getScope();
    const savedLists = this.integrations.list();
    const matcher = this.integrationMatcher || new ImportMatcher(this.library);
    const { playlist: selected, saved: isSelectedSaved } = this._getSelectedIntegrationPlaylist();

    this.el.viewTitle.textContent = 'Integrações';
    this.el.viewMeta.textContent = `${scope.label} · ${savedLists.length} playlist(s) salva(s) · 100% local neste navegador (piloto ${WEB_VERSION})`;

    const noteHtml = this.integrationNote
      ? `<div class="banner"><div><strong>Aviso das Integrações</strong><span>${escapeHtml(this.integrationNote)}</span></div></div>`
      : '';

    // 1) Revisão e associação manual por ocorrência
    if (selected && this.integrationReviewPosition !== null && selected.entries[this.integrationReviewPosition]) {
      const pos = this.integrationReviewPosition;
      const entry = selected.entries[pos];
      const match = matcher.match(entry);
      const trackMeta = [entry.track.artist, entry.track.album, entry.track.reference, entry.track.fileName]
        .filter(Boolean)
        .join(' · ');

      this.el.viewContent.innerHTML = `
        <div class="integration-stack">
          ${noteHtml}
          <div class="connect-card">
            <div class="integration-toolbar">
              <div>
                <h3>Associar ocorrência #${pos + 1} de ${selected.entries.length}</h3>
                <div class="integration-entry-title">${escapeHtml(trackDisplayLabel(entry.track))}</div>
                <div class="integration-entry-sub">${escapeHtml(trackMeta || 'Sem metadados adicionais')}</div>
              </div>
              <button type="button" class="btn btn-sm" id="btn-integration-review-back">← Voltar para a playlist</button>
            </div>
            <p class="sync-note">
              Esta associação vale apenas para a ocorrência <strong>#${pos + 1}</strong> (preserva repetições A, B, A e versões diferentes).
              ${match.song ? ` Associação atual: <strong>${escapeHtml(match.song.title)}</strong> · ${escapeHtml(match.song.artist)}.` : ' Nenhuma faixa associada ainda.'}
            </p>
            <div class="action-row">
              ${entry.choice ? '<button type="button" class="btn btn-sm" id="btn-integration-clear-choice">Voltar à busca automática</button>' : ''}
              <button type="button" class="btn btn-sm" id="btn-integration-review-open-files">Abrir mais músicas</button>
            </div>
            <div class="search-wrap" style="margin-top:4px">
              <svg class="search-icon" width="18" height="18"><use href="#ic-search"/></svg>
              <input id="integration-review-search" class="search-input" type="search" autocomplete="off"
                     value="${escapeHtml(this.integrationReviewQuery)}"
                     placeholder="Buscar na biblioteca local por título, artista, álbum ou pasta (ignora acentos)">
            </div>
            <div id="integration-review-results"></div>
          </div>
        </div>
      `;

      const renderCandidates = () => {
        const box = document.getElementById('integration-review-results');
        if (!box) return;
        const query = this.integrationReviewQuery.trim();
        const candidates = (!query && match.suggestions.length > 0)
          ? match.suggestions
          : matcher.search(query);
        if (!candidates.length) {
          box.innerHTML = '<div class="panel empty-state"><h3>Nenhuma faixa encontrada na biblioteca</h3><p>Tente outro termo sem acentos ou abra mais arquivos locais para reavaliar.</p></div>';
          return;
        }
        box.innerHTML = `
          <ul class="integration-entry-list">
            ${candidates.map((song) => `
              <li class="integration-entry-row">
                <div class="integration-entry-main">
                  <div class="integration-entry-title">${escapeHtml(song.title)}</div>
                  <div class="integration-entry-sub">${escapeHtml(song.artist)} · ${escapeHtml(song.album)}${song.durationMs ? ` · ${escapeHtml(millisText(song.durationMs))}` : ''}</div>
                </div>
                <div class="integration-entry-actions">
                  <button type="button" class="btn btn-sm" data-audition-rec="${escapeHtml(song.recordingId)}">Ouvir</button>
                  <button type="button" class="btn btn-primary btn-sm" data-choose-rec="${escapeHtml(song.recordingId)}">Associar</button>
                </div>
              </li>
            `).join('')}
          </ul>
        `;

        box.querySelectorAll('[data-choose-rec]').forEach((btn) => {
          btn.addEventListener('click', () => {
            const song = this.byRecordingId.get(btn.dataset.chooseRec);
            if (song) this._applyIntegrationChoice(pos, song);
          });
        });
        box.querySelectorAll('[data-audition-rec]').forEach((btn) => {
          btn.addEventListener('click', async () => {
            const song = this.byRecordingId.get(btn.dataset.auditionRec);
            if (!song) return;
            this.queue.setQueue([this.trackToQueueItem(song)], 0, {
              saveCurrentLabel: this.queue.queue.length > 0 ? 'Antes da prévia de associação' : null,
            });
            await this.loadCurrentTrack({ autoplay: true });
            this.persistCheckpoint(true);
            this.pushConnectState(true);
            this.toast(`Prévia: "${song.title}" (fila anterior preservada em Sessões e retomada).`);
          });
        });
      };

      renderCandidates();

      document.getElementById('btn-integration-review-back')?.addEventListener('click', () => {
        this.integrationReviewPosition = null;
        this.integrationReviewQuery = '';
        this.renderView();
      });
      document.getElementById('btn-integration-clear-choice')?.addEventListener('click', () => {
        this._applyIntegrationChoice(pos, null);
      });
      document.getElementById('btn-integration-review-open-files')?.addEventListener('click', () => {
        this.el.filePicker.click();
      });
      document.getElementById('integration-review-search')?.addEventListener('input', (e) => {
        this.integrationReviewQuery = e.target.value;
        renderCandidates();
      });
      return;
    }

    // 2) Mapeamento de colunas YouTube Takeout CSV
    if (this.integrationCsv) {
      const csv = this.integrationCsv;
      const mapping = this.integrationCsvMapping || { ...csv.defaults };
      const samples = csv.sampleRows(3);
      const identifiable = mapping.title >= 0 || mapping.videoId >= 0;

      this.el.viewContent.innerHTML = `
        <div class="integration-stack">
          ${noteHtml}
          <div class="connect-card">
            <div class="integration-toolbar">
              <div>
                <h3>Mapear colunas do CSV (YouTube Takeout)</h3>
                <p class="sync-note">${csv.rowCount} linha(s) detectadas · Escolha a coluna de Título ou ID do vídeo antes de gerar a prévia.</p>
              </div>
              <button type="button" class="btn btn-sm" id="btn-integration-csv-cancel">Cancelar</button>
            </div>
            <div class="integration-field">
              <label for="integration-csv-name">Nome da playlist</label>
              <input id="integration-csv-name" class="text-input" type="text" value="${escapeHtml(this.integrationCsvName || csv.name)}">
            </div>
            <div class="integration-grid">
              ${CSV_FIELDS.map((field) => `
                <div class="integration-field">
                  <label for="csv-map-${field.key}">${escapeHtml(field.label)}</label>
                  <select id="csv-map-${field.key}" class="select-input" data-csv-field="${field.key}">
                    <option value="-1" ${mapping[field.key] < 0 ? 'selected' : ''}>Ignorar</option>
                    ${csv.columns.map((col, idx) => `
                      <option value="${idx}" ${mapping[field.key] === idx ? 'selected' : ''}>${escapeHtml(col || `Coluna ${idx + 1}`)}</option>
                    `).join('')}
                  </select>
                </div>
              `).join('')}
            </div>
            ${samples.length ? `
              <div>
                <div class="insight-kpi-label" style="margin-bottom:6px">Amostra das primeiras linhas</div>
                <table class="integration-sample-table">
                  <thead>
                    <tr>${csv.columns.map((c) => `<th>${escapeHtml(c)}</th>`).join('')}</tr>
                  </thead>
                  <tbody>
                    ${samples.map((row) => `<tr>${csv.columns.map((_, idx) => `<td>${escapeHtml(row[idx] || '')}</td>`).join('')}</tr>`).join('')}
                  </tbody>
                </table>
              </div>
            ` : ''}
            <div class="action-row">
              <button type="button" class="btn btn-primary" id="btn-integration-csv-preview" ${identifiable ? '' : 'disabled'}>Ver prévia da importação</button>
            </div>
          </div>
        </div>
      `;

      document.getElementById('integration-csv-name')?.addEventListener('input', (e) => {
        this.integrationCsvName = e.target.value;
      });
      this.el.viewContent.querySelectorAll('[data-csv-field]').forEach((sel) => {
        sel.addEventListener('change', () => {
          this.integrationCsvMapping = {
            ...mapping,
            [sel.dataset.csvField]: Number(sel.value),
          };
          this.renderView();
        });
      });
      document.getElementById('btn-integration-csv-cancel')?.addEventListener('click', () => {
        this.integrationCsv = null;
        this.integrationCsvMapping = null;
        this.integrationCsvName = '';
        this.renderView();
      });
      document.getElementById('btn-integration-csv-preview')?.addEventListener('click', () => {
        try {
          const built = csv.buildPlaylist(this.integrationCsvMapping || mapping, this.integrationCsvName);
          const draft = built.draft();
          this.integrationCsv = null;
          this.integrationCsvMapping = null;
          this.integrationCsvName = '';
          this.integrationDrafts = [draft];
          this.integrationSelectedId = draft.id;
          this.integrationPendingOnly = false;
          this.integrationNote = this.integrations.getById(draft.id)
            ? 'Esta playlist já foi importada neste escopo. As associações salvas foram mantidas.'
            : 'Prévia do CSV pronta. Revise as correspondências e confirme para salvar.';
          this.renderView();
        } catch (err) {
          this.integrationNote = err instanceof ImportFileError ? err.message : 'Confira o mapeamento de colunas.';
          this.renderView();
        }
      });
      return;
    }

    // 3) Detalhe / prévia de uma playlist selecionada
    if (selected) {
      const matches = matcher.matchAll(selected.entries);
      const plan = planImportedPlaylistPlayback(selected, matches, this.byRecordingId);
      const pendingCount = selected.entries.length - plan.foundCount;
      const filteredRows = filterPlaylistEntries(selected, matches, this.searchQuery, {
        pendingOnly: this.integrationPendingOnly,
      });
      const deleteConfirmOpen = this.integrationDeleteConfirmId === selected.id;

      const statusMeta = (m) => {
        if (m.kind === ImportMatchKind.FOUND) {
          return { cls: 'found', label: 'Encontrada', detail: `${m.song.title} · ${m.song.artist}` };
        }
        if (m.kind === ImportMatchKind.REVIEW) {
          return { cls: 'review', label: 'Revisar versão', detail: `${m.suggestions.length} candidata(s) — toque para associar sem confundir versões` };
        }
        if (m.kind === ImportMatchKind.UNAVAILABLE) {
          return { cls: 'unavailable', label: 'Indisponível', detail: 'Abra os arquivos locais ou associe outra faixa' };
        }
        return { cls: 'missing', label: 'Pendente', detail: 'Ausente na biblioteca atual — toque para buscar' };
      };

      const playConfirmHtml = this.integrationPlayConfirmOpen ? `
        <div id="integration-play-confirm" class="integration-confirm-box" role="alertdialog" aria-label="Confirmar reprodução de correspondências válidas">
          <strong>Confirmar reprodução de ${plan.foundCount} correspondência(s) válida(s)?</strong>
          <p class="sync-note">
            A ordem e as repetições (A, B, A) das faixas encontradas serão mantidas.
            ${plan.skippedCount > 0 ? `${plan.skippedCount} pendência(s)/ausente(s) serão ignoradas na fila, mas permanecem preservadas na playlist.` : 'Todas as ocorrências possuem correspondência válida.'}
            ${this.queue.queue.length > 0 ? ' Sua fila anterior será preservada em Sessões e retomada.' : ''}
          </p>
          <div class="action-row">
            <button type="button" class="btn btn-primary btn-sm" id="btn-integration-confirm-play">Confirmar e tocar correspondências</button>
            <button type="button" class="btn btn-sm" id="btn-integration-cancel-play">Cancelar</button>
          </div>
        </div>
      ` : '';

      const deleteConfirmHtml = deleteConfirmOpen ? `
        <div id="integration-delete-confirm" class="confirm-box" role="alertdialog" aria-label="Confirmar remoção da playlist">
          <strong>Remover "${escapeHtml(selected.name)}" de ${escapeHtml(scope.label)}?</strong>
          <p class="sync-note">Os arquivos de áudio locais nunca são alterados nem excluídos.</p>
          <div class="action-row">
            <button type="button" class="btn btn-danger btn-sm" id="btn-integration-confirm-delete">Confirmar remoção</button>
            <button type="button" class="btn btn-sm" id="btn-integration-cancel-delete">Cancelar</button>
          </div>
        </div>
      ` : '';

      this.el.viewContent.innerHTML = `
        <div class="integration-stack">
          ${noteHtml}
          <div class="integration-hero">
            <div class="integration-toolbar">
              <div>
                <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                  <h2 style="margin:0">${escapeHtml(selected.name)}</h2>
                  <span class="sync-tag">${isSelectedSaved ? `Salva · ${escapeHtml(scope.label)}` : 'Prévia não salva'}</span>
                </div>
                <p class="sync-note" style="margin-top:4px">
                  ${selected.entries.length} ocorrência(s) · ${plan.foundCount} com correspondência · ${pendingCount} pendente(s)
                  ${plan.reviewCount ? ` (${plan.reviewCount} para revisar versão)` : ''}
                </p>
              </div>
              <button type="button" class="btn btn-sm" id="btn-integration-back">← Voltar</button>
            </div>
            <div class="action-row">
              ${!isSelectedSaved
                ? '<button type="button" class="btn btn-primary" id="btn-integration-save-draft">Confirmar e salvar playlist</button>'
                : `<button type="button" class="btn btn-primary" id="btn-integration-request-play" ${plan.foundCount === 0 ? 'disabled' : ''}>Tocar correspondências válidas (${plan.foundCount})</button>`}
              <button type="button" class="btn btn-sm" id="btn-integration-reevaluate">Reavaliar biblioteca</button>
              <button type="button" class="btn btn-sm" id="btn-integration-open-files">Abrir músicas</button>
              ${pendingCount > 0 ? `<button type="button" class="integration-filter-chip" id="btn-integration-pending-only" aria-pressed="${String(this.integrationPendingOnly)}">Somente pendentes (${pendingCount})</button>` : ''}
              ${isSelectedSaved ? '<button type="button" class="btn btn-danger btn-sm" id="btn-integration-request-delete">Remover</button>' : ''}
            </div>
            ${playConfirmHtml}
            ${deleteConfirmHtml}
          </div>

          <div class="panel">
            ${filteredRows.length === 0
              ? '<div class="empty-state"><h3>Nenhuma ocorrência corresponde ao filtro</h3><p>Limpe a busca sem acentos ou desative "Somente pendentes" para ver toda a playlist.</p></div>'
              : `<ul class="integration-entry-list">
                  ${filteredRows.map(({ position, entry, match }) => {
                    const st = statusMeta(match);
                    const rawMeta = [entry.track.artist, entry.track.album, entry.track.reference, entry.track.fileName]
                      .filter(Boolean)
                      .join(' · ');
                    return `
                      <li class="integration-entry-row">
                        <div class="integration-entry-main">
                          <div class="integration-entry-title">${position + 1}. ${escapeHtml(trackDisplayLabel(entry.track))}</div>
                          ${rawMeta ? `<div class="integration-entry-sub">${escapeHtml(rawMeta)}</div>` : ''}
                          <div class="integration-entry-sub">${escapeHtml(st.detail)}</div>
                        </div>
                        <div class="integration-entry-actions">
                          <span class="match-badge ${st.cls}">${escapeHtml(st.label)}</span>
                          <button type="button" class="btn btn-sm" data-review-pos="${position}">
                            ${match.kind === ImportMatchKind.FOUND ? 'Alterar' : 'Associar'}
                          </button>
                        </div>
                      </li>
                    `;
                  }).join('')}
                </ul>`}
          </div>
        </div>
      `;

      document.getElementById('btn-integration-back')?.addEventListener('click', () => {
        if (isSelectedSaved) {
          this.integrationDrafts = this.integrationDrafts.filter((d) => d.id !== selected.id);
        }
        this.integrationSelectedId = null;
        this.integrationPlayConfirmOpen = false;
        this.integrationDeleteConfirmId = null;
        this.integrationNote = '';
        this.renderView();
      });
      document.getElementById('btn-integration-save-draft')?.addEventListener('click', () => {
        try {
          const scopeId = this.integrations.getScope().scopeId;
          const res = this.integrations.add(selected, { confirmed: true, expectedScopeId: scopeId });
          this.integrationDrafts = this.integrationDrafts.filter((d) => d.id !== selected.id);
          this.integrationSelectedId = res.saved.id;
          this.integrationNote = res.alreadyExisted
            ? 'Esta playlist já estava salva neste escopo.'
            : `Playlist "${res.saved.name}" salva localmente em ${scope.label}.`;
          this.toast(this.integrationNote);
          this.renderView();
        } catch (err) {
          this.integrationNote = err instanceof ImportFileError ? err.message : 'Não foi possível salvar a playlist.';
          this.toast(this.integrationNote);
          this.renderView();
        }
      });
      document.getElementById('btn-integration-request-play')?.addEventListener('click', () => {
        this.integrationPlayConfirmOpen = true;
        this.integrationDeleteConfirmId = null;
        this.renderView();
      });
      document.getElementById('btn-integration-cancel-play')?.addEventListener('click', () => {
        this.integrationPlayConfirmOpen = false;
        this.renderView();
      });
      document.getElementById('btn-integration-confirm-play')?.addEventListener('click', async () => {
        const res = applyConfirmedImportPlayback(this.queue, plan, {
          confirmed: true,
          trackToQueueItem: (song) => this.trackToQueueItem(song),
        });
        this.integrationPlayConfirmOpen = false;
        if (!res.ok) {
          this.toast('Nenhuma correspondência válida disponível na biblioteca atual.');
          this.renderView();
          return;
        }
        await this.loadCurrentTrack({ autoplay: true });
        this.persistCheckpoint(true);
        this.pushConnectState(true);
        this.updateBadges();
        this.toast(
          res.preservedPreviousQueue
            ? `Tocando ${res.appliedCount} correspondência(s). Fila anterior preservada em Sessões e retomada.`
            : `Tocando ${res.appliedCount} correspondência(s) da playlist "${selected.name}".`,
        );
        this.renderView();
      });
      document.getElementById('btn-integration-reevaluate')?.addEventListener('click', () => {
        this.reevaluateIntegrations({ render: true });
        this.toast('Correspondências reavaliadas com a biblioteca atual.');
      });
      document.getElementById('btn-integration-open-files')?.addEventListener('click', () => {
        this.el.filePicker.click();
      });
      document.getElementById('btn-integration-pending-only')?.addEventListener('click', () => {
        this.integrationPendingOnly = !this.integrationPendingOnly;
        this.renderView();
      });
      document.getElementById('btn-integration-request-delete')?.addEventListener('click', () => {
        this.integrationDeleteConfirmId = selected.id;
        this.integrationPlayConfirmOpen = false;
        this.renderView();
      });
      document.getElementById('btn-integration-cancel-delete')?.addEventListener('click', () => {
        this.integrationDeleteConfirmId = null;
        this.renderView();
      });
      document.getElementById('btn-integration-confirm-delete')?.addEventListener('click', () => {
        try {
          this.integrations.remove(selected.id, {
            confirmed: true,
            expectedScopeId: this.integrations.getScope().scopeId,
          });
          this.offlineDownloads.pruneRemovedPlaylistRule(selected.id);
          this.integrationSelectedId = null;
          this.integrationDeleteConfirmId = null;
          this.integrationNote = `Playlist "${selected.name}" removida de ${scope.label}.`;
          this.toast(this.integrationNote);
          this.renderView();
        } catch (err) {
          this.toast(err instanceof ImportFileError ? err.message : 'Não foi possível remover a playlist.');
        }
      });
      this.el.viewContent.querySelectorAll('[data-review-pos]').forEach((btn) => {
        btn.addEventListener('click', () => {
          this.integrationReviewPosition = Number(btn.dataset.reviewPos);
          this.integrationReviewQuery = '';
          this.integrationPlayConfirmOpen = false;
          this.renderView();
        });
      });
      return;
    }

    // 4) Seleção de múltiplas playlists encontradas no mesmo arquivo
    if (this.integrationDrafts.length > 0) {
      const visibleDrafts = filterSavedPlaylists(this.integrationDrafts, this.searchQuery);
      this.el.viewContent.innerHTML = `
        <div class="integration-stack">
          ${noteHtml}
          <div class="connect-card">
            <div class="integration-toolbar">
              <div>
                <h3>Playlists encontradas no arquivo (${this.integrationDrafts.length})</h3>
                <p class="sync-note">Abra cada playlist para ver a prévia, revisar pendências e confirmar o salvamento em ${escapeHtml(scope.label)}.</p>
              </div>
              <button type="button" class="btn btn-sm" id="btn-integration-clear-drafts">← Voltar</button>
            </div>
            <ul class="integration-entry-list">
              ${visibleDrafts.map((draft) => `
                <li class="integration-entry-row">
                  <div class="integration-entry-main">
                    <div class="integration-entry-title">${escapeHtml(draft.name)}</div>
                    <div class="integration-entry-sub">${draft.entries.length} faixa(s) na prévia</div>
                  </div>
                  <div class="integration-entry-actions">
                    <button type="button" class="btn btn-primary btn-sm" data-open-draft="${escapeHtml(draft.id)}">Ver prévia</button>
                  </div>
                </li>
              `).join('')}
            </ul>
          </div>
        </div>
      `;
      document.getElementById('btn-integration-clear-drafts')?.addEventListener('click', () => {
        this.integrationDrafts = [];
        this.renderView();
      });
      this.el.viewContent.querySelectorAll('[data-open-draft]').forEach((btn) => {
        btn.addEventListener('click', () => {
          this.integrationSelectedId = btn.dataset.openDraft;
          this.integrationPendingOnly = false;
          this.renderView();
        });
      });
      return;
    }

    // 5) Tela inicial de Integrações
    const filteredSaved = filterSavedPlaylists(savedLists, this.searchQuery);
    const restoreConfirmHtml = this.integrationRestorePending ? `
      <div id="integration-restore-confirm" class="integration-confirm-box" role="alertdialog" aria-label="Confirmar restauração de backup">
        <strong>Restaurar ${this.integrationRestorePending.length} playlist(s) (${this.integrationRestorePending.reduce((acc, l) => acc + l.entries.length, 0)} faixa(s))?</strong>
        <p class="sync-note">
          As playlists existentes em <strong>${escapeHtml(scope.label)}</strong> serão mantidas, sem duplicar listas idênticas, e cada faixa será reavaliada na biblioteca local.
        </p>
        <div class="action-row">
          <button type="button" class="btn btn-primary btn-sm" id="btn-integration-confirm-restore">Confirmar restauração</button>
          <button type="button" class="btn btn-sm" id="btn-integration-cancel-restore">Cancelar</button>
        </div>
      </div>
    ` : '';

    this.el.viewContent.innerHTML = `
      <div class="integration-stack">
        ${noteHtml}
        <div class="integration-hero">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
            <h2 style="margin:0">Importar e exportar playlists por arquivo</h2>
            <span class="sync-tag">Escopo: ${escapeHtml(scope.label)}</span>
          </div>
          <p class="sync-note">
            Importe arquivos <strong>Spotify JSON</strong>, <strong>YouTube Takeout CSV</strong> (com mapeamento de colunas) ou <strong>M3U/M3U8 de arquivos</strong>, além de importar e exportar o <strong>backup Ouvira JSON v1</strong>.
            Processamento 100% local neste navegador, sem rede, rejeitando HLS/streaming e arquivos acima de 8 MB, sem salvar caminhos nem segredos.
          </p>
          <div class="action-row">
            <button type="button" class="btn btn-primary" id="btn-integration-pick">Escolher arquivo (JSON, CSV, M3U/M3U8)</button>
            <button type="button" class="btn" id="btn-integration-restore-pick">Restaurar backup Ouvira (.json)</button>
            <button type="button" class="btn" id="btn-integration-export" ${savedLists.length === 0 ? 'disabled' : ''}>Exportar backup Ouvira (.json)</button>
            <button type="button" class="btn btn-sm" id="btn-integration-reevaluate">Reavaliar biblioteca (${this.library.length})</button>
          </div>
          ${restoreConfirmHtml}
        </div>

        <div class="connect-card">
          <div class="integration-toolbar">
            <h3>Playlists importadas neste escopo (${filteredSaved.length})</h3>
            <span class="sync-tag">${this.library.length} faixa(s) na biblioteca atual</span>
          </div>
          ${filteredSaved.length === 0
            ? `<div class="empty-state">
                 <h3>${savedLists.length === 0 ? 'Nenhuma playlist importada neste escopo' : 'Nenhuma playlist encontrada na busca'}</h3>
                 <p>${savedLists.length === 0 ? 'Escolha um arquivo Spotify JSON, YouTube Takeout CSV, M3U/M3U8 de arquivos ou restaure um backup Ouvira JSON v1.' : 'Tente outro termo sem acentos para localizar playlists ou pendências.'}</p>
               </div>`
            : `<ul class="integration-entry-list">
                 ${filteredSaved.map((list) => {
                   const m = matcher.matchAll(list.entries);
                   const found = m.filter((x) => x.kind === ImportMatchKind.FOUND).length;
                   const pending = list.entries.length - found;
                   return `
                     <li class="integration-entry-row">
                       <div class="integration-entry-main">
                         <div class="integration-entry-title">${escapeHtml(list.name)}</div>
                         <div class="integration-entry-sub">${list.entries.length} ocorrência(s) · ${found} encontrada(s) · ${pending} pendente(s)</div>
                       </div>
                       <div class="integration-entry-actions">
                         <span class="match-badge ${pending === 0 ? 'found' : 'review'}">${pending === 0 ? 'Pronta' : `${pending} pendente(s)`}</span>
                         <button type="button" class="btn btn-primary btn-sm" data-open-saved="${escapeHtml(list.id)}">Abrir</button>
                       </div>
                     </li>
                   `;
                 }).join('')}
               </ul>`}
        </div>
      </div>
    `;

    document.getElementById('btn-integration-pick')?.addEventListener('click', () => {
      this.integrationScopeWhenPicked = this.integrations.getScope().scopeId;
      this.el.importPlaylistPicker?.click();
    });
    document.getElementById('btn-integration-restore-pick')?.addEventListener('click', () => {
      this.integrationScopeWhenPicked = this.integrations.getScope().scopeId;
      this.el.importBackupPicker?.click();
    });
    document.getElementById('btn-integration-export')?.addEventListener('click', () => {
      this.exportIntegrationsBackupFile();
    });
    document.getElementById('btn-integration-reevaluate')?.addEventListener('click', () => {
      this.reevaluateIntegrations({ render: true });
      this.toast('Playlists reavaliadas com a biblioteca atual.');
    });
    document.getElementById('btn-integration-cancel-restore')?.addEventListener('click', () => {
      this.integrationRestorePending = null;
      this.renderView();
    });
    document.getElementById('btn-integration-confirm-restore')?.addEventListener('click', () => {
      try {
        const res = this.integrations.restore(this.integrationRestorePending, {
          confirmed: true,
          expectedScopeId: this.integrations.getScope().scopeId,
        });
        this.integrationRestorePending = null;
        this.integrationNote = `Backup restaurado: ${res.addedCount} nova(s) playlist(s) adicionada(s) em ${scope.label}.`;
        this.toast(this.integrationNote);
        this.renderView();
      } catch (err) {
        this.integrationNote = err instanceof ImportFileError ? err.message : 'Falha ao restaurar o backup.';
        this.toast(this.integrationNote);
        this.renderView();
      }
    });
    this.el.viewContent.querySelectorAll('[data-open-saved]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.integrationSelectedId = btn.dataset.openSaved;
        this.integrationPendingOnly = false;
        this.integrationPlayConfirmOpen = false;
        this.integrationDeleteConfirmId = null;
        this.renderView();
      });
    });
  }

  // ===== Downloads gerenciados no IndexedDB e Modo Viagem 2.0 (Ouvira 0.3.0) =====

  renderDownloadsView() {
    const scope = this.offlineDownloads.getScope();
    const consentGranted = this.offlineDownloads.isConsentGranted();
    const savedPlaylists = this.integrations.list();
    const report = this.offlineDownloads.buildAvailabilityReport({
      queue: this.queue,
      playlists: savedPlaylists,
      library: this.library,
      matcher: this.integrationMatcher,
    });
    const quota = report.quota;
    const batch = report.batch;
    const managedCopies = filterManagedCopies(this.offlineDownloads.listManagedCopies(), this.searchQuery);

    this.el.viewTitle.textContent = 'Downloads e Modo Viagem 2.0';
    this.el.viewMeta.textContent = `${scope.label} · ${report.managedCopiesCount} cópia(s) offline (${formatBytesPt(report.managedBytes)}) · 100% local no IndexedDB (piloto ${WEB_VERSION})`;

    const noteHtml = this.downloadsNote
      ? `<div class="banner" role="status"><div><strong>Aviso dos Downloads</strong><span>${escapeHtml(this.downloadsNote)}</span></div></div>`
      : '';

    const quotaPct = quota?.percentUsed ?? 0;
    const quotaTone = quota?.status === 'full' ? 'danger' : (quota?.status === 'low' ? 'warn' : 'ok');
    const quotaSummary = quota?.quotaBytes !== null && quota?.quotaBytes !== undefined
      ? `${formatBytesPt(quota.usageBytes)} usados de ${formatBytesPt(quota.quotaBytes)} · ${formatBytesPt(quota.usableForDownloadsBytes)} livres para downloads (reserva de ${formatBytesPt(quota.safetyReserveBytes)})`
      : `Uso estimado pelo Ouvira: ${formatBytesPt(report.managedBytes)} · Cota total não informada por este navegador`;

    const consentConfirmHtml = this.downloadsConsentConfirmOpen ? `
      <div id="downloads-consent-confirm" class="integration-confirm-box" role="alertdialog" aria-label="Confirmar consentimento para cópias offline no IndexedDB">
        <strong>Autorizar cópias offline gerenciadas em ${escapeHtml(scope.label)}?</strong>
        <p class="sync-note">
          O Ouvira gravará no IndexedDB deste navegador <strong>somente cópias de arquivos locais já escolhidos por você</strong>.
          Nenhum serviço externo é usado, nenhum áudio é baixado da internet e nenhum token, e-mail ou caminho de disco é armazenado.
          As cópias ficam isoladas em <strong>${escapeHtml(scope.label)}</strong> e permitem tocar após reiniciar sem reabrir arquivos.
        </p>
        <div class="action-row">
          <button type="button" class="btn btn-primary btn-sm" id="btn-downloads-confirm-consent">Confirmar consentimento offline</button>
          <button type="button" class="btn btn-sm" id="btn-downloads-cancel-consent">Cancelar</button>
        </div>
      </div>
    ` : '';

    const revokeConfirmHtml = this.downloadsRevokeConfirmOpen ? `
      <div id="downloads-revoke-confirm" class="confirm-box" role="alertdialog" aria-label="Confirmar revogação de consentimento offline">
        <strong>Revogar consentimento para novos downloads em ${escapeHtml(scope.label)}?</strong>
        <p class="sync-note">Novos downloads e a sincronização automática de listas Sempre offline serão pausados. Cópias já salvas continuam intactas até você confirmar removê-las.</p>
        <div class="action-row">
          <button type="button" class="btn btn-danger btn-sm" id="btn-downloads-confirm-revoke">Confirmar revogação</button>
          <button type="button" class="btn btn-sm" id="btn-downloads-cancel-revoke">Cancelar</button>
        </div>
      </div>
    ` : '';

    const playlistConfirmHtml = this.downloadsPlaylistConfirm ? `
      <div id="downloads-playlist-confirm" class="integration-confirm-box" role="alertdialog" aria-label="Confirmar lista importada sempre offline">
        <strong>${this.downloadsPlaylistConfirm.enable ? 'Manter playlist sempre offline' : 'Desativar Sempre offline'} em ${escapeHtml(scope.label)}?</strong>
        <p class="sync-note">
          Playlist: <strong>${escapeHtml(this.downloadsPlaylistConfirm.name)}</strong>.
          ${this.downloadsPlaylistConfirm.enable
            ? 'Esta confirmação fica salva neste escopo: ao abrir novas músicas locais correspondentes, o Ouvira reavalia automaticamente sem loops e copia apenas faixas locais autorizadas para o IndexedDB, preservando repetições (A, B, A) e pendências.'
            : 'Novas faixas desta playlist deixarão de ser copiadas automaticamente. Cópias já salvas no IndexedDB não serão removidas sem sua confirmação.'}
        </p>
        <div class="action-row">
          <button type="button" class="btn btn-primary btn-sm" id="btn-downloads-confirm-playlist-rule">Confirmar regra neste escopo</button>
          <button type="button" class="btn btn-sm" id="btn-downloads-cancel-playlist-rule">Cancelar</button>
        </div>
      </div>
    ` : '';

    const playOfflinePlan = planOfflineOnlyPlayback(report.queue.occurrences, {
      byRecordingId: this.byRecordingId,
      hasOfflineCopy: (id) => this.offlineDownloads.hasCopy(id),
      label: 'Modo Viagem offline',
    });

    const playOfflineConfirmHtml = this.downloadsPlayOfflineConfirmOpen ? `
      <div id="downloads-play-offline-confirm" class="integration-confirm-box" role="alertdialog" aria-label="Confirmar reprodução somente de cópias offline">
        <strong>Tocar ${playOfflinePlan.playableCount} ocorrência(s) disponível(is) offline?</strong>
        <p class="sync-note">
          A ordem e as repetições (A, B, A) da fila serão preservadas.
          ${playOfflinePlan.skippedCount > 0 ? `${playOfflinePlan.skippedCount} ocorrência(s) sem cópia offline serão ignoradas nesta fila de viagem.` : 'Toda a fila atual já está pronta offline.'}
          ${this.queue.queue.length > 0 ? ' Sua fila anterior será preservada em Sessões e retomada.' : ''}
        </p>
        <div class="action-row">
          <button type="button" class="btn btn-primary btn-sm" id="btn-downloads-confirm-play-offline">Confirmar e tocar offline</button>
          <button type="button" class="btn btn-sm" id="btn-downloads-cancel-play-offline">Cancelar</button>
        </div>
      </div>
    ` : '';

    const clearAllConfirmHtml = this.downloadsClearAllConfirmOpen ? `
      <div id="downloads-clear-all-confirm" class="confirm-box" role="alertdialog" aria-label="Confirmar remoção de todas as cópias gerenciadas deste escopo">
        <strong>Remover todas as ${report.managedCopiesCount} cópia(s) gerenciada(s) de ${escapeHtml(scope.label)}?</strong>
        <p class="sync-note">Somente as cópias gerenciadas no IndexedDB deste escopo serão apagadas. Seus arquivos originais no computador ou celular nunca são alterados, nem outros escopos/perfis.</p>
        <div class="action-row">
          <button type="button" class="btn btn-danger btn-sm" id="btn-downloads-confirm-clear-all">Confirmar remoção gerenciada</button>
          <button type="button" class="btn btn-sm" id="btn-downloads-cancel-clear-all">Cancelar</button>
        </div>
      </div>
    ` : '';

    const batchStatusLabel = (st) => {
      if (st === BatchStatus.RUNNING) return 'Copiando lote';
      if (st === BatchStatus.PAUSED) return 'Pausado';
      if (st === BatchStatus.COMPLETED) return 'Concluído';
      if (st === BatchStatus.COMPLETED_WITH_ERRORS) return 'Concluído com falhas';
      if (st === BatchStatus.CANCELED) return 'Cancelado';
      return 'Pronto';
    };

    const itemStatusMeta = (st) => {
      if (st === DownloadItemStatus.DONE) return { cls: 'found', label: 'Offline' };
      if (st === DownloadItemStatus.SKIPPED) return { cls: 'found', label: 'Já offline' };
      if (st === DownloadItemStatus.COPYING) return { cls: 'review', label: 'Copiando…' };
      if (st === DownloadItemStatus.PAUSED) return { cls: 'review', label: 'Pausado' };
      if (st === DownloadItemStatus.QUEUED) return { cls: 'review', label: 'Na fila' };
      if (st === DownloadItemStatus.CANCELED) return { cls: 'unavailable', label: 'Cancelado' };
      return { cls: 'missing', label: 'Falhou' };
    };

    const availMeta = (st) => {
      if (st === AvailabilityStatus.OFFLINE_READY) return { cls: 'found', label: 'Pronta offline' };
      if (st === AvailabilityStatus.SESSION_ONLY) return { cls: 'review', label: 'Somente sessão' };
      return { cls: 'unavailable', label: 'Indisponível' };
    };

    const batchHtml = batch ? `
      <div class="connect-card" id="downloads-batch-card" aria-live="polite">
        <div class="integration-toolbar">
          <div>
            <h3>Lote: ${escapeHtml(batch.label)}</h3>
            <p class="sync-note">
              ${batch.completedCount} concluída(s) · ${batch.pendingCount} pendente(s) · ${batch.failedCount} falha(s) · ${batch.skippedCount} já offline · ${formatBytesPt(batch.copiedBytes)} de ${formatBytesPt(batch.totalBytes)}
            </p>
          </div>
          <span class="status-pill ${batch.status === BatchStatus.COMPLETED ? 'ok' : (batch.failedCount > 0 ? 'danger' : 'warn')}">
            <span class="dot"></span><span>${escapeHtml(batchStatusLabel(batch.status))} (${batch.progressPct}%)</span>
          </span>
        </div>
        <div class="downloads-progress-track" role="progressbar" aria-label="Progresso do lote de downloads" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${batch.progressPct}">
          <div class="downloads-progress-fill ${batch.failedCount > 0 ? 'warn' : (batch.status === BatchStatus.COMPLETED ? 'ok' : '')}" style="width:${batch.progressPct}%"></div>
        </div>
        <div class="action-row">
          ${batch.status === BatchStatus.RUNNING ? '<button type="button" class="btn btn-sm" id="btn-downloads-pause">Pausar</button>' : ''}
          ${batch.status === BatchStatus.PAUSED ? '<button type="button" class="btn btn-primary btn-sm" id="btn-downloads-resume">Continuar</button>' : ''}
          ${(batch.status === BatchStatus.RUNNING || batch.status === BatchStatus.PAUSED) ? '<button type="button" class="btn btn-danger btn-sm" id="btn-downloads-cancel">Cancelar lote</button>' : ''}
          ${batch.failedCount > 0 && batch.status !== BatchStatus.RUNNING ? `<button type="button" class="btn btn-primary btn-sm" id="btn-downloads-retry">Repetir falhas (${batch.failedCount})</button>` : ''}
          ${(batch.status !== BatchStatus.RUNNING && batch.status !== BatchStatus.PAUSED) ? '<button type="button" class="btn btn-sm" id="btn-downloads-clear-batch">Limpar resumo</button>' : ''}
        </div>
        <ul class="downloads-batch-list">
          ${batch.items.map((item) => {
            const st = itemStatusMeta(item.status);
            return `
              <li class="integration-entry-row">
                <div class="integration-entry-main">
                  <div class="integration-entry-title">${escapeHtml(item.title)}</div>
                  <div class="integration-entry-sub">${escapeHtml(item.artist)} · ${formatBytesPt(item.sizeBytes)}${item.error ? ` · ${escapeHtml(item.error)}` : ''}</div>
                </div>
                <span class="match-badge ${st.cls}">${escapeHtml(st.label)}</span>
              </li>
            `;
          }).join('')}
        </ul>
      </div>
    ` : '';

    this.el.viewContent.innerHTML = `
      <div class="downloads-stack">
        ${noteHtml}

        <!-- Hero: Consentimento, Cota e Modo Viagem 2.0 -->
        <div class="downloads-hero">
          <div class="integration-toolbar">
            <div>
              <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                <h2 style="margin:0">Modo Viagem 2.0 e cópias offline</h2>
                <span class="sync-tag">Escopo: ${escapeHtml(scope.label)}</span>
                <span class="status-pill ${consentGranted ? 'ok' : 'warn'}">
                  <span class="dot"></span><span>${consentGranted ? 'Consentimento ativo' : 'Aguardando consentimento'}</span>
                </span>
              </div>
              <p class="sync-note" style="margin-top:6px">
                Salve cópias autorizadas dos <strong>arquivos locais já escolhidos por você</strong> no IndexedDB deste navegador para ouvir mesmo após reiniciar sem reabrir pastas.
                Zero serviços externos, zero fetch de áudio da internet, sem gravar tokens nem caminhos de disco.
              </p>
            </div>
          </div>

          <div class="downloads-kpi-grid" aria-label="Resumo de armazenamento e disponibilidade">
            <div class="downloads-kpi">
              <span class="downloads-kpi-label">Cópias neste escopo</span>
              <span class="downloads-kpi-value">${report.managedCopiesCount}</span>
              <span class="downloads-kpi-sub">${formatBytesPt(report.managedBytes)} gerenciados</span>
            </div>
            <div class="downloads-kpi">
              <span class="downloads-kpi-label">Fila pronta para viagem</span>
              <span class="downloads-kpi-value">${report.queue.readyForTripPct}%</span>
              <span class="downloads-kpi-sub">${report.queue.offlineReadyOccurrences} de ${report.queue.totalOccurrences} ocorrência(s)</span>
            </div>
            <div class="downloads-kpi">
              <span class="downloads-kpi-label">Listas Sempre offline</span>
              <span class="downloads-kpi-value">${report.alwaysOfflineCount}</span>
              <span class="downloads-kpi-sub">Confirmadas em ${escapeHtml(scope.label)}</span>
            </div>
            <div class="downloads-kpi">
              <span class="downloads-kpi-label">Espaço livre (cota)</span>
              <span class="downloads-kpi-value">${quota?.usableForDownloadsBytes !== null && quota?.usableForDownloadsBytes !== undefined ? formatBytesPt(quota.usableForDownloadsBytes) : 'Verificar'}</span>
              <span class="downloads-kpi-sub">${quota?.percentUsed !== null && quota?.percentUsed !== undefined ? `${quota.percentUsed}% em uso no navegador` : 'Estimativa sob demanda'}</span>
            </div>
          </div>

          <div>
            <div style="display:flex;justify-content:space-between;gap:8px;flex-wrap:wrap;font-size:12px;color:var(--dim);margin-bottom:6px">
              <span>${escapeHtml(quotaSummary)}</span>
              ${quota?.persisted === true ? '<strong>Armazenamento persistente ativo</strong>' : ''}
            </div>
            <div class="downloads-progress-track" role="progressbar" aria-label="Uso estimado da cota do navegador" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${quotaPct}">
              <div class="downloads-progress-fill ${quotaTone}" style="width:${quotaPct}%"></div>
            </div>
          </div>

          <div class="action-row">
            ${!consentGranted
              ? '<button type="button" class="btn btn-primary" id="btn-downloads-request-consent">Autorizar cópias no IndexedDB</button>'
              : `<button type="button" class="btn btn-primary" id="btn-downloads-queue" ${report.queue.canDownloadCount === 0 ? 'disabled' : ''}>Baixar restantes da fila (${report.queue.canDownloadCount})</button>
                 <button type="button" class="btn" id="btn-downloads-library" ${report.sessionOnlyLibraryCount === 0 ? 'disabled' : ''}>Baixar biblioteca aberta (${report.sessionOnlyLibraryCount})</button>
                 <button type="button" class="btn" id="btn-downloads-always-offline-run" ${report.alwaysOfflinePendingDownloadTracks.length === 0 ? 'disabled' : ''}>Baixar listas Sempre offline (${report.alwaysOfflinePendingDownloadTracks.length})</button>`}
            <button type="button" class="btn btn-sm" id="btn-downloads-check-quota">Verificar cota e espaço</button>
            <button type="button" class="btn btn-sm" id="btn-downloads-reevaluate">Reavaliar listas</button>
            ${consentGranted ? '<button type="button" class="btn btn-sm" id="btn-downloads-request-revoke">Revogar consentimento</button>' : ''}
          </div>

          ${consentConfirmHtml}
          ${revokeConfirmHtml}
        </div>

        ${batchHtml}

        <!-- Listas importadas (0.2.6) Sempre offline por escopo -->
        <div class="connect-card">
          <div class="integration-toolbar">
            <div>
              <h3>Listas importadas sempre offline (${report.playlists.length})</h3>
              <p class="sync-note">
                Confirmação persistente por escopo (${escapeHtml(scope.label)}). Ao abrir músicas locais correspondentes, as listas marcadas são reavaliadas sem loops, preservando A, B, A e pendências.
              </p>
            </div>
            <button type="button" class="btn btn-sm" id="btn-downloads-open-integrations">Abrir Integrações</button>
          </div>
          ${playlistConfirmHtml}
          ${report.playlists.length === 0
            ? '<div class="empty-state"><h3>Nenhuma playlist importada neste escopo</h3><p>Importe playlists em Integrações (Spotify JSON, YouTube Takeout CSV, M3U/M3U8 ou backup Ouvira) para marcá-las como Sempre offline.</p></div>'
            : `<ul class="integration-entry-list">
                ${report.playlists.map((pl) => `
                  <li class="integration-entry-row">
                    <div class="integration-entry-main">
                      <div class="integration-entry-title">${escapeHtml(pl.name)} ${pl.alwaysOffline ? '<span class="offline-pill">Sempre offline</span>' : ''}</div>
                      <div class="integration-entry-sub">
                        ${pl.totalOccurrences} ocorrência(s) · ${pl.offlineReadyOccurrences} pronta(s) offline · ${pl.sessionOnlyOccurrences} somente na sessão · ${pl.pendingOccurrences} pendente(s)
                        ${pl.missingBytes > 0 ? ` · faltam ${formatBytesPt(pl.missingBytes)}` : ''}
                      </div>
                    </div>
                    <div class="integration-entry-actions">
                      <span class="match-badge ${pl.tripReady ? 'found' : (pl.offlineReadyOccurrences > 0 ? 'review' : 'unavailable')}">${pl.readyPct}% offline</span>
                      ${pl.canDownloadCount > 0 && consentGranted
                        ? `<button type="button" class="btn btn-sm" data-dl-playlist="${escapeHtml(pl.id)}">Baixar (${pl.canDownloadCount})</button>`
                        : ''}
                      <button type="button" class="btn ${pl.alwaysOffline ? 'btn-sm' : 'btn-primary btn-sm'}"
                              data-toggle-always-offline="${escapeHtml(pl.id)}"
                              aria-pressed="${String(pl.alwaysOffline)}">
                        ${pl.alwaysOffline ? 'Desativar Sempre offline' : 'Manter sempre offline'}
                      </button>
                    </div>
                  </li>
                `).join('')}
              </ul>`}
        </div>

        <!-- Relatório de disponibilidade da fila atual (preserva A B A) -->
        <div class="connect-card" id="downloads-availability-report">
          <div class="integration-toolbar">
            <div>
              <h3>Relatório de disponibilidade da fila (${report.queue.totalOccurrences})</h3>
              <p class="sync-note">
                Preserva a ordem e repetições (A, B, A): ${report.queue.offlineReadyOccurrences} pronta(s) offline, ${report.queue.sessionOnlyOccurrences} somente nesta sessão e ${report.queue.unavailableOccurrences} indisponível(is).
              </p>
            </div>
            <div class="action-row">
              <button type="button" class="btn btn-primary btn-sm" id="btn-downloads-request-play-offline" ${playOfflinePlan.playableCount === 0 ? 'disabled' : ''}>
                Tocar somente offline (${playOfflinePlan.playableCount})
              </button>
            </div>
          </div>
          ${playOfflineConfirmHtml}
          ${report.queue.occurrences.length === 0
            ? '<div class="empty-state"><h3>Fila vazia</h3><p>Adicione músicas locais ou toque uma cópia offline salva abaixo para preencher o relatório de viagem.</p></div>'
            : `<ul class="downloads-batch-list">
                ${report.queue.occurrences.map((occ) => {
                  const st = availMeta(occ.status);
                  return `
                    <li class="integration-entry-row">
                      <div class="integration-entry-main">
                        <div class="integration-entry-title">${occ.index + 1}. ${escapeHtml(occ.title)}</div>
                        <div class="integration-entry-sub">${escapeHtml(occ.artist)}${occ.sizeBytes ? ` · ${formatBytesPt(occ.sizeBytes)}` : ''}</div>
                      </div>
                      <span class="match-badge ${st.cls}">${escapeHtml(st.label)}</span>
                    </li>
                  `;
                }).join('')}
              </ul>`}
        </div>

        <!-- Cópias gerenciadas no IndexedDB deste escopo -->
        <div class="connect-card">
          <div class="integration-toolbar">
            <div>
              <h3>Cópias gerenciadas no IndexedDB (${managedCopies.length})</h3>
              <p class="sync-note">
                Disponíveis após reiniciar o navegador sem reabrir arquivos. Somente cópias gerenciadas pelo Ouvira neste escopo podem ser removidas após confirmação.
              </p>
            </div>
            ${report.managedCopiesCount > 0
              ? '<button type="button" class="btn btn-danger btn-sm" id="btn-downloads-request-clear-all">Remover cópias deste escopo</button>'
              : ''}
          </div>
          ${clearAllConfirmHtml}
          ${managedCopies.length === 0
            ? `<div class="empty-state">
                 <h3>${report.managedCopiesCount === 0 ? 'Nenhuma cópia offline salva neste escopo' : 'Nenhuma cópia encontrada na busca'}</h3>
                 <p>${report.managedCopiesCount === 0 ? 'Autorize as cópias no IndexedDB e baixe arquivos locais já escolhidos para ouvi-los mesmo após reiniciar.' : 'Limpe ou ajuste a busca sem acentos acima.'}</p>
               </div>`
            : `<ul class="integration-entry-list">
                ${managedCopies.map((copy) => {
                  const confirmRow = this.downloadsRemoveConfirmId === copy.recordingId;
                  return `
                    <li class="integration-entry-row" style="flex-direction:column;align-items:stretch;gap:10px">
                      <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap">
                        <div class="integration-entry-main">
                          <div class="integration-entry-title">${escapeHtml(copy.title)}</div>
                          <div class="integration-entry-sub">${escapeHtml(copy.artist)} · ${escapeHtml(copy.album)} · ${formatBytesPt(copy.sizeBytes)}${copy.durationMs ? ` · ${escapeHtml(millisText(copy.durationMs))}` : ''}</div>
                        </div>
                        <div class="integration-entry-actions">
                          <span class="offline-pill">Gerenciada</span>
                          <button type="button" class="btn btn-primary btn-sm" data-play-offline-rec="${escapeHtml(copy.recordingId)}">Tocar offline</button>
                          <button type="button" class="btn btn-danger btn-sm" data-request-remove-copy="${escapeHtml(copy.recordingId)}">Remover cópia</button>
                        </div>
                      </div>
                      ${confirmRow ? `
                        <div id="downloads-remove-confirm" class="confirm-box" role="alertdialog" aria-label="Confirmar remoção de cópia gerenciada">
                          <strong>Remover a cópia gerenciada de "${escapeHtml(copy.title)}"?</strong>
                          <p class="sync-note">Apenas esta cópia do Ouvira no IndexedDB em ${escapeHtml(scope.label)} será removida. O arquivo original no seu aparelho não é alterado.</p>
                          <div class="action-row">
                            <button type="button" class="btn btn-danger btn-sm" id="btn-downloads-confirm-remove" data-confirm-remove-rec="${escapeHtml(copy.recordingId)}">Confirmar remoção</button>
                            <button type="button" class="btn btn-sm" id="btn-downloads-cancel-remove">Cancelar</button>
                          </div>
                        </div>
                      ` : ''}
                    </li>
                  `;
                }).join('')}
              </ul>`}
        </div>
      </div>
    `;

    const currentScopeId = scope.scopeId;

    // Eventos de consentimento
    document.getElementById('btn-downloads-request-consent')?.addEventListener('click', () => {
      this.downloadsConsentConfirmOpen = true;
      this.downloadsRevokeConfirmOpen = false;
      this.renderView();
    });
    document.getElementById('btn-downloads-cancel-consent')?.addEventListener('click', () => {
      this.downloadsConsentConfirmOpen = false;
      this.renderView();
    });
    document.getElementById('btn-downloads-confirm-consent')?.addEventListener('click', async () => {
      try {
        this.offlineDownloads.grantConsent({ confirmed: true, expectedScopeId: currentScopeId });
        this.downloadsConsentConfirmOpen = false;
        this.downloadsNote = `Consentimento offline ativado em ${scope.label}.`;
        this.toast(this.downloadsNote);
        await this.offlineDownloads.checkQuota();
        this.renderView();
      } catch (err) {
        this.downloadsNote = err instanceof OfflineDownloadError ? err.message : 'Não foi possível ativar o consentimento.';
        this.toast(this.downloadsNote);
        this.renderView();
      }
    });

    document.getElementById('btn-downloads-request-revoke')?.addEventListener('click', () => {
      this.downloadsRevokeConfirmOpen = true;
      this.downloadsConsentConfirmOpen = false;
      this.renderView();
    });
    document.getElementById('btn-downloads-cancel-revoke')?.addEventListener('click', () => {
      this.downloadsRevokeConfirmOpen = false;
      this.renderView();
    });
    document.getElementById('btn-downloads-confirm-revoke')?.addEventListener('click', () => {
      try {
        this.offlineDownloads.revokeConsent({ confirmed: true, expectedScopeId: currentScopeId });
        this.downloadsRevokeConfirmOpen = false;
        this.downloadsNote = `Consentimento revogado em ${scope.label}.`;
        this.toast(this.downloadsNote);
        this.renderView();
      } catch (err) {
        this.toast(err instanceof OfflineDownloadError ? err.message : 'Não foi possível revogar o consentimento.');
      }
    });

    // Verificação de cota e reavaliação
    document.getElementById('btn-downloads-check-quota')?.addEventListener('click', async () => {
      const q = await this.offlineDownloads.checkQuota();
      this.downloadsNote = q.quotaBytes !== null
        ? `Espaço verificado: ${formatBytesPt(q.usableForDownloadsBytes)} livres para downloads (${q.percentUsed}% usado).`
        : `Uso gerenciado pelo Ouvira: ${formatBytesPt(q.managedBytes)} (cota do navegador indisponível).`;
      this.toast(this.downloadsNote);
      this.renderView();
    });

    document.getElementById('btn-downloads-reevaluate')?.addEventListener('click', async () => {
      this.reevaluateIntegrations({ render: false });
      const res = await this.reevaluateAlwaysOffline({ render: false, allowRetryFailed: false });
      this.downloadsNote = res.queuedCount > 0
        ? `Reavaliação concluiu ${res.queuedCount} cópia(s) das listas Sempre offline.`
        : 'Listas Sempre offline reavaliadas: nenhuma cópia pendente nova.';
      this.toast(this.downloadsNote);
      this.renderView();
    });

    document.getElementById('btn-downloads-open-integrations')?.addEventListener('click', () => {
      this.navigateTo('integrations');
    });

    // Lotes rápidos (fila, biblioteca, listas sempre offline)
    const runBatch = async (tracks, label, sourceKind = 'manual', playlistId = null) => {
      try {
        this.downloadsNote = '';
        await this.offlineDownloads.enqueueTracks(tracks, {
          label,
          expectedScopeId: currentScopeId,
          sourceKind,
          playlistId,
        });
        this.reconcileLibraryWithOfflineCopies();
        this.renderView();
      } catch (err) {
        this.downloadsNote = err instanceof OfflineDownloadError ? err.message : 'Não foi possível iniciar o lote de downloads.';
        this.toast(this.downloadsNote);
        this.renderView();
      }
    };

    document.getElementById('btn-downloads-queue')?.addEventListener('click', () => {
      runBatch(report.queue.downloadCandidates, 'Fila atual (Modo Viagem 2.0)', 'queue');
    });
    document.getElementById('btn-downloads-library')?.addEventListener('click', () => {
      runBatch(report.sessionOnlyLibraryTracks, 'Biblioteca aberta (Modo Viagem 2.0)', 'library');
    });
    document.getElementById('btn-downloads-always-offline-run')?.addEventListener('click', () => {
      runBatch(report.alwaysOfflinePendingDownloadTracks, 'Listas Sempre offline', 'always_offline_playlist');
    });

    // Controles do lote: pausar, continuar, cancelar, repetir falhas, limpar resumo
    document.getElementById('btn-downloads-pause')?.addEventListener('click', () => {
      this.offlineDownloads.pauseBatch();
      this.toast('Lote de downloads pausado.');
      this.renderView();
    });
    document.getElementById('btn-downloads-resume')?.addEventListener('click', async () => {
      try {
        await this.offlineDownloads.resumeBatch({ expectedScopeId: currentScopeId });
        this.reconcileLibraryWithOfflineCopies();
        this.renderView();
      } catch (err) {
        this.toast(err instanceof OfflineDownloadError ? err.message : 'Não foi possível continuar o lote.');
      }
    });
    document.getElementById('btn-downloads-cancel')?.addEventListener('click', () => {
      this.offlineDownloads.cancelBatch();
      this.toast('Lote de downloads cancelado.');
      this.renderView();
    });
    document.getElementById('btn-downloads-retry')?.addEventListener('click', async () => {
      try {
        const res = await this.offlineDownloads.retryFailed({
          libraryById: this.byRecordingId,
          expectedScopeId: currentScopeId,
        });
        if (!res.ok) {
          this.toast('Reabra os arquivos locais ausentes para repetir as falhas.');
        }
        this.reconcileLibraryWithOfflineCopies();
        this.renderView();
      } catch (err) {
        this.toast(err instanceof OfflineDownloadError ? err.message : 'Não foi possível repetir as falhas.');
      }
    });
    document.getElementById('btn-downloads-clear-batch')?.addEventListener('click', () => {
      this.offlineDownloads.clearBatchSummary();
      this.renderView();
    });

    // Listas importadas Sempre offline
    this.el.viewContent.querySelectorAll('[data-dl-playlist]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const pl = report.playlists.find((p) => p.id === btn.dataset.dlPlaylist);
        if (pl && pl.downloadCandidates.length) {
          runBatch(pl.downloadCandidates, `Playlist "${pl.name}"`, 'playlist', pl.id);
        }
      });
    });

    this.el.viewContent.querySelectorAll('[data-toggle-always-offline]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const pl = report.playlists.find((p) => p.id === btn.dataset.toggleAlwaysOffline);
        if (!pl) return;
        if (!pl.alwaysOffline && !consentGranted) {
          this.downloadsConsentConfirmOpen = true;
          this.downloadsNote = 'Autorize primeiro as cópias no IndexedDB para ativar Sempre offline.';
          this.renderView();
          return;
        }
        this.downloadsPlaylistConfirm = {
          playlistId: pl.id,
          name: pl.name,
          enable: !pl.alwaysOffline,
        };
        this.renderView();
      });
    });

    document.getElementById('btn-downloads-cancel-playlist-rule')?.addEventListener('click', () => {
      this.downloadsPlaylistConfirm = null;
      this.renderView();
    });
    document.getElementById('btn-downloads-confirm-playlist-rule')?.addEventListener('click', async () => {
      const pending = this.downloadsPlaylistConfirm;
      if (!pending) return;
      try {
        this.offlineDownloads.setPlaylistAlwaysOffline(
          { id: pending.playlistId, name: pending.name },
          pending.enable,
          { confirmed: true, expectedScopeId: currentScopeId },
        );
        this.downloadsPlaylistConfirm = null;
        this.downloadsNote = pending.enable
          ? `Playlist "${pending.name}" marcada como Sempre offline em ${scope.label}.`
          : `Regra Sempre offline desativada para "${pending.name}".`;
        this.toast(this.downloadsNote);
        if (pending.enable) {
          await this.reevaluateAlwaysOffline({ render: false });
        }
        this.renderView();
      } catch (err) {
        this.downloadsNote = err instanceof OfflineDownloadError ? err.message : 'Não foi possível salvar a regra da playlist.';
        this.toast(this.downloadsNote);
        this.renderView();
      }
    });

    // Tocar somente offline (confirmado, preservando fila anterior e A B A)
    document.getElementById('btn-downloads-request-play-offline')?.addEventListener('click', () => {
      this.downloadsPlayOfflineConfirmOpen = true;
      this.renderView();
    });
    document.getElementById('btn-downloads-cancel-play-offline')?.addEventListener('click', () => {
      this.downloadsPlayOfflineConfirmOpen = false;
      this.renderView();
    });
    document.getElementById('btn-downloads-confirm-play-offline')?.addEventListener('click', async () => {
      const res = applyConfirmedOfflinePlayback(this.queue, playOfflinePlan, {
        confirmed: true,
        trackToQueueItem: (t) => this.trackToQueueItem(t),
      });
      this.downloadsPlayOfflineConfirmOpen = false;
      if (!res.ok) {
        this.toast('Nenhuma cópia offline disponível na fila atual.');
        this.renderView();
        return;
      }
      await this.loadCurrentTrack({ autoplay: true });
      this.persistCheckpoint(true);
      this.pushConnectState(true);
      this.updateBadges();
      this.toast(
        res.preservedPreviousQueue
          ? `Tocando ${res.appliedCount} ocorrência(s) offline. Fila anterior preservada em Sessões e retomada.`
          : `Tocando ${res.appliedCount} ocorrência(s) offline.`,
      );
      this.renderView();
    });

    // Reproduzir cópia offline diretamente do IndexedDB (funciona após reinício sem reabrir arquivos)
    this.el.viewContent.querySelectorAll('[data-play-offline-rec]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const recId = btn.dataset.playOfflineRec;
        this.reconcileLibraryWithOfflineCopies();
        const track = this.byRecordingId.get(recId);
        if (!track) return;
        this.queue.setQueue([this.trackToQueueItem(track)], 0, {
          saveCurrentLabel: this.queue.queue.length > 0 ? 'Antes de tocar cópia offline' : null,
          offlineOnly: true,
        });
        await this.loadCurrentTrack({ autoplay: true });
        this.persistCheckpoint(true);
        this.pushConnectState(true);
        this.toast(`Tocando cópia offline "${track.title}".`);
      });
    });

    // Remoção individual (somente cópias gerenciadas após confirmação)
    this.el.viewContent.querySelectorAll('[data-request-remove-copy]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.downloadsRemoveConfirmId = btn.dataset.requestRemoveCopy;
        this.downloadsClearAllConfirmOpen = false;
        this.renderView();
      });
    });
    document.getElementById('btn-downloads-cancel-remove')?.addEventListener('click', () => {
      this.downloadsRemoveConfirmId = null;
      this.renderView();
    });
    document.getElementById('btn-downloads-confirm-remove')?.addEventListener('click', async (e) => {
      const recId = e.currentTarget.dataset.confirmRemoveRec;
      try {
        const wasCurrentOffline = this.currentPlaybackFromOffline && this.queue.current?.recordingId === recId;
        await this.offlineDownloads.removeManagedCopy(recId, {
          confirmed: true,
          expectedScopeId: currentScopeId,
        });
        if (wasCurrentOffline) {
          this.audio.clear();
          this.currentPlaybackFromOffline = false;
          this.currentPlaybackScopeId = null;
          this.playbackStatus = 'idle';
        }
        this.downloadsRemoveConfirmId = null;
        this.reconcileLibraryWithOfflineCopies();
        this.reevaluateIntegrations({ render: false });
        this.downloadsNote = 'Cópia gerenciada removida do IndexedDB. O arquivo original não foi alterado.';
        this.toast(this.downloadsNote);
        this.renderAll();
      } catch (err) {
        this.toast(err instanceof OfflineDownloadError ? err.message : 'Não foi possível remover a cópia.');
      }
    });

    // Remoção de todas as cópias gerenciadas do escopo ativo (após confirmação)
    document.getElementById('btn-downloads-request-clear-all')?.addEventListener('click', () => {
      this.downloadsClearAllConfirmOpen = true;
      this.downloadsRemoveConfirmId = null;
      this.renderView();
    });
    document.getElementById('btn-downloads-cancel-clear-all')?.addEventListener('click', () => {
      this.downloadsClearAllConfirmOpen = false;
      this.renderView();
    });
    document.getElementById('btn-downloads-confirm-clear-all')?.addEventListener('click', async () => {
      try {
        const res = await this.offlineDownloads.removeAllManagedCopies({
          confirmed: true,
          expectedScopeId: currentScopeId,
        });
        if (this.currentPlaybackFromOffline) {
          this.audio.clear();
          this.currentPlaybackFromOffline = false;
          this.currentPlaybackScopeId = null;
          this.playbackStatus = 'idle';
        }
        this.downloadsClearAllConfirmOpen = false;
        this.reconcileLibraryWithOfflineCopies();
        this.reevaluateIntegrations({ render: false });
        this.downloadsNote = `${res.removedCount} cópia(s) gerenciada(s) removida(s) de ${scope.label}.`;
        this.toast(this.downloadsNote);
        this.renderAll();
      } catch (err) {
        this.toast(err instanceof OfflineDownloadError ? err.message : 'Não foi possível limpar as cópias deste escopo.');
      }
    });
  }

  toast(msg) {
    this.el.toast.textContent = msg;
    this.el.toast.hidden = false;
    clearTimeout(this._toastTimer);
    this._toastTimer = setTimeout(() => {
      this.el.toast.hidden = true;
    }, 3600);
  }
}

if (typeof window !== 'undefined') window.ouviraWeb = new OuviraWebApp();
