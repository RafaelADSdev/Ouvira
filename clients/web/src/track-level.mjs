export const LEVEL_MAX_BYTES = 32 * 1024 * 1024;
const TARGET_RMS = 10 ** (-18 / 20);
const SILENCE_POWER = 10 ** (-50 / 10);

// Mede o RMS dos trechos audíveis, com amostragem distribuída pela faixa.
export function trackAttenuation(buffer) {
  const channels = Array.from({ length: buffer.numberOfChannels }, (_, i) => buffer.getChannelData(i));
  const windowSize = Math.max(1, Math.floor(buffer.sampleRate * 0.4));
  const step = Math.max(1, Math.floor(buffer.length / 96_000));
  let power = 0;
  let count = 0;
  for (let start = 0; start < buffer.length; start += windowSize) {
    const end = Math.min(start + windowSize, buffer.length);
    let windowPower = 0;
    let samples = 0;
    for (const channel of channels) {
      for (let i = start; i < end; i += step) {
        windowPower += channel[i] ** 2;
        samples += 1;
      }
    }
    if (windowPower / samples >= SILENCE_POWER) {
      power += windowPower;
      count += samples;
    }
  }
  return count ? Math.min(1, TARGET_RMS / Math.sqrt(power / count)) : 1;
}

export class TrackLeveler {
  constructor(onChange) {
    this.onChange = onChange;
    this.enabled = false;
    this.cache = new WeakMap();
    this.status = { kind: 'off', gain: 1 };
  }

  connect(context, gainNode) {
    this.context = context;
    this.gainNode = gainNode;
    this.update();
  }

  setEnabled(value) {
    this.enabled = value === true;
    this.update();
  }

  setSource(blob) {
    this.source = blob;
    this.update(true);
  }

  update(immediate = false) {
    const source = this.source;
    if (!this.enabled) return this.apply('off', 1, immediate);
    if (!source) return this.apply('ready', 1, immediate);
    if (source.size > LEVEL_MAX_BYTES) return this.apply('large', 1, immediate);
    if (!this.context) return this.apply('waiting', 1, immediate);
    if (!this.context.decodeAudioData) return this.apply('unsupported', 1, immediate);
    if (this.cache.has(source)) {
      const gain = this.cache.get(source);
      return this.apply(gain === null ? 'failed' : 'measured', gain ?? 1, immediate);
    }
    this.apply('measuring', 1, immediate);
    if (!this.analyzing) void this.analyze(source);
  }

  async analyze(source) {
    this.analyzing = true;
    let gain = null;
    try {
      const bytes = await source.arrayBuffer();
      if (this.enabled && this.source === source) {
        gain = trackAttenuation(await this.context.decodeAudioData(bytes));
        this.cache.set(source, gain);
      }
    } catch {
      this.cache.set(source, null);
    } finally {
      this.analyzing = false;
      this.update();
    }
  }

  apply(kind, gain, immediate) {
    const parameter = this.gainNode?.gain;
    if (parameter && (immediate || this.status.gain !== gain)) {
      const now = this.context.currentTime;
      parameter.cancelScheduledValues(now);
      if (immediate) parameter.setValueAtTime(gain, now);
      else parameter.setTargetAtTime(gain, now, 0.045);
    }
    if (kind === this.status.kind && gain === this.status.gain) return;
    this.status = { kind, gain };
    this.onChange?.(this.status);
  }
}
