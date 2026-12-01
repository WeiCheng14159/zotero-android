package org.zotero.android.screens.reader.readaloud

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.zotero.android.uicomponents.Drawables
import org.zotero.android.uicomponents.Strings

/**
 * Read Aloud player docked under the reader's top bar. Shows a full player while the top bar
 * is visible, and collapses to a one-line mini player when the reader is in full screen.
 */
@Composable
internal fun ReadAloudPlayerBar(
    state: ReadAloudState,
    controller: ReadAloudController,
    compact: Boolean,
) {
    // While the bar animates out after closing, keep showing what was there.
    var shownLayout by remember { mutableStateOf(PlayerLayout.full) }
    if (state.isVisible) {
        shownLayout = PlayerLayout.of(state, compact)
    }
    AnimatedVisibility(
        visible = state.isVisible,
        enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
        exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = if (compact) {
                    // Full screen hides the system bars; stay clear of them when they are swiped in.
                    Modifier.windowInsetsPadding(
                        WindowInsets.statusBarsIgnoringVisibility
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top)
                    )
                } else {
                    Modifier
                }
            ) {
                AnimatedContent(
                    targetState = shownLayout,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "readAloudPlayer",
                ) { layout ->
                    when (layout) {
                        PlayerLayout.preparing -> PreparingRow(onClose = controller::close)
                        PlayerLayout.failed -> ErrorRow(
                            error = state.error ?: ReadAloudError.unavailable,
                            onRetry = controller::togglePlayPause,
                            onClose = controller::close,
                        )
                        PlayerLayout.compact -> CompactPlayer(state = state, controller = controller)
                        PlayerLayout.full -> FullPlayer(state = state, controller = controller)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

private enum class PlayerLayout {
    preparing, failed, compact, full;

    companion object {
        fun of(state: ReadAloudState, compact: Boolean): PlayerLayout = when {
            state.phase == ReadAloudPhase.preparing -> preparing
            state.phase == ReadAloudPhase.failed -> failed
            compact -> PlayerLayout.compact
            else -> full
        }
    }
}

@Composable
private fun FullPlayer(state: ReadAloudState, controller: ReadAloudController) {
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val shownFraction = dragFraction ?: state.progress
    val shownElapsed = dragFraction?.let(controller::previewElapsedMs) ?: state.elapsedMs
    val positionDescription = stringResource(Strings.read_aloud_position)

    Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TimeLabel(ReadAloudText.formatDuration(shownElapsed), TextAlign.Start)
            Slider(
                value = shownFraction,
                onValueChange = { dragFraction = it },
                onValueChangeFinished = {
                    dragFraction?.let(controller::seekTo)
                    dragFraction = null
                },
                enabled = state.hasContent,
                colors = SliderDefaults.colors(
                    inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(32.dp)
                    .padding(horizontal = 8.dp)
                    .semantics { contentDescription = positionDescription },
            )
            TimeLabel(
                "-" + ReadAloudText.formatDuration((state.totalMs - shownElapsed).coerceAtLeast(0L)),
                TextAlign.End,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                val speedText = ReadAloudText.formatSpeed(state.speed)
                val speedDescription = stringResource(Strings.read_aloud_speed) + " " + speedText
                TextButton(
                    onClick = controller::cycleSpeed,
                    modifier = Modifier.semantics { contentDescription = speedDescription },
                ) {
                    Text(text = speedText, style = MaterialTheme.typography.labelLarge)
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PlayerIconButton(Drawables.read_aloud_previous, Strings.read_aloud_previous, controller::previous)
                PlayPauseButton(state = state, onClick = controller::togglePlayPause, size = 52)
                PlayerIconButton(Drawables.read_aloud_next, Strings.read_aloud_next, controller::next)
            }
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                PlayerIconButton(Drawables.read_aloud_close, Strings.read_aloud_close, controller::close)
            }
        }
    }
}

@Composable
private fun CompactPlayer(state: ReadAloudState, controller: ReadAloudController) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        PlayPauseButton(state = state, onClick = controller::togglePlayPause, size = 40)
        Spacer(modifier = Modifier.width(12.dp))
        LinearProgressIndicator(
            progress = { state.progress },
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            drawStopIndicator = {},
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(12.dp))
        TimeLabel(
            "-" + ReadAloudText.formatDuration((state.totalMs - state.elapsedMs).coerceAtLeast(0L)),
            TextAlign.End,
        )
        PlayerIconButton(Drawables.read_aloud_close, Strings.read_aloud_close, controller::close)
    }
}

@Composable
private fun PreparingRow(onClose: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
    ) {
        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = stringResource(Strings.read_aloud_preparing),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        PlayerIconButton(Drawables.read_aloud_close, Strings.read_aloud_close, onClose)
    }
}

@Composable
private fun ErrorRow(error: ReadAloudError, onRetry: () -> Unit, onClose: () -> Unit) {
    val message = when (error) {
        ReadAloudError.unavailable -> Strings.read_aloud_error_unavailable
        ReadAloudError.noText -> Strings.read_aloud_error_no_text
        ReadAloudError.noVoice -> Strings.read_aloud_error_no_voice
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Text(
            text = stringResource(message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (error != ReadAloudError.noText) {
            TextButton(onClick = onRetry) {
                Text(stringResource(Strings.read_aloud_retry))
            }
        }
        PlayerIconButton(Drawables.read_aloud_close, Strings.read_aloud_close, onClose)
    }
}

@Composable
private fun PlayPauseButton(state: ReadAloudState, onClick: () -> Unit, size: Int) {
    val (icon, label) = when (state.phase) {
        ReadAloudPhase.playing -> Drawables.read_aloud_pause to Strings.read_aloud_pause
        ReadAloudPhase.finished -> Drawables.read_aloud_replay to Strings.read_aloud_replay
        else -> Drawables.read_aloud_play to Strings.read_aloud_play
    }
    FilledIconButton(
        onClick = onClick,
        enabled = state.hasContent,
        colors = IconButtonDefaults.filledIconButtonColors(),
        modifier = Modifier.size(size.dp),
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = stringResource(label),
            modifier = Modifier.size((size * 0.55f).dp),
        )
    }
}

@Composable
private fun PlayerIconButton(@DrawableRes icon: Int, @StringRes label: Int, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            painter = painterResource(icon),
            contentDescription = stringResource(label),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TimeLabel(text: String, align: TextAlign) {
    Text(
        text = text,
        textAlign = align,
        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        modifier = Modifier.widthIn(min = 44.dp),
    )
}
