package com.pim.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import com.pim.app.ui.theme.PimTheme

@Composable
fun PimFloatingSurface(
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(PimTheme.dimensions.borderWidth, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = PimTheme.dimensions.floatingElevation,
        content = content
    )
}
