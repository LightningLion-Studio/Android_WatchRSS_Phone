package com.lightningstudio.watchrss.phone.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

internal val TopBarScanIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "TopBarScanIcon",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        val strokeColor = SolidColor(Color.Black)
        val strokeWidth = 2.0f

        // Top-left rounded viewfinder corner
        path(
            stroke = strokeColor,
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(4f, 8.5f)
            verticalLineTo(6.5f)
            quadTo(4f, 4f, 6.5f, 4f)
            horizontalLineTo(8.5f)
        }

        // Top-right rounded viewfinder corner
        path(
            stroke = strokeColor,
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(15.5f, 4f)
            horizontalLineTo(17.5f)
            quadTo(20f, 4f, 20f, 6.5f)
            verticalLineTo(8.5f)
        }

        // Bottom-right rounded viewfinder corner
        path(
            stroke = strokeColor,
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(20f, 15.5f)
            verticalLineTo(17.5f)
            quadTo(20f, 20f, 17.5f, 20f)
            horizontalLineTo(15.5f)
        }

        // Bottom-left rounded viewfinder corner
        path(
            stroke = strokeColor,
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(8.5f, 20f)
            horizontalLineTo(6.5f)
            quadTo(4f, 20f, 4f, 17.5f)
            verticalLineTo(15.5f)
        }

        // Centered horizontal scan line
        path(
            stroke = strokeColor,
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(5f, 12f)
            horizontalLineTo(19f)
        }
    }.build()
}
