namespace Ouvira.Windows.Core;

public sealed record NavigationGroup(string Id, string Label, IReadOnlyList<NavigationItem> Items);

public sealed record NavigationItem(
    string SectionId,
    string GroupId,
    string Label,
    string CompactLabel,
    string ShortcutLabel,
    string? ShortcutKey,
    string HeaderTitle,
    string HeaderSubtitle);

/// <summary>
/// Catálogo único de navegação agrupada, rótulos compactos e atalhos do Ouvira Windows.
/// </summary>
public static class NavigationCatalog
{
    public static readonly IReadOnlyList<NavigationGroup> Groups =
    [
        new("library", "Biblioteca",
        [
            new("songs", "library", "Músicas", "Músicas", "Ctrl+1", "D1", "Músicas", "Biblioteca local independente · arraste arquivos ou pastas para cá"),
            new("favorites", "library", "Favoritas", "Favoritas", "Ctrl+2", "D2", "Favoritas", "Faixas marcadas neste perfil"),
            new("library-center", "library", "Central de biblioteca", "Biblioteca", "Ctrl+3", "D3", "Central de biblioteca", "Gerencie as faixas e leve sua biblioteca para outro dispositivo"),
            new("sources", "library", "Fontes e nuvem", "Fontes", string.Empty, null, "Fontes e nuvem", "Pastas sincronizadas do Windows e unidades de rede locais"),
            new("downloads", "library", "Downloads e viagem", "Downloads", "Ctrl+4", "D4", "Downloads e Modo Viagem", "Cópias offline gerenciadas localmente por perfil"),
        ]),
        new("discover", "Descoberta",
        [
            new("dj", "discover", "Ouvira DJ", "DJ", "Ctrl+5", "D5", "Ouvira DJ", "Sugestões da sua biblioteca local"),
            new("smart", "discover", "Playlists por regras", "Regras", "Ctrl+6", "D6", "Playlists por regras", "Listas que acompanham sua biblioteca"),
            new("replay", "discover", "Estatísticas / Replay", "Replay", "Ctrl+7", "D7", "Estatísticas / Replay", "Tempo real de escuta com privacidade opt-in por perfil"),
            new("recognition", "discover", "Reconhecimento e serviços", "Reconhec.", string.Empty, null, "Reconhecimento e serviços", "Reconhecimento local por sinal, sugestões de metadados e links oficiais"),
        ]),
        new("playback", "Reprodução",
        [
            new("queue", "playback", "Fila atual", "Fila", "Ctrl+8", "D8", "Fila atual", "Gerencie ocorrências e ordem da reprodução (A, B, A)"),
            new("sessions", "playback", "Sessões e retomada", "Sessões", string.Empty, null, "Sessões e retomada", "Retomada automática e sessões salvas neste perfil"),
            new("audio-queues", "playback", "Áudio e filas", "Áudio/Filas", "Ctrl+9", "D9", "Áudio e filas", "Ajuste o som e retome suas filas locais"),
        ]),
        new("connections", "Conexões",
        [
            new("integrations", "connections", "Integrações e busca", "Integrações", string.Empty, null, "Integrações e busca", "Importe playlists locais e busque sem acentos"),
            new("connect", "connections", "Ouvira Connect", "Connect", string.Empty, null, "Ouvira Connect", "Controle remoto local restrito a 127.0.0.1"),
            new("connectivity", "connections", "Conectividade", "Rede/Amigos", string.Empty, null, "Conectividade", "Compartilhe arquivos na rede local (HTTPS) ou troque seleções com amigos"),
            new("sync", "connections", "Conta e sincronização", "Conta/Sync", "Ctrl+0", "D0", "Conta e sincronização", "Sincronização opcional e grupos compartilhados"),
        ]),
    ];

    public static readonly IReadOnlyList<NavigationItem> AllItems = Groups.SelectMany(g => g.Items).ToArray();

    private static readonly Dictionary<string, NavigationItem> BySection =
        AllItems.ToDictionary(i => i.SectionId, StringComparer.Ordinal);

    private static readonly Dictionary<string, NavigationItem> ByCtrlShortcutKey =
        AllItems.Where(i => !string.IsNullOrEmpty(i.ShortcutKey))
            .ToDictionary(i => i.ShortcutKey!, StringComparer.OrdinalIgnoreCase);

    public static NavigationItem? FindBySection(string? sectionId) =>
        sectionId is not null && BySection.TryGetValue(sectionId, out var item) ? item : null;

    public static NavigationItem? FindByCtrlKey(string? keyName) =>
        keyName is not null && ByCtrlShortcutKey.TryGetValue(keyName, out var item) ? item : null;

    public static string? FindGroupId(string? sectionId) => FindBySection(sectionId)?.GroupId;

    public static string FormatShortcutGuide()
    {
        var lines = new List<string>
        {
            "Atalhos de navegação (grupos):",
        };
        foreach (var item in AllItems.Where(i => !string.IsNullOrEmpty(i.ShortcutLabel)))
        {
            lines.Add($"  {item.ShortcutLabel,-8} {item.Label}");
        }
        lines.Add(string.Empty);
        lines.Add("Atalhos gerais e foco por teclado:");
        lines.Add("  Ctrl+F           Buscar na biblioteca");
        lines.Add("  F6 / Shift+F6    Alternar foco (Menu · Conteúdo · Agora tocando)");
        lines.Add("  Ctrl+Espaço      Tocar / Pausar");
        lines.Add("  Alt+← / Alt+→    Faixa anterior / Próxima");
        lines.Add("  Enter (listas)   Tocar item selecionado");
        lines.Add("  Esc              Limpar busca ativa / cancelar captura");
        lines.Add("  F1 / Ctrl+/      Exibir este guia");
        return string.Join(Environment.NewLine, lines);
    }
}

/// <summary>
/// Índice de busca em memória sem acentos com invalidação automática por faixa.
/// Evita recomputar Normalização Unicode (FormD/FormC) para toda a biblioteca a cada tecla digitada.
/// </summary>
public sealed class LibrarySearchIndex
{
    private sealed record CachedEntry(
        string Title,
        string Artist,
        string Album,
        string OriginalTitle,
        string Folder,
        string SourceKind,
        string FoldedHaystack,
        string FoldedTitleOnly);

    private readonly Dictionary<string, CachedEntry> _cache = new(StringComparer.Ordinal);
    private readonly List<string> _staleKeys = [];

    public int CachedKeyCount => _cache.Count;

    /// <summary>
    /// Número total de vezes em que o texto normalizado de uma faixa precisou ser recalculado.
    /// Útil para diagnósticos e regressões de desempenho.
    /// </summary>
    public long RecomputedCount { get; private set; }

    public void Clear()
    {
        _cache.Clear();
        _staleKeys.Clear();
    }

    public static string[] TokenizeQuery(string? query)
    {
        var folded = TextLogic.Folded(query);
        return folded.Length == 0
            ? []
            : folded.Split(' ', StringSplitOptions.RemoveEmptyEntries);
    }

    public string GetOrBuildKey(LocalTrack track, bool includeOriginalTitle = true)
    {
        var title = track.Title;
        var artist = track.Artist;
        var album = track.Album;
        var origTitle = track.OriginalMetadata.Title;
        var folder = track.Folder;
        var sourceKind = track.SourceKind;

        if (_cache.TryGetValue(track.RecordingId, out var existing) &&
            string.Equals(existing.Title, title, StringComparison.Ordinal) &&
            string.Equals(existing.Artist, artist, StringComparison.Ordinal) &&
            string.Equals(existing.Album, album, StringComparison.Ordinal) &&
            string.Equals(existing.OriginalTitle, origTitle, StringComparison.Ordinal) &&
            string.Equals(existing.Folder, folder, StringComparison.Ordinal) &&
            string.Equals(existing.SourceKind, sourceKind, StringComparison.Ordinal))
        {
            return includeOriginalTitle ? existing.FoldedHaystack : existing.FoldedTitleOnly;
        }

        var sourceLabel = StorageSourceKind.ShortLabel(sourceKind);
        var coreFolded = TextLogic.Folded($"{title} {artist} {album} {folder} {sourceLabel}");
        var fullFolded = string.Equals(origTitle, title, StringComparison.Ordinal)
            ? coreFolded
            : $"{coreFolded} {TextLogic.Folded(origTitle)}";

        _cache[track.RecordingId] = new CachedEntry(title, artist, album, origTitle, folder, sourceKind, fullFolded, coreFolded);
        RecomputedCount++;
        return includeOriginalTitle ? fullFolded : coreFolded;
    }

    public List<LocalTrack> Filter(
        IReadOnlyList<LocalTrack> tracks,
        string? query,
        Func<LocalTrack, bool>? predicate = null,
        int maxResults = int.MaxValue,
        bool includeOriginalTitle = true)
    {
        var tokens = TokenizeQuery(query);
        var results = new List<LocalTrack>(Math.Min(tracks.Count, maxResults == int.MaxValue ? 64 : maxResults));

        if (tokens.Length == 0)
        {
            for (var i = 0; i < tracks.Count; i++)
            {
                var track = tracks[i];
                if (predicate is not null && !predicate(track)) continue;
                results.Add(track);
                if (results.Count >= maxResults) break;
            }
            return results;
        }

        for (var i = 0; i < tracks.Count; i++)
        {
            var track = tracks[i];
            if (predicate is not null && !predicate(track)) continue;
            var haystack = GetOrBuildKey(track, includeOriginalTitle);
            if (!MatchesAllTokens(haystack, tokens)) continue;
            results.Add(track);
            if (results.Count >= maxResults) break;
        }
        return results;
    }

    public void Prune(IReadOnlySet<string> activeRecordingIds)
    {
        _staleKeys.Clear();
        foreach (var key in _cache.Keys)
        {
            if (!activeRecordingIds.Contains(key)) _staleKeys.Add(key);
        }
        foreach (var key in _staleKeys) _cache.Remove(key);
        _staleKeys.Clear();
    }

    public static bool MatchesAllTokens(string haystack, IReadOnlyList<string> tokens)
    {
        for (var i = 0; i < tokens.Count; i++)
        {
            if (!haystack.Contains(tokens[i], StringComparison.Ordinal)) return false;
        }
        return true;
    }
}

/// <summary>
/// Controla transições de escopo (visitante / conta / perfil) evitando reentrância,
/// perda de troca pendente durante transições e reutilização de gerações antigas.
/// </summary>
public sealed class ScopeTransitionState
{
    private string _currentScopeKey;
    private string? _pendingScopeKey;
    private int _generation;
    private bool _isTransitioning;

    public ScopeTransitionState(string initialScopeKey)
    {
        _currentScopeKey = initialScopeKey ?? string.Empty;
    }

    public string CurrentScopeKey => _currentScopeKey;
    public int Generation => _generation;
    public bool IsTransitioning => _isTransitioning;
    public bool HasPendingTransition => _pendingScopeKey is not null;

    public bool IsStale(string scopeKey, int generation) =>
        generation != _generation || !string.Equals(scopeKey, _currentScopeKey, StringComparison.Ordinal);

    /// <summary>
    /// Inicia uma transição somente quando o escopo realmente mudou e nenhuma outra está ativa.
    /// Se uma transição já estiver em andamento, guarda o último escopo solicitado para convergência posterior.
    /// </summary>
    public bool TryBegin(string nextScopeKey, out int targetGeneration)
    {
        nextScopeKey ??= string.Empty;
        if (_isTransitioning)
        {
            if (!string.Equals(nextScopeKey, _currentScopeKey, StringComparison.Ordinal))
            {
                _pendingScopeKey = nextScopeKey;
            }
            targetGeneration = _generation;
            return false;
        }

        if (string.Equals(nextScopeKey, _currentScopeKey, StringComparison.Ordinal))
        {
            targetGeneration = _generation;
            return false;
        }

        _isTransitioning = true;
        _pendingScopeKey = null;
        _generation++;
        targetGeneration = _generation;
        return true;
    }

    /// <summary>
    /// Conclui a transição atual e devolve o escopo pendente, se alguma troca ocorreu durante a execução.
    /// </summary>
    public string? Complete(string committedScopeKey)
    {
        _currentScopeKey = committedScopeKey ?? _currentScopeKey;
        _isTransitioning = false;
        var pending = _pendingScopeKey;
        _pendingScopeKey = null;
        return string.Equals(pending, _currentScopeKey, StringComparison.Ordinal) ? null : pending;
    }

    /// <summary>
    /// Libera o bloqueio em caso de falha preservando o último escopo confirmado.
    /// </summary>
    public string? Abort()
    {
        _isTransitioning = false;
        var pending = _pendingScopeKey;
        _pendingScopeKey = null;
        return string.Equals(pending, _currentScopeKey, StringComparison.Ordinal) ? null : pending;
    }
}
