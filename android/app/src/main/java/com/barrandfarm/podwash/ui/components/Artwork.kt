package com.barrandfarm.podwash.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage

/**
 * Show or episode artwork. The placeholder icon is drawn underneath, so it shows while the
 * image loads, when there is no URL, and when the load fails (offline, cleartext, 404).
 * Images are cached in memory and on disk by the app's Coil loader ([ArtworkImageLoader]).
 */
@Composable
fun Artwork(
    url: String?,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 8.dp,
    iconSize: Dp = 24.dp,
    placeholder: ImageVector = Icons.Filled.Mic,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest
) {
    Surface(shape = RoundedCornerShape(cornerRadius), color = containerColor, modifier = modifier) {
        Box(contentAlignment = Alignment.Center) {
            Icon(placeholder, contentDescription = null, modifier = Modifier.size(iconSize))
            if (!url.isNullOrBlank()) {
                AsyncImage(
                    model = url,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().testTag("artworkImage")
                )
            }
        }
    }
}
