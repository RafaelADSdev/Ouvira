using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using Ouvira.Windows.Core;

namespace Ouvira.Windows;

public partial class MainWindow
{
    private readonly HashSet<string> _collapsedNavGroups = new(StringComparer.Ordinal);
    private readonly DispatcherTimer _searchDebounceTimer = new() { Interval = TimeSpan.FromMilliseconds(90) };
    private readonly LibrarySearchIndex _librarySearchIndex = new();
    private bool _sidebarUserHidden;
    private bool _rightPanelUserHidden;
    private bool _isCompactNav;

    private void InitializeNavigationAndSearch()
    {
        _searchDebounceTimer.Tick += (_, _) =>
        {
            _searchDebounceTimer.Stop();
            RefreshLibraryUi();
        };
        UpdateNavButtonStyles(_activeSection);
        ApplyResponsiveLayout(ActualWidth > 0 ? ActualWidth : Width);
    }

    private Button[] AllNavButtons() =>
    [
        NavSongs, NavFavorites, NavLibraryCenter, NavSources, NavDownloads,
        NavDj, NavSmart, NavReplay, NavRecognition,
        NavQueue, NavSessions, NavAudioQueues,
        NavIntegrations, NavConnect, NavConnectivity, NavSync,
    ];

    private Button? GetNavButtonForSection(string section) => section switch
    {
        "songs" => NavSongs,
        "favorites" => NavFavorites,
        "library-center" => NavLibraryCenter,
        "sources" => NavSources,
        "downloads" => NavDownloads,
        "dj" => NavDj,
        "smart" => NavSmart,
        "replay" => NavReplay,
        "recognition" => NavRecognition,
        "queue" => NavQueue,
        "sessions" => NavSessions,
        "audio-queues" => NavAudioQueues,
        "integrations" => NavIntegrations,
        "connect" => NavConnect,
        "connectivity" => NavConnectivity,
        "sync" => NavSync,
        _ => NavSongs,
    };

    private (StackPanel Panel, TextBlock Glyph)? GetNavGroupElements(string groupId) => groupId switch
    {
        "library" => (NavGroupLibrary, NavGroupLibraryGlyph),
        "discover" => (NavGroupDiscover, NavGroupDiscoverGlyph),
        "playback" => (NavGroupPlayback, NavGroupPlaybackGlyph),
        "connections" => (NavGroupConnections, NavGroupConnectionsGlyph),
        _ => null,
    };

    private void NavGroupToggle_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string groupId }) return;
        if (_collapsedNavGroups.Contains(groupId))
            _collapsedNavGroups.Remove(groupId);
        else
            _collapsedNavGroups.Add(groupId);
        ApplyNavGroupVisibility(groupId);
    }

    private void EnsureNavGroupExpanded(string groupId)
    {
        if (_collapsedNavGroups.Remove(groupId))
            ApplyNavGroupVisibility(groupId);
    }

    private void ApplyNavGroupVisibility(string groupId)
    {
        if (GetNavGroupElements(groupId) is not { } els) return;
        var collapsed = _collapsedNavGroups.Contains(groupId);
        els.Panel.Visibility = collapsed ? Visibility.Collapsed : Visibility.Visible;
        els.Glyph.Text = collapsed ? "▸" : "▾";
    }

    private void UpdateNavButtonStyles(string activeSection)
    {
        var activeStyle = (Style)FindResource("NavItemButtonActive");
        var normalStyle = (Style)FindResource("NavItemButton");
        foreach (var b in AllNavButtons())
        {
            var isTarget = string.Equals(b.Tag as string, activeSection, StringComparison.Ordinal);
            b.Style = isTarget ? activeStyle : normalStyle;
        }
    }

    private void UpdateNavBadges()
    {
        string LabelFor(string sectionId, string suffix = "")
        {
            var item = NavigationCatalog.FindBySection(sectionId);
            if (item is null) return suffix;
            var baseLabel = _isCompactNav ? item.CompactLabel : item.Label;
            return string.IsNullOrEmpty(suffix) ? baseLabel : $"{baseLabel} {suffix}";
        }

        NavSongs.Content = LabelFor("songs", $"({_library.Count})");
        NavFavorites.Content = LabelFor("favorites", $"({_favorites.Count})");
        NavLibraryCenter.Content = LabelFor("library-center");
        NavSources.Content = LabelFor("sources");
        NavDj.Content = LabelFor("dj");
        NavSmart.Content = LabelFor("smart");
        NavReplay.Content = LabelFor("replay");
        NavRecognition.Content = LabelFor("recognition");
        NavQueue.Content = LabelFor("queue", $"({_queue.Queue.Count})");
        NavSessions.Content = LabelFor("sessions", $"({_queue.SavedSessions.Count})");
        NavAudioQueues.Content = LabelFor("audio-queues");
        NavConnect.Content = LabelFor("connect");
        NavConnectivity.Content = LabelFor("connectivity");
        NavSync.Content = LabelFor("sync");

        var scopeLists = _imports.Load(_activeReplayScope.ScopeKey);
        NavIntegrations.Content = scopeLists.Count > 0
            ? LabelFor("integrations", $"({scopeLists.Count})")
            : LabelFor("integrations");

        UpdateDownloadsNavBadge();
    }

    private void RefreshSection(string section)
    {
        switch (section)
        {
            case "songs":
            case "favorites":
                RefreshLibraryUi();
                break;
            case "library-center":
                RefreshLibraryCenter();
                break;
            case "dj":
                RefreshDjContext();
                break;
            case "smart":
                RefreshSelectionsUi();
                break;
            case "sources":
                RefreshSourcesUi();
                break;
            case "downloads":
                RefreshDownloadsUi();
                break;
            case "queue":
                RefreshQueueUi();
                break;
            case "sessions":
                RefreshSessionsUi();
                break;
            case "replay":
                RefreshReplayUi();
                break;
            case "integrations":
                RefreshImportsUi();
                break;
            case "recognition":
                RefreshRecognitionUi();
                break;
            case "connect":
                RefreshPairingsUi();
                break;
            case "connectivity":
                RefreshConnectivityUi();
                break;
            case "sync":
                RefreshSyncUi();
                break;
            case "audio-queues":
                RefreshAudioQueueCenter();
                break;
            default:
                RefreshLibraryUi();
                break;
        }
        UpdateNavBadges();
    }

    private void NavigateToSectionCore(string section, bool focusNavItem = false)
    {
        if (GetNavButtonForSection(section) is not { } btn) return;
        if (NavigationCatalog.FindGroupId(section) is { } groupId) EnsureNavGroupExpanded(groupId);
        Nav_Click(btn, new RoutedEventArgs());
        if (focusNavItem)
        {
            if (_sidebarUserHidden)
            {
                _sidebarUserHidden = false;
                ApplyResponsiveLayout(ActualWidth > 0 ? ActualWidth : Width);
            }
            btn.Focus();
            btn.BringIntoView();
        }
    }

    private void BtnToggleSidebar_Click(object sender, RoutedEventArgs e)
    {
        _sidebarUserHidden = !_sidebarUserHidden;
        ApplyResponsiveLayout(ActualWidth > 0 ? ActualWidth : Width);
    }

    private void BtnToggleRightPanel_Click(object sender, RoutedEventArgs e)
    {
        _rightPanelUserHidden = !_rightPanelUserHidden;
        ApplyResponsiveLayout(ActualWidth > 0 ? ActualWidth : Width);
    }

    private void BtnShortcuts_Click(object sender, RoutedEventArgs e) => ShowShortcutGuide();

    private void BtnAboutPrivacy_Click(object sender, RoutedEventArgs e) => ShowAboutAndPrivacy();

    private void ShowAboutAndPrivacy()
    {
        var protectedScope = _recognitionPolicy.IsProtected(_activeReplayScope.ScopeKey);
        var summary = OuviraVersionInfo.FormatAboutAndPrivacy(
            _syncConfig.IsConfigured,
            _sync.IsSignedIn,
            _sync.Session?.AccountLabel,
            _sync.SelectedProfile?.Name,
            protectedScope);

        MessageBox.Show(
            this,
            summary,
            $"Sobre e privacidade · {OuviraVersionInfo.ProductName} {OuviraVersionInfo.Current}",
            MessageBoxButton.OK,
            MessageBoxImage.Information);
    }

    private void ShowShortcutGuide()
    {
        MessageBox.Show(
            this,
            NavigationCatalog.FormatShortcutGuide(),
            "Atalhos de teclado · Ouvira Windows",
            MessageBoxButton.OK,
            MessageBoxImage.Information);
    }

    private void Window_SizeChanged(object sender, SizeChangedEventArgs e) =>
        ApplyResponsiveLayout(e.NewSize.Width);

    private void ApplyResponsiveLayout(double width)
    {
        if (!IsLoaded && width <= 0) return;

        var isCompact = width < 960;
        var isMedium = !isCompact && width < 1180;
        var showShortcuts = !isCompact && !isMedium;

        _isCompactNav = !showShortcuts;

        if (_sidebarUserHidden)
        {
            SidebarCol.Width = new GridLength(0);
            SidebarBorder.Visibility = Visibility.Collapsed;
            ToggleSidebarBtn.Content = "☰ Menu";
        }
        else
        {
            SidebarBorder.Visibility = Visibility.Visible;
            SidebarCol.Width = new GridLength(isCompact ? 188 : (isMedium ? 212 : 248));
            SidebarBorder.Padding = new Thickness(isCompact ? 10 : 14);
            ToggleSidebarBtn.Content = "☰ Ocultar menu";
        }

        if (_rightPanelUserHidden)
        {
            RightPanelCol.Width = new GridLength(0);
            RightPanelBorder.Visibility = Visibility.Collapsed;
            ToggleRightPanelBtn.Content = "♫ Player";
        }
        else
        {
            RightPanelBorder.Visibility = Visibility.Visible;
            var rightW = isCompact ? 236 : (isMedium ? 268 : 328);
            RightPanelCol.Width = new GridLength(rightW);
            RightPanelBorder.Padding = new Thickness(isCompact ? 12 : (isMedium ? 14 : 18));
            var coverSize = isCompact ? 120 : (isMedium ? 160 : 216);
            CoverBorder.Width = coverSize;
            CoverBorder.Height = coverSize;
            var glyphSize = isCompact ? 50 : (isMedium ? 68 : 86);
            NowCoverPlaceholder.Width = glyphSize;
            NowCoverPlaceholder.Height = glyphSize;
            ToggleRightPanelBtn.Content = "♫ Ocultar player";
        }

        CenterGrid.Margin = isCompact ? new Thickness(12, 12, 12, 10) : new Thickness(20, 16, 20, 14);
        HeaderTitle.FontSize = isCompact ? 21 : (isMedium ? 23 : 26);
        KeyboardHintFooter.Visibility = isCompact ? Visibility.Collapsed : Visibility.Visible;

        var statCols = width < 1040 ? 2 : 4;
        DlStatsGrid.Columns = statCols;
        ReplayStatsGrid.Columns = statCols;

        foreach (var btn in AllNavButtons())
        {
            NavAssist.SetShowShortcut(btn, showShortcuts);
            btn.Padding = isCompact ? new Thickness(8, 6, 8, 6) : new Thickness(10, 7, 10, 7);
            btn.FontSize = isCompact ? 12 : 12.5;
        }

        UpdateNavBadges();
    }

    private void Window_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        var mods = Keyboard.Modifiers;
        var key = e.Key == Key.System ? e.SystemKey : e.Key;

        // Teclas multimídia do Windows
        if (key == Key.MediaPlayPause) { TogglePlayPause(); e.Handled = true; return; }
        if (key == Key.MediaNextTrack) { NextTrack(automatic: false); e.Handled = true; return; }
        if (key == Key.MediaPreviousTrack) { PreviousTrack(); e.Handled = true; return; }

        // Guia de atalhos: F1 ou Ctrl+/
        if (key == Key.F1 || (mods == ModifierKeys.Control && key is Key.OemQuestion or Key.Divide))
        {
            ShowShortcutGuide();
            e.Handled = true;
            return;
        }

        // Navegação entre grupos com Ctrl+1..0
        if (mods == ModifierKeys.Control && NavigationCatalog.FindByCtrlKey(key.ToString()) is { } navItem)
        {
            NavigateToSectionCore(navItem.SectionId, focusNavItem: false);
            FocusPrimaryContentForSection(navItem.SectionId);
            e.Handled = true;
            return;
        }

        // Ctrl+F: foca busca na biblioteca
        if (mods == ModifierKeys.Control && key == Key.F)
        {
            if (_activeSection is not ("songs" or "favorites"))
            {
                NavigateToSectionCore("songs", focusNavItem: false);
            }
            SearchBox.Focus();
            SearchBox.SelectAll();
            e.Handled = true;
            return;
        }

        // F6 / Shift+F6: alterna foco entre Navegação, Área Central e Agora Tocando
        if (key == Key.F6 && (mods == ModifierKeys.None || mods == ModifierKeys.Shift))
        {
            CycleRegionFocus(backwards: mods == ModifierKeys.Shift);
            e.Handled = true;
            return;
        }

        // Ctrl+Espaço: tocar/pausar (fora de edição de texto)
        if (mods == ModifierKeys.Control && key == Key.Space && !IsTextInputFocused())
        {
            TogglePlayPause();
            e.Handled = true;
            return;
        }

        // Alt+← / Alt+→: anterior / próxima faixa
        if (mods == ModifierKeys.Alt && !IsTextInputFocused())
        {
            if (key == Key.Left) { PreviousTrack(); e.Handled = true; return; }
            if (key == Key.Right) { NextTrack(automatic: false); e.Handled = true; return; }
        }

        // Escape: limpa busca ativa ou cancela captura de reconhecimento em andamento
        if (key == Key.Escape && mods == ModifierKeys.None)
        {
            if (SearchBox.IsKeyboardFocusWithin && !string.IsNullOrEmpty(SearchBox.Text))
            {
                SearchBox.Clear();
                e.Handled = true;
                return;
            }
            if (_activeSection == "recognition" && _recognitionCts is not null)
            {
                CancelActiveRecognition("Operação cancelada via Esc.");
                e.Handled = true;
            }
        }
    }

    private void CycleRegionFocus(bool backwards)
    {
        var focused = Keyboard.FocusedElement as DependencyObject;
        var inSidebar = IsDescendantOf(focused, SidebarBorder);
        var inRight = IsDescendantOf(focused, RightPanelBorder);

        var region = inSidebar ? 0 : (inRight ? 2 : 1);
        var next = (region + (backwards ? 2 : 1)) % 3;

        if (next == 0)
        {
            if (_sidebarUserHidden)
            {
                _sidebarUserHidden = false;
                ApplyResponsiveLayout(ActualWidth > 0 ? ActualWidth : Width);
            }
            if (GetNavButtonForSection(_activeSection) is { } navBtn)
            {
                if (NavigationCatalog.FindGroupId(_activeSection) is { } gid) EnsureNavGroupExpanded(gid);
                navBtn.Focus();
                navBtn.BringIntoView();
            }
        }
        else if (next == 1)
        {
            FocusPrimaryContentForSection(_activeSection);
        }
        else
        {
            if (_rightPanelUserHidden)
            {
                _rightPanelUserHidden = false;
                ApplyResponsiveLayout(ActualWidth > 0 ? ActualWidth : Width);
            }
            BtnPlayPause.Focus();
        }
    }

    private void FocusPrimaryContentForSection(string section)
    {
        UIElement target = section switch
        {
            "songs" or "favorites" => LibraryList,
            "queue" => QueueList,
            "sessions" => SessionsList,
            "sources" => SourcesCandidatesList,
            "downloads" => BtnDlGrantConsent.Visibility == Visibility.Visible ? BtnDlGrantConsent : DownloadsQueueList,
            "replay" => ReplayOptInCheck,
            "integrations" => ImportSearchBox,
            "connect" => PairingsList,
            "sync" => SyncEmailBox,
            "dj" => DjView.RadioButton,
            "smart" => SmartView.NameBox,
            "library-center" => LibraryCenterView.TrackSearch,
            "audio-queues" => AudioQueueCenterView.UniformVolume,
            "connectivity" => ConnectivityView.PickFilesBtn,
            "recognition" => RecognitionView.ProtectedScopeCheck,
            _ => LibraryList,
        };
        target.Focus();
    }

    private static bool IsTextInputFocused() =>
        Keyboard.FocusedElement is TextBox or PasswordBox;

    private static bool IsDescendantOf(DependencyObject? element, DependencyObject ancestor)
    {
        var current = element;
        while (current is not null)
        {
            if (ReferenceEquals(current, ancestor)) return true;
            current = VisualTreeHelper.GetParent(current);
        }
        return false;
    }

    private void LibraryList_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter && LibraryList.SelectedItem is TrackListRow)
        {
            BtnPlaySelectedTrack_Click(sender, e);
            e.Handled = true;
        }
    }

    private void QueueList_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter && QueueList.SelectedItem is TrackListRow { OccurrenceId: not null })
        {
            BtnPlayQueueItem_Click(sender, e);
            e.Handled = true;
        }
    }
}
