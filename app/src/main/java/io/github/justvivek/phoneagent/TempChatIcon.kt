// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * PhoneAgent's symbol for a temporary chat: a hat over a pair of glasses
 * (incognito), drawn as outlines on a 24-unit grid.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun TempChatIcon(color: Color, size: Dp = 24.dp, filled: Boolean = false, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) {
        val u = this.size.minDimension / 24f
        val line = Stroke(width = 1.9f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Hat crown.
        val crown = Path().apply {
            moveTo(7.6f * u, 9.4f * u)
            lineTo(8.8f * u, 3.6f * u)
            lineTo(15.2f * u, 3.6f * u)
            lineTo(16.4f * u, 9.4f * u)
        }
        drawPath(crown, color, style = line)
        // Brim.
        drawOval(color, topLeft = Offset(3f * u, 8.3f * u), size = Size(18f * u, 3.4f * u), style = line)
        // Glasses: two lenses and the bridge.
        drawCircle(color, radius = 3.3f * u, center = Offset(7.6f * u, 17.6f * u), style = line)
        drawCircle(color, radius = 3.3f * u, center = Offset(16.4f * u, 17.6f * u), style = line)
        drawLine(color, Offset(10.9f * u, 17.2f * u), Offset(13.1f * u, 17.2f * u),
            strokeWidth = 1.9f * u, cap = StrokeCap.Round)
    }
}
