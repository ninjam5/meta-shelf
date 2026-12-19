package dev.questshelf.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** The wall clock the screens read ("2 min ago", retry countdowns). Screenshot tests freeze it. */
val LocalClock = staticCompositionLocalOf<() -> Long> { System::currentTimeMillis }

/**
 * True in screenshot tests: busy indicators are drawn still, so every render of a screen is the
 * same picture. The app animates them.
 */
val LocalStillMotion = staticCompositionLocalOf { false }

/** The current time from [LocalClock], read again every [tickMs], so "just now" and countdowns move on. */
@Composable
fun rememberNow(tickMs: Long = 30_000): Long {
    val clock = LocalClock.current
    val now by produceState(clock(), clock, tickMs) {
        while (true) {
            delay(tickMs)
            value = clock()
        }
    }
    return now
}

/** Height of every progress bar: thick enough to read from across a room in a headset. */
val BarHeight = 8.dp

/** Smallest height of a button, so a controller pointer or a finger hits it. */
val TargetHeight = 48.dp

/** Space between a destructive button and the safe one next to it. */
val DangerGap = 24.dp

/**
 * The app's progress bar, for a measured [fraction] (0 to 1). Material's default track is the
 * theme's green secondary container, which clashes with the blue bar; every bar uses this neutral
 * track instead (the same grey as free space on the Storage page).
 */
@Composable
fun ProgressBar(
    fraction: Float,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    height: Dp = BarHeight,
) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    LinearProgressIndicator(
        progress = { fraction.coerceIn(0f, 1f) },
        modifier = modifier.height(height).clip(RoundedCornerShape(height / 2)),
        color = color,
        trackColor = track,
        strokeCap = StrokeCap.Round,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

/**
 * A bar for a wait whose length cannot be measured. Always shown with text that says what is
 * being waited for. Still in screenshot tests ([LocalStillMotion]).
 */
@Composable
fun BusyBar(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary, height: Dp = BarHeight) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    if (LocalStillMotion.current) {
        // An even, faint bar over the whole width: "busy" without looking like an amount.
        Box(modifier.height(height).clip(RoundedCornerShape(height / 2)).background(color.copy(alpha = 0.3f)))
    } else {
        LinearProgressIndicator(
            modifier = modifier.height(height).clip(RoundedCornerShape(height / 2)),
            color = color,
            trackColor = track,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
        )
    }
}

/** A small spinner for a busy control; still in screenshot tests. */
@Composable
fun Spinner(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    // 20 dp unless the caller sized it (the caller's size comes first and wins).
    val sized = modifier.size(20.dp)
    if (LocalStillMotion.current) {
        CircularProgressIndicator(progress = { 0.3f }, modifier = sized, strokeWidth = 2.5.dp, color = color, trackColor = Color.Transparent)
    } else {
        CircularProgressIndicator(modifier = sized, strokeWidth = 2.5.dp, color = color)
    }
}

/** The main action of a row or page. */
@Composable
fun PrimaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    Button(onClick = onClick, modifier = modifier.heightIn(min = TargetHeight), enabled = enabled, content = content)
}

/** A safe, less important action. */
@Composable
fun SecondaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    OutlinedButton(onClick = onClick, modifier = modifier.heightIn(min = TargetHeight), enabled = enabled, content = content)
}

/** A calm, filled action (Pause, Stop, a state shown as a disabled button). */
@Composable
fun TonalButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    FilledTonalButton(onClick = onClick, modifier = modifier.heightIn(min = TargetHeight), enabled = enabled, content = content)
}

/** A low-emphasis action. */
@Composable
fun QuietButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    TextButton(onClick = onClick, modifier = modifier.heightIn(min = TargetHeight), enabled = enabled, content = content)
}

/**
 * An action that deletes or uninstalls something: outlined in the error colour, so a pointer user
 * sees the risk. Placed [DangerGap] away from the safe action next to it, and always confirmed.
 */
@Composable
fun DangerButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    val error = MaterialTheme.colorScheme.error
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = TargetHeight),
        enabled = enabled,
        border = BorderStroke(1.dp, if (enabled) error.copy(alpha = 0.8f) else error.copy(alpha = 0.3f)),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = error),
        content = content,
    )
}

/** The confirm button of a dialog that deletes or uninstalls: filled in the error colour. */
@Composable
fun DangerConfirmButton(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = TargetHeight),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
        ),
        content = content,
    )
}
