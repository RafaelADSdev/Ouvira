/**
 * Catálogo puro de navegação agrupada, busca localizável de seções,
 * movimentação por teclado e estados vazios acionáveis do Ouvira Web 0.9.0.
 * Zero rede e zero persistência direta; compatível com Browser ESM e Node tests.
 */

import { folded } from './logic.mjs';

export const NAV_GROUPS = Object.freeze([
  Object.freeze({
    id: 'biblioteca',
    label: 'Biblioteca',
    description: 'Músicas locais, álbuns, artistas, pastas, favoritas e backup portátil',
    items: Object.freeze([
      Object.freeze({
        id: 'songs',
        label: 'Músicas',
        badgeId: 'badge-songs',
        keywords: ['faixas', 'biblioteca', 'tocar', 'todas', 'arquivos', 'locais'],
      }),
      Object.freeze({
        id: 'albums',
        label: 'Álbuns',
        badgeId: 'badge-albums',
        keywords: ['discos', 'capas', 'colecao'],
      }),
      Object.freeze({
        id: 'artists',
        label: 'Artistas',
        badgeId: 'badge-artists',
        keywords: ['cantores', 'bandas', 'interpretes'],
      }),
      Object.freeze({
        id: 'folders',
        label: 'Pastas',
        badgeId: 'badge-folders',
        keywords: ['diretorios', 'drive', 'dropbox', 'onedrive', 'nas', 'hibrido', 'seletor'],
      }),
      Object.freeze({
        id: 'favorites',
        label: 'Favoritas',
        badgeId: 'badge-favorites',
        keywords: ['curtidas', 'coracao', 'preferidas'],
      }),
      Object.freeze({
        id: 'library',
        label: 'Central de biblioteca',
        badgeId: null,
        keywords: ['backup', 'duplicatas', 'editar', 'metadados', 'capa', 'portatil'],
      }),
    ]),
  }),
  Object.freeze({
    id: 'reproducao',
    label: 'Reprodução e descoberta',
    description: 'Filas nomeadas, áudio, equalizador, sessões, DJ e Minha escuta',
    items: Object.freeze([
      Object.freeze({
        id: 'queue',
        label: 'Filas de reprodução',
        badgeId: 'badge-queue',
        keywords: ['fila', 'nomeadas', 'sequencia', 'a seguir', 'reordenar'],
      }),
      Object.freeze({
        id: 'audio',
        label: 'Central de áudio',
        badgeId: null,
        keywords: ['equalizador', 'eq', 'volume uniforme', 'saida', 'fone', 'carro', 'remote playback', 'receptor'],
      }),
      Object.freeze({
        id: 'sessions',
        label: 'Sessões e retomada',
        badgeId: 'badge-sessions',
        keywords: ['checkpoint', 'retomar', 'historico', 'snapshot', 'restaurar'],
      }),
      Object.freeze({
        id: 'dj',
        label: 'Ouvira DJ',
        badgeId: null,
        keywords: ['radio', 'mix', 'redescobertas', 'regras', 'recomendacoes'],
      }),
      Object.freeze({
        id: 'listening',
        label: 'Minha escuta',
        badgeId: 'badge-listening',
        keywords: ['replay', 'estatisticas', 'tempo', 'resumo', 'opt-in'],
      }),
    ]),
  }),
  Object.freeze({
    id: 'ferramentas',
    label: 'Offline e ferramentas',
    description: 'Downloads no navegador, importação de playlists e reconhecimento local',
    items: Object.freeze([
      Object.freeze({
        id: 'downloads',
        label: 'Downloads e Modo Viagem',
        badgeId: 'badge-downloads',
        keywords: ['offline', 'viagem', 'indexeddb', 'cota', 'sempre offline', 'copias'],
      }),
      Object.freeze({
        id: 'integrations',
        label: 'Integrações',
        badgeId: 'badge-integrations',
        keywords: ['spotify', 'youtube', 'takeout', 'csv', 'm3u', 'm3u8', 'importar', 'exportar', 'playlists'],
      }),
      Object.freeze({
        id: 'recognition',
        label: 'Reconhecimento e busca',
        badgeId: 'badge-recognition',
        keywords: ['microfone', 'identificar', 'acustico', 'trecho', 'musicbrainz', 'busca oficial', 'shazam'],
      }),
    ]),
  }),
  Object.freeze({
    id: 'conectividade',
    label: 'Conectividade e conta',
    description: 'Controle remoto, pareamento local, conta, perfis e compartilhamento',
    items: Object.freeze([
      Object.freeze({
        id: 'connect',
        label: 'Ouvira Connect',
        badgeId: 'badge-connect',
        keywords: ['remoto', 'parear', 'qr', 'lan', 'windows', 'android', 'transferir'],
      }),
      Object.freeze({
        id: 'sync',
        label: 'Conta e sincronização',
        badgeId: 'badge-sync',
        keywords: ['login', 'perfil', 'perfis', 'visitante', 'nuvem', 'pkce', 'diagnostico'],
      }),
      Object.freeze({
        id: 'groups',
        label: 'Grupos e compartilhamento',
        badgeId: 'badge-groups',
        keywords: ['amigos', 'selecao', 'compartilhar', 'ouvira.json', 'organizacao'],
      }),
    ]),
  }),
]);

export const MOBILE_QUICK_VIEWS = Object.freeze(['songs', 'queue', 'downloads', 'connect']);

const NAV_LOOKUP = new Map();
for (const group of NAV_GROUPS) {
  for (const item of group.items) {
    NAV_LOOKUP.set(item.id, Object.freeze({ group, item }));
  }
}

export function findNavItem(viewId) {
  return NAV_LOOKUP.get(String(viewId || '')) || null;
}

export function allNavIds() {
  return [...NAV_LOOKUP.keys()];
}

/**
 * Filtra os grupos de navegação sem acentos por título da seção, nome do grupo ou palavras-chave.
 */
export function filterNavGroups(query, groups = NAV_GROUPS) {
  const raw = String(query ?? '');
  const normalized = folded(raw);
  if (!normalized) {
    let totalMatches = 0;
    const mapped = groups.map((group) => {
      totalMatches += group.items.length;
      return { group, items: group.items };
    });
    return { query: raw, normalized, totalMatches, groups: mapped };
  }

  const terms = normalized.split(/\s+/).filter(Boolean);
  let totalMatches = 0;
  const matchedGroups = [];

  for (const group of groups) {
    const groupTitleHay = folded(group.label);
    const items = group.items.filter((item) => {
      const itemHay = folded(`${item.label} ${groupTitleHay} ${(item.keywords || []).join(' ')}`);
      return terms.every((term) => itemHay.includes(term));
    });
    if (items.length > 0) {
      totalMatches += items.length;
      matchedGroups.push({ group, items });
    }
  }

  return { query: raw, normalized, totalMatches, groups: matchedGroups };
}

/**
 * Calcula o próximo índice focado em uma lista linear de botões de navegação visíveis.
 * Retorna -1 quando a tecla não é de movimentação ou não há itens visíveis.
 */
export function nextNavFocusIndex(currentIndex, key, total) {
  const count = Number(total) || 0;
  if (count <= 0) return -1;
  const idx = Number.isInteger(currentIndex) ? currentIndex : -1;
  if (key === 'Home') return 0;
  if (key === 'End') return count - 1;
  if (key === 'ArrowDown') return idx < 0 ? 0 : (idx + 1) % count;
  if (key === 'ArrowUp') return idx <= 0 ? count - 1 : idx - 1;
  return -1;
}

/**
 * Gera estados vazios claros, legíveis e acionáveis em pt-BR diferenciando:
 * - busca sem resultados (oferece limpar busca)
 * - biblioteca vazia (oferece abrir arquivos, pasta ou gerar faixas de teste)
 * - favoritas ou fila vazias quando já há músicas carregadas (oferece ir para Músicas)
 */
export function describeEmptyState(kind, {
  query = '',
  libraryCount = 0,
  groupLabel = '',
  sectionTitle = '',
} = {}) {
  const trimmedQuery = String(query ?? '').trim();
  const hasSearch = trimmedQuery.length > 0;
  const hasLibrary = Number(libraryCount) > 0;

  if (kind === 'nav-filter') {
    return {
      kind: 'nav-filter',
      title: 'Nenhuma seção encontrada',
      body: `Nenhuma seção corresponde a "${trimmedQuery}". Tente buscar por biblioteca, fila, equalizador, downloads ou Connect.`,
      actions: [
        { id: 'clear-nav-filter', label: 'Limpar filtro de seções', primary: true },
      ],
    };
  }

  if (kind === 'favorites') {
    if (hasSearch) {
      return {
        kind: 'search-empty',
        title: 'Nenhuma favorita encontrada para esta busca',
        body: `Não encontramos músicas favoritas com "${trimmedQuery}". A busca ignora acentos em título, artista, álbum e pasta.`,
        actions: [
          { id: 'clear-search', label: 'Limpar busca', primary: true },
          { id: 'go-songs', label: 'Ver todas as músicas', primary: false },
        ],
      };
    }
    if (hasLibrary) {
      return {
        kind: 'favorites-empty',
        title: 'Nenhuma música favorita ainda',
        body: 'Toque no ícone de coração em qualquer faixa da biblioteca ou do reprodutor para reunir suas preferidas neste perfil.',
        actions: [
          { id: 'go-songs', label: 'Explorar músicas carregadas', primary: true },
        ],
      };
    }
  }

  if (kind === 'group-tracks') {
    if (hasSearch) {
      return {
        kind: 'search-empty',
        title: `Nenhuma faixa encontrada em ${groupLabel || 'esta seleção'}`,
        body: `Nenhuma música corresponde a "${trimmedQuery}" dentro desta categoria.`,
        actions: [
          { id: 'clear-search', label: 'Limpar busca', primary: true },
        ],
      };
    }
  }

  if (kind === 'albums' || kind === 'artists' || kind === 'folders') {
    const label = sectionTitle || (kind === 'albums' ? 'Álbuns' : kind === 'artists' ? 'Artistas' : 'Pastas');
    if (hasSearch && hasLibrary) {
      return {
        kind: 'search-empty',
        title: `Nenhum resultado em ${label}`,
        body: `Nenhum item em ${label.toLowerCase()} corresponde a "${trimmedQuery}". Limpe a busca para ver toda a biblioteca.`,
        actions: [
          { id: 'clear-search', label: 'Limpar busca', primary: true },
        ],
      };
    }
    return {
      kind: 'group-empty',
      title: `Nenhum item em ${label}`,
      body: 'Adicione arquivos ou pastas locais, de nuvem sincronizada (Google Drive, Dropbox, OneDrive) ou NAS para organizar sua biblioteca.',
      actions: [
        { id: 'folder', label: 'Abrir pasta', primary: true },
        { id: 'files', label: 'Selecionar arquivos', primary: false },
        { id: 'demo', label: 'Gerar faixas de teste (local)', primary: false },
      ],
    };
  }

  if (kind === 'queue') {
    if (hasLibrary) {
      return {
        kind: 'queue-empty',
        title: 'Fila de reprodução vazia',
        body: 'Escolha uma música na biblioteca ou use "+ Fila" para montar uma sequência (inclusive com repetições intencionais A, B, A).',
        actions: [
          { id: 'go-songs', label: 'Ir para Músicas', primary: true },
        ],
      };
    }
    return {
      kind: 'queue-empty-no-library',
      title: 'Fila vazia',
      body: 'Clique em qualquer música da biblioteca ou use "+ Fila" para montar uma sequência (inclusive com repetições intencionais). Comece carregando arquivos locais ou gerando faixas de teste.',
      actions: [
        { id: 'files', label: 'Selecionar arquivos', primary: true },
        { id: 'demo', label: 'Gerar faixas de teste (local)', primary: false },
      ],
    };
  }

  if (hasSearch && hasLibrary) {
    return {
      kind: 'search-empty',
      title: 'Nenhuma música encontrada para esta busca',
      body: `Não encontramos faixas para "${trimmedQuery}". A busca ignora acentos e verifica título, artista, álbum e pasta.`,
      actions: [
        { id: 'clear-search', label: 'Limpar busca', primary: true },
      ],
    };
  }

  return {
    kind: 'library-empty',
    title: kind === 'favorites' ? 'Nenhuma música favorita ainda' : 'Sua biblioteca local está pronta',
    body: 'Selecione arquivos locais ou pastas sincronizadas (Google Drive, Dropbox, OneDrive e NAS pelo seletor do SO), arraste para esta janela ou gere faixas de teste sintetizadas localmente (zero áudio de terceiros, sem upload silencioso).',
    actions: [
      { id: 'files', label: 'Selecionar arquivos', primary: true },
      { id: 'folder', label: 'Abrir pasta', primary: false },
      { id: 'demo', label: 'Gerar faixas de teste (local)', primary: false },
    ],
  };
}
