package com.suisheng.player.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.suisheng.player.MusicPlaybackService
import com.suisheng.player.R
import com.suisheng.player.SongAdapter
import com.suisheng.player.data.OnlineLibraryStore
import com.suisheng.player.data.OnlineMusicApi
import com.suisheng.player.data.SettingsRepository
import com.suisheng.player.data.auth.LinkedAccount
import com.suisheng.player.data.auth.PlatformAccounts
import com.suisheng.player.data.music.MultiSearchResult
import com.suisheng.player.data.music.MusicSources
import com.suisheng.player.data.music.NeteaseBrowse
import com.suisheng.player.databinding.FragmentOnlineMusicBinding
import com.suisheng.player.databinding.ItemOnlinePlaylistRowBinding
import com.suisheng.player.databinding.ItemSourceChipBinding
import com.suisheng.player.model.LibraryKind
import com.suisheng.player.model.OnlineChart
import com.suisheng.player.model.OnlinePlaylistCategory
import com.suisheng.player.model.OnlinePlaylistSummary
import com.suisheng.player.model.PlaybackMode
import com.suisheng.player.model.PlatformPlaylistGroups
import com.suisheng.player.model.Song
import com.suisheng.player.model.UserPlaylist
import com.suisheng.player.playback.PlaybackStateHolder
import com.suisheng.player.util.MediaPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「在线音乐」目的地（6.2 二级目录）。
 *
 * 顶部搜索框始终可见 + 四个页签（默认 **榜单**，顺序按参考项目原版：榜单 / 歌单 / 搜索 / 我的）；
 * 页签选择记在 [SettingsRepository.onlineTab]，歌单页签的「推荐 / 分类」记在
 * [SettingsRepository.onlinePlaylistMode]。
 *
 * - 榜单：网易云直连榜单列表（[NeteaseBrowse.fetchCharts]），点卡片进歌单详情；
 * - 歌单：推荐（一次 30 条，无分页）与分类（目录 + 分类下按热度分页「加载更多」）；
 * - 搜索：保留 6.1 多平台并发搜索 + 来源筛选 + 失败隔离 + 最近搜过；新增「单曲｜歌单」分型；
 * - 我的：平台账号卡片（→ [PlatformAccountsPanel]）、登录后平台歌单（我创建的 / 我收藏的）、
 *   本机收藏、最近播放（6.2 新增，≤100 去重前置）、我的歌单（新建 / 重命名 / 删除 / 查看 /
 *   「添加正在播放」）。
 *
 * 歌单 / 榜单详情沿用 [FragmentOnlineMusicBinding.playlistDetailContainer]：在页签之上压栈，
 * 返回键先回所在页签再离开目的地（[PageBackHandler]）。
 */
class OnlineMusicFragment : Fragment(), PlaybackStateHolder.Listener, PageBackHandler {
    private var _binding: FragmentOnlineMusicBinding? = null
    private val binding get() = _binding!!
    private lateinit var settings: SettingsRepository
    private lateinit var api: OnlineMusicApi
    private lateinit var library: OnlineLibraryStore
    private lateinit var accounts: PlatformAccounts

    private lateinit var searchSongAdapter: SongAdapter
    private lateinit var detailSongAdapter: SongAdapter
    private lateinit var chartAdapter: OnlineRowAdapter
    private lateinit var playlistsAdapter: OnlineRowAdapter
    private lateinit var searchPlaylistAdapter: OnlineRowAdapter

    private var lastClickMs = 0L

    private enum class OnlineTab(val key: String) {
        CHARTS(SettingsRepository.ONLINE_TAB_CHARTS),
        PLAYLISTS(SettingsRepository.ONLINE_TAB_PLAYLISTS),
        SEARCH(SettingsRepository.ONLINE_TAB_SEARCH),
        MINE(SettingsRepository.ONLINE_TAB_MINE);

        companion object {
            fun fromKey(key: String?): OnlineTab = values().firstOrNull { it.key == key } ?: CHARTS
        }
    }

    private enum class PlaylistMode(val key: String) {
        RECOMMEND(SettingsRepository.ONLINE_PLAYLIST_RECOMMEND),
        CATEGORY(SettingsRepository.ONLINE_PLAYLIST_CATEGORY);

        companion object {
            fun fromKey(key: String?): PlaylistMode = values().firstOrNull { it.key == key } ?: RECOMMEND
        }
    }

    private enum class SearchType { SONGS, PLAYLISTS }

    /** 通用在线行（榜单 / 歌单 / 平台歌单 / 搜索到的歌单）的展示数据。 */
    private data class OnlineRow(
        val key: String,
        val title: String,
        val subtitle: String,
        val coverUrl: String?,
        val onClick: () -> Unit,
    )

    private var currentTab = OnlineTab.CHARTS

    // ---- 详情页 ----
    private var showingDetail = false
    private var activePlaylistId: String? = null
    private var activeUserPlaylistId: String? = null
    private var activePlaylistTitle: String? = null
    private var activePlaylistSummary: OnlinePlaylistSummary? = null
    private var activePlayableSongs: List<Song> = emptyList()
    private var allowFavoritePlaylist = false

    // ---- 榜单 ----
    private var charts: List<OnlineChart> = emptyList()
    private var chartsLoaded = false
    private var chartsLoading = false

    // ---- 歌单 ----
    private var playlistMode = PlaylistMode.RECOMMEND
    private var recommendItems: List<OnlinePlaylistSummary> = emptyList()
    private var recommendLoaded = false
    private var recommendLoading = false
    private var categories: List<OnlinePlaylistCategory> = emptyList()
    private var categoriesLoaded = false
    private var categoriesLoading = false
    private var selectedCategory = "全部"
    private var categoryItems: List<OnlinePlaylistSummary> = emptyList()
    private var categoryItemsLoaded = false
    private var categoryItemsLoading = false
    private var categoryHasMore = false
    private var categoryLoadingMore = false
    private var categoryOffset = 0

    // ---- 搜索 ----
    private var searchResult: MultiSearchResult? = null
    private var sourceFilter: String? = null
    private var searchPlaylists: List<OnlinePlaylistSummary> = emptyList()
    private var searchType = SearchType.SONGS
    private var searching = false
    private var searchJob: Job? = null
    private var searchSongs: List<Song> = emptyList()

    /** 是否在歌手后面挂平台名（仅「单曲 · 全部来源」搜索结果视图为 true）。 */
    private var tagPlatforms = false

    // ---- 我的 ----
    private var minePlatformLoading = false
    private var minePlatformGroups: PlatformPlaylistGroups? = null
    private var minePlatformCacheKey: String? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentOnlineMusicBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        settings = SettingsRepository(requireContext())
        accounts = PlatformAccounts.get(requireContext())
        api = OnlineMusicApi(settings, accounts)
        library = OnlineLibraryStore(requireContext())
        currentTab = OnlineTab.fromKey(settings.onlineTab)
        playlistMode = PlaylistMode.fromKey(settings.onlinePlaylistMode)

        searchSongAdapter = createSongAdapter { searchSongs }
        detailSongAdapter = createSongAdapter { activePlayableSongs }

        chartAdapter = OnlineRowAdapter()
        playlistsAdapter = OnlineRowAdapter()
        searchPlaylistAdapter = OnlineRowAdapter()

        val linear = { LinearLayoutManager(requireContext()) }
        binding.chartList.layoutManager = linear()
        binding.chartList.adapter = chartAdapter
        binding.playlistList.layoutManager = linear()
        binding.playlistList.adapter = playlistsAdapter
        binding.searchPlaylistList.layoutManager = linear()
        binding.searchPlaylistList.adapter = searchPlaylistAdapter
        binding.searchSongList.layoutManager = linear()
        binding.searchSongList.adapter = searchSongAdapter
        binding.songList.layoutManager = linear()
        binding.songList.adapter = detailSongAdapter

        binding.tabCharts.setOnClickListener { switchTab(OnlineTab.CHARTS) }
        binding.tabPlaylists.setOnClickListener { switchTab(OnlineTab.PLAYLISTS) }
        binding.tabSearch.setOnClickListener { switchTab(OnlineTab.SEARCH) }
        binding.tabMine.setOnClickListener { switchTab(OnlineTab.MINE) }

        binding.chipRecommend.setOnClickListener {
            if (playlistMode != PlaylistMode.RECOMMEND) switchPlaylistMode(PlaylistMode.RECOMMEND)
        }
        binding.chipCategory.setOnClickListener {
            if (playlistMode != PlaylistMode.CATEGORY) switchPlaylistMode(PlaylistMode.CATEGORY)
        }
        binding.btnPlaylistMore.setOnClickListener { loadMoreCategory() }

        binding.chipSearchSongs.setOnClickListener {
            if (searchType != SearchType.SONGS) {
                searchType = SearchType.SONGS
                renderSearchResult()
            }
        }
        binding.chipSearchPlaylists.setOnClickListener {
            if (searchType != SearchType.PLAYLISTS) {
                searchType = SearchType.PLAYLISTS
                renderSearchResult()
            }
        }

        binding.btnPlayAll.setOnClickListener { playActivePlaylist(shuffle = false) }
        binding.btnShufflePlay.setOnClickListener { playActivePlaylist(shuffle = true) }
        binding.btnFavoritePlaylist.setOnClickListener {
            if (activeUserPlaylistId != null) addPlayingToUserPlaylist() else favoriteActivePlaylist()
        }

        binding.mineAccountAction.setOnClickListener {
            PlatformAccountsPanel.show(requireContext()) {
                minePlatformGroups = null
                minePlatformCacheKey = null
                if (_binding != null) refreshMine()
            }
        }
        binding.mineFavoritesRow.setOnClickListener {
            showLocalSongsDetail(
                title = getString(R.string.online_mine_favorites),
                songs = library.standaloneFavoriteSongs(),
                emptyMessage = getString(R.string.online_mine_favorites_empty),
            )
        }
        binding.mineRecentRow.setOnClickListener {
            showLocalSongsDetail(
                title = getString(R.string.online_mine_recent),
                songs = library.recentSongs(),
                emptyMessage = getString(R.string.online_mine_recent_empty),
            )
        }
        binding.btnNewPlaylist.setOnClickListener {
            showPlaylistNameDialog(
                titleRes = R.string.online_playlist_new_title,
                initial = "",
                confirmRes = R.string.online_playlist_create,
            ) { name ->
                library.createPlaylist(name)
                Toast.makeText(requireContext(), getString(R.string.online_playlist_created, name), Toast.LENGTH_SHORT).show()
                refreshMine()
            }
        }

        binding.searchInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                performSearch(binding.searchInput.text?.toString().orEmpty())
                true
            } else false
        }
        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (s.isNullOrBlank()) {
                    if (searching) return
                    clearSearchState()
                    if (currentTab == OnlineTab.SEARCH && !showingDetail) renderSearchTab()
                }
            }
        })

        syncTabChips()
        showTabPage()
        renderCurrentTab()
    }

    // ------------------------------------------------------------ 页签

    private fun switchTab(tab: OnlineTab) {
        if (showingDetail) closeDetailInternal()
        currentTab = tab
        settings.onlineTab = tab.key
        syncTabChips()
        hideEmpty()
        showTabPage()
        setPageSubtitle(null)
        syncPageHeaderBack()
        renderCurrentTab()
    }

    private fun syncTabChips() {
        val views = _binding ?: return
        views.tabCharts.isChecked = currentTab == OnlineTab.CHARTS
        views.tabPlaylists.isChecked = currentTab == OnlineTab.PLAYLISTS
        views.tabSearch.isChecked = currentTab == OnlineTab.SEARCH
        views.tabMine.isChecked = currentTab == OnlineTab.MINE
    }

    private fun showTabPage() {
        val views = _binding ?: return
        val detail = showingDetail
        views.playlistDetailContainer.isVisible = detail
        views.chartsPage.isVisible = !detail && currentTab == OnlineTab.CHARTS
        views.playlistsPage.isVisible = !detail && currentTab == OnlineTab.PLAYLISTS
        views.searchPage.isVisible = !detail && currentTab == OnlineTab.SEARCH
        views.mineScroll.isVisible = !detail && currentTab == OnlineTab.MINE
    }

    private fun renderCurrentTab() {
        if (_binding == null) return
        when (currentTab) {
            OnlineTab.CHARTS -> ensureChartsLoaded()
            OnlineTab.PLAYLISTS -> renderPlaylistsPage()
            OnlineTab.SEARCH -> renderSearchTab()
            OnlineTab.MINE -> refreshMine()
        }
    }

    // ------------------------------------------------------------ 歌曲列表（搜索 / 详情共用点击口径）

    private fun createSongAdapter(songsProvider: () -> List<Song>): SongAdapter =
        SongAdapter(
            onClick = { song, _ -> handleSongClick(song, songsProvider()) },
            onLongClick = { song, _ -> handleSongLongClick(song) },
            subtitleOverride = { song -> subtitleFor(song) },
        )

    private fun handleSongClick(song: Song, songs: List<Song>) {
        if (MediaPath.parseOnline(song.path) == null) return
        val playable = songs.filter { MediaPath.parseOnline(it.path) != null }
        val playIndex = playable.indexOfFirst { it.path == song.path }.coerceAtLeast(0)
        val now = System.currentTimeMillis()
        if (now - lastClickMs < 280) return
        lastClickMs = now
        (activity as? MainHost)?.selectDestination(Destination.PLAYER)
        (activity as? MainHost)?.playSongSubset(playable, playIndex, LibraryKind.ONLINE)
    }

    private fun handleSongLongClick(song: Song) {
        if (MediaPath.parseOnline(song.path) == null) return
        library.addFavoriteTrackFromSong(song, api)
        Toast.makeText(requireContext(), R.string.online_favorited, Toast.LENGTH_SHORT).show()
    }

    /** 搜索结果的副标题：全部来源视图里给在线歌曲挂上「歌手 · 平台」。 */
    private fun subtitleFor(song: Song): String? {
        if (!tagPlatforms) return null
        val parts = MediaPath.parseOnline(song.path) ?: return null
        val label = MusicSources.spec(parts.source)?.let { getString(it.labelRes) } ?: return null
        return getString(R.string.online_platform_tag, song.artist, label)
    }

    // ------------------------------------------------------------ 1. 榜单

    private fun ensureChartsLoaded(force: Boolean = false) {
        if (chartsLoading) return
        if (chartsLoaded && !force) {
            renderCharts()
            return
        }
        chartsLoading = true
        hideEmpty()
        setLoading(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { NeteaseBrowse.fetchCharts() }
            if (_binding == null) return@launch
            chartsLoading = false
            setLoading(false)
            if (currentTab != OnlineTab.CHARTS || showingDetail) return@launch
            if (result == null) {
                charts = emptyList()
                chartsLoaded = false
                chartAdapter.submit(emptyList())
                showEmpty(getString(R.string.online_charts_failed)) { ensureChartsLoaded(force = true) }
                return@launch
            }
            charts = result
            chartsLoaded = true
            renderCharts()
        }
    }

    private fun renderCharts() {
        val views = _binding ?: return
        views.chartList.isVisible = true
        chartAdapter.submit(charts.map { chart ->
            OnlineRow(
                key = chart.id,
                title = chart.name,
                subtitle = chartSubtitle(chart),
                coverUrl = chart.coverUrl,
                onClick = { loadPlaylist(chart.id, chart.name) },
            )
        })
        if (charts.isEmpty()) {
            showEmpty(getString(R.string.online_charts_failed)) { ensureChartsLoaded(force = true) }
        } else {
            hideEmpty()
        }
    }

    private fun chartSubtitle(chart: OnlineChart): String =
        if (chart.updateFrequency.isNotBlank()) {
            getString(R.string.online_chart_meta, chart.updateFrequency, chart.trackCount)
        } else {
            getString(R.string.online_chart_meta_plain, chart.trackCount)
        }

    // ------------------------------------------------------------ 2. 歌单

    private fun switchPlaylistMode(mode: PlaylistMode) {
        playlistMode = mode
        settings.onlinePlaylistMode = mode.key
        hideEmpty()
        clearDetailIfOpen()
        renderPlaylistsPage()
    }

    private fun renderPlaylistsPage() {
        val views = _binding ?: return
        views.chipRecommend.isChecked = playlistMode == PlaylistMode.RECOMMEND
        views.chipCategory.isChecked = playlistMode == PlaylistMode.CATEGORY
        when (playlistMode) {
            PlaylistMode.RECOMMEND -> {
                views.categoryScroll.isVisible = false
                ensureRecommendLoaded()
            }
            PlaylistMode.CATEGORY -> ensureCategoriesLoaded()
        }
    }

    // ---- 推荐 ----

    private fun ensureRecommendLoaded(force: Boolean = false) {
        if (recommendLoading) return
        if (recommendLoaded && !force) {
            renderRecommend()
            return
        }
        recommendLoading = true
        binding.categoryScroll.isVisible = false
        binding.btnPlaylistMore.isVisible = false
        binding.playlistList.isVisible = false
        hideEmpty()
        setLoading(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { NeteaseBrowse.fetchRecommendedPlaylists(RECOMMEND_LIMIT) }
            if (_binding == null) return@launch
            recommendLoading = false
            setLoading(false)
            if (currentTab != OnlineTab.PLAYLISTS || showingDetail || playlistMode != PlaylistMode.RECOMMEND) return@launch
            if (result == null) {
                recommendItems = emptyList()
                recommendLoaded = false
                binding.playlistList.isVisible = false
                showEmpty(getString(R.string.online_playlists_failed)) { ensureRecommendLoaded(force = true) }
                return@launch
            }
            recommendItems = result
            recommendLoaded = true
            renderRecommend()
        }
    }

    private fun renderRecommend() {
        val views = _binding ?: return
        views.categoryScroll.isVisible = false
        views.btnPlaylistMore.isVisible = false
        views.playlistList.isVisible = true
        playlistsAdapter.submit(recommendItems.map { summary ->
            OnlineRow(
                key = summary.id,
                title = summary.name,
                subtitle = playlistMeta(summary),
                coverUrl = summary.coverUrl,
                onClick = { loadPlaylist(summary.id, summary.name) },
            )
        })
        if (recommendItems.isEmpty()) {
            showEmpty(getString(R.string.online_playlists_empty)) { ensureRecommendLoaded(force = true) }
        } else {
            hideEmpty()
        }
    }

    // ---- 分类 ----

    private fun ensureCategoriesLoaded(force: Boolean = false) {
        if (categoriesLoading) return
        if (categoriesLoaded && !force) {
            buildCategoryChips()
            if (categoryItemsLoaded) renderCategoryItems() else fetchCategoryFirstPage(force = true)
            return
        }
        categoriesLoading = true
        binding.categoryScroll.isVisible = false
        binding.playlistList.isVisible = false
        binding.btnPlaylistMore.isVisible = false
        hideEmpty()
        setLoading(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { NeteaseBrowse.fetchCategories() }
            if (_binding == null) return@launch
            categoriesLoading = false
            setLoading(false)
            if (currentTab != OnlineTab.PLAYLISTS || showingDetail || playlistMode != PlaylistMode.CATEGORY) return@launch
            if (result == null) {
                categories = emptyList()
                categoriesLoaded = false
                binding.playlistList.isVisible = false
                binding.categoryScroll.isVisible = false
                showEmpty(getString(R.string.online_category_failed)) { ensureCategoriesLoaded(force = true) }
                return@launch
            }
            categories = result
            categoriesLoaded = true
            if (categories.none { it.name == selectedCategory }) {
                selectedCategory = categories.firstOrNull()?.name ?: "全部"
            }
            categoryItemsLoaded = false
            buildCategoryChips()
            fetchCategoryFirstPage(force = true)
        }
    }

    private fun buildCategoryChips() {
        val views = _binding ?: return
        val parent = views.categoryChips
        parent.removeAllViews()
        for (category in categories) {
            val chip = ItemSourceChipBinding.inflate(layoutInflater, parent, false).root
            chip.text = category.name
            chip.isChecked = category.name == selectedCategory
            chip.setOnClickListener { selectCategory(category.name) }
            parent.addView(chip)
        }
        views.categoryScroll.isVisible = categories.isNotEmpty()
    }

    private fun selectCategory(name: String) {
        if (name == selectedCategory && categoryItemsLoaded) return
        selectedCategory = name
        val parent = binding.categoryChips
        for (i in 0 until parent.childCount) {
            val chip = parent.getChildAt(i) as? Chip ?: continue
            chip.isChecked = chip.text?.toString() == name
        }
        fetchCategoryFirstPage(force = true)
    }

    private fun fetchCategoryFirstPage(force: Boolean = false) {
        if (categoryItemsLoading) return
        if (categoryItemsLoaded && !force) {
            renderCategoryItems()
            return
        }
        categoryItemsLoading = true
        categoryItemsLoaded = false
        categoryHasMore = false
        categoryOffset = 0
        binding.playlistList.isVisible = false
        binding.btnPlaylistMore.isVisible = false
        hideEmpty()
        setLoading(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                NeteaseBrowse.fetchCategoryPlaylists(selectedCategory, 0, CATEGORY_PAGE_SIZE)
            }
            if (_binding == null) return@launch
            categoryItemsLoading = false
            setLoading(false)
            if (currentTab != OnlineTab.PLAYLISTS || showingDetail || playlistMode != PlaylistMode.CATEGORY) return@launch
            if (result == null) {
                categoryItems = emptyList()
                categoryItemsLoaded = false
                binding.playlistList.isVisible = false
                showEmpty(getString(R.string.online_playlists_failed)) { fetchCategoryFirstPage(force = true) }
                return@launch
            }
            categoryItems = result
            categoryItemsLoaded = true
            categoryOffset = result.size
            categoryHasMore = result.size >= CATEGORY_PAGE_SIZE
            renderCategoryItems()
        }
    }

    private fun renderCategoryItems() {
        val views = _binding ?: return
        views.categoryScroll.isVisible = categories.isNotEmpty()
        views.playlistList.isVisible = true
        playlistsAdapter.submit(categoryItems.map { summary ->
            OnlineRow(
                key = summary.id,
                title = summary.name,
                subtitle = playlistMeta(summary),
                coverUrl = summary.coverUrl,
                onClick = { loadPlaylist(summary.id, summary.name) },
            )
        })
        renderMoreButton()
        if (categoryItems.isEmpty()) {
            showEmpty(getString(R.string.online_playlists_empty)) { fetchCategoryFirstPage(force = true) }
        } else {
            hideEmpty()
        }
    }

    private fun renderMoreButton() {
        val views = _binding ?: return
        val visible = playlistMode == PlaylistMode.CATEGORY && categoryItemsLoaded && categoryHasMore
        views.btnPlaylistMore.isVisible = visible
        views.btnPlaylistMore.isEnabled = !categoryLoadingMore
        views.btnPlaylistMore.text = getString(
            if (categoryLoadingMore) R.string.online_loading_more else R.string.online_load_more
        )
    }

    private fun loadMoreCategory() {
        if (categoryLoadingMore || categoryItemsLoading || !categoryHasMore) return
        categoryLoadingMore = true
        renderMoreButton()
        val offset = categoryOffset
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                NeteaseBrowse.fetchCategoryPlaylists(selectedCategory, offset, CATEGORY_PAGE_SIZE)
            }
            if (_binding == null) return@launch
            categoryLoadingMore = false
            if (currentTab != OnlineTab.PLAYLISTS || showingDetail || playlistMode != PlaylistMode.CATEGORY) return@launch
            if (result == null) {
                Toast.makeText(requireContext(), R.string.online_load_more_failed, Toast.LENGTH_SHORT).show()
                renderMoreButton()
                return@launch
            }
            val known = categoryItems.map { it.id }.toSet()
            categoryItems = categoryItems + result.filter { it.id !in known }
            categoryOffset += result.size
            categoryHasMore = result.size >= CATEGORY_PAGE_SIZE
            renderCategoryItems()
        }
    }

    // ------------------------------------------------------------ 3. 搜索

    private fun performSearch(raw: String) {
        val query = raw.trim()
        if (query.isEmpty()) return
        settings.rememberOnlineSearch(query)
        if (showingDetail) closeDetailInternal()
        currentTab = OnlineTab.SEARCH
        settings.onlineTab = currentTab.key
        syncTabChips()
        showTabPage()
        setPageSubtitle(null)
        syncPageHeaderBack()

        searchJob?.cancel()
        searching = true
        searchResult = null
        sourceFilter = null
        searchPlaylists = emptyList()
        searchSongs = emptyList()
        searchType = SearchType.SONGS
        tagPlatforms = false
        binding.searchHome.isVisible = false
        binding.searchResultArea.isVisible = false
        binding.resultSourceScroll.isVisible = false
        binding.resultNotice.isVisible = false
        binding.resultSourceChips.removeAllViews()
        binding.chipSearchSongs.isChecked = true
        binding.chipSearchPlaylists.isChecked = false
        searchSongAdapter.submitSongs(emptyList())
        searchPlaylistAdapter.submit(emptyList())
        hideEmpty()
        setLoading(true)

        searchJob = lifecycleScope.launch {
            val multi = api.searchAll(query)
            val playlists = withContext(Dispatchers.IO) {
                runCatching { api.searchPlaylists(query) }.getOrDefault(emptyList())
            }
            if (_binding == null) return@launch
            searching = false
            setLoading(false)
            searchResult = multi
            searchPlaylists = playlists
            sourceFilter = null
            if (currentTab != OnlineTab.SEARCH || showingDetail) return@launch
            renderSearchTab()
        }
    }

    private fun clearSearchState() {
        val views = _binding ?: return
        searchResult = null
        sourceFilter = null
        searchPlaylists = emptyList()
        searchSongs = emptyList()
        tagPlatforms = false
        views.resultSourceScroll.isVisible = false
        views.resultNotice.isVisible = false
        views.resultSourceChips.removeAllViews()
        views.searchPlaylistList.isVisible = false
        searchSongAdapter.submitSongs(emptyList())
        searchPlaylistAdapter.submit(emptyList())
    }

    private fun renderSearchTab() {
        val views = _binding ?: return
        if (searching) return
        refreshRecentChips()
        val hasResult = searchResult != null || searchPlaylists.isNotEmpty()
        if (!hasResult) {
            views.searchHome.isVisible = true
            views.searchResultArea.isVisible = false
            hideEmpty()
            return
        }
        views.searchHome.isVisible = false
        views.searchResultArea.isVisible = true
        renderSearchResult()
    }

    private fun renderSearchResult() {
        val views = _binding ?: return
        views.chipSearchSongs.isChecked = searchType == SearchType.SONGS
        views.chipSearchPlaylists.isChecked = searchType == SearchType.PLAYLISTS
        if (searchType == SearchType.PLAYLISTS) {
            views.resultSourceScroll.isVisible = false
            views.resultNotice.isVisible = false
            views.searchSongList.isVisible = false
            views.searchPlaylistList.isVisible = true
            tagPlatforms = false
            searchPlaylistAdapter.submit(searchPlaylists.map { summary ->
                OnlineRow(
                    key = summary.id,
                    title = summary.name,
                    subtitle = playlistMeta(summary),
                    coverUrl = summary.coverUrl,
                    onClick = { loadPlaylist(summary.id, summary.name) },
                )
            })
            if (searchPlaylists.isEmpty()) {
                showEmpty(getString(R.string.online_search_playlists_empty))
            } else {
                hideEmpty()
            }
            return
        }
        views.searchPlaylistList.isVisible = false
        views.searchSongList.isVisible = true
        val multi = searchResult
        if (multi == null) {
            searchSongs = emptyList()
            tagPlatforms = false
            searchSongAdapter.submitSongs(emptyList())
            views.resultSourceScroll.isVisible = false
            views.resultNotice.isVisible = false
            showEmpty(getString(R.string.online_search_empty_result))
            return
        }
        val filter = sourceFilter
        val merged = multi.merged
        val songs = if (filter == null) merged else multi.perSource[filter].orEmpty()
        views.resultSourceScroll.isVisible = multi.totalCount > 0 && multi.perSource.size > 1
        rebuildSourceChips(multi, merged.size)
        tagPlatforms = filter == null
        searchSongs = songs
        searchSongAdapter.playingPath = PlaybackStateHolder.currentSong?.path
        searchSongAdapter.submitSongs(songs)
        if (songs.isEmpty()) {
            val message = if (multi.allFailed) {
                getString(R.string.online_source_all_failed)
            } else {
                getString(R.string.online_search_empty_result)
            }
            showEmpty(message)
        } else {
            hideEmpty()
        }
        updateResultNotice(multi)
    }

    private fun rebuildSourceChips(multi: MultiSearchResult, mergedCount: Int) {
        val parent = binding.resultSourceChips
        parent.removeAllViews()
        fun add(label: String, checked: Boolean, onClick: () -> Unit) {
            val chip = ItemSourceChipBinding.inflate(layoutInflater, parent, false).root
            chip.text = label
            chip.isChecked = checked
            chip.setOnClickListener { onClick() }
            parent.addView(chip)
        }
        add(getString(R.string.online_source_all, mergedCount), sourceFilter == null) {
            sourceFilter = null
            renderSearchResult()
        }
        for (id in multi.perSource.keys) {
            val count = multi.perSource[id].orEmpty().size
            val label = MusicSources.spec(id)?.let { getString(it.labelRes) } ?: getString(R.string.music_source_unknown)
            add(getString(R.string.online_source_chip, label, count), sourceFilter == id) {
                sourceFilter = id
                renderSearchResult()
            }
        }
    }

    private fun updateResultNotice(multi: MultiSearchResult) {
        val views = _binding ?: return
        if (multi.failedSources.isEmpty() || multi.totalCount == 0) {
            views.resultNotice.isVisible = false
            return
        }
        val names = multi.failedSources.mapNotNull { id ->
            MusicSources.spec(id)?.let { getString(it.labelRes) }
        }
        if (names.isEmpty()) {
            views.resultNotice.isVisible = false
            return
        }
        views.resultNotice.text = getString(R.string.online_source_failed_note, names.joinToString("、"))
        views.resultNotice.isVisible = true
    }

    /** 「最近搜过」chips：搜索页空态显示；点一下直接填回搜索框并重搜。 */
    private fun refreshRecentChips() {
        val views = _binding ?: return
        val recent = settings.recentOnlineSearches
        views.recentChips.removeAllViews()
        views.recentSection.isVisible = recent.isNotEmpty()
        for (keyword in recent) {
            val chip = ItemSourceChipBinding.inflate(layoutInflater, views.recentChips, false).root
            chip.isCheckable = false
            chip.isChecked = false
            chip.text = keyword
            chip.setOnClickListener {
                views.searchInput.setText(keyword)
                views.searchInput.setSelection(keyword.length)
                performSearch(keyword)
            }
            views.recentChips.addView(chip)
        }
    }

    // ------------------------------------------------------------ 4. 我的

    private fun refreshMine() {
        val views = _binding ?: return
        val account = accounts.account(MusicSources.NETEASE)
        val loggedIn = accounts.accounts().filter { !it.expired }
        when {
            loggedIn.isNotEmpty() -> {
                views.mineAccountTitle.text = if (loggedIn.size == 1) {
                    getString(R.string.online_mine_account_logged_in, loggedIn[0].nickname)
                } else {
                    getString(R.string.online_mine_account_logged_multi, loggedIn.size)
                }
                views.mineAccountSummary.text = getString(R.string.online_mine_account_logged_in_summary)
                views.mineAccountAction.text = getString(R.string.online_mine_account_action_manage)
            }
            account != null -> {
                views.mineAccountTitle.text = getString(R.string.online_mine_account_expired_title)
                views.mineAccountSummary.text = getString(R.string.online_mine_account_expired_summary)
                views.mineAccountAction.text = getString(R.string.online_mine_account_action_relogin)
            }
            else -> {
                val title = accounts.accounts().firstOrNull { it.expired }
                if (title != null) {
                    views.mineAccountTitle.text = getString(R.string.online_mine_account_expired_title)
                    views.mineAccountSummary.text = getString(R.string.online_mine_account_expired_summary)
                    views.mineAccountAction.text = getString(R.string.online_mine_account_action_relogin)
                } else {
                    views.mineAccountTitle.text = getString(R.string.online_mine_account_login_title)
                    views.mineAccountSummary.text = getString(R.string.online_mine_account_login_summary)
                    views.mineAccountAction.text = getString(R.string.online_mine_account_action_login)
                }
            }
        }
        views.mineFavoritesSubtitle.text = getString(R.string.online_mine_count, library.standaloneFavoriteSongs().size)
        views.mineRecentSubtitle.text = getString(R.string.online_mine_count, library.recentSongs().size)
        renderUserPlaylists()
        renderPlatformPlaylists(account)
    }

    private fun renderUserPlaylists() {
        val views = _binding ?: return
        val list = views.mineUserPlaylistList
        list.removeAllViews()
        val userPlaylists = library.userPlaylists()
        views.mineUserPlaylistEmpty.isVisible = userPlaylists.isEmpty()
        for (playlist in userPlaylists) {
            val row = ItemOnlinePlaylistRowBinding.inflate(layoutInflater, list, false)
            row.title.text = playlist.name
            row.subtitle.text = getString(R.string.online_playlist_tracks, playlist.trackLocalIds.size)
            OnlineCoverLoader.load(row.cover, playlist.coverUrl)
            row.root.setOnClickListener { openUserPlaylist(playlist.id) }
            row.root.setOnLongClickListener {
                showPlaylistOptions(playlist)
                true
            }
            list.addView(row.root)
        }
    }

    private fun renderPlatformPlaylists(account: LinkedAccount?) {
        val views = _binding ?: return
        val list = views.minePlatformList
        val notice = views.minePlatformNotice
        val cookie = if (account != null && !account.expired) accounts.cookie(MusicSources.NETEASE) else null
        if (account == null || account.expired || cookie.isNullOrBlank()) {
            minePlatformGroups = null
            minePlatformCacheKey = null
            list.removeAllViews()
            list.isVisible = false
            notice.isVisible = true
            notice.isClickable = false
            notice.setOnClickListener(null)
            notice.text = if (account == null) {
                getString(
                    R.string.online_mine_platform_need_login,
                    getString(MusicSources.labelRes(MusicSources.NETEASE)),
                )
            } else {
                getString(R.string.online_mine_platform_expired)
            }
            return
        }
        val cacheKey = "${account.userId}:${account.loggedInAt}"
        val cached = minePlatformGroups
        if (cached != null && minePlatformCacheKey == cacheKey) {
            renderPlatformGroups(cached)
            return
        }
        if (minePlatformLoading) return
        minePlatformLoading = true
        minePlatformGroups = null
        minePlatformCacheKey = null
        list.removeAllViews()
        list.isVisible = false
        notice.isVisible = true
        notice.isClickable = false
        notice.setOnClickListener(null)
        notice.text = getString(R.string.online_mine_platform_loading)
        val uid = account.userId
        val expectedCookie = cookie
        lifecycleScope.launch {
            val groups = withContext(Dispatchers.IO) { NeteaseBrowse.fetchUserPlaylists(uid, expectedCookie) }
            if (_binding == null) return@launch
            minePlatformLoading = false
            // 期间账号可能已切换 / 退出：只接受仍对应当前账号与凭据的结果
            val nowAccount = accounts.account(MusicSources.NETEASE)
            if (nowAccount == null || nowAccount.expired || nowAccount.userId != uid ||
                accounts.cookie(MusicSources.NETEASE) != expectedCookie
            ) {
                if (currentTab == OnlineTab.MINE && !showingDetail) refreshMine()
                return@launch
            }
            if (currentTab != OnlineTab.MINE || showingDetail) return@launch
            if (groups == null) {
                minePlatformGroups = null
                minePlatformCacheKey = null
                list.isVisible = false
                notice.isVisible = true
                notice.isClickable = true
                notice.text = getString(R.string.online_mine_platform_failed)
                notice.setOnClickListener { refreshMine() }
                return@launch
            }
            minePlatformGroups = groups
            minePlatformCacheKey = cacheKey
            renderPlatformGroups(groups)
        }
    }

    private fun renderPlatformGroups(groups: PlatformPlaylistGroups) {
        val views = _binding ?: return
        val list = views.minePlatformList
        val notice = views.minePlatformNotice
        list.removeAllViews()
        notice.setOnClickListener(null)
        notice.isClickable = false
        if (groups.created.isEmpty() && groups.subscribed.isEmpty()) {
            list.isVisible = false
            notice.isVisible = true
            notice.text = getString(R.string.online_mine_platform_empty)
            return
        }
        notice.isVisible = false
        list.isVisible = true
        addPlatformGroup(list, getString(R.string.online_mine_platform_created, groups.created.size), groups.created)
        addPlatformGroup(list, getString(R.string.online_mine_platform_subscribed, groups.subscribed.size), groups.subscribed)
    }

    private fun addPlatformGroup(parent: LinearLayout, header: String, items: List<OnlinePlaylistSummary>) {
        if (items.isEmpty()) return
        val headerView = TextView(requireContext()).apply {
            text = header
            textSize = 13f
            setPadding(dp(20), dp(8), dp(20), dp(2))
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        parent.addView(headerView)
        for (item in items) {
            val row = ItemOnlinePlaylistRowBinding.inflate(layoutInflater, parent, false)
            row.title.text = item.name
            row.subtitle.text = playlistMeta(item)
            OnlineCoverLoader.load(row.cover, item.coverUrl)
            row.root.setOnClickListener { loadPlaylist(item.id, item.name) }
            parent.addView(row.root)
        }
    }

    private fun openUserPlaylist(id: String) {
        val playlist = library.findPlaylist(id) ?: return
        showPlaylistDetail(
            title = playlist.name,
            songs = library.songsForPlaylist(id),
            userPlaylistId = id,
            emptyMessage = getString(R.string.online_playlist_empty),
        )
    }

    private fun showPlaylistOptions(playlist: UserPlaylist) {
        val context = requireContext()
        val options = arrayOf(
            getString(R.string.online_playlist_rename),
            getString(R.string.online_playlist_delete),
        )
        MaterialAlertDialogBuilder(context)
            .setTitle(playlist.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showPlaylistNameDialog(
                        titleRes = R.string.online_playlist_rename_title,
                        initial = playlist.name,
                        confirmRes = R.string.online_playlist_rename,
                    ) { name ->
                        library.renamePlaylist(playlist.id, name)
                        Toast.makeText(context, R.string.online_playlist_renamed, Toast.LENGTH_SHORT).show()
                        if (_binding != null) refreshMine()
                    }
                    1 -> confirmDeletePlaylist(playlist)
                }
            }
            .show()
    }

    private fun confirmDeletePlaylist(playlist: UserPlaylist) {
        val context = requireContext()
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.online_playlist_delete)
            .setMessage(getString(R.string.online_playlist_delete_message, playlist.name))
            .setNegativeButton(R.string.online_playlist_cancel, null)
            .setPositiveButton(R.string.online_playlist_delete_confirm) { _, _ ->
                library.deletePlaylist(playlist.id)
                Toast.makeText(context, R.string.online_playlist_deleted, Toast.LENGTH_SHORT).show()
                if (_binding != null) refreshMine()
            }
            .show()
    }

    private fun showPlaylistNameDialog(
        titleRes: Int,
        initial: String,
        confirmRes: Int,
        onConfirm: (String) -> Unit,
    ) {
        val context = requireContext()
        val input = EditText(context).apply {
            setText(initial)
            hint = getString(R.string.online_playlist_name_hint)
            isSingleLine = true
            setSelection(text.length)
        }
        val container = FrameLayout(context).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(titleRes)
            .setView(container)
            .setNegativeButton(R.string.online_playlist_cancel, null)
            .setPositiveButton(confirmRes) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    Toast.makeText(context, R.string.online_playlist_name_required, Toast.LENGTH_SHORT).show()
                } else {
                    onConfirm(name)
                }
            }
            .show()
    }

    // ------------------------------------------------------------ 详情页

    private fun loadPlaylist(playlistId: String, title: String) {
        setLoading(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { api.loadPlaylist(playlistId, title) }
            if (_binding == null) return@launch
            setLoading(false)
            if (!result.ok) {
                val message = result.errorMessage ?: getString(R.string.online_load_failed)
                Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
                return@launch
            }
            showPlaylistDetail(
                title = title.ifBlank { result.summary?.name.orEmpty() },
                songs = result.songs,
                playlistId = playlistId,
                summary = result.summary,
                allowFavorite = true,
            )
        }
    }

    private fun showLocalSongsDetail(title: String, songs: List<Song>, emptyMessage: String) {
        showPlaylistDetail(title = title, songs = songs, allowFavorite = false, emptyMessage = emptyMessage)
    }

    private fun showPlaylistDetail(
        title: String,
        songs: List<Song>,
        playlistId: String? = null,
        summary: OnlinePlaylistSummary? = null,
        allowFavorite: Boolean = false,
        userPlaylistId: String? = null,
        emptyMessage: String? = null,
    ) {
        showingDetail = true
        activePlaylistId = playlistId
        activeUserPlaylistId = userPlaylistId
        activePlaylistTitle = title
        activePlaylistSummary = summary
        activePlayableSongs = songs
        allowFavoritePlaylist = allowFavorite && !playlistId.isNullOrBlank()

        showTabPage()
        hideEmpty()
        setPageSubtitle(title)
        syncPageHeaderBack()
        renderDetailSongs(emptyMessage ?: getString(R.string.online_empty))
        updatePlaylistActionBar()
    }

    private fun renderDetailSongs(emptyMessage: String) {
        if (_binding == null) return
        detailSongAdapter.playingPath = PlaybackStateHolder.currentSong?.path
        detailSongAdapter.submitSongs(activePlayableSongs)
        if (activePlayableSongs.isEmpty()) {
            showEmpty(emptyMessage)
        } else {
            hideEmpty()
        }
    }

    private fun closeDetailInternal() {
        showingDetail = false
        activePlaylistId = null
        activeUserPlaylistId = null
        activePlaylistTitle = null
        activePlaylistSummary = null
        activePlayableSongs = emptyList()
        allowFavoritePlaylist = false
        if (_binding != null) binding.playlistActionBar.isVisible = false
    }

    /** 切歌单浏览方式时若详情开着，先退回页签再切。 */
    private fun clearDetailIfOpen() {
        if (!showingDetail) return
        closeDetailInternal()
        showTabPage()
        setPageSubtitle(null)
        syncPageHeaderBack()
    }

    private fun updatePlaylistActionBar() {
        val views = _binding ?: return
        val hasSongs = activePlayableSongs.isNotEmpty()
        views.playlistActionBar.isVisible = hasSongs
        views.btnPlayAll.isEnabled = hasSongs
        views.btnShufflePlay.isEnabled = hasSongs
        when {
            allowFavoritePlaylist -> {
                views.btnFavoritePlaylist.isVisible = true
                val saved = activePlaylistId?.let { library.findImportedPlaylist(it) } != null
                views.btnFavoritePlaylist.text = getString(R.string.online_favorite_playlist)
                views.btnFavoritePlaylist.setIconResource(
                    if (saved) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off
                )
                views.btnFavoritePlaylist.isEnabled = !saved
                views.btnFavoritePlaylist.alpha = if (saved) 0.7f else 1f
            }
            activeUserPlaylistId != null -> {
                views.btnFavoritePlaylist.isVisible = true
                val song = PlaybackStateHolder.currentSong?.takeIf { MediaPath.parseOnline(it.path) != null }
                val exists = song != null && isInUserPlaylist(activeUserPlaylistId.orEmpty(), song)
                val enabled = song != null && !exists
                views.btnFavoritePlaylist.text = getString(
                    if (exists) R.string.online_add_playing_exists else R.string.online_add_playing
                )
                views.btnFavoritePlaylist.setIconResource(android.R.drawable.ic_input_add)
                views.btnFavoritePlaylist.isEnabled = enabled
                views.btnFavoritePlaylist.alpha = if (enabled) 1f else 0.6f
            }
            else -> views.btnFavoritePlaylist.isVisible = false
        }
    }

    private fun isInUserPlaylist(playlistId: String, song: Song): Boolean {
        val parts = MediaPath.parseOnline(song.path) ?: return false
        val playlist = library.findPlaylist(playlistId) ?: return false
        return playlist.trackLocalIds.any { id ->
            val ref = library.findTrack(id) ?: return@any false
            ref.source == parts.source && ref.trackId == parts.trackId
        }
    }

    private fun addPlayingToUserPlaylist() {
        val playlistId = activeUserPlaylistId ?: return
        val song = PlaybackStateHolder.currentSong?.takeIf { MediaPath.parseOnline(it.path) != null }
        if (song == null) {
            Toast.makeText(requireContext(), R.string.online_add_playing_no_song, Toast.LENGTH_SHORT).show()
            return
        }
        if (isInUserPlaylist(playlistId, song)) {
            Toast.makeText(requireContext(), R.string.online_add_playing_exists, Toast.LENGTH_SHORT).show()
            return
        }
        val ref = api.refFromSong(song)?.copy(localId = MediaPath.newLocalId()) ?: return
        library.addTrackToPlaylist(playlistId, ref)
        val name = library.findPlaylist(playlistId)?.name.orEmpty()
        Toast.makeText(requireContext(), getString(R.string.online_add_playing_done, name), Toast.LENGTH_SHORT).show()
        activePlayableSongs = library.songsForPlaylist(playlistId)
        renderDetailSongs(getString(R.string.online_playlist_empty))
        updatePlaylistActionBar()
    }

    private fun playActivePlaylist(shuffle: Boolean) {
        val songs = activePlayableSongs
        if (songs.isEmpty()) return
        setPlayMode(if (shuffle) PlaybackMode.SHUFFLE else PlaybackMode.ORDER)
        val index = if (shuffle) songs.indices.random() else 0
        (activity as? MainHost)?.selectDestination(Destination.PLAYER)
        (activity as? MainHost)?.playSongSubset(songs, index, LibraryKind.ONLINE)
    }

    private fun favoriteActivePlaylist() {
        val playlistId = activePlaylistId ?: return
        val title = activePlaylistTitle.orEmpty()
        val summary = activePlaylistSummary
        if (library.findImportedPlaylist(playlistId) != null) {
            Toast.makeText(requireContext(), R.string.online_playlist_already_saved, Toast.LENGTH_SHORT).show()
            updatePlaylistActionBar()
            return
        }
        setLoading(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                api.loadPlaylist(playlistId, title.ifBlank { summary?.name })
            }
            if (_binding == null) return@launch
            setLoading(false)
            if (!result.ok) {
                val message = result.errorMessage ?: getString(R.string.online_load_failed)
                Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val importName = title.ifBlank { result.summary?.name.orEmpty() }.ifBlank { "在线歌单" }
            library.importPlaylist(
                importName,
                playlistId,
                result.songs,
                api,
                result.summary?.coverUrl ?: summary?.coverUrl
            )
            Toast.makeText(
                requireContext(),
                getString(R.string.online_playlist_saved_count, result.songs.size),
                Toast.LENGTH_SHORT
            ).show()
            updatePlaylistActionBar()
        }
    }

    private fun setPlayMode(mode: PlaybackMode) {
        val intent = Intent(requireContext(), MusicPlaybackService::class.java).apply {
            action = MusicPlaybackService.ACTION_SET_MODE
            putExtra(MusicPlaybackService.EXTRA_MODE, mode.ordinal)
        }
        runCatching {
            ContextCompat.startForegroundService(requireContext(), intent)
        }
    }

    // ------------------------------------------------------------ 展示辅助

    private fun playlistMeta(item: OnlinePlaylistSummary): String {
        val parts = ArrayList<String>(3)
        parts.add(getString(R.string.online_playlist_tracks, item.trackCount))
        if (item.playCount > 0L) {
            parts.add(getString(R.string.online_playlist_plays, formatCount(item.playCount)))
        }
        item.creator?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        return parts.joinToString(" · ")
    }

    private fun showEmpty(message: String, retry: (() -> Unit)? = null) {
        val views = _binding ?: return
        views.emptyText.text = message
        views.emptyText.isVisible = true
        if (retry != null) {
            views.emptyText.isClickable = true
            views.emptyText.setOnClickListener { retry() }
        } else {
            views.emptyText.isClickable = false
            views.emptyText.setOnClickListener(null)
        }
    }

    private fun hideEmpty() {
        val views = _binding ?: return
        views.emptyText.isVisible = false
        views.emptyText.setOnClickListener(null)
    }

    private fun setLoading(loading: Boolean) {
        val views = _binding ?: return
        views.loading.isVisible = loading
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatCount(value: Long): String = when {
        value >= 100_000_000 -> "${value / 100_000_000}亿"
        value >= 10_000 -> "${value / 10_000}万"
        else -> value.toString()
    }

    fun refreshLibrary() {
        if (_binding == null || showingDetail) return
        if (currentTab == OnlineTab.MINE) refreshMine()
    }

    // ------------------------------------------------------------ 页面内层级（返回键）

    /** 歌单 / 榜单详情算内层（搜索结果是「搜索」页签自身内容，不算内层）。 */
    override fun hasInnerLevel(): Boolean = _binding != null && showingDetail

    override fun handlePageBack(): Boolean {
        if (!hasInnerLevel()) return false
        closeDetailInternal()
        showTabPage()
        hideEmpty()
        setPageSubtitle(null)
        syncPageHeaderBack()
        renderCurrentTab()
        return true
    }

    override fun onStart() {
        super.onStart()
        PlaybackStateHolder.addListener(this)
    }

    override fun onStop() {
        PlaybackStateHolder.removeListener(this)
        super.onStop()
    }

    override fun onPlaybackChanged(
        song: Song?,
        playing: Boolean,
        positionMs: Long,
        lines: List<com.suisheng.player.model.LrcLine>
    ) {
        if (_binding == null) return
        searchSongAdapter.playingPath = song?.path
        detailSongAdapter.playingPath = song?.path
        if (showingDetail && activeUserPlaylistId != null) updatePlaylistActionBar()
    }

    override fun onDestroyView() {
        searchJob?.cancel()
        _binding = null
        super.onDestroyView()
    }

    // ------------------------------------------------------------ 适配器

    private inner class OnlineRowAdapter : RecyclerView.Adapter<OnlineRowAdapter.Holder>() {
        private var items: List<OnlineRow> = emptyList()

        fun submit(newItems: List<OnlineRow>) {
            items = newItems
            notifyDataSetChanged()
        }

        inner class Holder(val binding: ItemOnlinePlaylistRowBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            return Holder(ItemOnlinePlaylistRowBinding.inflate(layoutInflater, parent, false))
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.binding.title.text = item.title
            holder.binding.subtitle.text = item.subtitle
            OnlineCoverLoader.load(holder.binding.cover, item.coverUrl)
            holder.binding.root.setOnClickListener { item.onClick() }
            holder.binding.root.setOnLongClickListener(null)
        }

        override fun getItemCount(): Int = items.size
    }

    private companion object {
        const val RECOMMEND_LIMIT = 30
        const val CATEGORY_PAGE_SIZE = 30
    }
}
