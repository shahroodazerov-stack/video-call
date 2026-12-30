package com.aether.feature.calls.history

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.pip.CallBannerModel
import com.aether.feature.calls.testing.HistorySamples
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class CallHistoryScreenUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val events = mutableListOf<String>()

    private fun show(rows: List<CallHistoryRowUi>, banner: CallBannerModel? = null, unread: Int = 0) = rule.setContent {
        AetherTheme {
            CallHistoryScreen(
                filter = HistoryFilter.ALL,
                unreadMissed = unread,
                calls = flowOf(PagingData.from(rows)).collectAsLazyPagingItems(),
                banner = banner,
                onFilter = { events += "filter:$it" },
                onCallBack = { events += "callBack:${it.id}" },
                onOpenCall = { events += "open:$it" },
                onBack = null,
            )
        }
    }

    @Test
    fun rowsShowOutcomeQualityAndCallBack() {
        show(HistorySamples.rows, unread = 2)
        rule.onNodeWithText("خروجی · تصویری · 12:04 · کیفیت خوب").assertIsDisplayed()
        rule.onNodeWithText("بی‌پاسخ · صوتی").assertIsDisplayed()
        rule.onNodeWithText("تماس گروهی").assertIsDisplayed()
        rule.onNodeWithTag(HistoryTestTags.FILTER_MISSED).assertTextContains("2", substring = true)
        rule.onNodeWithTag(HistoryTestTags.callBack("01HX0000000000000000000003")).assertDoesNotExist()
        rule.onNodeWithTag(HistoryTestTags.callBack("01HX0000000000000000000002")).performClick()
        rule.onNodeWithTag(HistoryTestTags.FILTER_MISSED).performClick()
        assertEquals(listOf("callBack:01HX0000000000000000000002", "filter:MISSED"), events)
    }

    @Test
    fun ongoingCallBannerReturnsToTheCall() {
        show(emptyList(), banner = CallBannerModel("c0ffee", "Alex Rivera", "4:12", muted = false, video = false, pulsing = true))
        rule.onNodeWithText("هنوز تماسی ثبت نشده است").assertIsDisplayed()
        rule.onNodeWithTag(HistoryTestTags.BANNER).performClick()
        assertEquals(listOf("open:c0ffee"), events)
    }
}
