package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R

/**
 * Official user-supplied MYRAA AI emblem (`R.drawable.ic_myraa_official`).
 * Always preserves exact aspect ratio, colors, rounded emblem geometry, and identity
 * across both dark and light Material 3 themes without cropping or distortion.
 */
@Composable
fun MyraaBrandIcon(
    size: Dp,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(size * 0.24f),
    contentDescription: String = "MYRAA AI Official Icon",
    showThemeFrame: Boolean = true,
    testTag: String? = null
) {
    val colors = MaterialTheme.colorScheme
    val baseMod = modifier
        .size(size)
        .aspectRatio(1f)
        .let { if (testTag != null) it.testTag(testTag) else it }

    if (showThemeFrame) {
        Surface(
            modifier = baseMod,
            shape = shape,
            color = Color(0xFF131522),
            tonalElevation = 4.dp,
            shadowElevation = if (size >= 48.dp) 6.dp else 2.dp,
            border = BorderStroke(
                width = if (size >= 48.dp) 1.5.dp else 1.dp,
                color = colors.outlineVariant.copy(alpha = 0.75f)
            )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF131522))
                    .padding(if (size >= 64.dp) 3.dp else 1.5.dp),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_myraa_official),
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(shape)
                )
            }
        }
    } else {
        Image(
            painter = painterResource(id = R.drawable.ic_myraa_official),
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            modifier = baseMod.clip(shape)
        )
    }
}
