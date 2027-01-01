package com.aether.app

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real local engine and the Compose form without sending a join request. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class RoomLaunchTest {
    @get:Rule
    val rule = createAndroidComposeRule<RoomActivity>()

    @Test
    fun numberThenPasswordThenName() {
        fun field(step: Int) = "room-step-$step"
        for ((step, value) in listOf("۱۲۳۴۵۶", "7654321").withIndex()) {
            rule.waitUntilAtLeastOneExists(hasTestTag(field(step)), timeoutMillis = 30_000L)
            rule.onNodeWithTag("room-join").assertIsNotEnabled()
            rule.onNodeWithTag(field(step)).performTextInput(value)
            rule.onNodeWithTag(field(step)).performImeAction()
        }
        rule.waitUntilAtLeastOneExists(hasTestTag(field(2)), timeoutMillis = 15_000L)
        rule.onNodeWithTag(field(2)).assertIsDisplayed()
    }
}
