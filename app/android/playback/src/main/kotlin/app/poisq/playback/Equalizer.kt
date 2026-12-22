package app.poisq.playback

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sign

/** Полоса эквалайзера: пик или полка, частота, усиление, добротность. */
@Serializable
data class EQBand(
    val kind: Kind = Kind.Peak,
    val frequency: Float,
    val gain: Float = 0f,
    val q: Float = 1.2f,
) {
    @Serializable
    enum class Kind {
        @SerialName("peak") Peak,
        @SerialName("lowShelf") LowShelf,
        @SerialName("highShelf") HighShelf,
    }
}

/** То, что получает движок: включено ли, полосы и общий предусилитель (дБ). */
data class EQConfig(val enabled: Boolean, val bands: List<EQBand>, val preampDb: Float)

/** Пресет эквалайзера. Встроенные названия — английские ключи локализации. */
@Serializable
data class EQPreset(
    val id: String,
    val name: String,
    val category: Category,
    val bands: List<EQBand>,
    val preamp: Float,
    /** Автоматически снижать общий уровень на величину самого большого усиления, чтобы не было клиппинга. */
    val headroom: Boolean,
    val builtIn: Boolean,
) {
    @Serializable
    enum class Category {
        @SerialName("basic") Basic,
        @SerialName("genre") Genre,
        @SerialName("situation") Situation,
        @SerialName("headphone") Headphone,
        @SerialName("custom") Custom,
    }

    companion object {
        val graphicFrequencies = listOf(32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)

        fun graphic(id: String, name: String, category: Category, vararg gains: Float): EQPreset = EQPreset(
            id, name, category,
            bands = graphicFrequencies.zip(gains.asList()) { f, g -> EQBand(frequency = f, gain = g) },
            preamp = 0f, headroom = true, builtIn = true,
        )

        /** Десять полос с нулевым усилением. */
        val flatBands: List<EQBand> get() = graphicFrequencies.map { EQBand(frequency = it) }

        /** Встроенные пресеты: собственные настройки, подобранные на слух под типичные жанры и ситуации. */
        val builtIn: List<EQPreset> = listOf(
            graphic("flat", "Flat", Category.Basic, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            graphic("bass-boost", "Bass Boost", Category.Basic, 6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f),
            graphic("bass-reducer", "Bass Reducer", Category.Basic, -6f, -5f, -4f, -2f, 0f, 0f, 0f, 0f, 0f, 0f),
            graphic("treble-boost", "Treble Boost", Category.Basic, 0f, 0f, 0f, 0f, 0f, 1f, 2f, 4f, 5f, 6f),
            graphic("treble-reducer", "Treble Reducer", Category.Basic, 0f, 0f, 0f, 0f, 0f, -1f, -2f, -4f, -5f, -6f),
            graphic("vocal-boost", "Vocal Boost", Category.Basic, -2f, -2f, -1f, 1f, 3f, 4f, 3f, 1f, 0f, -1f),
            graphic("loudness", "Loudness", Category.Basic, 5f, 4f, 1f, 0f, -1f, -1f, 0f, 2f, 4f, 4f),
            graphic("v-shape", "V-Shape", Category.Basic, 5f, 4f, 2f, 0f, -2f, -2f, 0f, 2f, 4f, 5f),

            graphic("rock", "Rock", Category.Genre, 4f, 3f, 1f, -1f, -2f, -1f, 1f, 3f, 4f, 4f),
            graphic("metal", "Metal", Category.Genre, 5f, 4f, 0f, -2f, -3f, 0f, 3f, 4f, 4f, 3f),
            graphic("pop", "Pop", Category.Genre, -1f, 1f, 3f, 4f, 3f, 1f, -1f, -1f, 1f, 2f),
            graphic("hip-hop", "Hip-Hop", Category.Genre, 5f, 4f, 2f, 3f, -1f, -1f, 1f, -1f, 2f, 3f),
            graphic("electronic", "Electronic", Category.Genre, 4f, 4f, 1f, 0f, -2f, 1f, 0f, 1f, 4f, 5f),
            graphic("dance", "Dance", Category.Genre, 5f, 5f, 2f, 0f, 0f, -2f, -1f, 0f, 3f, 3f),
            graphic("jazz", "Jazz", Category.Genre, 3f, 2f, 1f, 2f, -2f, -2f, 0f, 1f, 2f, 3f),
            graphic("classical", "Classical", Category.Genre, 3f, 2f, 1f, 0f, 0f, 0f, -1f, -1f, 2f, 3f),
            graphic("acoustic", "Acoustic", Category.Genre, 4f, 3f, 2f, 1f, 2f, 2f, 3f, 3f, 2f, 1f),
            graphic("rnb", "R&B", Category.Genre, 3f, 6f, 5f, 1f, -2f, -1f, 2f, 2f, 3f, 3f),
            graphic("latin", "Latin", Category.Genre, 3f, 2f, 0f, 0f, -1f, -1f, -1f, 0f, 2f, 3f),
            graphic("piano", "Piano", Category.Genre, 2f, 1f, 0f, 2f, 3f, 1f, 2f, 3f, 3f, 2f),

            graphic("late-night", "Late Night", Category.Situation, 2f, 3f, 2f, 0f, -1f, -2f, -2f, -1f, 0f, -1f),
            graphic("small-speakers", "Small Speakers", Category.Situation, 6f, 5f, 4f, 2f, 1f, 0f, -1f, -1f, -1f, -1f),
            graphic("spoken-word", "Spoken Word", Category.Situation, -3f, -2f, 0f, 1f, 3f, 4f, 4f, 3f, 2f, 0f),
            graphic("deep", "Deep", Category.Situation, 4f, 3f, 3f, 2f, 0f, -1f, -3f, -4f, -5f, -6f),
            graphic("lounge", "Lounge", Category.Situation, -3f, -1f, 1f, 2f, 3f, 2f, 0f, -1f, 2f, 1f),
            graphic("warm", "Warm", Category.Situation, 3f, 3f, 2f, 1f, 0f, 0f, -1f, -2f, -3f, -4f),
            graphic("bright", "Bright", Category.Situation, -3f, -2f, -1f, 0f, 0f, 1f, 2f, 3f, 4f, 5f),
        )

        private val genres: List<Pair<List<String>, String>> = listOf(
            listOf("metal", "hardcore", "punk") to "metal",
            listOf("rock", "grunge", "alternative", "indie") to "rock",
            listOf("hip hop", "hip-hop", "rap", "trap") to "hip-hop",
            listOf("r&b", "rnb", "soul", "funk") to "rnb",
            listOf("dance", "house", "techno", "trance", "edm", "disco") to "dance",
            listOf("electro", "synth", "ambient", "idm") to "electronic",
            listOf("jazz", "blues", "swing") to "jazz",
            listOf("classic", "opera", "orchestra", "baroque") to "classical",
            listOf("piano") to "piano",
            listOf("acoustic", "folk", "country", "singer") to "acoustic",
            listOf("latin", "reggae", "salsa", "bossa") to "latin",
            listOf("lounge", "chill", "downtempo") to "lounge",
            listOf("pop") to "pop",
            listOf("podcast", "spoken", "audiobook", "speech") to "spoken-word",
        )

        /** Пресет по жанру трека (для «Автоматически по жанру»). null — жанр не опознан. */
        fun presetId(genre: String?): String? {
            val g = genre?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            return genres.firstOrNull { (keys, _) -> keys.any { it in g } }?.second
        }

        /** Разбор профиля коррекции наушников в формате AutoEq (`ParametricEQ.txt`): «Preamp: -6 dB», «Filter 1: ON PK Fc 105 Hz Gain -2.3 dB Q 0.70». */
        fun parseAutoEq(text: String, name: String): EQPreset? {
            val bands = ArrayList<EQBand>()
            var preamp = 0f
            for (line in text.lineSequence()) {
                if (line.lowercase().startsWith("preamp")) {
                    numbers(line).firstOrNull()?.let { preamp = it }
                    continue
                }
                if (!line.lowercase().startsWith("filter") || " ON " !in line) continue
                val tokens = line.split(' ').filter { it.isNotEmpty() }
                fun value(key: String): Float? {
                    val i = tokens.indexOf(key)
                    return if (i < 0) null else tokens.getOrNull(i + 1)?.finiteFloat()
                }
                val kind = when {
                    "PK" in tokens -> EQBand.Kind.Peak
                    tokens.any { it == "LSC" || it == "LS" || it == "LSQ" } -> EQBand.Kind.LowShelf
                    tokens.any { it == "HSC" || it == "HS" || it == "HSQ" } -> EQBand.Kind.HighShelf
                    else -> continue
                }
                val fc = value("Fc") ?: continue
                val gain = value("Gain") ?: continue
                bands.add(EQBand(kind, fc, gain, value("Q") ?: 0.7f))
                if (bands.size == 16) break
            }
            if (bands.isEmpty()) return null
            return EQPreset("headphone-" + shortId(), name, Category.Headphone, bands, preamp, headroom = false, builtIn = false)
        }

        /** NaN и бесконечность из чужого файла не берём: их не сохранить в JSON и не отдать звуку. */
        private fun String.finiteFloat(): Float? = toFloatOrNull()?.takeIf { it.isFinite() }

        private fun numbers(s: String): List<Float> = s.split(Regex("[^-0-9.]+")).mapNotNull { it.finiteFloat() }

        internal fun shortId(): String = UUID.randomUUID().toString().take(8).uppercase()
    }
}

/** Эквалайзер приложения: состояние, пресеты, сохранение, связь с движком. Только с главного потока. */
class Equalizer(private val defaults: SharedPreferences) {
    @Serializable
    private data class Stored(
        val enabled: Boolean,
        @SerialName("selectedID") val selectedId: String,
        val bands: List<EQBand>,
        val preamp: Float,
        val headroom: Boolean,
        val autoByGenre: Boolean,
        val custom: List<EQPreset>,
    )

    private val initial: Stored = defaults.getString(KEY, null)
        ?.let { runCatching { json.decodeFromString(Stored.serializer(), it) }.getOrNull() }
        ?: Stored(false, "flat", EQPreset.flatBands, 0f, true, false, emptyList())

    private var enabledState by mutableStateOf(initial.enabled)
    private var preampState by mutableStateOf(initial.preamp)
    private var headroomState by mutableStateOf(initial.headroom)
    private var autoByGenreState by mutableStateOf(initial.autoByGenre)

    var isEnabled: Boolean
        get() = enabledState
        set(value) {
            enabledState = value
            changed()
        }

    /** Выбранный пользователем пресет (или «edited» — полосы правили вручную). */
    var selectedId by mutableStateOf(initial.selectedId)
        private set

    /** Пресет, включённый автоматически по жанру текущего трека. */
    var autoId by mutableStateOf<String?>(null)
        private set
    var bands by mutableStateOf(initial.bands)
        private set
    var preamp: Float
        get() = preampState
        set(value) {
            preampState = value
            userPreamp = value
            changed()
        }
    var headroom: Boolean
        get() = headroomState
        set(value) {
            headroomState = value
            userHeadroom = value
            changed()
        }
    var autoByGenre: Boolean
        get() = autoByGenreState
        set(value) {
            autoByGenreState = value
            changed()
            if (!value) {
                autoId = null
                reapplyPreset()
            }
        }
    var custom by mutableStateOf(initial.custom)
        private set

    private var userBands = initial.bands
    private var userPreamp = initial.preamp
    private var userHeadroom = initial.headroom
    private var engine: PlaybackEngine? = null

    fun attach(engine: PlaybackEngine) {
        this.engine = engine
        push()
    }

    val allPresets: List<EQPreset> get() = EQPreset.builtIn + custom
    fun preset(id: String): EQPreset? = allPresets.firstOrNull { it.id == id }

    /** Название того, что сейчас звучит. */
    val activeName: String
        get() = autoId?.let(::preset)?.name ?: preset(selectedId)?.name ?: "Custom"
    val activeIsBuiltIn: Boolean get() = preset(autoId ?: selectedId)?.builtIn ?: false

    /** Максимальное усиление в дБ — по нему считается запас по уровню. */
    val peakBoost: Float get() = maxOf(0f, bands.maxOfOrNull { it.gain } ?: 0f)
    val effectivePreamp: Float get() = preamp - (if (headroom) peakBoost else 0f)

    fun select(p: EQPreset) {
        autoId = null
        selectedId = p.id
        applyUser(p.bands, p.preamp, p.headroom)
    }

    /** Ставит значения на экран, не считая их правкой пользователя. */
    private fun show(b: List<EQBand>, p: Float, h: Boolean) {
        bands = b
        preampState = p
        headroomState = h
    }

    private fun applyUser(b: List<EQBand>, p: Float, h: Boolean) {
        show(b, p, h)
        userBands = b
        userPreamp = p
        userHeadroom = h
        changed()
    }

    private fun applyTemporary(p: EQPreset) {
        show(p.bands, p.preamp, p.headroom)
        push()
    }

    private fun reapplyPreset() {
        val p = preset(selectedId)
        if (p != null) {
            applyUser(p.bands, p.preamp, p.headroom)
        } else {
            show(userBands, userPreamp, userHeadroom)
            push()
        }
    }

    private fun keepShown() {
        userBands = bands
        userPreamp = preamp
        userHeadroom = headroom
    }

    /** Правка одной полосы вручную: пресет становится «своим» (несохранённым). */
    fun setGain(gain: Float, at: Int) {
        if (at !in bands.indices) return
        val stepped = sign(gain) * floor(abs(gain) * 2 + 0.5f) / 2 // шаг 0,5 дБ
        bands = bands.mapIndexed { i, band -> if (i == at) band.copy(gain = stepped) else band }
        keepShown()
        autoId = null
        selectedId = "edited"
        changed()
    }

    fun reset() = select(EQPreset.builtIn[0])

    fun saveCurrent(name: String): EQPreset {
        val p = EQPreset("custom-" + EQPreset.shortId(), name, EQPreset.Category.Custom, bands, preamp, headroom, builtIn = false)
        custom = custom + p
        selectedId = p.id
        keepShown()
        changed()
        return p
    }

    fun delete(p: EQPreset) {
        custom = custom.filterNot { it.id == p.id }
        if (selectedId == p.id) reset() else changed()
    }

    fun addImported(p: EQPreset) {
        custom = custom + p
        select(p)
    }

    /** Вызывается при смене трека: при включённом «по жанру» подбирает пресет под жанр. */
    fun trackChanged(genre: String?) {
        if (!isEnabled || !autoByGenre) return
        val id = EQPreset.presetId(genre)
        if (id == autoId) return
        autoId = id
        val p = id?.let(::preset)
        if (p != null) applyTemporary(p) else reapplyPreset()
    }

    private fun changed() {
        save()
        push()
    }

    private fun push() {
        engine?.setEqualizer(EQConfig(isEnabled, bands, effectivePreamp))
    }

    private fun save() {
        val s = Stored(isEnabled, selectedId, userBands, userPreamp, userHeadroom, autoByGenre, custom)
        runCatching { json.encodeToString(Stored.serializer(), s) }.getOrNull()
            ?.let { defaults.edit().putString(KEY, it).apply() }
    }

    private companion object {
        const val KEY = "equalizer.v1"
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
