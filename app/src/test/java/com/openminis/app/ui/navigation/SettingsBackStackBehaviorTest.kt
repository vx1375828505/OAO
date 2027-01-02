package com.ai.assistance.quro.ui.navigation

import androidx.lifecycle.ViewModelStore
import androidx.navigation.FloatingWindow
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.DialogNavigator
import androidx.navigation.compose.composable
import androidx.navigation.compose.dialog
import androidx.navigation.createGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Behavioral regression tests verifying the production [settingsSheetDestination]
 * route stays on the NavController back stack when drilling into standard
 * composable Settings sub-pages (Appearance, Provider List), and that closing
 * Settings restores the original Chat session with its savedStateHandle draft.
 *
 * Includes a falsifiable negative control proving that a floating `dialog(...)`
 * Settings route is automatically popped when navigating to a composable sub-page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsBackStackBehaviorTest {

    private fun createController(useDialogForSettings: Boolean): NavHostController {
        val context = RuntimeEnvironment.getApplication()
        val controller = NavHostController(context).apply {
            setViewModelStore(ViewModelStore())
            navigatorProvider.addNavigator(ComposeNavigator())
            navigatorProvider.addNavigator(DialogNavigator())
        }
        controller.graph = controller.createGraph(startDestination = Routes.SESSION_LIST) {
            composable(Routes.SESSION_LIST) {}
            if (useDialogForSettings) {
                dialog(Routes.SETTINGS) {}
            } else {
                settingsSheetDestination(route = Routes.SETTINGS) {}
            }
            composable(Routes.APPEARANCE) {}
            composable(Routes.PROVIDER_LIST) {}
        }
        return controller
    }

    @Test
    fun `production settingsSheetDestination is not a FloatingWindow`() {
        val controller = createController(useDialogForSettings = false)
        val settingsDest = controller.graph.findNode(Routes.SETTINGS)
        assertFalse(
            "Routes.SETTINGS must not be a FloatingWindow/dialog destination or sub-pages will pop it",
            settingsDest is FloatingWindow,
        )
        assertTrue(settingsDest is ComposeNavigator.Destination)
    }

    @Test
    fun `appearance back returns to settings grouped sheet and close restores chat draft`() {
        val controller = createController(useDialogForSettings = false)
        controller.currentBackStackEntry?.savedStateHandle?.set("draft", "draft-appearance")

        controller.navigate(Routes.SETTINGS)
        assertEquals(Routes.SETTINGS, controller.currentDestination?.route)

        controller.navigate(Routes.APPEARANCE)
        assertEquals(Routes.APPEARANCE, controller.currentDestination?.route)
        assertEquals(
            "Settings must stay directly below Appearance on the back stack",
            Routes.SETTINGS,
            controller.previousBackStackEntry?.destination?.route,
        )

        assertTrue(controller.popBackStack())
        assertEquals(Routes.SETTINGS, controller.currentDestination?.route)

        assertTrue(controller.popBackStack())
        assertEquals(Routes.SESSION_LIST, controller.currentDestination?.route)
        assertEquals(
            "draft-appearance",
            controller.currentBackStackEntry?.savedStateHandle?.get<String>("draft"),
        )
    }

    @Test
    fun `provider list back returns to settings grouped sheet and second back restores chat draft`() {
        val controller = createController(useDialogForSettings = false)
        controller.currentBackStackEntry?.savedStateHandle?.set("draft", "draft-providers")

        controller.navigate(Routes.SETTINGS)
        assertEquals(Routes.SETTINGS, controller.currentDestination?.route)

        controller.navigate(Routes.PROVIDER_LIST)
        assertEquals(Routes.PROVIDER_LIST, controller.currentDestination?.route)
        assertEquals(
            "Settings must stay directly below Provider List on the back stack",
            Routes.SETTINGS,
            controller.previousBackStackEntry?.destination?.route,
        )

        assertTrue(controller.popBackStack())
        assertEquals(Routes.SETTINGS, controller.currentDestination?.route)

        assertTrue(controller.popBackStack())
        assertEquals(Routes.SESSION_LIST, controller.currentDestination?.route)
        assertEquals(
            "draft-providers",
            controller.currentBackStackEntry?.savedStateHandle?.get<String>("draft"),
        )
    }

    @Test
    fun `negative control - dialog settings route gets popped when navigating to appearance`() {
        val controller = createController(useDialogForSettings = true)
        controller.navigate(Routes.SETTINGS)
        assertEquals(Routes.SETTINGS, controller.currentDestination?.route)

        controller.navigate(Routes.APPEARANCE)
        assertEquals(Routes.APPEARANCE, controller.currentDestination?.route)
        assertEquals(
            "Floating dialog destination must be auto-popped by Navigation Compose",
            Routes.SESSION_LIST,
            controller.previousBackStackEntry?.destination?.route,
        )
    }
}
