package app.poisq.android

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.foundation.pager.HorizontalPager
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
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.core.content.edit
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import app.poisq.android.podcasts.EpisodeRoute
import app.poisq.android.podcasts.EpisodeView
import app.poisq.android.podcasts.NewestEpisodesView
import app.poisq.android.podcasts.PodcastChannelView
import app.poisq.android.podcasts.PodcastSection
import app.poisq.core.Album
import app.poisq.core.Artist
import app.poisq.core.Playlist
import app.poisq.core.PodcastChannel
import app.poisq.playback.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** Вкладки нижней панели в порядке iOS-приложения. */
enum class AppTab(@StringRes val title: Int, @DrawableRes val icon: Int, @DrawableRes val selectedIcon: Int) {
    Home(R.string.tab_home, R.drawable.ic_home, R.drawable.ic_home_filled),
    Library(R.string.tab_library, R.drawable.ic_library_music, R.drawable.ic_library_music_filled),
    Playlists(R.string.tab_playlists, R.drawable.ic_queue_music, R.drawable.ic_queue_music_filled),
    Settings(R.string.tab_settings, R.drawable.ic_settings, R.drawable.ic_settings_filled),
    Search(R.string.tab_search, R.drawable.ic_search, R.drawable.ic_search_filled),
}

/** Состав и порядок нижней панели. Главная остаётся обязательной, чтобы настройку всегда можно было открыть снова. */
class TabBarLayout(private val defaults: SharedPreferences) {
    var visible by mutableStateOf(load())
        private set

    val hidden: List<AppTab> get() = AppTab.entries.filter { it !in visible }
    val isDefault: Boolean get() = visible == AppTab.entries

    private fun load(): List<AppTab> {
        val saved = defaults.getString(KEY, null).orEmpty().split(',').mapNotNull { name -> AppTab.entries.firstOrNull { it.name == name } }.distinct()
        return when {
            saved.isEmpty() -> AppTab.entries
            AppTab.Home !in saved -> listOf(AppTab.Home) + saved
            else -> saved
        }
    }

    fun move(from: Int, to: Int) = save(visible.moved(from, to))
    fun hide(tab: AppTab) { if (tab != AppTab.Home) save(visible - tab) }
    fun add(tab: AppTab) { if (tab !in visible) save(visible + tab) }
    fun reset() = save(AppTab.entries)

    private fun save(value: List<AppTab>) {
        visible = value
        defaults.edit { putString(KEY, value.joinToString(",") { it.name }) }
    }

    private companion object { const val KEY = "tabBarLayout" }
}

/** Где находится человек: вкладка, стеки экранов, открыт ли плеер. Живёт вместе с процессом: поворот и смена темы ничего не сбрасывают. */
object RootState {
    var tab by mutableStateOf(AppTab.Home)
    var showPlayer by mutableStateOf(false)
    var pendingOpenPlayer by mutableStateOf(false)
    val signIn = Screen(Unit)
    private val stacks = AppTab.entries.associateWith { ScreenStack(it) }

    fun stack(tab: AppTab): ScreenStack = stacks.getValue(tab)

    /** Открывает экран в текущей вкладке; плеер, если был открыт, уходит. */
    fun open(key: Any) {
        stack(tab).push(key)
        showPlayer = false
    }

    /** Вышли из аккаунта: экраны прежнего сервера больше не нужны. */
    fun reset() {
        stacks.values.forEach { it.popToRoot(); it.screens[0] = Screen(it.screens[0].key) }
        tab = AppTab.Home
        showPlayer = false
        pendingOpenPlayer = false
    }
}

@Composable
fun RootView() {
    val model = AppModel.shared
    if (model.isSignedIn) MainTabs() else {
        LaunchedEffect(Unit) { RootState.reset() }
        CompositionLocalProvider(LocalScreen provides RootState.signIn) { SignInView(isSheet = false, startsWithScanner = model.qrSignInRequested, onClose = {}) }
    }
}

/** Плеер закрывается, если его утянули вниз больше чем на четверть экрана или быстро смахнули. */
private const val CLOSE_FRACTION = 0.25f

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun MainTabs() {
    val model = AppModel.shared
    val scope = rememberCoroutineScope()
    val pendingRequests = model.sharing?.waiting ?: 0
    // Запрос получателя виден только в настройках: если вкладку скрыли, показываем её, пока он ждёт или пока она открыта.
    val hiddenSettings = AppTab.Settings !in model.tabLayout.visible && (pendingRequests > 0 || RootState.tab == AppTab.Settings)
    val visibleTabs = if (hiddenSettings) model.tabLayout.visible + AppTab.Settings else model.tabLayout.visible
    LaunchedEffect(Unit) { snapshotFlow { model.tabLayout.visible }.drop(1).collect { if (RootState.tab !in it) RootState.tab = it.first() } }
    LaunchedEffect(model.pendingAlbum) { model.pendingAlbum?.let { model.pendingAlbum = null; RootState.open(it) } }
    LaunchedEffect(model.pendingArtist) { model.pendingArtist?.let { model.pendingArtist = null; RootState.open(it) } }
    LaunchedEffect(model.pendingPlaylist) { model.pendingPlaylist?.let { model.pendingPlaylist = null; RootState.open(it) } }
    LaunchedEffect(model.qrSignInRequested) { if (model.qrSignInRequested) { model.qrSignInRequested = false; RootState.open(SettingsRoute.ScanServer) } }
    // Запрос открыть плеер (уведомление, виджет) мог прийти раньше, чем восстановилась очередь.
    LaunchedEffect(model.openPlayerRequest) { if (model.openPlayerRequest > 0) RootState.pendingOpenPlayer = true }
    val active = model.player?.isActive == true
    LaunchedEffect(active, RootState.pendingOpenPlayer) {
        if (active && RootState.pendingOpenPlayer) { RootState.pendingOpenPlayer = false; RootState.showPlayer = true }
        if (!active) RootState.showPlayer = false
    }

    SharedTransitionLayout {
        val seek = remember { SeekableTransitionState(RootState.showPlayer) }
        val transition = rememberTransition(seek, label = "player")
        val pulled = remember { Animatable(0f) }
        var height by remember { mutableIntStateOf(0) }
        val spec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
        LaunchedEffect(RootState.showPlayer) {
            seek.animateTo(RootState.showPlayer)
            if (!RootState.showPlayer) pulled.snapTo(0f)
        }
        val coverKey = rememberSharedContentState("player-cover")

        NavigationSuiteScaffold(navigationSuiteItems = {
            for (item in visibleTabs) {
                val selected = item == RootState.tab
                item(
                    selected = selected,
                    // Повторное нажатие на открытую вкладку возвращает к её корню, как на iOS.
                    onClick = { if (selected) RootState.stack(item).popToRoot() else RootState.tab = item },
                    icon = { Icon(painterResource(if (selected) item.selectedIcon else item.icon), contentDescription = null) },
                    label = { Text(stringResource(item.title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    badge = if (item == AppTab.Settings && pendingRequests > 0) ({ Badge { Text("$pendingRequests") } }) else null,
                )
            }
        }) {
            val player = model.player
            // Кнопка Play (вперемешку) живёт только на главной и только пока ничего не играет. Мини-плеер виден на всех вкладках.
            val showAccessory = player != null && (player.isActive || RootState.tab == AppTab.Home)
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).then(if (showAccessory) Modifier.consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)) else Modifier)) { TabContent(RootState.tab) }
                if (player != null) AnimatedVisibility(showAccessory, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    PlayerAccessory(player, Modifier.sharedElementWithCallerManagedVisibility(coverKey, visible = !transition.targetState)) { RootState.showPlayer = true }
                }
            }
        }

        transition.AnimatedVisibility({ it }, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
            model.player?.let { player ->
                Box(Modifier.fillMaxSize().onSizeChanged { size: IntSize -> height = size.height }.graphicsLayer { translationY = pulled.value }) {
                    FullPlayerView(
                        player, Modifier.sharedElement(coverKey, this@AnimatedVisibility), onClose = { RootState.showPlayer = false },
                        onPull = { scope.launch { pulled.snapTo(it) } },
                        onPullEnd = { velocity -> if (pulled.value > height * CLOSE_FRACTION && velocity > -500 || velocity > 2500) RootState.showPlayer = false else scope.launch { pulled.animateTo(0f, spec) } },
                    )
                }
            }
        }
        // Жест «назад» сворачивает плеер с предпросмотром: палец ведёт тот же переход, что и кнопка.
        // Подписываемся только при открытом плеере: жест достаётся последнему подписавшемуся, иначе его перехватил бы стек экранов вкладки.
        if (RootState.showPlayer) PredictiveBackHandler { progress ->
            try {
                progress.collect { seek.seekTo(it.progress * 0.3f, targetState = false) }
                RootState.showPlayer = false
            } catch (e: CancellationException) {
                scope.launch { seek.animateTo(true) }
                throw e
            }
        }
    }
}

/** Содержимое вкладки: у каждой свой стек; прокрутка и поля экранов сохраняются при переключении. */
@Composable
private fun TabContent(tab: AppTab) {
    val holder = rememberSaveableStateHolder()
    holder.SaveableStateProvider(tab.name) {
        val stack = RootState.stack(tab)
        // Как принято на Android: «назад» с корня другой вкладки ведёт на первую, и только с неё — из приложения.
        val first = AppModel.shared.tabLayout.visible.first()
        BackHandler(tab != first && stack.screens.size == 1) { RootState.tab = first }
        NavDisplay(
            backStack = stack.screens, onBack = stack::pop,
            entryProvider = { screen ->
                NavEntry(screen, contentKey = screen.id) {
                    CompositionLocalProvider(LocalScreen provides screen, LocalNavigator provides stack) { Destination(screen.key) }
                }
            },
        )
    }
}

@Composable
private fun Destination(key: Any) {
    val navigator = LocalNavigator.current
    val model = AppModel.shared
    when (key) {
        AppTab.Home -> HomeView()
        AppTab.Library -> LibraryView()
        AppTab.Playlists -> PlaylistsView()
        AppTab.Settings -> SettingsView()
        AppTab.Search -> SearchView()
        is Album -> AlbumView(key)
        is Artist -> ArtistView(key)
        is Playlist -> PlaylistView(key)
        is LibraryRoute -> LibraryDestination(key)
        is QueueRoute -> model.player?.let { QueueView(it) }
        is TracksRoute -> TrackList(stringResource(key.item.title), key.songs)
        is PodcastSection -> NewestEpisodesView()
        is PodcastChannel -> PodcastChannelView(key)
        is EpisodeRoute -> EpisodeView(key)
        is ShareRoute -> ShareDetailView(key.id)
        is ImportRoute -> ImportDetailView(key.id)
        is ServerEditRoute -> model.servers.firstOrNull { it.id == key.id }?.let { ServerEditView(it) } ?: LaunchedEffect(Unit) { navigator.pop() }
        is SettingsRoute -> when (key) {
            SettingsRoute.AddServer -> SignInView(isSheet = true, startsWithScanner = false, onClose = navigator::pop)
            SettingsRoute.ScanServer -> SignInView(isSheet = true, startsWithScanner = true, onClose = navigator::pop)
            SettingsRoute.Equalizer -> EqualizerView(navigator::pop)
            SettingsRoute.Home -> HomeEditView()
            SettingsRoute.QuickActions -> QuickActionsEditView()
            SettingsRoute.QuickAccess -> QuickAccessEditView()
            SettingsRoute.Tabs -> TabBarEditView()
            SettingsRoute.Sharing -> SharingView()
        }
        else -> error("Unknown destination: $key")
    }
}

/** Настройка нижней панели: кнопки можно переставить, убрать и вернуть. */
@Composable
fun TabBarEditView() {
    val layout = AppModel.shared.tabLayout
    val list = rememberLazyListState()
    fun move(from: Any, to: Any): Boolean {
        val a = layout.visible.indexOf(from)
        val b = layout.visible.indexOf(to)
        if (a < 0 || b < 0) return false
        layout.move(a, b)
        return true
    }
    val reorder = rememberReorderState(list, onMove = ::move)
    TitledScreen(stringResource(R.string.customize_tab_bar)) { padding ->
        LazyColumn(Modifier.fillMaxSize(), list, padding) {
            item(key = "shown") { SectionHeader(stringResource(R.string.shown)) }
            itemsIndexed(layout.visible, key = { _, t -> t }) { i, tab ->
                ListItem(
                    modifier = reorderable(reorder, tab),
                    leadingContent = { Icon(painterResource(tab.icon), contentDescription = null) }, headlineContent = { Text(stringResource(tab.title)) },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (tab != AppTab.Home) IconButton({ layout.hide(tab) }) { Icon(painterResource(R.drawable.ic_do_not_disturb_on_filled), stringResource(R.string.hide), tint = MaterialTheme.colorScheme.error) }
                            DragHandle(reorder, tab) { step -> layout.move(i, i + step) }
                        }
                    },
                )
            }
            if (layout.hidden.isNotEmpty()) item(key = "hidden") { SectionHeader(stringResource(R.string.more_buttons)) }
            items(layout.hidden, key = { "hidden-$it" }) { tab ->
                ListItem(
                    modifier = Modifier.animateItem().clickable { layout.add(tab) },
                    leadingContent = { Icon(painterResource(R.drawable.ic_add_circle_filled), contentDescription = null, tint = MaterialTheme.colorScheme.primary) }, headlineContent = { Text(stringResource(tab.title)) },
                )
            }
            if (!layout.isDefault) item(key = "reset") { SettingRow(stringResource(R.string.reset_to_default), icon = R.drawable.ic_restart_alt, destructive = true) { layout.reset() } }
        }
    }
}

/** Пусто → одна кнопка Play (вся медиатека вперемешку). Играет → мини-плеер. */
@Composable
private fun PlayerAccessory(player: Player, cover: Modifier, onOpen: () -> Unit) =
    Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)).padding(horizontal = 8.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        if (player.isActive) MiniPlayer(player, cover, onOpen) else ShufflePlayButton(player)
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ShufflePlayButton(player: Player) {
    val haptic = rememberHaptic()
    Button({ haptic(Haptic.Confirm); AppModel.shared.scope.launch { player.shuffleLibrary() } }, Modifier.fillMaxWidth().height(56.dp), enabled = !player.isLoading) {
        if (player.isLoading) LoadingIndicator(Modifier.size(28.dp)) else Icon(painterResource(R.drawable.ic_play_arrow_filled), stringResource(R.string.shuffle_all), Modifier.size(28.dp))
    }
}

@Composable
private fun MiniPlayer(player: Player, cover: Modifier, onOpen: () -> Unit) {
    val haptic = rememberHaptic()
    val track = rememberTrackPages(player) { haptic(Haptic.Selection) }
    val name = stringResource(R.string.now_playing)
    Surface(
        onOpen, Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Column {
            Row(Modifier.padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                // Свайп влево — следующий трек, вправо — предыдущий.
                HorizontalPager(track.state, Modifier.weight(1f), beyondViewportPageCount = 1, key = track::key) { page ->
                    val song = track.pages.getOrNull(page) ?: return@HorizontalPager
                    val isCurrent = page == track.current
                    Row(Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box((if (isCurrent) cover else Modifier).size(44.dp)) { CoverArtView(song.coverArt, 44.dp, radius = 10.dp) }
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(song.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text((if (isCurrent && player.isRadio) player.streamTitle else null) ?: song.displayArtist.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                IconButton({ player.togglePlayPause() }) {
                    AnimatedContent(player.isPlaying, transitionSpec = { (scaleIn() + fadeIn()) togetherWith (scaleOut() + fadeOut()) }, label = name) {
                        Icon(painterResource(if (it) R.drawable.ic_pause_filled else R.drawable.ic_play_arrow_filled), stringResource(if (it) R.string.pause else R.string.play), Modifier.size(28.dp))
                    }
                }
            }
            if (player.duration > 0) {
                val played by playedFraction(player, 1000)
                LinearProgressIndicator({ played }, Modifier.fillMaxWidth().height(2.dp), trackColor = androidx.compose.ui.graphics.Color.Transparent, drawStopIndicator = {})
            }
        }
    }
}
