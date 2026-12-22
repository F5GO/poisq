package app.poisq.android

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Громкость колонки Music Assistant поверх обложки, у правого края, — системный вертикальный ползунок Material 3.
 * В покое он узкий; при касании раскрывается, а через секунду после отпускания сворачивается.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CastVolumePill(volume: Int, height: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier, onChange: (Int) -> Unit) {
    val state = remember { SliderState(volume.toFloat(), trackRange = 0f..100f) }
    val source = remember { MutableInteractionSource() }
    val dragged by source.collectIsDraggedAsState()
    val pressed by source.collectIsPressedAsState()
    val touched = dragged || pressed
    var expanded by remember { mutableStateOf(false) }
    val send by rememberUpdatedState(onChange)
    // 1,2 с — примерно как у системной громкости.
    LaunchedEffect(touched) { if (touched) expanded = true else { delay(1200); expanded = false } }
    // Громкость, пришедшая с колонки; во время касания главный — палец.
    LaunchedEffect(volume) { if (!touched) state.value = volume.toFloat() }
    val width by animateDpAsState(if (expanded) 40.dp else 12.dp, MaterialTheme.motionScheme.fastSpatialSpec(), label = "width")
    VerticalSlider(
        state, { state.value = it; send(it.toInt()) }, modifier.height(height).semanticsSlider(stringResource(R.string.speaker_volume)), topToBottom = false, interactionSource = source,
        thumb = { if (expanded) SliderDefaults.Thumb(source, isVertical = true, thumbSize = androidx.compose.ui.unit.DpSize(48.dp, 4.dp)) },
        track = { SliderDefaults.Track(it, trackCornerSize = width / 2, modifier = Modifier.width(width), thumbTrackGapSize = if (expanded) 6.dp else 0.dp, drawStopIndicator = null) },
    )
}
