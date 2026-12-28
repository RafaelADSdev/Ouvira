import crypto from 'node:crypto';
import {
  DEFAULT_PAIR_CODE_TTL_MS,
  DEFAULT_PAIR_SESSION_TTL_MS,
  ERROR_CODES,
  MAX_RECEIPT_HISTORY,
  PROTOCOL_VERSION,
  TRANSFER_MODES,
  sanitizeSessionState,
  validateCommandEnvelope,
} from './protocol.mjs';

const CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';

function randomPairCode() {
  const bytes = crypto.randomBytes(6);
  let out = '';
  for (let i = 0; i < 6; i += 1) {
    out += CODE_ALPHABET[bytes[i] % CODE_ALPHABET.length];
  }
  return `${out.slice(0, 3)}-${out.slice(3)}`;
}

function randomToken(prefix) {
  return `${prefix}_${crypto.randomBytes(24).toString('base64url')}`;
}

export function normalizePairCode(code) {
  const clean = String(code ?? '').toUpperCase().replace(/[^A-Z0-9]/g, '');
  if (clean.length !== 6) return clean;
  return `${clean.slice(0, 3)}-${clean.slice(3)}`;
}

/**
 * Motor em memória do Ouvira Connect v1.
 * - Mantém sessões independentes por aparelho/perfil/fila.
 * - Gerencia códigos de pareamento com expiração e uso único.
 * - Mantém vínculos (pairings) revogáveis com validade explícita.
 * - Deduplica comandos por `commandId` (idempotência) e descarta comandos expirados.
 * - Suporta transferência segura entre sessões com prévia, preservação de fila anterior e fallback se o destino não puder abrir a gravação.
 */
export class ConnectStore {
  constructor({ clock = () => Date.now() } = {}) {
    this.clock = clock;
    this.sessions = new Map();       // sessionId -> SessionRecord
    this.hostTokens = new Map();     // hostToken -> sessionId
    this.pairCodes = new Map();      // normalizedCode -> PairCodeRecord
    this.pairings = new Map();       // pairingId -> PairingRecord
    this.pairTokens = new Map();     // controlToken -> pairingId
    this.receipts = new Map();       // `${targetSessionId}:${commandId}` -> CommandReceipt
    this.transfers = new Map();      // transferId -> TransferRecord
    this.listeners = new Set();      // (event) => void
  }

  now() {
    return this.clock();
  }

  subscribe(fn) {
    this.listeners.add(fn);
    return () => this.listeners.delete(fn);
  }

  emit(event) {
    for (const listener of this.listeners) {
      try {
        listener(event);
      } catch {
        // Isola falhas de ouvintes SSE individuais.
      }
    }
  }

  registerSession({
    sessionId,
    deviceName = 'Player Ouvira',
    platform = 'web',
    profileId = 'visitante',
    profileName = 'Visitante',
    capabilities = {},
    state = {},
  } = {}) {
    const now = this.now();
    const id = String(sessionId || `sess_${crypto.randomBytes(6).toString('hex')}`);
    const existing = this.sessions.get(id);
    const hostToken = existing?.hostToken || randomToken('host');

    const record = {
      sessionId: id,
      hostToken,
      deviceName: String(deviceName).slice(0, 64),
      platform: String(platform).slice(0, 24),
      profileId: String(profileId).slice(0, 48),
      profileName: String(profileName).slice(0, 48),
      capabilities: {
        canPlayLocal: capabilities.canPlayLocal !== false,
        canReceiveCommands: capabilities.canReceiveCommands !== false,
        canTransfer: capabilities.canTransfer !== false,
        requiresInteractionForAutoplay: Boolean(capabilities.requiresInteractionForAutoplay),
      },
      connected: true,
      createdAt: existing?.createdAt || now,
      lastSeenAt: now,
      state: sanitizeSessionState({ ...state, updatedAt: now }),
      previousSessions: existing?.previousSessions || [],
      pendingCommands: existing?.pendingCommands || [],
    };

    this.sessions.set(id, record);
    this.hostTokens.set(hostToken, id);

    this.emit({
      type: 'session_updated',
      sessionId: id,
      session: this.publicSession(record),
    });

    return {
      protocolVersion: PROTOCOL_VERSION,
      session: this.publicSession(record),
      hostToken,
    };
  }

  authenticateHost(hostToken, expectedSessionId = null) {
    if (!hostToken) return null;
    const sessionId = this.hostTokens.get(hostToken);
    if (!sessionId) return null;
    if (expectedSessionId && sessionId !== expectedSessionId) return null;
    return this.sessions.get(sessionId) || null;
  }

  updateSessionState(sessionId, hostToken, nextState) {
    const session = this.authenticateHost(hostToken, sessionId);
    if (!session) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de sessão inválido.' };
    }
    const now = this.now();
    session.lastSeenAt = now;
    session.connected = true;
    session.state = sanitizeSessionState({
      ...session.state,
      ...nextState,
      savedSessionCount: session.previousSessions.length,
      updatedAt: now,
    });

    this.emit({
      type: 'session_updated',
      sessionId,
      session: this.publicSession(session),
    });

    return { ok: true, session: this.publicSession(session) };
  }

  heartbeatSession(sessionId, hostToken) {
    const session = this.authenticateHost(hostToken, sessionId);
    if (!session) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de sessão inválido.' };
    }
    session.lastSeenAt = this.now();
    session.connected = true;
    return { ok: true, lastSeenAt: session.lastSeenAt };
  }

  publicSession(session) {
    return {
      sessionId: session.sessionId,
      deviceName: session.deviceName,
      platform: session.platform,
      profileId: session.profileId,
      profileName: session.profileName,
      capabilities: { ...session.capabilities },
      connected: session.connected,
      createdAt: session.createdAt,
      lastSeenAt: session.lastSeenAt,
      state: {
        ...session.state,
        savedSessionCount: session.previousSessions.length,
      },
      previousSessions: session.previousSessions.map((s) => ({
        snapshotId: s.snapshotId,
        label: s.label,
        savedAt: s.savedAt,
        trackCount: s.state.queue.length,
        currentTitle: s.state.queue[s.state.currentIndex]?.title || null,
        positionMs: s.state.positionMs,
      })),
    };
  }

  listSessions() {
    return [...this.sessions.values()].map((s) => this.publicSession(s));
  }

  getSession(sessionId) {
    const s = this.sessions.get(sessionId);
    return s ? this.publicSession(s) : null;
  }

  createPairCode(sessionId, hostToken, {
    ttlMs = DEFAULT_PAIR_CODE_TTL_MS,
    sessionTtlMs = DEFAULT_PAIR_SESSION_TTL_MS,
    label = 'Controle remoto',
  } = {}) {
    const session = this.authenticateHost(hostToken, sessionId);
    if (!session) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de sessão inválido.' };
    }
    const now = this.now();
    const boundedTtl = Math.max(5_000, Math.min(Number(ttlMs) || DEFAULT_PAIR_CODE_TTL_MS, 30 * 60 * 1000));
    const boundedSessionTtl = Math.max(
      15_000,
      Math.min(Number(sessionTtlMs) || DEFAULT_PAIR_SESSION_TTL_MS, 24 * 60 * 60 * 1000),
    );

    let code = randomPairCode();
    while (this.pairCodes.has(code)) {
      code = randomPairCode();
    }

    const record = {
      code,
      targetSessionId: sessionId,
      label: String(label).slice(0, 64),
      createdAt: now,
      expiresAt: now + boundedTtl,
      sessionTtlMs: boundedSessionTtl,
      usedAt: null,
      revokedAt: null,
    };
    this.pairCodes.set(code, record);

    return {
      ok: true,
      pairingCode: {
        code: record.code,
        targetSessionId: record.targetSessionId,
        deviceName: session.deviceName,
        platform: session.platform,
        createdAt: record.createdAt,
        expiresAt: record.expiresAt,
        sessionTtlMs: record.sessionTtlMs,
      },
    };
  }

  claimPairCode({ code, controllerName = 'Navegador Android', controllerPlatform = 'android-web' } = {}) {
    const now = this.now();
    const normalized = normalizePairCode(code);
    const entry = this.pairCodes.get(normalized);

    if (!entry) {
      return {
        ok: false,
        status: 404,
        code: ERROR_CODES.PAIR_CODE_INVALID,
        message: 'Código de pareamento não encontrado.',
      };
    }
    if (entry.revokedAt) {
      return {
        ok: false,
        status: 410,
        code: ERROR_CODES.PAIR_REVOKED,
        message: 'Este código de pareamento foi revogado.',
      };
    }
    if (entry.usedAt) {
      return {
        ok: false,
        status: 409,
        code: ERROR_CODES.PAIR_CODE_USED,
        message: 'Este código de pareamento já foi utilizado. Gere um novo código no aparelho de destino.',
      };
    }
    if (now >= entry.expiresAt) {
      return {
        ok: false,
        status: 410,
        code: ERROR_CODES.PAIR_CODE_EXPIRED,
        message: 'Código de pareamento expirado. Gere um novo código no aparelho de destino.',
      };
    }

    const target = this.sessions.get(entry.targetSessionId);
    if (!target) {
      return {
        ok: false,
        status: 404,
        code: ERROR_CODES.NOT_FOUND,
        message: 'Sessão de destino não está mais ativa.',
      };
    }

    entry.usedAt = now;
    const pairingId = `pair_${crypto.randomBytes(6).toString('hex')}`;
    const controlToken = randomToken('ctrl');

    const pairing = {
      pairingId,
      controlToken,
      code: entry.code,
      targetSessionId: target.sessionId,
      controllerName: String(controllerName).slice(0, 64),
      controllerPlatform: String(controllerPlatform).slice(0, 32),
      createdAt: now,
      expiresAt: now + entry.sessionTtlMs,
      revokedAt: null,
      lastCommandAt: null,
    };

    this.pairings.set(pairingId, pairing);
    this.pairTokens.set(controlToken, pairingId);

    this.emit({
      type: 'pairing_created',
      sessionId: target.sessionId,
      pairing: this.publicPairing(pairing),
    });

    return {
      ok: true,
      pairing: this.publicPairing(pairing),
      controlToken,
      targetSession: this.publicSession(target),
    };
  }

  publicPairing(pairing) {
    const now = this.now();
    return {
      pairingId: pairing.pairingId,
      code: pairing.code,
      targetSessionId: pairing.targetSessionId,
      controllerName: pairing.controllerName,
      controllerPlatform: pairing.controllerPlatform,
      createdAt: pairing.createdAt,
      expiresAt: pairing.expiresAt,
      revokedAt: pairing.revokedAt,
      lastCommandAt: pairing.lastCommandAt,
      active: !pairing.revokedAt && now < pairing.expiresAt,
    };
  }

  listPairings(sessionId, hostToken) {
    const session = this.authenticateHost(hostToken, sessionId);
    if (!session) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de sessão inválido.' };
    }
    const items = [...this.pairings.values()]
      .filter((p) => p.targetSessionId === sessionId)
      .map((p) => this.publicPairing(p));
    const activeCodes = [...this.pairCodes.values()]
      .filter((c) => c.targetSessionId === sessionId && !c.usedAt && !c.revokedAt && this.now() < c.expiresAt)
      .map((c) => ({
        code: c.code,
        createdAt: c.createdAt,
        expiresAt: c.expiresAt,
      }));
    return { ok: true, pairings: items, activeCodes };
  }

  revokePairing(sessionId, hostToken, pairingId) {
    const session = this.authenticateHost(hostToken, sessionId);
    if (!session) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de sessão inválido.' };
    }
    const pairing = this.pairings.get(pairingId);
    if (!pairing || pairing.targetSessionId !== sessionId) {
      return { ok: false, status: 404, code: ERROR_CODES.NOT_FOUND, message: 'Pareamento não encontrado.' };
    }
    pairing.revokedAt = this.now();
    this.emit({
      type: 'pairing_revoked',
      sessionId,
      pairingId,
      pairing: this.publicPairing(pairing),
    });
    return { ok: true, pairing: this.publicPairing(pairing) };
  }

  revokeSelfPairing(controlToken) {
    const pairingId = this.pairTokens.get(controlToken);
    if (!pairingId) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de controle inválido.' };
    }
    const pairing = this.pairings.get(pairingId);
    if (!pairing) {
      return { ok: false, status: 404, code: ERROR_CODES.NOT_FOUND, message: 'Pareamento não encontrado.' };
    }
    pairing.revokedAt = this.now();
    this.emit({
      type: 'pairing_revoked',
      sessionId: pairing.targetSessionId,
      pairingId: pairing.pairingId,
      pairing: this.publicPairing(pairing),
    });
    return { ok: true, pairing: this.publicPairing(pairing) };
  }

  revokeAllPairings(sessionId, hostToken) {
    const session = this.authenticateHost(hostToken, sessionId);
    if (!session) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de sessão inválido.' };
    }
    const now = this.now();
    let revokedCount = 0;
    for (const pairing of this.pairings.values()) {
      if (pairing.targetSessionId === sessionId && !pairing.revokedAt) {
        pairing.revokedAt = now;
        revokedCount += 1;
        this.emit({
          type: 'pairing_revoked',
          sessionId,
          pairingId: pairing.pairingId,
          pairing: this.publicPairing(pairing),
        });
      }
    }
    for (const code of this.pairCodes.values()) {
      if (code.targetSessionId === sessionId && !code.revokedAt) {
        code.revokedAt = now;
      }
    }
    return { ok: true, revokedCount };
  }

  validateController(controlToken, targetSessionId = null) {
    const now = this.now();
    if (!controlToken) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de controle ausente.' };
    }
    const pairingId = this.pairTokens.get(controlToken);
    if (!pairingId) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de controle inválido.' };
    }
    const pairing = this.pairings.get(pairingId);
    if (!pairing) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Pareamento inexistente.' };
    }
    if (pairing.revokedAt) {
      return {
        ok: false,
        status: 403,
        code: ERROR_CODES.PAIR_REVOKED,
        message: 'Acesso revogado pelo aparelho de destino.',
      };
    }
    if (now >= pairing.expiresAt) {
      return {
        ok: false,
        status: 401,
        code: ERROR_CODES.PAIR_EXPIRED,
        message: 'Sessão de pareamento expirada. Pareie novamente com um código novo.',
      };
    }
    if (targetSessionId && pairing.targetSessionId !== targetSessionId) {
      return {
        ok: false,
        status: 403,
        code: ERROR_CODES.TARGET_MISMATCH,
        message: 'Este pareamento não autoriza controlar a sessão solicitada.',
      };
    }
    return { ok: true, pairing };
  }

  getControlledSession(controlToken) {
    const auth = this.validateController(controlToken);
    if (!auth.ok) return auth;
    const target = this.sessions.get(auth.pairing.targetSessionId);
    if (!target) {
      return { ok: false, status: 404, code: ERROR_CODES.NOT_FOUND, message: 'Sessão de destino indisponível.' };
    }
    return {
      ok: true,
      pairing: this.publicPairing(auth.pairing),
      session: this.publicSession(target),
    };
  }

  /**
   * Envia um comando de um controlador pareado (ou host local) para uma sessão alvo.
   * Garante:
   * - Pareamento ativo, não revogado e não expirado.
   * - Validação de `expiresAt` do comando (nunca executa comando vencido).
   * - Idempotência estrita por `(targetSessionId, commandId)` (reenvio retorna recibo original com `deduplicated: true`).
   */
  dispatchCommand(controlToken, body) {
    const now = this.now();
    const validation = validateCommandEnvelope(body, now);
    if (!validation.ok) {
      const status = validation.code === ERROR_CODES.COMMAND_EXPIRED ? 410 : 400;
      return { ok: false, status, code: validation.code, message: validation.message };
    }

    const cmd = validation.command;
    const auth = this.validateController(controlToken, cmd.targetSessionId);
    if (!auth.ok) return auth;

    const target = this.sessions.get(cmd.targetSessionId);
    if (!target) {
      return { ok: false, status: 404, code: ERROR_CODES.NOT_FOUND, message: 'Sessão de destino não encontrada.' };
    }

    const receiptKey = `${cmd.targetSessionId}:${cmd.commandId}`;
    const existingReceipt = this.receipts.get(receiptKey);
    if (existingReceipt) {
      return {
        ok: true,
        deduplicated: true,
        receipt: { ...existingReceipt, deduplicated: true },
        session: this.publicSession(target),
      };
    }

    auth.pairing.lastCommandAt = now;

    const receipt = {
      commandId: cmd.commandId,
      type: cmd.type,
      targetSessionId: cmd.targetSessionId,
      pairingId: auth.pairing.pairingId,
      controllerName: auth.pairing.controllerName,
      payload: cmd.payload,
      issuedAt: cmd.issuedAt,
      expiresAt: cmd.expiresAt,
      acceptedAt: now,
      acknowledgedAt: null,
      status: 'dispatched',
      message: 'Comando entregue ao aparelho de destino.',
      deduplicated: false,
    };

    // Comandos que também operam no histórico de sessões do servidor (restore_previous_session)
    if (cmd.type === 'restore_previous_session') {
      const restored = this._restorePreviousSessionInternal(target, cmd.payload?.snapshotId);
      if (!restored.ok) {
        receipt.status = 'rejected';
        receipt.message = restored.message;
        receipt.acknowledgedAt = now;
        this._storeReceipt(receiptKey, receipt);
        return { ok: false, status: restored.status, code: restored.code, message: restored.message, receipt };
      }
      receipt.payload = { ...cmd.payload, restoredState: restored.snapshot.state, snapshotId: restored.snapshot.snapshotId };
    }

    this._storeReceipt(receiptKey, receipt);
    target.pendingCommands.push({
      commandId: cmd.commandId,
      type: cmd.type,
      targetSessionId: cmd.targetSessionId,
      pairingId: auth.pairing.pairingId,
      controllerName: auth.pairing.controllerName,
      payload: receipt.payload,
      issuedAt: cmd.issuedAt,
      expiresAt: cmd.expiresAt,
      acceptedAt: now,
    });

    this.emit({
      type: 'command',
      sessionId: target.sessionId,
      command: target.pendingCommands[target.pendingCommands.length - 1],
    });

    return {
      ok: true,
      deduplicated: false,
      receipt,
      session: this.publicSession(target),
    };
  }

  pollPendingCommands(sessionId, hostToken) {
    const session = this.authenticateHost(hostToken, sessionId);
    if (!session) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de sessão inválido.' };
    }
    const now = this.now();
    const fresh = [];
    for (const cmd of session.pendingCommands) {
      if (now >= cmd.expiresAt) {
        const key = `${sessionId}:${cmd.commandId}`;
        const receipt = this.receipts.get(key);
        if (receipt && receipt.status === 'dispatched') {
          receipt.status = 'expired';
          receipt.message = 'Comando expirou antes de ser confirmado pelo destino.';
          receipt.acknowledgedAt = now;
        }
      } else {
        fresh.push(cmd);
      }
    }
    session.pendingCommands = [];
    session.lastSeenAt = now;
    return { ok: true, commands: fresh };
  }

  acknowledgeCommand(sessionId, hostToken, { commandId, status = 'executed', message = 'Executado', state = null } = {}) {
    const session = this.authenticateHost(hostToken, sessionId);
    if (!session) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de sessão inválido.' };
    }
    const key = `${sessionId}:${String(commandId ?? '')}`;
    const receipt = this.receipts.get(key);
    if (!receipt) {
      return { ok: false, status: 404, code: ERROR_CODES.NOT_FOUND, message: 'Comando não encontrado.' };
    }
    const now = this.now();
    receipt.status = String(status);
    receipt.message = String(message);
    receipt.acknowledgedAt = now;
    session.pendingCommands = session.pendingCommands.filter((c) => c.commandId !== commandId);

    if (state && typeof state === 'object') {
      session.state = sanitizeSessionState({
        ...session.state,
        ...state,
        savedSessionCount: session.previousSessions.length,
        updatedAt: now,
      });
    }

    this.emit({
      type: 'command_ack',
      sessionId,
      receipt: { ...receipt },
      session: this.publicSession(session),
    });

    return { ok: true, receipt: { ...receipt }, session: this.publicSession(session) };
  }

  getCommandReceipt(targetSessionId, commandId, token) {
    const isHost = Boolean(this.authenticateHost(token, targetSessionId));
    const ctrl = isHost ? { ok: true } : this.validateController(token, targetSessionId);
    if (!ctrl.ok) return ctrl;

    const receipt = this.receipts.get(`${targetSessionId}:${commandId}`);
    if (!receipt) {
      return { ok: false, status: 404, code: ERROR_CODES.NOT_FOUND, message: 'Recibo de comando não encontrado.' };
    }
    return { ok: true, receipt: { ...receipt } };
  }

  /**
   * Transferência segura de reprodução entre duas sessões (regra de orquestracao-0.2.0.md):
   * - Identificador próprio (`transferId`) evita duas trocas por reenvio.
   * - Confirma se o destino tem acesso à gravação atual (`availableRecordingIds`) antes de alterar a fila do destino ou pausar a origem.
   * - Preserva automaticamente a sessão anterior do destino quando o modo for `replace_save_previous` (padrão).
   * - Preserva a ocorrência exata (ex.: segunda ocorrência de A em A, B, A).
   */
  transferSession(sourceHostToken, {
    transferId,
    sourceSessionId,
    targetSessionId,
    targetControlToken,
    mode = 'replace_save_previous',
    saveLabel = null,
  } = {}) {
    const now = this.now();
    const id = String(transferId || '').trim();
    if (!id) {
      return { ok: false, status: 400, code: ERROR_CODES.BAD_REQUEST, message: 'transferId obrigatório.' };
    }
    if (!TRANSFER_MODES.includes(mode)) {
      return { ok: false, status: 400, code: ERROR_CODES.BAD_REQUEST, message: `Modo de transferência inválido: ${mode}.` };
    }

    const existing = this.transfers.get(id);
    if (existing) {
      return { ok: existing.ok, status: existing.status, deduplicated: true, transfer: existing.transfer };
    }

    const source = this.authenticateHost(sourceHostToken, sourceSessionId);
    if (!source) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Sessão de origem não autenticada.' };
    }
    const targetAuth = this.validateController(targetControlToken, targetSessionId);
    if (!targetAuth.ok) return targetAuth;

    const target = this.sessions.get(targetSessionId);
    if (!target) {
      return { ok: false, status: 404, code: ERROR_CODES.NOT_FOUND, message: 'Sessão de destino não encontrada.' };
    }

    const currentTrack = source.state.queue[source.state.currentIndex];
    if (!currentTrack) {
      return { ok: false, status: 400, code: ERROR_CODES.BAD_REQUEST, message: 'A sessão de origem não possui faixa selecionada.' };
    }

    const targetAvailable = new Set(target.state.availableRecordingIds || []);
    const targetCanOpen = targetAvailable.has(currentTrack.recordingId);
    if (!targetCanOpen) {
      const failed = {
        transferId: id,
        status: 'rejected_unavailable',
        sourceKeptPlaying: source.state.playing,
        targetQueuePreserved: true,
        recordingId: currentTrack.recordingId,
        occurrenceId: currentTrack.occurrenceId,
        reason: 'O aparelho de destino não possui acesso à gravação atual; a origem continua tocando e a fila do destino foi preservada.',
        createdAt: now,
      };
      this.transfers.set(id, { ok: false, status: 409, transfer: failed });
      return {
        ok: false,
        status: 409,
        code: ERROR_CODES.RECORDING_UNAVAILABLE,
        message: failed.reason,
        transfer: failed,
      };
    }

    // Salva a sessão anterior do destino antes de alterar
    let savedSnapshot = null;
    if (mode === 'replace_save_previous' && target.state.queue.length > 0) {
      savedSnapshot = {
        snapshotId: `snap_${crypto.randomBytes(5).toString('hex')}`,
        label: saveLabel || `Sessão anterior (${new Date(now).toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' })})`,
        savedAt: now,
        state: structuredClone(target.state),
      };
      target.previousSessions.unshift(savedSnapshot);
      if (target.previousSessions.length > 10) {
        target.previousSessions.length = 10;
      }
    }

    // Calcula nova fila do destino preservando ocorrências repetidas (A, B, A)
    let nextQueue;
    let nextIndex;
    if (mode === 'current_only') {
      const rest = target.state.queue.filter((_, idx) => idx !== target.state.currentIndex);
      nextQueue = [{ ...currentTrack }, ...rest];
      nextIndex = 0;
    } else if (mode === 'append') {
      const offset = target.state.queue.length;
      nextQueue = [...target.state.queue, ...source.state.queue.map((t) => ({ ...t }))];
      nextIndex = offset + source.state.currentIndex;
    } else {
      nextQueue = source.state.queue.map((t) => ({ ...t }));
      nextIndex = source.state.currentIndex;
    }

    const nextTargetState = sanitizeSessionState({
      ...target.state,
      queueVersion: target.state.queueVersion + 1,
      queue: nextQueue,
      currentIndex: nextIndex,
      positionMs: source.state.positionMs,
      durationMs: source.state.durationMs,
      shuffle: source.state.shuffle,
      shuffleOrder: [...source.state.shuffleOrder],
      repeat: source.state.repeat,
      playing: source.state.playing,
      playbackStatus: target.capabilities.requiresInteractionForAutoplay
        ? 'awaiting_interaction'
        : (source.state.playing ? 'playing' : 'paused'),
      availableRecordingIds: [...targetAvailable],
      savedSessionCount: target.previousSessions.length,
      updatedAt: now,
    });

    // Se o navegador exigir interação para autoplay, preserva a origem tocando até liberar
    const sourceShouldPause = !target.capabilities.requiresInteractionForAutoplay;
    if (sourceShouldPause) {
      source.state = sanitizeSessionState({
        ...source.state,
        playing: false,
        playbackStatus: 'paused',
        updatedAt: now,
      });
    }

    target.state = nextTargetState;

    const transfer = {
      transferId: id,
      status: target.capabilities.requiresInteractionForAutoplay ? 'awaiting_target_interaction' : 'completed',
      mode,
      sourceSessionId,
      targetSessionId,
      recordingId: currentTrack.recordingId,
      occurrenceId: currentTrack.occurrenceId,
      positionMs: source.state.positionMs,
      sourcePaused: sourceShouldPause,
      savedSnapshotId: savedSnapshot?.snapshotId || null,
      createdAt: now,
    };

    this.transfers.set(id, { ok: true, status: 200, transfer });

    this.emit({ type: 'session_updated', sessionId: source.sessionId, session: this.publicSession(source) });
    this.emit({ type: 'session_updated', sessionId: target.sessionId, session: this.publicSession(target) });
    this.emit({ type: 'transfer', sessionId: target.sessionId, transfer, targetState: target.state });

    return {
      ok: true,
      status: 200,
      deduplicated: false,
      transfer,
      sourceSession: this.publicSession(source),
      targetSession: this.publicSession(target),
    };
  }

  restorePreviousSession(sessionId, hostToken, snapshotId = null) {
    const session = this.authenticateHost(hostToken, sessionId);
    if (!session) {
      return { ok: false, status: 401, code: ERROR_CODES.UNAUTHORIZED, message: 'Token de sessão inválido.' };
    }
    const res = this._restorePreviousSessionInternal(session, snapshotId);
    if (!res.ok) return res;
    this.emit({ type: 'session_updated', sessionId, session: this.publicSession(session) });
    return { ok: true, snapshotId: res.snapshot.snapshotId, session: this.publicSession(session) };
  }

  _restorePreviousSessionInternal(session, snapshotId = null) {
    if (!session.previousSessions.length) {
      return { ok: false, status: 404, code: ERROR_CODES.NOT_FOUND, message: 'Não há sessão anterior salva para restaurar.' };
    }
    const idx = snapshotId
      ? session.previousSessions.findIndex((s) => s.snapshotId === snapshotId)
      : 0;
    if (idx < 0) {
      return { ok: false, status: 404, code: ERROR_CODES.NOT_FOUND, message: 'Sessão salva não encontrada.' };
    }
    const [snapshot] = session.previousSessions.splice(idx, 1);
    session.state = sanitizeSessionState({
      ...snapshot.state,
      queueVersion: session.state.queueVersion + 1,
      savedSessionCount: session.previousSessions.length,
      updatedAt: this.now(),
    });
    return { ok: true, snapshot };
  }

  _storeReceipt(key, receipt) {
    this.receipts.set(key, receipt);
    if (this.receipts.size > MAX_RECEIPT_HISTORY) {
      const oldestKey = this.receipts.keys().next().value;
      if (oldestKey) this.receipts.delete(oldestKey);
    }
  }
}
