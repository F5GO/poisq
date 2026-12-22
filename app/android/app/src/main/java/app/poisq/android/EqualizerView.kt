package app.poisq.android

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import app.poisq.playback.EQBand
import app.poisq.playback.EQPreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow

/** Встроенные пресеты названы на языке интерфейса, свои — как назвал человек. */
private val presetTitles = mapOf(
    "Flat" to R.string.flat, "Bass Boost" to R.string.bass_boost, "Bass Reducer" to R.string.bass_reducer, "Treble Boost" to R.string.treble_boost, "Treble Reducer" to R.string.treble_reducer,
    "Vocal Boost" to R.string.vocal_boost, "Loudness" to R.string.loudness, "V-Shape" to R.string.v_shape, "Rock" to R.string.rock, "Metal" to R.string.metal, "Pop" to R.string.pop, "Hip-Hop" to R.string.hip_hop,
    "Electronic" to R.string.electronic, "Dance" to R.string.dance, "Jazz" to R.string.jazz, "Classical" to R.string.classical, "Acoustic" to R.string.acoustic, "R&B" to R.string.r_b, "Latin" to R.string.latin,
    "Piano" to R.string.piano, "Late Night" to R.string.late_night, "Small Speakers" to R.string.small_speakers, "Spoken Word" to R.string.spoken_word, "Deep" to R.string.deep, "Lounge" to R.string.lounge,
    "Warm" to R.string.warm, "Bright" to R.string.bright,
)

@Composable
fun presetName(name: String, builtIn: Boolean): String = when {
    builtIn -> presetTitles[name]?.let { stringResource(it) } ?: name
    name == "Custom" -> stringResource(R.string.custom)
    else -> name
}

private val EQPreset.Category.title: Int
    get() = when (this) {
        EQPreset.Category.Basic -> R.string.basic
        EQPreset.Category.Genre -> R.string.genres
        EQPreset.Category.Situation -> R.string.situations
        EQPreset.Category.Headphone -> R.string.headphones
        EQPreset.Category.Custom -> R.string.mine
    }

private fun label(f: Float): String = if (f >= 1000) "${(f / 1000).toInt()}k" else "${f.toInt()}"

/**
 * Эквалайзер: включение, пресеты по категориям, кривая отклика, десять полос, предусилитель,
 * автоподбор по жанру, свои пресеты и импорт профилей коррекции наушников (AutoEq).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EqualizerView(onClose: () -> Unit) {
    val eq = AppModel.shared.equalizer
    val context = LocalContext.current
    val haptic = rememberHaptic()
    val scope = rememberCoroutineScope()
    var category by remember { mutableStateOf(eq.preset(eq.selectedId)?.category ?: EQPreset.Category.Basic) }
    var saving by remember { mutableStateOf(false) }
    var importFailed by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val preset = withContext(Dispatchers.IO) { readProfile(context, uri) }
            if (preset != null) { eq.addImported(preset); category = EQPreset.Category.Headphone } else importFailed = true
        }
    }

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.equalizer)) }, navigationIcon = { BackButton(onClose) }) }) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding + PaddingValues(bottom = 24.dp)) {
            item {
                SwitchRow(stringResource(R.string.equalizer), eq.isEnabled, R.drawable.ic_equalizer) { eq.isEnabled = it }
                SectionFooter(stringResource(R.string.shapes_the_sound_of_everything_you_play))
            }
            if (!eq.isEnabled) return@LazyColumn
            item {
                HomeSectionHeader(stringResource(R.string.current)) {
                    Text(presetName(eq.activeName, eq.activeIsBuiltIn), Modifier.padding(end = 8.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                }
                ResponseCurve(eq.bands, Modifier.fillMaxWidth().height(120.dp).padding(horizontal = 16.dp))
                if (eq.bands.size == EQPreset.graphicFrequencies.size) Bands(eq.bands, eq::setGain)
                else SectionFooter(stringResource(R.string.headphone_correction_is_active_bands_are_set))
            }
            item {
                SectionHeader(stringResource(R.string.presets))
                val categories = EQPreset.Category.entries.filter { c -> c < EQPreset.Category.Headphone || eq.allPresets.any { it.category == c } }
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (c in categories) FilterChip(c == category, { category = c }, { Text(stringResource(c.title)) })
                }
            }
            items(eq.allPresets.filter { it.category == category }, key = { it.id }) { p ->
                SwipeToDelete({ eq.delete(p); if (eq.allPresets.none { it.category == category }) category = EQPreset.Category.Basic }, Modifier.animateItem(), enabled = !p.builtIn) {
                    ListItem(
                        headlineContent = { Text(presetName(p.name, p.builtIn)) },
                        trailingContent = { if (eq.selectedId == p.id) Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                        modifier = Modifier.clickable { haptic(Haptic.Selection); eq.select(p) },
                    )
                }
            }
            item {
                HomeSectionHeader(stringResource(R.string.preamp)) { Text("%+.1f dB".format(eq.effectivePreamp), Modifier.padding(end = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Slider(eq.preamp, { eq.preamp = it }, Modifier.padding(horizontal = 16.dp).semanticsSlider(stringResource(R.string.preamp)), valueRange = -12f..12f, steps = 47)
                SwitchRow(stringResource(R.string.prevent_clipping), eq.headroom) { eq.headroom = it }
                SwitchRow(stringResource(R.string.match_genre_automatically), eq.autoByGenre) { eq.autoByGenre = it }
                SectionFooter(stringResource(R.string.prevent_clipping_lowers_the_overall_level_by))
                SettingRow(stringResource(R.string.save_as_preset), icon = R.drawable.ic_add) { saving = true }
                SettingRow(stringResource(R.string.import_headphone_profile), icon = R.drawable.ic_upload) { picker.launch(arrayOf("text/*")) }
                SettingRow(stringResource(R.string.reset), icon = R.drawable.ic_restart_alt, destructive = true) { eq.reset() }
                SectionFooter(stringResource(R.string.import_a_parametriceq_txt_profile_from_autoeq))
            }
        }
    }
    if (saving) TextFieldDialog(stringResource(R.string.save_preset), stringResource(R.string.name), stringResource(R.string.save), onDismiss = { saving = false }) { eq.saveCurrent(it); category = EQPreset.Category.Custom }
    if (importFailed) MessageDialog(stringResource(R.string.couldnt_read_the_profile), stringResource(R.string.use_a_parametriceq_txt_file_exported_by)) { importFailed = false }
}

/** Файл выбирает человек: читаем не больше 64 КБ — настоящий профиль занимает меньше килобайта. */
private fun readProfile(context: Context, uri: Uri): EQPreset? = runCatching {
    val text = context.contentResolver.openInputStream(uri)?.use { it.readNBytes(64 * 1024).decodeToString() } ?: return null
    val file = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    val name = file.orEmpty().substringBeforeLast('.').replace("ParametricEQ", "").trim().take(80)
    EQPreset.parseAutoEq(text, name.ifEmpty { context.getString(R.string.headphones) })
}.getOrNull()

private fun response(bands: List<EQBand>, f: Float): Float = bands.sumOf { b ->
    val octaves = log2(f / b.frequency)
    when (b.kind) {
        EQBand.Kind.Peak -> { val width = maxOf(0.35f, 1.3f / maxOf(b.q, 0.3f)); b.gain * exp(-(octaves * octaves) / (width * width)) }
        EQBand.Kind.LowShelf -> b.gain / (1 + exp(octaves * 3))
        EQBand.Kind.HighShelf -> b.gain / (1 + exp(-octaves * 3))
    }.toDouble()
}.toFloat()

/** Кривая суммарной АЧХ: сглаженная сумма колоколов полос в логарифмической шкале частот. */
@Composable
private fun ResponseCurve(bands: List<EQBand>, modifier: Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        val range = 12f
        fun y(db: Float) = size.height / 2 - db / range * (size.height / 2)
        // Сетка: 0 дБ и ±6 дБ.
        for (db in listOf(-6f, 0f, 6f)) drawLine(grid, Offset(0f, y(db)), Offset(size.width, y(db)), if (db == 0f) 2f else 1f)
        val curve = Path()
        val steps = 120
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val f = 10f.pow(log10(20f) + t * (log10(20000f) - log10(20f)))
            val point = Offset(t * size.width, y(response(bands, f).coerceIn(-range, range)))
            if (i == 0) curve.moveTo(point.x, point.y) else curve.lineTo(point.x, point.y)
        }
        val fill = Path().apply { addPath(curve); lineTo(size.width, y(0f)); lineTo(0f, y(0f)); close() }
        drawPath(fill, accent.copy(alpha = 0.18f))
        drawPath(curve, accent, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** Десять вертикальных ползунков с подписями частот. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Bands(bands: List<EQBand>, onChange: (Float, Int) -> Unit) = Row(Modifier.fillMaxWidth().padding(8.dp)) {
    bands.forEachIndexed { i, band ->
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("%+.0f".format(band.gain), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            val state = remember { SliderState(band.gain, trackRange = -12f..12f) }
            LaunchedEffect(band.gain) { if (kotlin.math.abs(state.value - band.gain) > 0.5f) state.value = band.gain }
            val name = label(band.frequency)
            VerticalSlider(
                state, { state.value = it; onChange(it, i) }, Modifier.height(168.dp).semantics { contentDescription = name; stateDescription = "%+.1f dB".format(band.gain) }, topToBottom = false,
                thumb = { SliderDefaults.Thumb(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, isVertical = true, thumbSize = androidx.compose.ui.unit.DpSize(28.dp, 4.dp)) },
                track = { SliderDefaults.CenteredTrack(it, trackCornerSize = 5.dp, modifier = Modifier.width(10.dp)) },
            )
            Text(name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}
