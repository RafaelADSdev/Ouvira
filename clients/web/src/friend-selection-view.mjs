/**
 * Interface acessível em pt-BR para Seleção para amigos v1 (.ouvira.json).
 *
 * - Funciona em todos os escopos (visitante sem servidor, conta ou perfil vinculado).
 * - Mantém prévia de exportação e prévia de importação estritamente em memória (RAM),
 *   descartando tudo imediatamente ao trocar de conta ou perfil.
 * - Zero chamadas de rede, zero gravação de seleções de amigos em disco.
 */

import { millisText } from './logic.mjs';
import {
  FRIEND_SELECTION_MAX_BYTES,
  FRIEND_SELECTION_MAX_NAME_LEN,
  applyConfirmedFriendSelection,
  buildFriendSelectionDraftFromQueue,
  canShareFriendSelectionFile,
  parseFriendSelectionInput,
  planFriendSelectionImport,
  serializeFriendSelection,
  shareFriendSelectionFile,
  validateFriendSelectionDocument,
} from './friend-selection.mjs';

export class FriendSelectionView {
  constructor(app, escape) {
    this.app = app;
    this.escape = escape;
    this.exportDraft = null;      // { name, items, confirmed, scopeToken }
    this.importState = null;      // { document, digest, fileName, byteLength, resolutions, confirmed, scopeToken }
    this.errorMessage = '';
    this.statusMessage = '';
    this.lastRestorableSnapshot = null; // { snapshotId, label, scopeToken }
    this.picker = document.getElementById('friend-selection-picker');

    this.picker?.addEventListener('change', () => {
      const [file] = this.picker.files || [];
      this.picker.value = '';
      if (file) void this.handleImportFile(file);
    });
  }

  _currentToken() {
    return this.app.namedQueues.token;
  }

  _currentScopeLabel() {
    return this.app.namedQueues.scope?.label || 'Visitante';
  }

  resetForScopeChange() {
    this.exportDraft = null;
    this.importState = null;
    this.errorMessage = '';
    this.statusMessage = '';
    this.lastRestorableSnapshot = null;
  }

  prepareExportFromCurrentQueue() {
    const queue = this.app.queue;
    if (!queue?.queue?.length) {
      this.errorMessage = 'Adicione faixas à fila antes de preparar uma seleção para amigos.';
      this.statusMessage = '';
      return false;
    }
    const draft = buildFriendSelectionDraftFromQueue(queue, {
      name: this.exportDraft?.name || 'Encontro',
      displayTrack: (entry) => this.app.displayLibraryTrack(entry),
    });
    this.exportDraft = {
      name: draft.name,
      items: draft.items.map((item) => ({ ...item })),
      confirmed: false,
      scopeToken: this._currentToken(),
    };
    this.errorMessage = '';
    this.statusMessage = '';
    return true;
  }

  async handleImportFile(file) {
    const scopeToken = this._currentToken();
    this.errorMessage = '';
    this.statusMessage = '';

    if (file.size > FRIEND_SELECTION_MAX_BYTES) {
      this.importState = null;
      this.errorMessage = `O arquivo excede o limite de 256 KiB (${file.size} bytes).`;
      this.app.toast(this.errorMessage);
      if (this.app.activeView === 'groups') this.app.renderView();
      return;
    }

    let bytes;
    try {
      bytes = new Uint8Array(await file.arrayBuffer());
    } catch {
      this.importState = null;
      this.errorMessage = 'Não foi possível ler o arquivo .ouvira.json escolhido.';
      this.app.toast(this.errorMessage);
      if (this.app.activeView === 'groups') this.app.renderView();
      return;
    }

    if (scopeToken !== this._currentToken()) {
      this.resetForScopeChange();
      return;
    }

    const parsed = parseFriendSelectionInput(bytes);
    if (!parsed.ok) {
      this.importState = null;
      this.errorMessage = parsed.errors[0] || 'Arquivo .ouvira.json inválido.';
      this.app.toast(this.errorMessage);
      if (this.app.activeView === 'groups') this.app.renderView();
      return;
    }

    this.importState = {
      document: parsed.document,
      digest: parsed.digest,
      fileName: String(file.name || 'selecao.ouvira.json').replace(/^.*[\\/]/, '').slice(0, 80),
      byteLength: parsed.byteLength,
      resolutions: {},
      confirmed: false,
      scopeToken,
    };
    this.statusMessage = `Prévia carregada: "${parsed.document.name}" (${parsed.document.items.length} ocorrência(s)). Revise abaixo antes de confirmar.`;
    this.app.toast(this.statusMessage);
    if (this.app.activeView === 'groups') this.app.renderView();
  }

  _buildExportValidation() {
    if (!this.exportDraft) return null;
    return validateFriendSelectionDocument({
      format: 'ouvira-selection',
      version: 1,
      name: this.exportDraft.name,
      items: this.exportDraft.items,
    });
  }

  _buildImportPlan() {
    if (!this.importState) return null;
    if (this.importState.scopeToken !== this._currentToken()) {
      this.importState = null;
      return null;
    }
    return planFriendSelectionImport(this.importState.document, this.app.library, {
      resolutions: this.importState.resolutions,
      isTrackAuthorized: (track) => this.app.isLibraryTrack(track),
      displayTrack: (track) => this.app.displayLibraryTrack(track),
    });
  }

  markup() {
    const scopeLabel = this._currentScopeLabel();
    const queueCount = this.app.queue.queue.length;
    const exportSection = this.exportDraft ? this._exportPreviewMarkup() : '';
    const importPlan = this._buildImportPlan();
    const importSection = this.importState && importPlan ? this._importPreviewMarkup(importPlan) : '';
    const canQuickRestore = Boolean(
      this.lastRestorableSnapshot
      && this.lastRestorableSnapshot.scopeToken === this._currentToken()
      && this.app.queue.savedSessions.some((s) => s.snapshotId === this.lastRestorableSnapshot.snapshotId),
    );

    return `
      <section class="connect-card" aria-labelledby="friend-selection-title" id="friend-selection-section">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
          <h3 id="friend-selection-title">Seleção para amigos (.ouvira.json)</h3>
          <span class="status-pill ok"><span class="dot"></span><span>${this.escape(scopeLabel)} · Sem servidor</span></span>
        </div>
        <p class="sync-note">
          Compartilhe e receba seleções por arquivo UTF-8 <code>.ouvira.json</code> (até 500 faixas e 256 KiB), funcionando também no modo visitante e sem servidor.
          O arquivo guarda apenas nome, título, artista, álbum e duração — nunca inclui áudio, capas, caminhos, URLs, e-mails, chaves, tokens, IDs ou localização.
        </p>

        <div class="action-row">
          <button type="button" class="btn btn-primary btn-sm" id="btn-friend-prepare-export" ${queueCount === 0 ? 'disabled' : ''}>
            Preparar prévia da fila atual (${queueCount})
          </button>
          <button type="button" class="btn btn-sm" id="btn-friend-import-pick">
            Importar arquivo .ouvira.json
          </button>
          ${canQuickRestore ? `
            <button type="button" class="btn btn-sm" id="btn-friend-restore-previous">
              Restaurar fila anterior
            </button>
          ` : ''}
        </div>

        ${this.errorMessage ? `<div class="mono-box" role="alert" style="color:var(--danger)">${this.escape(this.errorMessage)}</div>` : ''}
        ${this.statusMessage ? `<p class="sync-note" role="status" aria-live="polite">${this.escape(this.statusMessage)}</p>` : ''}

        ${exportSection}
        ${importSection}
      </section>
    `;
  }

  _exportPreviewMarkup() {
    const check = this._buildExportValidation();
    const canShare = canShareFriendSelectionFile();
    const valid = Boolean(check?.ok);
    const canExport = valid && this.exportDraft.confirmed === true;

    return `
      <div class="pair-box" style="flex-direction:column;align-items:stretch;gap:12px" id="friend-export-preview">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
          <strong>Prévia de exportação (.ouvira.json)</strong>
          <span id="friend-export-status" class="status-pill ${valid ? 'ok' : 'warn'}" role="status">
            <span class="dot"></span>
            <span id="friend-export-status-text">${valid ? `${check.document.items.length} faixa(s) · ${check.byteLength} B / ${FRIEND_SELECTION_MAX_BYTES} B` : 'Revisão necessária'}</span>
          </span>
        </div>

        <div class="audio-field">
          <label for="friend-export-name">Nome da seleção (1 a ${FRIEND_SELECTION_MAX_NAME_LEN} caracteres)</label>
          <div class="field-row">
            <input id="friend-export-name" class="text-input" type="text" maxlength="${FRIEND_SELECTION_MAX_NAME_LEN}"
                   value="${this.escape(this.exportDraft.name)}" placeholder="Ex.: Encontro">
            <button type="button" class="btn btn-sm" id="btn-friend-export-reload" ${this.app.queue.queue.length === 0 ? 'disabled' : ''}>Recarregar da fila</button>
            <button type="button" class="btn btn-sm" id="btn-friend-export-cancel">Fechar prévia</button>
          </div>
        </div>

        <div id="friend-export-errors" class="mono-box" role="alert" style="color:var(--danger)" ${check.errors.length > 0 ? '' : 'hidden'}>
          ${check.errors.slice(0, 4).map((err) => `<div>${this.escape(err)}</div>`).join('')}
        </div>

        <ul class="sync-match-list" aria-label="Faixas incluídas na exportação">
          ${this.exportDraft.items.map((item, idx) => `
            <li class="sync-match-row" style="flex-direction:column;align-items:stretch;gap:6px">
              <div style="display:flex;justify-content:space-between;align-items:center;gap:8px">
                <strong>#${idx + 1} · Duração: ${millisText(item.durationMs)}</strong>
                <button type="button" class="btn btn-sm btn-danger" data-friend-draft-remove="${idx}" aria-label="Remover ocorrência ${idx + 1} da exportação">Remover</button>
              </div>
              <div class="field-row">
                <input class="text-input" type="text" maxlength="200" aria-label="Título da faixa ${idx + 1}"
                       placeholder="Título (obrigatório)" value="${this.escape(item.title)}" data-friend-draft-field="title" data-friend-draft-idx="${idx}">
                <input class="text-input" type="text" maxlength="200" aria-label="Artista da faixa ${idx + 1}"
                       placeholder="Artista (opcional)" value="${this.escape(item.artist)}" data-friend-draft-field="artist" data-friend-draft-idx="${idx}">
                <input class="text-input" type="text" maxlength="200" aria-label="Álbum da faixa ${idx + 1}"
                       placeholder="Álbum (opcional)" value="${this.escape(item.album)}" data-friend-draft-field="album" data-friend-draft-idx="${idx}">
              </div>
            </li>
          `).join('')}
        </ul>

        <details>
          <summary style="cursor:pointer;font-size:12.5px;color:var(--dim)">Ver prévia exata do JSON UTF-8</summary>
          <pre id="friend-export-json-preview" class="mono-box" style="margin-top:8px;max-height:180px;overflow:auto;white-space:pre-wrap">${this.escape(valid ? check.json : JSON.stringify({ format: 'ouvira-selection', version: 1, name: this.exportDraft.name, items: this.exportDraft.items }))}</pre>
        </details>

        <label class="audio-check" for="friend-export-confirm">
          <input type="checkbox" id="friend-export-confirm" ${this.exportDraft.confirmed ? 'checked' : ''}>
          <span>Confirmo que revisei a prévia da fila e desejo exportar apenas estes metadados em <code>.ouvira.json</code> (sem áudio, capas, caminhos, links, chaves ou IDs).</span>
        </label>

        <div class="action-row">
          <button type="button" class="btn btn-primary btn-sm" id="btn-friend-export-download" ${canExport ? '' : 'disabled'}>
            Confirmar e baixar .ouvira.json
          </button>
          ${canShare ? `
            <button type="button" class="btn btn-sm" id="btn-friend-export-share" ${canExport ? '' : 'disabled'}>
              Compartilhar arquivo (Web Share)
            </button>
          ` : ''}
        </div>
      </div>
    `;
  }

  _importPreviewMarkup(plan) {
    const canConfirmApply = Boolean(plan.canApply && this.importState.confirmed === true);
    const authorizedOptions = plan.authorizedTracks.map((track) => ({
      recordingId: track.recordingId,
      label: `${track.title} — ${track.artist || 'Sem artista'} (${millisText(track.durationMs)})`,
    }));

    return `
      <div class="pair-box" style="flex-direction:column;align-items:stretch;gap:12px" id="friend-import-preview">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap">
          <div>
            <strong>Prévia de importação: "${this.escape(plan.name)}"</strong>
            <p class="sync-note">
              ${plan.matchedCount} encontrada(s) · ${plan.ambiguousCount} ambígua(s) · ${plan.missingCount} ausente(s) · ${plan.totalCount} ocorrência(s) (ordem A–B–A preservada)
            </p>
          </div>
          <span class="status-pill ${plan.canApply ? 'ok' : 'warn'}" role="status">
            <span class="dot"></span>
            <span>${plan.canApply ? 'Pronta para confirmar' : 'Fila atual protegida'}</span>
          </span>
        </div>

        ${!plan.canApply ? `
          <div class="banner warn">
            <div>
              <strong>Substituição da fila bloqueada até todas as ocorrências estarem prontas</strong>
              <span>Há ausências ou ambiguidades na biblioteca local autorizada de ${this.escape(this._currentScopeLabel())}. Abra seus arquivos locais ou associe manualmente cada ocorrência pendente abaixo.</span>
            </div>
            <div class="action-row">
              <button type="button" class="btn btn-sm" id="btn-friend-import-open-folder">Abrir pasta</button>
              <button type="button" class="btn btn-sm" id="btn-friend-import-open-files">Abrir arquivos</button>
            </div>
          </div>
        ` : `
          <p class="sync-note">
            Todas as ${plan.totalCount} ocorrência(s) foram identificadas e autorizadas localmente neste perfil. Ao confirmar, a fila atual será preservada em Sessões e retomada.
          </p>
        `}

        <ul class="sync-match-list" aria-label="Prévia de associação das faixas importadas">
          ${plan.entries.map((entry) => {
            const statusTag = entry.status === 'matched'
              ? '<span class="sync-tag ok">Encontrada</span>'
              : entry.status === 'ambiguous'
                ? '<span class="sync-tag warn">Ambígua</span>'
                : '<span class="sync-tag danger">Ausente</span>';

            const candidates = entry.status === 'ambiguous' && entry.candidates.length > 0
              ? entry.candidates.map((cand) => ({
                  recordingId: cand.recordingId,
                  label: `${cand.title} — ${cand.artist || 'Sem artista'} (${millisText(cand.durationMs)})`,
                }))
              : authorizedOptions;

            const showResolver = entry.status !== 'matched' || Boolean(entry.manualSelectedId);
            const resolverHtml = showResolver && candidates.length > 0
              ? `
                <select class="select-input" style="max-width:280px;min-height:34px;font-size:12px"
                        aria-label="Associar faixa local autorizada para ocorrência ${entry.index + 1}"
                        data-friend-resolve-idx="${entry.index}">
                  <option value="">${entry.manualSelectedId ? 'Remover associação manual…' : 'Associar faixa local autorizada…'}</option>
                  ${candidates.map((cand) => `
                    <option value="${this.escape(cand.recordingId)}" ${cand.recordingId === entry.manualSelectedId ? 'selected' : ''}>
                      ${this.escape(cand.label)}
                    </option>
                  `).join('')}
                </select>
              `
              : '';

            return `
              <li class="sync-match-row">
                <div style="min-width:0;flex:1">
                  <div><strong>#${entry.index + 1} ${this.escape(entry.remoteItem.title)}</strong></div>
                  <div style="font-size:12px;color:var(--dim)">
                    Arquivo: ${this.escape(entry.remoteItem.artist || 'Sem artista')} · ${this.escape(entry.remoteItem.album || 'Sem álbum')} · ${millisText(entry.remoteItem.durationMs)}
                  </div>
                  <div style="font-size:12px;color:var(--dim)">
                    ${entry.matchedTrack
                      ? `Local autorizada: ${this.escape(this.app.displayLibraryTrack(entry.matchedTrack).title)} — ${this.escape(this.app.displayLibraryTrack(entry.matchedTrack).artist || 'Sem artista')}`
                      : this.escape(entry.reason)}
                  </div>
                </div>
                <div class="action-row">
                  ${resolverHtml}
                  ${statusTag}
                </div>
              </li>
            `;
          }).join('')}
        </ul>

        ${plan.canApply ? `
          <label class="audio-check" for="friend-import-confirm">
            <input type="checkbox" id="friend-import-confirm" ${this.importState.confirmed ? 'checked' : ''}>
            <span>Confirmo substituir a fila atual por "${this.escape(plan.name)}" no perfil ${this.escape(this._currentScopeLabel())}, preservando a fila anterior para restauração.</span>
          </label>
        ` : ''}

        <div class="action-row">
          <button type="button" class="btn btn-primary btn-sm" id="btn-friend-import-apply" ${canConfirmApply ? '' : 'disabled'}>
            Confirmar e restaurar na fila
          </button>
          <button type="button" class="btn btn-sm" id="btn-friend-import-cancel">Fechar prévia</button>
        </div>
      </div>
    `;
  }

  bind(root) {
    root.querySelector('#btn-friend-prepare-export')?.addEventListener('click', () => {
      this.prepareExportFromCurrentQueue();
      this.app.renderView();
    });

    root.querySelector('#btn-friend-import-pick')?.addEventListener('click', () => {
      this.picker?.click();
    });

    root.querySelector('#btn-friend-restore-previous')?.addEventListener('click', async () => {
      if (!this.lastRestorableSnapshot || this.lastRestorableSnapshot.scopeToken !== this._currentToken()) return;
      const snap = this.app.queue.restoreSnapshot(this.lastRestorableSnapshot.snapshotId);
      if (!snap) return;
      this.lastRestorableSnapshot = null;
      await this.app.loadCurrentTrack({ autoplay: false, startPositionMs: snap.positionMs || 0 });
      this.app.persistCheckpoint(true);
      this.app.renderAll();
      this.app.pushConnectState(true);
      this.app.toast(`Fila anterior "${snap.label}" restaurada.`);
    });

    root.querySelector('#btn-friend-export-reload')?.addEventListener('click', () => {
      this.prepareExportFromCurrentQueue();
      this.app.renderView();
    });

    root.querySelector('#btn-friend-export-cancel')?.addEventListener('click', () => {
      this.exportDraft = null;
      this.app.renderView();
    });

    root.querySelector('#friend-export-name')?.addEventListener('input', (event) => {
      if (!this.exportDraft) return;
      this.exportDraft.name = event.target.value;
      this.exportDraft.confirmed = false;
      this._refreshExportControls(root);
    });

    root.querySelectorAll('[data-friend-draft-field]').forEach((input) => {
      input.addEventListener('input', () => {
        if (!this.exportDraft) return;
        const idx = Number(input.dataset.friendDraftIdx);
        const field = input.dataset.friendDraftField;
        if (this.exportDraft.items[idx] && ['title', 'artist', 'album'].includes(field)) {
          this.exportDraft.items[idx][field] = input.value;
          this.exportDraft.confirmed = false;
          this._refreshExportControls(root);
        }
      });
    });

    root.querySelectorAll('[data-friend-draft-remove]').forEach((btn) => {
      btn.addEventListener('click', () => {
        if (!this.exportDraft) return;
        const idx = Number(btn.dataset.friendDraftRemove);
        this.exportDraft.items.splice(idx, 1);
        this.exportDraft.confirmed = false;
        this.app.renderView();
      });
    });

    root.querySelector('#friend-export-confirm')?.addEventListener('change', (event) => {
      if (!this.exportDraft) return;
      this.exportDraft.confirmed = Boolean(event.target.checked);
      this._refreshExportControls(root);
    });

    root.querySelector('#btn-friend-export-download')?.addEventListener('click', () => {
      this._handleDownloadExport();
    });

    root.querySelector('#btn-friend-export-share')?.addEventListener('click', async () => {
      await this._handleWebShareExport();
    });

    root.querySelector('#btn-friend-import-open-folder')?.addEventListener('click', () => this.app.pickFolder());
    root.querySelector('#btn-friend-import-open-files')?.addEventListener('click', () => this.app.el.filePicker.click());

    root.querySelectorAll('[data-friend-resolve-idx]').forEach((sel) => {
      sel.addEventListener('change', () => {
        if (!this.importState) return;
        const idx = sel.dataset.friendResolveIdx;
        if (sel.value) this.importState.resolutions[idx] = sel.value;
        else delete this.importState.resolutions[idx];
        this.importState.confirmed = false;
        this.app.renderView();
      });
    });

    root.querySelector('#friend-import-confirm')?.addEventListener('change', (event) => {
      if (!this.importState) return;
      this.importState.confirmed = Boolean(event.target.checked);
      const applyBtn = root.querySelector('#btn-friend-import-apply');
      const plan = this._buildImportPlan();
      if (applyBtn) applyBtn.disabled = !(plan?.canApply && this.importState.confirmed);
    });

    root.querySelector('#btn-friend-import-apply')?.addEventListener('click', async () => {
      await this._handleConfirmApplyImport();
    });

    root.querySelector('#btn-friend-import-cancel')?.addEventListener('click', () => {
      this.importState = null;
      this.app.renderView();
    });
  }

  _refreshExportControls(root) {
    if (!this.exportDraft) return;
    const check = this._buildExportValidation();
    const valid = Boolean(check?.ok);
    const canExport = valid && this.exportDraft.confirmed === true;

    const checkbox = root.querySelector('#friend-export-confirm');
    if (checkbox) checkbox.checked = Boolean(this.exportDraft.confirmed);
    const dlBtn = root.querySelector('#btn-friend-export-download');
    if (dlBtn) dlBtn.disabled = !canExport;
    const shareBtn = root.querySelector('#btn-friend-export-share');
    if (shareBtn) shareBtn.disabled = !canExport;

    const statusPill = root.querySelector('#friend-export-status');
    const statusText = root.querySelector('#friend-export-status-text');
    if (statusPill && statusText) {
      statusPill.className = `status-pill ${valid ? 'ok' : 'warn'}`;
      statusText.textContent = valid
        ? `${check.document.items.length} faixa(s) · ${check.byteLength} B / ${FRIEND_SELECTION_MAX_BYTES} B`
        : 'Revisão necessária';
    }

    const errBox = root.querySelector('#friend-export-errors');
    if (errBox) {
      errBox.hidden = check.errors.length === 0;
      errBox.innerHTML = check.errors.slice(0, 4).map((err) => `<div>${this.escape(err)}</div>`).join('');
    }

    const previewPre = root.querySelector('#friend-export-json-preview');
    if (previewPre) {
      previewPre.textContent = valid
        ? check.json
        : JSON.stringify({ format: 'ouvira-selection', version: 1, name: this.exportDraft.name, items: this.exportDraft.items });
    }
  }

  _exportConfirmedPayload() {
    if (!this.exportDraft || this.exportDraft.scopeToken !== this._currentToken()) {
      this.resetForScopeChange();
      return { ok: false, errors: ['A conta ou o perfil mudou. Prepare a prévia novamente.'] };
    }
    return serializeFriendSelection(
      { name: this.exportDraft.name, items: this.exportDraft.items },
      { confirmed: this.exportDraft.confirmed === true },
    );
  }

  _handleDownloadExport() {
    const exported = this._exportConfirmedPayload();
    if (!exported.ok) {
      this.errorMessage = exported.errors[0] || 'Não foi possível exportar a seleção.';
      this.app.toast(this.errorMessage);
      this.app.renderView();
      return;
    }

    const blob = new Blob([exported.bytes], { type: exported.mimeType });
    const url = URL.createObjectURL(blob);
    try {
      const link = document.createElement('a');
      link.href = url;
      link.download = exported.fileName;
      document.body.appendChild(link);
      link.click();
      link.remove();
    } finally {
      URL.revokeObjectURL(url);
    }

    this.errorMessage = '';
    this.statusMessage = `Arquivo "${exported.fileName}" exportado (${exported.byteLength} bytes, ${exported.document.items.length} faixa(s)).`;
    this.app.toast(this.statusMessage);
    this.app.renderView();
  }

  async _handleWebShareExport() {
    const exported = this._exportConfirmedPayload();
    if (!exported.ok) {
      this.errorMessage = exported.errors[0] || 'Não foi possível compartilhar a seleção.';
      this.app.toast(this.errorMessage);
      this.app.renderView();
      return;
    }

    const res = await shareFriendSelectionFile(exported);
    if (res.ok) {
      this.errorMessage = '';
      this.statusMessage = res.message;
    } else if (res.cancelled) {
      this.statusMessage = res.message;
    } else {
      this.errorMessage = res.message;
    }
    this.app.toast(res.message);
    this.app.renderView();
  }

  async _handleConfirmApplyImport() {
    if (!this.importState) return;
    const expectedToken = this.importState.scopeToken;
    const currentPos = this.app.audio.currentUrl ? this.app.audio.positionMs : this.app.queue.positionMs;

    const applied = applyConfirmedFriendSelection({
      queueEngine: this.app.queue,
      selectionDoc: this.importState.document,
      localLibrary: this.app.library,
      resolutions: this.importState.resolutions,
      confirmed: this.importState.confirmed === true,
      expectedScopeToken: expectedToken,
      getCurrentScopeToken: () => this._currentToken(),
      trackToQueueItem: (track) => this.app.trackToQueueItem(track),
      isTrackAuthorized: (track) => this.app.isLibraryTrack(track),
      displayTrack: (track) => this.app.displayLibraryTrack(track),
      currentPositionMs: currentPos,
    });

    if (!applied.ok) {
      this.errorMessage = applied.message || 'Não foi possível restaurar esta seleção.';
      this.app.toast(this.errorMessage);
      if (applied.code === 'SCOPE_CHANGED') this.resetForScopeChange();
      this.app.renderView();
      return;
    }

    this.lastRestorableSnapshot = applied.previousSnapshotId
      ? {
          snapshotId: applied.previousSnapshotId,
          label: `Antes de "${applied.name}"`,
          scopeToken: expectedToken,
        }
      : null;
    this.importState = null;
    this.errorMessage = '';
    this.statusMessage = `Seleção "${applied.name}" restaurada na fila (${applied.appliedCount} ocorrência(s)). A fila anterior foi preservada.`;

    await this.app.loadCurrentTrack({ autoplay: false, startPositionMs: 0 });
    this.app.persistCheckpoint(true);
    this.app.renderAll();
    this.app.pushConnectState(true);
    this.app.toast(this.statusMessage);
  }
}
