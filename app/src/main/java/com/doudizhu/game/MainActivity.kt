package com.doudizhu.game

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.doudizhu.game.logic.GameEngine
import com.doudizhu.game.logic.GameEngineCallback
import com.doudizhu.game.logic.OnlineActionSender
import com.doudizhu.game.logic.OnlineRole
import com.doudizhu.game.model.Card
import com.doudizhu.game.model.CardGroup
import com.doudizhu.game.model.CardType
import com.doudizhu.game.model.Difficulty
import com.doudizhu.game.net.GameSync
import com.doudizhu.game.net.LobbyState
import com.doudizhu.game.net.OnlineController
import com.doudizhu.game.net.ProfileStore
import com.doudizhu.game.net.SeatNetStat
import com.doudizhu.game.net.SeatView
import com.doudizhu.game.state.GamePhase
import com.doudizhu.game.ui.GameSurfaceView
import com.doudizhu.game.update.UpdateCheckResult
import com.doudizhu.game.update.UpdateDownloadResult
import com.doudizhu.game.update.UpdateManager
import com.doudizhu.game.update.UpdatePhase
import com.doudizhu.game.update.UpdateRelease
import com.doudizhu.game.update.UpdateUiState
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 斗地主游戏主Activity
 * 使用SurfaceView进行Canvas绘制，实现完整的游戏UI
 */
class MainActivity : AppCompatActivity(), GameEngineCallback {

    /** 游戏引擎 */
    private lateinit var gameEngine: GameEngine

    /** 游戏绘制视图 */
    private lateinit var gameSurfaceView: GameSurfaceView

    // 按模式分别统计：积分 / 局数 / 胜场（普通、大师各自独立）。
    // 子桶 landlord*/farmer* 为「玩家当地主 / 当农民」的分角色胜率统计，自本次升级起累计；
    // 默认 0，因此历史存量数据（无这些字段）加载后自然为 0，向后兼容。
    private data class GameStats(
        var score: Int = 0, var games: Int = 0, var wins: Int = 0,
        var landlordGames: Int = 0, var landlordWins: Int = 0,
        var farmerGames: Int = 0, var farmerWins: Int = 0
    )
    private val stats = mutableMapOf(
        Difficulty.NORMAL to GameStats(),
        Difficulty.MASTER to GameStats()
    )
    /** 联机模式独立统计（总积分/总胜率/地主农民胜率），独立持久化并纳入备份 */
    private var onlineStats = GameStats()

    /** 统计持久化：使用 Activity 级 SharedPreferences，进程重启后仍能恢复 */
    private val statsPrefs by lazy { getPreferences(MODE_PRIVATE) }

    private fun statKey(mode: Difficulty, suffix: String) = "${mode.name.lowercase()}_$suffix"
    private fun onlineStatKey(suffix: String) = "online_$suffix"

    private fun loadStats() {
        for (mode in stats.keys) {
            val st = stats[mode]!!
            st.score = statsPrefs.getInt(statKey(mode, "score"), 0)
            st.games = statsPrefs.getInt(statKey(mode, "games"), 0)
            st.wins = statsPrefs.getInt(statKey(mode, "wins"), 0)
            // 子桶缺省为 0：旧版本未写入这些键时读出来是 0，不影响存量总胜率/总积分
            st.landlordGames = statsPrefs.getInt(statKey(mode, "lg"), 0)
            st.landlordWins = statsPrefs.getInt(statKey(mode, "lw"), 0)
            st.farmerGames = statsPrefs.getInt(statKey(mode, "fg"), 0)
            st.farmerWins = statsPrefs.getInt(statKey(mode, "fw"), 0)
        }
        onlineStats.score = statsPrefs.getInt(onlineStatKey("score"), 0)
        onlineStats.games = statsPrefs.getInt(onlineStatKey("games"), 0)
        onlineStats.wins = statsPrefs.getInt(onlineStatKey("wins"), 0)
        onlineStats.landlordGames = statsPrefs.getInt(onlineStatKey("lg"), 0)
        onlineStats.landlordWins = statsPrefs.getInt(onlineStatKey("lw"), 0)
        onlineStats.farmerGames = statsPrefs.getInt(onlineStatKey("fg"), 0)
        onlineStats.farmerWins = statsPrefs.getInt(onlineStatKey("fw"), 0)
    }

    private fun saveStats() {
        statsPrefs.edit().apply {
            for ((mode, st) in stats) {
                putInt(statKey(mode, "score"), st.score)
                putInt(statKey(mode, "games"), st.games)
                putInt(statKey(mode, "wins"), st.wins)
                putInt(statKey(mode, "lg"), st.landlordGames)
                putInt(statKey(mode, "lw"), st.landlordWins)
                putInt(statKey(mode, "fg"), st.farmerGames)
                putInt(statKey(mode, "fw"), st.farmerWins)
            }
            putInt(onlineStatKey("score"), onlineStats.score)
            putInt(onlineStatKey("games"), onlineStats.games)
            putInt(onlineStatKey("wins"), onlineStats.wins)
            putInt(onlineStatKey("lg"), onlineStats.landlordGames)
            putInt(onlineStatKey("lw"), onlineStats.landlordWins)
            putInt(onlineStatKey("fg"), onlineStats.farmerGames)
            putInt(onlineStatKey("fw"), onlineStats.farmerWins)
            apply()
        }
    }

    private fun applyOnlineStatsToUi() {
        gameSurfaceView.setOnlineStats(
            onlineStats.score, onlineStats.games, onlineStats.wins,
            onlineStats.landlordGames, onlineStats.landlordWins,
            onlineStats.farmerGames, onlineStats.farmerWins
        )
    }

    /** 大师模式 AI 策略持久化（独立文件，与普通统计无关） */
    private val strategyPrefs by lazy { getSharedPreferences("master_strategy", MODE_PRIVATE) }
    private var farmerTeammateStrategy = Difficulty.NORMAL
    private var playerHintStrategy = Difficulty.NORMAL
    private var masterThinkSeconds = 5

    private fun loadStrategy(key: String, default: Difficulty): Difficulty {
        val s = strategyPrefs.getString(key, default.name) ?: default.name
        return try { Difficulty.valueOf(s) } catch (_: IllegalArgumentException) { default }
    }

    private fun loadMasterStrategy() {
        farmerTeammateStrategy = loadStrategy("farmer_teammate_strategy", Difficulty.NORMAL)
        playerHintStrategy = loadStrategy("player_hint_strategy", Difficulty.NORMAL)
        masterThinkSeconds = strategyPrefs.getInt("master_think_seconds", 5)
    }

    private fun saveMasterStrategy() {
        strategyPrefs.edit().apply {
            putString("farmer_teammate_strategy", farmerTeammateStrategy.name)
            putString("player_hint_strategy", playerHintStrategy.name)
            putInt("master_think_seconds", masterThinkSeconds)
            apply()
        }
    }

    // ===== 联机模式状态与网络控制器 =====
    private lateinit var profileStore: ProfileStore
    private lateinit var onlineController: OnlineController
    private var rootContainer: FrameLayout? = null
    private var joinInput: EditText? = null
    private var latestLobby: LobbyState = LobbyState()
    private var latestHostStats: List<SeatNetStat> = emptyList()
    private var onlineAvatarsByView: Array<String?> = arrayOfNulls(3)
    private var onlineInGame = false
    private var onlineRoundActive = false
    private var onlineRoundId = 0
    private var onlineHostLastWinner = -1
    private var onlineHostLastLandlordWin = false
    private var clientSelfSeat = -1
    /** 客户端收到主机事件时的待处理队列（发牌展示/首位叫分弹窗期间到达的远端事件先缓存） */
    private val pendingClientEvents = ArrayDeque<Pair<String, JSONObject>>()
    private var clientRemoteReady = false
    /** 正在按序回放开局/重连后积压的远端事件（追赶阶段不弹 1.5s 地主弹窗） */
    private var clientFlushingEvents = false
    /** 已结算（按局号去重，防止重连快照与结算事件重复记账） */
    private var clientSettledRoundId = -1
    private var clientRoundId = 0

    // ===== 应用内更新状态 =====
    private lateinit var updateManager: UpdateManager
    private var updateCheckRunning = false
    private var updateCheckSeq = 0
    private var manualUpdateCheckRequested = false
    private var pendingUpdateRelease: UpdateRelease? = null
    private var currentUpdateRelease: UpdateRelease? = null
    /** 已下载并校验通过、等待用户安装的版本（后台下载/重启恢复后持久保留） */
    private var readyUpdateRelease: UpdateRelease? = null
    /** 当前正在后台下载的版本；非空表示下载弹窗已收起但下载线程继续 */
    private var backgroundDownloadRelease: UpdateRelease? = null
    /** 已下载更新包因对局中/其它弹窗遮挡而尚未展示，关闭当前弹窗后需要补弹可安装提示 */
    private var readyPromptPending = false
    private var updateDownloadSeq = 0
    private var updateLastErrorFromDownload = false
    private var downloadedApkFile: File? = null
    private var pendingInstallAfterPermission = false

    private val clientActionSender = object : OnlineActionSender {
        override fun sendBid(score: Int) {
            onlineController.clientSendAction("bid") { it.put("score", score) }
        }
        override fun sendPlay(cards: List<Card>) {
            onlineController.clientSendAction("play") { it.put("cards", GameSync.encodeCards(cards)) }
        }
        override fun sendPass() {
            onlineController.clientSendAction("pass")
        }
    }

    /** 头像选择器：系统文件选择器，无需存储权限；选中后自动中心裁剪为正方形并持久化 */
    private val avatarPickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        uri ?: return@registerForActivityResult
        val bmp = profileStore.importAvatar(uri)
        if (bmp == null) {
            toast("头像读取失败")
        } else {
            gameSurfaceView.setLocalProfile(profileStore.name, bmp)
            syncProfileToOnline()
            toast("头像已更新")
        }
    }

    // ===== 备份与还原（SAF：无需存储权限，文件存于用户自选位置，重装后可导入） =====

    /** 导出：启动系统「创建文档」选择器，由用户选择保存位置与文件名 */
    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> uri ?: return@registerForActivityResult; exportBackup(uri) }

    /** 导入：启动系统「打开文档」选择器，由用户选择备份文件（MIME 过滤在 launch 时传入） */
    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri ?: return@registerForActivityResult; importBackup(uri) }

    private fun launchExportBackup() {
        val time = SimpleDateFormat("yyyyMMddHHmm", Locale.getDefault()).format(Date())
        exportLauncher.launch("doudizhu_backup_$time.json")
    }

    private fun launchImportBackup() {
        importLauncher.launch(arrayOf("application/json", "*/*"))
    }

    /** 组装备份 JSON（设置 + 双模式统计） */
    private fun buildBackupJson(): String {
        val root = JSONObject()
        // schema=2 起新增 landlord*/farmer* 分角色子桶；schema=3 起新增 ONLINE 联机统计
        root.put("schema", 3)
        root.put("appVersion", BuildConfig.VERSION_NAME)
        root.put("exportedAt", SimpleDateFormat("yyyyMMddHHmm", Locale.getDefault()).format(Date()))
        val settings = JSONObject()
        settings.put("farmer_teammate_strategy", farmerTeammateStrategy.name)
        settings.put("player_hint_strategy", playerHintStrategy.name)
        settings.put("masterThinkSeconds", masterThinkSeconds)
        root.put("settings", settings)
        val statsObj = JSONObject()
        for ((mode, st) in stats) {
            val o = JSONObject()
            o.put("score", st.score)
            o.put("games", st.games)
            o.put("wins", st.wins)
            o.put("lg", st.landlordGames)
            o.put("lw", st.landlordWins)
            o.put("fg", st.farmerGames)
            o.put("fw", st.farmerWins)
            statsObj.put(mode.name, o)
        }
        val onlineObj = JSONObject()
        onlineObj.put("score", onlineStats.score)
        onlineObj.put("games", onlineStats.games)
        onlineObj.put("wins", onlineStats.wins)
        onlineObj.put("lg", onlineStats.landlordGames)
        onlineObj.put("lw", onlineStats.landlordWins)
        onlineObj.put("fg", onlineStats.farmerGames)
        onlineObj.put("fw", onlineStats.farmerWins)
        statsObj.put("ONLINE", onlineObj)
        root.put("stats", statsObj)
        return root.toString(2)
    }

    /** 解析备份 JSON，校验 schema 与取值范围；失败时抛异常 */
    private data class ImportedBackup(
        val farmer: Difficulty, val hint: Difficulty, val sec: Int,
        val stats: Map<Difficulty, GameStats>,
        val online: GameStats?
    )

    private fun parseBackupJson(text: String): ImportedBackup {
        val root = JSONObject(text)
        // 兼容：schema=1 为旧备份（仅含总胜率/总积分，无分角色子桶）；
        // schema=2 新增 landlord*/farmer* 子桶。两者均支持导入。
        val schema = root.optInt("schema", 1)
        if (schema !in 1..3) throw IllegalArgumentException("不支持的备份格式")
        val settings = root.getJSONObject("settings")
        val farmer = Difficulty.valueOf(settings.optString("farmer_teammate_strategy", Difficulty.NORMAL.name))
        val hint = Difficulty.valueOf(settings.optString("player_hint_strategy", Difficulty.NORMAL.name))
        val sec = settings.optInt("masterThinkSeconds", 5).coerceIn(2, 60)
        val statsObj = root.optJSONObject("stats") ?: JSONObject()
        val imported = mutableMapOf<Difficulty, GameStats>()
        for (mode in listOf(Difficulty.NORMAL, Difficulty.MASTER)) {
            if (statsObj.has(mode.name)) {
                val o = statsObj.getJSONObject(mode.name)
                // optInt 缺省 0：旧 schema=1 备份无子桶字段时，分角色统计自然从 0 开始
                imported[mode] = GameStats(
                    o.optInt("score", 0), o.optInt("games", 0), o.optInt("wins", 0),
                    o.optInt("lg", 0), o.optInt("lw", 0), o.optInt("fg", 0), o.optInt("fw", 0)
                )
            }
        }
        val online = if (statsObj.has("ONLINE")) {
            val o = statsObj.getJSONObject("ONLINE")
            GameStats(
                o.optInt("score", 0), o.optInt("games", 0), o.optInt("wins", 0),
                o.optInt("lg", 0), o.optInt("lw", 0), o.optInt("fg", 0), o.optInt("fw", 0)
            )
        } else null
        return ImportedBackup(farmer, hint, sec, imported, online)
    }

    private fun exportBackup(uri: Uri) {
        thread {
            try {
                val json = buildBackupJson()
                contentResolver.openOutputStream(uri)?.use { os ->
                    os.write(json.toByteArray(Charsets.UTF_8))
                } ?: throw IOException("无法写入文件")
                runOnUiThread {
                    toast("已导出备份")
                }
            } catch (_: Exception) {
                runOnUiThread {
                    toast("导出失败")
                }
            }
        }
    }

    /** 待确认的导入数据：解析成功后暂存，用户二次确认后再应用 */
    private var pendingImport: ImportedBackup? = null

    private fun importBackup(uri: Uri) {
        thread {
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: throw IOException("无法读取文件")
                val parsed = parseBackupJson(text)
                runOnUiThread {
                    pendingImport = parsed
                    // 先弹二次确认框，确认后才真正覆盖当前设置与统计
                    gameSurfaceView.requestImportConfirm()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    toast("导入失败：文件无效")
                }
            }
        }
    }

    /** 用户确认导入后应用：覆盖设置与统计，并同步引擎与 UI */
    private fun applyImportedBackup() {
        val data = pendingImport ?: return
        pendingImport = null
        farmerTeammateStrategy = data.farmer
        playerHintStrategy = data.hint
        masterThinkSeconds = data.sec
        for ((m, st) in data.stats) stats[m] = st
        data.online?.let { onlineStats = it }
        saveMasterStrategy()
        saveStats()
        gameEngine.farmerTeammateStrategy = data.farmer
        gameEngine.playerHintStrategy = data.hint
        gameEngine.masterDeadlineMs = data.sec * 1000L
        gameSurfaceView.setMasterStrategy(data.farmer, data.hint)
        gameSurfaceView.setMasterThinkSeconds(data.sec)
        for ((m, st) in stats) gameSurfaceView.setModeStats(m, st.score, st.games, st.wins, st.landlordGames, st.landlordWins, st.farmerGames, st.farmerWins)
        applyOnlineStatsToUi()
        toast("已导入备份")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 恢复历史积分与胜率
        loadStats()
        // 恢复大师模式 AI 策略设置
        loadMasterStrategy()

        // 全屏显示。注意：requestWindowFeature(FEATURE_NO_TITLE) 必须在创建任何
        // AppCompat 子装饰（如 WindowCompat.setDecorFitsSystemWindows 触发的
        // ensureSubDecor）之前调用；一旦提前实例化 delegate 的 sub-decor，
        // requestFeature 会抛 IllegalStateException("Features must be requested
        // before the activity is displayed")，导致 onCreate 打开即闪退。
        // 主题 Theme.DouDiZhu 已是 NoActionBar，此处 try/catch 双重防御。
        try {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
        } catch (_: Throwable) {}
        @Suppress("DEPRECATION") // FLAG_FULLSCREEN 在 API 30 起被 WindowInsetsController 取代，
        // 但本项目 minSdk=24，低版本设备仍需此标志实现全屏；高版本的沉浸效果由
        // applyImmersiveFullscreen() 中的新版 WindowInsetsController API 负责。
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )

        // 创建游戏视图（放在沉浸设置之前：先完成 setContentView/sub-decor 初始化，
        // 之后的 WindowCompat.setDecorFitsSystemWindows 等调用不会再触发 feature 冲突）
        gameSurfaceView = GameSurfaceView(this)
        profileStore = ProfileStore(this)
        onlineController = OnlineController()
        updateManager = UpdateManager(this)

        // 初始化游戏引擎
        gameEngine = GameEngine()
        gameEngine.callback = this
        gameSurfaceView.gameEngine = gameEngine
        for ((mode, st) in stats) {
            gameSurfaceView.setModeStats(mode, st.score, st.games, st.wins, st.landlordGames, st.landlordWins, st.farmerGames, st.farmerWins)
        }
        applyOnlineStatsToUi()
        gameSurfaceView.setDisplayMode(Difficulty.NORMAL)
        gameSurfaceView.setLocalProfile(profileStore.name, profileStore.getAvatar())
        gameSurfaceView.setAppVersionName(BuildConfig.VERSION_NAME)
        setupOnlineController()
        setupOnlineCallbacks()
        setupUpdateCallbacks()

        // 主界面设置：重置某模式统计数据（清零并持久化）
        gameSurfaceView.onResetStats = { mode ->
            stats[mode]?.let {
                it.score = 0; it.games = 0; it.wins = 0
                it.landlordGames = 0; it.landlordWins = 0
                it.farmerGames = 0; it.farmerWins = 0
            }
            saveStats()
            // 重置必须把子桶也显式清零（不依赖默认值），否则分角色统计会残留
            gameSurfaceView.setModeStats(mode, 0, 0, 0, 0, 0, 0, 0)
            gameSurfaceView.refresh()
        }

        // 主界面设置：重置联机统计数据（清零并持久化，与普通/大师相互独立）
        gameSurfaceView.onResetOnlineStats = {
            onlineStats.score = 0; onlineStats.games = 0; onlineStats.wins = 0
            onlineStats.landlordGames = 0; onlineStats.landlordWins = 0
            onlineStats.farmerGames = 0; onlineStats.farmerWins = 0
            saveStats()
            applyOnlineStatsToUi()
            gameSurfaceView.refresh()
        }

        // 恢复大师模式 AI 策略到引擎与 UI 显示
        gameEngine.farmerTeammateStrategy = farmerTeammateStrategy
        gameEngine.playerHintStrategy = playerHintStrategy
        gameEngine.masterDeadlineMs = masterThinkSeconds * 1000L
        gameSurfaceView.setMasterStrategy(farmerTeammateStrategy, playerHintStrategy)
        gameSurfaceView.setMasterThinkSeconds(masterThinkSeconds)

        // 主界面设置：大师模式 AI 策略变更（持久化保存并实时生效）
        gameSurfaceView.onMasterStrategyChange = { farmer, hint ->
            farmerTeammateStrategy = farmer
            playerHintStrategy = hint
            gameEngine.farmerTeammateStrategy = farmer
            gameEngine.playerHintStrategy = hint
            saveMasterStrategy()
            gameSurfaceView.refresh()
        }

        // 主界面设置：大师模式 AI 思考时间（关闭设置时落盘并写入引擎，下次大师出牌即生效）
        gameSurfaceView.onMasterThinkTimeChange = { sec ->
            masterThinkSeconds = sec
            gameEngine.masterDeadlineMs = sec * 1000L
            saveMasterStrategy()
            gameSurfaceView.refresh()
        }

        // 备份与还原：导出/导入（启动 SAF 系统选择器，无需存储权限）
        gameSurfaceView.onExportRequested = { launchExportBackup() }
        gameSurfaceView.onImportRequested = { launchImportBackup() }
        gameSurfaceView.onImportConfirmed = { applyImportedBackup() }

        // 根布局：SurfaceView + 客户端地址输入 EditText 覆盖层
        val root = FrameLayout(this)
        root.addView(gameSurfaceView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val et = EditText(this).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#90A4AE"))
            hint = "192.168.1.5:28888"
            textSize = 18f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setBackgroundColor(Color.TRANSPARENT)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            visibility = View.GONE
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                    hideJoinKeyboard()
                    onlineConnectFromInput()
                    true
                } else false
            }
        }
        root.addView(et, FrameLayout.LayoutParams(0, 0).apply {
            gravity = Gravity.TOP or Gravity.START
        })
        joinInput = et
        rootContainer = root
        setContentView(root)

        // 沉浸式 + 挖孔屏适配：让内容延伸到刘海/挖孔区域，横屏无黑边。
        // 必须放在 setContentView 之后：WindowCompat.setDecorFitsSystemWindows
        // 会触发 AppCompat ensureSubDecor，若在 requestWindowFeature 之前调用
        // 会导致后续 requestFeature 抛异常（打开即闪退）。
        applyImmersiveFullscreen()

        // 启动后先恢复已下载并校验通过的更新包（后台下载完成/重启后提示安装），
        // 随后自动检测 GitHub 最新正式版本（不阻塞启动；结果在后台返回）
        gameSurfaceView.post {
            updateManager.restoreReadyUpdate { release ->
                if (release != null) {
                    readyUpdateRelease = release
                    currentUpdateRelease = release
                    downloadedApkFile = updateManager.readyApkFile()
                    if (isMainMenuReady() && gameSurfaceView.updateDialogPhase() == null) {
                        showReadyUpdate(release, updateManager.readyApkFile())
                    } else {
                        readyPromptPending = true
                    }
                }
                checkForUpdates(manual = false)
            }
        }
    }

    /**
     * 沉浸式全屏 + 挖孔/刘海屏适配：
     * 1. 隐藏状态栏与导航栏（滑动短暂出现后自动隐藏）；
     * 2. 允许窗口内容延伸到挖孔区域（横屏短边），消除两侧黑边；
     * 3. API 30+ 用 WindowInsetsController 隐藏导航栏并关闭手势条对比度遮罩，
     *    消除全面屏手势白条的白底（旧版 systemUiVisibility 无法控制 gesture handle）。
     */
    private fun applyImmersiveFullscreen() {
        // 整体兜底：沉浸式/挖孔相关 API（LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS、
        // isNavigationBarContrastEnforced 等）在个别厂商 ROM 上可能抛出 NoSuchFieldError /
        // NoSuchMethodError 等 Error（Exception 捕获不到），一旦在 onCreate/onWindowFocusChanged
        // 中抛出会直接导致打开即闪退。此处捕获 Throwable，失败仅影响沉浸效果，不影响启动。
        try {
            applyImmersiveFullscreenInner()
        } catch (_: Throwable) {}
    }

    private fun applyImmersiveFullscreenInner() {
        // 关键：允许内容绘制到刘海/挖孔区域。
        // R(API 30)+ 用 ALWAYS（横竖屏任意侧挖孔都填充）；
        // P(API 28-29) 与 O_MR1(API 27) 只有 shortEdges（横屏左右短边挖孔）；
        // 更早版本无挖孔屏，忽略。
        // 注意：LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS 是 API 30 新增常量，部分厂商 ROM /
        // 旧工具链生成的 APK 在低版本设备上运行时按名字解析该字段会抛 NoSuchFieldError，
        // 导致 onCreate 直接崩溃（打开即闪退）。此处用数值 3 + try/catch 双重防御。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = 3 // LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            } catch (_: Throwable) {
                // ALWAYS 设置失败时回退为 shortEdges（API 27+ 稳定可用）
                try {
                    window.attributes = window.attributes.apply {
                        layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                } catch (_: Throwable) {}
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // API 30+（Android 11）：新版 WindowInsetsController。
            // 旧版 systemUiVisibility 无法控制手势导航条（gesture handle），
            // 必须用此 API 隐藏导航栏；配合关闭系统白底渐变遮罩，
            // 全面屏手势白条即变为透明（画面直接透出）。
            val controller = window.insetsController
            controller?.hide(WindowInsets.Type.navigationBars())
            controller?.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            // 内容铺满整屏（含状态栏/导航栏区域）
            WindowCompat.setDecorFitsSystemWindows(window, false)
            // 方案 b：关闭导航栏对比度遮罩 + 透明导航栏背景。
            // isNavigationBarContrastEnforced 是 API 29 新增方法，个别 ROM 上可能缺失
            // （调用抛 NoSuchMethodError），try/catch 防御避免 onCreate 闪退。
            @Suppress("DEPRECATION")
            window.setNavigationBarColor(android.graphics.Color.TRANSPARENT)
            try {
                window.isNavigationBarContrastEnforced = false
            } catch (_: Throwable) {}
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 从通知栏下拉、设置页返回等导致焦点恢复时，重新进入沉浸模式
        if (hasFocus) applyImmersiveFullscreen()
    }

    // ==================== 联机模式 ====================

    private fun setupOnlineController() {
        onlineController.listener = object : OnlineController.Listener {
            override fun onLobbyChanged(state: LobbyState) {
                latestLobby = state
                if (onlineController.role == OnlineController.Role.CLIENT && state.selfSeat in 0..2) {
                    clientSelfSeat = state.selfSeat
                }
                gameSurfaceView.setOnlineLobby(state)
                if (onlineInGame) syncOnlineGameFromLobby()
                updateJoinInputOverlay()
            }

            override fun onNetStatsChanged(stats: List<SeatNetStat>) {
                latestHostStats = stats
                gameSurfaceView.setOnlineNetStats(stats)
                if (onlineInGame) {
                    gameSurfaceView.setOnlineGameStatsByView(rotateStatsToView(stats))
                }
            }

            override fun onConnectionChanged(connected: Boolean, message: String) {
                gameSurfaceView.setOnlineStatus(message)
                if (connected || message.startsWith("连接失败")) toast(message)
                if (!connected && !onlineInGame && (message.startsWith("连接失败") || message.startsWith("连接已断开"))) {
                    // 大厅连接失败/断开：恢复单机引擎状态，避免残留 CLIENT 角色影响后续流程
                    if (onlineController.role == OnlineController.Role.NONE) {
                        gameEngine.onlineRole = OnlineRole.NONE
                        gameEngine.onlineActions = null
                        clientSelfSeat = -1
                    }
                }
                updateJoinInputOverlay()
            }

            override fun onHostClientAction(seat: Int, msg: JSONObject) {
                if (onlineController.role != OnlineController.Role.HOST) return
                when (msg.optString("t")) {
                    "bid" -> gameEngine.submitBid(seat, msg.optInt("score", 0))
                    "play" -> gameEngine.submitPlay(seat, GameSync.decodeCards(msg.optJSONArray("cards")))
                    "pass" -> gameEngine.submitPass(seat)
                    "rematch_req" -> {
                        val phase = gameEngine.stateMachine.phase
                        if (phase == GamePhase.GAME_OVER || phase == GamePhase.SETTLING) {
                            hostStartNewRound()
                        }
                    }
                }
            }

            override fun onClientGameEvent(type: String, msg: JSONObject) {
                handleClientGameEvent(type, msg)
            }

            override fun onSeatTimeout(seat: Int) {
                if (onlineController.role != OnlineController.Role.HOST) return
                if (onlineRoundActive) {
                    gameEngine.onSeatOffline(seat)
                    toast("${seat + 1}号位玩家掉线超过10秒，由AI临时接管")
                    gameSurfaceView.refresh()
                }
            }

            override fun onSeatLeft(seat: Int) {
                if (onlineController.role != OnlineController.Role.HOST) return
                if (onlineRoundActive) {
                    gameEngine.onSeatOffline(seat)
                    toast("${seat + 1}号位玩家已离开，由AI接管")
                    gameSurfaceView.refresh()
                }
            }

            override fun onSeatRejoined(seat: Int) {
                if (onlineController.role != OnlineController.Role.HOST) return
                if (onlineRoundActive) {
                    gameEngine.onSeatOnline(seat)
                    val phase = gameEngine.stateMachine.phase
                    when (phase) {
                        GamePhase.DEALING -> {
                            // 发牌展示阶段：重发开局消息，让重连客户端重新走发牌/首位叫分流程，
                            // 期间主机产生的叫分等事件由客户端队列缓存后按序应用
                            onlineController.hostSendToSeat(seat, GameSync.buildGameStart(gameEngine, onlineRoundId))
                        }
                        GamePhase.BIDDING, GamePhase.PLAYING,
                        GamePhase.SETTLING, GamePhase.GAME_OVER -> {
                            val snap = GameSync.buildSnapshot(
                                gameEngine, onlineRoundId, onlineHostLastWinner, onlineHostLastLandlordWin)
                            onlineController.hostSendToSeat(seat, snap)
                        }
                        else -> {}
                    }
                }
                toast("${seat + 1}号位玩家已重连")
                gameSurfaceView.refresh()
            }

            override fun onRoomClosed(reason: String) {
                toast(reason)
                cleanupClientState()
                gameSurfaceView.showOnlineScreen(GameSurfaceView.OnlineScreen.CHOOSE)
                updateJoinInputOverlay()
            }

            override fun onError(message: String) {
                toast(message)
            }
        }
    }

    private fun setupOnlineCallbacks() {
        gameSurfaceView.onOnlineCreateRoom = { startHostRoom() }
        gameSurfaceView.onOnlineJoinEntered = {
            latestLobby = LobbyState(connected = false, statusText = "")
            gameSurfaceView.setOnlineLobby(latestLobby)
            updateJoinInputOverlay()
        }
        gameSurfaceView.onOnlineExitRequested = { exitOnline() }
        gameSurfaceView.onOnlineConnectRequested = { onlineConnectFromInput() }
        gameSurfaceView.onOnlineDisconnectRequested = { onlineDisconnect() }
        gameSurfaceView.onOnlineSeatClicked = { seat ->
            if (onlineController.role == OnlineController.Role.CLIENT && latestLobby.connected) {
                if (latestLobby.started) {
                    toast("游戏已开始，请等待本局结束")
                } else {
                    onlineController.clientToggleSeat(seat)
                }
            }
        }
        gameSurfaceView.onOnlineStartRequested = {
            if (onlineController.role == OnlineController.Role.HOST) {
                val canStart = latestLobby.seats.any { it.seat in 1..2 && it.isHuman && it.online }
                if (canStart) hostStartNewRound() else toast("至少需要 1 名玩家加入房间后才能开始")
            }
        }
        gameSurfaceView.onOnlineProfileEditName = { showEditNameDialog() }
        gameSurfaceView.onOnlineProfilePickAvatar = { avatarPickerLauncher.launch("image/*") }
        gameSurfaceView.onOnlineShareRequested = { ipv6 -> shareHostAddress(ipv6) }
        gameSurfaceView.onOnlineRematchRequested = {
            when (onlineController.role) {
                OnlineController.Role.HOST -> hostStartNewRound()
                OnlineController.Role.CLIENT -> {
                    onlineController.clientSendRematchRequest()
                    gameSurfaceView.setOnlineStatus("已请求再来一局，等待房主开始")
                    toast("已请求再来一局")
                }
                else -> {}
            }
        }
        gameSurfaceView.onOnlineUiChanged = {
            updateJoinInputOverlay()
            rootContainer?.post { updateJoinInputOverlay() }
        }
    }

    // ==================== 应用内更新 ====================

    private fun setupUpdateCallbacks() {
        gameSurfaceView.onCheckUpdateRequested = { checkForUpdates(manual = true) }
        gameSurfaceView.onUpdateCancelCheck = { cancelUpdateCheck() }
        gameSurfaceView.onUpdateDownloadRequested = {
            currentUpdateRelease?.let { startUpdateDownload(it) }
        }
        gameSurfaceView.onUpdateBackgroundRequested = {
            val release = currentUpdateRelease
            if (release != null && gameSurfaceView.updateDialogPhase() == UpdatePhase.DOWNLOADING) {
                backgroundDownloadRelease = release
                pendingInstallAfterPermission = false
                gameSurfaceView.setUpdateState(null)
                toast("已转入后台下载，完成后可在主界面或下次启动时安装")
            }
        }
        gameSurfaceView.onUpdateSkipRequested = { version ->
            updateManager.skipVersion(version)
            if (backgroundDownloadRelease?.versionName == version) {
                updateDownloadSeq++
                backgroundDownloadRelease = null
                updateManager.cancelDownload()
            }
            pendingUpdateRelease = null
            currentUpdateRelease = readyUpdateRelease
            downloadedApkFile = readyUpdateRelease?.let { updateManager.readyApkFile() }?.takeIf { it.exists() }
            pendingInstallAfterPermission = false
            gameSurfaceView.setUpdateState(null)
            toast("已跳过版本 v$version，本版本不再自动提示")
        }
        gameSurfaceView.onUpdateLaterRequested = {
            pendingInstallAfterPermission = false
            gameSurfaceView.setUpdateState(null)
        }
        gameSurfaceView.onUpdateCancelDownload = {
            val release = currentUpdateRelease
            val phase = gameSurfaceView.updateDialogPhase()
            updateDownloadSeq++
            backgroundDownloadRelease = null
            updateManager.cancelDownload()
            if (release != null && (phase == UpdatePhase.DOWNLOADING || phase == UpdatePhase.VERIFYING)) {
                // 立即回到可重新下载状态，避免等待底层连接断开
                gameSurfaceView.setUpdateState(
                    UpdateUiState(
                        phase = UpdatePhase.AVAILABLE,
                        currentVersion = BuildConfig.VERSION_NAME,
                        release = release
                    )
                )
            }
        }
        gameSurfaceView.onUpdateRetry = {
            if (updateLastErrorFromDownload) {
                val release = currentUpdateRelease
                if (release != null) startUpdateDownload(release) else checkForUpdates(manual = true)
            } else {
                checkForUpdates(manual = true)
            }
        }
        gameSurfaceView.onUpdateInstallNow = {
            val file = downloadedApkFile
            if (file != null && file.exists()) {
                tryInstallDownloaded(file)
            } else {
                currentUpdateRelease?.let { startUpdateDownload(it) } ?: checkForUpdates(manual = true)
            }
        }
        gameSurfaceView.onUpdateRequestPermission = {
            val file = downloadedApkFile
            if (file != null && file.exists()) {
                if (updateManager.needsInstallPermission()) {
                    pendingInstallAfterPermission = true
                    if (!updateManager.openInstallPermissionSettings()) {
                        pendingInstallAfterPermission = false
                        toast("无法打开系统授权页面，请手动允许安装未知应用")
                    }
                } else {
                    pendingInstallAfterPermission = false
                    tryInstallDownloaded(file)
                }
            }
        }
        gameSurfaceView.onUpdateDismiss = {
            pendingInstallAfterPermission = false
            gameSurfaceView.setUpdateState(null)
            if (readyPromptPending) maybeShowPendingUpdate()
        }
        gameSurfaceView.onMainMenuEntered = {
            maybeShowPendingUpdate()
        }
    }

    private fun isMainMenuReady(): Boolean =
        gameEngine.stateMachine.phase == GamePhase.MENU && !gameSurfaceView.isOnlineScreenActive()

    /** 手动/自动检查更新；自动检查静默处理失败与最新，手动检查展示结果弹窗 */
    private fun checkForUpdates(manual: Boolean) {
        if (manual) {
            manualUpdateCheckRequested = true
            updateLastErrorFromDownload = false
            gameSurfaceView.setUpdateState(
                UpdateUiState(UpdatePhase.CHECKING, BuildConfig.VERSION_NAME)
            )
        }
        if (updateCheckRunning) return
        updateCheckRunning = true
        val seq = ++updateCheckSeq
        updateManager.checkForUpdate { result ->
            if (seq != updateCheckSeq) return@checkForUpdate
            updateCheckRunning = false
            val isManual = manualUpdateCheckRequested
            manualUpdateCheckRequested = false
            handleUpdateCheckResult(result, isManual)
        }
    }

    /** 取消检查更新：UI 立即关闭，后台请求中断，迟到的回调由序号校验丢弃 */
    private fun cancelUpdateCheck() {
        updateCheckSeq++
        updateManager.cancelCheck()
        updateCheckRunning = false
        manualUpdateCheckRequested = false
        pendingInstallAfterPermission = false
        gameSurfaceView.setUpdateState(null)
        if (readyPromptPending) maybeShowPendingUpdate()
    }

    private fun handleUpdateCheckResult(result: UpdateCheckResult, manual: Boolean) {
        when (result) {
            UpdateCheckResult.Cancelled -> {}
            is UpdateCheckResult.Failed -> {
                if (manual) {
                    updateLastErrorFromDownload = false
                    gameSurfaceView.setUpdateState(
                        UpdateUiState(
                            phase = UpdatePhase.ERROR,
                            currentVersion = BuildConfig.VERSION_NAME,
                            message = result.message,
                            canRetry = true
                        )
                    )
                }
            }
            is UpdateCheckResult.UpToDate -> {
                if (manual) {
                    gameSurfaceView.setUpdateState(
                        UpdateUiState(UpdatePhase.UP_TO_DATE, BuildConfig.VERSION_NAME)
                    )
                }
            }
            is UpdateCheckResult.Available -> {
                val release = result.release
                if (!manual && updateManager.isVersionSkipped(release.versionName)) return
                // 已有已校验安装包：同版本只由启动恢复/返回主界面/手动检查负责展示，
                // 自动检测不得在用户点过“稍后”后立即把弹窗重新弹出来
                val ready = readyUpdateRelease
                if (ready != null) {
                    if (ready.versionName == release.versionName) {
                        val file = updateManager.readyApkFile()
                        if (file.exists()) {
                            if (manual) {
                                if (isMainMenuReady()) showReadyUpdate(release, file)
                                else pendingUpdateRelease = release
                            }
                            return
                        }
                        // 持久化安装包已丢失，清理残留后再按普通可用版本处理
                        readyUpdateRelease = null
                        downloadedApkFile = null
                        readyPromptPending = false
                        updateManager.clearReadyUpdate()
                    } else if (!manual) {
                        // 自动检测不覆盖已下载更新包的安装提示
                        return
                    }
                }
                if (isMainMenuReady()) {
                    showUpdateAvailable(release)
                } else {
                    pendingUpdateRelease = release
                }
            }
        }
    }

    private fun showUpdateAvailable(release: UpdateRelease) {
        currentUpdateRelease = release
        updateLastErrorFromDownload = false
        pendingInstallAfterPermission = false
        downloadedApkFile = null
        gameSurfaceView.setUpdateState(
            UpdateUiState(
                phase = UpdatePhase.AVAILABLE,
                currentVersion = BuildConfig.VERSION_NAME,
                release = release
            )
        )
    }

    /** 展示已下载并校验通过的更新包（后台下载完成/重启恢复/返回主界面时） */
    private fun showReadyUpdate(release: UpdateRelease, file: File = updateManager.readyApkFile()) {
        readyUpdateRelease = release
        readyPromptPending = false
        currentUpdateRelease = release
        downloadedApkFile = file
        updateLastErrorFromDownload = false
        pendingInstallAfterPermission = false
        gameSurfaceView.setUpdateState(
            UpdateUiState(
                phase = UpdatePhase.READY,
                currentVersion = BuildConfig.VERSION_NAME,
                release = release
            )
        )
    }

    /** 对局/联机中检测到的新版本或后台下载完成的更新包，延后到返回主界面时再弹出 */
    private fun maybeShowPendingUpdate() {
        if (!isMainMenuReady()) return
        if (gameSurfaceView.updateDialogPhase() != null) return
        val ready = readyUpdateRelease
        if (ready != null) {
            val file = updateManager.readyApkFile()
            if (file.exists()) {
                showReadyUpdate(ready, file)
                return
            }
            readyUpdateRelease = null
            readyPromptPending = false
            downloadedApkFile = null
            if (currentUpdateRelease?.versionName == ready.versionName) {
                currentUpdateRelease = null
            }
            updateManager.clearReadyUpdate()
        }
        val release = pendingUpdateRelease ?: return
        pendingUpdateRelease = null
        if (updateManager.isVersionSkipped(release.versionName)) return
        showUpdateAvailable(release)
    }

    private fun updateDownloadUiActive(release: UpdateRelease): Boolean {
        if (currentUpdateRelease?.versionName != release.versionName) return false
        val phase = gameSurfaceView.updateDialogPhase()
        return phase == UpdatePhase.DOWNLOADING || phase == UpdatePhase.VERIFYING
    }

    private fun startUpdateDownload(release: UpdateRelease) {
        val phase = gameSurfaceView.updateDialogPhase()
        if (phase == UpdatePhase.DOWNLOADING || phase == UpdatePhase.VERIFYING) return
        val seq = ++updateDownloadSeq
        backgroundDownloadRelease = null
        currentUpdateRelease = release
        downloadedApkFile = null
        pendingInstallAfterPermission = false
        updateLastErrorFromDownload = false

        gameSurfaceView.setUpdateState(
            UpdateUiState(
                phase = UpdatePhase.DOWNLOADING,
                currentVersion = BuildConfig.VERSION_NAME,
                release = release,
                progress = 0f,
                totalBytes = release.sizeBytes
            )
        )
        updateManager.downloadAndVerify(
            release = release,
            onProgress = { downloaded, total ->
                if (seq == updateDownloadSeq && updateDownloadUiActive(release)) {
                    val totalUse = if (total > 0L) total else release.sizeBytes
                    val progress = if (totalUse > 0L) {
                        (downloaded.toFloat() / totalUse.toFloat()).coerceIn(0f, 1f)
                    } else -1f
                    gameSurfaceView.setUpdateState(
                        UpdateUiState(
                            phase = UpdatePhase.DOWNLOADING,
                            currentVersion = BuildConfig.VERSION_NAME,
                            release = release,
                            progress = progress,
                            downloadedBytes = downloaded,
                            totalBytes = totalUse
                        )
                    )
                }
            },
            onVerifying = {
                if (seq == updateDownloadSeq && updateDownloadUiActive(release)) {
                    gameSurfaceView.setUpdateState(
                        UpdateUiState(
                            phase = UpdatePhase.VERIFYING,
                            currentVersion = BuildConfig.VERSION_NAME,
                            release = release
                        )
                    )
                }
            },
            onResult = { result ->
                if (seq != updateDownloadSeq) return@downloadAndVerify
                when (result) {
                    is UpdateDownloadResult.Success -> {
                        updateLastErrorFromDownload = false
                        readyUpdateRelease = release
                        val wasBackground = backgroundDownloadRelease?.versionName == release.versionName
                        backgroundDownloadRelease = null
                        if (wasBackground) {
                            // 后台下载完成：仅持久化并保留安装包，不自动拉起安装器；
                            // 若此刻正在主界面则弹出可安装提示，否则等返回主界面或下次启动时提示
                            val dialogPhase = gameSurfaceView.updateDialogPhase()
                            val sameReleaseDialog = dialogPhase == UpdatePhase.AVAILABLE &&
                                currentUpdateRelease?.versionName == release.versionName
                            toast("后台下载完成，更新包已校验通过")
                            if (isMainMenuReady() && (dialogPhase == null || sameReleaseDialog)) {
                                showReadyUpdate(release, result.apkFile)
                            } else {
                                readyPromptPending = true
                            }
                        } else {
                            readyPromptPending = false
                            downloadedApkFile = result.apkFile
                            currentUpdateRelease = release
                            if (updateDownloadUiActive(release) ||
                                gameSurfaceView.updateDialogPhase() == UpdatePhase.AVAILABLE
                            ) {
                                // 前台下载完成：保持原行为，立即调起安装流程
                                tryInstallDownloaded(result.apkFile)
                            } else if (isMainMenuReady() && gameSurfaceView.updateDialogPhase() == null) {
                                // 弹窗已关闭但下载仍在继续：按后台完成处理，暂不拉起安装器
                                showReadyUpdate(release, result.apkFile)
                            }
                        }
                    }
                    is UpdateDownloadResult.Cancelled -> {
                        updateLastErrorFromDownload = false
                        if (backgroundDownloadRelease?.versionName == release.versionName) {
                            backgroundDownloadRelease = null
                        }
                        if (gameSurfaceView.updateDialogPhase() == UpdatePhase.DOWNLOADING ||
                            gameSurfaceView.updateDialogPhase() == UpdatePhase.VERIFYING
                        ) {
                            gameSurfaceView.setUpdateState(
                                UpdateUiState(
                                    phase = UpdatePhase.AVAILABLE,
                                    currentVersion = BuildConfig.VERSION_NAME,
                                    release = release
                                )
                            )
                        }
                    }
                    is UpdateDownloadResult.Failed -> {
                        val wasBackground = backgroundDownloadRelease?.versionName == release.versionName
                        if (wasBackground) backgroundDownloadRelease = null
                        updateLastErrorFromDownload = true
                        if (wasBackground) {
                            toast("后台下载失败：${result.message}")
                        } else if (gameSurfaceView.updateDialogPhase() == UpdatePhase.DOWNLOADING ||
                            gameSurfaceView.updateDialogPhase() == UpdatePhase.VERIFYING
                        ) {
                            gameSurfaceView.setUpdateState(
                                UpdateUiState(
                                    phase = UpdatePhase.ERROR,
                                    currentVersion = BuildConfig.VERSION_NAME,
                                    release = release,
                                    message = result.message,
                                    canRetry = true
                                )
                            )
                        }
                    }
                }
            }
        )
    }

    private fun tryInstallDownloaded(file: File) {
        val release = currentUpdateRelease
        if (!file.exists()) {
            gameSurfaceView.setUpdateState(
                UpdateUiState(
                    phase = UpdatePhase.ERROR,
                    currentVersion = BuildConfig.VERSION_NAME,
                    release = release,
                    message = "安装包已失效，请重新下载",
                    canRetry = false
                )
            )
            return
        }
        if (updateManager.needsInstallPermission()) {
            pendingInstallAfterPermission = true
            gameSurfaceView.setUpdateState(
                UpdateUiState(
                    phase = UpdatePhase.NEED_PERMISSION,
                    currentVersion = BuildConfig.VERSION_NAME,
                    release = release
                )
            )
            return
        }
        pendingInstallAfterPermission = false
        gameSurfaceView.setUpdateState(
            UpdateUiState(
                phase = UpdatePhase.READY,
                currentVersion = BuildConfig.VERSION_NAME,
                release = release
            )
        )
        if (!updateManager.installApk(file)) {
            gameSurfaceView.setUpdateState(
                UpdateUiState(
                    phase = UpdatePhase.ERROR,
                    currentVersion = BuildConfig.VERSION_NAME,
                    release = release,
                    message = "无法调起系统安装器，请稍后重试",
                    canRetry = false
                )
            )
        }
    }

    private fun updateJoinInputOverlay() {
        val et = joinInput ?: return
        val show = ::gameSurfaceView.isInitialized && gameSurfaceView.isJoinInputVisible()
        if (!show) {
            if (et.visibility != View.GONE) {
                hideJoinKeyboard()
                et.visibility = View.GONE
            }
            return
        }
        val rect = gameSurfaceView.getJoinInputRect()
        if (rect.width() <= 1f || rect.height() <= 1f) {
            et.visibility = View.GONE
            return
        }
        val lp = et.layoutParams as FrameLayout.LayoutParams
        // 内边距与字号跟随绘制坐标同尺度（px），保证不同分辨率/字体缩放下输入框文字不溢出
        val padLeft = gameSurfaceView.getJoinInputPadPx().toInt()
        val textPx = gameSurfaceView.getJoinInputTextPx()
        lp.width = rect.width().toInt()
        lp.height = rect.height().toInt()
        lp.leftMargin = rect.left.toInt()
        lp.topMargin = rect.top.toInt()
        et.setPadding(padLeft, 0, padLeft, 0)
        if (textPx > 0f) et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textPx)
        et.layoutParams = lp
        if (et.visibility != View.VISIBLE) {
            et.visibility = View.VISIBLE
            et.bringToFront()
        }
    }

    private fun hideJoinKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(joinInput?.windowToken, 0)
            joinInput?.clearFocus()
        } catch (_: Throwable) {}
    }

    private fun onlineConnectFromInput() {
        val text = joinInput?.text?.toString()?.trim().orEmpty()
        val parsed = OnlineController.parseAddress(text)
        if (parsed == null) {
            toast("地址格式无效，示例：192.168.1.5:28888 或 [IPv6]:28888")
            return
        }
        hideJoinKeyboard()
        clientSelfSeat = -1
        pendingClientEvents.clear()
        clientRemoteReady = false
        clientFlushingEvents = false
        clientSettledRoundId = -1
        clientRoundId = 0
        latestLobby = LobbyState(connected = false, statusText = "正在连接...")
        gameSurfaceView.setOnlineLobby(latestLobby)
        gameSurfaceView.setOnlineStatus("正在连接 ${parsed.first}:${parsed.second} ...")
        gameEngine.onlineRole = OnlineRole.CLIENT
        gameEngine.onlineActions = clientActionSender
        onlineController.connectClient(parsed.first, parsed.second, profileStore.name, profileStore.avatarBase64())
        updateJoinInputOverlay()
    }

    private fun onlineDisconnect() {
        onlineController.disconnectClient()
        gameEngine.onlineRole = OnlineRole.NONE
        gameEngine.onlineActions = null
        clientSelfSeat = -1
        onlineInGame = false
        onlineRoundActive = false
        pendingClientEvents.clear()
        clientRemoteReady = false
        clientFlushingEvents = false
        clientSettledRoundId = -1
        clientRoundId = 0
        gameSurfaceView.cancelPendingRoundFlow()
        if (gameEngine.stateMachine.phase != GamePhase.MENU) gameEngine.returnToMenu()
        gameSurfaceView.setOnlineGameActive(false)
        latestLobby = LobbyState(connected = false, statusText = "已断开连接")
        gameSurfaceView.setOnlineLobby(latestLobby)
        gameSurfaceView.setOnlineStatus("已断开连接")
        hideJoinKeyboard()
        updateJoinInputOverlay()
    }

    private fun cleanupClientState() {
        val wasClient = onlineController.role == OnlineController.Role.CLIENT
        if (wasClient) onlineController.disconnectClient()
        gameEngine.onlineRole = OnlineRole.NONE
        gameEngine.onlineActions = null
        onlineInGame = false
        onlineRoundActive = false
        clientSelfSeat = -1
        pendingClientEvents.clear()
        clientRemoteReady = false
        clientFlushingEvents = false
        clientSettledRoundId = -1
        clientRoundId = 0
        latestLobby = LobbyState()
        latestHostStats = emptyList()
        gameSurfaceView.cancelPendingRoundFlow()
        gameSurfaceView.setOnlineLobby(latestLobby)
        gameSurfaceView.setOnlineGameActive(false)
        gameSurfaceView.setOnlineStatus("")
        if (gameEngine.stateMachine.phase != GamePhase.MENU) gameEngine.returnToMenu()
        hideJoinKeyboard()
        updateJoinInputOverlay()
    }

    private fun exitOnline() {
        val wasHost = onlineController.role == OnlineController.Role.HOST
        if (wasHost) {
            onlineController.shutdown()
        } else if (onlineController.role == OnlineController.Role.CLIENT) {
            onlineController.disconnectClient()
        } else {
            onlineController.shutdown()
        }
        gameEngine.onlineRole = OnlineRole.NONE
        gameEngine.onlineActions = null
        onlineInGame = false
        onlineRoundActive = false
        clientSelfSeat = -1
        pendingClientEvents.clear()
        clientRemoteReady = false
        clientFlushingEvents = false
        clientSettledRoundId = -1
        clientRoundId = 0
        onlineRoundId = 0
        latestLobby = LobbyState()
        latestHostStats = emptyList()
        gameSurfaceView.setOnlineNetStats(emptyList())
        gameSurfaceView.cancelPendingRoundFlow()
        gameSurfaceView.setOnlineLobby(latestLobby)
        gameSurfaceView.setOnlineGameActive(false)
        if (gameEngine.stateMachine.phase != GamePhase.MENU) gameEngine.returnToMenu()
        hideJoinKeyboard()
        updateJoinInputOverlay()
    }

    private fun startHostRoom() {
        onlineInGame = false
        onlineRoundActive = false
        onlineRoundId = 0
        clientSelfSeat = 0
        pendingClientEvents.clear()
        clientRemoteReady = false
        clientFlushingEvents = false
        clientSettledRoundId = -1
        clientRoundId = 0
        latestHostStats = emptyList()
        gameSurfaceView.setOnlineNetStats(emptyList())
        gameSurfaceView.cancelPendingRoundFlow()
        gameEngine.onlineRole = OnlineRole.HOST
        gameEngine.onlineActions = null
        gameEngine.aiDifficulty = Difficulty.MASTER
        gameEngine.masterDeadlineMs = masterThinkSeconds * 1000L
        latestLobby = LobbyState(connected = true, selfSeat = 0, statusText = "正在创建房间...")
        gameSurfaceView.setOnlineLobby(latestLobby)
        gameSurfaceView.setOnlineStatus("正在创建房间...")
        onlineController.startHost(profileStore.name, profileStore.avatarBase64())
        updateJoinInputOverlay()
    }

    private fun hostStartNewRound() {
        if (onlineController.role != OnlineController.Role.HOST) return
        val phase = gameEngine.stateMachine.phase
        if (phase != GamePhase.MENU && phase != GamePhase.GAME_OVER && phase != GamePhase.SETTLING) {
            // 防止开始按钮双击 / 客户端重复请求导致同一局重开两次
            return
        }
        val seats = latestLobby.seats
        val canStart = seats.any { it.seat in 1..2 && it.isHuman && it.online }
        if (!canStart) {
            toast("至少需要 1 名在线玩家加入房间后才能开始")
            return
        }
        for (i in 0..2) {
            val p = gameEngine.players[i]
            val s = seats.firstOrNull { it.seat == i }
            p.name = when (i) {
                0 -> profileStore.name
                else -> s?.name?.ifBlank { if (i == 1) "电脑A" else "电脑B" }
                    ?: (if (i == 1) "电脑A" else "电脑B")
            }
            p.isHuman = if (i == 0) true else (s?.isHuman ?: false)
            p.offline = if (i == 0) false else (p.isHuman && (s?.aiTakeover ?: false))
        }
        gameEngine.onlineRole = OnlineRole.HOST
        gameEngine.aiDifficulty = Difficulty.MASTER
        gameEngine.masterDeadlineMs = masterThinkSeconds * 1000L
        onlineInGame = true
        onlineRoundActive = true
        updateOnlineGameAvatars()
        gameSurfaceView.prepareNewRoundUi()
        gameSurfaceView.setOnlineGameActive(true)
        gameSurfaceView.setOnlineGameOverlay(true, onlineAvatarsByView, rotateStatsToView(latestHostStats))
        onlineController.hostMarkStarted(true)
        gameSurfaceView.refresh()
        gameEngine.startNewGame()
    }

    private fun syncProfileToOnline() {
        when (onlineController.role) {
            OnlineController.Role.HOST -> {
                onlineController.hostUpdateProfile(profileStore.name, profileStore.avatarBase64())
                if (onlineInGame && gameEngine.players.isNotEmpty()) {
                    gameEngine.players[0].name = profileStore.name
                }
            }
            OnlineController.Role.CLIENT -> {
                onlineController.clientUpdateProfile(profileStore.name, profileStore.avatarBase64())
            }
            else -> {}
        }
        updateOnlineGameAvatars()
        if (onlineInGame) {
            gameSurfaceView.setOnlineGameOverlay(true, onlineAvatarsByView, rotateStatsToView(latestHostStats))
        }
    }

    private fun showEditNameDialog() {
        val input = EditText(this).apply {
            setText(profileStore.name)
            hint = "请输入昵称（最多16字）"
            isSingleLine = true
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("修改名字")
            .setView(input)
            .setPositiveButton("确定") { _, _ ->
                val n = input.text.toString().trim().take(16)
                if (n.isNotEmpty()) {
                    profileStore.saveName(n)
                    gameSurfaceView.setLocalProfile(profileStore.name, profileStore.getAvatar())
                    syncProfileToOnline()
                    toast("名字已更新")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun shareHostAddress(ipv6: Boolean) {
        val line = onlineController.hostAddressLine(ipv6)
        if (line.isEmpty()) {
            toast("地址尚未就绪")
            return
        }
        val room = latestLobby.roomId
        // 地址单独放在第一行、与提示文案之间空一行且不带任何前缀，
        // 对方收到后长按/双击即可整行选中复制，不会带上前后的提示文字
        val text = buildString {
            append(line)
            append("\n\n")
            append("斗地主联机房间邀请")
            if (room.isNotEmpty()) append("（房间号: $room）")
            append("\n")
            append("复制上方地址，打开游戏 → 联机 → 加入房间，粘贴即可连接。")
        }
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(send, "分享房间地址"))
        } catch (_: Throwable) {
            toast("无法调起分享")
        }
    }

    private fun effectiveClientSeat(): Int {
        return if (latestLobby.selfSeat in 0..2) latestLobby.selfSeat else clientSelfSeat.coerceAtLeast(0)
    }

    private fun rotateStatsToView(stats: List<SeatNetStat>): Array<SeatNetStat> {
        val self = if (onlineController.role == OnlineController.Role.CLIENT) effectiveClientSeat() else 0
        return Array(3) { view ->
            val hostSeat = (view + self) % 3
            stats.firstOrNull { it.seat == hostSeat }
                ?: SeatNetStat(hostSeat, -1, 100, false, !gameEngine.players[view].isHuman)
        }
    }

    private fun updateOnlineGameAvatars() {
        val seats = if (latestLobby.seats.size >= 3) latestLobby.seats else listOf(
            SeatView(0, profileStore.name, "", true, true, false, true),
            SeatView(1, "电脑A", "", false, true, false, false),
            SeatView(2, "电脑B", "", false, true, false, false)
        )
        val self = if (onlineController.role == OnlineController.Role.CLIENT) effectiveClientSeat() else 0
        for (v in 0..2) {
            val hostSeat = (v + self) % 3
            val b64 = seats.firstOrNull { it.seat == hostSeat }?.avatarB64 ?: ""
            onlineAvatarsByView[v] = b64
        }
        if (onlineAvatarsByView[0].isNullOrEmpty()) {
            onlineAvatarsByView[0] = profileStore.avatarBase64()
        }
    }

    private fun mapClientSeat(hostSeat: Int): Int {
        if (hostSeat !in 0..2) return hostSeat
        val self = effectiveClientSeat()
        return ((hostSeat - self) % 3 + 3) % 3
    }

    /** 大厅广播（头像/昵称变化、掉线状态等）同步到对局内信息（不重开局） */
    private fun syncOnlineGameFromLobby() {
        updateOnlineGameAvatars()
        val seats = latestLobby.seats
        if (seats.size >= 3) {
            val self = if (onlineController.role == OnlineController.Role.CLIENT) effectiveClientSeat() else 0
            for (v in 0..2) {
                val hostSeat = (v + self) % 3
                val s = seats.firstOrNull { it.seat == hostSeat } ?: continue
                if (s.name.isNotBlank()) gameEngine.players[v].name = s.name
            }
        }
        gameSurfaceView.setOnlineGameOverlay(true, onlineAvatarsByView, rotateStatsToView(latestHostStats))
    }

    private fun handleClientGameEvent(type: String, msg: JSONObject) {
        if (onlineController.role != OnlineController.Role.CLIENT) return
        when (type) {
            "game_start" -> {
                pendingClientEvents.clear()
                clientRemoteReady = false
                clientRoundId = msg.optInt("roundId", clientRoundId + 1)
                applyClientGameStart(msg)
            }
            "snapshot" -> {
                pendingClientEvents.clear()
                applyClientSnapshot(msg)
            }
            else -> {
                // 发牌动画 / 首位叫分弹窗尚未结束时到达的远端事件先入队，避免状态机尚未进入 BIDDING 被覆盖
                if (!clientRemoteReady || gameEngine.stateMachine.phase == GamePhase.DEALING) {
                    pendingClientEvents.add(type to msg)
                } else {
                    applyClientGameEventNow(type, msg)
                }
            }
        }
    }

    private fun flushPendingClientEvents() {
        if (onlineController.role != OnlineController.Role.CLIENT) {
            pendingClientEvents.clear()
            return
        }
        clientFlushingEvents = true
        try {
            while (pendingClientEvents.isNotEmpty()) {
                val (t, m) = pendingClientEvents.removeFirst()
                applyClientGameEventNow(t, m)
            }
        } finally {
            clientFlushingEvents = false
        }
    }

    private fun applyClientGameStart(msg: JSONObject) {
        val self = effectiveClientSeat()
        val handsObj = msg.optJSONObject("hands")
        val hands = List(3) { view ->
            GameSync.decodeCards(handsObj?.optJSONArray(((view + self) % 3).toString()))
        }
        val bottom = GameSync.decodeCards(msg.optJSONArray("bottom"))
        val names = arrayListOf("玩家1", "玩家2", "玩家3")
        val humans = arrayListOf(false, false, false)
        val offline = arrayListOf(false, false, false)
        msg.optJSONArray("players")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val hostSeat = o.optInt("seat", i)
                if (hostSeat in 0..2) {
                    val view = mapClientSeat(hostSeat)
                    names[view] = o.optString("name", names[view])
                    humans[view] = o.optBoolean("human", false)
                    offline[view] = o.optBoolean("offline", false)
                }
            }
        }
        val firstBidder = mapClientSeat(msg.optInt("firstBidder", 0))
        onlineInGame = true
        onlineRoundActive = true
        onlineHostLastWinner = -1
        onlineHostLastLandlordWin = false
        gameEngine.onlineRole = OnlineRole.CLIENT
        gameEngine.onlineActions = clientActionSender
        gameEngine.aiDifficulty = Difficulty.MASTER
        updateOnlineGameAvatars()
        gameSurfaceView.prepareNewRoundUi()
        gameSurfaceView.setOnlineGameActive(true)
        gameSurfaceView.setOnlineGameOverlay(true, onlineAvatarsByView, rotateStatsToView(latestHostStats))
        gameEngine.applyRemoteGameStart(firstBidder, hands, bottom, names, humans, offline)
        gameSurfaceView.refresh()
    }

    private fun applyClientSnapshot(msg: JSONObject) {
        val self = effectiveClientSeat()
        val snap = GameSync.parseSnapshot(msg, self)
        val rid = msg.optInt("roundId", clientRoundId)
        if (rid > 0) clientRoundId = rid
        onlineInGame = true
        onlineRoundActive = true
        gameEngine.onlineRole = OnlineRole.CLIENT
        gameEngine.onlineActions = clientActionSender
        gameEngine.aiDifficulty = Difficulty.MASTER
        gameSurfaceView.cancelPendingRoundFlow()
        gameSurfaceView.prepareNewRoundUi()
        updateOnlineGameAvatars()
        gameEngine.restoreFromSnapshot(snap)
        if (snap.phase == GamePhase.DEALING) {
            pendingClientEvents.clear()
            clientRemoteReady = false
            gameSurfaceView.setOnlineGameOverlay(true, onlineAvatarsByView, rotateStatsToView(latestHostStats))
            beginRevealFlow()
            gameSurfaceView.refresh()
            return
        }
        clientRemoteReady = true
        val lastCards = snap.lastPlayedCards
        if (lastCards != null && snap.lastPlayedSeat in 0..2) {
            gameSurfaceView.setTablePlayedCards(snap.lastPlayedSeat, lastCards)
        }
        gameSurfaceView.setOnlineGameOverlay(true, onlineAvatarsByView, rotateStatsToView(latestHostStats))
        if (snap.phase == GamePhase.GAME_OVER || snap.phase == GamePhase.SETTLING) {
            val roundId = if (rid > 0) rid else clientRoundId
            val alreadySettled = roundId > 0 && clientSettledRoundId == roundId
            if (!alreadySettled) {
                if (roundId > 0) clientSettledRoundId = roundId
                settleRoundStats(
                    st = onlineStats,
                    mode = Difficulty.MASTER,
                    online = true,
                    isHumanLandlord = snap.landlordIndex == 0,
                    isLandlordWin = snap.landlordWin,
                    baseScore = snap.currentBidScore,
                    bombCount = snap.bombCount,
                    landlordPlayCount = snap.landlordPlayCount,
                    farmerPlayCount = snap.farmerPlayCount,
                    updateStats = true,
                    playSound = true
                )
            }
        }
        gameSurfaceView.refresh()
    }

    private fun applyClientGameEventNow(type: String, msg: JSONObject) {
        when (type) {
            "bid" -> {
                gameEngine.applyRemoteBid(mapClientSeat(msg.optInt("seat", -1)), msg.optInt("score", 0))
            }
            "landlord" -> {
                val seat = mapClientSeat(msg.optInt("seat", -1))
                val bottom = GameSync.decodeCards(msg.optJSONArray("bottom"))
                val score = msg.optInt("score", 0)
                gameEngine.applyRemoteLandlord(seat, bottom, score)
            }
            "playing" -> {
                val seat = mapClientSeat(msg.optInt("seat", -1))
                gameEngine.applyRemotePlaying(seat)
            }
            "play" -> {
                val seat = mapClientSeat(msg.optInt("seat", -1))
                val cards = GameSync.decodeCards(msg.optJSONArray("cards"))
                gameEngine.applyRemotePlay(seat, cards)
            }
            "pass" -> {
                gameEngine.applyRemotePass(mapClientSeat(msg.optInt("seat", -1)))
            }
            "gameover" -> {
                if (msg.has("roundId")) {
                    val rid = msg.optInt("roundId", 0)
                    if (rid > 0) clientRoundId = rid
                }
                val winner = mapClientSeat(msg.optInt("winner", -1))
                val llw = msg.optBoolean("landlordWin", false)
                val handsObj = msg.optJSONObject("hands")
                val hands = if (handsObj != null) {
                    val self = effectiveClientSeat()
                    List(3) { view ->
                        GameSync.decodeCards(handsObj.optJSONArray(((view + self) % 3).toString()))
                    }
                } else null
                gameEngine.applyRemoteGameOver(winner, llw, hands)
                gameSurfaceView.refresh()
            }
        }
    }

    /** 发牌 3 秒逐张滑入 + 首位叫分提示 1 秒；客户端在提示关闭后开始应用主机远端事件 */
    private fun beginRevealFlow() {
        gameSurfaceView.startHandReveal {
            val firstBidder = gameEngine.prepareFirstBidder()
            val firstName = gameEngine.players[firstBidder].name
            gameSurfaceView.showCenterPopup("${firstName}开始叫地主", 1000L) {
                afterFirstBidderPopup(firstBidder)
            }
        }
    }

    /** 首位叫分提示框关闭：正式进入叫分；客户端此时开始按序消费主机的远端事件 */
    private fun afterFirstBidderPopup(firstBidder: Int) {
        gameEngine.beginBiddingAfterFirstBidderPopup(firstBidder)
        if (onlineController.role == OnlineController.Role.CLIENT) {
            clientRemoteReady = true
            flushPendingClientEvents()
        }
    }

    /** 结算落账 + 结算横幅（单机/联机共用；联机独立计入 onlineStats） */
    private fun settleRoundStats(
        st: GameStats,
        mode: Difficulty,
        online: Boolean,
        isHumanLandlord: Boolean,
        isLandlordWin: Boolean,
        baseScore: Int,
        bombCount: Int,
        landlordPlayCount: Int,
        farmerPlayCount: Int,
        updateStats: Boolean = true,
        playSound: Boolean = true
    ) {
        val isHumanWin = isHumanLandlord == isLandlordWin
        var multiplier = 1L shl bombCount
        // 春天：地主获胜且农民全程未出过牌；反春天：农民获胜且地主只出过首手
        val isSpring = if (isLandlordWin) {
            farmerPlayCount == 0
        } else {
            landlordPlayCount == 1
        }
        if (isSpring) multiplier *= 2
        // 农民视角单份分数 = 底分 × 倍数
        val unitScore = baseScore * multiplier
        // 标准斗地主中地主输赢为农民的 2 倍；本项目以人类视角单人记账，故人类是地主时翻倍
        val humanGain = if (isHumanLandlord) unitScore * 2 else unitScore
        val springTag = if (isSpring) "（春天×2）" else ""

        if (updateStats) {
            if (isHumanWin) st.score += humanGain.toInt() else st.score -= humanGain.toInt()
            st.games++
            if (isHumanWin) st.wins++
            if (isHumanLandlord) {
                st.landlordGames++
                if (isHumanWin) st.landlordWins++
            } else {
                st.farmerGames++
                if (isHumanWin) st.farmerWins++
            }
            if (online) {
                applyOnlineStatsToUi()
            } else {
                gameSurfaceView.setModeStats(mode, st.score, st.games, st.wins,
                    st.landlordGames, st.landlordWins, st.farmerGames, st.farmerWins)
                gameSurfaceView.setDisplayMode(mode)
            }
        }
        if (playSound) {
            if (isHumanWin) gameSurfaceView.playWinSound() else gameSurfaceView.playLoseSound()
        }
        gameSurfaceView.showSettlement(
            isHumanWin,
            scoreDelta = if (isHumanWin) humanGain.toInt() else -humanGain.toInt(),
            multiplierText = "×$multiplier$springTag"
        )
        gameSurfaceView.refresh()
        if (updateStats) saveStats()
    }

    override fun onResume() {
        super.onResume()
        // 从系统「允许安装未知应用」授权页返回：授权成功后自动继续拉起安装器
        if (::updateManager.isInitialized && pendingInstallAfterPermission) {
            val file = downloadedApkFile
            if (file != null && file.exists() && !updateManager.needsInstallPermission()) {
                pendingInstallAfterPermission = false
                gameSurfaceView.setUpdateState(
                    UpdateUiState(
                        phase = UpdatePhase.READY,
                        currentVersion = BuildConfig.VERSION_NAME,
                        release = currentUpdateRelease
                    )
                )
                if (!updateManager.installApk(file)) {
                    gameSurfaceView.setUpdateState(
                        UpdateUiState(
                            phase = UpdatePhase.ERROR,
                            currentVersion = BuildConfig.VERSION_NAME,
                            release = currentUpdateRelease,
                            message = "无法调起系统安装器，请稍后重试",
                            canRetry = false
                        )
                    )
                }
            }
        }
        // 如果游戏还没开始，启动新游戏
        if (gameEngine.stateMachine.phase == GamePhase.DEALING
            && gameEngine.players[0].handCards.isEmpty()) {
            gameEngine.startNewGame()
        }
        updateJoinInputOverlay()
    }

    // ===== GameEngineCallback 实现 =====

    override fun onDealingComplete() {
        runOnUiThread {
            if (onlineController.role == OnlineController.Role.HOST) {
                onlineRoundId++
                onlineRoundActive = true
                onlineHostLastWinner = -1
                onlineHostLastLandlordWin = false
                onlineController.hostBroadcastGameEvent(GameSync.buildGameStart(gameEngine, onlineRoundId))
            }
            // 启动 3 秒手牌逐张滑入动画；动画结束后决定首位叫分玩家，先用与「xx成为地主」
            // 相同的中央提示框展示「xx开始叫地主」，保持 1s 关闭后再正式进入叫分流程。
            gameSurfaceView.startHandReveal {
                val firstBidder = gameEngine.prepareFirstBidder()
                val firstName = gameEngine.players[firstBidder].name
                gameSurfaceView.showCenterPopup("${firstName}开始叫地主", 1000L) {
                    afterFirstBidderPopup(firstBidder)
                }
            }
        }
    }

    /** 叫分节奏控制（引擎侧实现，UI 仅被动展示快照）：轮到电脑A/B 时**不显示「思考中」**——
     *  引擎经极短反应间隔立即公布该电脑的叫分结果（显示在其牌背下方），**保留展示 1.5s** 后
     *  再进入下一位叫分；所有人叫完 → 中央弹窗「xx成为地主」保持 1.5s
     *  → 关闭后清除所有叫分结果 → 进入正常出牌阶段。 */

    override fun onBiddingStart(playerIndex: Int) {
        runOnUiThread {
            // 发布快照：current 指向即将行动的玩家；因其「已行动」标记为 false 且 UI 不再绘制
            // 「思考中」提示（见 GameSurfaceView.drawAiBidTip），屏幕上只保留各人已公布的叫分结果。
            publishBidDisplay()
        }
    }

    override fun onPlayerBid(playerIndex: Int, score: Int) {
        runOnUiThread {
            if (onlineController.role == OnlineController.Role.HOST) {
                onlineController.hostBroadcastGameEvent(JSONObject().apply {
                    put("t", "bid")
                    put("seat", playerIndex)
                    put("score", score)
                })
            }
            // 某玩家叫分完毕：立即刷新展示——该电脑下方显示其叫分结果（叫X分/不叫），
            // 并保持到引擎暂停期结束、下一位行动为止
            publishBidDisplay()
        }
    }

    /** 汇总当前叫分进度并发布到 GameSurfaceView（在两台电脑玩家下方显示各自的叫分情况）。
     *  已行动玩家取 Player.bidScore（引擎写入的有效叫分，0=不叫）；
     *  是否"已行动"由状态机直接判定：叫分顺序为 firstBidderIndex → +1 → +2，
     *  前 bidRoundCount 位即已完成本轮叫分的玩家。 */
    private fun publishBidDisplay() {
        // 叫分展示已改为「引擎状态纯函数」：状态变化只需触发一次重绘，绘制时直接读引擎。
        gameSurfaceView.updateBidDisplay()
    }


    override fun onBiddingComplete(landlordIndex: Int, bottomCards: List<Card>) {
        runOnUiThread {
            if (onlineController.role == OnlineController.Role.HOST) {
                onlineController.hostBroadcastGameEvent(JSONObject().apply {
                    put("t", "landlord")
                    put("seat", landlordIndex)
                    put("bottom", GameSync.encodeCards(bottomCards))
                    put("score", gameEngine.stateMachine.currentBidScore)
                })
            }
            if (onlineController.role == OnlineController.Role.CLIENT && clientFlushingEvents) {
                // 追赶回放：主机可能已继续发出 playing，跳过 1.5s 弹窗避免遮挡后续出牌事件
                return@runOnUiThread
            }
            // 所有人叫分完成：屏幕中央弹出「xx成为地主」，保持 1.5s；
            // 弹窗关闭回调中清除所有电脑的叫分结果，然后引擎正式进入正常出牌阶段。
            val landlordName = gameEngine.players[landlordIndex].name
            gameSurfaceView.showLandlordPopup(landlordName) {
                // 弹窗已关闭：阶段即将切到 PLAYING，叫分展示由绘制逻辑按阶段自动清除；
                // 直接进入出牌阶段（触发逐帧重绘，清屏立即生效）。
                gameEngine.proceedAfterLandlordPopup()
            }
        }
    }

    override fun onBiddingProceed(landlordIndex: Int) {
        runOnUiThread {
            if (onlineController.role == OnlineController.Role.HOST) {
                onlineController.hostBroadcastGameEvent(JSONObject().apply {
                    put("t", "playing")
                    put("seat", landlordIndex)
                })
            }
            // 已进入出牌阶段：底牌在顶部中央翻面展示（drawBottomCards），刷新画面即可
            gameSurfaceView.refresh()
        }
    }

    override fun onPlayerTurn(playerIndex: Int) {
        runOnUiThread {
            gameSurfaceView.refresh()
        }
    }

    override fun onPlayerPlay(playerIndex: Int, cards: List<Card>, group: CardGroup) {
        runOnUiThread {
            if (onlineController.role == OnlineController.Role.HOST) {
                onlineController.hostBroadcastGameEvent(JSONObject().apply {
                    put("t", "play")
                    put("seat", playerIndex)
                    put("cards", GameSync.encodeCards(cards))
                })
            }
            // 直接展示本手出牌：setTablePlayedCards 内部会捕获桌上正在展示的上一手牌作为退场动画，
            // 故此处不再预先 clearAllPlayedCards（否则退场动画失效）；结算时不清空，最后一手牌留在桌上
            gameSurfaceView.setTablePlayedCards(playerIndex, cards)
            // 炸弹/火箭用爆炸轰鸣音效，普通牌型用甩牌声
            gameSurfaceView.playCardSound(
                isBomb = group.type == CardType.BOMB || group.type == CardType.ROCKET)

            val isLastCard = gameEngine.players[playerIndex].handCards.size == 1
            val isBig = group.type == CardType.BOMB || group.type == CardType.ROCKET || cards.size >= 8
            // 大出牌：炸弹 / 火箭 / 一次出牌≥8张，加 1.5 秒长振动（与最后一张提醒互斥，避免振动互相覆盖）
            if (isBig && !isLastCard) {
                gameSurfaceView.playBigVibration()
            }
            // 任意玩家剩最后一张牌：特殊提醒音效 + 三段脉冲振动
            if (isLastCard) {
                gameSurfaceView.playLastCardAlert()
                gameSurfaceView.playLastCardVibration()
            }
            gameSurfaceView.refresh()
        }
    }

    override fun onPlayerPass(playerIndex: Int) {
        runOnUiThread {
            if (onlineController.role == OnlineController.Role.HOST) {
                onlineController.hostBroadcastGameEvent(JSONObject().apply {
                    put("t", "pass")
                    put("seat", playerIndex)
                })
            }
            // 在该玩家头像区展示「不出」气泡动画（不自动消退，由他人出牌/清桌时移除），
            // 原独立消息提示框不再重复显示
            gameSurfaceView.registerPassBubble(playerIndex)
            gameSurfaceView.refresh()
        }
    }

    override fun onGameOver(winnerIndex: Int, isLandlordWin: Boolean) {
        runOnUiThread {
            val online = gameEngine.onlineRole != OnlineRole.NONE || onlineInGame
            if (online && onlineController.role == OnlineController.Role.HOST) {
                onlineHostLastWinner = winnerIndex
                onlineHostLastLandlordWin = isLandlordWin
                val hands = JSONObject()
                for (i in 0..2) {
                    hands.put(i.toString(), GameSync.encodeCards(gameEngine.players[i].handCards.toList()))
                }
                onlineController.hostBroadcastGameEvent(JSONObject().apply {
                    put("t", "gameover")
                    put("roundId", onlineRoundId)
                    put("winner", winnerIndex)
                    put("landlordWin", isLandlordWin)
                    put("hands", hands)
                })
            }
            if (online && onlineController.role == OnlineController.Role.CLIENT) {
                // 同一局号已由结算快照记过账（或结算事件先到）：不重复累计统计与横幅
                val roundId = clientRoundId
                if (roundId > 0 && clientSettledRoundId == roundId) return@runOnUiThread
                if (roundId > 0) clientSettledRoundId = roundId
            }
            if (online && onlineController.role == OnlineController.Role.HOST) {
                // 本局结束回到可调整座位状态（可重开或允许新玩家入座），离线/已离开的座位释放为 AI
                onlineController.hostMarkStarted(false)
            }
            val isHumanLandlord = gameEngine.stateMachine.landlordIndex == 0
            val isHumanWin = isHumanLandlord == isLandlordWin

            // 计算本局得分
            val baseScore = gameEngine.stateMachine.currentBidScore
            val bombCount = gameEngine.stateMachine.bombCount
            // 倍数 = 2^bombCount（用位运算，避免 Math.pow 浮点误差与 Int 溢出）
            var multiplier = 1L shl bombCount
            // 春天：地主获胜且农民全程未出过牌；反春天：农民获胜且地主只出过首手
            val isSpring = if (isLandlordWin) {
                gameEngine.stateMachine.farmerPlayCount == 0
            } else {
                gameEngine.stateMachine.landlordPlayCount == 1
            }
            if (isSpring) multiplier *= 2

            // 农民视角单份分数 = 底分 × 倍数
            val unitScore = baseScore * multiplier
            // 标准斗地主中地主输赢为农民的 2 倍；本项目以人类视角单人记账，故人类是地主时翻倍
            val humanGain = if (isHumanLandlord) unitScore * 2 else unitScore
            val springTag = if (isSpring) "（春天×2）" else ""

            // 按本局模式归入对应统计（联机独立统计）
            val mode = gameEngine.aiDifficulty
            val st = if (online) onlineStats else stats[mode]!!

            if (isHumanWin) {
                st.score += humanGain.toInt()
                gameSurfaceView.playWinSound()
            } else {
                st.score -= humanGain.toInt()
                gameSurfaceView.playLoseSound()
            }
            // 结算横幅：记录胜负与本局积分信息（原独立消息提示框内容并入横幅展示），触发滑入动画
            val multiplierText = "×$multiplier$springTag"
            gameSurfaceView.showSettlement(isHumanWin,
                scoreDelta = if (isHumanWin) humanGain.toInt() else -humanGain.toInt(),
                multiplierText = multiplierText)

            // 统计该模式的游戏局数与胜场（总桶）
            st.games++
            if (isHumanWin) st.wins++
            // 分角色统计：玩家当地主 / 当农民时的局数与胜场（子桶自升级后起累计）
            if (isHumanLandlord) {
                st.landlordGames++
                if (isHumanWin) st.landlordWins++
            } else {
                st.farmerGames++
                if (isHumanWin) st.farmerWins++
            }
            if (online) {
                applyOnlineStatsToUi()
            } else {
                gameSurfaceView.setModeStats(mode, st.score, st.games, st.wins, st.landlordGames, st.landlordWins, st.farmerGames, st.farmerWins)
                gameSurfaceView.setDisplayMode(mode)
            }
            gameSurfaceView.refresh()
            saveStats()
        }
    }

    /** 轻量系统提示（替代原游戏内消息提示条：仅用于备份导入/导出等操作反馈） */
    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        super.onPause()
        // 兜底保存：应用退到后台时持久化积分与胜率，避免异常退出丢数据
        saveStats()
        saveMasterStrategy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::gameSurfaceView.isInitialized && gameSurfaceView.isOnlineScreenActive()) {
            // 联机对局进行中，全面屏侧滑/系统返回手势极易误触：
            // 直接退出会掉线并解散/离开房间，这里拦截并提示改用房间内的退出入口；
            // 对局已结束（结算展示）以及大厅/等待界面仍允许返回退出。
            val phase = gameEngine.stateMachine.phase
            val roundActive = onlineInGame && phase != GamePhase.MENU &&
                phase != GamePhase.GAME_OVER && phase != GamePhase.SETTLING
            if (roundActive) {
                toast("对局进行中，左滑/返回不会退出房间")
                return
            }
            // 联机界面/大厅按系统返回：优雅退出联机（关闭房间/离开房间）并回到主界面
            exitOnline()
            gameSurfaceView.exitOnlineToMenu()
            maybeShowPendingUpdate()
            return
        }
        // 更新弹窗显示期间按系统返回：关闭弹窗（下载中则取消下载），避免误退出应用
        val updatePhase = if (::gameSurfaceView.isInitialized) {
            gameSurfaceView.updateDialogPhase()
        } else null
        if (updatePhase != null) {
            when (updatePhase) {
                UpdatePhase.CHECKING -> {
                    cancelUpdateCheck()
                }
                UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING -> {
                    updateDownloadSeq++
                    backgroundDownloadRelease = null
                    updateManager.cancelDownload()
                    pendingInstallAfterPermission = false
                    gameSurfaceView.setUpdateState(null)
                }
                else -> {
                    pendingInstallAfterPermission = false
                    gameSurfaceView.setUpdateState(null)
                }
            }
            if (readyPromptPending && gameSurfaceView.updateDialogPhase() == null) {
                maybeShowPendingUpdate()
            }
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        if (::onlineController.isInitialized) onlineController.shutdown()
        if (::updateManager.isInitialized) updateManager.shutdown()
        super.onDestroy()
    }

    override fun onRequestRefresh() {
        runOnUiThread {
            gameSurfaceView.refresh()
        }
    }
}
