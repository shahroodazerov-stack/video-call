package com.aether.feature.groups.invite

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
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
 * The invitation as a code. It is always dark on white and never tinted, so that every scanner can read it; the
 * middle is kept free for the group's own bubble.
 */
@Composable
fun GroupQrCode(
    matrix: QrMatrix,
    description: String,
    modifier: Modifier = Modifier,
    size: Dp = 240.dp,
    badge: @Composable () -> Unit = {},
) {
    Box(
        modifier
            .squish(rememberPress(), give = Give.Firm)
            .background(Color.White, RoundedCornerShape(40.dp))
            .padding(22.dp)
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
                    drawRoundRect(DarkModules, Offset(x * cell, y * cell), Size(cell, cell), radius)
                }
            }
        }
        badge()
    }
}

private val DarkModules = Color(0xFF0B1020)
private const val MODULE_ROUNDING = 0.38f
private const val BADGE_FRACTION = 0.22f
