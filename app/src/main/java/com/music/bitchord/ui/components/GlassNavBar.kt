/*
 * The floating liquid glass navigation bar, powered by Swell's Kyant0/AndroidLiquidGlass
 * + Morph amoeba merge pipeline in [com.music.bitchord.ui.components.liquidglass].
 */
@file:OptIn(ExperimentalSharedTransitionApi::class)

package com.music.bitchord.ui.components

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.luminance
import com.music.bitchord.data.model.Song
import com.music.bitchord.ui.components.floatingtabbar.FloatingTabBarScrollConnection
import com.music.bitchord.ui.components.liquidglass.LiquidGlassSearchableTabBar
import com.music.bitchord.ui.components.liquidglass.LocalLiquidGlassBackdropState
import com.music.bitchord.ui.components.liquidglass.MusicTab
import com.music.bitchord.ui.components.liquidglass.NavbarUiState
import com.music.bitchord.ui.components.liquidglass.currentSwellGlass
import com.music.bitchord.ui.components.liquidglass.rememberLiquidGlassBackdropState
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.player.PlayerDock

/**
 * The liquid glass navigation bar: iOS 26 / Swell amoeba liquid glass pill where
 * the tabs, Search capsule, and MiniPlayerPill morph continuously in one shared
 * SDF glass surface.
 *
 * Expanded, the tab capsule and Search slot fuse seamlessly with smooth-min
 * amoeba merge, with the MiniPlayerPill floating above. Scrolling down collapses
 * the tab capsule into a single orb on the left, splits Search into an orb on
 * the right, and slides the MiniPlayerPill inline between them. Tapping Search
 * morphs the Search orb into a live search field with a separate Dismiss (×) orb.
 */
@Composable
fun GlassNavBar(
    tabs: List<BottomTab>,
    selectedIndex: Int,
    onTabSelected: (Int) -> Unit,
    scrollConnection: FloatingTabBarScrollConnection,
    song: Song?,
    isPlaying: Boolean,
    isLoading: Boolean,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onPrevious: () -> Unit,
    onExpand: () -> Unit,
    /** @see com.music.bitchord.data.listentogether.ListenTogether.State.controlsLocked */
    controlsLocked: Boolean = false,
    onBlockedControl: () -> Unit = {},
    /** Where the player's artwork lands when it closes into this bar. */
    dock: PlayerDock? = null,
    /** Dragging the bar's player up into the full player. */
    @Suppress("UNUSED_PARAMETER") pull: MiniPlayerPull? = null,
    /** False while the expanded player covers either accessory density. */
    @Suppress("UNUSED_PARAMETER") animationsActive: Boolean = true,
    modifier: Modifier = Modifier,
    /** Called when the user taps the currently active tab (scroll-to-top). */
    onActiveTabTap: () -> Unit = {},
    autoMixArtwork: (@Composable (String?, Modifier) -> Unit)? = null,
    /** The Search tab's query; the bar's expanded search pill is its field. */
    searchQuery: String = "",
    onSearchQueryChange: (String) -> Unit = {},
    onSearchSubmit: () -> Unit = {},
    searchPlaceholder: String = "",
    searchFocusRequester: FocusRequester? = null,
    /**
     * A page (album, artist, ...) opened from the results is over the Search tab.
     * The bar is then the tabs again with Search selected, not the field: the
     * field belongs to the results, and its close would close the page with them.
     */
    searchCovered: Boolean = false,
    /** Back to the results under [searchCovered], query and all. */
    onSearchResume: () -> Unit = {},
) {
    val haptics = rememberHaptics()
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val backdropState = LocalLiquidGlassBackdropState.current
        ?: rememberLiquidGlassBackdropState()

    val searchIndex = tabs.lastIndex.coerceAtLeast(MusicTab.entries.size)
    var previousTab by rememberSaveable { mutableIntStateOf(0) }
    if (selectedIndex in 0 until searchIndex) {
        previousTab = selectedIndex
    }

    val isSearchActive = selectedIndex == searchIndex && !searchCovered
    val isMiniMode = scrollConnection.isInline && !isSearchActive
    val currentTab = if (selectedIndex in 0 until searchIndex) {
        MusicTab.fromIndex(selectedIndex)
    } else {
        MusicTab.fromIndex(previousTab)
    }

    var searchFocused by remember { mutableStateOf(false) }
    val isSearchCovered = selectedIndex == searchIndex && searchCovered
    val uiState = remember(currentTab, isMiniMode, isSearchActive, isSearchCovered, song, searchFocused, searchQuery) {
        NavbarUiState(
            selectedTab = currentTab,
            isMiniMode = isMiniMode,
            isSearchActive = isSearchActive,
            isSearchFocused = isSearchActive && searchFocused,
            searchQuery = searchQuery,
            hasActiveTrack = song != null,
            isSearchCovered = isSearchCovered,
        )
    }

    val glass = currentSwellGlass()

    Box(modifier = modifier.fillMaxWidth()) {
        LiquidGlassSearchableTabBar(
            uiState = uiState,
            currentSong = song,
            isPlaying = isPlaying,
            isLoading = isLoading,
            isDark = isDark,
            backdropState = backdropState,
            barGlassSettings = glass.bar,
            pillGlassSettings = glass.pill,
            glassMode = glass.mode,
            onTabSelected = { tab ->
                if (tab.index != selectedIndex) {
                    haptics.play(Haptic.Select)
                }
                previousTab = tab.index
                onTabSelected(tab.index)
                scrollConnection.expand()
            },
            onActiveTabTap = onActiveTabTap,
            onDismissMiniMode = {
                scrollConnection.expand()
            },
            onSearchToggle = { active ->
                if (active) {
                    haptics.play(Haptic.Select)
                    if (isSearchCovered) onSearchResume() else onTabSelected(searchIndex)
                } else {
                    onTabSelected(previousTab)
                }
            },
            onSearchQueryChanged = onSearchQueryChange,
            onSearchFocusChanged = { searchFocused = it },
            onTogglePlay = {
                haptics.play(if (isPlaying) Haptic.Pause else Haptic.Resume)
                onPlayPause()
            },
            onNextTrack = {
                if (!controlsLocked) {
                    haptics.play(Haptic.SkipNext)
                    onNext()
                } else {
                    onBlockedControl()
                }
            },
            onTapMiniPlayer = onExpand,
            playerDock = dock,
            modifier = Modifier.fillMaxWidth(),
            searchPlaceholder = searchPlaceholder,
            onSearchSubmit = onSearchSubmit,
            searchFocusRequester = searchFocusRequester,
            autoMixArtwork = autoMixArtwork,
        )
    }
}
