import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { QueueEngine } from '../../web/src/logic.mjs';
import { WEB_VERSION } from '../../web/src/sync-contract.mjs';
import {
  IMPORT_BACKUP_FORMAT,
  IMPORT_BACKUP_VERSION,
  IMPORT_LIMIT_BYTES,
  INTEGRATIONS_STORAGE_PREFIX,
  ImportFileError,
  ImportMatchKind,
  ImportMatcher,
  PlaylistIntegrationsStore,
  applyConfirmedImportPlayback,
  createMemoryIntegrationsStorage,
  filterPlaylistEntries,
  filterSavedPlaylists,
  parseImportFile,
  planImportedPlaylistPlayback,
  readImportBackup,
  sha256Hex,
  songAsImportChoice,
  writeImportBackup,
} from '../../web/src/playlist-integrations.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..', '..', 'web');

test('0.2.6 versão e ausência total de rede no módulo playlist-integrations.mjs', async () => {
  assert.equal(WEB_VERSION, '0.3.0');

  // SHA-256 puro idêntico ao padrão FIPS 180-4 / Node crypto (compatível com Android ImportList.draft())
  for (const sample of ['', 'abc', 'Coração — Café 0.2.6']) {
    const expected = crypto.createHash('sha256').update(sample, 'utf8').digest('hex');
    assert.equal(sha256Hex(sample), expected);
  }

  const source = await fs.readFile(path.join(WEB_DIR, 'src', 'playlist-integrations.mjs'), 'utf8');
  const executable = source
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/\/\/.*$/gm, '');

  assert.equal(/\bfetch\b|\bXMLHttpRequest\b|\bWebSocket\b|\bEventSource\b|\bsendBeacon\b/.test(executable), false);

  // Garante em tempo de execução que nenhum parser ou store dispara rede
  const origFetch = globalThis.fetch;
  let fetchCalled = false;
  globalThis.fetch = () => {
    fetchCalled = true;
    throw new Error('Rede proibida na 0.2.6');
  };
  try {
    const doc = parseImportFile('Playlist1.json', JSON.stringify({
      playlists: [{
        name: 'Estrada',
        items: [{ track: { trackName: 'Vento Sul', artistName: 'Caio Serra', albumName: 'Horizonte', trackUri: 'spotify:track:1234567890123456789012' } }],
      }],
    }));
    const draft = doc.lists[0].draft();
    const store = new PlaylistIntegrationsStore({ storage: createMemoryIntegrationsStorage() });
    store.add(draft, { confirmed: true });
    assert.equal(fetchCalled, false);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test('0.2.6 Spotify JSON: múltiplos formatos, preservação de A B A e ausentes, rejeição de backup no parser de importação', () => {
  const spotifyTakeout = JSON.stringify({
    playlists: [
      {
        name: 'Viagem 2026',
        items: [
          {
            track: {
              trackName: 'Coração',
              artistName: 'Lina',
              albumName: 'Verão',
              duration_ms: 182_000,
              trackUri: 'spotify:track:ABCDEFGHIJKLMNOPQRSTUV',
            },
          },
          {
            track: {
              trackName: 'Faixa Removida',
              artistName: 'Desconhecido',
              albumName: '',
              duration_ms: 0,
            },
          },
          {
            localTrack: {
              name: 'Coração',
              artists: [{ name: 'Lina' }],
              album: { name: 'Verão' },
              duration_ms: 182_000,
            },
          },
        ],
      },
    ],
  });

  const parsed = parseImportFile('Playlist1.json', spotifyTakeout);
  assert.equal(parsed.kind, 'playlists');
  assert.equal(parsed.lists.length, 1);
  const draft = parsed.lists[0].draft();
  assert.match(draft.id, /^[0-9a-f]{64}$/);
  assert.equal(draft.name, 'Viagem 2026');
  assert.equal(draft.entries.length, 3);
  assert.equal(draft.entries[0].track.title, 'Coração');
  assert.equal(draft.entries[0].track.reference, 'spotify:track:ABCDEFGHIJKLMNOPQRSTUV');
  assert.equal(draft.entries[1].track.title, 'Faixa Removida');
  assert.equal(draft.entries[2].track.title, 'Coração');

  // Arquivo de backup Ouvira deve orientar o usuário a usar Restaurar backup
  const backupJson = writeImportBackup([draft]);
  assert.throws(
    () => parseImportFile('Ouvira-playlists.json', backupJson),
    (err) => err instanceof ImportFileError && /Restaurar backup/i.test(err.message),
  );
});

test('0.2.6 YouTube Takeout CSV: cabeçalho duplo de metadados, mapeamento de colunas, delimitadores e validação', () => {
  const takeoutCsv = [
    'Playlist ID,Channel ID,Time Created,Time Updated,Title,Description,Visibility',
    'PL12345,UC999,2026-01-01,2026-02-01,"Trilha do Carro","Sem rede",Private',
    '',
    'Video ID,Playlist Video Creation Timestamp,Video Title,Channel Title',
    'dQw4w9WgXcQ,2026-01-01,"Vento Sul","Caio Serra"',
    'abcDEF12345,2026-01-02,"Maré Alta","Nora Luz"',
    'dQw4w9WgXcQ,2026-01-03,"Vento Sul","Caio Serra"',
  ].join('\n');

  const doc = parseImportFile('minha-lista.csv', takeoutCsv);
  assert.equal(doc.kind, 'csv');
  assert.equal(doc.csv.name, 'Trilha do Carro');
  assert.equal(doc.csv.defaults.videoId, 0);
  assert.equal(doc.csv.defaults.title, 2);
  assert.equal(doc.csv.defaults.artist, 3);

  const built = doc.csv.buildPlaylist(doc.csv.defaults);
  const draft = built.draft();
  assert.equal(draft.name, 'Trilha do Carro');
  assert.equal(draft.entries.length, 3);
  assert.equal(draft.entries[0].track.reference, 'YouTube dQw4w9WgXcQ');
  assert.equal(draft.entries[0].track.title, 'Vento Sul');
  assert.equal(draft.entries[0].track.artist, 'Caio Serra');
  assert.equal(draft.entries[2].track.title, 'Vento Sul'); // A, B, A preservado

  // CSV com cabeçalhos genéricos e delimitador ';' exige mapeamento manual
  const customCsv = 'ColA;ColB;ColC\n"Noite Clara";"Caio Serra";"Horizonte"\n';
  const customDoc = parseImportFile('custom.csv', customCsv);
  assert.equal(customDoc.csv.defaults.title, -1);
  assert.throws(
    () => customDoc.csv.buildPlaylist({ title: -1, artist: 1, album: 2, videoId: -1 }),
    (err) => err instanceof ImportFileError && /título ou o ID do vídeo/i.test(err.message),
  );
  const mapped = customDoc.csv.buildPlaylist({ title: 0, artist: 1, album: 2, videoId: -1 }, 'Lista Mapeada').draft();
  assert.equal(mapped.name, 'Lista Mapeada');
  assert.equal(mapped.entries[0].track.title, 'Noite Clara');
  assert.equal(mapped.entries[0].track.artist, 'Caio Serra');
  assert.equal(mapped.entries[0].track.album, 'Horizonte');

  // Aspas abertas rejeitadas
  assert.throws(
    () => parseImportFile('broken.csv', 'Title,Artist\n"Sem fechar,Caio\n'),
    (err) => err instanceof ImportFileError && /aspas/i.test(err.message),
  );
});

test('0.2.6 M3U/M3U8 e segurança: aceita arquivos sem reter caminhos; rejeita HLS, streaming, tamanho > 8 MB e JSON profundo', () => {
  const m3uFiles = [
    '#EXTM3U',
    '#EXTINF:185,Caio Serra - Vento Sul',
    'C:\\Users\\Rafael\\Musicas\\Caio Serra - Vento Sul.mp3',
    '#EXTINF:200,Nora Luz - Maré Alta',
    '/home/rafael/music/Nora Luz - Maré Alta.flac',
    '#EXTINF:185,Caio Serra - Vento Sul',
    'file:///Users/rafael/Musicas/Caio%20Serra%20-%20Vento%20Sul.mp3',
  ].join('\n');

  const parsed = parseImportFile('carro.m3u8', m3uFiles);
  const draft = parsed.lists[0].draft();
  assert.equal(draft.entries.length, 3);
  assert.equal(draft.entries[0].track.title, 'Vento Sul');
  assert.equal(draft.entries[0].track.artist, 'Caio Serra');
  assert.equal(draft.entries[0].track.duration, 185_000);
  // Apenas basename, zero caminhos de sistema
  assert.equal(draft.entries[0].track.fileName, 'Caio Serra - Vento Sul.mp3');
  assert.equal(draft.entries[1].track.fileName, 'Nora Luz - Maré Alta.flac');
  assert.equal(draft.entries[2].track.fileName, 'Caio Serra - Vento Sul.mp3');
  assert.equal(JSON.stringify(draft).includes('C:\\'), false);
  assert.equal(JSON.stringify(draft).includes('/home/rafael'), false);
  assert.equal(JSON.stringify(draft).includes('/Users/rafael'), false);

  // Rejeita manifesto HLS (#EXT-X-*)
  assert.throws(
    () => parseImportFile('live.m3u8', '#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-STREAM-INF:BANDWIDTH=128000\nseg1.ts\n'),
    (err) => err instanceof ImportFileError && /HLS/i.test(err.message),
  );

  // Rejeita streaming URLs (https/http/rtsp)
  assert.throws(
    () => parseImportFile('radio.m3u', '#EXTM3U\n#EXTINF:-1,Rádio Ao Vivo\nhttps://stream.example.com/live.aac\n'),
    (err) => err instanceof ImportFileError && /streaming/i.test(err.message),
  );
  assert.throws(
    () => parseImportFile('radio2.m3u8', '#EXTM3U\nrtsp://stream.example.com/audio\n'),
    (err) => err instanceof ImportFileError && /streaming/i.test(err.message),
  );

  // Rejeita arquivo > 8 MB
  const oversized = new Uint8Array(IMPORT_LIMIT_BYTES + 1);
  assert.throws(
    () => parseImportFile('grande.json', oversized),
    (err) => err instanceof ImportFileError && /8 MB/i.test(err.message),
  );
  assert.throws(
    () => readImportBackup(oversized),
    (err) => err instanceof ImportFileError && /8 MB/i.test(err.message),
  );

  // Rejeita JSON com profundidade > 48
  const deepJson = `${'['.repeat(52)}${']'.repeat(52)}`;
  assert.throws(
    () => parseImportFile('deep.json', deepJson),
    (err) => err instanceof ImportFileError && /níveis demais/i.test(err.message),
  );
});

test('0.2.6 Backup Ouvira JSON v1 exato (compatível com Android), sem songId nem segredos no export e mesclagem na restauração', () => {
  const storage = createMemoryIntegrationsStorage();
  const store = new PlaylistIntegrationsStore({ storage });

  const doc = parseImportFile('mix.json', JSON.stringify({
    playlists: [{
      name: 'Mix Estrada',
      items: [
        { track: { trackName: 'Vento Sul', artistName: 'Caio Serra', albumName: 'Horizonte', duration_ms: 180_000, trackUri: 'spotify:track:1111111111111111111111' } },
        { track: { trackName: 'C:\\secret\\token.mp3', artistName: 'Bearer eyJhbGciOiJIUzI1NiJ9.aaaaaaaaaa.bbbbbbbbbb', albumName: 'user@example.com' } },
      ],
    }],
  }));
  const draft = doc.lists[0].draft();

  // Confirmação obrigatória antes de salvar
  assert.throws(
    () => store.add(draft, { confirmed: false }),
    (err) => err instanceof ImportFileError && /Confirme/i.test(err.message),
  );
  store.add(draft, { confirmed: true });

  // Associa ocorrência 0 manualmente com songId local
  const song = { recordingId: 'rec_vento_01', title: 'Vento Sul', artist: 'Caio Serra', album: 'Horizonte', durationMs: 180_000 };
  store.choose(draft.id, 0, songAsImportChoice(song));

  // Exportação gera formato v1 exato SEM songId e SEM segredos/caminhos
  const exported = store.exportBackup();
  const parsedExport = JSON.parse(exported);
  assert.equal(parsedExport.format, IMPORT_BACKUP_FORMAT);
  assert.equal(parsedExport.version, IMPORT_BACKUP_VERSION);
  assert.equal(parsedExport.playlists.length, 1);
  assert.equal(parsedExport.playlists[0].entries[0].recording.title, 'Vento Sul');
  assert.equal(Object.prototype.hasOwnProperty.call(parsedExport.playlists[0].entries[0], 'songId'), false);
  assert.equal(exported.includes('rec_vento_01'), false);
  assert.equal(exported.includes('C:\\secret'), false);
  assert.equal(exported.includes('eyJhbGci'), false);
  assert.equal(exported.includes('user@example.com'), false);

  // Importação de backup ignora songId malicioso e valida estrutura
  const tampered = JSON.parse(exported);
  tampered.playlists[0].entries[0].songId = 'rec_injected_local';
  const restored = readImportBackup(JSON.stringify(tampered));
  assert.equal(restored.length, 1);
  assert.equal(restored[0].entries[0].choice.songId, '');
  assert.equal(restored[0].entries[0].choice.recording.title, 'Vento Sul');

  // Rejeita backup com formato/versão incorretos ou ID duplicado
  assert.throws(() => readImportBackup(JSON.stringify({ format: 'outro', version: 1, playlists: [] })), ImportFileError);
  assert.throws(() => readImportBackup(JSON.stringify({ format: IMPORT_BACKUP_FORMAT, version: 2, playlists: [] })), ImportFileError);
  assert.throws(() => readImportBackup(JSON.stringify({
    format: IMPORT_BACKUP_FORMAT,
    version: 1,
    playlists: [tampered.playlists[0], tampered.playlists[0]],
  })), ImportFileError);

  // Restauração em outro escopo mantém existentes e evita duplicata de conteúdo
  const otherStore = new PlaylistIntegrationsStore({ storage: createMemoryIntegrationsStorage() });
  assert.throws(() => otherStore.restore(restored, { confirmed: false }), ImportFileError);
  const firstRestore = otherStore.restore(restored, { confirmed: true });
  assert.equal(firstRestore.addedCount, 1);
  const secondRestore = otherStore.restore(restored, { confirmed: true });
  assert.equal(secondRestore.addedCount, 0);
  assert.equal(secondRestore.totalCount, 1);
});

test('0.2.6 Versões, busca sem acentos, associação manual por ocorrência, reavaliação e reprodução confirmada mantendo fila anterior', () => {
  const studio = { recordingId: 'rec_brisa_studio', title: 'Brisa', artist: 'Lina', album: 'Verão', durationMs: 180_000, fileName: 'Lina - Brisa.mp3' };
  const live = { recordingId: 'rec_brisa_live', title: 'Brisa (Ao Vivo)', artist: 'Lina', album: 'Turnê Ao Vivo', durationMs: 215_000, fileName: 'Lina - Brisa (Ao Vivo).mp3' };
  const liveAlbumOnly = { recordingId: 'rec_mare_live', title: 'Maré', artist: 'Lina', album: 'Turnê Ao Vivo', durationMs: 190_000, fileName: 'Lina - Mare.mp3' };
  const acustico = { recordingId: 'rec_coracao_ac', title: 'Coração', artist: 'Lina', album: 'Sessão Acústica', durationMs: 175_000, fileName: 'Lina - Coracao.mp3' };

  const doc = parseImportFile('versoes.json', JSON.stringify({
    playlists: [{
      name: 'Teste Versões',
      items: [
        // 0: Brisa (estúdio) — existe estúdio e ao vivo -> deve casar apenas estúdio, sem confundir
        { track: { trackName: 'Brisa', artistName: 'Lina', albumName: 'Verão', duration_ms: 181_000 } },
        // 1: Maré sem álbum -> biblioteca só tem em álbum "Turnê Ao Vivo" -> NÃO pode confirmar automaticamente!
        { track: { trackName: 'Maré', artistName: 'Lina', albumName: '', duration_ms: 190_000 } },
        // 2: Brisa de novo (A, B, A) — será associada manualmente à versão Ao Vivo sem alterar ocorrência 0!
        { track: { trackName: 'Brisa', artistName: 'Lina', albumName: 'Verão', duration_ms: 181_000 } },
        // 3: Coração versão estúdio, mas duração difere > 3s e álbum é Acústica -> REVIEW
        { track: { trackName: 'Coração', artistName: 'Lina', albumName: '', duration_ms: 210_000 } },
        // 4: Faixa ausente (será aberta depois para testar reavaliação)
        { track: { trackName: 'Estação Norte', artistName: 'Pedro Céu', albumName: 'Trilha', duration_ms: 160_000 } },
      ],
    }],
  }));

  const store = new PlaylistIntegrationsStore({ storage: createMemoryIntegrationsStorage() });
  const saved = store.add(doc.lists[0].draft(), { confirmed: true }).saved;

  const matcher1 = new ImportMatcher([studio, live, liveAlbumOnly, acustico]);
  const matches1 = matcher1.matchAll(saved.entries);

  assert.equal(matches1[0].kind, ImportMatchKind.FOUND);
  assert.equal(matches1[0].song.recordingId, 'rec_brisa_studio');
  assert.equal(matches1[1].kind, ImportMatchKind.REVIEW); // Não confundiu estúdio com álbum Ao Vivo
  assert.equal(matches1[2].kind, ImportMatchKind.FOUND);
  assert.equal(matches1[2].song.recordingId, 'rec_brisa_studio');
  assert.equal(matches1[3].kind, ImportMatchKind.REVIEW); // Não confundiu duração/versão acústica
  assert.equal(matches1[4].kind, ImportMatchKind.MISSING);

  // Busca sem acentos na biblioteca e nas pendências
  assert.equal(matcher1.search('coracao acustica').length, 1);
  assert.equal(matcher1.search('coracao acustica')[0].recordingId, 'rec_coracao_ac');
  assert.equal(matcher1.search('mare lina').length, 1);

  const pendingSearch = filterPlaylistEntries(saved, matches1, 'estacao ceu', { pendingOnly: true });
  assert.equal(pendingSearch.length, 1);
  assert.equal(pendingSearch[0].position, 4);
  assert.equal(filterSavedPlaylists(store.list(), 'versoes').length, 1);

  // Associação manual por ocorrência: altera apenas posição 2 para Ao Vivo, mantendo posição 0 em Estúdio
  const updated = store.choose(saved.id, 2, songAsImportChoice(live));
  const matches2 = matcher1.matchAll(updated.entries);
  assert.equal(matches2[0].song.recordingId, 'rec_brisa_studio');
  assert.equal(matches2[2].song.recordingId, 'rec_brisa_live');

  // Reavaliação após abrir novas músicas na biblioteca (incluindo recuperação de backup restaurado sem songId)
  const novaFaixa = { recordingId: 'rec_estacao', title: 'Estação Norte', artist: 'Pedro Céu', album: 'Trilha', durationMs: 160_500 };
  const backupV1 = writeImportBackup([updated]);
  const restoredBeforeOpen = readImportBackup(backupV1)[0];
  const matcherBeforeOpen = new ImportMatcher([studio, liveAlbumOnly, acustico]); // sem 'live' aberto ainda
  const matchesBeforeOpen = matcherBeforeOpen.matchAll(restoredBeforeOpen.entries);
  assert.equal(matchesBeforeOpen[2].kind, ImportMatchKind.UNAVAILABLE);

  const matcherAfterOpen = new ImportMatcher([studio, live, liveAlbumOnly, acustico, novaFaixa]);
  const matchesAfterOpen = matcherAfterOpen.matchAll(updated.entries);
  assert.equal(matchesAfterOpen[4].kind, ImportMatchKind.FOUND);
  assert.equal(matchesAfterOpen[4].song.recordingId, 'rec_estacao');
  const matchesRestoredAfterOpen = matcherAfterOpen.matchAll(restoredBeforeOpen.entries);
  assert.equal(matchesRestoredAfterOpen[2].kind, ImportMatchKind.FOUND);
  assert.equal(matchesRestoredAfterOpen[2].song.recordingId, 'rec_brisa_live');

  // Reprodução confirmada de correspondências válidas preservando A B A e ausentes, mantendo fila anterior
  const abaDraft = parseImportFile('aba.json', JSON.stringify({
    name: 'Ordem A B A',
    items: [
      { track: { trackName: 'Brisa', artistName: 'Lina', albumName: 'Verão', duration_ms: 180_000 } },
      { track: { trackName: 'Inexistente', artistName: 'Ninguém', albumName: '' } },
      { track: { trackName: 'Estação Norte', artistName: 'Pedro Céu', albumName: 'Trilha', duration_ms: 160_000 } },
      { track: { trackName: 'Brisa', artistName: 'Lina', albumName: 'Verão', duration_ms: 180_000 } },
    ],
  })).lists[0].draft();
  const byId = new Map([studio, live, liveAlbumOnly, acustico, novaFaixa].map((s) => [s.recordingId, s]));
  const abaMatches = matcherAfterOpen.matchAll(abaDraft.entries);
  const abaPlan = planImportedPlaylistPlayback(abaDraft, abaMatches, byId);
  assert.equal(abaPlan.foundCount, 3);
  assert.equal(abaPlan.skippedCount, 1);

  const queue = new QueueEngine();
  const prevTrack = { recordingId: 'rec_prev', title: 'Fila Anterior', artist: 'Artista X', album: 'Disco', durationMs: 240_000 };
  queue.setQueue([prevTrack], 0);
  queue.positionMs = 42_000;

  // Sem confirmação não altera fila
  const denied = applyConfirmedImportPlayback(queue, abaPlan, { confirmed: false });
  assert.equal(denied.ok, false);
  assert.equal(queue.queue.length, 1);
  assert.equal(queue.current.recordingId, 'rec_prev');

  // Com confirmação aplica apenas correspondências válidas na ordem A, B, A com occurrenceIds distintos e preserva fila anterior
  const applied = applyConfirmedImportPlayback(queue, abaPlan, { confirmed: true });
  assert.equal(applied.ok, true);
  assert.equal(applied.appliedCount, 3);
  assert.equal(applied.preservedPreviousQueue, true);
  assert.deepEqual(
    queue.queue.map((item) => item.recordingId),
    ['rec_brisa_studio', 'rec_estacao', 'rec_brisa_studio'],
  );
  assert.notEqual(queue.queue[0].occurrenceId, queue.queue[2].occurrenceId);
  assert.equal(queue.savedSessions.length, 1);
  assert.equal(queue.savedSessions[0].queue[0].recordingId, 'rec_prev');
  assert.equal(queue.savedSessions[0].positionMs, 42_000);

  // Restaura fila anterior sem perda
  queue.restoreSnapshot(queue.savedSessions[0].snapshotId);
  assert.equal(queue.queue.length, 1);
  assert.equal(queue.current.recordingId, 'rec_prev');
  assert.equal(queue.positionMs, 42_000);

  // Playlist original continua preservando todas as 5 ocorrências (incluindo pendências)
  assert.equal(store.getById(saved.id).entries.length, 5);
});

test('0.2.6 Persistência isolada por escopo de Minha escuta (visitante, conta, perfil A/B, logout e guarda de escopo)', () => {
  const storage = createMemoryIntegrationsStorage();
  const guestSnap = { authenticated: false, activeProfile: null, user: null };
  const profileASnap = {
    authenticated: true,
    user: { id: 'usr-1', email: 'sigilo@example.com' },
    activeProfile: { id: 'prof-a', name: 'Rafael' },
  };
  const profileBSnap = {
    authenticated: true,
    user: { id: 'usr-1', email: 'sigilo@example.com' },
    activeProfile: { id: 'prof-b', name: 'Convidado' },
  };

  const store = new PlaylistIntegrationsStore({ storage, initialScope: guestSnap });
  const guestDraft = parseImportFile('g.json', JSON.stringify({
    name: 'Lista Visitante',
    items: [{ track: { trackName: 'Vento', artistName: 'Caio' } }],
  })).lists[0].draft();
  store.add(guestDraft, { confirmed: true, expectedScopeId: 'guest' });
  assert.equal(store.list().length, 1);

  // Troca para Perfil A -> visitante não vaza
  store.setScope(profileASnap);
  assert.equal(store.getScope().scopeId, 'profile_prof-a');
  assert.equal(store.list().length, 0);

  // Guarda de escopo bloqueia gravação com expectedScopeId desatualizado
  const profADraft = parseImportFile('a.json', JSON.stringify({
    name: 'Lista Perfil A',
    items: [{ track: { trackName: 'Sol', artistName: 'Lina' } }],
  })).lists[0].draft();
  assert.throws(
    () => store.add(profADraft, { confirmed: true, expectedScopeId: 'guest' }),
    (err) => err instanceof ImportFileError && /escopo ativo mudou/i.test(err.message),
  );
  store.add(profADraft, { confirmed: true, expectedScopeId: 'profile_prof-a' });
  assert.equal(store.list().length, 1);

  // Troca para Perfil B -> Perfil A não vaza
  store.setScope(profileBSnap);
  assert.equal(store.list().length, 0);

  // Logout volta ao Visitante e preserva a playlist do Visitante
  store.setScope(guestSnap);
  assert.equal(store.list().length, 1);
  assert.equal(store.list()[0].name, 'Lista Visitante');

  // Nenhuma chave de armazenamento nem valor contém e-mail, caminhos ou segredos
  const dump = storage.dump();
  for (const [k, v] of Object.entries(dump)) {
    assert.ok(k.startsWith(INTEGRATIONS_STORAGE_PREFIX));
    assert.equal(k.includes('sigilo@example.com'), false);
    assert.equal(v.includes('sigilo@example.com'), false);
  }
});
