package com.aether.core.sync.mesh

/** Category of an offline, zero-cloud, Play-Services-free AI pack shareable over Bluetooth / Wi-Fi Direct. */
enum class OfflinePackKind(val label: String) {
    ASR_SPEECH("بازشناسی گفتار بی‌نیاز از شبکه (۳۲۰ بیت بر ثانیه)"),
    TTS_VOICE("گوینده گفتار فارسی و بیگانه درون‌دستگاهی"),
    SPEECH_ENHANCER("بهبودگر هوشمند صدای فوق‌فشرده"),
    FACE_LANDMARKER("ردیاب مستقل نگاره چهره"),
}

/** Pinned metadata for one offline AI pack. Every P2P-received pack MUST match [sha256Hex] before install. */
data class OfflineAiPackSpec(
    val id: String,
    val title: String,
    val language: String,
    val kind: OfflinePackKind,
    val sha256Hex: String,
    val expectedBytes: Long,
    val allowCustomDigestForLocalBundle: Boolean = false,
)

/**
 * Authoritative catalog of offline AI packs shareable over Aether's Play-Services-free P2P mesh.
 *
 * Vosk Persian (`fa`) and English (`en`) SHA-256 digests match `VoskModelCatalog` in `:core:media`.
 */
object OfflineAiPackCatalog {
    val packs: List<OfflineAiPackSpec> = listOf(
        OfflineAiPackSpec(
            id = "vosk-model-small-fa-0.42",
            title = "بازشناسی گفتار فارسی درون‌دستگاهی",
            language = "fa",
            kind = OfflinePackKind.ASR_SPEECH,
            sha256Hex = "977cb5faa538f3a835ccfd35f5f6d8284b5c450b89c700b9bd4736b66536ad46",
            expectedBytes = 53_431_220L,
        ),
        OfflineAiPackSpec(
            id = "vosk-model-small-en-us-0.15",
            title = "بازشناسی گفتار دوزبانه درون‌دستگاهی",
            language = "en",
            kind = OfflinePackKind.ASR_SPEECH,
            sha256Hex = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498",
            expectedBytes = 41_205_931L,
        ),
        OfflineAiPackSpec(
            id = "aether-tts-piper-fa-en-v1",
            title = "بسته گوینده گفتار درون‌دستگاهی",
            language = "fa,en",
            kind = OfflinePackKind.TTS_VOICE,
            sha256Hex = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            expectedBytes = 18_500_000L,
            allowCustomDigestForLocalBundle = true,
        ),
        OfflineAiPackSpec(
            id = "aether-speech-enhancer-v1",
            title = "بهبودگر هوشمند صدای فوق‌فشرده",
            language = "all",
            kind = OfflinePackKind.SPEECH_ENHANCER,
            sha256Hex = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            expectedBytes = 9_200_000L,
            allowCustomDigestForLocalBundle = true,
        ),
        OfflineAiPackSpec(
            id = "aether-face-landmarker-v1",
            title = "ردیاب مستقل نگاره چهره",
            language = "all",
            kind = OfflinePackKind.FACE_LANDMARKER,
            sha256Hex = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            expectedBytes = 5_400_000L,
            allowCustomDigestForLocalBundle = true,
        ),
    )

    fun byId(id: String): OfflineAiPackSpec? = packs.firstOrNull { it.id == id }
}
