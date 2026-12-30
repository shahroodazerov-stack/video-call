package com.aether.core.designsystem.controls

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.SculptedText
import com.aether.core.designsystem.theme.AetherTheme

/**
 * Top of a screen: a way back, the name of the place in inflated letters and up to three pebbles. There is no bar
 * behind it; the page fades out before it gets here.
 */
@Composable
fun AetherHeader(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    subtitle: String? = null,
    titleSize: TextUnit = if (onBack == null) 44.sp else 30.sp,
    backModifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (onBack != null) BackPebble(onBack, backModifier)
        Column(Modifier.weight(1f)) {
            SculptedText(title, size = titleSize, heading = true)
            if (!subtitle.isNullOrEmpty()) {
                Text(
                    subtitle,
                    style = AetherTheme.typography.bodySmall,
                    color = AetherTheme.colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

/** The way back, the same pebble everywhere. */
@Composable
fun BackPebble(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String = stringResource(R.string.aether_navigate_back),
    style: PebbleStyle = PebbleStyle.Quiet,
) {
    AetherPebble(onClick = onClick, contentDescription = contentDescription, modifier = modifier, size = 48.dp, style = style) {
        Icon(AetherIcon.Back.image, contentDescription = null, modifier = Modifier.size(21.dp))
    }
}
