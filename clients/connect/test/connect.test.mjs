import test from 'node:test';
import assert from 'node:assert/strict';
import { ConnectStore } from '../store.mjs';
import { createConnectServer } from '../server.mjs';
import { ERROR_CODES, PROTOCOL_VERSION, sanitizeTrack } from '../protocol.mjs';

test('ConnectStore: pareamento com código de uso único, expiração e revogação', () => {
  let now = 1_700_000_000_000;
  const store = new ConnectStore({ clock: () => now });

  const reg = store.registerSession({
    deviceName: 'Ouvira Web Sala',
    platform: 'web',
    state: {
      queue: [
        { recordingId: 'rec_a', title: 'Faixa A', artist: 'Artista', durationMs: 120_000 },
        { recordingId: 'rec_b', title: 'Faixa B', artist: 'Artista', durationMs: 140_000 },
      ],
      currentIndex: 0,
      playing: true,
    },
  });

  // Código expira após TTL
  const expiring = store.createPairCode(reg.session.sessionId, reg.hostToken, { ttlMs: 10_000 });
  assert.equal(expiring.ok, true);
  now += 15_000;
  const expiredClaim = store.claimPairCode({ code: expiring.pairingCode.code });
  assert.equal(expiredClaim.ok, false);
  assert.equal(expiredClaim.code, ERROR_CODES.PAIR_CODE_EXPIRED);

  // Novo código válido: uso único
  const fresh = store.createPairCode(reg.session.sessionId, reg.hostToken, { ttlMs: 60_000, sessionTtlMs: 30_000 });
  const claimed = store.claimPairCode({ code: fresh.pairingCode.code, controllerName: 'Android Pixel' });
  assert.equal(claimed.ok, true);
  assert.ok(claimed.controlToken.startsWith('ctrl_'));

  // Reuso do mesmo código deve falhar
  const secondClaim = store.claimPairCode({ code: fresh.pairingCode.code });
  assert.equal(secondClaim.ok, false);
  assert.equal(secondClaim.code, ERROR_CODES.PAIR_CODE_USED);

  // Revogação bloqueia comandos imediatamente
  const rev = store.revokePairing(reg.session.sessionId, reg.hostToken, claimed.pairing.pairingId);
  assert.equal(rev.ok, true);
  const cmdAfterRevoke = store.dispatchCommand(claimed.controlToken, {
    commandId: 'cmd_after_revoke',
    targetSessionId: reg.session.sessionId,
    type: 'next',
    ttlMs: 20_000,
  });
  assert.equal(cmdAfterRevoke.ok, false);
  assert.equal(cmdAfterRevoke.code, ERROR_CODES.PAIR_REVOKED);
});

test('ConnectStore: idempotência por commandId e descarte de comando expirado', () => {
  let now = 1_700_000_000_000;
  const store = new ConnectStore({ clock: () => now });
  const reg = store.registerSession({ deviceName: 'PC', platform: 'windows' });
  const code = store.createPairCode(reg.session.sessionId, reg.hostToken, { sessionTtlMs: 600_000 });
  const pair = store.claimPairCode({ code: code.pairingCode.code, controllerName: 'Android' });

  // Comando já expirado é rejeitado antes de chegar ao destino
  const expired = store.dispatchCommand(pair.controlToken, {
    commandId: 'cmd_old_1',
    targetSessionId: reg.session.sessionId,
    type: 'next',
    expiresAt: now - 1,
  });
  assert.equal(expired.ok, false);
  assert.equal(expired.code, ERROR_CODES.COMMAND_EXPIRED);
  const delayed = store.dispatchCommand(pair.controlToken, {
    commandId: 'cmd_old_transport', targetSessionId: reg.session.sessionId,
    type: 'next', issuedAt: now - 31_000, ttlMs: 30_000,
  });
  assert.equal(delayed.code, ERROR_CODES.COMMAND_EXPIRED);

  // Reenvio do mesmo commandId (ex.: troca Wi-Fi -> 4G) não avança duas faixas
  const first = store.dispatchCommand(pair.controlToken, {
    commandId: 'cmd_next_unique_1',
    targetSessionId: reg.session.sessionId,
    type: 'next',
    ttlMs: 30_000,
  });
  assert.equal(first.ok, true);
  assert.equal(first.deduplicated, false);

  const retry = store.dispatchCommand(pair.controlToken, {
    commandId: 'cmd_next_unique_1',
    targetSessionId: reg.session.sessionId,
    type: 'next',
    ttlMs: 30_000,
  });
  assert.equal(retry.ok, true);
  assert.equal(retry.deduplicated, true);

  const pending = store.pollPendingCommands(reg.session.sessionId, reg.hostToken);
  assert.equal(pending.commands.length, 1);
  assert.equal(pending.commands[0].commandId, 'cmd_next_unique_1');

  // Expiração da sessão de pareamento
  now += 700_000;
  const afterSessionExp = store.dispatchCommand(pair.controlToken, {
    commandId: 'cmd_after_session_exp',
    targetSessionId: reg.session.sessionId,
    type: 'pause',
    ttlMs: 30_000,
  });
  assert.equal(afterSessionExp.ok, false);
  assert.equal(afterSessionExp.code, ERROR_CODES.PAIR_EXPIRED);
});

test('ConnectStore: duas filas independentes, A-B-A preservado, transferência com fallback e restauração', () => {
  const store = new ConnectStore();

  // Celular na segunda ocorrência de A em [A, B, A] aos 2min15s
  const phone = store.registerSession({
    deviceName: 'Android',
    platform: 'android',
    state: {
      queue: [
        { occurrenceId: 'occ_1', recordingId: 'rec_A', title: 'Música A', durationMs: 200_000 },
        { occurrenceId: 'occ_2', recordingId: 'rec_B', title: 'Música B', durationMs: 180_000 },
        { occurrenceId: 'occ_3', recordingId: 'rec_A', title: 'Música A', durationMs: 200_000 },
      ],
      currentIndex: 2,
      positionMs: 135_000,
      playing: true,
      availableRecordingIds: ['rec_A', 'rec_B'],
    },
  });

  // PC no meio de outro álbum, SEM acesso a rec_A inicialmente
  const pc = store.registerSession({
    deviceName: 'Windows',
    platform: 'windows',
    state: {
      queue: [
        { occurrenceId: 'pc_1', recordingId: 'rec_album_1', title: 'Álbum PC 1', durationMs: 240_000 },
      ],
      currentIndex: 0,
      positionMs: 42_000,
      playing: false,
      availableRecordingIds: ['rec_album_1'],
    },
  });

  const code = store.createPairCode(pc.session.sessionId, pc.hostToken);
  const pair = store.claimPairCode({ code: code.pairingCode.code, controllerName: 'Android' });

  // Tentativa 1: destino não tem acesso à gravação -> mantém origem tocando e fila do PC intacta!
  const rejected = store.transferSession(phone.hostToken, {
    transferId: 'trf_missing_1',
    sourceSessionId: phone.session.sessionId,
    targetSessionId: pc.session.sessionId,
    targetControlToken: pair.controlToken,
  });
  assert.equal(rejected.ok, false);
  assert.equal(rejected.code, ERROR_CODES.RECORDING_UNAVAILABLE);
  assert.equal(store.getSession(phone.session.sessionId).state.playing, true);
  assert.equal(store.getSession(pc.session.sessionId).state.queue[0].recordingId, 'rec_album_1');

  // Agora PC passa a ter acesso a rec_A e rec_B -> transferência preserva segunda ocorrência de A e salva álbum anterior!
  store.updateSessionState(pc.session.sessionId, pc.hostToken, {
    availableRecordingIds: ['rec_album_1', 'rec_A', 'rec_B'],
  });
  const okTransfer = store.transferSession(phone.hostToken, {
    transferId: 'trf_ok_1',
    sourceSessionId: phone.session.sessionId,
    targetSessionId: pc.session.sessionId,
    targetControlToken: pair.controlToken,
    mode: 'replace_save_previous',
  });
  assert.equal(okTransfer.ok, true);
  assert.equal(okTransfer.targetSession.state.currentIndex, 2);
  assert.equal(okTransfer.targetSession.state.currentOccurrenceId, 'occ_3');
  assert.equal(okTransfer.targetSession.state.positionMs, 135_000);
  assert.equal(okTransfer.sourceSession.state.playing, false);
  assert.equal(okTransfer.targetSession.previousSessions.length, 1);

  // Reenvio do mesmo transferId não faz segunda troca
  const dupTransfer = store.transferSession(phone.hostToken, {
    transferId: 'trf_ok_1',
    sourceSessionId: phone.session.sessionId,
    targetSessionId: pc.session.sessionId,
    targetControlToken: pair.controlToken,
  });
  assert.equal(dupTransfer.deduplicated, true);

  // Restaurar álbum anterior do PC
  const restored = store.restorePreviousSession(pc.session.sessionId, pc.hostToken);
  assert.equal(restored.ok, true);
  assert.equal(restored.session.state.queue[0].recordingId, 'rec_album_1');
  assert.equal(restored.session.state.positionMs, 42_000);
});

test('Segurança e privacidade: bloqueia bind fora do loopback por padrão e remove caminhos privados', () => {
  assert.throws(
    () => createConnectServer({ host: '0.0.0.0', port: 0 }),
    /Segurança local/,
  );

  const clean = sanitizeTrack({
    recordingId: 'rec_1',
    title: 'Minha Música',
    filePath: 'C:\\Users\\privado\\musica.mp3',
    email: 'pessoa@exemplo.com',
    driveToken: 'segredo',
  });
  assert.equal('filePath' in clean, false);
  assert.equal('email' in clean, false);
  assert.equal('driveToken' in clean, false);
});

test('Servidor HTTP+SSE local (127.0.0.1): fluxo completo Web Player <-> Controle Remoto Android', async () => {
  const srv = createConnectServer({ host: '127.0.0.1', port: 0 });
  const info = await srv.listen();

  try {
    // 1. Saúde e entrega estática do Player Web, /remote e Manrope
    const health = await fetch(`${info.baseUrl}/api/v1/health`).then((r) => r.json());
    assert.equal(health.ok, true);
    assert.equal(health.protocolVersion, PROTOCOL_VERSION);
    assert.equal(health.loopbackOnly, true);

    const webRes = await fetch(`${info.baseUrl}/`);
    assert.equal(webRes.status, 200);
    assert.equal(webRes.headers.get('referrer-policy'), 'no-referrer');
    const webHtml = await webRes.text();
    assert.match(webHtml, /Ouvira Web/);

    const remoteRes = await fetch(`${info.baseUrl}/remote`);
    assert.equal(remoteRes.status, 200);
    assert.match(await remoteRes.text(), /Ouvira Connect/);

    const fontRes = await fetch(`${info.baseUrl}/assets/fonts/manrope.ttf`);
    assert.equal(fontRes.status, 200);

    // 2. Player Web registra sessão
    const reg = await fetch(`${info.baseUrl}/api/v1/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceName: 'Ouvira Web Teste',
        platform: 'web',
        state: {
          queue: [
            { occurrenceId: 'occ_1', recordingId: 'rec_1', title: 'Faixa 1', artist: 'Teste', durationMs: 16_000 },
            { occurrenceId: 'occ_2', recordingId: 'rec_2', title: 'Faixa 2', artist: 'Teste', durationMs: 16_000 },
          ],
          currentIndex: 0,
          playing: false,
        },
      }),
    }).then((r) => r.json());
    assert.equal(reg.ok, true);

    // 3. Gera código + URL segura (#pair=...)
    const pairCodeResp = await fetch(`${info.baseUrl}/api/v1/sessions/${reg.session.sessionId}/pair-codes`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${reg.hostToken}`,
      },
      body: JSON.stringify({ ttlMs: 60_000 }),
    }).then((r) => r.json());
    assert.equal(pairCodeResp.ok, true);
    assert.match(pairCodeResp.pairingCode.remoteUrl, /\/remote#pair=/);

    // 4. Navegador Android pareia com o código
    const claim = await fetch(`${info.baseUrl}/api/v1/pairings/claim`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        code: pairCodeResp.pairingCode.code,
        controllerName: 'Android Chrome',
        controllerPlatform: 'android-browser',
      }),
    }).then((r) => r.json());
    assert.equal(claim.ok, true);

    // 5. Abre SSE do host e dispara comando pelo controle remoto
    const sseAbort = new AbortController();
    const ssePromise = (async () => {
      const streamRes = await fetch(
        `${info.baseUrl}/api/v1/events/host?sessionId=${encodeURIComponent(reg.session.sessionId)}`,
        {
          headers: { Authorization: `Bearer ${reg.hostToken}` },
          signal: sseAbort.signal,
        },
      );
      const reader = streamRes.body.getReader();
      const decoder = new TextDecoder();
      let buf = '';
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        buf += decoder.decode(value, { stream: true });
        if (buf.includes('event: command')) {
          sseAbort.abort();
          return buf;
        }
      }
      return buf;
    })();

    // Aguarda breve instante para conexão SSE ficar ativa
    await new Promise((r) => setTimeout(r, 80));

    const cmdPayload = {
      commandId: 'cmd_http_next_1',
      targetSessionId: reg.session.sessionId,
      type: 'next',
      ttlMs: 30_000,
    };
    const send1 = await fetch(`${info.baseUrl}/api/v1/commands`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${claim.controlToken}`,
      },
      body: JSON.stringify(cmdPayload),
    }).then((r) => r.json());
    assert.equal(send1.ok, true);
    assert.equal(send1.deduplicated, false);

    // Reenvio idempotente
    const send2 = await fetch(`${info.baseUrl}/api/v1/commands`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${claim.controlToken}`,
      },
      body: JSON.stringify(cmdPayload),
    }).then((r) => r.json());
    assert.equal(send2.ok, true);
    assert.equal(send2.deduplicated, true);

    const sseReceived = await ssePromise;
    assert.match(sseReceived, /cmd_http_next_1/);

    // 6. Host confirma comando (ACK)
    const ack = await fetch(`${info.baseUrl}/api/v1/sessions/${reg.session.sessionId}/commands/cmd_http_next_1/ack`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${reg.hostToken}`,
      },
      body: JSON.stringify({
        status: 'executed',
        message: 'Avançado para Faixa 2',
        state: { currentIndex: 1, playing: true },
      }),
    }).then((r) => r.json());
    assert.equal(ack.ok, true);
    assert.equal(ack.session.state.currentIndex, 1);

    // 7. Revoga pareamento e confirma bloqueio 403
    await fetch(`${info.baseUrl}/api/v1/sessions/${reg.session.sessionId}/pairings/${claim.pairing.pairingId}`, {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${reg.hostToken}` },
    });
    const blocked = await fetch(`${info.baseUrl}/api/v1/commands`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${claim.controlToken}`,
      },
      body: JSON.stringify({
        commandId: 'cmd_blocked_after_revoke',
        targetSessionId: reg.session.sessionId,
        type: 'pause',
        ttlMs: 30_000,
      }),
    });
    assert.equal(blocked.status, 403);
  } finally {
    await srv.close();
  }
});
