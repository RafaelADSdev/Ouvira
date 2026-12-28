/**
 * Cliente Ouvira Connect v1 para navegador (Host e Controlador Remoto).
 * Usa `fetch()` com cabeçalho `Authorization: Bearer` tanto nas requisições REST quanto no stream SSE,
 * evitando expor tokens em query strings ou histórico do navegador.
 */

export function makeCommandId(prefix = 'cmd') {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return `${prefix}_${crypto.randomUUID()}`;
  }
  return `${prefix}_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 10)}`;
}

async function consumeSseStream(url, token, { signal, onEvent, onError }) {
  try {
    const res = await fetch(url, {
      method: 'GET',
      headers: {
        Authorization: `Bearer ${token}`,
        Accept: 'text/event-stream',
      },
      cache: 'no-store',
      signal,
    });
    if (!res.ok || !res.body) {
      const errText = await res.text().catch(() => '');
      onError?.(new Error(errText || `Falha SSE (${res.status})`));
      return;
    }

    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const blocks = buffer.split('\n\n');
      buffer = blocks.pop() || '';
      for (const block of blocks) {
        if (!block.trim() || block.startsWith(':')) continue;
        let eventName = 'message';
        const dataLines = [];
        for (const line of block.split('\n')) {
          if (line.startsWith('event:')) eventName = line.slice(6).trim();
          else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim());
        }
        if (dataLines.length === 0) continue;
        try {
          onEvent?.(eventName, JSON.parse(dataLines.join('\n')));
        } catch {
          onEvent?.(eventName, dataLines.join('\n'));
        }
      }
    }
  } catch (err) {
    if (err?.name !== 'AbortError') {
      onError?.(err);
    }
  }
}

export class ConnectHostClient {
  constructor(baseUrl) {
    this.baseUrl = String(baseUrl || '').replace(/\/+$/, '');
    this.sessionId = null;
    this.hostToken = null;
    this.abortController = null;
    this.heartbeatTimer = null;
    this.processedCommands = new Set();
    this.connected = false;
  }

  async checkHealth() {
    const res = await fetch(`${this.baseUrl}/api/v1/health`, { cache: 'no-store' });
    if (!res.ok) throw new Error('Servidor Ouvira Connect indisponível.');
    return res.json();
  }

  async register({ sessionId, deviceName, platform = 'web', profileId = 'visitante', profileName = 'Visitante', state = {} }) {
    const res = await fetch(`${this.baseUrl}/api/v1/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        sessionId,
        deviceName,
        platform,
        profileId,
        profileName,
        capabilities: {
          canPlayLocal: true,
          canReceiveCommands: true,
          canTransfer: true,
          requiresInteractionForAutoplay: true,
        },
        state,
      }),
    });
    const data = await res.json();
    if (!res.ok || !data.ok) throw new Error(data.message || 'Falha ao registrar sessão.');
    this.sessionId = data.session.sessionId;
    this.hostToken = data.hostToken;
    this.connected = true;
    return data;
  }

  async pushState(state) {
    if (!this.sessionId || !this.hostToken) return null;
    const res = await fetch(`${this.baseUrl}/api/v1/sessions/${encodeURIComponent(this.sessionId)}/state`, {
      method: 'PUT',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${this.hostToken}`,
      },
      body: JSON.stringify(state),
    });
    return res.json();
  }

  async createPairCode({ ttlMs = 5 * 60 * 1000, sessionTtlMs = 60 * 60 * 1000, label = 'Controle remoto' } = {}) {
    const res = await fetch(`${this.baseUrl}/api/v1/sessions/${encodeURIComponent(this.sessionId)}/pair-codes`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${this.hostToken}`,
      },
      body: JSON.stringify({ ttlMs, sessionTtlMs, label }),
    });
    const data = await res.json();
    if (!res.ok || !data.ok) throw new Error(data.message || 'Não foi possível gerar código.');
    return data.pairingCode;
  }

  async listPairings() {
    if (!this.sessionId || !this.hostToken) return { pairings: [], activeCodes: [] };
    const res = await fetch(`${this.baseUrl}/api/v1/sessions/${encodeURIComponent(this.sessionId)}/pairings`, {
      headers: { Authorization: `Bearer ${this.hostToken}` },
      cache: 'no-store',
    });
    const data = await res.json();
    if (!res.ok || !data.ok) return { pairings: [], activeCodes: [] };
    return data;
  }

  async revokePairing(pairingId) {
    const res = await fetch(
      `${this.baseUrl}/api/v1/sessions/${encodeURIComponent(this.sessionId)}/pairings/${encodeURIComponent(pairingId)}`,
      {
        method: 'DELETE',
        headers: { Authorization: `Bearer ${this.hostToken}` },
      },
    );
    return res.json();
  }

  async revokeAllPairings() {
    const res = await fetch(`${this.baseUrl}/api/v1/sessions/${encodeURIComponent(this.sessionId)}/pairings`, {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${this.hostToken}` },
    });
    return res.json();
  }

  async acknowledgeCommand(commandId, { status = 'executed', message = 'Executado', state = null } = {}) {
    if (!this.sessionId || !this.hostToken) return null;
    const res = await fetch(
      `${this.baseUrl}/api/v1/sessions/${encodeURIComponent(this.sessionId)}/commands/${encodeURIComponent(commandId)}/ack`,
      {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${this.hostToken}`,
        },
        body: JSON.stringify({ status, message, state }),
      },
    );
    return res.json();
  }

  async transferTo({ transferId, targetSessionId, targetControlToken, mode = 'replace_save_previous' }) {
    const res = await fetch(`${this.baseUrl}/api/v1/transfers`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${this.hostToken}`,
      },
      body: JSON.stringify({
        transferId: transferId || makeCommandId('trf'),
        sourceSessionId: this.sessionId,
        targetSessionId,
        targetControlToken,
        mode,
      }),
    });
    return res.json();
  }

  startListening({ onCommand, onPairingChange, onTransfer, onStatusChange } = {}) {
    this.stopListening();
    if (!this.sessionId || !this.hostToken) return;

    this.abortController = new AbortController();
    const signal = this.abortController.signal;

    const connectLoop = async () => {
      let delayMs = 800;
      while (!signal.aborted) {
        await consumeSseStream(
          `${this.baseUrl}/api/v1/events/host?sessionId=${encodeURIComponent(this.sessionId)}`,
          this.hostToken,
          {
            signal,
            onEvent: async (name, payload) => {
              delayMs = 800;
              if (name === 'connected') {
                this.connected = true;
                onStatusChange?.(true);
              } else if (name === 'command') {
                if (!payload?.commandId) return;
                if (this.processedCommands.has(payload.commandId)) return;
                if (payload.expiresAt && Date.now() >= payload.expiresAt) {
                  await this.acknowledgeCommand(payload.commandId, {
                    status: 'expired',
                    message: 'Comando expirou antes da execução local.',
                  });
                  return;
                }
                this.processedCommands.add(payload.commandId);
                if (this.processedCommands.size > 400) {
                  const first = this.processedCommands.values().next().value;
                  this.processedCommands.delete(first);
                }
                await onCommand?.(payload);
              } else if (name === 'pairing_created' || name === 'pairing_revoked') {
                onPairingChange?.(name, payload);
              } else if (name === 'transfer') {
                onTransfer?.(payload);
              }
            },
            onError: () => {
              this.connected = false;
              onStatusChange?.(false);
            },
          },
        );
        if (signal.aborted) break;
        await new Promise((r) => setTimeout(r, delayMs));
        delayMs = Math.min(delayMs * 1.8, 8000);
      }
    };

    connectLoop();

    this.heartbeatTimer = setInterval(() => {
      if (!this.sessionId || !this.hostToken) return;
      fetch(`${this.baseUrl}/api/v1/sessions/${encodeURIComponent(this.sessionId)}/heartbeat`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${this.hostToken}` },
      }).catch(() => {});
    }, 20_000);
  }

  stopListening() {
    if (this.abortController) {
      this.abortController.abort();
      this.abortController = null;
    }
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
    this.connected = false;
  }
}

export class ConnectRemoteClient {
  constructor(baseUrl) {
    this.baseUrl = String(baseUrl || '').replace(/\/+$/, '');
    this.controlToken = null;
    this.pairing = null;
    this.targetSession = null;
    this.abortController = null;
  }

  async claimPairCode({ code, controllerName = 'Navegador', controllerPlatform = 'web-remote' }) {
    const res = await fetch(`${this.baseUrl}/api/v1/pairings/claim`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code, controllerName, controllerPlatform }),
    });
    const data = await res.json();
    if (!res.ok || !data.ok) {
      const err = new Error(data.message || 'Falha ao parear com o código informado.');
      err.code = data.code;
      throw err;
    }
    this.controlToken = data.controlToken;
    this.pairing = data.pairing;
    this.targetSession = data.targetSession;
    return data;
  }

  restoreToken({ controlToken, pairing, targetSession }) {
    this.controlToken = controlToken;
    this.pairing = pairing;
    this.targetSession = targetSession;
  }

  async fetchSession() {
    const res = await fetch(`${this.baseUrl}/api/v1/remote/session`, {
      headers: { Authorization: `Bearer ${this.controlToken}` },
      cache: 'no-store',
    });
    const data = await res.json();
    if (!res.ok || !data.ok) {
      const err = new Error(data.message || 'Sessão pareada indisponível.');
      err.code = data.code;
      throw err;
    }
    this.pairing = data.pairing;
    this.targetSession = data.session;
    return data;
  }

  async sendCommand(type, payload = {}, { commandId = makeCommandId('cmd'), ttlMs = 30_000 } = {}) {
    if (!this.controlToken || !this.targetSession) {
      throw new Error('Nenhum aparelho pareado no momento.');
    }
    const res = await fetch(`${this.baseUrl}/api/v1/commands`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${this.controlToken}`,
      },
      body: JSON.stringify({
        commandId,
        targetSessionId: this.targetSession.sessionId,
        type,
        payload,
        ttlMs,
        issuedAt: Date.now(),
      }),
    });
    const data = await res.json();
    if (!res.ok || !data.ok) {
      const err = new Error(data.message || 'Comando recusado.');
      err.code = data.code;
      throw err;
    }
    if (data.session) this.targetSession = data.session;
    return data;
  }

  async revokeSelf() {
    if (!this.controlToken) return;
    await fetch(`${this.baseUrl}/api/v1/pairings/current`, {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${this.controlToken}` },
    }).catch(() => {});
    this.disconnect();
  }

  startListening({ onSessionUpdate, onCommandAck, onRevoked, onStatusChange } = {}) {
    this.stopListening();
    if (!this.controlToken) return;
    this.abortController = new AbortController();
    const signal = this.abortController.signal;

    const loop = async () => {
      let delayMs = 800;
      while (!signal.aborted && this.controlToken) {
        let wasRevoked = false;
        await consumeSseStream(`${this.baseUrl}/api/v1/events/remote`, this.controlToken, {
          signal,
          onEvent: (name, payload) => {
            delayMs = 800;
            if (name === 'connected') {
              onStatusChange?.(true);
              if (payload?.session) {
                this.targetSession = payload.session;
                onSessionUpdate?.(payload.session);
              }
            } else if (name === 'session_updated') {
              this.targetSession = payload;
              onSessionUpdate?.(payload);
            } else if (name === 'command_ack') {
              if (payload?.session) {
                this.targetSession = payload.session;
                onSessionUpdate?.(payload.session);
              }
              onCommandAck?.(payload?.receipt);
            } else if (name === 'revoked') {
              wasRevoked = true;
              this.disconnect();
              onRevoked?.(payload?.message || 'Pareamento revogado pelo aparelho de destino.');
            }
          },
          onError: () => {
            onStatusChange?.(false);
          },
        });
        if (signal.aborted || wasRevoked) break;
        await new Promise((r) => setTimeout(r, delayMs));
        delayMs = Math.min(delayMs * 1.8, 6000);
      }
    };
    loop();
  }

  stopListening() {
    if (this.abortController) {
      this.abortController.abort();
      this.abortController = null;
    }
  }

  disconnect() {
    this.stopListening();
    this.controlToken = null;
    this.pairing = null;
    this.targetSession = null;
  }
}
