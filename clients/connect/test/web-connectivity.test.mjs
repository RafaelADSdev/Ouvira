/**
 * Testes automatizados de Ouvira Web 0.7.0 (docs/contrato-0.7.0.md):
 * - Seleção para amigos v1 (.ouvira.json): formato exato, privacidade, limites, exportação confirmada,
 *   Web Share API opcional, importação com prévia, associação segura, revalidação de perfil e preservação da fila.
 * - Reprodução remota progressiva via Remote Playback API do navegador: gesto do usuário, estados reais,
 *   fallback de arquivos locais e orientação para Chromecast no Android (sem simular casting nem scripts externos).
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { QueueEngine } from '../../web/src/logic.mjs';
import { WEB_VERSION } from '../../web/src/sync-contract.mjs';
import {
  FRIEND_SELECTION_EXT,
  FRIEND_SELECTION_FORMAT,
  FRIEND_SELECTION_MAX_BYTES,
  FRIEND_SELECTION_MAX_ITEMS,
  FRIEND_SELECTION_MAX_MS,
  FRIEND_SELECTION_MAX_NAME_LEN,
  FRIEND_SELECTION_VERSION,
  applyConfirmedFriendSelection,
  buildFriendSelectionDraftFromQueue,
  canShareFriendSelectionFile,
  containsForbiddenFriendData,
  makeFriendSelectionFileName,
  parseFriendSelectionInput,
  planFriendSelectionImport,
  serializeFriendSelection,
  shareFriendSelectionFile,
  validateFriendSelectionDocument,
  validateFriendSelectionName,
} from '../../web/src/friend-selection.mjs';
import {
  REMOTE_PLAYBACK_FALLBACK_TEXT,
  RemotePlaybackController,
  formatRemotePlaybackErrorPt,
} from '../../web/src/remote-playback.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..', '..', 'web');

function createFakeAudioWithRemote({
  withRemote = true,
  disableRemotePlayback = false,
  src = '',
  watchError = null,
  promptImpl = null,
} = {}) {
  const audioListeners = new Map();
  const remoteListeners = new Map();
  let watchCallback = null;
  let watchIdCounter = 0;
  const cancelledWatchIds = [];

  const emit = (map, type, event = {}) => {
    for (const handler of map.get(type) || []) handler(event);
  };

  const remote = withRemote
    ? {
        state: 'disconnected',
        addEventListener(type, fn) {
          if (!remoteListeners.has(type)) remoteListeners.set(type, new Set());
          remoteListeners.get(type).add(fn);
        },
        removeEventListener(type, fn) {
          remoteListeners.get(type)?.delete(fn);
        },
        async watchAvailability(cb) {
          if (watchError) throw watchError;
          watchCallback = cb;
          watchIdCounter += 1;
          return watchIdCounter;
        },
        async cancelWatchAvailability(id) {
          cancelledWatchIds.push(id);
          watchCallback = null;
        },
        async prompt() {
          if (promptImpl) return promptImpl(remote, (type) => emit(remoteListeners, type));
        },
      }
    : undefined;

  const audio = {
    src,
    currentSrc: src,
    disableRemotePlayback,
    remote,
    addEventListener(type, fn) {
      if (!audioListeners.has(type)) audioListeners.set(type, new Set());
      audioListeners.get(type).add(fn);
    },
    removeEventListener(type, fn) {
      audioListeners.get(type)?.delete(fn);
    },
  };

  return {
    audio,
    remote,
    cancelledWatchIds,
    setSrc(nextSrc) {
      audio.src = nextSrc;
      audio.currentSrc = nextSrc;
      emit(audioListeners, nextSrc ? 'loadedmetadata' : 'emptied');
    },
    fireAvailability(available) {
      watchCallback?.(available);
    },
    fireRemoteEvent(type, nextState) {
      if (remote && nextState) remote.state = nextState;
      emit(remoteListeners, type);
    },
  };
}

// =========================================================================
// 1. Seleção para amigos v1: contrato exato, privacidade e limites
// =========================================================================

test('0.7.0 Seleção para amigos v1: aceita exemplo do contrato e bloqueia campos extras, limites e vazamentos', () => {
  assert.equal(WEB_VERSION, '0.9.0');

  const contractJson = '{"format":"ouvira-selection","version":1,"name":"Encontro","items":[{"title":"Brisa","artist":"Lia","album":"","durationMs":123000}]}';
  const parsed = parseFriendSelectionInput(contractJson);
  assert.equal(parsed.ok, true);
  assert.deepEqual(parsed.document, {
    format: FRIEND_SELECTION_FORMAT,
    version: FRIEND_SELECTION_VERSION,
    name: 'Encontro',
    items: [{ title: 'Brisa', artist: 'Lia', album: '', durationMs: 123000 }],
  });

  // Nome 1..64 caracteres
  assert.equal(validateFriendSelectionName('A').ok, true);
  assert.equal(validateFriendSelectionName('A'.repeat(FRIEND_SELECTION_MAX_NAME_LEN)).ok, true);
  assert.equal(validateFriendSelectionName('   ').ok, false);
  assert.equal(validateFriendSelectionName('A'.repeat(FRIEND_SELECTION_MAX_NAME_LEN + 1)).ok, false);

  // Títulos legítimos em pt-BR e inglês não são bloqueados erroneamente
  assert.equal(containsForbiddenFriendData('Coração (Ao Vivo)'), false);
  assert.equal(containsForbiddenFriendData('Secret Garden'), false);
  assert.equal(containsForbiddenFriendData('Noite de Verão - Parte 2'), false);

  // Bloqueio estrito de privacidade (caminhos, URLs, e-mails, tokens, IDs, caracteres bidi)
  const forbiddenValues = [
    'C:\\Users\\Lia\\Brisa.mp3',
    '/storage/emulated/0/Music/Brisa.mp3',
    '../privado/faixa.mp3',
    'https://drive.google.com/file/d/abc',
    'content://com.android.externalstorage/music',
    'amiga@exemplo.invalid',
    'Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.assinatura',
    'access_token=segredo123',
    '11111111-1111-4111-8111-111111111111',
    'rec_local_12345',
    'web-local:abc123',
    'a3f8c901b2d4e5f60718293a4b5c6d7e', // hash/ID hexadecimal longo
    'Brisa\u202Egpj.exe',
  ];
  for (const sample of forbiddenValues) {
    assert.equal(containsForbiddenFriendData(sample), true, `Deveria bloquear: ${sample}`);
    const badDoc = {
      format: 'ouvira-selection',
      version: 1,
      name: 'Encontro',
      items: [{ title: sample, artist: 'Lia', album: '', durationMs: 120_000 }],
    };
    assert.equal(validateFriendSelectionDocument(badDoc).ok, false, `Documento deveria rejeitar: ${sample}`);
  }

  // Rejeita campos extras na raiz e no item (áudio, capa, chave, localização, ID)
  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-selection',
    version: 1,
    name: 'Encontro',
    items: [{ title: 'Brisa', artist: 'Lia', album: '', durationMs: 123000 }],
    location: 'SP',
  }).ok, false);

  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-selection',
    version: 1,
    name: 'Encontro',
    items: [{ title: 'Brisa', artist: 'Lia', album: '', durationMs: 123000, cover: 'data:image/png;base64,AA==' }],
  }).ok, false);

  // Rejeita formato/versão errados, lista vazia, >500 itens, duração inválida e texto >200
  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-library',
    version: 1,
    name: 'Encontro',
    items: [{ title: 'Brisa', artist: 'Lia', album: '', durationMs: 123000 }],
  }).ok, false);
  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-selection',
    version: 2,
    name: 'Encontro',
    items: [{ title: 'Brisa', artist: 'Lia', album: '', durationMs: 123000 }],
  }).ok, false);
  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-selection',
    version: 1,
    name: 'Encontro',
    items: [],
  }).ok, false);

  const tooMany = Array.from({ length: FRIEND_SELECTION_MAX_ITEMS + 1 }, (_, i) => ({
    title: `Faixa ${i + 1}`,
    artist: 'Lia',
    album: '',
    durationMs: 60_000,
  }));
  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-selection',
    version: 1,
    name: 'Encontro',
    items: tooMany,
  }).ok, false);

  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-selection',
    version: 1,
    name: 'Encontro',
    items: [{ title: 'Brisa', artist: 'Lia', album: '', durationMs: -1 }],
  }).ok, false);
  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-selection',
    version: 1,
    name: 'Encontro',
    items: [{ title: 'Brisa', artist: 'Lia', album: '', durationMs: FRIEND_SELECTION_MAX_MS + 1 }],
  }).ok, false);
  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-selection',
    version: 1,
    name: 'Encontro',
    items: [{ title: 'Brisa', artist: 'Lia', album: '', durationMs: 12.5 }],
  }).ok, false);
  assert.equal(validateFriendSelectionDocument({
    format: 'ouvira-selection',
    version: 1,
    name: 'Encontro',
    items: [{ title: 'T'.repeat(201), artist: 'Lia', album: '', durationMs: 1000 }],
  }).ok, false);

  // Rejeita UTF-8 inválido e arquivo > 256 KiB
  const badUtf8 = new Uint8Array([0xff, 0xfe, 0x00]);
  assert.equal(parseFriendSelectionInput(badUtf8).code, 'INVALID_UTF8');

  const hugeBytes = new Uint8Array(FRIEND_SELECTION_MAX_BYTES + 1).fill(0x20);
  assert.equal(parseFriendSelectionInput(hugeBytes).code, 'FILE_TOO_LARGE');

  // Nome de arquivo exportado seguro sempre termina em .ouvira.json
  assert.equal(makeFriendSelectionFileName('Encontro de Verão!'), `encontro-de-verao${FRIEND_SELECTION_EXT}`);
  assert.equal(makeFriendSelectionFileName('   '), `selecao-ouvira${FRIEND_SELECTION_EXT}`);
});

// =========================================================================
// 2. Exportação com prévia/confirmação da fila e Web Share API opcional
// =========================================================================

test('0.7.0 Exportação exige confirmação, remove dados privados, preserva A–B–A e suporta Web Share opcional', async () => {
  const q = new QueueEngine();
  q.setQueue([
    {
      recordingId: 'rec_brisa',
      sourceRefId: 'web-local:rec_brisa',
      title: 'Brisa',
      artist: 'Lia',
      album: '',
      durationMs: 123_000,
      file: { name: 'C:\\Musicas\\Brisa.mp3' },
      coverTint: 'linear-gradient(...)',
    },
    {
      recordingId: 'rec_mar',
      sourceRefId: 'web-local:rec_mar',
      title: 'Maré Alta',
      artist: 'Caio',
      album: 'Verão',
      durationMs: 205_000,
    },
    {
      recordingId: 'rec_brisa',
      sourceRefId: 'web-local:rec_brisa',
      title: 'Brisa',
      artist: 'Lia',
      album: '',
      durationMs: 123_000,
    },
  ], 0);

  const draft = buildFriendSelectionDraftFromQueue(q, { name: 'Encontro' });
  assert.equal(draft.ok, true);
  assert.equal(draft.items.length, 3);
  assert.deepEqual(draft.items.map((x) => x.title), ['Brisa', 'Maré Alta', 'Brisa']);

  // Bloqueia exportação sem confirmação
  const blocked = serializeFriendSelection(draft, { confirmed: false });
  assert.equal(blocked.ok, false);
  assert.equal(blocked.code, 'CONFIRMATION_REQUIRED');

  // Exporta JSON exato com confirmação
  const exported = serializeFriendSelection(draft, { confirmed: true });
  assert.equal(exported.ok, true);
  assert.equal(exported.fileName, 'encontro.ouvira.json');
  const roundtrip = JSON.parse(exported.json);
  assert.deepEqual(Object.keys(roundtrip), ['format', 'version', 'name', 'items']);
  assert.deepEqual(Object.keys(roundtrip.items[0]), ['title', 'artist', 'album', 'durationMs']);
  assert.equal(roundtrip.format, 'ouvira-selection');
  assert.equal(roundtrip.version, 1);
  assert.equal(roundtrip.items[0].title, 'Brisa');
  assert.equal(roundtrip.items[2].title, 'Brisa');

  // Web Share API indisponível
  assert.equal(canShareFriendSelectionFile({ navigatorImpl: {} }), false);
  const noShare = await shareFriendSelectionFile(exported, { navigatorImpl: {} });
  assert.equal(noShare.ok, false);
  assert.equal(noShare.unsupported, true);

  // Web Share API compatível com arquivo
  let sharedPayload = null;
  class FakeFile {
    constructor(parts, name, opts) {
      this.parts = parts;
      this.name = name;
      this.type = opts?.type || '';
    }
  }
  const fakeNav = {
    canShare({ files }) {
      return Array.isArray(files) && files.length === 1 && files[0].name.endsWith('.ouvira.json');
    },
    async share(payload) {
      sharedPayload = payload;
    },
  };
  assert.equal(canShareFriendSelectionFile({ navigatorImpl: fakeNav, FileCtor: FakeFile }), true);
  const shared = await shareFriendSelectionFile(exported, { navigatorImpl: fakeNav, FileCtor: FakeFile });
  assert.equal(shared.ok, true);
  assert.equal(sharedPayload.files[0].name, 'encontro.ouvira.json');
  assert.equal(sharedPayload.files[0].parts[0], exported.json);

  // Cancelamento (AbortError) tratado sem falha ruidosa
  const abortNav = {
    canShare: () => true,
    async share() {
      const err = new Error('Cancelado');
      err.name = 'AbortError';
      throw err;
    },
  };
  const aborted = await shareFriendSelectionFile(exported, { navigatorImpl: abortNav, FileCtor: FakeFile });
  assert.equal(aborted.ok, false);
  assert.equal(aborted.cancelled, true);
});

// =========================================================================
// 3. Importação com prévia, associação segura, perfil revalidado e fila preservada
// =========================================================================

test('0.7.0 Importação funciona no visitante sem servidor, exige confirmação/perfil e preserva fila anterior e A–B–A', () => {
  const origFetch = globalThis.fetch;
  globalThis.fetch = () => {
    throw new Error('Rede proibida na Seleção para amigos v1');
  };

  try {
    const imported = parseFriendSelectionInput(JSON.stringify({
      format: 'ouvira-selection',
      version: 1,
      name: 'Trilha A-B-A',
      items: [
        { title: 'Brisa', artist: 'Lia', album: '', durationMs: 123_000 },
        { title: 'Farol', artist: 'Sol', album: 'Norte', durationMs: 180_000 },
        { title: 'Brisa', artist: 'Lia', album: '', durationMs: 123_000 },
      ],
    }));
    assert.equal(imported.ok, true);

    const localLibrary = [
      { recordingId: 'loc_brisa_1', title: 'Brisa', artist: 'Lia', album: 'Acústico', durationMs: 123_200, available: true },
      { recordingId: 'loc_brisa_2', title: 'Brisa', artist: 'Lia', album: 'Estúdio', durationMs: 123_100, available: true },
      { recordingId: 'loc_farol_remote', title: 'Farol', artist: 'Sol', album: 'Norte', durationMs: 180_000, remoteUrl: 'https://terceiro.invalid/farol.mp3' },
      { recordingId: 'loc_farol_ok', title: 'Farol (Versão Local)', artist: 'Sol', album: 'Norte', durationMs: 180_000, available: true },
    ];

    // Prévia inicial detecta ambiguidade (#1 e #3) e ausência (#2, pois remoteUrl foi bloqueada)
    const initialPlan = planFriendSelectionImport(imported.document, localLibrary);
    assert.equal(initialPlan.ok, true);
    assert.equal(initialPlan.canApply, false);
    assert.equal(initialPlan.ambiguousCount, 2);
    assert.equal(initialPlan.missingCount, 1);

    // Tentar associar faixa remota não autorizada é ignorado com segurança
    const unsafeAttempt = planFriendSelectionImport(imported.document, localLibrary, {
      resolutions: { 0: 'loc_brisa_1', 1: 'loc_farol_remote', 2: 'loc_brisa_2' },
    });
    assert.equal(unsafeAttempt.canApply, false);
    assert.equal(unsafeAttempt.entries[1].status, 'missing');

    // Associação manual segura por ocorrência (permite A–B–A com ocorrências independentes)
    const safeResolutions = { 0: 'loc_brisa_1', 1: 'loc_farol_ok', 2: 'loc_brisa_1' };
    const readyPlan = planFriendSelectionImport(imported.document, localLibrary, {
      resolutions: safeResolutions,
    });
    assert.equal(readyPlan.ok, true);
    assert.equal(readyPlan.canApply, true);
    assert.equal(readyPlan.matchedCount, 3);

    // Fila atual que deve ser preservada
    const queue = new QueueEngine();
    queue.setQueue([
      { recordingId: 'old_1', title: 'Antiga 1', artist: 'Ana', durationMs: 90_000 },
      { recordingId: 'old_2', title: 'Antiga 2', artist: 'Beto', durationMs: 110_000 },
    ], 1);
    queue.positionMs = 34_500;

    const guestToken = Object.freeze({ key: 'guest', scopeId: 'guest' });
    const profileToken = Object.freeze({ key: 'profile:ana', scopeId: 'profile_ana' });
    let activeToken = guestToken;

    // Bloqueia sem confirmação
    const noConfirm = applyConfirmedFriendSelection({
      queueEngine: queue,
      selectionDoc: imported.document,
      localLibrary,
      resolutions: safeResolutions,
      confirmed: false,
      expectedScopeToken: guestToken,
      getCurrentScopeToken: () => activeToken,
    });
    assert.equal(noConfirm.ok, false);
    assert.equal(noConfirm.code, 'CONFIRMATION_REQUIRED');
    assert.deepEqual(queue.queue.map((x) => x.recordingId), ['old_1', 'old_2']);

    // Bloqueia quando perfil/escopo mudou desde a prévia
    activeToken = profileToken;
    const scopeChanged = applyConfirmedFriendSelection({
      queueEngine: queue,
      selectionDoc: imported.document,
      localLibrary,
      resolutions: safeResolutions,
      confirmed: true,
      expectedScopeToken: guestToken,
      getCurrentScopeToken: () => activeToken,
    });
    assert.equal(scopeChanged.ok, false);
    assert.equal(scopeChanged.code, 'SCOPE_CHANGED');
    assert.deepEqual(queue.queue.map((x) => x.recordingId), ['old_1', 'old_2']);

    // Aplica com confirmação, escopo revalidado e todas as ocorrências autorizadas
    activeToken = guestToken;
    const applied = applyConfirmedFriendSelection({
      queueEngine: queue,
      selectionDoc: imported.document,
      localLibrary,
      resolutions: safeResolutions,
      confirmed: true,
      expectedScopeToken: guestToken,
      getCurrentScopeToken: () => activeToken,
      currentPositionMs: 42_000,
    });
    assert.equal(applied.ok, true);
    assert.equal(applied.appliedCount, 3);
    assert.deepEqual(queue.queue.map((x) => x.recordingId), ['loc_brisa_1', 'loc_farol_ok', 'loc_brisa_1']);
    assert.notEqual(queue.queue[0].occurrenceId, queue.queue[2].occurrenceId);
    assert.ok(applied.previousSnapshotId);

    // Restaura a fila anterior preservada com posição exata
    const restored = queue.restoreSnapshot(applied.previousSnapshotId);
    assert.ok(restored);
    assert.deepEqual(queue.queue.map((x) => x.recordingId), ['old_1', 'old_2']);
    assert.equal(queue.currentIndex, 1);
    assert.equal(queue.positionMs, 42_000);
  } finally {
    globalThis.fetch = origFetch;
  }
});

// =========================================================================
// 4. Remote Playback API progressiva, gesto, status reais e fallback Android
// =========================================================================

test('0.7.0 Remote Playback API: fallback sem suporte, estados reais por eventos, gesto e erros locais', async () => {
  // 4.1 Sem suporte no navegador: nunca simula conexão
  const unsupported = createFakeAudioWithRemote({ withRemote: false, src: 'blob:http://localhost/faixa' });
  const ctrlUnsupported = new RemotePlaybackController({ audioElement: unsupported.audio });
  const snapUnsupported = ctrlUnsupported.getSnapshot();
  assert.equal(snapUnsupported.supported, false);
  assert.equal(snapUnsupported.state, 'unsupported');
  assert.equal(snapUnsupported.canPrompt, false);
  assert.match(snapUnsupported.fallbackMessage, /Chromecast/i);
  assert.match(snapUnsupported.fallbackMessage, /Android/i);
  const resUnsupported = await ctrlUnsupported.promptReceiver();
  assert.equal(resUnsupported.ok, false);
  assert.equal(resUnsupported.code, 'UNSUPPORTED');
  assert.equal(ctrlUnsupported.getSnapshot().state, 'unsupported');
  ctrlUnsupported.dispose();

  // 4.2 Desativado via disableRemotePlayback
  const disabledFx = createFakeAudioWithRemote({ withRemote: true, disableRemotePlayback: true, src: 'blob:http://localhost/faixa' });
  const ctrlDisabled = new RemotePlaybackController({ audioElement: disabledFx.audio });
  assert.equal(ctrlDisabled.getSnapshot().disabled, true);
  assert.equal(ctrlDisabled.getSnapshot().supported, false);
  assert.equal(ctrlDisabled.getSnapshot().canPrompt, false);
  ctrlDisabled.dispose();

  // 4.3 Compatível: watchAvailability, exigência de faixa carregada, prompt por gesto e eventos reais
  const events = [];
  let promptCalls = 0;
  const fx = createFakeAudioWithRemote({
    withRemote: true,
    src: '',
    promptImpl: async (remote, emitRemote) => {
      promptCalls += 1;
      remote.state = 'connecting';
      emitRemote('connecting');
      remote.state = 'connected';
      emitRemote('connect');
    },
  });
  const ctrl = new RemotePlaybackController({
    audioElement: fx.audio,
    onChange: (snap) => events.push(snap.state),
  });

  assert.equal(ctrl.getSnapshot().supported, true);
  assert.equal(ctrl.getSnapshot().state, 'disconnected');
  assert.equal(ctrl.getSnapshot().canPrompt, false); // Sem faixa carregada ainda

  const noMedia = await ctrl.promptReceiver();
  assert.equal(noMedia.ok, false);
  assert.equal(noMedia.code, 'NO_MEDIA');
  assert.equal(promptCalls, 0);

  // Carrega faixa local (blob:) e detecta receptor via watchAvailability
  fx.setSrc('blob:http://127.0.0.1/local-track');
  fx.fireAvailability(true);
  assert.equal(ctrl.getSnapshot().hasTrack, true);
  assert.equal(ctrl.getSnapshot().sourceIsLocalBlob, true);
  assert.equal(ctrl.getSnapshot().availability, 'available');
  assert.equal(ctrl.getSnapshot().canPrompt, true);

  // Usuário aciona botão por gesto -> prompt real -> connecting -> connected
  const prompted = await ctrl.promptReceiver();
  assert.equal(prompted.ok, true);
  assert.equal(promptCalls, 1);
  assert.equal(ctrl.getSnapshot().state, 'connected');

  // Receptor desconecta -> estado real volta para disconnected
  fx.fireRemoteEvent('disconnect', 'disconnected');
  assert.equal(ctrl.getSnapshot().state, 'disconnected');
  assert.ok(events.includes('connecting'));
  assert.ok(events.includes('connected'));

  ctrl.dispose();
  assert.equal(fx.cancelledWatchIds.length, 1);

  // 4.4 Erro NotSupportedError para blob: local e watchAvailability NotSupportedError -> fallback honesto
  const watchNotSupported = new Error('watchAvailability não suportado');
  watchNotSupported.name = 'NotSupportedError';
  const promptNotSupported = new Error('blob não suportado');
  promptNotSupported.name = 'NotSupportedError';

  const localLimitFx = createFakeAudioWithRemote({
    withRemote: true,
    src: 'blob:http://127.0.0.1/local-track',
    watchError: watchNotSupported,
    promptImpl: async () => {
      throw promptNotSupported;
    },
  });
  const ctrlLimit = new RemotePlaybackController({ audioElement: localLimitFx.audio });
  await Promise.resolve(); // flush watchAvailability rejection
  assert.equal(ctrlLimit.getSnapshot().availability, 'unmonitored');
  assert.equal(ctrlLimit.getSnapshot().canPrompt, true);
  const failed = await ctrlLimit.promptReceiver();
  assert.equal(failed.ok, false);
  assert.equal(failed.code, 'NotSupportedError');
  assert.equal(ctrlLimit.getSnapshot().state, 'disconnected');
  assert.match(failed.message, /blob:/i);
  assert.match(failed.message, /Chromecast/i);
  assert.match(failed.message, /Android/i);
  assert.match(formatRemotePlaybackErrorPt({ name: 'NotFoundError' }), /Nenhum receptor/i);
  assert.match(REMOTE_PLAYBACK_FALLBACK_TEXT, /nunca são expostos na rede/i);
  ctrlLimit.dispose();
});

// =========================================================================
// 5. Privacidade, UI acessível pt-BR e ausência de rede/scripts externos
// =========================================================================

test('0.7.0 Módulos 0.7.0 sem rede/disco, sem scripts externos e UI acessível em pt-BR', async () => {
  const [indexHtml, remoteHtml, friendSrc, friendViewSrc, remotePlaySrc, audioCenterSrc, appSrc] = await Promise.all([
    fs.readFile(path.join(WEB_DIR, 'index.html'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'remote.html'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'friend-selection.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'friend-selection-view.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'remote-playback.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'audio-center.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'app.mjs'), 'utf8'),
  ]);

  const stripComments = (src) => src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');
  const combinedNewCode = stripComments(`${friendSrc}\n${friendViewSrc}\n${remotePlaySrc}`);

  // Zero chamadas de rede e zero gravação em disco nos módulos novos
  assert.equal(/\bfetch\b|\bXMLHttpRequest\b|\bWebSocket\b|\bEventSource\b|\bsendBeacon\b/.test(combinedNewCode), false);
  assert.equal(/\blocalStorage\b|\bsessionStorage\b|\bindexedDB\b/.test(combinedNewCode), false);

  // Zero scripts externos (ex.: Cast SDK do Google / CDNs) no HTML
  assert.equal(/<script[^>]+src=["']https?:\/\//i.test(indexHtml + remoteHtml), false);
  assert.equal(/gstatic\.com|cast_sender/i.test(indexHtml + remoteHtml + combinedNewCode + appSrc), false);

  // UI acessível em pt-BR: Seleção para amigos v1 + Remote Playback API
  assert.match(indexHtml, /id="friend-selection-picker"/);
  assert.match(indexHtml, /id="btn-remote-playback"/);
  assert.match(indexHtml, /id="remote-playback-status"/);
  assert.match(indexHtml, /id="remote-playback-note"/);
  assert.match(friendViewSrc, /id="friend-export-name"/);
  assert.match(friendViewSrc, /<label for="friend-export-name"/);
  assert.match(friendViewSrc, /id="friend-export-confirm"/);
  assert.match(friendViewSrc, /id="btn-friend-export-download"/);
  assert.match(friendViewSrc, /id="btn-friend-export-share"/);
  assert.match(friendViewSrc, /id="btn-friend-import-pick"/);
  assert.match(friendViewSrc, /id="friend-import-confirm"/);
  assert.match(friendViewSrc, /id="btn-friend-import-apply"/);
  assert.match(friendViewSrc, /id="btn-friend-restore-previous"/);
  assert.match(audioCenterSrc, /id="btn-audio-remote-playback"/);
  assert.match(audioCenterSrc, /Remote Playback API/);
  assert.match(appSrc, /FriendSelectionView/);
  assert.match(appSrc, /RemotePlaybackController/);
  assert.match(appSrc, /btn-open-friend-selection-from-queue/);
});
