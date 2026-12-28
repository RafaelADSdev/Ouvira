export class NamedQueueView {
  constructor(app, escape) {
    this.app = app;
    this.store = app.namedQueues;
    this.escape = escape;
    this.dialog = document.getElementById('named-queue-dialog');
    this.form = this.dialog.querySelector('form');
    this.title = this.dialog.querySelector('h2');
    this.message = this.dialog.querySelector('p');
    this.name = this.dialog.querySelector('input');
    this.field = this.dialog.querySelector('.audio-field');
    this.error = this.dialog.querySelector('[role="alert"]');
    this.submit = this.dialog.querySelector('[type="submit"]');
    this.dialog.querySelector('[data-cancel]').addEventListener('click', () => this.close());
    this.dialog.addEventListener('cancel', (event) => {
      if (this.busy) event.preventDefault();
    });
    this.dialog.addEventListener('close', () => {
      this.request = null;
      if (this.opener?.isConnected) this.opener.focus();
      else if (this.app.activeView === 'queue') this.app.el.viewTitle.focus();
    });
    this.form.addEventListener('submit', (event) => {
      event.preventDefault();
      if (this.request) void this.submitAction(this.request);
    });
  }

  markup() {
    const { queues } = this.store.read();
    const dj = this.app.queue.temporaryPlayback;
    const createDisabled = dj || this.busy ? 'disabled' : '';
    return `
      <section class="panel named-queues" aria-labelledby="named-queues-title">
        <div class="named-queue-head">
          <h2 id="named-queues-title">Filas nomeadas</h2>
          <button type="button" class="btn btn-primary" data-queue-create ${createDisabled}>Nova fila</button>
        </div>
        <p class="sync-note">${this.escape(this.store.scope.label)} · Salvas neste navegador. Ao trocar, o Ouvira guarda a fila atual e abre a escolhida em pausa, na posição salva.</p>
        <p class="sync-note">Reabra os arquivos locais ou mantenha cópias em Downloads para usar a fila após fechar a aba. Filas em modo somente offline exigem essas cópias.</p>
        ${dj ? '<p class="sync-note">Volte à fila anterior para gerenciar as filas nomeadas.</p>' : ''}
        ${this.busy ? '<p class="sync-note" role="status">Verificando a disponibilidade da fila escolhida…</p>' : ''}
        <ul class="named-queue-list">
          ${queues.map((row) => {
            const current = row.id === this.store.activeId;
            const count = current && !dj ? this.app.queue.queue.length : row.checkpoint?.queue?.length ?? 0;
            const id = this.escape(row.id);
            const name = this.escape(row.name);
            return `
              <li class="named-queue-row">
                <div>
                  <strong>${name}</strong>
                  <p class="sync-note">${current ? 'Em uso · ' : ''}${count} ${count === 1 ? 'faixa' : 'faixas'}${(current && !dj ? this.app.queue.offlineOnly : row.checkpoint?.offlineOnly) ? ' · Somente offline' : ''}</p>
                </div>
                <div class="action-row">
                  ${current ? '' : `<button type="button" class="btn btn-sm" data-queue-switch="${id}" aria-label="Trocar para ${name}" ${createDisabled}>Trocar</button>`}
                  <button type="button" class="btn btn-sm" data-queue-rename="${id}" aria-label="Renomear ${name}" ${createDisabled}>Renomear</button>
                  <button type="button" class="btn btn-sm btn-danger" data-queue-delete="${id}" aria-label="Excluir ${name}" ${this.busy || dj || queues.length < 2 ? 'disabled' : ''}>Excluir</button>
                </div>
              </li>`;
          }).join('')}
        </ul>
      </section>`;
  }

  bind(root) {
    const token = this.store.token;
    const { queues } = this.store.read();
    root.querySelector('[data-queue-create]')?.addEventListener('click', (event) => {
      this.open({ action: 'create', token }, event.currentTarget);
    });
    for (const [action, attr] of [['rename', 'data-queue-rename'], ['delete', 'data-queue-delete']]) {
      root.querySelectorAll(`[${attr}]`).forEach((button) => {
        button.addEventListener('click', () => {
          const row = queues.find(({ id }) => id === button.getAttribute(attr));
          if (row) this.open({ action, token, row }, button);
        });
      });
    }
    root.querySelectorAll('[data-queue-switch]').forEach((button) => {
      button.addEventListener('click', async () => {
        if (this.busy) return;
        try {
          await this.switch(this.store.prepare(token, { id: button.dataset.queueSwitch }));
          if (token === this.store.token) this.app.el.viewTitle.focus();
        } catch (error) {
          this.app.toast(error.message);
          if (this.app.activeView === 'queue') this.app.el.viewTitle.focus();
        }
      });
    });
  }

  open(request, opener) {
    if (this.busy || this.dialog.open || request.token !== this.store.token) return;
    const { action, row } = request;
    const deleting = action === 'delete';
    this.request = request;
    this.opener = opener;
    this.title.textContent = { create: 'Nova fila', rename: 'Renomear fila', delete: 'Excluir fila' }[action];
    this.message.textContent = deleting
      ? `Excluir “${row.name}” de ${this.store.scope.label}? Os arquivos de áudio permanecem disponíveis.`
      : action === 'create' ? 'A nova fila começa vazia. A fila atual será salva.' : '';
    this.field.hidden = deleting;
    this.name.disabled = deleting;
    this.name.value = deleting ? '' : row?.name ?? '';
    this.error.textContent = '';
    this.submit.textContent = deleting ? 'Excluir fila' : 'Salvar fila';
    this.dialog.showModal();
    if (deleting) this.dialog.querySelector('[data-cancel]').focus();
    else this.name.focus();
  }

  close() {
    this.request = null;
    if (this.dialog.open) this.dialog.close();
  }

  async switch(plan) {
    this.busy = true;
    this.app.renderView();
    try {
      await this.app.switchNamedQueue(plan);
    } finally {
      this.busy = false;
      if (this.app.activeView === 'queue') this.app.renderView();
    }
  }

  async submitAction(request) {
    if (this.busy || this.app.queue.temporaryPlayback) return;
    const { action, token, row } = request;
    const cancel = this.dialog.querySelector('[data-cancel]');
    this.submit.disabled = true;
    cancel.disabled = true;
    this.error.textContent = '';
    try {
      if (action === 'rename') this.store.rename(token, row.id, this.name.value);
      else if (action === 'create') await this.switch(this.store.prepare(token, { createName: this.name.value }));
      else if (row.id === this.store.activeId) {
        const other = this.store.read().queues.find(({ id }) => id !== row.id);
        await this.switch(this.store.prepare(token, { id: other?.id, deleteId: row.id }));
      } else {
        this.store.remove(token, row.id);
      }
      if (this.request === request) {
        this.close();
        this.app.renderView();
      }
    } catch (error) {
      if (this.request === request) this.error.textContent = error.message;
    } finally {
      this.submit.disabled = false;
      cancel.disabled = false;
    }
  }
}
