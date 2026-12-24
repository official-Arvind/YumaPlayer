/*
 * YumaPlayer (2026) | Original work by MuwMix
 * https://github.com/MuwMx/YumaPlayer
 * GPL-3.0 License | Contributors: see git history
 */

package re.muwmix.yuma.ui.player.player_0

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

/**
 * Custom single-pass Layout for the full-screen player.
 * Uses a 2-pane side-by-side layout on landscape/TV screens so cover artwork and controls
 * fit cleanly without clipping on 1280x720 (961x541dp) TV displays.
 *
 * Slot order: toolbar (0), cover (1), controls (2), inlineLyrics (3).
 */
@Composable
fun PlayerLayout(
    modifier: Modifier = Modifier,
    toolbar: @Composable () -> Unit,
    cover: @Composable () -> Unit,
    controls: @Composable () -> Unit,
    inlineLyrics: @Composable () -> Unit = {},
) {
    Layout(
        content = {
            toolbar()
            cover()
            controls()
            inlineLyrics()
        },
        modifier = modifier,
        measurePolicy = MeasurePolicy { measurables, constraints ->
            check(measurables.size == 4) {
                "PlayerLayout expects exactly 4 root children: toolbar, cover, controls, inlineLyrics"
            }

            val toolbarMeasurable      = measurables[0]
            val coverMeasurable        = measurables[1]
            val controlsMeasurable     = measurables[2]
            val inlineLyricsMeasurable = measurables[3]

            val maxW = constraints.maxWidth
            val maxH = constraints.maxHeight
            val isLandscape = maxW > maxH && maxW >= 600.dp.roundToPx()

            val toolbarPlaceable = toolbarMeasurable.measure(
                Constraints(
                    minWidth  = 0,
                    maxWidth  = maxW,
                    minHeight = 0,
                    maxHeight = maxH,
                )
            )
            val toolbarH = toolbarPlaceable.height

            if (isLandscape) {
                val bodyH = (maxH - toolbarH).coerceAtLeast(0)
                val outerPad = 24.dp.roundToPx()
                val gutter = 20.dp.roundToPx()
                val leftPaneW = ((maxW - outerPad * 2 - gutter) * 0.42f).toInt().coerceAtLeast(0)
                val rightPaneW = (maxW - outerPad * 2 - gutter - leftPaneW).coerceAtLeast(0)

                val coverSide = minOf(leftPaneW, (bodyH - 24.dp.roundToPx()).coerceAtLeast(0)).coerceAtLeast(0)
                val coverPlaceable = coverMeasurable.measure(Constraints.fixed(coverSide, coverSide))

                val controlsPlaceable = controlsMeasurable.measure(
                    Constraints(
                        minWidth  = 0,
                        maxWidth  = rightPaneW,
                        minHeight = 0,
                        maxHeight = bodyH,
                    )
                )

                val inlineLyricsPlaceable = inlineLyricsMeasurable.measure(
                    Constraints(
                        minWidth  = 0,
                        maxWidth  = leftPaneW,
                        minHeight = 0,
                        maxHeight = bodyH,
                    )
                )

                val toolbarX = (maxW - toolbarPlaceable.width) / 2
                val coverX = outerPad + (leftPaneW - coverPlaceable.width) / 2
                val coverY = toolbarH + (bodyH - coverPlaceable.height) / 2
                val controlsX = outerPad + leftPaneW + gutter + (rightPaneW - controlsPlaceable.width) / 2
                val controlsY = toolbarH + (bodyH - controlsPlaceable.height) / 2
                val inlineLyricsX = outerPad + (leftPaneW - inlineLyricsPlaceable.width) / 2
                val inlineLyricsY = (coverY + coverPlaceable.height - inlineLyricsPlaceable.height - 8.dp.roundToPx())
                    .coerceAtLeast(toolbarH)

                layout(maxW, maxH) {
                    coverPlaceable.placeRelative(x = coverX, y = coverY)
                    inlineLyricsPlaceable.placeRelative(x = inlineLyricsX, y = inlineLyricsY)
                    controlsPlaceable.placeRelative(x = controlsX, y = controlsY)
                    toolbarPlaceable.placeRelative(x = toolbarX, y = 0)
                }
            } else {
                val controlsPlaceable = controlsMeasurable.measure(
                    Constraints(
                        minWidth  = 0,
                        maxWidth  = maxW,
                        minHeight = 0,
                        maxHeight = (maxH - toolbarH).coerceAtLeast(0),
                    )
                )
                val controlsH = controlsPlaceable.height
                val availableCoverH = (maxH - toolbarH - controlsH).coerceAtLeast(0)
                val coverSide = minOf(maxW, availableCoverH)
                val coverPlaceable = coverMeasurable.measure(Constraints.fixed(coverSide, coverSide))
                val coverH = coverPlaceable.height

                val inlineLyricsPlaceable = inlineLyricsMeasurable.measure(
                    Constraints(
                        minWidth  = 0,
                        maxWidth  = maxW,
                        minHeight = 0,
                        maxHeight = maxH,
                    )
                )

                val toolbarX      = (maxW - toolbarPlaceable.width) / 2
                val coverX        = (maxW - coverPlaceable.width) / 2
                val coverY        = toolbarH + (availableCoverH - coverH) / 2
                val controlsX     = (maxW - controlsPlaceable.width) / 2
                val controlsY     = maxH - controlsH
                val inlineLyricsX = (maxW - inlineLyricsPlaceable.width) / 2
                val inlineLyricsBottomMargin = 4.dp.roundToPx()
                val inlineLyricsY = (controlsY - inlineLyricsPlaceable.height - inlineLyricsBottomMargin)
                    .coerceAtLeast(coverY)

                layout(maxW, maxH) {
                    coverPlaceable.placeRelative(x = coverX, y = coverY)
                    inlineLyricsPlaceable.placeRelative(x = inlineLyricsX, y = inlineLyricsY)
                    controlsPlaceable.placeRelative(x = controlsX, y = controlsY)
                    toolbarPlaceable.placeRelative(x = toolbarX, y = 0)
                }
            }
        }
    )
}
