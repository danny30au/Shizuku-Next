package moe.shizuku.manager.ui.component

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * Text that shrinks to fit the width its parent gives it.
 *
 * The alternative is wrapping, which is what turns a one-word label into a column of
 * letters when the font is wide. The font size is resolved synchronously with a text
 * measurer before composition commits to a size, avoiding multi-frame layout loops while
 * still honoring custom system fonts and font scales. Existing line breaks are kept; only
 * an extra line beyond [maxLines] shrinks it.
 *
 * [maxFontScale] caps how much a large system font can grow the label, so a fixed layout
 * keeps the same number of lines instead of leaving each label at a different size.
 */
@Composable
fun AutoSizeText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    textAlign: TextAlign? = null,
    maxLines: Int = 1,
    minFontSize: TextUnit = 8.sp,
    maxFontScale: Float = 1.2f,
    fillWidth: Boolean = true
) {
    val textMeasurer = rememberTextMeasurer()
    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current
        val fontScale = density.fontScale
        val baseSize = if (style.fontSize != TextUnit.Unspecified) style.fontSize.value else 16f
        val cappedBaseSize = if (fontScale > maxFontScale) {
            baseSize * maxFontScale / fontScale
        } else {
            baseSize
        }
        val minSp = minFontSize.value
        val startSp = cappedBaseSize.coerceAtLeast(minSp)
        val maxWidthPx = constraints.maxWidth
        val hasBoundedWidth = constraints.hasBoundedWidth
        val softWrap = maxLines > 1

        val fittedSize = remember(
            text,
            style,
            maxLines,
            minSp,
            startSp,
            maxWidthPx,
            hasBoundedWidth,
            density,
            textMeasurer
        ) {
            if (!hasBoundedWidth || text.isEmpty() || startSp <= minSp || maxWidthPx <= 0) {
                startSp.sp
            } else {
                val measureConstraints = Constraints(maxWidth = maxWidthPx)
                val firstLayout = textMeasurer.measure(
                    text = text,
                    style = style.copy(fontSize = startSp.sp),
                    maxLines = maxLines,
                    softWrap = softWrap,
                    overflow = TextOverflow.Clip,
                    constraints = measureConstraints
                )
                if (!firstLayout.hasVisualOverflow) {
                    startSp.sp
                } else {
                    // Search downward in 1sp increments using binary search, mirroring prior step behavior
                    // without triggering multi-frame onTextLayout recomposition cycles.
                    val totalSteps = (startSp - minSp).toInt().coerceAtLeast(0)
                    var low = 0
                    var high = totalSteps
                    var bestSp = minSp
                    while (low <= high) {
                        val mid = (low + high) ushr 1
                        val candidateSp = (minSp + mid).coerceAtMost(startSp)
                        val result = textMeasurer.measure(
                            text = text,
                            style = style.copy(fontSize = candidateSp.sp),
                            maxLines = maxLines,
                            softWrap = softWrap,
                            overflow = TextOverflow.Clip,
                            constraints = measureConstraints
                        )
                        if (!result.hasVisualOverflow) {
                            bestSp = candidateSp
                            low = mid + 1
                        } else {
                            high = mid - 1
                        }
                    }
                    bestSp.sp
                }
            }
        }

        Text(
            text = text,
            modifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier,
            style = style.copy(fontSize = fittedSize),
            color = color,
            textAlign = textAlign,
            maxLines = maxLines,
            softWrap = softWrap,
            overflow = TextOverflow.Clip
        )
    }
}
