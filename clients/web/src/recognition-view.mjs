/**
 * Interface acessível em pt-BR para Ouvira Web 0.8.0:
 * - Reconhecimento acústico 100% local via Web Audio (microfone curto ou arquivo de trecho escolhido)
 * - Sugestões revisáveis de metadados pelo nome do arquivo + acesso ao editor existente de capas
 * - Busca oficial por links HTTPS (MusicBrainz, Spotify, YouTube Music e Deezer) com revisão dos termos
 *
 * Zero chamadas de rede, zero scripts externos, zero armazenamento de áudio ou PCM em disco.
 */

import { millisText } from './logic.mjs';
import {
  AcousticRecognitionSession,
  SAMPLE_MAX_SECONDS,
} from './acoustic-recognition.mjs';
import {
  EXTERNAL_SEARCH_MAX_LEN,
  buildInitialSearchTerms,
  isProtectedProfile,
  prepareOfficialSearchLinks,
  suggestMetadataFromTrack,
} from './metadata-services.mjs';

export class RecognitionView {
  constructor(app, escape) {
    this.app = app;
    this.escape = escape;

    const initialSnap = app.syncClient.getPublicSnapshot();
    this.session = new AcousticRecognitionSession({
      initialSnapshot: initialSnap,
      scopeToken: app.libraryStore.token,
      onChange: () => {
        this.app.updateBadges();
        if (this.app.activeView === 'recognition') this.render();
      },
    });

    this.selectedMetadataTrackId = '';
    this.metadataDraft = { title: '', artist: '', album: '' };
    this.metadataNote = '';
    this.metadataStatus = '';
    this.searchQueryDraft = '';
    this.searchConfirmed = false;
    this.samplePicker = document.getElementById('recognition-sample-picker');

    this.samplePicker?.addEventListener('change', () => {
      const [file] = this.samplePicker.files || [];
      this.samplePicker.value = '';
      if (file) void this.handleSampleFile(file);
    });
  }

  get badgeText() {
    if (this.session.isProtected) return 'Bloq.';
    if (this.session.isCapturing) return 'Mic';
    const count = this.session.getSnapshot().indexedCount;
    return count > 0 ? String(count) : 'Local';
  }

  _authorizedTracks() {
    return this.app.library.filter((track) => this.app.isLibraryTrack(track));
  }

  _syncSelectedMetadataTrack(tracks) {
    if (this.selectedMetadataTrackId && tracks.some((t) => t.recordingId === this.selectedMetadataTrackId)) {
      return tracks.find((t) => t.recordingId === this.selectedMetadataTrackId);
    }
    const curId = this.app.queue.current?.recordingId;
    const preferred = (curId && tracks.find((t) => t.recordingId === curId)) || tracks[0] || null;
    if (preferred) {
      this.loadMetadataSuggestionFor(preferred.recordingId, { render: false });
      return preferred;
    }
    this.selectedMetadataTrackId = '';
    this.metadataDraft = { title: '', artist: '', album: '' };
    this.metadataNote = '';
    return null;
  }

  loadMetadataSuggestionFor(recordingId, { render = true } = {}) {
    const track = this.app.byRecordingId.get(recordingId);
    if (!track || !this.app.isLibraryTrack(track)) {
      this.selectedMetadataTrackId = '';
      this.metadataDraft = { title: '', artist: '', album: '' };
      this.metadataNote = '';
      if (render && this.app.activeView === 'recognition') this.render();
      return;
    }
    const displayed = this.app.displayLibraryTrack(track);
    const res = suggestMetadataFromTrack(track, displayed);
    this.selectedMetadataTrackId = recordingId;
    this.metadataStatus = '';
    if (res.ok && res.suggestion) {
      this.metadataDraft = { ...res.suggestion };
      this.metadataNote = res.sourceNote;
    } else {
      this.metadataDraft = {
        title: displayed.title || '',
        artist: displayed.artist || '',
        album: displayed.album || '',
      };
      this.metadataNote = '';
    }
    if (render && this.app.activeView === 'recognition') this.render();
  }

  fillSearchFromTrack(recordingId) {
    const track = this.app.byRecordingId.get(recordingId);
    if (!track || !this.app.isLibraryTrack(track)) return;
    const displayed = this.app.displayLibraryTrack(track);
    this.searchQueryDraft = buildInitialSearchTerms(displayed);
    this.searchConfirmed = false;
    if (this.app.activeView === 'recognition') this.render();
  }

  handleScopeChange(syncSnapshot) {
    const changed = this.session.setScope(syncSnapshot, this.app.libraryStore.token);
    if (changed) {
      this.selectedMetadataTrackId = '';
      this.metadataDraft = { title: '', artist: '', album: '' };
      this.metadataNote = '';
      this.metadataStatus = '';
      this.searchQueryDraft = '';
      this.searchConfirmed = false;
    }
  }

  handlePageHidden() {
    this.session.handlePageHidden();
  }

  stopCapture(reason) {
    this.session.stopCapture(reason);
  }

  dispose() {
    this.session.dispose();
  }

  async handleIndexSelected() {
    const tracks = this._authorizedTracks();
    const token = this.app.namedQueues.token;
    const res = await this.session.indexSelectedTracks(tracks, {
      getAudioBlob: async (track) => {
        if (token !== this.app.namedQueues.token) return null;
        const source = await this.app.resolveNamedQueueSource(track.recordingId, token, false);
        return token === this.app.namedQueues.token ? source?.blob ?? null : null;
      },
    });
    if (res?.message) this.app.toast(res.message);
  }

  async handleSampleFile(file) {
    const res = await this.session.compareAudioFile(file);
    if (!res.ok && res.message) {
      this.app.toast(res.message);
    }
  }

  async handleMicCapture() {
    if (this.app.audio?.paused === false) this.app.pauseCurrent();
    const res = await this.session.captureAndCompareMicrophone({ maxSeconds: SAMPLE_MAX_SECONDS });
    if (!res.ok && res.message) {
      this.app.toast(res.message);
    }
  }

  applyMetadataSuggestion() {
    const token = this.app.libraryStore.token;
    const track = this.app.byRecordingId.get(this.selectedMetadataTrackId);
    if (!track || !this.app.isLibraryTrack(track)) {
      this.metadataStatus = 'Abra a faixa original ou uma cópia offline autorizada neste perfil.';
      this.render();
      return;
    }
    try {
      this.app.libraryStore.saveEdit(token, track, {
        title: this.metadataDraft.title,
        artist: this.metadataDraft.artist,
        album: this.metadataDraft.album,
      });
      this.metadataStatus = 'Sugestão aplicada neste perfil. O arquivo de áudio original não foi alterado e você pode restaurar a qualquer momento.';
      this.app.refreshLibraryPresentation();
      this.app.toast('Metadados atualizados neste perfil.');
    } catch (error) {
      this.metadataStatus = error.message;
      this.render();
    }
  }

  restoreOriginalMetadata() {
    const token = this.app.libraryStore.token;
    const track = this.app.byRecordingId.get(this.selectedMetadataTrackId);
    if (!track || !this.app.isLibraryTrack(track)) return;
    try {
      this.app.libraryStore.saveEdit(token, track, null);
      this.metadataStatus = 'Metadados originais restaurados neste perfil.';
      this.loadMetadataSuggestionFor(track.recordingId, { render: false });
      this.metadataStatus = 'Metadados originais restaurados neste perfil.';
      this.app.refreshLibraryPresentation();
      this.app.toast('Metadados originais restaurados.');
    } catch (error) {
      this.metadataStatus = error.message;
      this.render();
    }
  }

  _renderResultHtml(result) {
    if (!result) return '';
    const renderCandidateRow = (cand, rank) => {
      const track = this.app.byRecordingId.get(cand.id);
      const shown = track ? this.app.displayLibraryTrack(track) : null;
      const title = shown?.title || 'Faixa removida';
      const artist = shown?.artist || 'Artista desconhecido';
      const idEsc = this.escape(cand.id);
      return `
        <li class="sync-match-row ${rank === 0 && !result.abstained ? 'is-current' : ''}">
          <div>
            <strong>#${rank + 1} · ${this.escape(title)}</strong>
            <div class="track-sub">${this.escape(artist)} · Evidência: ${cand.score}/100 · Trecho em ${this.escape(millisText(cand.offsetMs))}</div>
          </div>
          ${track && this.app.isLibraryTrack(track) ? `
            <div class="action-row">
              <button type="button" class="btn btn-sm" data-rec-play="${idEsc}">Ouvir faixa</button>
              <button type="button" class="btn btn-sm" data-rec-edit="${idEsc}">Editar metadados e capa</button>
              <button type="button" class="btn btn-sm" data-rec-search="${idEsc}">Preparar busca oficial</button>
            </div>
          ` : ''}
        </li>
      `;
    };

    const pillClass = result.status === 'match'
      ? 'ok'
      : (result.status === 'ambiguous' ? 'warn' : '');
    const heading = result.status === 'match'
      ? 'Correspondência local encontrada'
      : (result.status === 'ambiguous'
        ? 'Resultado ambíguo (abstenção segura)'
        : 'Nenhuma correspondência confiável');

    return `
      <div id="recognition-result-card" class="recognition-result-box" role="region" aria-live="polite" aria-label="Resultado do reconhecimento local">
        <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
          <strong>${this.escape(heading)}</strong>
          <span class="sync-tag ${pillClass}">${this.escape(result.sourceKind === 'microphone' ? 'Microfone local' : 'Arquivo local')} · ${result.comparedCount} referência(s)</span>
        </div>
        <p class="sync-note">${this.escape(result.message)}</p>
        ${result.candidates?.length ? `
          <ul class="sync-match-list">
            ${result.candidates.map((cand, idx) => renderCandidateRow(cand, idx)).join('')}
          </ul>
        ` : ''}
      </div>
    `;
  }

  render() {
    const { viewContent, viewTitle, viewMeta } = this.app.el;
    const syncSnap = this.app.syncClient.getPublicSnapshot();
    const tracks = this._authorizedTracks();
    this.session.pruneToAvailableIds(tracks.map((t) => t.recordingId));
    const snap = this.session.getSnapshot();
    const protectedProfile = isProtectedProfile(syncSnap) || snap.protectedProfile;
    const selectedSet = new Set(snap.selectedIds);
    const indexedSet = new Set(snap.indexedIds);

    const activeMetaTrack = this._syncSelectedMetadataTrack(tracks);
    const hasSavedEdit = activeMetaTrack ? this.app.libraryStore.state.edits.has(activeMetaTrack.recordingId) : false;
    const searchPrep = prepareOfficialSearchLinks(this.searchQueryDraft, {
      syncSnapshot: syncSnap,
      confirmed: this.searchConfirmed,
    });

    viewTitle.textContent = 'Reconhecimento e busca oficial';
    viewMeta.textContent = `${snap.scope.label} · Seu áudio fica neste navegador`;

    const capturePct = snap.captureProgress
      ? Math.min(100, Math.round((snap.captureProgress.fraction || 0) * 100))
      : 0;

    viewContent.innerHTML = `
      <div class="recognition-stack">
        ${protectedProfile ? `
          <div id="recognition-protected-banner" class="banner warn" role="alert">
            <div>
              <strong>Perfil protegido ativo</strong>
              <span>Perfis protegidos não podem usar reconhecimento acústico nem consultas externas. A edição local de metadados da biblioteca permanece disponível abaixo.</span>
            </div>
          </div>
        ` : ''}

        <!-- 1. Reconhecimento acústico 100% local -->
        <section class="connect-card" aria-labelledby="recognition-local-title">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap">
            <div>
              <h2 id="recognition-local-title" style="margin:0">Reconhecimento local</h2>
              <p class="sync-note" style="margin-top:4px">
                Compare até ${SAMPLE_MAX_SECONDS} segundos do microfone ou de um arquivo com os dois primeiros minutos das músicas selecionadas.
                Fechar a aba apaga as referências.
              </p>
            </div>
            <span class="status-pill ${snap.capturing ? 'warn' : (snap.indexedCount > 0 ? 'ok' : '')}" role="status">
              <span class="dot"></span>
              <span>${snap.capturing ? 'Microfone ativo' : (snap.indexedCount > 0 ? `${snap.indexedCount} indexada(s)` : 'Inativo')}</span>
            </span>
          </div>

          <label class="dj-check" for="recognition-consent-check">
            <input id="recognition-consent-check" type="checkbox" ${snap.consentGranted ? 'checked' : ''} ${protectedProfile ? 'disabled' : ''}>
            <span>Autorizo a análise das faixas escolhidas neste perfil (${this.escape(snap.scope.label)}). O microfone só liga quando eu pedir.</span>
          </label>

          <div class="recognition-subsection">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
              <strong>1. Escolher faixas locais de referência (${selectedSet.size} selecionada(s) de ${tracks.length})</strong>
              <div class="action-row">
                <button type="button" class="btn btn-sm" id="btn-rec-select-all" ${protectedProfile || !tracks.length || snap.busy ? 'disabled' : ''}>Selecionar todas</button>
                <button type="button" class="btn btn-sm" id="btn-rec-clear-selection" ${protectedProfile || !selectedSet.size || snap.busy ? 'disabled' : ''}>Desmarcar</button>
                <button type="button" class="btn btn-primary btn-sm" id="btn-rec-index" ${protectedProfile || !snap.consentGranted || !selectedSet.size || snap.busy ? 'disabled' : ''}>Indexar escolhidas</button>
                <button type="button" class="btn btn-sm" id="btn-rec-clear-all" ${snap.busy && !snap.capturing ? 'disabled' : ''}>Limpar índice e resultados</button>
              </div>
            </div>

            ${tracks.length ? `
              <ul class="recognition-track-list" aria-label="Faixas locais disponíveis para reconhecimento">
                ${tracks.map((track) => {
                  const shown = this.app.displayLibraryTrack(track);
                  const idEsc = this.escape(track.recordingId);
                  const checked = selectedSet.has(track.recordingId);
                  const indexed = indexedSet.has(track.recordingId);
                  return `
                    <li class="recognition-track-row">
                      <label class="recognition-track-label">
                        <input type="checkbox" data-rec-track="${idEsc}" ${checked ? 'checked' : ''} ${protectedProfile || snap.busy ? 'disabled' : ''}>
                        <span>
                          <strong>${this.escape(shown.title)}</strong>
                          <span class="track-sub">${this.escape(shown.artist || 'Artista desconhecido')} · ${this.escape(shown.album || 'Sem álbum')}</span>
                        </span>
                      </label>
                      <span class="sync-tag ${indexed ? 'ok' : ''}">${indexed ? 'Indexada' : 'Não indexada'}</span>
                    </li>
                  `;
                }).join('')}
              </ul>
            ` : `
              <p class="sync-note">Adicione arquivos locais ou gere as faixas de teste locais no topo para escolher referências.</p>
            `}
          </div>

          <div class="recognition-subsection">
            <strong>2. Comparar trecho local</strong>
            <div class="action-row">
              <button type="button" class="btn btn-primary" id="btn-rec-mic-start"
                      ${protectedProfile || !snap.consentGranted || snap.indexedCount === 0 || snap.busy || !snap.micSupported ? 'disabled' : ''}>
                Escutar pelo microfone (até ${SAMPLE_MAX_SECONDS} s)
              </button>
              ${snap.capturing ? `
                <button type="button" class="btn btn-sm" id="btn-rec-mic-finish">Comparar agora</button>
                <button type="button" class="btn btn-danger btn-sm" id="btn-rec-mic-stop">Parar e liberar microfone</button>
              ` : ''}
              <button type="button" class="btn" id="btn-rec-pick-sample"
                      ${protectedProfile || !snap.consentGranted || snap.indexedCount === 0 || snap.busy ? 'disabled' : ''}>
                Comparar arquivo de trecho local
              </button>
            </div>
            ${!snap.micSupported ? '<p class="sync-note">Microfone indisponível neste navegador ou contexto. Use a comparação por arquivo de trecho local.</p>' : ''}
            <p class="sync-note">
              O microfone nunca abre sozinho e é liberado imediatamente ao concluir, cancelar, ocultar a aba, navegar para outra seção ou trocar de perfil.
            </p>
            ${snap.busy ? `
              <div class="recognition-progress" role="status" aria-live="polite">
                <span>${this.escape(snap.busyLabel || 'Processando localmente…')}</span>
                ${snap.captureProgress ? `
                  <div class="downloads-progress-track" role="progressbar" aria-valuemin="0" aria-valuemax="${snap.captureProgress.maxSeconds}" aria-valuenow="${snap.captureProgress.elapsedSec}" aria-label="Tempo de captura do microfone">
                    <div class="downloads-progress-fill warn" style="width:${capturePct}%"></div>
                  </div>
                  <span class="sync-note">${snap.captureProgress.elapsedSec} s de ${snap.captureProgress.maxSeconds} s</span>
                ` : ''}
              </div>
            ` : ''}
            ${snap.lastError ? `<p id="recognition-error" class="sync-note" role="alert" style="color:var(--warn)">${this.escape(snap.lastError)}</p>` : ''}
            ${this._renderResultHtml(snap.lastResult)}
          </div>
        </section>

        <!-- 2. Sugestões locais de metadados e acesso ao editor de capas -->
        <section class="connect-card" aria-labelledby="metadata-suggest-title">
          <h2 id="metadata-suggest-title" style="margin:0">Sugestões de metadados e capas (local)</h2>
          <p class="sync-note">
            Analisa apenas o nome do arquivo local para sugerir título, artista e álbum. Você sempre revisa antes de salvar, os arquivos de áudio originais nunca são alterados e todas as correções são reversíveis.
          </p>

          ${tracks.length ? `
            <div class="field-row">
              <label for="metadata-track-select" style="font-size:12.5px;font-weight:700;color:var(--dim);width:100%">Escolher faixa local da biblioteca</label>
              <select id="metadata-track-select" class="select-input" aria-label="Escolher faixa local para revisar metadados">
                ${tracks.map((track) => {
                  const shown = this.app.displayLibraryTrack(track);
                  const selected = track.recordingId === this.selectedMetadataTrackId ? 'selected' : '';
                  return `<option value="${this.escape(track.recordingId)}" ${selected}>${this.escape(shown.title)} · ${this.escape(shown.artist || 'Sem artista')}</option>`;
                }).join('')}
              </select>
              <button type="button" class="btn btn-sm" id="btn-meta-resuggest">Reanalisar nome do arquivo</button>
              <button type="button" class="btn btn-sm" id="btn-meta-open-editor">Abrir editor de faixa e capa</button>
            </div>

            ${this.metadataNote ? `<p class="sync-note">${this.escape(this.metadataNote)}</p>` : ''}

            <div class="library-edit-fields">
              <label for="metadata-suggest-title-input">Título sugerido</label>
              <input id="metadata-suggest-title-input" class="text-input" type="text" maxlength="200" value="${this.escape(this.metadataDraft.title)}">
              <label for="metadata-suggest-artist-input">Artista sugerido</label>
              <input id="metadata-suggest-artist-input" class="text-input" type="text" maxlength="200" value="${this.escape(this.metadataDraft.artist)}">
              <label for="metadata-suggest-album-input">Álbum sugerido</label>
              <input id="metadata-suggest-album-input" class="text-input" type="text" maxlength="200" value="${this.escape(this.metadataDraft.album)}">
            </div>

            <div class="action-row">
              <button type="button" class="btn btn-primary" id="btn-meta-apply">Aplicar sugestão neste perfil</button>
              <button type="button" class="btn" id="btn-meta-restore" ${hasSavedEdit ? '' : 'disabled'}>Restaurar metadados originais</button>
              <button type="button" class="btn" id="btn-meta-send-to-search" ${protectedProfile ? 'disabled' : ''}>Usar na busca oficial abaixo</button>
            </div>

            ${this.metadataStatus ? `<p id="metadata-suggest-status" class="sync-note" role="status">${this.escape(this.metadataStatus)}</p>` : ''}
          ` : `
            <p class="sync-note">Adicione faixas locais para receber sugestões por nome de arquivo e gerenciar capas personalizadas no editor existente.</p>
          `}
        </section>

        <!-- 3. Busca oficial em serviços de música (links HTTPS) -->
        <section class="connect-card" aria-labelledby="official-search-title">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
            <h2 id="official-search-title" style="margin:0">Busca oficial em serviços de música</h2>
            <button type="button" class="btn btn-sm" id="btn-official-open-integrations">Abrir importações locais (Integrações)</button>
          </div>
          <p class="sync-note">
            Revise o texto e escolha onde pesquisar. O site escolhido recebe a busca ao abrir o link. Para usar uma imagem que você já tem, abra o editor de capa.
          </p>

          <div class="field-row">
            <label for="official-search-query" style="font-size:12.5px;font-weight:700;color:var(--dim);width:100%">Termo revisado para pesquisa oficial (somente título, artista ou álbum)</label>
            <input id="official-search-query" class="text-input" type="search" maxlength="${EXTERNAL_SEARCH_MAX_LEN}" autocomplete="off"
                   value="${this.escape(this.searchQueryDraft)}"
                   placeholder="Ex.: Vento Sul Caio Serra"
                   ${protectedProfile ? 'disabled' : ''}>
            <button type="button" class="btn btn-sm" id="btn-official-fill-current" ${protectedProfile || !activeMetaTrack ? 'disabled' : ''}>Preencher da faixa</button>
          </div>

          ${!protectedProfile && !searchPrep.ok && this.searchQueryDraft.trim() ? `
            <p id="official-search-error" class="sync-note" role="alert" style="color:var(--danger)">${this.escape(searchPrep.message)}</p>
          ` : ''}

          ${!protectedProfile && searchPrep.disclosure ? `
            <div id="official-search-disclosure" class="recognition-disclosure" role="region" aria-label="Transparência do envio externo">
              <strong>O que será enviado e para quem</strong>
              <p class="sync-note">
                Termo revisado: <code>${this.escape(searchPrep.disclosure.sentText)}</code>
              </p>
              <p class="sync-note">
                Destinos oficiais HTTPS: ${searchPrep.disclosure.destinations.map((d) => `${this.escape(d.name)} (${this.escape(d.host)})`).join(' · ')}
              </p>
              <p class="sync-note">${this.escape(searchPrep.disclosure.summary)}</p>
              <label class="dj-check" for="official-search-confirm">
                <input id="official-search-confirm" type="checkbox" ${this.searchConfirmed ? 'checked' : ''}>
                <span>Confirmo abrir a página oficial de pesquisa externa com o termo revisado acima.</span>
              </label>
            </div>
          ` : ''}

          ${!protectedProfile && searchPrep.ok && searchPrep.confirmed ? `
            <div class="recognition-service-grid" id="official-search-links">
              ${searchPrep.links.map((link) => `
                <div class="recognition-service-card">
                  <div>
                    <strong>${this.escape(link.name)}</strong>
                    <div class="track-sub">${this.escape(link.host)}</div>
                    <p class="sync-note" style="margin-top:4px">${this.escape(link.description)}</p>
                  </div>
                  <a class="btn btn-sm btn-primary" href="${this.escape(link.url)}" target="_blank" rel="noopener noreferrer" style="text-decoration:none">
                    Abrir pesquisa oficial
                  </a>
                </div>
              `).join('')}
            </div>
          ` : (!protectedProfile ? `
            <p class="sync-note">Digite um termo limpo (sem links, caminhos, nomes de arquivo, e-mails, tokens ou IDs) e marque a confirmação consciente para habilitar os links oficiais.</p>
          ` : '')}
        </section>
      </div>
    `;

    // Bindings de reconhecimento local
    viewContent.querySelector('#recognition-consent-check')?.addEventListener('change', (e) => {
      this.session.setConsent(e.target.checked);
    });
    viewContent.querySelector('#btn-rec-select-all')?.addEventListener('click', () => {
      this.session.setSelectedTracks(tracks.map((t) => t.recordingId));
    });
    viewContent.querySelector('#btn-rec-clear-selection')?.addEventListener('click', () => {
      this.session.setSelectedTracks([]);
    });
    viewContent.querySelectorAll('[data-rec-track]').forEach((input) => {
      input.addEventListener('change', () => {
        this.session.setTrackSelected(input.dataset.recTrack, input.checked);
      });
    });
    viewContent.querySelector('#btn-rec-index')?.addEventListener('click', () => {
      void this.handleIndexSelected();
    });
    viewContent.querySelector('#btn-rec-clear-all')?.addEventListener('click', () => {
      this.session.clearAll({ revokeConsent: false, reason: 'Referências e resultados deste perfil apagados.' });
    });
    viewContent.querySelector('#btn-rec-mic-start')?.addEventListener('click', () => {
      void this.handleMicCapture();
    });
    viewContent.querySelector('#btn-rec-mic-finish')?.addEventListener('click', () => {
      this.session.finishCaptureEarly();
    });
    viewContent.querySelector('#btn-rec-mic-stop')?.addEventListener('click', () => {
      this.session.stopCapture('Microfone parado e liberado pelo usuário.');
    });
    viewContent.querySelector('#btn-rec-pick-sample')?.addEventListener('click', () => {
      this.samplePicker?.click();
    });

    // Ações sobre candidatos encontrados
    viewContent.querySelectorAll('[data-rec-play]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const track = this.app.byRecordingId.get(btn.dataset.recPlay);
        if (!track || !this.app.isLibraryTrack(track)) return;
        this.app.queue.setQueue([this.app.trackToQueueItem(track)], 0, {
          saveCurrentLabel: 'Antes do reconhecimento local',
        });
        await this.app.loadCurrentTrack({ autoplay: true });
        this.app.persistCheckpoint(true);
        this.app.pushConnectState(true);
      });
    });
    viewContent.querySelectorAll('[data-rec-edit]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.app.libraryView.openEditor(btn.dataset.recEdit, btn);
      });
    });
    viewContent.querySelectorAll('[data-rec-search]').forEach((btn) => {
      btn.addEventListener('click', () => {
        this.fillSearchFromTrack(btn.dataset.recSearch);
        viewContent.querySelector('#official-search-query')?.focus();
      });
    });

    // Bindings de sugestões de metadados
    viewContent.querySelector('#metadata-track-select')?.addEventListener('change', (e) => {
      this.loadMetadataSuggestionFor(e.target.value);
    });
    viewContent.querySelector('#btn-meta-resuggest')?.addEventListener('click', () => {
      if (this.selectedMetadataTrackId) this.loadMetadataSuggestionFor(this.selectedMetadataTrackId);
    });
    viewContent.querySelector('#btn-meta-open-editor')?.addEventListener('click', (e) => {
      if (this.selectedMetadataTrackId) {
        this.app.libraryView.openEditor(this.selectedMetadataTrackId, e.currentTarget);
      }
    });
    viewContent.querySelector('#metadata-suggest-title-input')?.addEventListener('input', (e) => {
      this.metadataDraft.title = e.target.value;
    });
    viewContent.querySelector('#metadata-suggest-artist-input')?.addEventListener('input', (e) => {
      this.metadataDraft.artist = e.target.value;
    });
    viewContent.querySelector('#metadata-suggest-album-input')?.addEventListener('input', (e) => {
      this.metadataDraft.album = e.target.value;
    });
    viewContent.querySelector('#btn-meta-apply')?.addEventListener('click', () => {
      this.applyMetadataSuggestion();
    });
    viewContent.querySelector('#btn-meta-restore')?.addEventListener('click', () => {
      this.restoreOriginalMetadata();
    });
    viewContent.querySelector('#btn-meta-send-to-search')?.addEventListener('click', () => {
      if (this.selectedMetadataTrackId) {
        this.fillSearchFromTrack(this.selectedMetadataTrackId);
        viewContent.querySelector('#official-search-query')?.focus();
      }
    });

    // Bindings de busca oficial
    viewContent.querySelector('#btn-official-open-integrations')?.addEventListener('click', () => {
      this.app.navigateTo('integrations');
    });
    viewContent.querySelector('#btn-official-fill-current')?.addEventListener('click', () => {
      if (this.selectedMetadataTrackId) this.fillSearchFromTrack(this.selectedMetadataTrackId);
    });
    viewContent.querySelector('#official-search-query')?.addEventListener('input', (e) => {
      const selStart = e.target.selectionStart;
      const selEnd = e.target.selectionEnd;
      this.searchQueryDraft = e.target.value;
      this.searchConfirmed = false;
      this.render();
      const input = document.getElementById('official-search-query');
      if (input) {
        input.focus();
        if (selStart !== null && selEnd !== null) {
          input.setSelectionRange(selStart, selEnd);
        }
      }
    });
    viewContent.querySelector('#official-search-confirm')?.addEventListener('change', (e) => {
      this.searchConfirmed = e.target.checked;
      this.render();
      document.getElementById('official-search-confirm')?.focus();
    });
  }
}
