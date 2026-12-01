package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VisionBenchmarkRobolectricTest {

  @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

  @Test
  fun `navigates from vision screen to isolated vision benchmark studio and cycles tabs cleanly`() {
    composeRule.waitForIdle()

    // Navigate from Flight Cockpit -> Computer Vision -> Vision Benchmark Studio
    composeRule.onNodeWithTag("open_vision_button").performClick()
    composeRule.waitForIdle()
    composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("open_vision_benchmark_button"))
    composeRule.onNodeWithTag("open_vision_benchmark_button").assertIsDisplayed().performClick()
    composeRule.waitForIdle()

    composeRule.onNodeWithText("Vision Benchmark Studio").assertIsDisplayed()
    composeRule.onNodeWithTag("benchmark_tab_0").assertIsDisplayed()
    composeRule.onNodeWithTag("live_tab_list").performScrollToNode(hasTestTag("live_import_model_button"))
    composeRule.onNodeWithTag("live_import_model_button").assertIsDisplayed()

    // Switch to Degrade tab, scroll to toy-drone presets, and verify Video File + OpenCV controls
    composeRule.onNodeWithTag("benchmark_tab_1").performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("source_mode_VIDEO_FILE").performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("select_video_file_button").assertIsDisplayed()
    composeRule.onNodeWithTag("opencv_enable_switch").performClick()
    composeRule.waitForIdle()

    composeRule.onNodeWithTag("degrade_tab_list").performScrollToNode(hasTestTag("profile_chip_reference_drone"))
    composeRule.onNodeWithTag("profile_chip_reference_drone").assertIsDisplayed().performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("degrade_tab_list").performScrollToNode(hasTestTag("profile_chip_jieli_yl3"))
    composeRule.onNodeWithTag("profile_chip_jieli_yl3").assertIsDisplayed().performClick()
    composeRule.waitForIdle()

    // Switch through CV & Models (including Model Diagnostics & .pt Converter), Monitor, and Recordings tabs
    composeRule.onNodeWithTag("benchmark_tab_2").performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("benchmark_import_model_button").assertIsDisplayed()
    composeRule.onNodeWithTag("models_tab_list").performScrollToNode(hasTestTag("pt_select_file_button"))
    composeRule.onNodeWithTag("pt_select_file_button").assertIsDisplayed()

    composeRule.onNodeWithTag("benchmark_tab_3").performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Real-Time FPS Streams").assertIsDisplayed()

    composeRule.onNodeWithTag("benchmark_tab_4").performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("rec_degraded_switch").assertIsDisplayed()

    // Test AR Drone Simulation Studio tab & Expand Full Cockpit (with all production-parity controls)
    composeRule.onNodeWithTag("benchmark_tab_5").performScrollTo().performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("ar_drone_sim_tab").performScrollToNode(hasTestTag("ar_expand_cockpit_button"))
    composeRule.onNodeWithTag("ar_expand_cockpit_button").assertIsDisplayed().performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("ar_cockpit_connect_button").assertIsDisplayed()
    composeRule.onNodeWithTag("ar_takeoff_button").assertIsDisplayed()
    composeRule.onNodeWithTag("ar_modes_chip").assertIsDisplayed()
    composeRule.onNodeWithTag("ar_left_stick_pad").assertIsDisplayed()
    composeRule.onNodeWithTag("ar_right_stick_pad").assertIsDisplayed()
    composeRule.onNodeWithTag("ar_exit_cockpit_button").performClick()
    composeRule.waitForIdle()

    // Return cleanly back to Vision and Flight Cockpit without disrupting cockpit HUD
    composeRule.onNodeWithTag("benchmark_back_button").performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Computer Vision").assertIsDisplayed()
    composeRule.onNodeWithTag("vision_back_button").performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("left_stick_pad").assertIsDisplayed()
  }
}
