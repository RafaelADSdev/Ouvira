import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  LISTENING_PERIODS,
  LISTENING_STORAGE_PREFIX,
  ListeningInsightsManager,
  containsSensitiveListeningData,
  createMemoryListeningStorage,
  formatDurationPt,
  resolveListeningScope,
  sanitizeListeningLabel,
  sanitizeTrackMeta,
} from '../../web/src/listening-insights.mjs';
import { WEB_VERSION } from '../../web/src/sync-contract.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..', '..', 'web');

function makeClock(initialMs = Date.UTC(2026, 11, 28, 15, 0, 0)) {
  let now = initialMs;
  return {
    now: () => now,
    advance(ms) {
      now += ms;
      return now;
    },
    set(ms) {
      now = ms;
      return now;
    },
  };
}

function simulateRealPlay(manager, clock, track, durationMs, { startMs = 0, stepMs = 1000 } = {}) {
  manager.onTrackChange(track, { startPositionMs: startMs, isPlaying: false });
  manager.onPlay(track, startMs);
  let pos = startMs;
  const end = startMs + durationMs;
  while (pos < end) {
    const step = Math.min(stepMs, end - pos);
    clock.advance(step);
    pos += step;
    manager.onTimeUpdate(pos, track.durationMs || 180_000);
  }
  manager.onPause(pos);
}

test('0.2.5 Minha escuta: opt-in desativado por padrão e zero gravação sem consentimento', () => {
  assert.equal(WEB_VERSION, '0.2.6');
  const storage = createMemoryListeningStorage();
  const clock = makeClock();
  const mgr = new ListeningInsightsManager({ storage, nowFn: clock.now });

  assert.equal(mgr.enabled, false);
  assert.equal(mgr.scope.scopeId, 'guest');
  assert.equal(storage.keys().length, 0);

  const track = { recordingId: 'rec_001', title: 'Brisa', artist: 'Lina', album: 'Verão', durationMs: 180_000 };
  simulateRealPlay(mgr, clock, track, 25_000);
  mgr.onEnded(180_000);
  mgr.flush();

  // Nada foi gravado nem contabilizado com opt-in desligado
  assert.equal(storage.keys().length, 0);
  const report = mgr.buildReport({ period: '7d', library: [track] });
  assert.equal(report.enabled, false);
  assert.equal(report.summary.totalMs, 0);
  assert.equal(report.topTracks.length, 0);

  // Ativação explícita passa a medir
  mgr.setEnabled(true);
  assert.equal(mgr.enabled, true);
  simulateRealPlay(mgr, clock, track, 12_000);

  const afterOn = mgr.buildReport({ period: '7d', library: [track] });
  assert.equal(afterOn.summary.totalMs, 12_000);
  assert.equal(afterOn.summary.totalPlays, 1);

  // Desativar interrompe imediatamente novas medições sem perder opt-out
  mgr.setEnabled(false);
  assert.equal(mgr.enabled, false);
  simulateRealPlay(mgr, clock, track, 15_000);
  const afterOff = mgr.buildReport({ period: '7d', library: [track] });
  assert.equal(afterOff.summary.totalMs, 12_000);
});

test('0.2.5 Medição real de áudio: ignora pausa, seek manual/nativo, avanço rápido, buffer e pulo instantâneo', () => {
  const storage = createMemoryListeningStorage();
  const clock = makeClock();
  const mgr = new ListeningInsightsManager({ storage, nowFn: clock.now });
  mgr.setEnabled(true);

  const t1 = { recordingId: 'rec_a', title: 'Vento Sul', artist: 'Caio Serra', album: 'Horizonte', durationMs: 180_000 };
  const t2 = { recordingId: 'rec_b', title: 'Maré Alta', artist: 'Nora Luz', album: 'Litoral', durationMs: 200_000 };
  const t3 = { recordingId: 'rec_c', title: 'Noite Clara', artist: 'Caio Serra', album: 'Horizonte', durationMs: 160_000 };

  // 1) 6 segundos reais
  mgr.onTrackChange(t1, { startPositionMs: 0, isPlaying: false });
  mgr.onPlay(t1, 0);
  for (let s = 1; s <= 6; s += 1) {
    clock.advance(1000);
    mgr.onTimeUpdate(s * 1000, t1.durationMs);
  }

  // 2) Pausa por 2 minutos — deve adicionar 0 ms
  mgr.onPause(6000);
  clock.advance(120_000);
  mgr.onTimeUpdate(6000, t1.durationMs); // tick espúrio pausado

  // 3) Seek explícito para 90s — deve adicionar 0 ms
  mgr.onPlay(t1, 6000);
  mgr.onSeekStart(6000);
  clock.advance(200);
  mgr.onSeekEnd(90_000);

  // 4) Mais 5 segundos reais (90s -> 95s)
  for (let s = 1; s <= 5; s += 1) {
    clock.advance(1000);
    mgr.onTimeUpdate(90_000 + s * 1000, t1.durationMs);
  }

  // 5) Seek não anunciado (+50s em apenas 250ms de relógio) — bloqueado pela guarda anti-seek
  clock.advance(250);
  const jumpCredit = mgr.onTimeUpdate(145_000, t1.durationMs);
  assert.equal(jumpCredit, 0);

  // 6) Retrocesso (-20s) — ignorado
  clock.advance(1000);
  assert.equal(mgr.onTimeUpdate(125_000, t1.durationMs), 0);

  // 7) Buffering por 15s — ignorado
  mgr.onBuffering(true, 125_000);
  clock.advance(15_000);
  mgr.onTimeUpdate(125_000, t1.durationMs);
  mgr.onBuffering(false, 125_000);

  // 8) 3 segundos finais reais e término
  for (let s = 1; s <= 3; s += 1) {
    clock.advance(1000);
    mgr.onTimeUpdate(125_000 + s * 1000, t1.durationMs);
  }
  mgr.onEnded(128_000);

  // 9) Pulos instantâneos em t2 (< 1s) — 0 ms e 0 plays
  mgr.onTrackChange(t2, { startPositionMs: 0, isPlaying: false });
  mgr.onPlay(t2, 0);
  clock.advance(400);
  mgr.onTimeUpdate(400, t2.durationMs);
  mgr.onTrackChange(t3, { startPositionMs: 0, isPlaying: false });

  // 10) Seek direto para o último 0.5s de t3 e ended — não conta play nem completion
  mgr.onPlay(t3, 0);
  mgr.onSeekStart(0);
  mgr.onSeekEnd(159_500);
  clock.advance(500);
  mgr.onEnded(160_000);

  const report = mgr.buildReport({ period: '7d', library: [t1, t2, t3] });
  assert.equal(report.summary.totalMs, 14_000); // 6s + 5s + 3s exatos
  assert.equal(report.summary.totalPlays, 1);
  assert.equal(report.summary.totalCompletions, 1);
  assert.equal(report.topTracks.length, 1);
  assert.equal(report.topTracks[0].trackKey, 'rec_a');
  assert.equal(report.topTracks[0].listenedMs, 14_000);
});

test('0.2.5 Períodos (7/30 dias e ano), tendências, Replay e sugestões explicáveis locais', () => {
  const storage = createMemoryListeningStorage();
  const baseDay = Date.UTC(2026, 11, 28, 15, 0, 0); // 28/12/2026
  const DAY = 24 * 60 * 60 * 1000;
  const clock = makeClock(baseDay);
  const mgr = new ListeningInsightsManager({ storage, nowFn: clock.now });
  mgr.setEnabled(true);

  const t1 = { recordingId: 'rec_1', title: 'Vento Sul', artist: 'Caio Serra', album: 'Horizonte', durationMs: 180_000 };
  const t2 = { recordingId: 'rec_2', title: 'Estrada Verde', artist: 'Caio Serra', album: 'Horizonte', durationMs: 190_000 };
  const t3 = { recordingId: 'rec_3', title: 'Farol Antigo', artist: 'Lina Mar', album: 'Norte', durationMs: 210_000 };
  const t4 = { recordingId: 'rec_4', title: 'Chuva mansa', artist: 'Duo Sol', album: 'Tarde', durationMs: 170_000 };
  const library = [t1, t2, t3, t4];
  const favorites = new Set(['rec_4']);

  // 200 dias atrás (entra no ano, fora de 30d e 7d): Farol Antigo 40s
  clock.set(baseDay - 200 * DAY);
  simulateRealPlay(mgr, clock, t3, 40_000);

  // 10 dias atrás (período anterior de 7d; dentro de 30d): Farol Antigo 30s, Vento Sul 10s
  clock.set(baseDay - 10 * DAY);
  simulateRealPlay(mgr, clock, t3, 30_000);
  simulateRealPlay(mgr, clock, t1, 10_000);

  // Ontem (1 dia atrás): Vento Sul 25s
  clock.set(baseDay - 1 * DAY);
  simulateRealPlay(mgr, clock, t1, 25_000);

  // Hoje: Vento Sul 35s
  clock.set(baseDay);
  simulateRealPlay(mgr, clock, t1, 35_000);

  assert.deepEqual(LISTENING_PERIODS, ['7d', '30d', 'year']);

  // Relatório 7 dias
  const r7 = mgr.buildReport({ period: '7d', library, favorites, nowMs: baseDay });
  assert.equal(r7.period, '7d');
  assert.equal(r7.series.length, 7);
  assert.equal(r7.summary.totalMs, 60_000);
  assert.equal(r7.summary.previousTotalMs, 40_000);
  assert.equal(r7.summary.trend, 'up');
  assert.equal(r7.summary.deltaMs, 20_000);
  assert.equal(r7.summary.deltaPct, 50);
  assert.equal(r7.summary.activeDays, 2);
  assert.equal(r7.summary.streakDays, 2);
  assert.equal(r7.replay.topTrack.trackKey, 'rec_1');
  assert.equal(r7.replay.topArtist.artist, 'Caio Serra');
  assert.deepEqual(r7.replay.playableRecordingIds, ['rec_1']);
  assert.ok(r7.risingArtists.some((a) => a.artist === 'Caio Serra' && a.deltaMs === 50_000));

  // Sugestões explicáveis locais (afinidade com artista Caio Serra -> Estrada Verde; redescoberta -> Farol Antigo; favorita -> Chuva mansa)
  assert.equal(r7.suggestions.length, 3);
  const kinds = r7.suggestions.map((s) => s.kind);
  assert.deepEqual(kinds, ['artist_affinity', 'rediscovery', 'favorite_revisit']);
  assert.equal(r7.suggestions[0].recordingId, 'rec_2');
  assert.match(r7.suggestions[0].reason, /Caio Serra/);
  assert.equal(r7.suggestions[1].recordingId, 'rec_3');
  assert.match(r7.suggestions[1].reason, /período anterior/i);
  assert.equal(r7.suggestions[2].recordingId, 'rec_4');
  assert.match(r7.suggestions[2].reason, /Favoritas locais/i);

  // Relatório 30 dias
  const r30 = mgr.buildReport({ period: '30d', library, favorites, nowMs: baseDay });
  assert.equal(r30.series.length, 30);
  assert.equal(r30.summary.totalMs, 100_000); // 60s + 30s + 10s
  assert.equal(r30.topArtists[0].artist, 'Caio Serra');
  assert.equal(r30.topArtists[0].listenedMs, 70_000);
  assert.equal(r30.topArtists[1].artist, 'Lina Mar');
  assert.equal(r30.topArtists[1].listenedMs, 30_000);

  // Relatório ano (365 dias, 12 barras mensais)
  const rYear = mgr.buildReport({ period: 'year', library, favorites, nowMs: baseDay });
  assert.equal(rYear.series.length, 12);
  assert.equal(rYear.summary.totalMs, 140_000); // 100s + 40s (200 dias atrás)
  assert.equal(rYear.topTracks.length, 2);
  assert.equal(rYear.topTracks[0].listenedMs, 70_000);
  assert.equal(rYear.topTracks[1].listenedMs, 70_000);
  assert.match(rYear.replay.headline, /Replay 2026/);
  assert.equal(formatDurationPt(140_000), '2 min 20 s');
});

test('0.2.5 Isolamento estrito entre visitante, login, troca de perfis, logout e exclusão por confirmação', () => {
  const storage = createMemoryListeningStorage();
  const clock = makeClock();

  const guestSnap = { authenticated: false, activeProfile: null, user: null };
  const accountNoProfileSnap = {
    authenticated: true,
    activeProfile: null,
    user: { id: 'user-uuid-1', email: 'privado@exemplo.com' },
  };
  const profileASnap = {
    authenticated: true,
    activeProfile: { id: '11111111-1111-4111-8111-111111111111', name: 'Ana' },
    user: { id: 'user-uuid-1', email: 'privado@exemplo.com' },
  };
  const profileBSnap = {
    authenticated: true,
    activeProfile: { id: '22222222-2222-4222-8222-222222222222', name: 'Bruno' },
    user: { id: 'user-uuid-1', email: 'privado@exemplo.com' },
  };

  // Chaves de escopo nunca contêm e-mail
  assert.equal(resolveListeningScope(accountNoProfileSnap).scopeId.includes('@'), false);
  assert.equal(resolveListeningScope(profileASnap).scopeId, 'profile_11111111-1111-4111-8111-111111111111');

  const trackGuest = { recordingId: 'rec_g', title: 'Som Visitante', artist: 'Art G', durationMs: 120_000 };
  const trackA = { recordingId: 'rec_pa', title: 'Som Ana', artist: 'Art A', durationMs: 120_000 };
  const trackB = { recordingId: 'rec_pb', title: 'Som Bruno', artist: 'Art B', durationMs: 120_000 };

  const mgr = new ListeningInsightsManager({ storage, nowFn: clock.now, initialScope: guestSnap });
  mgr.setEnabled(true);
  simulateRealPlay(mgr, clock, trackGuest, 15_000);
  assert.equal(mgr.buildReport({ period: '7d' }).summary.totalMs, 15_000);

  // Login (conta sem perfil ainda) -> escopo isolado, opt-in desativado por padrão
  mgr.setScope(accountNoProfileSnap);
  assert.equal(mgr.enabled, false);
  assert.equal(mgr.buildReport({ period: '7d' }).summary.totalMs, 0);

  // Entra no Perfil A -> opt-in desativado por padrão; ativa e toca no meio de uma faixa
  mgr.setScope(profileASnap);
  assert.equal(mgr.enabled, false);
  mgr.setEnabled(true);
  mgr.onTrackChange(trackA, { startPositionMs: 0, isPlaying: false });
  mgr.onPlay(trackA, 0);
  for (let s = 1; s <= 8; s += 1) {
    clock.advance(1000);
    mgr.onTimeUpdate(s * 1000, trackA.durationMs);
  }

  // Troca em voo do Perfil A para Perfil B enquanto música ainda toca:
  // os 8s ficam só no Perfil A; Perfil B inicia desativado e zerado
  mgr.setScope(profileBSnap, { currentTrack: trackA, isPlaying: true, positionMs: 8000 });
  assert.equal(mgr.enabled, false);
  assert.equal(mgr.buildReport({ period: '7d' }).summary.totalMs, 0);
  mgr.setEnabled(true);
  simulateRealPlay(mgr, clock, trackB, 11_000);
  assert.equal(mgr.buildReport({ period: '7d' }).summary.totalMs, 11_000);

  // Volta para Perfil A: vê apenas os 8s de Ana, zero de Bruno e zero do Visitante
  mgr.setScope(profileASnap);
  const reportA = mgr.buildReport({ period: '7d' });
  assert.equal(reportA.enabled, true);
  assert.equal(reportA.summary.totalMs, 8000);
  assert.equal(reportA.topTracks[0].title, 'Som Ana');

  // Exclusão exige confirmação explícita
  const denied = mgr.clearScopeData({ confirmed: false });
  assert.equal(denied.ok, false);
  assert.equal(mgr.buildReport({ period: '7d' }).summary.totalMs, 8000);

  // Exclusão confirmada limpa apenas Perfil A
  const cleared = mgr.clearScopeData({ confirmed: true });
  assert.equal(cleared.ok, true);
  assert.equal(mgr.buildReport({ period: '7d' }).summary.totalMs, 0);

  // Perfil B permanece intacto
  mgr.setScope(profileBSnap);
  assert.equal(mgr.buildReport({ period: '7d' }).summary.totalMs, 11_000);

  // Logout retorna ao modo visitante e preserva apenas os dados do visitante
  mgr.setScope(guestSnap);
  const reportGuest = mgr.buildReport({ period: '7d' });
  assert.equal(reportGuest.scope.scopeId, 'guest');
  assert.equal(reportGuest.enabled, true);
  assert.equal(reportGuest.summary.totalMs, 15_000);
  assert.equal(reportGuest.topTracks[0].title, 'Som Visitante');
});

test('0.2.5 Privacidade absoluta: bloqueia caminhos, URLs, e-mails e tokens no storage e zero rede no módulo', async () => {
  const storage = createMemoryListeningStorage();
  const clock = makeClock();
  const mgr = new ListeningInsightsManager({ storage, nowFn: clock.now });
  mgr.setEnabled(true);

  const leakyTrack = {
    recordingId: 'C:\\Users\\joao\\Music\\segredo.mp3',
    title: 'C:\\Users\\joao\\Music\\segredo.mp3',
    artist: 'Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJyb2xlIjoiYW5vbiJ9.signature123',
    album: 'https://meu-servidor.interno/pasta?access_token=abc123456',
    folder: '/storage/emulated/0/Music/Privado',
    sourceRefId: 'content://com.android.externalstorage/tree/123',
    durationMs: 120_000,
  };

  const clean = sanitizeTrackMeta(leakyTrack);
  assert.match(clean.key, /^trk_[0-9a-f]{8}$/);
  assert.equal(clean.title, 'Faixa local');
  assert.equal(clean.artist, 'Artista desconhecido');
  assert.equal(clean.album, 'Sem álbum');
  assert.equal(sanitizeListeningLabel('contato@dominio.com', 'Artista desconhecido'), 'Artista desconhecido');
  assert.equal(sanitizeListeningLabel('/Users/maria/Musicas/faixa.mp3', 'Faixa local'), 'Faixa local');

  simulateRealPlay(mgr, clock, leakyTrack, 10_000);

  const keys = storage.keys();
  assert.equal(keys.length, 1);
  assert.equal(keys[0], `${LISTENING_STORAGE_PREFIX}guest`);
  const persistedRaw = storage.getItem(keys[0]);
  assert.equal(containsSensitiveListeningData(persistedRaw), false);
  assert.equal(/Users|joao|emulated|Bearer|eyJ|access_token|content:\/\/|https?:\/\//i.test(persistedRaw), false);

  // Auditoria estática do módulo: zero chamadas de rede/envio a terceiros
  const source = await fs.readFile(path.join(WEB_DIR, 'src', 'listening-insights.mjs'), 'utf8');
  const executableCode = source
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/\/\/.*$/gm, '');
  assert.equal(/\bfetch\s*\(|\bXMLHttpRequest\b|\bsendBeacon\b|\bWebSocket\b|\bEventSource\b/.test(executableCode), false);
});
