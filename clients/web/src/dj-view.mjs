import { filterTracks } from './logic.mjs';
import { evaluateRules, normalizeRules, recommendTracks, RULE_SORTS } from './dj-engine.mjs';

const MODES = {
  mix: 'Mix do momento',
  rediscover: 'Redescobertas',
  radio: 'Rádio',
  playlists: 'Playlists por regras',
};

function resetState() {
  return { mode: 'mix', offlineOnly: false, seedId: null, query: '', playlistId: null, draft: normalizeRules() };
}

export class DjView {
  constructor({ store, context, play, restore, toast, escape }) {
    Object.assign(this, { store, context, play, restore, toast, escape });
    this.state = resetState();
  }

  render(root) {
    const token = this.store.token;
    if (token !== this.token) this.state = resetState();
    this.token = token;
    const state = this.state;
    const e = this.escape;
    const isRadio = state.mode === 'radio';
    const isPlaylist = state.mode === 'playlists';
    const { favorites, history, library, temporaryPlayback } = this.context(token);
    const data = this.store.read();
    const saved = data.playlists.find((item) => item.id === state.playlistId);
    if (state.playlistId && !saved) {
      state.playlistId = null;
      state.draft = normalizeRules();
    }
    const historyAvailable = Boolean(history?.size);
    const search = isRadio ? `<div class="dj-controls">
      <label>Faixa-base
        <input class="text-input" data-dj-search type="search" autocomplete="off" value="${e(state.query)}"
          placeholder="Buscar por faixa, artista ou álbum">
      </label>
      <div class="action-row">
        <button type="button" class="btn btn-sm" data-dj-current>Usar faixa atual</button>
        <span class="sync-note" data-dj-seed></span>
      </div>
      <div class="dj-seed-results action-row" data-dj-seeds></div>
    </div>` : '';
    const form = isPlaylist ? this.playlistForm(data.playlists, saved) : '';
    root.innerHTML = `<div class="dj-stack">
      <div class="panel dj-panel dj-controls">
        <div class="action-row" role="group" aria-label="Modo do Ouvira DJ">
          ${Object.entries(MODES).map(([id, label]) => `
            <button type="button" class="btn ${state.mode === id ? 'btn-primary' : ''}" data-dj-mode="${id}"
              aria-pressed="${state.mode === id}">${label}</button>`).join('')}
        </div>
        <div class="action-row">
          <label class="dj-check">
            <input data-dj-offline type="checkbox" ${state.offlineOnly ? 'checked' : ''}> Só cópias offline
          </label>
          ${temporaryPlayback?.snapshotId ? '<button type="button" class="btn btn-sm" data-dj-restore>Voltar à fila anterior</button>' : ''}
          ${!isPlaylist && data.undo ? '<button type="button" class="btn btn-sm" data-dj-undo>Desfazer última avaliação</button>' : ''}
        </div>
        ${search}
        ${form}
      </div>
      <section class="panel dj-panel dj-controls" aria-label="Prévia">
        <div>
          <h2>${isPlaylist ? 'Prévia da playlist' : MODES[state.mode]}</h2>
          ${!isRadio && !isPlaylist ? `<p class="sync-note">${historyAvailable
            ? state.mode === 'rediscover'
              ? 'Faixas com última escuta registrada há pelo menos 30 dias.'
              : 'Prioriza faixas ouvidas nos últimos 30 dias e varia os artistas.'
            : 'Seleção pelos dados da biblioteca, favoritas e avaliações deste perfil.'}</p>` : ''}
        </div>
        <div data-dj-preview></div>
      </section>
    </div>`;

    const query = (selector) => root.querySelector(selector);
    const run = (fn, focus) => {
      if (token !== this.store.token) return;
      try {
        fn();
        this.render(root);
        if (focus) query(focus)?.focus();
      } catch (error) {
        this.toast(error.message);
      }
    };
    const syncSeedResults = () => {
      if (!isRadio) return;
      const current = this.context(token).currentId;
      query('[data-dj-current]').disabled = !library.some((track) => track.recordingId === current);
      const seed = library.find(({ recordingId }) => recordingId === state.seedId);
      query('[data-dj-seed]').textContent = seed ? `Base: ${seed.title} · ${seed.artist}` : 'Escolha uma faixa-base.';
      const results = state.query.trim() ? filterTracks(library, state.query).slice(0, 8) : [];
      query('[data-dj-seeds]').innerHTML = results.map(({ recordingId, title, artist }, i) => `
        <button type="button" class="btn btn-sm" data-dj-seed-index="${i}" aria-pressed="${recordingId === state.seedId}">
          ${e(title)} · ${e(artist)}
        </button>`).join('') || (state.query.trim() ? '<p class="sync-note">Nenhuma faixa disponível nessa busca.</p>' : '');
      query('[data-dj-seeds]').querySelectorAll('[data-dj-seed-index]').forEach((button) => {
        button.onclick = () => {
          state.seedId = results[Number(button.dataset.djSeedIndex)].recordingId;
          syncSeedResults();
          query(`[data-dj-seed-index="${button.dataset.djSeedIndex}"]`)?.focus();
          renderPreview();
        };
      });
    };
    const renderPreview = () => {
      if (token !== this.store.token) return;
      const picks = isPlaylist
        ? evaluateRules(library, state.draft, { favorites, offlineOnly: state.offlineOnly })
          .map((track) => ({ track, reason: 'Atende às regras da playlist' }))
        : recommendTracks(library, { ...state, favorites, history, feedback: data.feedback });
      const preview = query('[data-dj-preview]');
      preview.innerHTML = this.previewHtml(picks, data.feedback);
      preview.querySelector('[data-dj-play]')?.addEventListener('click', async (event) => {
        const button = event.currentTarget;
        const label = isPlaylist ? state.draft.name || 'Playlist por regras' : MODES[state.mode];
        const offlineOnly = state.offlineOnly || (isPlaylist && state.draft.offlineOnly);
        button.disabled = true;
        try {
          await this.play({
            token, picks, label, offlineOnly, usesHistory: !isPlaylist && !isRadio && historyAvailable,
            isPreviewCurrent: () => button.isConnected,
          });
        } catch {
          this.toast('Não foi possível iniciar a prévia do DJ.');
        } finally {
          button.disabled = false;
        }
      });
      preview.querySelectorAll('[data-dj-vote]').forEach((button) => {
        const pick = picks[Number(button.dataset.djPick)];
        button.onclick = () => run(() => this.store.vote(token, pick.track.recordingId, button.dataset.djVote),
          button.dataset.djVote === 'hide' ? '[data-dj-undo]' : '[data-dj-play]');
      });
    };

    root.querySelectorAll('[data-dj-mode]').forEach((button) => {
      const id = button.dataset.djMode;
      button.onclick = () => run(() => { state.mode = id; }, `[data-dj-mode="${id}"]`);
    });
    query('[data-dj-offline]').onchange = (event) => {
      state.offlineOnly = event.target.checked;
      renderPreview();
    };
    query('[data-dj-restore]')?.addEventListener('click', () => {
      if (token === this.store.token) this.restore();
    });
    query('[data-dj-undo]')?.addEventListener('click', () => run(() => this.store.undoVote(token), '[data-dj-play]'));
    if (isRadio) {
      query('[data-dj-search]').oninput = (event) => {
        state.query = event.target.value;
        syncSeedResults();
      };
      query('[data-dj-current]').onclick = () => {
        state.seedId = this.context(token).currentId;
        syncSeedResults();
        renderPreview();
      };
      syncSeedResults();
    }
    if (isPlaylist) {
      query('[data-dj-load]').onchange = (event) => run(() => {
        const playlist = data.playlists.find((item) => item.id === event.target.value);
        state.playlistId = playlist?.id ?? null;
        state.draft = normalizeRules(playlist);
      }, '[data-dj-load]');
      const editor = query('[data-dj-editor]');
      const readFields = () => {
        const fields = new FormData(editor);
        state.draft = normalizeRules({
          ...Object.fromEntries(fields),
          favoriteOnly: fields.has('favoriteOnly'),
          offlineOnly: fields.has('offlineOnly'),
        });
      };
      editor.oninput = () => {
        readFields();
        renderPreview();
      };
      editor.onsubmit = (event) => {
        event.preventDefault();
        readFields();
        run(() => {
          state.playlistId = this.store.savePlaylist(token, state.draft, state.playlistId);
          this.toast('Playlist por regras salva neste perfil.');
        }, '[data-dj-load]');
      };
      query('[data-dj-delete]')?.addEventListener('click', () => {
        if (token !== this.store.token) return;
        query('[data-dj-delete-confirm]').hidden = false;
        query('[data-dj-confirm-delete]').focus();
      });
      query('[data-dj-cancel-delete]')?.addEventListener('click', () => {
        query('[data-dj-delete-confirm]').hidden = true;
        query('[data-dj-delete]').focus();
      });
      query('[data-dj-confirm-delete]')?.addEventListener('click', () => run(() => {
        this.store.deletePlaylist(token, state.playlistId);
        state.playlistId = null;
        state.draft = normalizeRules();
        this.toast('Playlist por regras excluída deste perfil.');
      }, '[data-dj-load]'));
    }
    renderPreview();
  }

  playlistForm(playlists, saved) {
    const e = this.escape;
    const draft = this.state.draft;
    return `<label>Playlists salvas
      <select class="select-input" data-dj-load>
        <option value="">Nova playlist</option>
        ${playlists.map(({ id, name }) => `<option value="${e(id)}" ${saved?.id === id ? 'selected' : ''}>${e(name)}</option>`).join('')}
      </select>
    </label>
    <form class="dj-controls" data-dj-editor>
      <div class="dj-form-grid">
        <label>Nome <input class="text-input" name="name" maxlength="64" required value="${e(draft.name)}"></label>
        <label>Artista contém <input class="text-input" name="artist" maxlength="120" value="${e(draft.artist)}"></label>
        <label>Álbum contém <input class="text-input" name="album" maxlength="120" value="${e(draft.album)}"></label>
        <label>Texto na faixa <input class="text-input" name="text" maxlength="120" value="${e(draft.text)}"></label>
        <label>Ordenação <select class="select-input" name="sort">
          ${Object.entries(RULE_SORTS).map(([id, label]) => `<option value="${id}" ${draft.sort === id ? 'selected' : ''}>${label}</option>`).join('')}
        </select></label>
        <label>Limite de faixas <input class="text-input" name="limit" type="number" min="1" max="200" required value="${draft.limit}"></label>
      </div>
      <div class="action-row">
        <label class="dj-check"><input name="favoriteOnly" type="checkbox" ${draft.favoriteOnly ? 'checked' : ''}> Só favoritas</label>
        <label class="dj-check"><input name="offlineOnly" type="checkbox" ${draft.offlineOnly ? 'checked' : ''}> Exigir cópias offline nesta playlist</label>
      </div>
      <div class="action-row">
        <button type="submit" class="btn btn-sm btn-primary">${saved ? 'Salvar alterações' : 'Criar playlist'}</button>
        ${saved ? '<button type="button" class="btn btn-sm btn-danger" data-dj-delete>Excluir playlist</button>' : ''}
      </div>
      ${saved ? `<div class="action-row" data-dj-delete-confirm hidden>
        <span>Excluir “${e(saved.name)}”?</span>
        <button type="button" class="btn btn-sm btn-danger" data-dj-confirm-delete>Confirmar exclusão</button>
        <button type="button" class="btn btn-sm" data-dj-cancel-delete>Cancelar</button>
      </div>` : ''}
    </form>`;
  }

  previewHtml(picks, feedback) {
    const e = this.escape;
    const { mode, offlineOnly, seedId } = this.state;
    if (!picks.length) {
      let message = 'Nenhuma faixa disponível. Abra arquivos neste perfil ou ajuste as regras.';
      if (mode === 'radio' && !seedId) message = 'Use a faixa atual ou escolha um resultado da busca.';
      else if (offlineOnly || (mode === 'playlists' && this.state.draft.offlineOnly)) {
        message = 'Nenhuma cópia gerenciada corresponde a esta seleção. Confira Downloads e Modo Viagem.';
      } else if (mode === 'rediscover') message = 'Nenhuma faixa disponível para revisitar com esta seleção.';
      return `<p class="sync-note">${message}</p>`;
    }
    return `<div class="action-row dj-preview-actions">
      <button type="button" class="btn btn-primary" data-dj-play>Tocar prévia</button>
      <span class="sync-note">${picks.length} ${picks.length === 1 ? 'faixa' : 'faixas'} na prévia</span>
    </div>
    <ol class="track-list">
      ${picks.map(({ track, reason }, index) => `<li class="track-row dj-track">
        <div class="track-info">
          <div class="track-title">${e(track.title)} ${track.offline ? '<span class="offline-pill">Offline</span>' : ''}</div>
          <div class="track-sub">${e(track.artist)} · ${e(track.album)}</div>
          <p class="sync-note">${e(reason)}</p>
        </div>
        ${mode === 'playlists' ? '' : `<div class="track-actions" role="group" aria-label="Avaliar ${e(track.title)}">
          <button type="button" class="btn btn-sm" data-dj-pick="${index}" data-dj-vote="more"
            aria-pressed="${feedback.get(track.recordingId) === 'more'}">Quero mais</button>
          <button type="button" class="btn btn-sm" data-dj-pick="${index}" data-dj-vote="hide">Não sugerir</button>
        </div>`}
      </li>`).join('')}
    </ol>`;
  }
}
