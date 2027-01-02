package com.ai.assistance.quro.ui.navigation

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Behavioral regression tests verifying the production [settingsSheetDestination]
 * route stays on the NavHost back stack when drilling into standard composable
 * Settings sub-pages (Appearance, Provider List), and that closing Settings
 * restores the original Chat session with its draft intact.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsBackStackBehaviorTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun mountTestGraph(): () -> NavHostController {
        lateinit var controller: NavHostController
        composeRule.setContent {
            controller = rememberNavController()
            NavHost(
                navController = controller,
                startDestination = Routes.SESSION_LIST,
            ) {
                composable(Routes.SESSION_LIST) {
                    var draft by rememberSaveable { mutableStateOf("") }
                    Column {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            modifier = Modifier.testTag("chat_draft"),
                        )
                        Button(
                            onClick = { controller.navigate(Routes.SETTINGS) },
                            modifier = Modifier.testTag("open_settings"),
                        ) {
                            Text("Settings")
                        }
                    }
                }
                settingsSheetDestination(route = Routes.SETTINGS) {
                    Column {
                        Text("Settings Group", modifier = Modifier.testTag("settings_root"))
                        Button(
                            onClick = { controller.navigate(Routes.APPEARANCE) },
                            modifier = Modifier.testTag("open_appearance"),
                        ) {
                            Text("Appearance")
                        }
                        Button(
                            onClick = { controller.navigate(Routes.PROVIDER_LIST) },
                            modifier = Modifier.testTag("open_providers"),
                        ) {
                            Text("Providers")
                        }
                        Button(
                            onClick = { controller.popBackStack() },
                            modifier = Modifier.testTag("close_settings"),
                        ) {
                            Text("Close")
                        }
                    }
                }
                composable(Routes.APPEARANCE) {
                    Column {
                        Text("Appearance Page", modifier = Modifier.testTag("appearance_screen"))
                        Button(
                            onClick = { controller.popBackStack() },
                            modifier = Modifier.testTag("appearance_back"),
                        ) {
                            Text("Back")
                        }
                    }
                }
                composable(Routes.PROVIDER_LIST) {
                    Column {
                        Text("Providers Page", modifier = Modifier.testTag("providers_screen"))
                        Button(
                            onClick = { controller.popBackStack() },
                            modifier = Modifier.testTag("providers_back"),
                        ) {
                            Text("Back")
                        }
                    }
                }
            }
        }
        return { controller }
    }

    @Test
    fun `appearance in-app back returns to settings and close restores chat draft`() {
        val getController = mountTestGraph()

        composeRule.onNodeWithTag("chat_draft").performTextInput("draft-appearance")
        composeRule.onNodeWithTag("open_settings").performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(Routes.SETTINGS, getController().currentDestination?.route)
        }

        composeRule.onNodeWithTag("open_appearance").performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(Routes.APPEARANCE, getController().currentDestination?.route)
        }

        composeRule.onNodeWithTag("appearance_back").performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(Routes.SETTINGS, getController().currentDestination?.route)
        }
        composeRule.onNodeWithTag("settings_root").assertExists()

        composeRule.onNodeWithTag("close_settings").performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(Routes.SESSION_LIST, getController().currentDestination?.route)
        }
        composeRule.onNodeWithTag("chat_draft").assertTextContains("draft-appearance")
    }

    @Test
    fun `providers system back returns to settings and second back restores chat draft`() {
        val getController = mountTestGraph()

        composeRule.onNodeWithTag("chat_draft").performTextInput("draft-providers")
        composeRule.onNodeWithTag("open_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("open_providers").performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(Routes.PROVIDER_LIST, getController().currentDestination?.route)
        }

        composeRule.runOnIdle {
            assertTrue(getController().popBackStack())
            assertEquals(Routes.SETTINGS, getController().currentDestination?.route)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_root").assertExists()

        composeRule.runOnIdle {
            assertTrue(getController().popBackStack())
            assertEquals(Routes.SESSION_LIST, getController().currentDestination?.route)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_draft").assertTextContains("draft-providers")
    }

    @Test
    fun `appearance system back returns to settings without popping to chat`() {
        val getController = mountTestGraph()

        composeRule.onNodeWithTag("chat_draft").performTextInput("draft-system-back")
        composeRule.onNodeWithTag("open_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("open_appearance").performClick()
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertTrue(getController().popBackStack())
            assertEquals(Routes.SETTINGS, getController().currentDestination?.route)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_root").assertExists()

        composeRule.onNodeWithTag("close_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_draft").assertTextContains("draft-system-back")
    }
}
