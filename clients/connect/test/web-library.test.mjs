import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { OuviraWebApp } from '../../web/src/app.mjs';
import {
  LIBRARY_BACKUP_BYTES,
  planLibraryRestore,
  readLibraryBackup,
  reviewLibraryDuplicates,
  writeLibraryBackup,
} from '../../web/src/library-backup.mjs';
import { COVER_MAX_BYTES, readCoverFile } from '../../web/src/library-artwork.mjs';
import { LibraryStore } from '../../web/src/library-store.mjs';
import { QueueEngine } from '../../web/src/logic.mjs';

const text = new TextEncoder();
const encode = (object) => text.encode(JSON.stringify(object));
const original = { title: 'Aurora', artist: 'Lia', album: 'O Dia', durationMs: 120_000 };
const revised = { title: 'Aurora azul', artist: 'Lia', album: 'Dia' };
const local = { ...original, recordingId: 'rec_original' };
const emptyState = () => ({ favorites: new Set(), edits: new Map(), playlists: [], sessions: [] });
const payload = (overrides = {}) => ({
  format: 'ouvira-library',
  version: 1,
  tracks: [{ ...original, favorite: true, edit: revised }],
  playlists: [{ name: 'Viagem', items: [0, 0] }],
  sessions: [{ name: 'Estrada', items: [0, 0], current: 1, positionMs: 4_000 }],
  ...overrides,
});

test('Biblioteca portátil: o exemplo comum preserva a ocorrência e ignora campos genéricos', async () => {
  const fixture = await readFile(new URL('../../../docs/exemplos/biblioteca-v1.json', import.meta.url));
  const source = readLibraryBackup(fixture);
  assert.deepEqual(source.sessions[0].items, [0, 1, 0]);
  assert.equal(source.sessions[0].current, 2);
  assert.equal(source.sessions[0].positionMs, 4500);
  for (const album of ['Pastas locais', 'Arquivos locais', 'Álbum desconhecido', 'Sem álbum', 'Downloads offline']) {
    const weak = { ...original, artist: 'Google Drive', album, favorite: true };
    const plan = planLibraryRestore(payload({ tracks: [weak] }), {
      ...emptyState(), tracks: [{ ...weak, recordingId: 'local' }],
    });
    assert.equal(plan.tracks[0].status, 'missing');
  }
});

function memoryStorage() {
  const entries = new Map();
  return {
    getItem: (key) => entries.get(key) ?? null,
    setItem: (key, value) => entries.set(key, value),
  };
}

function context(tracks = [local], other = {}) {
  return { tracks, playlists: [], sessions: [], ...other };
}

test('Biblioteca 0.5.0 exporta somente metadados originais, correções e ocorrências portáteis', () => {
  const state = emptyState();
  state.favorites.add(local.recordingId);
  state.edits.set(local.recordingId, revised);
  state.playlists = [
    { name: 'Viagem', items: [local.recordingId, local.recordingId], importName: 'Outro nome' },
    { name: 'Indisponível', items: [local.recordingId, 'rec_not_allowed'] },
  ];
  state.sessions = [{ name: 'Estrada', items: [local.recordingId, local.recordingId], current: 1, positionMs: 4_000 }];
  const { json, skippedCollections } = writeLibraryBackup({
    ...state,
    tracks: [{ ...local, file: new Blob(['som']), folder: 'C:\\Local', cover: 'data:image/png;base64,abc', email: 'test@example.net' }],
  });
  assert.equal(skippedCollections, 1);
  assert.deepEqual(readLibraryBackup(text.encode(json)), payload());
  assert.doesNotMatch(json, /rec_original|recordingId|data:image|example\.net|C:\\|importName/);
});

test('Biblioteca 0.5.0 valida formato, tipos, idioma UTF-8 e limites sem truncar', () => {
  for (const invalid of [
    payload({ version: '1' }),
    payload({ format: 'ouvira-imported-playlists' }),
    payload({ extra: true }),
    { format: 'ouvira-library', version: 1, tracks: [], playlists: [] },
    payload({ tracks: [{ ...original, favorite: 'true' }] }),
    payload({ tracks: [{ ...original, favorite: false, recordingId: 'rec_original' }] }),
    payload({ tracks: [{ ...original, favorite: false, edit: null }] }),
    payload({ tracks: [{ ...original, title: '   ', favorite: false }] }),
    payload({ tracks: [{ ...original, title: '🎵'.repeat(101), favorite: false }] }),
    payload({ tracks: [{ ...original, durationMs: 604_800_001, favorite: false }] }),
    payload({ tracks: [{ ...original, durationMs: 20.5, favorite: false }] }),
    payload({ tracks: Array(20_001).fill({ ...original, favorite: false }) }),
    payload({ playlists: [{ name: 'x'.repeat(81), items: [0] }] }),
    payload({ playlists: [{ name: 'Viagem', items: [] }] }),
    payload({ playlists: [{ name: 'Viagem', items: ['0'] }] }),
    payload({ playlists: [{ name: 'Viagem', items: [1] }] }),
    payload({ playlists: [{ name: 'Viagem', items: Array(5001).fill(0) }] }),
    payload({ playlists: Array(201).fill({ name: 'Viagem', items: [0] }) }),
    payload({ playlists: Array(11).fill({ name: 'Viagem', items: Array(5000).fill(0) }) }),
    payload({ sessions: Array(101).fill({ name: 'Estrada', items: [0], current: 0, positionMs: 0 }) }),
    payload({ sessions: [{ name: 'Estrada', items: [0, 0], current: 2, positionMs: 0 }] }),
    payload({ sessions: [{ name: 'Estrada', items: [0], current: 0, positionMs: -1 }] }),
  ]) {
    assert.throws(() => readLibraryBackup(encode(invalid)), Error);
  }
  for (const title of ['site https://example.net', '/home/local', 'C:\\Pasta', 'Conta mail@example.net', 'token=abc', 'rec_exemplo', 'A\u0000B']) {
    const invalid = payload({ tracks: [{ ...original, title, favorite: false }] });
    assert.throws(() => readLibraryBackup(encode(invalid)), /Remova links/);
  }
  assert.throws(() => readLibraryBackup(new Uint8Array(LIBRARY_BACKUP_BYTES + 1)), /8 MiB/);
  assert.throws(() => readLibraryBackup(Uint8Array.of(0xff)), /UTF-8/);
  assert.throws(() => readLibraryBackup(text.encode('['.repeat(1000) + ']'.repeat(1000))), /JSON/);
  const valid = payload({ tracks: [{ title: '  Åurora ', artist: '', album: '', durationMs: 0, favorite: false }] });
  assert.equal(readLibraryBackup(encode(valid)).tracks[0].title, 'Åurora');
});

test('Biblioteca 0.5.0 exige correspondência única e evita troca de versão ou identificação só pelo título', () => {
  const normalized = { ...local, title: 'ÁURÓRA', artist: '  lia ', album: 'o   dia', durationMs: 123_000 };
  const data = readLibraryBackup(encode(payload()));
  const plan = (tracks) => planLibraryRestore(data, { ...emptyState(), tracks });
  assert.equal(plan([normalized]).tracks[0].id, local.recordingId);
  assert.equal(plan([{ ...normalized, durationMs: 123_001 }]).tracks[0].status, 'missing');
  assert.equal(plan([{ ...normalized, title: 'Aurora (ao vivo)' }]).tracks[0].status, 'missing');
  assert.equal(plan([{ ...normalized, album: 'Outro dia' }]).tracks[0].status, 'missing');
  const uncertain = { ...normalized, durationMs: 0, recordingId: 'other' };
  assert.equal(plan([normalized, uncertain]).tracks[0].status, 'ambiguous');
  assert.equal(plan([uncertain]).tracks[0].status, 'matched');
  const titleOnly = { title: original.title, artist: '', album: '', durationMs: 0, favorite: false };
  const weak = planLibraryRestore(payload({ tracks: [titleOnly] }), {
    ...emptyState(),
    tracks: [{ ...titleOnly, recordingId: 'same-title' }],
  });
  assert.equal(weak.tracks[0].status, 'missing');
  const repeatedRows = planLibraryRestore(payload({ tracks: [data.tracks[0], data.tracks[0]] }), {
    ...emptyState(),
    tracks: [local],
  });
  assert.deepEqual(repeatedRows.tracks.map(({ status }) => status), ['ambiguous', 'ambiguous']);
});

test('Biblioteca 0.5.0 preserva edições e favoritas locais, bloqueia listas parciais e evita novas cópias', () => {
  const storage = memoryStorage();
  const store = new LibraryStore({ storage, legacyFavorites: () => [local.recordingId, 'already-favorite'] });
  const token = store.token;
  const localEdit = { ...revised, title: 'Meu título' };
  store.saveEdit(token, local, localEdit);
  const data = payload({
    tracks: [...payload().tracks, { ...original, title: 'Distante', favorite: true }],
    playlists: [{ name: 'Viagem', items: [0, 0] }, { name: 'Parcial', items: [0, 1] }],
  });
  const live = context([local], { playlists: [{ name: 'Viagem', items: ['rec_outra'] }] });
  const preview = store.preview(token, encode(data), live);
  assert.equal(preview.result.tracks[0].editConflict, true);
  assert.deepEqual(preview.result.playlists.map(({ status }) => status), ['add', 'incomplete']);
  assert.equal(preview.result.playlists[0].collection.name, 'Viagem (2)');
  assert.equal(store.state.playlists.length, 0);
  assert.deepEqual(store.restore(preview, live), { changed: false });
  assert.deepEqual([...store.state.favorites], [local.recordingId, 'already-favorite']);
  assert.deepEqual(store.state.edits.get(local.recordingId), localEdit);
  assert.deepEqual(store.state.sessions.map(({ items, current, positionMs }) => ({ items, current, positionMs })), [
    { items: [local.recordingId, local.recordingId], current: 1, positionMs: 4000 },
  ]);
  const reopened = new LibraryStore({ storage, legacyFavorites: () => [] });
  assert.equal(reopened.displayTrack(local).title, 'Meu título');
  assert.equal(reopened.preview(reopened.token, encode(data), context()).result.playlists[0].status, 'existing');
  reopened.saveEdit(reopened.token, local, null);
  assert.equal(reopened.displayTrack(local), local);
  assert.equal(local.title, 'Aurora');
});

test('Biblioteca 0.5.0 descarta prévias antigas ao trocar conta ou perfil e revalida catálogo e dados locais', () => {
  const store = new LibraryStore({ storage: memoryStorage(), legacyFavorites: () => [] });
  const guestToken = store.token;
  store.saveEdit(guestToken, local, { ...revised, title: 'Visitante' });
  store.saveNativeSessions([{ label: 'Visitante' }]);
  const account = { authenticated: true, user: { id: 'owner-a' } };
  const profile = { ...account, activeProfile: { id: 'profile-a', name: 'Perfil A' } };
  store.setScope(account);
  assert.equal(store.state.edits.size, 0);
  store.toggleFavorite(local.recordingId);
  const accountPreview = store.preview(store.token, encode(payload()), context());
  store.setScope(profile);
  assert.equal(store.state.favorites.size, 0);
  assert.deepEqual(store.loadNativeSessions(), []);
  assert.throws(() => store.restore(accountPreview, context()), /perfil mudou/);
  store.saveEdit(store.token, local, { ...revised, title: 'Perfil A' });
  store.setScope({ ...profile, user: { id: 'owner-b' } });
  assert.equal(store.state.edits.size, 0);
  store.setScope(account);
  assert.equal(store.state.favorites.has(local.recordingId), true);
  assert.throws(() => store.restore(accountPreview, context()), /perfil mudou/);
  const first = store.preview(store.token, encode(payload()), context());
  const replacement = { ...local, recordingId: 'replacement' };
  const updated = store.restore(first, context([replacement]));
  assert.equal(updated.changed, true);
  assert.equal(store.state.edits.size, 0);
  assert.equal(store.restore(updated.preview, context([replacement])).changed, false);
  assert.ok(store.state.edits.has(replacement.recordingId));
  store.setScope(null);
  assert.equal(store.displayTrack(local).title, 'Visitante');
  assert.deepEqual(store.loadNativeSessions(), [{ label: 'Visitante' }]);
  assert.throws(() => store.saveEdit(guestToken, local, revised), /perfil mudou/);
});

test('Biblioteca 0.5.0 grava restauração de uma vez e atualiza a prévia quando outra aba muda a favorita', () => {
  const storage = memoryStorage();
  const store = new LibraryStore({ storage, legacyFavorites: () => [] });
  const other = new LibraryStore({ storage, legacyFavorites: () => [] });
  const preview = store.preview(store.token, encode(payload()), context());
  other.toggleFavorite(local.recordingId);
  const { changed, preview: fresh } = store.restore(preview, context());
  assert.equal(changed, true);
  assert.equal(fresh.result.tracks[0].addFavorite, false);
  storage.setItem = () => { throw new Error('QuotaExceededError'); };
  assert.throws(() => store.restore(fresh, context()), /sem espaço/);
  assert.equal(store.state.playlists.length, 0);
  assert.equal(store.state.sessions.length, 0);
  assert.equal(store.state.edits.size, 0);
  assert.equal(store.state.favorites.has(local.recordingId), true);
});

test('Biblioteca 0.5.0 separa candidatos a duplicata de versões distantes e não altera arquivos', () => {
  const exact = { ...local, file: new Blob(['arquivo original']) };
  const copy = { ...local, durationMs: 121_000, title: 'Áurora', recordingId: 'copy' };
  const other = { ...local, durationMs: 129_000, recordingId: 'long-version' };
  assert.deepEqual(reviewLibraryDuplicates([exact, copy, other]), [[exact, copy]]);
  assert.equal(exact.file.size, 16);
  assert.equal(exact.title, original.title);
});

test('Biblioteca 0.5.0 autoriza somente arquivos locais e cópias do escopo atual', () => {
  const app = Object.assign(Object.create(OuviraWebApp.prototype), {
    offlineDownloads: { getScope: () => ({ scopeId: 'guest' }), hasCopy: () => true },
  });
  const withFile = { ...local, file: new Blob(['audio'], { type: 'audio/wav' }) };
  assert.equal(app.isLibraryTrack(withFile), true);
  assert.equal(app.isLibraryTrack({ ...withFile, hidden: true }), false);
  assert.equal(app.isLibraryTrack({ ...withFile, remoteUrl: 'https://example.net' }), false);
  assert.equal(app.isLibraryTrack({ ...withFile, localAuthorized: false }), false);
  assert.equal(app.isLibraryTrack({ ...local, offlineScopeId: 'guest' }), true);
  assert.equal(app.isLibraryTrack({ ...local, offlineScopeId: 'profile_a' }), false);
});

test('Biblioteca 0.5.0 abre coleções completas com repetição e posição, separada da restauração', async () => {
  const track = { ...local, file: new Blob(['audio']) };
  const token = {};
  const queue = new QueueEngine();
  queue.setQueue([track], 0);
  queue.positionMs = 500;
  const options = [];
  const output = [];
  const app = Object.assign(Object.create(OuviraWebApp.prototype), {
    libraryStore: { token },
    offlineDownloads: { getScope: () => ({ scopeId: 'guest' }), hasCopy: () => false },
    byRecordingId: new Map([[track.recordingId, track]]),
    queue,
    loadCurrentTrack: (value) => options.push(value),
    persistCheckpoint: () => {},
    pushConnectState: () => {},
    toast: (value) => output.push(value),
  });
  const session = { items: [track.recordingId, track.recordingId], current: 1, positionMs: 4_000 };
  await app.playLibraryCollection({}, session);
  await app.playLibraryCollection(token, { ...session, items: [track.recordingId, 'missing'] });
  assert.equal(queue.queue.length, 1);
  assert.equal(output.length, 1);
  await app.playLibraryCollection(token, session);
  assert.equal(queue.queue.length, 2);
  assert.notEqual(queue.queue[0].occurrenceId, queue.queue[1].occurrenceId);
  assert.equal(queue.currentIndex, 1);
  assert.deepEqual(options, [{ autoplay: false, startPositionMs: 4_000 }]);
  assert.equal(queue.savedSessions[0].positionMs, 500);
});

test('Biblioteca 0.5.0 valida a capa por tamanho, assinatura, decodificação e dimensões', async () => {
  const header = Uint8Array.of(
    137, 80, 78, 71, 13, 10, 26, 10,
    0, 0, 0, 13, 73, 72, 68, 82,
    0, 0, 0, 64, 0, 0, 0, 64,
  );
  const png = new Blob([header], { type: 'image/png' });
  const jpeg = new Blob([Uint8Array.of(0xff, 0xd8, 0xff, 0xc0, 0, 7, 8, 0, 64, 0, 64)], { type: 'image/jpeg' });
  const webp = new Blob([Uint8Array.of(
    82, 73, 70, 70, 22, 0, 0, 0, 87, 69, 66, 80,
    86, 80, 56, 88, 10, 0, 0, 0, 0, 0, 0, 0, 63, 0, 0, 63, 0, 0,
  )], { type: 'image/webp' });
  let closed = 0;
  const decode = async () => ({ width: 64, height: 64, close: () => { closed += 1; } });
  assert.match(await readCoverFile(png, decode), /^data:image\/png;base64,/);
  assert.match(await readCoverFile(jpeg, decode), /^data:image\/jpeg;base64,/);
  assert.match(await readCoverFile(webp, decode), /^data:image\/webp;base64,/);
  assert.equal(closed, 3);
  await assert.rejects(readCoverFile(new Blob([new Uint8Array(COVER_MAX_BYTES + 1)]), decode), /512 KiB/);
  await assert.rejects(readCoverFile(new Blob([header], { type: 'image/jpeg' }), decode), /válido/);
  await assert.rejects(readCoverFile(new Blob(['<svg/>'], { type: 'image/svg+xml' }), decode), /válido/);
  await assert.rejects(readCoverFile(png, async () => { throw new Error('Corrompido'); }), /não conseguiu ler/);
  await assert.rejects(readCoverFile(png, async () => ({ width: 4097, height: 1, close() {} })), /4096/);
  header[18] = 32;
  const oversizedPng = new Blob([header], { type: 'image/png' });
  await assert.rejects(readCoverFile(oversizedPng, async () => assert.fail('Não deve decodificar imagem gigante')), /4096/);
});

test('Biblioteca 0.5.0 conecta a navegação, os inputs rotulados e a prévia confirmada em PT-BR', async () => {
  const paths = ['index.html', 'src/app.mjs', 'src/library-view.mjs', 'src/library-backup.mjs', 'src/library-store.mjs', 'src/library-artwork.mjs'];
  const [html, app, view, ...modules] = await Promise.all(paths.map((path) => readFile(new URL(`../../web/${path}`, import.meta.url), 'utf8')));
  assert.match(html, /data-nav="library"/);
  assert.match(html, /<dialog[^>]+aria-labelledby="library-editor-title"/);
  assert.match(html, /<label for="library-edit-cover"/);
  assert.match(html, /id="library-backup-picker"/);
  assert.match(app, /this\.libraryView\.render\(\)/);
  assert.match(view, /Prévia da restauração/);
  assert.match(view, /Confirmar restauração/);
  assert.match(view, /Revisar duplicatas/);
  assert.match(view, /this\.store\.preview\(request\.token/);
  assert.match(view, /this\.store\.restore\(preview/);
  assert.doesNotMatch([view, ...modules].join('\n'), /\bfetch\s*\(|XMLHttpRequest|writeFile|createWritable/);
});
