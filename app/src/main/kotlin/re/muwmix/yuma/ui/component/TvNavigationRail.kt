/*
 * YumaPlayer (2026) | Modified work by MuwMix
 * ArchiveTune (2026) | Original work by © Rukamori
 * GPL-3.0 License | Contributors: see git history
 */

package re.muwmix.yuma.ui.component

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import re.muwmix.yuma.R
import re.muwmix.yuma.ui.screens.Screens

@Composable
fun TvNavigationRail(
    items: List<Screens>,
    selectedItemRoute: String?,
    modifier: Modifier = Modifier,
    firstItemFocusRequester: FocusRequester? = null,
    contentFocusRequester: FocusRequester? = null,
    onSettingsClick: (() -> Unit)? = null,
    onItemClick: (Screens) -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxHeight(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxHeight()
                    .padding(horizontal = 12.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            items.forEachIndexed { index, screen ->
                TvNavigationRailItem(
                    titleId = screen.titleId,
                    iconIdActive = screen.iconIdActive,
                    iconIdInactive = screen.iconIdInactive,
                    selected = selectedItemRoute == screen.route,
                    modifier =
                        Modifier
                            .then(
                                if (index == 0 && firstItemFocusRequester != null) {
                                    Modifier.focusRequester(firstItemFocusRequester)
                                } else {
                                    Modifier
                                },
                            ).then(
                                if (contentFocusRequester != null) {
                                    Modifier.focusProperties {
                                        right = contentFocusRequester
                                    }
                                } else {
                                    Modifier
                                },
                            ),
                    onClick = { onItemClick(screen) },
                )
            }

            if (onSettingsClick != null) {
                Spacer(modifier = Modifier.weight(1f))
                TvNavigationRailItem(
                    titleId = R.string.settings,
                    iconIdActive = R.drawable.settings,
                    iconIdInactive = R.drawable.settings,
                    selected = selectedItemRoute == "settings",
                    modifier =
                        if (contentFocusRequester != null) {
                            Modifier.focusProperties {
                                right = contentFocusRequester
                            }
                        } else {
                            Modifier
                        },
                    onClick = onSettingsClick,
                )
            }
        }
    }
}

@Composable
private fun TvNavigationRailItem(
    @StringRes titleId: Int,
    @DrawableRes iconIdActive: Int,
    @DrawableRes iconIdInactive: Int,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused = interactionSource.collectIsFocusedAsState().value
    val scale by animateFloatAsState(
        targetValue = if (focused) 1.05f else 1f,
        animationSpec =
            spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMediumLow,
            ),
        label = "tvRailScale",
    )
    val containerColor by animateColorAsState(
        targetValue =
            when {
                focused -> MaterialTheme.colorScheme.secondaryContainer
                selected -> MaterialTheme.colorScheme.surfaceContainerHighest
                else -> MaterialTheme.colorScheme.surfaceContainerLow
            },
        label = "tvRailContainer",
    )
    val contentColor by animateColorAsState(
        targetValue =
            when {
                focused -> MaterialTheme.colorScheme.onSecondaryContainer
                selected -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        label = "tvRailContent",
    )
    val shape = RoundedCornerShape(22.dp)

    Column(
        modifier =
            modifier
                .scale(scale)
                .width(92.dp)
                .clip(shape)
                .background(containerColor)
                .then(
                    if (focused) {
                        Modifier.border(2.5.dp, MaterialTheme.colorScheme.primary, shape)
                    } else {
                        Modifier.border(1.dp, Color.Transparent, shape)
                    },
                )
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyUp) return@onKeyEvent false
                    when (event.key) {
                        Key.DirectionCenter,
                        Key.Enter,
                        Key.NumPadEnter,
                        -> {
                            onClick()
                            true
                        }

                        else -> false
                    }
                }.clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Tab,
                    onClick = onClick,
                ).padding(horizontal = 10.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier.size(26.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(if (selected || focused) iconIdActive else iconIdInactive),
                contentDescription = stringResource(titleId),
                tint = contentColor,
            )
        }
        Text(
            text = stringResource(titleId),
            color = contentColor,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
