import { EQ_PRESETS } from './audio-engine.mjs';
import { REMOTE_PLAYBACK_FALLBACK_TEXT } from './remote-playback.mjs';
import { savePrefs } from './storage.mjs';

const PROFILES = {
  default: 'Padrão do sistema',
  headphones: 'Fones',
  speakers: 'Caixas de som',
  car: 'Carro',
};
const BANDS = ['60 Hz', '230 Hz', '910 Hz', '3,6 kHz', '14 kHz'];
const FLAT_EQ = { preset: 'Padrão', gains: EQ_PRESETS['Padrão'] };

export function audioEqKey(outputId, profile) {
  return JSON.stringify(outputId ? ['output', outputId] : ['manual', profile]);
}

export function readAudioEq(prefs, outputId, profile) {
  const fallback = !outputId && profile === 'default' ? { preset: prefs.eqPreset, gains: prefs.eqGains } : FLAT_EQ;
  const { preset, gains } = prefs.audioEqualizers?.[audioEqKey(outputId, profile)] ?? fallback;
  return {
    preset: Object.hasOwn(EQ_PRESETS, preset) ? preset : 'Padrão',
    gains: BANDS.map((_, index) => Math.max(-12, Math.min(12, Number(gains?.[index]) || 0))),
  };
}

export function readAudioScope(prefs, token) {
  const legacy = {
    eqPreset: prefs.eqPreset,
    eqGains: prefs.eqGains,
    volumeUniform: prefs.volumeUniform,
  };
  return { ...(prefs.audioByScope?.[token.key] ?? (token.scopeId === 'guest' ? legacy : {})) };
}

export class AudioCenter {
  constructor({ audio, prefs, escape, railPreset, railSliders, token, navigate, remotePlayback = null, onPromptRemote = null }) {
    this.audio = audio;
    this.prefs = prefs;
    this.escape = escape;
    this.navigate = navigate;
    this.remotePlayback = remotePlayback;
    this.onPromptRemote = typeof onPromptRemote === 'function' ? onPromptRemote : null;
    this.equalizers = [];
    this.devices = [];
    this.outputNote = '';
    this.bindEq(railPreset, railSliders);
    this.setScope(token);
    globalThis.navigator?.mediaDevices?.addEventListener?.('devicechange', () => {
      if (this.card?.isConnected) void this.refreshOutputs();
    });
  }

  setScope(token) {
    this.token = token;
    this.settings = readAudioScope(this.prefs, token);
    this.profile = Object.hasOwn(PROFILES, this.settings.soundProfile) ? this.settings.soundProfile : 'default';
    this.outputNote = '';
    this.applyEq();
    this.audio.setVolumeUniform(this.settings.volumeUniform === true);
    if (this.uniform) this.uniform.checked = this.settings.volumeUniform === true;
    this.updateOutputs();
  }

  save() {
    this.prefs.audioByScope = { ...this.prefs.audioByScope, [this.token.key]: this.settings };
    savePrefs(this.prefs);
  }

  get eq() {
    return readAudioEq(this.settings, this.audio.outputId, this.profile);
  }

  saveEq(eq) {
    this.settings.audioEqualizers = {
      ...this.settings.audioEqualizers,
      [audioEqKey(this.audio.outputId, this.profile)]: eq,
    };
    this.save();
    this.applyEq();
  }

  applyEq() {
    const { preset, gains } = this.eq;
    this.audio.setEqGains(gains);
    this.equalizers = this.equalizers.filter(({ select }) => select.isConnected);
    for (const { select, sliders } of this.equalizers) {
      select.value = preset;
      sliders.querySelectorAll('input').forEach((input, i) => {
        input.value = gains[i];
        input.previousElementSibling.textContent = `${gains[i] > 0 ? '+' : ''}${gains[i]} dB`;
      });
    }
  }

  bindEq(select, sliders) {
    select.innerHTML = Object.keys(EQ_PRESETS)
      .map((name) => `<option value="${this.escape(name)}">${this.escape(name)}</option>`).join('');
    select.addEventListener('change', () => this.saveEq({
      preset: select.value,
      gains: select.value === 'Personalizado' ? this.eq.gains : [...EQ_PRESETS[select.value]],
    }));
    sliders.innerHTML = BANDS.map((band) => `
      <label class="eq-col">
        <span aria-hidden="true">0 dB</span>
        <input type="range" min="-12" max="12" step="1" aria-label="${band} do equalizador">
        <span aria-hidden="true">${band}</span>
      </label>`).join('');
    sliders.querySelectorAll('input').forEach((input, i) => {
      input.addEventListener('input', () => {
        const eq = this.eq;
        eq.preset = 'Personalizado';
        eq.gains[i] = Number(input.value);
        this.saveEq(eq);
      });
    });
    this.equalizers.push({ select, sliders });
  }

  render(root) {
    if (this.card && root.contains(this.card)) return;
    root.innerHTML = `
      <div class="audio-center">
        <section class="panel audio-card" aria-labelledby="audio-level-title">
          <h2 id="audio-level-title">Volume uniforme</h2>
          <label class="audio-check"><input type="checkbox" id="audio-uniform"> Atenuar faixas mais fortes</label>
          <p class="sync-note">Análise local do nível médio, para arquivos de até 32 MiB que o navegador consiga decodificar. O ajuste entra após a análise, só reduz o ganho da faixa e preserva o volume do sistema.</p>
          <p id="audio-level-status" class="sync-note" role="status"></p>
        </section>
        <section class="panel audio-card" aria-labelledby="audio-output-title">
          <h2 id="audio-output-title">Saída e equalizador</h2>
          <div class="audio-field">
            <label for="audio-output">Saída de áudio</label>
            <div class="action-row">
              <select id="audio-output" class="select-input" aria-describedby="audio-output-help"></select>
              <button type="button" class="btn" id="audio-output-permission">Autorizar saída</button>
            </div>
          </div>
          <p id="audio-output-help" class="sync-note">A lista depende do navegador e das permissões. A saída padrão acompanha o sistema, que pode trocar de dispositivo sem informar a página. Selecione a saída novamente ao reabrir a página.</p>
          <div class="audio-field">
            <label for="audio-profile">Perfil de som manual</label>
            <select id="audio-profile" class="select-input">
              <option value="" disabled hidden>Equalizador da saída selecionada</option>
              ${Object.entries(PROFILES).map(([id, label]) => `<option value="${id}">${label}</option>`).join('')}
            </select>
            <p class="sync-note">Cada saída selecionada ou perfil manual guarda seu próprio equalizador neste navegador, para o visitante, a conta ou o perfil atual. Os perfis manuais usam a saída padrão.</p>
          </div>
          <p id="audio-output-status" class="sync-note" role="status"></p>
          <div class="audio-field">
            <label for="audio-eq-preset">Estilo do equalizador</label>
            <select id="audio-eq-preset" class="select-input"></select>
          </div>
          <div class="eq-grid" id="audio-eq-sliders"></div>
        </section>
        <section class="panel audio-card" aria-labelledby="audio-remote-title">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
            <h2 id="audio-remote-title">Reprodução remota (Remote Playback API)</h2>
            <span id="audio-remote-pill" class="status-pill" role="status" aria-live="polite">
              <span class="dot"></span>
              <span id="audio-remote-status">Indisponível neste navegador</span>
            </span>
          </div>
          <div class="action-row">
            <button type="button" class="btn btn-primary btn-sm" id="btn-audio-remote-playback" aria-describedby="audio-remote-help">
              Escolher receptor remoto
            </button>
          </div>
          <p id="audio-remote-availability" class="sync-note" role="status"></p>
          <p id="audio-remote-error" class="sync-note" role="alert" style="color:var(--warn)" hidden></p>
          <p id="audio-remote-help" class="sync-note">${this.escape(REMOTE_PLAYBACK_FALLBACK_TEXT)}</p>
        </section>
        <div class="action-row"><button type="button" class="btn" id="audio-open-queues">Abrir filas de reprodução</button></div>
      </div>`;
    this.card = root.querySelector('.audio-center');
    const find = (id) => this.card.querySelector(`#${id}`);
    const uniform = this.uniform = find('audio-uniform');
    this.output = find('audio-output');
    this.profileSelect = find('audio-profile');
    this.permission = find('audio-output-permission');
    this.outputStatus = find('audio-output-status');
    this.levelStatus = find('audio-level-status');
    this.remotePill = find('audio-remote-pill');
    this.remoteStatus = find('audio-remote-status');
    this.remoteButton = find('btn-audio-remote-playback');
    this.remoteAvailability = find('audio-remote-availability');
    this.remoteError = find('audio-remote-error');
    const supported = this.audio.supportsWebAudio;
    uniform.checked = this.settings.volumeUniform === true;
    uniform.disabled = !supported;
    uniform.addEventListener('change', () => {
      this.settings.volumeUniform = uniform.checked;
      this.audio.setVolumeUniform(uniform.checked);
      this.save();
    });
    this.output.addEventListener('change', () => this.changeOutput(() => this.output.value));
    this.permission.addEventListener('click', () => this.changeOutput(async () => {
      const device = await navigator.mediaDevices.selectAudioOutput();
      this.rememberDevice(device);
      return device.deviceId;
    }));
    this.profileSelect.addEventListener('change', () => {
      const profile = this.profileSelect.value;
      void this.changeOutput(() => '', profile);
    });
    find('audio-open-queues').addEventListener('click', () => this.navigate('queue'));
    this.remoteButton?.addEventListener('click', () => {
      if (this.onPromptRemote) void this.onPromptRemote();
      else if (this.remotePlayback) void this.remotePlayback.promptReceiver();
    });
    this.bindEq(find('audio-eq-preset'), find('audio-eq-sliders'));
    for (const control of [find('audio-eq-preset'), ...find('audio-eq-sliders').querySelectorAll('input')]) {
      control.disabled = !supported;
    }
    this.applyEq();
    this.updateLevel();
    this.updateOutputs();
    this.updateRemotePlayback();
    void this.refreshOutputs();
  }

  updateRemotePlayback() {
    if (!this.card?.isConnected || !this.remoteStatus) return;
    const snap = this.remotePlayback?.getSnapshot() || {
      supported: false,
      state: 'unsupported',
      canPrompt: false,
      statusLabel: 'Indisponível neste navegador',
      availabilityLabel: 'API Remote Playback não oferecida por este navegador.',
      lastError: null,
    };
    const pillTone = snap.state === 'connected'
      ? 'ok'
      : (snap.state === 'connecting' ? 'warn' : '');
    this.remotePill.className = `status-pill ${pillTone}`.trim();
    this.remoteStatus.textContent = snap.statusLabel;
    this.remoteButton.disabled = !snap.canPrompt;
    this.remoteAvailability.textContent = snap.hasTrack || !snap.supported
      ? snap.availabilityLabel
      : `${snap.availabilityLabel} Carregue uma faixa local para escolher um receptor.`;
    if (snap.lastError) {
      this.remoteError.hidden = false;
      this.remoteError.textContent = snap.lastError;
    } else {
      this.remoteError.hidden = true;
      this.remoteError.textContent = '';
    }
  }

  updateLevel() {
    if (!this.levelStatus?.isConnected) return;
    const { kind, gain } = this.audio.leveler.status;
    const messages = {
      off: 'Desativado.',
      ready: 'Ativado. Escolha uma faixa para analisar.',
      waiting: 'Ativado. A análise aguarda o início do áudio.',
      measuring: 'Analisando esta faixa neste navegador…',
      large: 'Esta faixa supera 32 MiB. Ganho original mantido.',
      failed: 'A análise não conseguiu decodificar esta faixa. Ganho original mantido.',
      unsupported: 'A análise de áudio está indisponível. Ganho original mantido.',
      measured: gain < 1
        ? `Atenuação desta faixa: ${(-20 * Math.log10(gain)).toFixed(1).replace('.', ',')} dB.`
        : 'A faixa já está abaixo do nível-alvo. Ganho original mantido.',
    };
    this.levelStatus.textContent = this.audio.supportsWebAudio ? messages[kind] : 'O navegador não oferece processamento de áudio local.';
  }

  rememberDevice(device) {
    if (!device?.deviceId || device.deviceId === 'default') return;
    const existing = this.devices.findIndex(({ deviceId }) => deviceId === device.deviceId);
    if (existing === -1) this.devices.push(device);
    else this.devices[existing] = device;
  }

  async refreshOutputs() {
    if (!this.audio.supportsOutputSelection) return;
    try {
      const devices = await navigator.mediaDevices?.enumerateDevices();
      if (!devices) return;
      this.devices = this.devices.filter(({ deviceId }) => deviceId === this.audio.outputId);
      for (const device of devices) {
        if (device.kind === 'audiooutput') this.rememberDevice(device);
      }
      this.updateOutputs();
    } catch {
      // A seleção por permissão pode continuar disponível.
    }
  }

  updateOutputs() {
    if (!this.card?.isConnected) return;
    const supported = this.audio.supportsOutputSelection;
    this.output.innerHTML = '<option value="">Padrão do sistema</option>' + this.devices.map((device, i) =>
      `<option value="${this.escape(device.deviceId)}">${this.escape(device.label || `Saída ${i + 1}`)}</option>`).join('');
    this.output.value = this.audio.outputId;
    this.output.disabled = this.changingOutput || !supported || !this.devices.length;
    this.permission.hidden = !supported || typeof navigator.mediaDevices?.selectAudioOutput !== 'function';
    this.permission.disabled = this.changingOutput;
    this.profileSelect.disabled = this.changingOutput;
    this.profileSelect.value = this.audio.outputId ? '' : this.profile;
    this.outputStatus.textContent = this.outputNote || (this.audio.outputId
      ? 'Equalizador da saída selecionada.'
      : supported
        ? `Perfil em uso: ${PROFILES[this.profile]}.`
        : 'Seleção de saída indisponível neste navegador. Use um perfil manual.');
  }

  async changeOutput(choose, profile = this.profile) {
    if (this.changingOutput) return;
    const token = this.token;
    this.changingOutput = true;
    try {
      const selection = choose();
      this.updateOutputs();
      const outputId = await selection;
      if (token !== this.token) return;
      await this.audio.setOutput(outputId);
      if (token !== this.token) {
        this.applyEq();
        return;
      }
      this.profile = profile;
      this.settings.soundProfile = profile;
      this.applyEq();
      this.outputNote = '';
      this.save();
    } catch {
      if (token === this.token) this.outputNote = 'Não foi possível aplicar a seleção. As permissões ou a saída podem ter mudado.';
    } finally {
      this.changingOutput = false;
      this.updateOutputs();
    }
  }
}
