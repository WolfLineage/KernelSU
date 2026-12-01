/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.ui.screen.home

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * The active home layout token, provided once at the top of the app so switching the preference
 * recomposes the home screen without a restart.
 */
val LocalHomeLayoutStyle = staticCompositionLocalOf { "circle" }
