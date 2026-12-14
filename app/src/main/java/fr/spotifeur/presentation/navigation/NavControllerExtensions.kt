package fr.spotifeur.presentation.navigation

import androidx.lifecycle.Lifecycle
import androidx.navigation.NavController
import androidx.navigation.NavOptionsBuilder

private fun NavController.isReadyForNavigation(): Boolean {
    return runCatching {
        // We allow navigation if the current entry is at least STARTED.
        // This is safer than strictly RESUMED as transitions can sometimes delay RESUMED state.
        currentBackStackEntry?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true
    }.getOrDefault(false)
}

/**
 * The route shown now, with its arguments filled in ("settings_category/host"). Single-top only
 * guards against opening that exact page twice: Navigation compares route patterns, so with
 * `launchSingleTop` a page with the same pattern and other arguments (a settings page inside a
 * settings page) would replace the current one, and Back would skip a level.
 */
@Suppress("DEPRECATION")
private fun NavController.currentFilledRoute(): String? {
    val entry = currentBackStackEntry ?: return null
    val pattern = entry.destination.route ?: return null
    val args = entry.arguments
    return Regex("\\{([^}]+)\\}").replace(pattern) { match -> args?.get(match.groupValues[1])?.toString() ?: match.value }
}

private fun NavController.isOnRoute(route: String): Boolean = currentFilledRoute() == route

fun NavController.navigateSafely(route: String): Boolean {
    if (!isReadyForNavigation()) return false
    if (isOnRoute(route)) return true
    navigate(route)
    return true
}

fun NavController.navigateSafely(
    route: String,
    builder: NavOptionsBuilder.() -> Unit
): Boolean {
    if (!isReadyForNavigation()) return false
    if (isOnRoute(route)) return true
    navigate(route) {
        builder()
    }
    return true
}

fun NavController.navigateSafelyReplacing(
    route: String,
    patternToPop: String,
    builder: NavOptionsBuilder.() -> Unit = {}
): Boolean {
    if (!isReadyForNavigation()) return false
    navigate(route) {
        launchSingleTop = false
        popUpTo(patternToPop) {
            inclusive = true
        }
        builder()
    }
    return true
}

fun NavController.navigateToTopLevelSafely(route: String): Boolean {
    val startDestinationId = runCatching { graph.startDestinationId }.getOrNull() ?: return false
    navigate(route) {
        popUpTo(startDestinationId) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
    return true
}
