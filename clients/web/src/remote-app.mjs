import { ConnectRemoteClient, makeCommandId } from './connect-client.mjs';
import { millisText } from './logic.mjs';

const STORAGE_KEY = 'ouvira.remote.pairing.v1';

function safeSessionGet(key) {
  try {
    return typeof sessionStorage !== 'undefined' ? sessionStorage.getItem(key) : null;
  } catch {
    return null;
  }
}

function safeSessionSet(key, value) {
  try {
    if (typeof sessionStorage !== 'undefined') sessionStorage.setItem(key, value);
    return true;
  } catch {
    return false;
  }
}

function safeSessionRemove(key) {
  try {
    if (typeof sessionStorage !== 'undefined') sessionStorage.removeItem(key);
  } catch {
    // Ignora se sessionStorage estiver bloqueado
  }
}

function escapeHtml(text) {
  return String(text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function readPairingFromLocation() {
  // Prefere fragmento (#pair=...&target=...) para não vazar código em logs HTTP/Referer;
  // aceita query (?pair=...) como fallback e limpa imediatamente a barra de endereço.
  const hashParams = new URLSearchParams(window.location.hash.replace(/^#/, ''));
  const queryParams = new URLSearchParams(window.location.search);
  const code = hashParams.get('pair') || queryParams.get('pair') || '';
  const server = hashParams.get('server') || queryParams.get('server') || window.location.origin;
  if (code) {
    window.history.replaceState(null, '', window.location.pathname);
  }
  return { code, server };
}

class OuviraRemoteApp {
  constructor() {
    this.client = null;
    this.commandHistory = [];
    this.bindDom();

    const fromUrl = readPairingFromLocation();
    this.el.remoteServer.value = fromUrl.server.startsWith('http') ? fromUrl.server : 'http://127.0.0.1:47821';
    if (fromUrl.code) {
      this.el.pairCodeInput.value = fromUrl.code.toUpperCase();
      this.pairNow();
    } else {
      this.tryRestorePairing();
    }
  }

  bindDom() {
    const q = (id) => document.getElementById(id);
    this.el = {
      remotePill: q('remote-pill'),
      pairCard: q('pair-card'),
      remoteServer: q('remote-server'),
      pairCodeInput: q('pair-code-input'),
      controllerName: q('controller-name'),
      btnPair: q('btn-pair'),
      pairError: q('pair-error'),
      controlSection: q('control-section'),
      remoteAlert: q('remote-alert'),
      remoteAlertTitle: q('remote-alert-title'),
      remoteAlertBody: q('remote-alert-body'),
      targetDevice: q('target-device'),
      pairingExpiry: q('pairing-expiry'),
      btnDisconnect: q('btn-disconnect'),
      remTitle: q('rem-title'),
      remArtist: q('rem-artist'),
      remSeek: q('rem-seek'),
      remPos: q('rem-pos'),
      remDur: q('rem-dur'),
      remShuffle: q('rem-shuffle'),
      remPrev: q('rem-prev'),
      remToggle: q('rem-toggle'),
      remPlayIcon: q('rem-play-icon'),
      remNext: q('rem-next'),
      remRepeat: q('rem-repeat'),
      remVol: q('rem-vol'),
      remVolLabel: q('rem-vol-label'),
      remRestorePrev: q('rem-restore-prev'),
      remQueueCount: q('rem-queue-count'),
      remQueueList: q('rem-queue-list'),
      remCommandLog: q('rem-command-log'),
      toast: q('toast'),
    };

    this.el.btnPair.addEventListener('click', () => this.pairNow());
    this.el.pairCodeInput.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') this.pairNow();
    });

    this.el.btnDisconnect.addEventListener('click', async () => {
      await this.client?.revokeSelf();
      safeSessionRemove(STORAGE_KEY);
      this.showUnpaired('Pareamento desconectado e revogado.');
    });

    this.el.remToggle.addEventListener('click', () => this.dispatch('toggle'));
    this.el.remNext.addEventListener('click', () => this.dispatch('next'));
    this.el.remPrev.addEventListener('click', () => this.dispatch('previous'));
    this.el.remShuffle.addEventListener('click', () => {
      const cur = Boolean(this.client?.targetSession?.state?.shuffle);
      this.dispatch('set_shuffle', { enabled: !cur });
    });
    this.el.remRepeat.addEventListener('click', () => {
      const mode = this.client?.targetSession?.state?.repeat || 'off';
      const next = mode === 'off' ? 'all' : mode === 'all' ? 'one' : 'off';
      this.dispatch('set_repeat', { mode: next });
    });
    this.el.remSeek.addEventListener('change', () => {
      const dur = this.client?.targetSession?.state?.durationMs || 0;
      const pos = Math.round((Number(this.el.remSeek.value) / 1000) * dur);
      this.dispatch('seek', { positionMs: pos });
    });
    this.el.remVol.addEventListener('input', () => {
      this.el.remVolLabel.textContent = `${this.el.remVol.value}%`;
    });
    this.el.remVol.addEventListener('change', () => {
      this.dispatch('set_volume', { volume: Number(this.el.remVol.value) / 100 });
    });
    this.el.remRestorePrev.addEventListener('click', () => {
      this.dispatch('restore_previous_session', {});
    });
  }

  async tryRestorePairing() {
    try {
      const raw = safeSessionGet(STORAGE_KEY);
      if (!raw) return;
      const saved = JSON.parse(raw);
      if (!saved?.controlToken || !saved?.baseUrl) return;
      const client = new ConnectRemoteClient(saved.baseUrl);
      client.restoreToken(saved);
      await client.fetchSession();
      this.activateClient(client);
    } catch {
      safeSessionRemove(STORAGE_KEY);
    }
  }

  async pairNow() {
    const baseUrl = this.el.remoteServer.value.trim().replace(/\/+$/, '');
    const code = this.el.pairCodeInput.value.trim();
    const controllerName = this.el.controllerName.value.trim() || 'Navegador';
    this.el.pairError.hidden = true;

    if (!baseUrl || !code) {
      this.el.pairError.textContent = 'Informe o endereço do servidor local e o código temporário.';
      this.el.pairError.hidden = false;
      return;
    }

    const isAndroid = /Android/i.test(navigator.userAgent);
    const client = new ConnectRemoteClient(baseUrl);
    try {
      const res = await client.claimPairCode({
        code,
        controllerName,
        controllerPlatform: isAndroid ? 'android-browser' : 'web-remote',
      });
      safeSessionSet(STORAGE_KEY, JSON.stringify({
        baseUrl,
        controlToken: res.controlToken,
        pairing: res.pairing,
        targetSession: res.targetSession,
      }));
      this.activateClient(client);
      this.toast(`Pareado com "${res.targetSession.deviceName}"!`);
    } catch (err) {
      this.el.pairError.textContent = err.message || 'Não foi possível parear.';
      this.el.pairError.hidden = false;
    }
  }

  activateClient(client) {
    this.client?.stopListening();
    this.client = client;
    this.el.pairCard.hidden = true;
    this.el.controlSection.hidden = false;
    this.setPill(true, 'Pareado');
    this.renderSession(client.targetSession);

    client.startListening({
      onSessionUpdate: (session) => this.renderSession(session),
      onCommandAck: (receipt) => {
        if (!receipt) return;
        const entry = this.commandHistory.find((c) => c.commandId === receipt.commandId);
        if (entry) {
          entry.status = receipt.status;
          entry.message = receipt.message;
        }
        this.renderCommandLog();
        if (receipt.status === 'awaiting_interaction') {
          this.showAlert(
            'Aba de destino aguardando interação',
            'Toque em "Liberar áudio nesta aba" no computador para destravar o autoplay do navegador.',
          );
        }
      },
      onRevoked: (msg) => {
        safeSessionRemove(STORAGE_KEY);
        this.showUnpaired(msg);
      },
      onStatusChange: (ok) => {
        if (this.client?.controlToken) {
          this.setPill(ok, ok ? 'Pareado' : 'Reconectando');
        }
      },
    });
  }

  showUnpaired(message) {
    this.client?.disconnect();
    this.client = null;
    this.el.controlSection.hidden = true;
    this.el.pairCard.hidden = false;
    this.setPill(false, 'Não pareado');
    if (message) {
      this.el.pairError.textContent = message;
      this.el.pairError.hidden = false;
      this.toast(message);
    }
  }

  async dispatch(type, payload = {}) {
    if (!this.client) return;
    const commandId = makeCommandId('rem');
    const item = {
      commandId,
      type,
      status: 'enviando',
      message: 'Aguardando confirmação',
      at: Date.now(),
    };
    this.commandHistory.unshift(item);
    if (this.commandHistory.length > 15) this.commandHistory.length = 15;
    this.renderCommandLog();

    try {
      const res = await this.client.sendCommand(type, payload, { commandId, ttlMs: 30_000 });
      item.status = res.deduplicated ? 'deduplicado' : (res.receipt?.status || 'enviado');
      item.message = res.receipt?.message || 'Entregue ao destino';
      this.renderCommandLog();
      if (res.session) this.renderSession(res.session);
    } catch (err) {
      item.status = 'recusado';
      item.message = err.message;
      this.renderCommandLog();
      if (err.code === 'PAIR_REVOKED' || err.code === 'PAIR_EXPIRED') {
        safeSessionRemove(STORAGE_KEY);
        this.showUnpaired(err.message);
      } else {
        this.toast(err.message);
      }
    }
  }

  renderSession(session) {
    if (!session) return;
    const st = session.state || {};
    const queue = st.queue || [];
    const cur = queue[st.currentIndex] || null;

    this.el.targetDevice.textContent = `${session.deviceName} · ${session.platform}`;
    if (this.client?.pairing?.expiresAt) {
      this.el.pairingExpiry.textContent = `Pareamento válido até ${new Date(this.client.pairing.expiresAt).toLocaleTimeString('pt-BR')}`;
    }

    if (st.playbackStatus === 'awaiting_interaction') {
      this.showAlert(
        'Destino aguardando liberação de áudio',
        'O navegador de destino bloqueou autoplay remoto. Clique no aviso lilás na tela do player.',
      );
    } else {
      this.el.remoteAlert.hidden = true;
    }

    this.el.remTitle.textContent = cur ? cur.title : 'Nenhuma faixa na fila';
    this.el.remArtist.textContent = cur ? `${cur.artist} · ${cur.album}` : 'Adicione músicas no aparelho de destino';
    this.el.remPlayIcon.innerHTML = `<use href="${st.playing ? '#ic-pause' : '#ic-play'}"/>`;
    this.el.remShuffle.classList.toggle('active', Boolean(st.shuffle));
    this.el.remRepeat.classList.toggle('active', st.repeat && st.repeat !== 'off');

    const dur = st.durationMs || cur?.durationMs || 0;
    const pos = st.positionMs || 0;
    this.el.remPos.textContent = millisText(pos);
    this.el.remDur.textContent = millisText(dur);
    this.el.remSeek.value = dur > 0 ? String(Math.min(1000, Math.round((pos / dur) * 1000))) : '0';

    const volPct = Math.round((st.volume ?? 0.85) * 100);
    this.el.remVol.value = String(volPct);
    this.el.remVolLabel.textContent = `${volPct}%`;

    this.el.remRestorePrev.hidden = !(st.savedSessionCount > 0 || (session.previousSessions?.length > 0));

    this.el.remQueueCount.textContent = `${queue.length} ${queue.length === 1 ? 'faixa' : 'faixas'}`;
    if (!queue.length) {
      this.el.remQueueList.innerHTML = '<li class="log-item"><span style="color:var(--dim)">Fila vazia no aparelho de destino.</span></li>';
    } else {
      this.el.remQueueList.innerHTML = queue.map((t, idx) => `
        <li class="track-row ${idx === st.currentIndex ? 'current' : ''}">
          <span style="min-width:22px;color:var(--dim);font-weight:700">${idx + 1}</span>
          <div class="track-info" data-play-occ="${escapeHtml(t.occurrenceId)}">
            <div class="track-title">${escapeHtml(t.title)}</div>
            <div class="track-sub">${escapeHtml(t.artist)}</div>
          </div>
          <span class="track-time">${millisText(t.durationMs)}</span>
        </li>
      `).join('');
      this.el.remQueueList.querySelectorAll('[data-play-occ]').forEach((el) => {
        el.addEventListener('click', () => this.dispatch('play_occurrence', { occurrenceId: el.dataset.playOcc }));
      });
    }
  }

  renderCommandLog() {
    this.el.remCommandLog.innerHTML = this.commandHistory.map((c) => `
      <li class="log-item">
        <span><strong>${escapeHtml(c.type)}</strong><br><small style="color:var(--dim)">${escapeHtml(c.commandId)} · ${escapeHtml(c.message)}</small></span>
        <span style="color:var(--primary);font-weight:750">${escapeHtml(c.status)}</span>
      </li>
    `).join('');
  }

  showAlert(title, body) {
    this.el.remoteAlertTitle.textContent = title;
    this.el.remoteAlertBody.textContent = body;
    this.el.remoteAlert.hidden = false;
  }

  setPill(ok, label) {
    this.el.remotePill.className = `status-pill ${ok ? 'ok' : ''}`;
    this.el.remotePill.innerHTML = `<span class="dot"></span><span>${escapeHtml(label)}</span>`;
  }

  toast(msg) {
    this.el.toast.textContent = msg;
    this.el.toast.hidden = false;
    clearTimeout(this._toastTimer);
    this._toastTimer = setTimeout(() => {
      this.el.toast.hidden = true;
    }, 3400);
  }
}

window.ouviraRemote = new OuviraRemoteApp();
