import { LIBRARY_BACKUP_BYTES, reviewLibraryDuplicates, writeLibraryBackup } from './library-backup.mjs';
import { loadLibraryArtwork, readCoverFile, saveLibraryArtwork } from './library-artwork.mjs';
import { filterTracks, millisText } from './logic.mjs';
import { suggestMetadataFromTrack } from './metadata-services.mjs';

const PAGE_SIZE = 24;
const ISSUE_LABELS = {
  missing: 'Faixa ausente',
  ambiguous: 'Correspondência ambígua',
  incomplete: 'Faixas pendentes',
  existing: 'Já existe na biblioteca',
};

export class LibraryView {
  constructor(app, escape) {
    this.app = app;
    this.escape = escape;
    this.store = app.libraryStore;
    this.artwork = new Map();
    this.backupPicker = document.getElementById('library-backup-picker');
    this.editor = document.getElementById('library-track-editor');
    this.form = this.editor.querySelector('form');
    this.coverPicker = this.form.elements.cover;
    this.editorStatus = this.editor.querySelector('[data-editor-status]');

    this.backupPicker.addEventListener('change', () => this.readBackup());
    this.form.addEventListener('submit', (event) => {
      event.preventDefault();
      this.saveEdit(false);
    });
    this.editor.querySelector('[data-suggest-filename]')?.addEventListener('click', () => this.applyFilenameSuggestionToForm());
    this.editor.querySelector('[data-reset-edit]').addEventListener('click', () => this.saveEdit(true));
    this.editor.querySelector('[data-close-editor]').addEventListener('click', () => this.editor.close());
    this.editor.querySelector('[data-remove-cover]').addEventListener('click', () => this.changeCover(null));
    this.coverPicker.addEventListener('change', () => {
      const [file] = this.coverPicker.files;
      this.coverPicker.value = '';
      if (file) this.changeCover(file);
    });
    this.editor.addEventListener('close', () => {
      if (this.editor.open) return;
      const trigger = this.editing?.focus;
      this.editing = null;
      if (trigger && !trigger.isConnected) {
        const current = [...app.el.viewContent.querySelectorAll('[data-library-focus]')]
          .find((element) => element.dataset.libraryFocus === trigger.dataset.libraryFocus);
        (current || document.querySelector(`[data-nav="${app.activeView}"]`))?.focus();
      }
    });
    this.changeScope();
  }

  async changeScope() {
    const token = this.store.token;
    this.mode = 'tracks';
    this.page = 0;
    this.issuePage = 0;
    this.preview = null;
    this.pendingRead = null;
    this.coverChange = null;
    this.notice = '';
    this.artwork = new Map();
    this.coverPicker.disabled = false;
    if (this.editor.open) this.editor.close();
    try {
      const covers = await loadLibraryArtwork(token.key);
      if (token !== this.store.token) return;
      for (const [id, data] of covers) {
        if (!this.artwork.has(id)) this.artwork.set(id, data);
      }
      const edited = this.app.byRecordingId.get(this.editing?.id);
      if (edited && this.editor.open) this.refreshEditor(edited);
      if (this.app.queue.current) this.app.updateMediaSession(this.app.queue.current);
      this.app.renderNowPlaying();
      if (['library', 'songs', 'albums', 'artists', 'folders', 'favorites'].includes(this.app.activeView)) this.app.renderView();
    } catch {
      // O catálogo continua disponível quando o navegador bloqueia o IndexedDB.
    }
  }

  cover(recordingId) {
    return this.artwork.get(recordingId);
  }

  openEditor(id, focus) {
    if (this.editor.open) return;
    const token = this.store.token;
    try {
      const track = this.requireTrack(token, id);
      const shown = this.store.displayTrack(track);
      this.editing = { token, id, focus };
      for (const field of ['title', 'artist', 'album']) this.form.elements[field].value = shown[field] ?? '';
      this.editorStatus.textContent = '';
      this.refreshEditor(track);
      this.editor.showModal();
    } catch (error) {
      this.app.toast(error.message);
    }
  }

  requireTrack(token, id) {
    this.store.assertScope(token);
    const track = this.app.byRecordingId.get(id);
    if (!this.app.isLibraryTrack(track)) throw new Error('Abra a faixa original ou uma cópia offline autorizada.');
    return track;
  }

  refreshEditor(track) {
    const cover = this.cover(track.recordingId);
    const image = this.editor.querySelector('[data-edit-cover]');
    if (cover) image.src = cover;
    else image.removeAttribute('src');
    image.hidden = !cover;
    this.editor.querySelector('[data-remove-cover]').disabled = !cover;
    this.editor.querySelector('[data-reset-edit]').disabled = !this.store.state.edits.has(track.recordingId);
    this.editor.querySelector('[data-edit-original]').textContent =
      `Dados originais: ${track.title} · ${track.artist || 'Sem artista'} · ${track.album || 'Sem álbum'}`;
  }

  applyFilenameSuggestionToForm() {
    if (!this.editing) return;
    const { token, id } = this.editing;
    try {
      const track = this.requireTrack(token, id);
      const shown = this.store.displayTrack(track);
      const res = suggestMetadataFromTrack(track, shown);
      if (!res.ok || !res.suggestion) {
        this.editorStatus.textContent = res.message || 'Nenhuma sugestão disponível para esta faixa.';
        return;
      }
      for (const field of ['title', 'artist', 'album']) {
        this.form.elements[field].value = res.suggestion[field] ?? '';
      }
      this.editorStatus.textContent = `${res.sourceNote} Revise os campos e clique em Salvar metadados se desejar aplicar.`;
      this.form.elements.title.focus();
    } catch (error) {
      this.editorStatus.textContent = error.message;
    }
  }

  saveEdit(reset) {
    const { token, id } = this.editing;
    try {
      const track = this.requireTrack(token, id);
      const values = Object.fromEntries(['title', 'artist', 'album'].map((field) => [field, this.form.elements[field].value]));
      this.store.saveEdit(token, track, reset ? null : values);
      const shown = this.store.displayTrack(track);
      for (const field of ['title', 'artist', 'album']) this.form.elements[field].value = shown[field] ?? '';
      this.refreshEditor(track);
      this.editorStatus.textContent = reset ? 'Metadados originais restaurados.' : 'Correções salvas neste perfil.';
      if (reset) this.form.elements.title.focus();
      this.app.refreshLibraryPresentation();
    } catch (error) {
      this.editorStatus.textContent = error.message;
    }
  }

  async changeCover(file) {
    if (!this.editing || this.coverChange) return;
    const request = this.editing;
    const { token, id } = request;
    this.coverChange = request;
    this.coverPicker.disabled = true;
    this.editor.querySelector('[data-remove-cover]').disabled = true;
    this.editorStatus.textContent = file ? 'Verificando a imagem…' : 'Removendo a capa…';
    try {
      const data = file ? await readCoverFile(file) : null;
      if (request !== this.editing || !this.editor.open) return;
      this.requireTrack(token, id);
      try {
        await saveLibraryArtwork(token.key, id, data, () => {
          if (request !== this.editing || !this.editor.open) throw new Error('O editor foi fechado.');
          this.requireTrack(token, id);
        });
      } catch {
        throw new Error('O navegador não conseguiu gravar a capa.');
      }
      if (token !== this.store.token) return;
      this.artwork.set(id, data);
      this.app.refreshLibraryPresentation();
      if (request === this.editing && this.editor.open) {
        this.editorStatus.textContent = data ? 'Capa salva neste perfil.' : 'Capa personalizada removida.';
      }
    } catch (error) {
      if (request === this.editing && this.editor.open) this.editorStatus.textContent = error.message;
    } finally {
      if (request === this.coverChange) {
        this.coverChange = null;
        this.coverPicker.disabled = false;
        const current = this.app.byRecordingId.get(this.editing?.id);
        if (current && this.editor.open) this.refreshEditor(current);
        if (!file && !this.cover(id) && request === this.editing && this.editor.open) this.coverPicker.focus();
      }
    }
  }

  async readBackup() {
    const request = this.pendingRead;
    const [file] = this.backupPicker.files;
    this.backupPicker.value = '';
    if (!request || !file) return;
    this.preview = null;
    try {
      if (file.size > LIBRARY_BACKUP_BYTES) throw new Error('O backup excede o limite de 8 MiB.');
      const bytes = await file.arrayBuffer();
      if (this.pendingRead !== request) return;
      this.preview = this.store.preview(request.token, bytes, this.app.getLibraryContext());
      this.notice = '';
      this.issuePage = 0;
    } catch (error) {
      if (this.pendingRead === request) this.notice = error.message;
    }
    if (this.pendingRead !== request) return;
    this.pendingRead = null;
    if (this.app.activeView === 'library') {
      this.render();
      document.getElementById(this.preview ? 'library-preview-title' : 'library-notice').focus();
    }
  }

  confirmBackup(preview) {
    if (this.preview !== preview) return;
    try {
      const result = this.store.restore(preview, this.app.getLibraryContext());
      if (result.changed) {
        this.preview = result.preview;
        this.issuePage = 0;
        this.notice = 'A biblioteca mudou desde a prévia. Revise as correspondências e confirme novamente.';
      } else {
        this.preview = null;
        this.notice = 'Restauração concluída. A fila atual foi preservada.';
      }
      this.app.refreshLibraryPresentation();
    } catch (error) {
      this.notice = error.message;
      this.render();
    }
    document.getElementById('library-notice')?.focus();
  }

  exportBackup() {
    try {
      this.store.reload();
      const local = this.store.state;
      const context = this.app.getLibraryContext();
      const { json, skippedCollections } = writeLibraryBackup({
        ...local,
        tracks: context.tracks,
        playlists: [...local.playlists, ...context.playlists],
        sessions: [...local.sessions, ...context.sessions],
      });
      const url = URL.createObjectURL(new Blob([json], { type: 'application/json;charset=utf-8' }));
      const link = document.createElement('a');
      link.href = url;
      link.download = 'ouvira-biblioteca.json';
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
      this.notice = skippedCollections
        ? `Backup gerado. ${skippedCollections} lista(s) ou sessão(ões) ficaram de fora por terem faixas indisponíveis.`
        : 'Backup da biblioteca gerado.';
    } catch (error) {
      this.notice = error.message;
    }
    this.render();
  }

  previewHtml() {
    if (!this.preview) return '';
    const { backup, result } = this.preview;
    const issues = [];
    let matched = 0;
    let missing = 0;
    let ambiguous = 0;
    let conflicts = 0;
    let favoriteCount = 0;
    let editCount = 0;
    result.tracks.forEach(({ status, addFavorite, edit, editConflict }, index) => {
      if (status === 'matched') matched += 1;
      if (status === 'missing') missing += 1;
      if (status === 'ambiguous') ambiguous += 1;
      if (editConflict) conflicts += 1;
      if (addFavorite) favoriteCount += 1;
      if (edit) editCount += 1;
      if (status !== 'matched' || editConflict) {
        const label = editConflict ? 'Correção local preservada' : ISSUE_LABELS[status];
        const track = backup.tracks[index];
        issues.push([`${track.title} · ${track.artist || 'Sem artista'} · ${track.album || 'Sem álbum'}`, label]);
      }
    });
    for (const [label, entries] of [['Playlist', result.playlists], ['Sessão', result.sessions]]) {
      for (const { name, status, collection } of entries) {
        if (status !== 'add' || collection.name !== name) {
          issues.push([`${label} “${name}”`, ISSUE_LABELS[status] || `Será salva como “${collection.name}”`]);
        }
      }
    }
    const listCount = result.playlists.filter(({ collection }) => collection).length;
    const sessionCount = result.sessions.filter(({ collection }) => collection).length;
    const start = this.issuePage * PAGE_SIZE;
    return `
      <section class="connect-card" aria-labelledby="library-preview-title">
        <h2 id="library-preview-title" tabindex="-1">Prévia da restauração</h2>
        <p>${matched} correspondência(s) · ${missing} ausente(s) · ${ambiguous} ambígua(s) · ${conflicts} conflito(s) de edição</p>
        <p>Prontas para restaurar: ${favoriteCount} nova(s) favorita(s), ${editCount} correção(ões), ${listCount} playlist(s) e ${sessionCount} sessão(ões). A fila atual será preservada.</p>
        ${issues.length ? `<ul class="library-issues">${issues.slice(start, start + PAGE_SIZE).map(([name, label]) =>
          `<li><strong>${this.escape(name)}</strong> · ${this.escape(label)}</li>`).join('')}</ul>
          ${this.pager('issues', this.issuePage, issues.length, 'Pendências da restauração')}` : ''}
        <div class="action-row">
          <button type="button" id="library-confirm" data-library-focus="confirm" class="btn btn-primary"
            ${listCount || sessionCount || favoriteCount || editCount ? '' : 'disabled'}>Confirmar restauração</button>
          <button type="button" id="library-recheck" data-library-focus="recheck" class="btn">Atualizar prévia</button>
          <button type="button" id="library-cancel" class="btn">Fechar prévia</button>
        </div>
      </section>`;
  }

  pager(kind, page, count, label) {
    const pages = Math.ceil(count / PAGE_SIZE);
    if (pages < 2) return '';
    return `<div class="action-row library-pager" role="group" aria-label="${label}">
      <button type="button" class="btn btn-sm" data-library-page="${kind}:-1" data-library-focus="${kind}-prev" ${page <= 0 ? 'disabled' : ''}>Anterior</button>
      <span>Página ${page + 1} de ${pages}</span>
      <button type="button" class="btn btn-sm" data-library-page="${kind}:1" data-library-focus="${kind}-next" ${page + 1 >= pages ? 'disabled' : ''}>Próxima</button>
    </div>`;
  }

  trackRow(original, showSource = false) {
    const track = this.store.displayTrack(original);
    const id = this.escape(track.recordingId);
    return `<li class="library-row">
      <div><strong>${this.escape(track.title)}</strong>
        <span class="track-sub">${this.escape(track.artist || 'Sem artista')} · ${this.escape(track.album || 'Sem álbum')}</span>
        ${showSource ? `<span class="track-sub">${this.escape(original.folder || 'Faixa local')} · ${original.durationMs ? millisText(original.durationMs) : 'Duração desconhecida'}</span>` : ''}
      </div>
      <button type="button" class="btn btn-sm" data-library-edit="${id}" data-library-focus="edit-${id}"
        aria-label="Editar ${this.escape(track.title)}">Editar faixa</button>
    </li>`;
  }

  catalogHtml(tracks, openGroups) {
    const { searchQuery } = this.app;
    const filtered = new Set(filterTracks(tracks.map((track) => this.store.displayTrack(track)), searchQuery)
      .map(({ recordingId }) => recordingId));
    const duplicates = this.mode === 'duplicates';
    const entries = duplicates ? reviewLibraryDuplicates(tracks).filter((set) => set.some(({ recordingId }) => filtered.has(recordingId)))
      : tracks.filter(({ recordingId }) => filtered.has(recordingId));
    this.page = Math.max(0, Math.min(this.page, Math.ceil(entries.length / PAGE_SIZE) - 1));
    const start = this.page * PAGE_SIZE;
    const visible = entries.slice(start, start + PAGE_SIZE);
    return `
      <section class="connect-card" aria-labelledby="library-catalog-title">
        <h2 id="library-catalog-title" tabindex="-1">Catálogo</h2>
        <div class="action-row" role="group" aria-label="Visualização do catálogo">
          <button type="button" class="btn btn-sm" data-library-mode="tracks" data-library-focus="tracks" aria-pressed="${!duplicates}">Editar músicas</button>
          <button type="button" class="btn btn-sm" data-library-mode="duplicates" data-library-focus="duplicates" aria-pressed="${duplicates}">Revisar duplicatas</button>
        </div>
        ${duplicates ? '<p>Revise faixas com os mesmos dados originais e duração próxima ou desconhecida. As edições são individuais e os arquivos são preservados.</p>' : ''}
        ${visible.length
          ? duplicates
            ? visible.map((set) => `<details data-library-duplicate="${this.escape(set[0].recordingId)}" ${openGroups.has(set[0].recordingId) ? 'open' : ''}>
              <summary>${this.escape(set[0].title)} · ${this.escape(set[0].artist || 'Sem artista')} · ${set.length} faixas</summary>
              <ul class="library-rows">${set.map((track) => this.trackRow(track, true)).join('')}</ul></details>`).join('')
            : `<ul class="library-rows">${visible.map((track) => this.trackRow(track)).join('')}</ul>`
          : `<p>${duplicates ? 'Nenhuma possível duplicata encontrada.' : 'Nenhuma faixa disponível para editar.'}</p>`}
        ${this.pager('catalog', this.page, entries.length, 'Resultados do catálogo')}
      </section>`;
  }

  collectionsHtml() {
    const { playlists, sessions } = this.store.state;
    if (!playlists.length && !sessions.length) return '';
    return `
      <section class="connect-card" aria-labelledby="library-collections-title">
        <h2 id="library-collections-title">Playlists e sessões restauradas</h2>
        <ul class="library-rows">${[['playlists', playlists], ['sessions', sessions]].flatMap(([kind, entries]) =>
          entries.map(({ name, items }, index) => {
            const session = kind === 'sessions';
            const label = session ? 'Abrir sessão' : 'Tocar playlist';
            return `<li class="library-row">
              <div><strong>${this.escape(name)}</strong><span class="track-sub">${session ? 'Sessão' : 'Playlist'} · ${items.length} faixa(s)</span></div>
              <button type="button" class="btn btn-sm" data-library-play="${kind}:${index}" aria-label="${label} ${this.escape(name)}">${label}</button>
            </li>`;
          })).join('')}</ul>
      </section>`;
  }

  render() {
    const { viewContent, viewTitle, viewMeta } = this.app.el;
    const token = this.store.token;
    const tracks = this.app.library.filter((track) => this.app.isLibraryTrack(track));
    const openGroups = new Set([...viewContent.querySelectorAll('[data-library-duplicate][open]')]
      .map((element) => element.dataset.libraryDuplicate));
    viewTitle.textContent = 'Central de biblioteca';
    viewMeta.textContent = `${this.store.scope.label} · ${tracks.length} faixa(s) disponíveis`;
    const focused = document.activeElement?.dataset?.libraryFocus;
    viewContent.innerHTML = `
      <div class="library-center">
        <section class="connect-card" aria-labelledby="library-backup-title">
          <h2 id="library-backup-title">Backup portátil</h2>
          <p>Leve metadados, favoritas, playlists e sessões para outro aparelho. Abra os arquivos de áudio no aparelho de destino para fazer as correspondências.</p>
          <div class="action-row">
            <button type="button" id="library-export" data-library-focus="export" class="btn">Baixar backup JSON</button>
            <button type="button" id="library-import" data-library-focus="import" class="btn btn-primary">Selecionar backup para revisar</button>
          </div>
          <p id="library-notice" tabindex="-1" role="status">${this.escape(this.notice)}</p>
        </section>
        ${this.previewHtml()}
        ${this.catalogHtml(tracks, openGroups)}
        ${this.collectionsHtml()}
      </div>`;

    const bind = (selector, action) => viewContent.querySelector(selector)?.addEventListener('click', action);
    const preview = this.preview;
    bind('#library-export', () => this.exportBackup());
    bind('#library-import', () => {
      this.pendingRead = { token };
      this.backupPicker.click();
    });
    bind('#library-confirm', () => this.confirmBackup(preview));
    bind('#library-recheck', () => {
      if (this.preview !== preview) return;
      try {
        this.preview = this.store.plan(preview.token, preview.backup, this.app.getLibraryContext());
        this.issuePage = 0;
        this.notice = '';
      } catch (error) {
        this.notice = error.message;
      }
      this.render();
    });
    bind('#library-cancel', () => {
      this.preview = null;
      this.notice = '';
      this.render();
      viewContent.querySelector('#library-import').focus();
    });
    viewContent.querySelectorAll('[data-library-mode]').forEach((button) => {
      button.addEventListener('click', () => {
        this.mode = button.dataset.libraryMode;
        this.page = 0;
        this.render();
      });
    });
    viewContent.querySelectorAll('[data-library-page]').forEach((button) => {
      button.addEventListener('click', () => {
        const [kind, direction] = button.dataset.libraryPage.split(':');
        if (kind === 'issues') this.issuePage += Number(direction);
        else this.page += Number(direction);
        this.render();
      });
    });
    viewContent.querySelectorAll('[data-library-edit]').forEach((button) => {
      button.addEventListener('click', () => this.openEditor(button.dataset.libraryEdit, button));
    });
    viewContent.querySelectorAll('[data-library-play]').forEach((button) => {
      const [kind, index] = button.dataset.libraryPlay.split(':');
      button.addEventListener('click', () => this.app.playLibraryCollection(token, this.store.state[kind][index]));
    });
    if (focused) {
      const next = [...viewContent.querySelectorAll('[data-library-focus]')]
        .find((element) => element.dataset.libraryFocus === focused);
      if (next && !next.disabled) next.focus();
      else (next?.parentElement.querySelector('button:not(:disabled)')
        || viewContent.querySelector('#library-catalog-title'))?.focus();
    }
  }
}
