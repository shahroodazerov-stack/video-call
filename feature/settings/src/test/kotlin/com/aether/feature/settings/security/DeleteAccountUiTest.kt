package com.aether.feature.settings.security

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.aether.core.designsystem.theme.AetherTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class DeleteAccountUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()
    private var confirmedPin: String? = "unset"

    private val actions = DeleteAccountActions(
        onCancel = { log += "cancel" },
        onProceed = { log += "proceed" },
        onConfirm = { pin ->
            log += "confirm"
            confirmedPin = pin?.concatToString()
        },
    )

    private fun show(initial: DeleteAccountUiState): (DeleteAccountUiState) -> Unit {
        var state by mutableStateOf(initial)
        rule.setContent { AetherTheme { DeleteAccountDialogs(state, actions) } }
        return { state = it }
    }

    /**
     * Step 2 content outside its dialog window: Robolectric never idles a focusable text field inside a dialog
     * window, so the PIN cases are exercised on the content itself.
     */
    private fun showConfirmContent(initial: DeleteAccountUiState): (DeleteAccountUiState) -> Unit {
        var state by mutableStateOf(initial)
        rule.setContent { AetherTheme { DeleteAccountConfirmContent(state, actions) } }
        return { state = it }
    }

    @Test
    fun stepOneExplainsWhatIsDeletedAndCanBeCancelled() {
        show(DeleteAccountUiState(DeleteAccountStep.Explain))
        rule.onNodeWithText("حساب شما حذف شود؟").assertIsDisplayed()
        rule.onNodeWithText("پشتیبان‌های رمزنگاری‌شده", substring = true).assertIsDisplayed()
        rule.onNodeWithText("این کار برگشت‌پذیر نیست", substring = true).assertIsDisplayed()
        rule.onNodeWithText("لغو").performClick()
        rule.onNodeWithTag(DeleteAccountTestTags.CONTINUE).performClick()
        assertEquals(listOf("cancel", "proceed"), log)
    }

    @Test
    fun stepTwoWithoutPinConfirmsDirectly() {
        show(DeleteAccountUiState(DeleteAccountStep.Confirm))
        rule.onNodeWithText("حذف همیشگی حساب").assertIsDisplayed()
        rule.onNodeWithTag(DeleteAccountTestTags.PIN).assertDoesNotExist()
        rule.onNodeWithTag(DeleteAccountTestTags.CONFIRM).assertIsEnabled().performClick()
        assertEquals(listOf("confirm"), log)
        assertNull(confirmedPin)
    }

    @Test
    fun stepTwoWithPinNeedsSixDigitsBeforeDeleting() {
        showConfirmContent(DeleteAccountUiState(DeleteAccountStep.Confirm, pinRequired = true))
        rule.onNodeWithText("برای تأیید، رمز دومرحله‌ای خود را وارد کنید.").assertIsDisplayed()
        rule.onNodeWithTag(DeleteAccountTestTags.CONFIRM).assertIsNotEnabled()
        rule.onNodeWithTag(DeleteAccountTestTags.PIN).performTextInput("12a34")
        rule.onNodeWithTag(DeleteAccountTestTags.CONFIRM).assertIsNotEnabled()
        rule.onNodeWithTag(DeleteAccountTestTags.PIN).performTextInput("56")
        rule.onNodeWithTag(DeleteAccountTestTags.CONFIRM).assertIsEnabled().performClick()
        assertEquals("123456", confirmedPin)
    }

    @Test
    fun deletingShowsProgressAndBlocksBothButtons() {
        show(DeleteAccountUiState(DeleteAccountStep.Deleting))
        rule.onNodeWithTag(DeleteAccountTestTags.PROGRESS).assertIsDisplayed()
        rule.onNodeWithText("در حال حذف حساب شما…").assertIsDisplayed()
        rule.onNodeWithTag(DeleteAccountTestTags.CONFIRM).assertIsNotEnabled()
        rule.onNodeWithText("لغو").assertIsNotEnabled()
    }

    @Test
    fun errorsAreShownAndTheUserCanRetry() {
        val update = showConfirmContent(DeleteAccountUiState(DeleteAccountStep.Confirm, error = DeleteAccountError.Network))
        rule.onNodeWithTag(DeleteAccountTestTags.ERROR).assertIsDisplayed()
        rule.onNodeWithText("ارتباط با کارساز برقرار نشد", substring = true).assertIsDisplayed()
        update(DeleteAccountUiState(DeleteAccountStep.Confirm, error = DeleteAccountError.NotPrimary))
        rule.onNodeWithText("تنها گوشی اصلی می‌تواند حساب را حذف کند", substring = true).assertIsDisplayed()
        update(DeleteAccountUiState(DeleteAccountStep.Confirm, pinRequired = true, error = DeleteAccountError.WrongPin(3)))
        rule.onNodeWithText("رمز عددی نادرست است. 3 تلاش پیش از قفل موقت باقی مانده است.", substring = true).assertIsDisplayed()
        update(DeleteAccountUiState(DeleteAccountStep.Confirm, error = DeleteAccountError.RateLimited))
        rule.onNodeWithText("تلاش‌های بسیار زیاد. یک دقیقه صبر کنید", substring = true).assertIsDisplayed()
    }

    @Test
    fun closingTheFlowRemovesTheDialog() {
        val update = show(DeleteAccountUiState(DeleteAccountStep.Confirm))
        rule.onNodeWithTag(DeleteAccountTestTags.CONFIRM).assertIsDisplayed()
        update(DeleteAccountUiState())
        rule.onNodeWithTag(DeleteAccountTestTags.CONFIRM).assertDoesNotExist()
    }

    @Test
    fun securityCenterOffersTheEntry() {
        rule.setContent {
            AetherTheme { DeleteAccountSection(onDelete = { log += "open" }) }
        }
        rule.onNodeWithTag(DeleteAccountTestTags.ENTRY).performClick()
        assertEquals(listOf("open"), log)
    }
}
