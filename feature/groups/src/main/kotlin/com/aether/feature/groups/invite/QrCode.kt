package com.aether.feature.groups.invite

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** A QR code's modules (row-major, `true` = dark), computed off the main thread. */
@Immutable
class QrMatrix(val size: Int, private val bits: BooleanArray) {
    operator fun get(x: Int, y: Int): Boolean = bits[y * size + x]

    companion object {
        /** High error correction leaves room for the centre badge without breaking scanning. */
        fun encode(text: String): QrMatrix {
            val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.H, EncodeHintType.MARGIN to 0)
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
            val size = matrix.width
            val bits = BooleanArray(size * size) { matrix[it % size, it / size] }
            return QrMatrix(size, bits)
        }
    }
}

/**
 * Branded QR: rounded accent modules on a light tile (always light so every scanner can read it) with a brushed
 * champagne-gold hairline rim and the group's badge in the centre.
 */
@Composable
fun BrandedQrCode(
    matrix: QrMatrix,
    color: Color,
    description: String,
    modifier: Modifier = Modifier,
    size: Dp = 240.dp,
    badge: @Composable () -> Unit = {},
) {
    val shape = RoundedCornerShape(28.dp)
    Box(
        modifier
            .clip(shape)
            .background(Color.White)
            .border(1.25.dp, AetherTheme.colors.specularHighlight.copy(alpha = 0.55f), shape)
            .padding(18.dp)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size)) {
            val cell = this.size.width / matrix.size
            val radius = CornerRadius(cell * MODULE_ROUNDING)
            val badgeCells = (matrix.size * BADGE_FRACTION).toInt()
            val from = (matrix.size - badgeCells) / 2
            val range = from until from + badgeCells
            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (!matrix[x, y] || (x in range && y in range)) continue
                    drawRoundRect(color, Offset(x * cell, y * cell), Size(cell, cell), radius)
                }
            }
        }
        badge()
    }
}

private const val MODULE_ROUNDING = 0.38f
private const val BADGE_FRACTION = 0.22f
