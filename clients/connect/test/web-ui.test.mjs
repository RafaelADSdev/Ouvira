import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  QueueEngine,
  activeLyricIndex,
  filterTracks,
  folded,
  millisText,
  parseLyrics,
  parseTrackFilename,
} from '../../web/src/logic.mjs';
import { renderQrSvg } from '../../web/src/qr.mjs';
import { WEB_VERSION } from '../../web/src/sync-contract.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..', '..', 'web');

test('Web logic: busca sem acentos folded(), formatação de tempo e parser LRC', () => {
  assert.equal(folded('  Música Romântica — Café  '), 'musica romantica — cafe');
  assert.equal(millisText(0), '0:00');
  assert.equal(millisText(135_000), '2:15');
  assert.equal(millisText(3_665_000), '1:01:05');

  const parsed = parseTrackFilename('02 - Caio Serra - Vento Sul.mp3', 'Viagem');
  assert.equal(parsed.artist, 'Caio Serra');
  assert.equal(parsed.title, 'Vento Sul');
  assert.equal(parsed.album, 'Viagem');

  const lrc = parseLyrics('[offset:500]\n[00:02.00]Primeira linha\n[00:05.50]Segunda linha');
  assert.equal(lrc.length, 2);
  assert.equal(lrc[0].time, 1500);
  assert.equal(lrc[1].time, 5000);
  assert.equal(activeLyricIndex(lrc, 1000), -1);
  assert.equal(activeLyricIndex(lrc, 2500), 0);
  assert.equal(activeLyricIndex(lrc, 6000), 1);

  const list = [
    { recordingId: '1', title: 'Coração', artist: 'Lina', album: 'Verão' },
    { recordingId: '2', title: 'Farol', artist: 'Maré', album: 'Norte' },
  ];
  assert.equal(filterTracks(list, 'coracao').length, 1);
  assert.equal(filterTracks(list, 'mare').length, 1);
});

test('Web QueueEngine: preserva repetições A, B, A, ordem do aleatório e retomada de checkpoint', () => {
  const q = new QueueEngine();
  const a = { recordingId: 'rec_A', title: 'A', artist: 'X', durationMs: 100_000 };
  const b = { recordingId: 'rec_B', title: 'B', artist: 'Y', durationMs: 120_000 };

  q.setQueue([a, b, a], 2);
  assert.equal(q.queue.length, 3);
  assert.notEqual(q.queue[0].occurrenceId, q.queue[2].occurrenceId);
  assert.equal(q.currentIndex, 2);
  assert.equal(q.current.recordingId, 'rec_A');

  q.positionMs = 45_000;
  q.saveSnapshot('Álbum antes da troca');
  q.setShuffle(true);
  assert.equal(q.shuffleOrder.length, 3);
  assert.equal(q.shuffleOrder[0], q.current.occurrenceId);

  const checkpoint = q.toCheckpoint();
  const restored = new QueueEngine(checkpoint);
  assert.equal(restored.queue.length, 3);
  assert.equal(restored.currentIndex, 2);
  assert.equal(restored.positionMs, 45_000);
  assert.equal(restored.shuffle, true);
  assert.deepEqual(restored.shuffleOrder, q.shuffleOrder);

  // Restaura snapshot salvo
  restored.setQueue([b], 0);
  assert.equal(restored.queue.length, 1);
  restored.restoreSnapshot();
  assert.equal(restored.queue.length, 3);
  assert.equal(restored.positionMs, 45_000);
});

test('Gerador QR SVG local offline funciona sem dependências externas', () => {
  const svg = renderQrSvg('http://127.0.0.1:47821/remote#pair=ABC-234&target=sess_123');
  assert.match(svg, /^<svg /);
  assert.match(svg, /<path fill="#101016" d="M/);
  assert.match(svg, /<\/svg>$/);
});

test('Web 0.3.0: versionamento, Downloads e Modo Viagem 2.0 PT-BR, preservação da 0.2.6/0.2.5/0.2.4 e regressão de versão', async () => {
  assert.equal(WEB_VERSION, '0.3.0');

  const [indexHtml, manifestRaw, syncCfgRaw, appSource, groupShareSource, audioEngineSource, listeningSource, integrationsSource, offlineSource] = await Promise.all([
    fs.readFile(path.join(WEB_DIR, 'index.html'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'manifest.webmanifest'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'sync-config.json'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'app.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'group-share.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'audio-engine.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'listening-insights.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'playlist-integrations.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'offline-downloads.mjs'), 'utf8'),
  ]);

  // Regressão de versão: Web 0.3.0 em todos os pontos visíveis e zero banners antigos 0.2.6/0.2.5/0.2.4
  assert.match(indexHtml, /Connect 0\.3\.0/);
  assert.match(indexHtml, /Web 0\.3\.0 · Local/);
  assert.equal(/Connect 0\.2\.6|Web 0\.2\.6|Connect 0\.2\.5|Web 0\.2\.5|Connect 0\.2\.4|Web 0\.2\.4/.test(indexHtml), false);
  assert.match(manifestRaw, /0\.3\.0/);
  assert.equal(/0\.2\.6|0\.2\.5|0\.2\.4/.test(manifestRaw), false);
  assert.match(appSource, /piloto 0\.3\.0/);
  assert.equal(/piloto 0\.2\.6|piloto 0\.2\.5|piloto 0\.2\.4/.test(appSource), false);

  // UI 0.3.0 PT-BR acessível: Downloads e Modo Viagem 2.0, consentimento, cota, lote, listas Sempre offline, relatório e remoção gerenciada
  assert.match(indexHtml, /data-nav="downloads"/);
  assert.match(indexHtml, /id="badge-downloads"/);
  assert.match(appSource, /renderDownloadsView/);
  assert.match(appSource, /Downloads e Modo Viagem 2\.0/);
  assert.match(appSource, /id="downloads-consent-confirm"/);
  assert.match(appSource, /id="btn-downloads-confirm-consent"/);
  assert.match(appSource, /id="btn-downloads-check-quota"/);
  assert.match(appSource, /id="downloads-batch-card"/);
  assert.match(appSource, /role="progressbar"/);
  assert.match(appSource, /id="btn-downloads-pause"/);
  assert.match(appSource, /id="btn-downloads-resume"/);
  assert.match(appSource, /id="btn-downloads-cancel"/);
  assert.match(appSource, /id="btn-downloads-retry"/);
  assert.match(appSource, /id="downloads-playlist-confirm"/);
  assert.match(appSource, /id="btn-downloads-confirm-playlist-rule"/);
  assert.match(appSource, /id="downloads-availability-report"/);
  assert.match(appSource, /id="downloads-play-offline-confirm"/);
  assert.match(appSource, /id="downloads-remove-confirm"/);
  assert.match(appSource, /id="downloads-clear-all-confirm"/);
  assert.match(appSource, /clearOfflinePlaybackAndUrls/);
  assert.match(appSource, /reevaluateAlwaysOffline/);
  assert.match(audioEngineSource, /clear\(\)/);
  assert.match(offlineSource, /ouvira-web-offline-v1/);

  // UI 0.2.6 PT-BR preservada: seção Integrações, busca responsiva, mapeamento CSV, prévia/confirmação, backup v1 e reprodução confirmada
  assert.match(indexHtml, /data-nav="integrations"/);
  assert.match(indexHtml, /id="badge-integrations"/);
  assert.match(indexHtml, /id="import-playlist-picker"/);
  assert.match(indexHtml, /id="import-backup-picker"/);
  assert.match(appSource, /renderIntegrationsView/);
  assert.match(appSource, /id="btn-integration-pick"/);
  assert.match(appSource, /id="btn-integration-restore-pick"/);
  assert.match(appSource, /id="btn-integration-export"/);
  assert.match(appSource, /id="btn-integration-save-draft"/);
  assert.match(appSource, /id="btn-integration-request-play"/);
  assert.match(appSource, /id="integration-play-confirm"/);
  assert.match(appSource, /id="btn-integration-confirm-play"/);
  assert.match(appSource, /id="btn-integration-reevaluate"/);
  assert.match(appSource, /id="btn-integration-pending-only"/);
  assert.match(appSource, /id="integration-review-search"/);
  assert.match(appSource, /id="btn-integration-csv-preview"/);
  assert.match(appSource, /reevaluateIntegrations/);
  assert.match(integrationsSource, /ouvira-imported-playlists/);

  // UI 0.2.5 PT-BR: aba Minha escuta, Replay, períodos (7/30 dias e ano), opt-in, confirmação e sugestão explicável local
  assert.match(indexHtml, /data-nav="listening"/);
  assert.match(indexHtml, /id="badge-listening"/);
  assert.match(appSource, /Minha escuta e Replay/);
  assert.match(appSource, /id="btn-listening-toggle-optin"/);
  assert.match(appSource, /id="btn-listening-request-clear"/);
  assert.match(appSource, /id="listening-clear-confirm"/);
  assert.match(appSource, /id="btn-listening-confirm-clear"/);
  assert.match(appSource, /Últimos 7 dias/);
  assert.match(appSource, /Últimos 30 dias/);
  assert.match(appSource, /Último ano/);
  assert.match(appSource, /Sugestões explicáveis locais/);
  assert.match(appSource, /id="btn-replay-play"/);
  assert.match(appSource, /syncListeningScope/);
  assert.match(audioEngineSource, /onSeeking/);
  assert.match(audioEngineSource, /onSeeked/);
  assert.match(audioEngineSource, /onBuffering/);
  assert.match(listeningSource, /enabled:\s*false/);

  // sync-config.json vazio preservado
  const syncCfg = JSON.parse(syncCfgRaw);
  assert.equal(syncCfg.supabaseUrl, '');
  assert.equal(syncCfg.supabaseAnonKey, '');
  assert.equal(syncCfg.redirectUrl, '');

  // UI de homologação PT-BR (0.2.3 preservada): diagnóstico manual, login convidado, cadastro e OAuth condicionais
  assert.match(appSource, /Diagnóstico do servidor/);
  assert.match(appSource, /GET \/auth\/v1\/settings/);
  assert.match(appSource, /id="btn-sync-diagnose"/);
  assert.match(appSource, /Login de convidado/);
  assert.match(appSource, /canSignUp \?/);
  assert.match(appSource, /canGoogle \?/);
  assert.match(appSource, /canMicrosoft \?/);
  assert.equal(/Entrar com Apple/i.test(appSource), false);
  assert.equal(/supabase\.co/i.test(appSource), false);

  // UI 0.2.4 preservada: armazenamento híbrido (Drive, Dropbox, OneDrive e NAS via pastas sincronizadas e seletor do SO)
  assert.match(indexHtml, /data-nav="groups"/);
  assert.match(appSource, /Google Drive/);
  assert.match(appSource, /Dropbox/);
  assert.match(appSource, /OneDrive/);
  assert.match(appSource, /NAS/);
  assert.match(appSource, /pastas sincronizadas/);
  assert.match(appSource, /seletor de documentos do SO/);
  assert.match(appSource, /distinto do OAuth direto/i);
  assert.match(appSource, /upload silencioso/i);

  // UI 0.2.4 preservada: grupos do perfil, revisão de metadados, confirmação, revalidação no servidor e retirada
  assert.match(appSource, /Grupos e compartilhamento/);
  assert.match(appSource, /id="btn-groups-load"/);
  assert.match(appSource, /id="btn-share-publish"/);
  assert.match(appSource, /id="share-confirm-publish"/);
  assert.match(appSource, /id="btn-share-confirm-apply"/);
  assert.match(appSource, /ouvira_org_list/);
  assert.match(appSource, /ouvira_share_list/);
  assert.match(appSource, /ouvira_share_publish/);
  assert.match(appSource, /ouvira_share_get/);

  // Privacidade: código executável de group-share.mjs nunca usa localStorage, sessionStorage, indexedDB nem timers
  const groupShareCode = groupShareSource
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/\/\/.*$/gm, '');
  assert.equal(/\blocalStorage\b|\bsessionStorage\b|\bindexedDB\b/.test(groupShareCode), false);
  assert.equal(/\bsetInterval\b|\bsetTimeout\b/.test(groupShareCode), false);

  // Preservação de fila, controle remoto (LAN + nuvem), temas (Escuro/AMOLED/Claro), consentimento e modo visitante
  assert.match(indexHtml, /data-theme-pick="escuro"/);
  assert.match(indexHtml, /data-theme-pick="amoled"/);
  assert.match(indexHtml, /data-theme-pick="claro"/);
  assert.match(appSource, /Confirmar e aplicar fila/);
  assert.match(appSource, /Aceitar controle neste navegador/);
  assert.match(appSource, /ConnectHostClient/);
  assert.match(appSource, /OuviraCloudRemoteClient/);
  assert.match(appSource, /visibilitychange/);
  assert.match(appSource, /Modo visitante/);
});
