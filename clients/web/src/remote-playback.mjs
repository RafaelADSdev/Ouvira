/**
 * Reprodução remota progressiva via Remote Playback API do navegador (Ouvira Web 0.7.0).
 *
 * Garantias:
 * - Usa exclusivamente a API nativa `HTMLMediaElement.remote` quando compatível.
 * - Escolha de receptor somente mediante gesto direto do usuário (`remote.prompt()`).
 * - Relata apenas estados reais do navegador (`disconnected`, `connecting`, `connected`, `unsupported`).
 * - Nunca simula casting, nunca expõe arquivos locais na rede e nunca carrega scripts externos.
 * - Fornece fallback honesto explicando limitações de arquivos locais (`blob:`) no navegador
 *   e orientando o uso do Chromecast no Ouvira Android.
 */

export const REMOTE_PLAYBACK_FALLBACK_TEXT =
  'Arquivos locais (blob:/IndexedDB) permanecem privados nesta aba e nunca são expostos na rede; '
  + 'por isso muitos navegadores e receptores não aceitam áudio local via Remote Playback API. '
  + 'Para enviar uma faixa autorizada ao Chromecast na rede local sem expor sua biblioteca, use o Ouvira no Android.';

const VALID_REMOTE_STATES = new Set(['disconnected', 'connecting', 'connected']);

function readRealRemoteState(audioElement) {
  if (!audioElement?.remote || typeof audioElement.remote.prompt !== 'function') {
    return 'unsupported';
  }
  if (audioElement.disableRemotePlayback === true) {
    return 'unsupported';
  }
  const raw = String(audioElement.remote.state || '').toLowerCase();
  return VALID_REMOTE_STATES.has(raw) ? raw : 'disconnected';
}

function readAudioSrc(audioElement) {
  if (!audioElement) return '';
  return String(audioElement.currentSrc || audioElement.src || '').trim();
}

export function formatRemotePlaybackErrorPt(err, { sourceIsLocalBlob = true } = {}) {
  const name = String(err?.name || '');
  if (name === 'NotFoundError') {
    return 'Nenhum receptor compatível foi encontrado na rede local pelo navegador.';
  }
  if (name === 'NotAllowedError') {
    return 'A escolha de receptor foi cancelada ou exige um clique direto no botão.';
  }
  if (name === 'NotSupportedError') {
    return sourceIsLocalBlob
      ? 'Este navegador ou receptor não reproduz arquivos locais (blob:) diretamente. O Ouvira Web não expõe arquivos na rede; para usar Chromecast, utilize o Ouvira no Android.'
      : 'Este navegador não suporta reprodução remota para esta mídia. Para usar Chromecast, utilize o Ouvira no Android.';
  }
  if (name === 'InvalidStateError') {
    return 'A reprodução remota está desativada ou indisponível no estado atual do reprodutor.';
  }
  if (name === 'OperationError' || name === 'InvalidAccessError') {
    return 'O navegador não conseguiu concluir a conexão com o receptor selecionado.';
  }
  return 'Não foi possível abrir o seletor de receptores neste navegador. Para enviar ao Chromecast, use o Ouvira no Android.';
}

export class RemotePlaybackController {
  constructor({ audioElement = null, onChange = null } = {}) {
    this._audio = audioElement;
    this._onChange = typeof onChange === 'function' ? onChange : () => {};
    this._state = readRealRemoteState(audioElement);
    this._availability = this._state === 'unsupported' ? 'unsupported' : 'unknown';
    this._watchId = null;
    this._prompting = false;
    this._lastError = null;
    this._lastEventAt = null;
    this._disposed = false;
    this._listeners = [];

    this._attach();
  }

  _isSupportedRaw() {
    return Boolean(this._audio?.remote && typeof this._audio.remote.prompt === 'function');
  }

  _isDisabled() {
    return Boolean(this._audio && this._audio.disableRemotePlayback === true);
  }

  _addListener(target, type, handler) {
    if (!target || typeof target.addEventListener !== 'function') return;
    target.addEventListener(type, handler);
    this._listeners.push({ target, type, handler });
  }

  _attach() {
    if (!this._audio) return;

    const onMediaChange = () => this.syncFromAudio();
    this._addListener(this._audio, 'loadstart', onMediaChange);
    this._addListener(this._audio, 'loadedmetadata', onMediaChange);
    this._addListener(this._audio, 'emptied', onMediaChange);

    if (!this._isSupportedRaw()) return;
    const remote = this._audio.remote;

    this._addListener(remote, 'connecting', () => {
      this._state = 'connecting';
      this._lastError = null;
      this._lastEventAt = Date.now();
      this._emit();
    });

    this._addListener(remote, 'connect', () => {
      this._state = 'connected';
      this._lastError = null;
      this._lastEventAt = Date.now();
      this._emit();
    });

    this._addListener(remote, 'disconnect', () => {
      this._state = readRealRemoteState(this._audio);
      if (this._state === 'connected') this._state = 'disconnected';
      this._lastEventAt = Date.now();
      this._emit();
    });

    if (!this._isDisabled() && typeof remote.watchAvailability === 'function') {
      try {
        const watchPromise = remote.watchAvailability((available) => {
          if (this._disposed) return;
          this._availability = available ? 'available' : 'unavailable';
          this._emit();
        });
        if (watchPromise && typeof watchPromise.then === 'function') {
          watchPromise.then(
            (id) => {
              if (this._disposed) {
                if (typeof remote.cancelWatchAvailability === 'function' && id != null) {
                  Promise.resolve(remote.cancelWatchAvailability(id)).catch(() => {});
                }
                return;
              }
              this._watchId = id;
            },
            (err) => {
              if (this._disposed) return;
              if (err?.name === 'NotSupportedError') {
                this._availability = 'unmonitored';
              } else if (err?.name === 'InvalidStateError') {
                this._availability = 'disabled';
              } else {
                this._availability = 'unknown';
              }
              this._emit();
            },
          );
        }
      } catch (err) {
        this._availability = err?.name === 'NotSupportedError' ? 'unmonitored' : 'unknown';
      }
    }
  }

  _emit() {
    if (this._disposed) return;
    this._onChange(this.getSnapshot());
  }

  syncFromAudio() {
    if (this._disposed) return this.getSnapshot();
    this._state = readRealRemoteState(this._audio);
    if (this._isDisabled()) {
      this._availability = 'disabled';
    } else if (!this._isSupportedRaw()) {
      this._availability = 'unsupported';
    }
    this._emit();
    return this.getSnapshot();
  }

  getSnapshot() {
    const rawSupported = this._isSupportedRaw();
    const disabled = this._isDisabled();
    const supported = rawSupported && !disabled;
    const src = readAudioSrc(this._audio);
    const hasTrack = src.length > 0;
    const sourceIsLocalBlob = src.startsWith('blob:');
    const state = supported ? readRealRemoteState(this._audio) : 'unsupported';
    const availability = !rawSupported
      ? 'unsupported'
      : disabled
        ? 'disabled'
        : this._availability;

    const statusLabel = {
      unsupported: disabled ? 'Desativada neste elemento' : 'Indisponível neste navegador',
      disconnected: 'Desconectado',
      connecting: 'Conectando ao receptor…',
      connected: 'Conectado ao receptor',
    }[state] || 'Desconectado';

    const availabilityLabel = {
      unsupported: 'API Remote Playback não oferecida por este navegador.',
      disabled: 'Reprodução remota desativada neste reprodutor.',
      available: 'Receptor compatível detectado pelo navegador.',
      unavailable: 'Nenhum receptor compatível detectado no momento.',
      unmonitored: 'Detecção automática indisponível; o botão abre o seletor do navegador sob demanda.',
      unknown: 'Disponibilidade verificada ao abrir o seletor do navegador.',
    }[availability] || '';

    const canPrompt = Boolean(supported && hasTrack && !this._prompting && state !== 'connecting');

    return {
      supported,
      disabled,
      state,
      availability,
      hasTrack,
      sourceIsLocalBlob,
      prompting: this._prompting,
      canPrompt,
      statusLabel,
      availabilityLabel,
      fallbackMessage: REMOTE_PLAYBACK_FALLBACK_TEXT,
      lastError: this._lastError,
      lastEventAt: this._lastEventAt,
    };
  }

  /**
   * Abre o seletor nativo de receptor da Remote Playback API (somente via gesto do usuário).
   */
  async promptReceiver() {
    const snap = this.getSnapshot();
    if (!snap.supported) {
      this._lastError = snap.disabled
        ? 'Reprodução remota desativada neste elemento de áudio.'
        : 'Este navegador não oferece a API Remote Playback. Para enviar ao Chromecast, use o Ouvira no Android.';
      this._emit();
      return { ok: false, code: 'UNSUPPORTED', message: this._lastError, snapshot: this.getSnapshot() };
    }

    if (!snap.hasTrack) {
      this._lastError = 'Carregue uma faixa local antes de escolher um receptor remoto.';
      this._emit();
      return { ok: false, code: 'NO_MEDIA', message: this._lastError, snapshot: this.getSnapshot() };
    }

    if (this._prompting) {
      return { ok: false, code: 'BUSY', message: 'Aguardando resposta do seletor de receptor.', snapshot: snap };
    }

    this._prompting = true;
    this._lastError = null;
    this._emit();

    try {
      await this._audio.remote.prompt();
      this._state = readRealRemoteState(this._audio);
      this._lastEventAt = Date.now();
      return {
        ok: true,
        code: null,
        state: this._state,
        message: this._state === 'connected'
          ? 'Reprodução remota conectada ao receptor escolhido.'
          : this._state === 'connecting'
            ? 'Conectando ao receptor escolhido…'
            : 'Seletor de receptor fechado.',
        snapshot: this.getSnapshot(),
      };
    } catch (err) {
      this._state = readRealRemoteState(this._audio);
      this._lastError = formatRemotePlaybackErrorPt(err, { sourceIsLocalBlob: snap.sourceIsLocalBlob });
      return {
        ok: false,
        code: String(err?.name || 'REMOTE_ERROR'),
        state: this._state,
        message: this._lastError,
        snapshot: this.getSnapshot(),
      };
    } finally {
      this._prompting = false;
      this._emit();
    }
  }

  dispose() {
    if (this._disposed) return;
    this._disposed = true;
    const remote = this._audio?.remote;
    if (this._watchId != null && remote && typeof remote.cancelWatchAvailability === 'function') {
      try {
        Promise.resolve(remote.cancelWatchAvailability(this._watchId)).catch(() => {});
      } catch {
        // Ignora falha ao cancelar observador
      }
    }
    this._watchId = null;
    for (const { target, type, handler } of this._listeners) {
      try {
        target.removeEventListener(type, handler);
      } catch {
        // Ignora listener já removido
      }
    }
    this._listeners = [];
  }
}
