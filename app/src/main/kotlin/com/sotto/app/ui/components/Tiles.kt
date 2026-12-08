package com.sotto.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.sotto.app.ui.theme.SottoColors
import com.sotto.app.ui.theme.TilesShape

/**
 * Rows that belong together, each on its own tile ([tile]), 2dp apart. The group's outer corners
 * are large, the corners between tiles small: the group is clipped to [TilesShape.group] and
 * every tile to [TilesShape.tile], so a row needn't know where in the group it is.
 */
@Composable
fun TileGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(TilesShape.group),
        verticalArrangement = Arrangement.spacedBy(TilesShape.gap),
        content = content,
    )
}

/** A row's tile in a [TileGroup]: the card colour on the small-cornered tile shape. Pass `SottoTheme.colors`. */
fun Modifier.tile(colors: SottoColors): Modifier = fillMaxWidth().clip(TilesShape.tile).background(colors.card)

/** A row's icon on a round circle a shade darker than its tile (the background's tone). */
@Composable
fun IconCircle(
    icon: ImageVector,
    colors: SottoColors,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    size: Dp = 40.dp,
) {
    Box(
        Modifier.size(size).clip(CircleShape).background(colors.iconCircle),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size / 2))
    }
}

/**
 * A row's tile in a lazy list, where one [TileGroup] can't wrap the rows: the group's large
 * corners on the [first] and [last] rows, small ones between, 2dp apart, 16dp from the edges.
 */
fun Modifier.listTile(first: Boolean, last: Boolean, colors: SottoColors): Modifier {
    val outer = 24.dp
    val inner = 6.dp
    val shape = RoundedCornerShape(
        topStart = if (first) outer else inner, topEnd = if (first) outer else inner,
        bottomStart = if (last) outer else inner, bottomEnd = if (last) outer else inner,
    )
    return fillMaxWidth()
        .padding(start = 16.dp, end = 16.dp, bottom = if (last) 0.dp else TilesShape.gap)
        .clip(shape)
        .background(colors.card)
}
