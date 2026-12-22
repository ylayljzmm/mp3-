package com.suisheng.player.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.suisheng.player.MusicPlaybackService
import com.suisheng.player.R
import com.suisheng.player.SongParcelable
import com.suisheng.player.data.CoverArtFetcher
import com.suisheng.player.data.EqSettings
import com.suisheng.player.data.FavoriteStore
import com.suisheng.player.data.LyricFileStore
import com.suisheng.player.data.PerSongLyricPrefs
import com.suisheng.player.data.SettingsRepository
import com.suisheng.player.data.SongInfoLoader
import com.suisheng.player.databinding.DialogLyricSearchBinding
import com.suisheng.player.databinding.FragmentPlayerBinding
import com.suisheng.player.lrc.LyricProviderCatalog
import com.suisheng.player.model.CoverReloadOutcome
import com.suisheng.player.model.CoverReloadResult
import com.suisheng.player.model.LrcLine
import com.suisheng.player.model.LyricApplyOutcome
import com.suisheng.player.model.LyricMatchPhase
import com.suisheng.player.model.LyricMatchResult
import com.suisheng.player.model.LyricMatchStatus
import com.suisheng.player.model.PlaybackMode
import com.suisheng.player.model.Song
import com.suisheng.player.playback.AudioEffectController
import com.suisheng.player.playback.CoverReloadState
import com.suisheng.player.playback.LyricSeekMath
import com.suisheng.player.playback.PlaybackStateHolder
import com.suisheng.player.util.CoverBitmap
import com.suisheng.player.util.MediaPath
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 播放页。
 *
 * 版式在 `fragment_player.xml`（横屏 / 车机，双栏）与 `layout-port/fragment_player.xml`
 * （竖屏，三页滑动）里；背景色块在 [BackdropView]，黑胶在 [VinylRecordView]，
 * 翻页在 [SwipeDeckLayout]，信息页在 [SongInfoPageView]。
 *
 * ## 6.0 的三处结构性变化
 *
 * ① **删掉 [PlayerChromeController]**：它维护的「双栏 / 全屏歌词」两态里，
 *    全屏歌词的入口（点封面、长按封面）在 5.5.0 就已经删了，状态永远到不了；
 *    留着只是一个每帧都要判断一次的 `if`。现在歌词的呈现位置由**布局**决定：
 *    横屏在右栏，竖屏是 deck 的第 3 页 —— 不需要任何运行时状态。
 * ② **中轴拆成可横滑的页面**：信息 / 封面（/ 歌词）。
 * ③ **封面尺寸按容器动态算**（[setupCoverSizing]）：竖屏与横屏、手机与车机的
 *    格子边长差一个数量级，写死 dimen 必然在某一档上翻车。
 *
 * ## 保留的既有约束
 *
 * - `renderedStateKey` 节流：进度回调约 8Hz，不加节流会在低端车机上抖；
 * - 主题在 inflate 前套 overlay（`04 §6`），所以下面的 `?attr/` 按播放页分控色解析；
 * - 收藏图标的去重键、队列空时队列键置灰、长按歌词搜歌词 —— 全部保留。
 */
class PlayerFragment : Fragment(), PlaybackStateHolder.Listener, PageBackHandler {

    private var _binding: FragmentPlayerBinding? = null
    private val binding get() = _binding!!

    private lateinit var settings: SettingsRepository

    /** 本地收藏（`filesDir/favorites.json`）；首次用到时才创建，避免 onCreateView 里多一次 IO。 */
    private val favorites by lazy { FavoriteStore(requireContext()) }

    /** 音效（均衡器）设置（独立 prefs 文件 `eq_settings`），同样懒创建。 */
    private val eqSettings by lazy { EqSettings(requireContext()) }

    /** 每首歌的歌词偏好（偏移 / 注音语种 / 指定渠道），同样懒创建。 */
    private val perSongLyric by lazy { PerSongLyricPrefs(requireContext()) }

    private var userSeeking = false

    /** 上一帧渲染的状态关键字，挡住每秒 8 次的进度回调。 */
    private var renderedStateKey: String? = null

    /**
     * deck 当前跟随的曲目路径（切歌回黑胶页用）。
     *
     * 必须是「上一次的值」而不是「当前曲目」：`onPlaybackChanged` 每秒来 8 次，
     * 用当前曲目和自己比永远相等，永远触发不了。进页面时先与当前曲目对齐，
     * 这样首次回调（以及转屏后重建出来的首次回调）不会把恢复出来的页码打回封面。
     */
    private var deckSongPath: String? = null

    /** 收藏图标的去重关键字（`Song.path|是否已收藏`），View 重建时置空。 */
    private var favoriteUiKey: String? = null

    /**
     * 歌曲信息页**已经读进界面**的曲目路径。
     *
     * `MediaMetadataRetriever.setDataSource` 要开文件、解容器头，车机上 U 盘里的 FLAC
     * 一次几十毫秒 —— 不能跟着 8Hz 的播放回调跑。所以用它做去重：路径没变就直接返回；
     * 路径变了但用户不在信息页时也先不读，等切回信息页由 `onPageChanged` 补一次。
     *
     * 注意这是**完成态**：只在 `bind()` 真的画上去之后才写（见 [loadSongInfo]）。
     * 早先是在起协程之前就写，一旦协程被 `lifecycleScope` 取消（转屏、立刻滑走），
     * 这个键就已经落下，之后再滑到信息页会命中 `return` 而**永远不再重试**，
     * 那一页就一直显示「—」。在途状态单独用 [songInfoLoading] 表达。
     */
    private var songInfoKey: String? = null

    /** 正在读取中的路径（在途去重）：防止同一首歌连点两次滑页各起一个协程。 */
    private var songInfoLoading: String? = null

    // ---------------------------------------------------------------- 歌曲匹配（6.0）

    /** 候选面板（同一时刻只允许一个：再开就先把上一个收掉）。 */
    private var matchPanel: SongMatchPanel? = null

    /**
     * 已经发过「补齐候选有没有时间轴」的键。
     *
     * 状态回调一次搜索会来好几帧（SEARCHING → 候选 → 探测中 → 探测完），
     * 没有这个去重就会每帧都发一次 `ACTION_MATCH_PROBE`，服务那边刚起就被 cancel。
     */
    private var probeRequestedKey: String? = null

    /**
     * 面板上一次跟过的曲目路径。
     *
     * 换歌要把面板收起来 —— 它显示的是上一首的候选，留着就是「点了换到别的歌上去」。
     * 与 `deckSongPath` 同样的写法：存「上一次的值」，因为 `onPlaybackChanged` 每秒来 8 次。
     */
    private var lastSongPathForMatch: String? = null

    /** 正在「换…」的那一行（`null` = 空闲）。结果回来后的下一次 `update` 把它复位。 */
    private var matchBusyRowIndex: Int? = null

    /**
     * 提示条的去重键（阶段 + 候选数 + 有没有歌词）。
     *
     * `refreshLyricNotice()` 挂在 8Hz 的播放回调上，每次都 `getString` 拼一遍文案是白烧 CPU；
     * 这三个字段就是 [buildLyricNotice] 的全部输入。
     */
    private var lyricNoticeKey: String? = null

    // ---------------------------------------------------------------- 生命周期

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        settings = SettingsRepository(requireContext())
        // §6 播放页分控：以全局主题为底，再把播放页 overlay 叠上去。
        // 直接用 overlay 当 theme 会丢掉 colorSurface 等其余 token（overlay 没有 parent），
        // 所以必须是「全局主题 + applyStyle(overlay)」两步。
        val wrapper = ContextThemeWrapper(requireContext(), settings.themeStyleRes())
        runCatching { wrapper.theme.applyStyle(settings.playerThemeStyleRes(), true) }
        _binding = FragmentPlayerBinding.inflate(inflater.cloneInContext(wrapper), container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        bindTransport()
        bindActionRow()
        bindTopBar()
        setupSlider()
        setupSwipeDeck()
        setupCoverSizing()
        setupSongInfo()
        applyLyricPaneGap()

        binding.scrollLyricView.setFadeColor(
            MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurface)
        )
        binding.scrollLyricView.setOnLongClickListener {
            // 既有功能：长按歌词搜歌词。别在这里弄丢（期 5 才做手动纠错）
            showLyricSearchDialog()
            true
        }
        // 6.0 歌词区的两个回调：点某一行 = 从那句开始唱；点提示条（或无词时的空白区）= 开匹配面板
        binding.scrollLyricView.onLineTap = { _, line -> playFromLyricLine(line) }
        binding.scrollLyricView.onNoticeTap = { handleLyricNoticeTap() }
        refreshLyricNotice()
        binding.scrollLyricView.resetToFollow(immediate = true)

        updateFavoriteUi(PlaybackStateHolder.currentSong)

        renderState()
        // renderState() 只画标题 / 播放键 / 黑胶这类低频状态，歌词这一帧得单独补：
        // 进页面时还没有任何 onPlaybackChanged 回调，不补就是一片空白歌词。
        // 位置取叠加后的时间轴（文件内偏移 + 用户偏移），与 onPlaybackChanged 同口径。
        binding.scrollLyricView.update(
            PlaybackStateHolder.lrcLines,
            PlaybackStateHolder.timebase.effectivePositionMs,
        )
        renderCover(PlaybackStateHolder.coverArtPath)
        updateProgressUi(PlaybackStateHolder.positionMs, PlaybackStateHolder.durationMs)
        // 与当前曲目对齐：首次回调不应该被当成「切歌」，否则 deck 恢复出来的页码会被打回封面
        deckSongPath = PlaybackStateHolder.currentSong?.path
        // 同理：匹配面板的「上一次曲目」也要先对齐，否则首个播放回调就会把面板收掉
        lastSongPathForMatch = PlaybackStateHolder.currentSong?.path
    }

    override fun onStart() {
        super.onStart()
        PlaybackStateHolder.addListener(this)
        // 离开播放页再回来 ⇒ 回到跟随（6.0：浏览态不会自己回退，只能靠这些显式事件）
        binding.scrollLyricView.resetToFollow(immediate = true)
        // 设置页改完开关返回播放页会走这里；避免在每帧 animator 回调里读 SharedPreferences。
        binding.vinylRecord.coverSpinsWithDisc = settings.spinCoverWithDisc
        if (PlaybackStateHolder.isPlaying) binding.vinylRecord.resumeSpin()
    }

    override fun onStop() {
        PlaybackStateHolder.removeListener(this)
        _binding?.scrollLyricView?.resetToFollow(immediate = true)
        // 面板是 Dialog，不随 Fragment 停而消失；离开播放页还留着它，回来就是「浮在半空」
        dismissMatchPanel()
        // 后台/息屏不再转；不清角度，回来接着转
        binding.vinylRecord.pauseSpin()
        super.onStop()
    }

    override fun onDestroyView() {
        _binding = null
        // 视图重建后图标从 XML 的默认态开始，去重键必须跟着失效，否则不会重画
        favoriteUiKey = null
        // 同理：视图重建后歌曲信息页是空白 XML，下一次滑到它要重新读一遍
        songInfoKey = null
        // 在途键也一起清：viewLifecycleOwner 的协程此刻正在被取消，别让它挡住下一次读取
        songInfoLoading = null
        // 匹配面板 / 提示条的去重键同样跟着视图走：新视图还没有任何浮层
        matchPanel = null
        probeRequestedKey = null
        matchBusyRowIndex = null
        lyricNoticeKey = null
        super.onDestroyView()
    }

    // ---------------------------------------------------------------- 事件绑定

    private fun bindTransport() {
        binding.btnPlayPause.setOnClickListener { sendAction(MusicPlaybackService.ACTION_TOGGLE) }
        binding.btnNext.setOnClickListener { sendAction(MusicPlaybackService.ACTION_NEXT) }
        binding.btnPrev.setOnClickListener { sendAction(MusicPlaybackService.ACTION_PREV) }
    }

    /** 功能行 5 键：播放模式 / 收藏 / 音效 / 队列 / 歌曲信息（纯图标，无文字标签）。 */
    private fun bindActionRow() {
        binding.btnMode.setOnClickListener { toggleMode() }
        binding.btnActionFavorite.setOnClickListener { toggleFavorite() }
        binding.btnActionSound.setOnClickListener { openEqPanel() }
        binding.btnQueue.setOnClickListener { openQueuePanel() }
        binding.btnActionInfo.setOnClickListener { openSongInfoPanel() }
    }

    private fun bindTopBar() {
        binding.btnDrawerMenu.setOnClickListener {
            (activity as? MainHost)?.openDrawer()
        }
        // 5.8.0（需求 4）：歌词调节的常驻入口。以前只能从「更多 → 歌词调节」进，
        // 听歌时觉得对不上要先点两下才摸到滑杆，这里直接放到顶栏。
        // 6.2：顶栏右侧的调节图标改为「歌词与匹配」二级目录（重新匹配 / 换一版 /
        // 搜别的版本 / 纯音乐 / 歌词时间与显示都在里面），菜单本身不再直开调节面板。
        binding.btnLyricTune.setOnClickListener { openSongMatchPanel() }
        binding.btnMore.setOnClickListener { openMorePanel() }
    }

    private fun setupSlider() {
        val slider = binding.progressSlider
        // 拖动中把两条时间都转成主色、滑块从 13dp 放大到 16dp；
        // 静止态的颜色与半径取自 XML（@dimen/player_slider_thumb_radius = 6.5dp 半径）。
        val idleTextColor = MaterialColors.getColor(
            binding.timeCurrent,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
        )
        val activeTextColor = MaterialColors.getColor(
            binding.timeCurrent,
            com.google.android.material.R.attr.colorPrimary,
        )
        // BaseSlider 的 thumbRadius 是 @Px int，不是 float
        val thumbIdlePx = resources.getDimensionPixelSize(R.dimen.player_slider_thumb_radius)
        val thumbActivePx = resources.getDimensionPixelSize(R.dimen.player_slider_thumb_radius_active)

        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                userSeeking = true
                slider.thumbRadius = thumbActivePx
                binding.timeCurrent.setTextColor(activeTextColor)
                binding.timeTotal.setTextColor(activeTextColor)
                // 竖屏把进度行搬进了黑胶页（需求 6），它现在躺在 deck 里：
                // 横向拖动进度条和「横向翻页」是同一个手势方向，不在这里挡住，
                // 拖到一半整页就翻走了。按下即挡住，松手立刻放开。
                binding.swipeDeck.requestDisallowInterceptTouchEvent(true)
            }

            override fun onStopTrackingTouch(slider: Slider) {
                userSeeking = false
                binding.swipeDeck.requestDisallowInterceptTouchEvent(false)
                slider.thumbRadius = thumbIdlePx
                binding.timeCurrent.setTextColor(idleTextColor)
                binding.timeTotal.setTextColor(idleTextColor)
                // 只有抬手才 seek，拖动过程中不打断播放
                val target = slider.value.toLong()
                seekTo(target)
                // 6.0：拖进度条松手 ⇒ 回到跟随（歌词在手上有「浏览态」，拖完就该跟着走）
                binding.scrollLyricView.returnToFollow()
                // 先把界面钉到手抬起的值，避免下一次状态回调把滑块弹回旧位置
                updateProgressUi(target, PlaybackStateHolder.durationMs)
            }
        })

        // 拖动过程中「当前时间」实时跟手（只动文字，不动播放位置）
        slider.addOnChangeListener { _, value, fromUser ->
            if (fromUser && userSeeking) {
                binding.timeCurrent.text = formatTime(value.toLong())
            }
        }
    }

    // ---------------------------------------------------------------- 滑动页

    /**
     * 信息页加载与页切换回调。
     *
     * 页数从 [SwipeDeckLayout.pageCount]（= 子 View 数）读：竖屏 3 页、横屏 2 页，
     * 两个布局共用一份 ViewBinding，写死数字必然在另一侧越界。
     *
     * **初始页不在这里定**：`SwipeDeckLayout` 自己会在 `onFinishInflate` 的 `post{}` 里
     * 定位（没有存档 → `pageCover`；有存档 → 旋转前停的那一页）。这里如果也 setCurrent
     * 一次，就会把刚恢复出来的页码覆盖回封面页 —— 转屏后从歌词页跳回封面就是这么来的。
     *
     * 5.10.0 C12：页码圆点（`pageDots`）已从两份 `fragment_player.xml` 里**彻底删除**，
     * 不再只是 `visibility = GONE`。它此前是「永远隐藏、不塞子 View、不响应切页」的
     * 死节点，留着白占一档 `player_dots_height` 的竖向空间，且每次改版都要同步维护两份布局。
     */
    private fun setupSwipeDeck() {
        if (isDualPane()) {
            // 5.7.1（需求 5）：车机横屏的「左滑信息页」与功能行的「歌曲信息」按钮重复，
            // 且横滑容易误触。这里只在**运行时**把该页从 deck 摘掉：XML 里的 id 全部保留。
            // 竖屏三页不受影响；原页的 12 行技术字段已并入 SongInfoPanel，不会丢字段。
            binding.swipeDeck.removeView(binding.pageInfo)
            val cover = binding.swipeDeck.indexOfPage(R.id.pageCover)
            if (cover >= 0) binding.swipeDeck.setCurrent(cover, animate = false)
        }
        binding.swipeDeck.onPageChanged = { index ->
            if (index == infoPageIndex()) loadSongInfo()
        }
    }

    private fun infoPageIndex(): Int = binding.swipeDeck.indexOfPage(R.id.pageInfo)

    private fun currentPageIsInfo(): Boolean {
        val index = infoPageIndex()
        return index >= 0 && binding.swipeDeck.currentIndex == index
    }

    // ---------------------------------------------------------------- 三页归位（需求 6）

    /**
     * 当前停在哪一页就该不该回封面：非封面页返回封面页下标，已经在封面页返回 null。
     *
     * 返回 `null` 同时也是「这个形态没有封面页」的答案 —— 两个布局里 `pageCover`
     * 都存在，但用 `indexOfPage` 查而不是写死下标，转屏换布局时不会指错页。
     */
    private fun coverReturnTarget(): Int? {
        val deck = _binding?.swipeDeck ?: return null
        val cover = deck.indexOfPage(R.id.pageCover)
        if (cover < 0) return null
        return if (deck.currentIndex == cover) null else cover
    }

    /** 切歌时回到黑胶页：歌词页/信息页都是「看这一首」的上下文，换歌还停在那儿会让人以为没刷新。 */
    private fun returnToCoverOnSongChange(songPath: String?) {
        val previous = deckSongPath
        deckSongPath = songPath
        if (songPath == null || previous == null || previous == songPath) return
        val target = coverReturnTarget() ?: return
        binding.swipeDeck.setCurrent(target, animate = false)
    }

    override fun hasInnerLevel(): Boolean = coverReturnTarget() != null

    /**
     * 返回键的第三级：播放器内部从歌词页 / 信息页退回黑胶页。
     *
     * 顺序由 `MainActivity.goBack()` 决定（抽屉 → 页面内层 → 目的地栈）。放在这里
     * 是因为歌词页全页化之后没有任何可见的「返回」控件，只能靠侧滑；不接管返回键
     * 的话用户按一下就直接退出 App 了。
     */
    override fun handlePageBack(): Boolean {
        val target = coverReturnTarget() ?: return false
        binding.swipeDeck.setCurrent(target, animate = true)
        return true
    }

    // ---------------------------------------------------------------- 封面尺寸

    /**
     * 封面边长跟着格子算：`min(可用宽, 可用高)`，两边各让 8dp 余量，夹在 120dp ~ 420dp。
     *
     * 为什么用 `addOnLayoutChangeListener` 而不是一次性的 `doOnLayout`：
     * 旋转屏幕、切分屏、抽屉展开都会让格子变成另一个尺寸，只算一次会留下一个
     * 「封面比格子大」或「封面缩成一小块」的旧值。
     *
     * 为什么必须先比对尺寸再写 `layoutParams`：改子 View 的布局参数会再触发一次
     * 该容器的 layout，不做去重就是「layout → 监听 → layout」的死循环。
     */
    private fun setupCoverSizing() {
        // 监听 coverSlot 而不是 pageCover：竖屏把控件行搬进黑胶页之后，整页高度包含了
        // 歌名 / 进度 / 播放键 / 功能行，按整页算出来的正方形会盖住这些控件。
        // coverSlot 是「控件行以上那块空地」，横屏时它等于整页，两种形态一条路径。
        binding.coverSlot.addOnLayoutChangeListener { view, _, _, right, bottom, _, _, _, _ ->
            val width = right - view.left
            val height = bottom - view.top
            if (width > 0 && height > 0) {
                val pad = dp(COVER_PADDING_DP)
                val size = min(width - 2 * pad, height - 2 * pad)
                    .coerceIn(dp(COVER_MIN_SIZE_DP), dp(COVER_MAX_SIZE_DP))
                applyCoverSize(size)
            }
        }
    }

    private fun applyCoverSize(size: Int) {
        if (size <= 0) return
        val params = binding.vinylRecord.layoutParams ?: return
        if (params.width == size && params.height == size) return
        params.width = size
        params.height = size
        binding.vinylRecord.layoutParams = params
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- 栏间距

    /**
     * 横屏双栏的「左右栏间距」落地：只改右栏歌词 View 的 `paddingStart`，
     * `paddingTop` / `paddingEnd` / `paddingBottom` 一律保留原值。
     *
     * 口径：XML 里的 `@dimen/player_lyrics_padding_start` 只是默认值，运行时以
     * 设置项 [SettingsRepository.lyricPaneGapDp] 为准；`paddingEnd`（歌词区右边界留白）
     * 和上下边界不吃这个值，所以两栏顶边/底边不会位移。
     *
     * 竖屏是三页 deck、没有右栏，歌词页两侧由 `player_side_padding` 自己管，
     * 这里整段跳过 —— 否则会把竖屏歌词页的左右留白也一起改窄。
     */
    private fun applyLyricPaneGap() {
        // 判形态用「父容器类型」而不是 `Configuration.orientation`：横屏布局里歌词挂在
        // 两栏 LinearLayout 的右栏，竖屏挂在 SwipeDeckLayout（FrameLayout）的歌词页里。
        // `configChanges` 声明了 orientation 不重建 Activity，转屏时布局未必重新 inflate，
        // 那一刻 orientation 已经变了、视图层级却还是旧的 —— 按父容器判就不会改错地方。
        if (!isDualPane()) return
        val view = binding.scrollLyricView
        ViewCompat.setPaddingRelative(
            view,
            dp(settings.lyricPaneGapDp),
            view.paddingTop,
            view.paddingEnd,
            view.paddingBottom,
        )
    }

    private fun isDualPane(): Boolean = binding.scrollLyricView.parent is LinearLayout

    // ---------------------------------------------------------------- 歌曲信息

    /**
     * 信息页的初始数据 + 封面。
     *
     * 第一次进页面就把数据读好（一次 IO 换一次「滑过去不是空白」），之后由
     * [onPlaybackChanged] 与 [setupSwipeDeck] 里的 `onPageChanged` 按需刷新。
     * 封面**不在这里读** —— 播放服务解出内嵌封面往往晚于曲目信息，
     * 由 [onCoverChanged] 单独补（见那里的注释）。
     */
    private fun setupSongInfo() {
        loadSongInfo()
    }

    /**
     * 读当前曲目的技术参数 + 封面。已完成 / 在途两个键都命中时直接返回
     * （详见 [songInfoKey] 与 [songInfoLoading] 的注释）。
     *
     * `MediaMetadataRetriever` 与封面解码都必须离开主线程；`bind()` 只做
     * setText / setImageBitmap，所以整段是「IO 读 → 主线程写」两段，
     * 没有跨线程共享的可变状态。
     */
    private fun loadSongInfo() {
        val song = PlaybackStateHolder.currentSong
        val key = song?.path
        if (key == songInfoKey || key == songInfoLoading) return
        if (song == null) {
            songInfoKey = null
            binding.songInfoPage.bind(null, null, null)
            return
        }
        val hasLyrics = PlaybackStateHolder.lrcLines.isNotEmpty()
        val onlineLyrics = settings.onlineLyricsEnabled
        val appContext = requireContext().applicationContext
        songInfoLoading = key
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val payload = withContext(Dispatchers.IO) {
                    SongInfoLoader.load(appContext, song, hasLyrics, onlineLyrics) to
                        loadInfoCover(appContext, song)
                }
                if (_binding == null) return@launch
                binding.songInfoPage.bind(song, payload.first, payload.second)
                // 只有真的画上去了才算"读过"。协程被取消时（旋转/切页）这一行不会执行，
                // 下次滑到信息页会重新读一遍，而不是永远停在空白。
                songInfoKey = key
            } finally {
                // 取消也会走到这里，所以在途键不会卡死；只清自己那一把，别误删别人的
                if (songInfoLoading == key) songInfoLoading = null
            }
        }
    }

    /**
     * 取信息页封面的位图。**只在 IO 线程调用。**
     *
     * 三级来源，由近到远：
     * ① 播放服务已经落盘的当前封面（`PlaybackStateHolder.coverArtPath`）——
     *    当前曲目必然已经解过一次，直接复用，不必再开一个 `MediaMetadataRetriever`；
     * ② 自己抽一次内嵌封面：`CoverArtFetcher.fetchEmbeddedOnly` 把 `embeddedPicture`
     *    写到 `cacheDir/song_info_cover/<hash>.img` 并返回该路径；
     * ③ 都没有 → null，界面保留占位图。
     *
     * 一律走 `CoverBitmap.decode(path, maxPx)`：它内部先 `inJustDecodeBounds`
     * 再按 `inSampleSize` 降采样。车机上的内嵌封面动辄 3000×3000（ARGB_8888 ≈ 36MB），
     * 直接 `BitmapFactory.decodeFile` 就是一次 OOM。
     *
     * 注意 ① 有一瞬间可能是**上一首**的封面（播放服务换图比状态回调晚一帧）。
     * 那种情况下 [onCoverChanged] 紧接着会送来新路径并再刷一次，所以不做去抖。
     */
    private fun loadInfoCover(appContext: Context, song: Song): Bitmap? {
        CoverBitmap.decode(PlaybackStateHolder.coverArtPath, INFO_COVER_PX)?.let { return it }
        return runCatching {
            val dir = File(appContext.cacheDir, INFO_COVER_DIR)
            // 先收拾一次再写：这张图是「为一首歌临时抽出来的一次性产物」，
            // 换歌之后基本不会再被用到（复用走的是 ① 那条 coverArtPath 快路），
            // 不清理就会在车机上无限增长 —— 每首几十 KB × 几千首是很实在的几百 MB。
            pruneInfoCoverCache(dir)
            val cacheFile = File(dir, "${song.path.hashCode()}.img")
            val path = CoverArtFetcher(appContext).fetchEmbeddedOnly(song, cacheFile)
            CoverBitmap.decode(path, INFO_COVER_PX)
        }.getOrNull()
    }

    /**
     * 把信息页封面缓存裁到 [INFO_COVER_CACHE_KEEP] 个以内。
     *
     * 只在文件数超过 [INFO_COVER_CACHE_MAX] 时才动手，按 `lastModified()` 升序删最老的。
     * 特意不引入 LRU 库：这里缓存的是可再生的缩略图，误删了下次滑到信息页重抽一次即可，
     * 为它加一个依赖不值。整段 `runCatching` —— 清理失败不该影响「把封面显示出来」。
     */
    private fun pruneInfoCoverCache(dir: File) {
        runCatching {
            val files = dir.listFiles() ?: return@runCatching
            if (files.size <= INFO_COVER_CACHE_MAX) return@runCatching
            files.sortedBy { it.lastModified() }
                .take(files.size - INFO_COVER_CACHE_KEEP)
                .forEach { it.delete() }
        }
    }

    // ---------------------------------------------------------------- 播放状态

    override fun onPlaybackChanged(
        song: Song?,
        playing: Boolean,
        positionMs: Long,
        lines: List<LrcLine>,
    ) {
        renderState()
        // 歌词吃叠加后的时间轴（文件内偏移 + 用户偏移），进度条吃原始进度。
        // 这两个值必须分开取：调偏移只该让歌词动，不能把播放位置也挪走。
        binding.scrollLyricView.update(lines, PlaybackStateHolder.timebase.effectivePositionMs)
        // 6.0：提示条（待确认 / 没找到 / 纯音乐）挂在歌词区底部，跟着状态刷新；
        // 内部有去重键，8Hz 的进度回调不会反复拼文案。
        refreshLyricNotice()
        // 换歌 ⇒ 上一首的候选面板必须收起来（它的行是上一首的候选，点了会换到别的歌上）
        if (song?.path != lastSongPathForMatch) {
            lastSongPathForMatch = song?.path
            dismissMatchPanel()
        }
        if (!userSeeking) updateProgressUi(positionMs, PlaybackStateHolder.durationMs)
        // 切歌 / 恢复播放后收藏图标要跟着当前曲目走（收藏是按 Song.path 记的）
        updateFavoriteUi(song)
        // 换歌先把 deck 拉回黑胶页，再决定要不要重读信息页（页面变了 onPageChanged 会补）
        returnToCoverOnSongChange(song?.path)
        // 只在信息页可见时重读参数：停在封面页就让它保持旧值，
        // 切回信息页时 `onPageChanged` 会补一次（那边同样走 songInfoKey 去重）。
        if (currentPageIsInfo()) loadSongInfo()
    }

    override fun onPlayModeChanged(mode: PlaybackMode) {
        updateModeUi(mode)
    }

    /**
     * 队列增删 / 清空后回调。
     *
     * 面板本身每次打开都重新读 [PlaybackStateHolder.songs] 快照，所以这里不缓存队列；
     * 只把「有没有队列」映射到功能行队列键的透明度上——空队列时点开是个空面板，先给个暗示。
     */
    override fun onPlaylistChanged(songs: List<Song>) {
        val view = _binding ?: return
        val alpha = if (songs.isEmpty()) QUEUE_EMPTY_ALPHA else 1f
        view.btnQueue.alpha = alpha
    }

    override fun onCoverChanged(coverPath: String?) {
        renderCover(coverPath)
        // 信息页的封面单独补：播放服务解出内嵌封面通常晚于曲目信息，
        // 那时只需要换一张图，不该把整页 12 行文字重读一遍。
        // 复用 viewLifecycleOwner 的作用域，不新开线程池。
        if (_binding == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) { CoverBitmap.decode(coverPath, INFO_COVER_PX) }
            if (_binding == null) return@launch
            binding.songInfoPage.setCoverBitmap(bitmap)
        }
    }

    override fun onDurationChanged(durationMs: Long) {
        if (!userSeeking) updateProgressUi(PlaybackStateHolder.positionMs, durationMs)
    }

    /**
     * 6.0 匹配状态变了（搜索中 / 待确认 / 没候选 / 纯音乐 / 已选定 / 联网关着）。
     *
     * 两处要跟着动：歌词区底部的提示条，以及（面板开着时）面板里的行。
     * 面板开着还要顺手补发一次「探测候选有没有时间轴」—— 搜索是异步的，
     * 候选是**在面板已经打开之后**才回来的，`openSongMatchPanel` 那一次来不及。
     */
    override fun onLyricMatchChanged(status: LyricMatchStatus) {
        refreshLyricNotice()
        refreshMatchPanel()
        // 面板不在了（没开过 / 用户已经关掉）就不必再发探测
        if (matchPanel == null) return
        requestProbeIfNeeded(status)
    }

    /**
     * 6.0「用这一版」的结果（一次性事件，不补发）。
     *
     * 先把忙碌态收回（`matchBusyRowIndex = null`）再决定面板去留 —— 服务那边每条分支
     * 都会回报，所以「正在换…」不会永久停在按钮上。
     */
    override fun onLyricMatchResult(result: LyricMatchResult) {
        matchBusyRowIndex = null
        when (result.outcome) {
            // 下载期间切了歌 / 候选集已失效：结果丢弃，不打扰用户（面板自己会重画）
            LyricApplyOutcome.CANCELLED, LyricApplyOutcome.NO_CANDIDATE -> {
                refreshMatchPanel()
                return
            }
            // 换上了：面板的使命完成，收起来让歌词区自己说话
            LyricApplyOutcome.APPLIED -> dismissMatchPanel()
            else -> refreshMatchPanel()
        }
        val ctx = context ?: return
        val text = when (result.outcome) {
            LyricApplyOutcome.APPLIED -> if (result.coverReplaced) {
                ctx.getString(
                    R.string.lyric_apply_applied,
                    result.title?.takeIf { it.isNotBlank() }
                        ?: PlaybackStateHolder.currentSong?.title.orEmpty(),
                )
            } else {
                ctx.getString(R.string.lyric_apply_applied_lyric_only)
            }
            LyricApplyOutcome.UNCHANGED -> ctx.getString(R.string.lyric_apply_unchanged)
            LyricApplyOutcome.NO_TIMELINE -> ctx.getString(R.string.lyric_apply_no_timeline)
            LyricApplyOutcome.NO_LYRIC -> ctx.getString(R.string.lyric_apply_no_lyric)
            LyricApplyOutcome.NETWORK_FAILED -> ctx.getString(R.string.lyric_apply_network)
            LyricApplyOutcome.ONLINE_DISABLED -> ctx.getString(R.string.lyric_apply_online_disabled)
            LyricApplyOutcome.IO_FAILED -> ctx.getString(R.string.lyric_apply_io_failed)
            LyricApplyOutcome.BUSY -> ctx.getString(R.string.lyric_apply_busy)
            LyricApplyOutcome.NO_SONG -> ctx.getString(R.string.lyric_apply_no_song)
            LyricApplyOutcome.NEEDS_MEMBERSHIP -> ctx.getString(R.string.lyric_apply_needs_membership)
            else -> return
        }
        Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- 歌曲匹配（6.0）

    /**
     * 点歌词某一行：从那句开始唱（`design/20` Q8：暂停态也照唱）。
     *
     * 目标位置由 [LyricSeekMath] 算：行起点 − 文件内偏移 − 用户偏移 + 保护量
     * （保护量 `min(20, 行宽/2)`，5ms 的短行不至于一跳就跳过整行），再钳进 `[0, 时长]`。
     * 服务端会再校验一次「是不是还在这一首」，所以这里不重复判断。
     */
    private fun playFromLyricLine(line: LrcLine) {
        val song = PlaybackStateHolder.currentSong ?: return
        val ctx = context ?: return
        val tb = PlaybackStateHolder.timebase
        val target = LyricSeekMath.targetForLine(
            line.startTimeMs,
            line.endTimeMs,
            tb.fileOffsetMs,
            tb.userOffsetMs,
            PlaybackStateHolder.durationMs,
        )
        runCatching {
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, MusicPlaybackService::class.java).apply {
                    action = MusicPlaybackService.ACTION_SEEK_AND_PLAY
                    putExtra(MusicPlaybackService.EXTRA_SEEK, target)
                    putExtra(MusicPlaybackService.EXTRA_PATH, song.path)
                },
            )
        }.onFailure {
            Toast.makeText(ctx, R.string.playback_start_failed, Toast.LENGTH_SHORT).show()
        }
        // 乐观对齐：目标行的生效时间（= 行起点 + 保护量），不等服务下一帧 8Hz 的回调
        val effective = (target + tb.fileOffsetMs + tb.userOffsetMs).coerceAtLeast(0L)
        binding.scrollLyricView.hintPosition(effective)
    }

    /** 点提示条 / 点无歌词时的歌词区：纯音乐标记是「点此撤销」，其余都是开「歌词与匹配」。 */
    private fun handleLyricNoticeTap() {
        if (PlaybackStateHolder.lyricMatchStatus.phase == LyricMatchPhase.INSTRUMENTAL) {
            sendMatchAction(MusicPlaybackService.ACTION_MATCH_INSTRUMENTAL, value = 0)
        } else {
            openSongMatchPanel()
        }
    }

    /**
     * 「歌词与匹配」二级目录的入口：顶栏右侧调节图标 / 无歌词点歌词区 / 提示条。
     *
     * 打开时按状态决定要不要顺手搜一次：没有结论、没候选、联网关着、状态还是上一首的、
     * 或者候选集是空的 —— 都意味着面板里没有东西可点。
     */
    private fun openSongMatchPanel() {
        val ctx = context ?: return
        val song = PlaybackStateHolder.currentSong ?: return
        val status = PlaybackStateHolder.lyricMatchStatus
        val needSearch = status.phase == LyricMatchPhase.NONE ||
            status.phase == LyricMatchPhase.NO_CANDIDATE ||
            status.phase == LyricMatchPhase.DISABLED ||
            status.songPath != song.path ||
            status.candidates.isEmpty()
        dismissMatchPanel()
        matchPanel = SongMatchPanel.show(ctx, buildMatchState(ctx, status), matchCallbacks())
        if (needSearch) {
            sendMatchAction(MusicPlaybackService.ACTION_MATCH_SEARCH)
        } else {
            requestProbeIfNeeded(status)
        }
    }

    /**
     * 候选回来了就补一次「有没有时间轴」（每行最多一次真实请求，结果被取词闭包的 memo 复用，
     * 用户点「用这一版」时不会再发一次）。
     *
     * 三重去重：正在探测中不重发、没有 `null` 的行不重发、同一批候选只发一次。
     */
    private fun requestProbeIfNeeded(status: LyricMatchStatus) {
        val key = "${status.songPath}|" +
            status.candidates.joinToString("|") { "${it.title}/${it.hasTimeline}" }
        if (status.probing || status.candidates.none { it.hasTimeline == null }) return
        if (probeRequestedKey == key) return
        probeRequestedKey = key
        sendMatchAction(MusicPlaybackService.ACTION_MATCH_PROBE)
    }

    /** 把当前匹配状态刷成歌词区底部那一行提示（内部按状态去重）。 */
    private fun refreshLyricNotice() {
        val view = _binding?.scrollLyricView ?: return
        val status = PlaybackStateHolder.lyricMatchStatus
        val hasLyrics = PlaybackStateHolder.lrcLines.isNotEmpty()
        val key = "${status.phase}|${status.candidateCount}|$hasLyrics"
        if (key == lyricNoticeKey) return
        lyricNoticeKey = key
        view.setNotice(buildLyricNotice())
    }

    /**
     * 提示条文案（`null` = 收起）。
     *
     * 有歌词时一律不提示：好词已经在屏幕上了，任何提示条只会盖住它。
     * 6.2 起「有候选但都不合口径」也不再自动弹面板，只在没词时用提示条告知一声，
     * 点提示条才打开「歌词与匹配」二级目录。
     */
    private fun buildLyricNotice(): LyricNotice? {
        val status = PlaybackStateHolder.lyricMatchStatus
        val hasLyrics = PlaybackStateHolder.lrcLines.isNotEmpty()
        return when (status.phase) {
            LyricMatchPhase.NEEDS_CONFIRM ->
                if (status.candidateCount > 0) {
                    LyricNotice(getString(R.string.lyric_notice_pending, status.candidateCount))
                } else {
                    null
                }
            LyricMatchPhase.NO_CANDIDATE ->
                if (!hasLyrics) LyricNotice(getString(R.string.lyric_notice_none)) else null
            LyricMatchPhase.INSTRUMENTAL ->
                if (!hasLyrics) LyricNotice(getString(R.string.lyric_notice_instrumental)) else null
            LyricMatchPhase.CONFIRMED ->
                if (!hasLyrics) LyricNotice(getString(R.string.lyric_notice_confirmed_missing)) else null
            LyricMatchPhase.SEARCHING ->
                if (!hasLyrics) {
                    LyricNotice(getString(R.string.lyric_notice_searching), clickable = false)
                } else {
                    null
                }
            else -> null
        }
    }

    /** 面板重画（面板没开着 / 已被用户关掉就什么都不做，顺手把引用清掉）。 */
    private fun refreshMatchPanel() {
        val panel = matchPanel ?: return
        if (!panel.isShowing) {
            matchPanel = null
            matchBusyRowIndex = null
            // 与 dismissMatchPanel 同口径：面板没了，探测去重键也不再有效
            probeRequestedKey = null
            return
        }
        val ctx = context ?: return
        panel.update(buildMatchState(ctx, PlaybackStateHolder.lyricMatchStatus))
    }

    private fun dismissMatchPanel() {
        matchPanel?.dismiss()
        matchPanel = null
        matchBusyRowIndex = null
        // 探测去重键跟着面板一起失效：探测那次要是断网（服务不写结论、行内仍是「正在确认…」），
        // 留着同一个 key 会把「关掉面板再打开」的第二次探测直接挡掉，面板就永久卡在确认中。
        probeRequestedKey = null
    }

    private fun matchCallbacks(): SongMatchPanel.Callbacks = SongMatchPanel.Callbacks(
        onApply = { index ->
            if (PlaybackStateHolder.currentSong != null) {
                // 先把这一行置成「正在换…」再发指令：服务的回报可能比这一帧还快
                matchBusyRowIndex = index
                refreshMatchPanel()
                sendMatchAction(
                    MusicPlaybackService.ACTION_MATCH_APPLY,
                    candidateIndex = index,
                )
            }
        },
        onRematch = {
            // 清掉人工 / 纯音乐记录后立刻重跑自动流（不删已落盘的歌词文件）
            sendMatchAction(MusicPlaybackService.ACTION_MATCH_CLEAR)
        },
        onSearchOther = {
            // 先收起面板再弹既有的「搜歌词」对话框：两个 Dialog 叠着会互相盖住
            dismissMatchPanel()
            showLyricSearchDialog()
        },
        onAdjust = {
            // 歌词时间与显示（偏移 / 译文 / 注音 / 逐字 / 来源）收在二级目录里按需打开
            dismissMatchPanel()
            openLyricAdjustPanel()
        },
        onToggleInstrumental = {
            val instrumental =
                PlaybackStateHolder.lyricMatchStatus.phase == LyricMatchPhase.INSTRUMENTAL
            sendMatchAction(
                MusicPlaybackService.ACTION_MATCH_INSTRUMENTAL,
                value = if (instrumental) 0 else 1,
            )
        },
    )

    /** 把广播状态翻成面板的一帧输入（平台名在这里经渠道注册表翻成本地化字符串）。 */
    private fun buildMatchState(ctx: Context, status: LyricMatchStatus): SongMatchPanel.State {
        val song = PlaybackStateHolder.currentSong
        val rows = status.candidates.map { candidate ->
            SongMatchPanel.Row(
                index = candidate.index,
                title = candidate.title,
                artist = candidate.artist,
                durationSec = candidate.durationSec,
                durationDiffSec = durationDiffSec(candidate.durationSec),
                providerLabel = providerLabel(ctx, candidate.providerId),
                hasTimeline = candidate.hasTimeline,
                hasLyric = candidate.hasLyric,
                hasCover = candidate.hasCover,
                recommended = candidate.recommended,
            )
        }
        return SongMatchPanel.State(
            songTitle = song?.title.orEmpty(),
            songArtist = song?.artist.orEmpty(),
            phase = status.phase,
            currentLabel = currentLyricLabel(ctx, status),
            rows = rows,
            busyRowIndex = matchBusyRowIndex,
            instrumental = status.phase == LyricMatchPhase.INSTRUMENTAL,
            onlineLyricsEnabled = settings.onlineLyricsEnabled,
        )
    }

    /** 已本地化的平台名；注册表里没有这个 id（旧记录 / 已下线的渠道）就不显示。 */
    private fun providerLabel(ctx: Context, providerId: String?): String {
        if (providerId.isNullOrBlank()) return ""
        return LyricProviderCatalog.of(providerId)?.labelRes?.let { ctx.getString(it) }.orEmpty()
    }

    /** 候选时长与本地时长差几秒（本地时长未知时返回 null ⇒ 显示「无时长信息」）。 */
    private fun durationDiffSec(candidateDurationSec: Int): Int? {
        if (candidateDurationSec <= 0) return null
        val localMs = PlaybackStateHolder.currentSong?.durationMs ?: 0L
        if (localMs <= 0L) return null
        return abs(candidateDurationSec - (localMs / 1000L).toInt())
    }

    /**
     * 面板第一行「当前歌词：…」。
     *
     * 有歌词在屏上时一定给一句话：人工选过的版本来自身的标题+平台；
     * 自动匹配 / 本地文件来的没有 `currentTitle`，就按文档里记的来源渠道翻平台名，
     * 什么都没有（本地自带 `.lrc` 等）显示「本机文件」。真的没歌词才返回 null。
     */
    private fun currentLyricLabel(ctx: Context, status: LyricMatchStatus): String? {
        if (PlaybackStateHolder.lrcLines.isEmpty()) return null
        val doc = PlaybackStateHolder.lyricDocument
        val title = status.currentTitle?.takeIf { it.isNotBlank() }
        val provider = providerLabel(ctx, status.currentProviderId)
            .ifBlank { providerLabel(ctx, doc?.sourceProviderId) }
            .ifBlank { ctx.getString(R.string.lyric_match_source_local) }
        val inner = listOfNotNull(title, provider).joinToString(" · ")
        return ctx.getString(R.string.song_match_current, inner)
    }

    /**
     * 匹配指令的统一出口。
     *
     * 这 5 个动作在服务端都是 `requiresForeground = false`，但服务在 `handleStartCommand`
     * 里无条件 `ensureForeground()` 过，所以这里用 `startForegroundService` 是安全的
     * （与队列指令同一个写法）。
     *
     * @param value 只有「纯音乐标记 / 撤销」用（1 = 标记，0 = 撤销）
     * @param candidateIndex 只有「用这一版」用；同时带上曲目路径，服务端会核对是不是还在这一首
     */
    private fun sendMatchAction(action: String, value: Int? = null, candidateIndex: Int? = null) {
        val ctx = context ?: return
        val song = PlaybackStateHolder.currentSong
        runCatching {
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, MusicPlaybackService::class.java).apply {
                    this.action = action
                    if (value != null) putExtra(MusicPlaybackService.EXTRA_VALUE, value)
                    if (candidateIndex != null) {
                        putExtra(MusicPlaybackService.EXTRA_CANDIDATE_INDEX, candidateIndex)
                        putExtra(MusicPlaybackService.EXTRA_PATH, song?.path)
                    }
                },
            )
        }.onFailure {
            Toast.makeText(ctx, R.string.playback_start_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderState() {
        val song = PlaybackStateHolder.currentSong
        val key = "${song?.path}|${PlaybackStateHolder.isPlaying}|${PlaybackStateHolder.playMode}|" +
            "${song?.title}|${song?.artist}|${PlaybackStateHolder.lyricDocument?.sourceProviderId}"
        if (key != renderedStateKey) {
            renderedStateKey = key
            // 无歌时给专门的静默态：歌名位出现 App 名、歌手位塞带 \n 的 no_songs 都会像 bug
            if (song == null) {
                binding.songTitle.setText(R.string.player_idle_title)
                binding.songArtist.setText(R.string.player_idle_hint)
            } else {
                binding.songTitle.text = song.title
                binding.songArtist.text = song.artist
            }
            // 5.10.0 C7：走马灯只在「默认状态显示不全」时启动。
            // 做法是等这一帧文本布局完成后再量宽度 —— 立刻量拿到的是旧文本的宽度。
            applyMarqueeIfNeeded(binding.songTitle)
            applyMarqueeIfNeeded(binding.songArtist)
            // 5.10.0 C14：来源 · 歌词渠道。放在同一段节流里，8Hz 的进度回调不会反复刷它。
            renderSourceLabel(song)
            binding.btnPlayPause.setImageResource(
                if (PlaybackStateHolder.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
            binding.btnPlayPause.contentDescription =
                getString(if (PlaybackStateHolder.isPlaying) R.string.pause else R.string.play)
            if (PlaybackStateHolder.isPlaying) {
                binding.vinylRecord.startSpin()
            } else {
                binding.vinylRecord.pauseSpin()
            }
            updateModeUi(PlaybackStateHolder.playMode)
        }
        // 歌词**不在这里**刷：调用方 onPlaybackChanged 已经拿着最新的 positionMs 刷过一次。
        // 放在这里会让 8Hz 的进度回调每帧刷两遍（两次线性 findIndex + 两次 currentStyle()，
        // 后者内部还要新建 SettingsRepository 读 prefs），低端车机上就是白掉的 CPU。
        // 唯一不带位置的调用点 onViewCreated 自己在后面补一次 update。
    }

    /**
     * 5.10.0 C14：来源 · 歌词渠道。
     *
     * 显示成「本地 · 歌词 网易云」这样的一行小字，**不读文件、不联网**：
     * - 来源来自 `Song.path` 的 scheme（`MediaPath.isOnline/isRadio/isPodcast`），
     *   这些前缀在扫描/入队时就已经写进 path 了；
     * - 歌词渠道来自 [PlaybackStateHolder.lyricDocument] 的 `sourceProviderId`，
     *   它是 `LrcParser` 解析 `#@meta provider=` 时带出来的，已经在内存里。
     *
     * 码率之类的信息要额外开一次 `MediaMetadataRetriever` 读文件，8Hz 的刷新节奏下
     * 绝不能放在这里 —— 留到「歌曲信息」页，那边本来就是一次性异步加载。
     */
    private fun renderSourceLabel(song: Song?) {
        val text = if (song == null) {
            ""
        } else {
            val source = when {
                MediaPath.isOnline(song.path) -> getString(R.string.player_source_online)
                MediaPath.isRadio(song.path) -> getString(R.string.player_source_radio)
                MediaPath.isPodcast(song.path) -> getString(R.string.player_source_podcast)
                else -> getString(R.string.player_source_local)
            }
            val providerId = PlaybackStateHolder.lyricDocument?.sourceProviderId
            val provider = providerId?.let { LyricProviderCatalog.of(it)?.labelRes?.let(::getString) }
            if (provider.isNullOrBlank()) {
                source
            } else {
                source + " · " + getString(R.string.player_source_lyric, provider)
            }
        }
        binding.songSource.text = text
        // 没有可显示内容时整行收起，避免在歌名/歌手下方留一条空白
        binding.songSource.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    private fun updateProgressUi(positionMs: Long, durationMs: Long) {
        binding.timeCurrent.text = formatTime(positionMs)
        binding.timeTotal.text = formatTime(durationMs)
        val max = max(durationMs, 1L).toFloat()
        if (binding.progressSlider.valueTo != max) {
            binding.progressSlider.valueTo = max
        }
        binding.progressSlider.value = positionMs.coerceIn(0L, durationMs).toFloat()
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000).toInt()
        val min = totalSec / 60
        val sec = totalSec % 60
        return "$min:${sec.toString().padStart(2, '0')}"
    }

    /**
     * 5.10.0 C7：只在文字**显示不全**时才让走马灯滚起来。
     *
     * ## 为什么要 measure 而不是直接 `isSelected = true`
     *
     * `ellipsize="marquee"` + `isSelected = true` 是让 TextView 滚起来的通用做法，
     * 但它有个副作用：**文字放得下的时候也会滚**。TextView 的 marquee 实现是
     * 「只要 selected 就按 `scrollHorizontally` 逐帧平移」，它不判断内容是否溢出，
     * 结果是短歌名（比如《晴天》）在标题位上左右晃，看着像故障。
     *
     * 所以这里先量：用当前 `TextPaint` 算出文字宽度，和 `TextView` 的可用内容宽度比。
     * 放得下 → `isSelected = false`（保持 `ellipsize` 的省略号，静止）；
     * 放不下 → `isSelected = true`（滚）。
     *
     * ## 为什么 post 到下一帧
     *
     * `renderState()` 里刚刚 `setText()`，此刻 `width` 还是上一次文本布局留下的宽度；
     * 直接量会拿旧值判断，导致「上一首长标题 → 这一首短标题」时仍然在滚。
     * `post` 排到当前消息队列末尾，那时 `TextView` 已经走完 `onMeasure`/`onLayout`。
     *
     * 视图已销毁时 `post` 的 Runnable 仍可能执行，所以先判 `_binding != null`。
     */
    private fun applyMarqueeIfNeeded(view: android.widget.TextView) {
        val expected = view.text?.toString().orEmpty()
        view.post {
            if (_binding == null) return@post
            // 期间又切歌了：这次测量已经过期，交给下一次 renderState
            if (view.text?.toString() != expected) return@post
            val available = view.width - view.paddingStart - view.paddingEnd
            if (available <= 0) {
                view.isSelected = false
                return@post
            }
            val paint = view.paint
            val textWidth = paint.measureText(expected)
            // 留 1dp 容差：measureText 与 layout 的取整方向可能不同，
            // 差 1px 就来回切 isSelected 会看到文字"抖"一下。
            val tolerance = MARQUEE_WIDTH_TOLERANCE_PX
            view.isSelected = textWidth > available + tolerance
        }
    }

    private fun renderCover(coverPath: String?) {        if (coverPath.isNullOrBlank()) {
            binding.vinylRecord.setCoverBitmap(null)
            return
        }
        binding.vinylRecord.setCoverBitmap(decodeCover(coverPath))
    }

    private fun decodeCover(path: String): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return@runCatching null
        var sample = 1
        while (longest / sample > COVER_MAX_PX) sample *= 2
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /** 三态模式：图标与无障碍描述一起换（功能行已改纯图标，没有文字标签可换）。 */
    private fun updateModeUi(mode: PlaybackMode) {
        val (icon, description) = when (mode) {
            PlaybackMode.ORDER -> Pair(R.drawable.ic_mode_order, R.string.mode_order)
            PlaybackMode.SHUFFLE -> Pair(R.drawable.ic_mode_shuffle, R.string.mode_shuffle)
            PlaybackMode.REPEAT_ONE -> Pair(R.drawable.ic_mode_repeat_one, R.string.mode_repeat_one)
        }
        binding.iconActionMode.setImageResource(icon)
        binding.btnMode.contentDescription = getString(description)
    }

    // ---------------------------------------------------------------- 队列 / 收藏 / 更多

    /** 功能行第 4 格：弹出真实队列面板。 */
    private fun openQueuePanel() {
        QueuePanel.show(
            requireContext(),
            onJump = { index -> sendQueueCommand(MusicPlaybackService.ACTION_QUEUE_JUMP, index) },
            onRemove = { index -> sendQueueCommand(MusicPlaybackService.ACTION_QUEUE_REMOVE, index) },
            onInsert = { index, song -> sendQueueInsert(index, song) },
            onDeleteFiles = { song -> confirmDeleteLocalFiles(song) },
            onClear = {
                sendQueueCommand(MusicPlaybackService.ACTION_QUEUE_CLEAR, null)
                Toast.makeText(requireContext(), R.string.queue_cleared, Toast.LENGTH_SHORT).show()
            },
        )
    }

    /**
     * 撤销：把刚移出的那首插回原来的位置。
     *
     * 队列面板自己已经把行补回去了，这里只是让后台 `playlist` 跟上 —— 两边必须用同一套
     * 下标规则（插在当前项之前时当前项后移一位），否则面板里的 ♪ 会和真实播放项错开。
     */
    private fun sendQueueInsert(index: Int, song: Song) {
        runCatching {
            ContextCompat.startForegroundService(
                requireContext(),
                Intent(requireContext(), MusicPlaybackService::class.java).apply {
                    action = MusicPlaybackService.ACTION_QUEUE_INSERT
                    putExtra(MusicPlaybackService.EXTRA_INDEX, index)
                    putParcelableArrayListExtra(
                        MusicPlaybackService.EXTRA_PLAYLIST,
                        arrayListOf(SongParcelable.from(song)),
                    )
                },
            )
        }
    }

    /**
     * 删除本地文件前的**应用内二次确认**。
     *
     * 用户裁决：删除只在「刚移出队列的那一首」上开放，且必须先把要删的文件名列出来。
     * 歌词文件默认勾选（用户就是想清干净），但可以取消 —— 歌留着、歌词删了是不可逆的，
     * 所以做成显式勾选项而不是静默一起删。
     */
    private fun confirmDeleteLocalFiles(song: Song) {
        val host = activity as? MainHost ?: return
        val lyrics = LyricFileStore.lyricFileNames(requireContext(), song)
        val audioName = song.path.substringAfterLast('/').ifBlank { song.title }
        val message = buildString {
            append(getString(R.string.queue_delete_files_message_audio, audioName))
            append("\n\n")
            if (lyrics.isEmpty()) {
                append(getString(R.string.queue_delete_files_no_lyric))
            } else {
                append(
                    getString(
                        R.string.queue_delete_files_message_lyrics,
                        lyrics.size,
                        lyrics.joinToString("\n"),
                    )
                )
            }
        }
        // 勾选状态在对话框活着的时候被回调修改，所以必须是可变的局部变量。
        var deleteLyric = lyrics.isNotEmpty()
        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.queue_delete_files_title)
            .setMessage(message)
            .setPositiveButton(R.string.queue_delete_files) { _, _ ->
                host.deleteLocalFiles(song, deleteLyric) { ok ->
                    val ctx = context ?: return@deleteLocalFiles
                    Toast.makeText(
                        ctx,
                        if (ok) R.string.queue_delete_files_done else R.string.queue_delete_files_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            .setNegativeButton(R.string.common_cancel, null)
        if (lyrics.isNotEmpty()) {
            builder.setMultiChoiceItems(
                arrayOf(getString(R.string.queue_delete_files_also_lyrics)),
                booleanArrayOf(true),
            ) { _, _, checked -> deleteLyric = checked }
        }
        builder.show()
    }

    /** 顶栏「更多」：收藏 / 从队列移除 / 歌曲信息。 */
    private fun openMorePanel() {
        val song = PlaybackStateHolder.currentSong
        if (song == null) {
            Toast.makeText(requireContext(), R.string.no_songs, Toast.LENGTH_SHORT).show()
            return
        }
        val queue = PlaybackStateHolder.songs
        MorePanel.show(
            requireContext(),
            song = song,
            isFavorite = favorites.isFavorite(song.path),
            // 只剩一首时「从队列移除」等于停播，没有意义，直接收起来
            canRemoveFromQueue = queue.size > 1 && queue.any { it.path == song.path },
            onToggleFavorite = ::toggleFavorite,
            onRemoveFromQueue = ::removeCurrentFromQueue,
            // 用 isCoverReloadBusy() 而不是直接比状态：状态是进程级的，一旦没人复位
            // 就会永久禁用这个功能；isCoverReloadBusy() 带过期判定，超时自动恢复。
            reloadCoverEnabled = !PlaybackStateHolder.isCoverReloadBusy(),
            onReloadCover = ::reloadCurrentCover,
        )
    }

    /**
     * 更多面板「重新加载专辑封面」：置加载态 → 发指令。
     *
     * 真正的重取在服务端（缓存文件在服务侧目录），结果通过
     * [PlaybackStateHolder.Listener.onCoverReloadResult] 回来；这里不碰磁盘、不碰位图。
     *
     * **不再挂 viewLifecycleOwner 的超时协程**：那个兜底在用户点完立刻返回上一页时会被
     * 连协程一起取消，状态就永久卡 LOADING（5.9.1 的死锁）。现在过期判定在
     * [PlaybackStateHolder.isCoverReloadBusy] 里，跟页面生命周期无关。
     * 置 LOADING 也必须放在发指令**成功之后**，否则指令早退（队列为空 / 服务启动失败）
     * 又会留下一个没人负责复位的高位状态。
     */
    private fun reloadCurrentCover() {
        if (PlaybackStateHolder.isCoverReloadBusy()) return
        val ctx = context ?: return
        if (!sendAction(MusicPlaybackService.ACTION_RELOAD_COVER)) return
        PlaybackStateHolder.setCoverReloadState(CoverReloadState.LOADING)
        Toast.makeText(ctx, R.string.cover_reload_loading, Toast.LENGTH_SHORT).show()
    }

    /**
     * 封面重载结果（来自服务端的一次性事件）。
     *
     * 无论成败都先把 LOADING 复位 —— 这是本页唯一需要负责的状态收尾。
     * 文案按 [CoverReloadOutcome] 分开：5.9.1 只有一个 Boolean，用户看到「未能重新加载封面」
     * 根本分不清是「在线封面开关关着」「本地文件没内嵌也没搜到」，还是「图本来就这一张」。
     * BUSY / CANCELLED 不打扰用户（前者是重复点击，后者是已经切歌、结果被丢弃）。
     */
    override fun onCoverReloadResult(result: CoverReloadResult) {
        PlaybackStateHolder.setCoverReloadState(CoverReloadState.IDLE)
        val textRes = when (result.outcome) {
            CoverReloadOutcome.UPDATED -> R.string.cover_reload_success
            CoverReloadOutcome.UNCHANGED -> R.string.cover_reload_unchanged
            CoverReloadOutcome.ONLINE_DISABLED -> R.string.cover_reload_online_disabled
            CoverReloadOutcome.NO_SOURCE -> R.string.cover_reload_no_source
            CoverReloadOutcome.NOT_DECODABLE -> R.string.cover_reload_not_decodable
            CoverReloadOutcome.IO_FAILED -> R.string.cover_reload_io_failed
            CoverReloadOutcome.BUSY -> R.string.cover_reload_busy
            CoverReloadOutcome.NO_SONG -> R.string.cover_reload_no_song
            CoverReloadOutcome.CANCELLED -> return
        }
        val ctx = context ?: return
        Toast.makeText(ctx, textRes, Toast.LENGTH_SHORT).show()
    }

    /**
     * 歌词调节面板（需求 4）：快慢 / 翻译 / 注音 / 来源。
     *
     * 三个开关都**立即生效**：
     *  - 偏移写 `PerSongLyricPrefs` 并推进 [PlaybackStateHolder.timebase]，随后重排一次歌词；
     *  - 译文 / 注音是全局偏好，写完直接重排，不需要重新取词。
     * 重排统一走 [refreshLyricStyle]，避免这里和「歌词设置页」两套刷新路径。
     */
    private fun openLyricAdjustPanel() {
        val song = PlaybackStateHolder.currentSong ?: return
        val document = PlaybackStateHolder.lyricDocument
        LyricAdjustPanel.show(
            requireContext(),
            LyricAdjustPanel.State(
                offsetMs = PlaybackStateHolder.timebase.userOffsetMs,
                showTranslation = settings.lyricShowTranslation,
                showPhonetic = settings.lyricShowPhonetic,
                hasTranslation = document?.hasTranslation == true,
                hasPhonetic = document?.hasPhonetic == true,
                providerId = document?.sourceProviderId,
                providerOverride = perSongLyric.providerOverride(song),
                sources = buildLyricSourceItems(document?.sourceProviderId, song),
                wordLevelEnabled = settings.lyricWordLevelEnabled,
            ),
            LyricAdjustPanel.Callbacks(
                onOffsetChanged = { offsetMs ->
                    perSongLyric.setOffsetMs(song, offsetMs)
                    PlaybackStateHolder.timebase.setUserOffset(offsetMs)
                    refreshLyricStyle()
                },
                onOffsetReset = {
                    perSongLyric.resetOffset(song)
                    PlaybackStateHolder.timebase.resetUserOffset()
                    refreshLyricStyle()
                },
                onShowTranslationChanged = { enabled ->
                    settings.lyricShowTranslation = enabled
                    refreshLyricStyle()
                },
                onShowPhoneticChanged = { enabled ->
                    settings.lyricShowPhonetic = enabled
                    refreshLyricStyle()
                },
                onPickProvider = { providerId ->
                    // null = 回到「自动（按顺序尝试）」；非空 = 只优先这一个是
                    // `SongMetadataLoader` 的既有语义：先试它，取不到再按全局顺序兜底。
                    perSongLyric.setProviderOverride(song, providerId)
                    sendAction(MusicPlaybackService.ACTION_RELOAD_LYRICS)
                    Toast.makeText(requireContext(), R.string.lyric_searching, Toast.LENGTH_SHORT).show()
                },
                onToggleWordLevel = { enabled ->
                    settings.lyricWordLevelEnabled = enabled
                    // 逐字轨只能从源站重新取 —— 已经落盘的歌词文件里没有逐字信息，
                    // 所以「打开逐字」必须触发一次重取，不然开关看起来毫无作用。
                    if (enabled) {
                        sendAction(MusicPlaybackService.ACTION_RELOAD_LYRICS)
                        Toast.makeText(requireContext(), R.string.lyric_searching, Toast.LENGTH_SHORT).show()
                    }
                },
            ),
        )
    }

    /**
     * 把渠道注册表翻译成来源列表要显示的行。
     *
     * 能力标签必须来自 [LyricProviderCatalog]，不能在这里再写一份 `when` ——
     * 设置页的开关、播放页的来源列表、取词器的分发三处必须读同一份元数据，
     * 否则以后加渠道必然漏掉其中一处。
     */
    private fun buildLyricSourceItems(
        currentProviderId: String?,
        song: Song,
    ): List<LyricSourceSheet.Item> {
        val ctx = context ?: return emptyList()
        val config = settings.lyricProviderConfig()
        val override = perSongLyric.providerOverride(song)
        val items = ArrayList<LyricSourceSheet.Item>(LyricProviderCatalog.all().size + 1)
        items.add(
            LyricSourceSheet.Item(
                id = LyricSourceSheet.AUTO_ID,
                label = ctx.getString(R.string.lyric_source_auto),
                abilities = emptyList(),
                enabled = true,
                selected = override == null,
                current = currentProviderId == null,
            )
        )
        LyricProviderCatalog.all().forEach { capability ->
            items.add(
                LyricSourceSheet.Item(
                    id = capability.id,
                    label = ctx.getString(capability.labelRes),
                    // 能力文案统一由 LyricSourceSheet 出：它会把「空能力集」翻成「纯文本」，
                    // 否则 lyrics.ovh 这类渠道在列表里只剩一个名字，用户看不出它没有时间轴。
                    abilities = LyricSourceSheet.abilityLabels(ctx, capability.abilities),
                    enabled = config.isEnabled(capability.id),
                    selected = override == capability.id,
                    current = currentProviderId == capability.id,
                )
            )
        }
        return items
    }

    /** 功能行第 2 格：切换当前曲目的收藏状态（立即落盘 + 立即换图标）。 */
    private fun toggleFavorite() {
        val song = PlaybackStateHolder.currentSong
        if (song == null) {
            Toast.makeText(requireContext(), R.string.no_songs, Toast.LENGTH_SHORT).show()
            return
        }
        val favorite = favorites.toggle(song.path)
        updateFavoriteUi(song)
        Toast.makeText(
            requireContext(),
            if (favorite) R.string.favorite_added else R.string.favorite_removed,
            Toast.LENGTH_SHORT,
        ).show()
    }

    /** 更多面板里的「从播放队列移除」：按当前曲目在队列里的下标发指令。 */
    private fun removeCurrentFromQueue() {
        val song = PlaybackStateHolder.currentSong ?: return
        val index = PlaybackStateHolder.songs.indexOfFirst { it.path == song.path }
        if (index < 0) return
        sendQueueCommand(MusicPlaybackService.ACTION_QUEUE_REMOVE, index)
    }

    /**
     * 收藏按钮的两种态：已收藏 = 实心 + 主色；未收藏 = 空心 + onSurfaceVariant。
     *
     * `onPlaybackChanged` 每秒来 8 次，`setImageResource` 会重建 drawable，
     * 所以按「曲目路径 + 收藏态」做一次去重，只有真变了才碰图标。
     */
    private fun updateFavoriteUi(song: Song?) {
        val view = _binding ?: return
        val favorite = song != null && favorites.isFavorite(song.path)
        val key = "${song?.path}|$favorite"
        if (key == favoriteUiKey) return
        favoriteUiKey = key
        view.iconActionFavorite.setImageResource(
            if (favorite) R.drawable.ic_favorite else R.drawable.ic_favorite_border
        )
        val colorAttr = if (favorite) {
            com.google.android.material.R.attr.colorPrimary
        } else {
            com.google.android.material.R.attr.colorOnSurfaceVariant
        }
        view.iconActionFavorite.imageTintList =
            ColorStateList.valueOf(MaterialColors.getColor(view.iconActionFavorite, colorAttr))
        view.btnActionFavorite.alpha = 1f
    }

    /**
     * 队列指令统一出口。
     *
     * @param index `null` 时不带 [MusicPlaybackService.EXTRA_INDEX]（清空队列用）
     */
    private fun sendQueueCommand(action: String, index: Int?) {
        runCatching {
            ContextCompat.startForegroundService(
                requireContext(),
                Intent(requireContext(), MusicPlaybackService::class.java).apply {
                    this.action = action
                    if (index != null) putExtra(MusicPlaybackService.EXTRA_INDEX, index)
                },
            )
        }.onFailure {
            Toast.makeText(requireContext(), R.string.playback_start_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- 歌曲信息 / 倍速

    /**
     * 功能行第 5 格：歌曲信息 + 播放速度面板。
     *
     * 与滑动到第 1 页看到的「歌曲信息」不冲突：这里是**可操作的**面板
     * （能改倍速、能看时长格式），第 1 页是**只读的参数表**。
     */
    private fun openSongInfoPanel() {
        val song = PlaybackStateHolder.currentSong
        if (song == null) {
            Toast.makeText(requireContext(), R.string.no_songs, Toast.LENGTH_SHORT).show()
            return
        }
        SongInfoPanel.show(requireContext(), song, settings.playbackSpeed) { speed ->
            // 全局记住、不随切歌重置 —— 写设置而不是只改播放器
            settings.playbackSpeed = speed
            sendSpeed(speed)
        }
    }

    private fun sendSpeed(speed: Float) {
        runCatching {
            ContextCompat.startForegroundService(
                requireContext(),
                Intent(requireContext(), MusicPlaybackService::class.java).apply {
                    action = MusicPlaybackService.ACTION_SET_SPEED
                    putExtra(MusicPlaybackService.EXTRA_SPEED, speed)
                },
            )
        }
    }

    // ---------------------------------------------------------------- 音效

    /**
     * 面板就地改 [eqSettings] 这份实例（setter 同时落盘），回调里只需要**通知服务**重新施加。
     *
     * `supported` 取 [AudioEffectController.lastKnownSupported]：服务里第一次施加过之后就有结论，
     * 设备不支持时面板把滑块 / chip / 开关全置灰并提示；还没探测过（`null`）按「支持」处理。
     */
    private fun openEqPanel() {
        val supported = AudioEffectController.lastKnownSupported != false
        EqPanel.show(requireContext(), eqSettings, supported = supported) { updated ->
            // 面板已经改完内存值（同一份实例），这里只补一次落盘 + 通知服务
            eqSettings.applyFrom(updated)
            sendEqCommand()
        }
    }

    /**
     * 音效指令单独发，**不走 sendAction**：后者在队列为空时直接 Toast「没有歌曲」并 return，
     * 而音效在没歌时也应该能设（下次播放生效）。
     *
     * 用 `startService` 而不是 `startForegroundService`：`ACTION_APPLY_EQ` 在服务端
     * 不会 `startForeground()`，而 `startForegroundService` 要求 5 秒内必须起通知。
     */
    private fun sendEqCommand() {
        runCatching {
            requireContext().startService(
                Intent(requireContext(), MusicPlaybackService::class.java)
                    .setAction(MusicPlaybackService.ACTION_APPLY_EQ)
            )
        }
    }

    // ---------------------------------------------------------------- 播放控制

    private fun toggleMode() {
        val next = when (PlaybackStateHolder.playMode) {
            PlaybackMode.ORDER -> PlaybackMode.SHUFFLE
            PlaybackMode.SHUFFLE -> PlaybackMode.REPEAT_ONE
            PlaybackMode.REPEAT_ONE -> PlaybackMode.ORDER
        }
        val intent = Intent(requireContext(), MusicPlaybackService::class.java).apply {
            action = MusicPlaybackService.ACTION_SET_MODE
            putExtra(MusicPlaybackService.EXTRA_MODE, next.ordinal)
        }
        ContextCompat.startForegroundService(requireContext(), intent)
    }

    private fun seekTo(positionMs: Long) {
        val intent = Intent(requireContext(), MusicPlaybackService::class.java).apply {
            action = MusicPlaybackService.ACTION_SEEK
            putExtra(MusicPlaybackService.EXTRA_SEEK, positionMs)
        }
        ContextCompat.startForegroundService(requireContext(), intent)
    }

    /**
     * 向前台服务投递一个动作指令，返回是否真的发出去了。
     *
     * 返回值不是装饰：`reloadCurrentCover()` 要靠它决定要不要置 LOADING 态。
     * 队列为空、服务起不来时这里早退，调用方若已经先把状态置成 LOADING，
     * 就再也没人能把它复位。
     */
    private fun sendAction(action: String): Boolean {
        if (PlaybackStateHolder.songs.isEmpty()) {
            Toast.makeText(requireContext(), R.string.no_songs, Toast.LENGTH_SHORT).show()
            return false
        }
        return runCatching {
            ContextCompat.startForegroundService(
                requireContext(),
                Intent(requireContext(), MusicPlaybackService::class.java).apply { this.action = action }
            )
        }.onFailure {
            Toast.makeText(requireContext(), R.string.playback_start_failed, Toast.LENGTH_SHORT).show()
        }.isSuccess
    }

    /** 由 `MainActivity.notifyLyricStyleChanged()` 调用（歌词字号/配色/栏距变了要重排）。 */
    fun refreshLyricStyle() {
        applyLyricPaneGap()
        binding.scrollLyricView.refreshStyle()
        binding.scrollLyricView.update(
            PlaybackStateHolder.lrcLines,
            PlaybackStateHolder.timebase.effectivePositionMs,
        )
    }

    private fun showLyricSearchDialog() {
        val song = PlaybackStateHolder.currentSong ?: return
        val dialogBinding = DialogLyricSearchBinding.inflate(layoutInflater)
        dialogBinding.inputTitle.setText(settings.lyricSearchTitle(song.path) ?: song.title)
        dialogBinding.inputArtist.setText(settings.lyricSearchArtist(song.path) ?: song.artist)

        AlertDialog.Builder(requireContext())
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.lyric_search_action) { _, _ ->
                val title = dialogBinding.inputTitle.text?.toString()?.trim().orEmpty()
                val artist = dialogBinding.inputArtist.text?.toString()?.trim().orEmpty()
                if (title.isEmpty()) {
                    Toast.makeText(requireContext(), R.string.lyric_search_empty, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val intent = Intent(requireContext(), MusicPlaybackService::class.java).apply {
                    action = MusicPlaybackService.ACTION_RELOAD_LYRICS
                    putExtra(MusicPlaybackService.EXTRA_SEARCH_TITLE, title)
                    putExtra(MusicPlaybackService.EXTRA_SEARCH_ARTIST, artist)
                }
                ContextCompat.startForegroundService(requireContext(), intent)
                Toast.makeText(requireContext(), R.string.lyric_searching, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private companion object {
        /** 解码上限：768px 最长边（避免 3000×3000 封面在车机上 OOM）。 */
        const val COVER_MAX_PX = 768

        /**
         * 走马灯溢出的判定容差（px）。
         *
         * `paint.measureText()` 与 `TextView` 内部 `Layout` 的取整方向可能不同，
         * 差 1–2px 就会让 `isSelected` 在两次切歌之间来回切，肉眼看到文字"抖"一下。
         * 留 2px 容差，宁可少滚一次也不要抖。
         */
        const val MARQUEE_WIDTH_TOLERANCE_PX = 2f

        /**
         * 歌曲信息页头部封面的解码上限。
         *
         * 显示格子只有 96dp，×3 密度 = 288px；取 256 已经足够（略小于格子，
         * 由 `centerCrop` 补齐），再大只是白占内存 —— 黑色车机上这点余量很值钱。
         */
        const val INFO_COVER_PX = 256

        /** 信息页封面的落盘目录（`cacheDir/song_info_cover`）。 */
        const val INFO_COVER_DIR = "song_info_cover"

        /** 缓存文件数超过这个值就触发清理，清到 [INFO_COVER_CACHE_KEEP] 个。 */
        const val INFO_COVER_CACHE_MAX = 60
        const val INFO_COVER_CACHE_KEEP = 40

        /** 队列为空时功能行队列键的透明度（有队列时回到 1f）。 */
        const val QUEUE_EMPTY_ALPHA = 0.5f

        /** 封面格子四周留白与尺寸上下限（dp）。 */
        const val COVER_PADDING_DP = 8
        const val COVER_MIN_SIZE_DP = 120
        const val COVER_MAX_SIZE_DP = 420
    }
}
