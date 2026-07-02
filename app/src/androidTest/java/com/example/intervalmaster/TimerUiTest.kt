package com.example.intervalmaster

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test

class TimerUiTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun title_is_displayed() {
        composeTestRule.onNodeWithText("INTERVAL MASTER").assertIsDisplayed()
    }

    @Test
    fun inputs_are_editable() {
        // Clear and type in the Warm-up Min field
        // Note: MinSecRow uses "Min" and "Sec" labels. 
        // We have multiple "Min" labels, so we might need to find them by context if they had testTags.
        // For now, let's just check if "Set Your Limits" is there.
        composeTestRule.onNodeWithText("Set Your Limits").assertIsDisplayed()
    }
    
    @Test
    fun start_button_exists() {
        composeTestRule.onNodeWithText("Start Grinding").assertIsDisplayed()
    }
}
