package com.aether.core.network.report

import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.TrafficCategory
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Why someone is reported; the gateway's `reason` values. */
@Serializable
enum class ReportReason {
    @SerialName("spam")
    Spam,

    @SerialName("scam")
    Scam,

    @SerialName("harassment")
    Harassment,

    @SerialName("hate")
    Hate,

    @SerialName("violence")
    Violence,

    @SerialName("sexual")
    Sexual,

    @SerialName("child_safety")
    ChildSafety,

    @SerialName("self_harm")
    SelfHarm,

    @SerialName("impersonation")
    Impersonation,

    @SerialName("illegal")
    Illegal,

    @SerialName("other")
    Other,
}

/** Where the reported person was met; the gateway's `context` values the app uses. */
@Serializable
enum class ReportContext {
    @SerialName("direct")
    Direct,

    @SerialName("group")
    Group,

    @SerialName("channel")
    Channel,

    @SerialName("profile")
    Profile,
}

/** One message handed to the moderators, readable by them: the reporter chose to share it. */
@Serializable
data class ReportedMessage(
    val id: String,
    @SerialName("sent_at") val sentAt: Long,
    val kind: String,
    val text: String? = null,
)

@Serializable
data class UserReport(
    /** A ULID made by the app; sending the same report again under the same id does not file it twice. */
    val id: String,
    @SerialName("reported_user") val reportedUser: String,
    val reason: ReportReason,
    val context: ReportContext,
    @SerialName("group_id") val groupId: String? = null,
    val note: String? = null,
    val messages: List<ReportedMessage>? = null,
) {
    companion object {
        const val MAX_NOTE = 1_000
        const val MAX_MESSAGES = 5
        const val MAX_TEXT = 2_000
    }
}

/** `POST /v1/reports` (`backend-rs/docs/contract/09-reports-call-links-moderation.md`). */
class ReportClient(private val http: AuthenticatedHttp) {
    /** Throws [com.aether.core.network.http.ApiException] when the gateway refuses, `IOException` when unreachable. */
    suspend fun send(report: UserReport) {
        http.execute(
            HttpRequest(
                "POST",
                http.url("/v1/reports"),
                body = json.encodeToString(UserReport.serializer(), report).encodeToByteArray(),
                contentType = "application/json",
                category = TrafficCategory.SYNC,
            ),
        )
    }

    private companion object {
        val json = Json { explicitNulls = false }
    }
}
