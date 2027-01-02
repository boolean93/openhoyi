package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full-screen bar tasting board ("今日豆单" · v8 Framed Dual-Tone Ceramic Mesh Tasting Deck).
 * Displays only customer-facing tasting information: zero stock meters, zero gram/cup counts,
 * zero grind/dose/curve/price fields, zero raw remark dumps, and zero empty placeholders.
 */
class TodayBeanMenuActivity : ThemedActivity() {
    private val app get() = application as MobileApplication
    private val style by lazy { TaskProductVisualStyle(this) }
    private val menuPrefs by lazy { TodayMenuPreferences.create(this) }
    private val dark: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val handler = Handler(Looper.getMainLooper())
    private val wakeupGuard = TodayMenuExtractionWakeupGuard()

    private var wallpaperActive = false
    private var catalog = TodayBeanMenuCatalog(emptyList(), emptyList(), emptyList())
    private var manageBalanceByBatchId: Map<String, Long> = emptyMap()
    private var visiblePaletteMap: Map<String, Int> = emptyMap()
    private var resumed = false
    private var service: MobileService? = null
    private var burnInStep = 0

    private lateinit var rootFrame: FrameLayout
    private lateinit var wallpaperScrimView: View
    private lateinit var rootContainer: LinearLayout
    private lateinit var topChrome: LinearLayout
    private lateinit var signatureView: TextView
    private lateinit var countView: TextView
    private lateinit var preheatChip: StudioPreheatChipView
    private lateinit var deckHost: FrameLayout

    private var activeDetailDialog: AlertDialog? = null
    private var activeManageDialog: AlertDialog? = null
    private var pendingDetailBatchId: String? = null
    private var pendingManageOpen = false

    private val brewFromMenuLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val action = TodayBeanMenuLogic.resolveBrewReturnAction(
            resultCode = result.resultCode,
            okResultCode = RESULT_OK,
            returnedCurveId = result.data?.getStringExtra(BeanPreparationActivity.RESULT_START_CURVE_ID),
        )
        if (action is TodayBeanMenuLogic.BrewReturnAction.OpenExtraction) {
            openLiveExtractionInMain(action.curveId)
            finish()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!serviceBinding.bound) return
            service = (binder as? MobileService.LocalBinder)?.service
            checkExtractionWakeup()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }

        override fun onBindingDied(name: ComponentName) {
            serviceBinding.release()
        }

        override fun onNullBinding(name: ComponentName) {
            serviceBinding.release()
        }
    }

    private val serviceBinding: VisibleServiceBinding by lazy {
        VisibleServiceBinding(
            app.serviceAvailability,
            bind = { create ->
                val accepted = bindService(
                    Intent(this, MobileService::class.java),
                    serviceConnection,
                    if (create) BIND_AUTO_CREATE else 0,
                )
                if (!accepted) unbindService(serviceConnection)
                accepted
            },
            unbind = { unbindService(serviceConnection) },
            onReleased = { service = null },
            onAvailable = { checkExtractionWakeup() },
        )
    }

    private val wakeupPoller = object : Runnable {
        override fun run() {
            if (!resumed) return
            checkExtractionWakeup()
            handler.postDelayed(this, WAKEUP_POLL_MS)
        }
    }

    private val burnInTick = object : Runnable {
        override fun run() {
            if (!resumed || !::deckHost.isInitialized) return
            burnInStep++
            val (dxDp, dyDp) = TodayMenuBurnInShift.offsetDp(burnInStep)
            val density = resources.displayMetrics.density
            deckHost.animate()
                .translationX(dxDp * density)
                .translationY(dyDp * density)
                .setDuration(TodayMenuBurnInShift.ANIMATION_DURATION_MS)
                .start()
            handler.postDelayed(this, TodayMenuBurnInShift.STEP_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pendingDetailBatchId = savedInstanceState?.getString(STATE_DETAIL_BATCH_ID)
        pendingManageOpen = savedInstanceState?.getBoolean(STATE_MANAGE_OPEN) ?: false
        buildShell()
        applyImmersiveSystemBars()
        reloadAndRender()
    }

    override fun onStart() {
        super.onStart()
        serviceBinding.start()
        serviceBinding.bindExisting()
    }

    override fun onStop() {
        serviceBinding.stop()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        applyImmersiveSystemBars()
        reloadAndRender()
        wakeupGuard.reset()
        handler.removeCallbacks(wakeupPoller)
        handler.post(wakeupPoller)
        scheduleBurnInProtection()
        pendingDetailBatchId?.let { batchId ->
            pendingDetailBatchId = null
            catalog.visibleItems.firstOrNull { it.batchId == batchId }?.let { item ->
                val idx = catalog.visibleItems.indexOf(item)
                val palIdx = visiblePaletteMap[item.batchId] ?: (idx % DeckPaletteAssigner.PALETTE_COUNT)
                showBeanDetailDialog(item, idx + 1, palIdx)
            }
        }
        if (pendingManageOpen) {
            pendingManageOpen = false
            showManageDialog()
        }
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(wakeupPoller)
        cancelBurnInProtection()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(wakeupPoller)
        cancelBurnInProtection()
        dismissDialogs()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_DETAIL_BATCH_ID, pendingDetailBatchId)
        outState.putBoolean(STATE_MANAGE_OPEN, activeManageDialog?.isShowing == true)
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveSystemBars()
    }

    private fun applyImmersiveSystemBars(targetWindow: Window = window) {
        WindowCompat.setDecorFitsSystemWindows(targetWindow, false)
        @Suppress("DEPRECATION")
        run {
            targetWindow.statusBarColor = Color.TRANSPARENT
            targetWindow.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= 29) {
            targetWindow.isStatusBarContrastEnforced = false
            targetWindow.isNavigationBarContrastEnforced = false
        }
        val controller = WindowInsetsControllerCompat(targetWindow, targetWindow.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
    }

    private fun scheduleBurnInProtection() {
        cancelBurnInProtection()
        burnInStep = 0
        handler.postDelayed(burnInTick, TodayMenuBurnInShift.INITIAL_DELAY_MS)
    }

    private fun cancelBurnInProtection() {
        handler.removeCallbacks(burnInTick)
        if (::deckHost.isInitialized) {
            deckHost.animate().cancel()
            deckHost.translationX = 0f
            deckHost.translationY = 0f
        }
    }

    private fun checkExtractionWakeup() {
        if (!resumed || isFinishing || isDestroyed) return
        val owner = service
        if (::preheatChip.isInitialized) preheatChip.present(owner)
        if (owner == null) return
        val shotActive = ShotGate.active(owner.shotState)
        val manualActive = owner.manualShotActive
        val manualGateActive = app.manualShotPresentation.activeId != null
        val action = wakeupGuard.observe(
            shotActive = shotActive,
            manualShotActive = manualActive,
            manualGateActive = manualGateActive,
        )
        if (action == TodayMenuExtractionWakeupGuard.Action.OPEN_MAIN_EXTRACTION) {
            dismissDialogs()
            openLiveExtractionInMain(curveId = null)
        }
    }

    private fun openLiveExtractionInMain(curveId: String?) {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_EXTRACTION, true)
        if (!curveId.isNullOrBlank()) {
            intent.putExtra(MainActivity.EXTRA_OPEN_CURVE_ID, curveId)
        }
        startActivity(intent)
    }

    private fun openBeansInMain() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_INITIAL_DESTINATION, TaskDestination.BEANS.name)
        startActivity(intent)
        finish()
    }

    private fun dismissDialogs() {
        if (::preheatChip.isInitialized) preheatChip.dismissPopover()
        activeDetailDialog?.dismiss()
        activeDetailDialog = null
        activeManageDialog?.dismiss()
        activeManageDialog = null
    }

    private data class DeckPalette(
        val pageCanvas: Int,
        val cardSurface: Int,
        val cardBorder: Int,
        val ink: Int,
        val eyebrow: Int,
        val muted: Int,
        val subtle: Int,
        val pillBg: Int,
        val pillBorder: Int,
        val pillFg: Int,
        val quietPillBorder: Int,
        val quietPillFg: Int,
        val plaqueBg: Int,
        val plaqueBorder: Int,
        val plaqueLine1: Int,
        val plaqueLine2: Int,
        val primaryBg: Int,
        val primaryFg: Int,
        val coverInk: Int,
        val coverDotDimAlpha: Int,
        val slotChipBg: Int,
        val slotChipFg: Int,
        val styleBadgeBg: Int,
        val styleBadgeBorder: Int,
        val styleBadgeFg: Int,
        val phasePillBg: Int,
        val phasePillFg: Int,
        val lastCupBg: Int,
        val lastCupFg: Int,
        val modalSurface: Int,
        val modalBorder: Int,
        val sensoryBg: Int,
        val sensoryBorder: Int,
        val sensoryFg: Int,
    )

    private fun resolvePalette(): DeckPalette {
        val darkMode = dark
        val studio = style.studio
        val pageCanvas = if (studio) {
            if (darkMode) Color.BLACK else 0xFFF1F0EC.toInt()
        } else {
            style.page
        }
        val cardSurface = when {
            darkMode && wallpaperActive -> 0xF0151518.toInt() // 94% #151518
            darkMode -> if (studio) 0xFF151518.toInt() else style.surface
            wallpaperActive -> 0xEBFFFFFF.toInt() // 92% #FFFFFF
            else -> Color.WHITE
        }
        val cardBorder = when {
            darkMode && wallpaperActive -> 0x1CFFFFFF // rgba(255,255,255,0.11)
            darkMode -> if (studio) 0xFF27272C.toInt() else style.border
            wallpaperActive -> 0xB8FFFFFF.toInt()
            else -> if (studio) 0xFFE5E4DF.toInt() else style.border
        }
        val modalSurface = when {
            darkMode -> 0xFF161619.toInt()
            wallpaperActive -> 0xF5FFFFFF.toInt()
            else -> Color.WHITE
        }
        val modalBorder = if (darkMode) 0x1FFFFFFF else 0xFFE5E4DF.toInt()
        return DeckPalette(
            pageCanvas = pageCanvas,
            cardSurface = cardSurface,
            cardBorder = cardBorder,
            ink = if (darkMode) Color.WHITE else 0xFF0D0D0F.toInt(),
            eyebrow = if (darkMode) 0xFF84848E.toInt() else 0xFF8A8A92.toInt(),
            muted = if (darkMode) 0xFFB0B0B8.toInt() else 0xFF4A4A52.toInt(),
            subtle = if (darkMode) 0xFF7C7C86.toInt() else 0xFF8E8E96.toInt(),
            pillBg = if (darkMode) 0x14FFFFFF else 0xFFF3F2EE.toInt(),
            pillBorder = if (darkMode) 0x1CFFFFFF else 0xFFE3E2DB.toInt(),
            pillFg = if (darkMode) 0xFFEAEAEF.toInt() else 0xFF222226.toInt(),
            quietPillBorder = if (darkMode) 0x33FFFFFF else 0xFFCECDC5.toInt(),
            quietPillFg = if (darkMode) 0xFFA1A1AA.toInt() else 0xFF52525B.toInt(),
            plaqueBg = if (darkMode) 0x0AFFFFFF else 0xFFF8F7F4.toInt(),
            plaqueBorder = if (darkMode) 0x12FFFFFF else 0xFFEFEFEA.toInt(),
            plaqueLine1 = if (darkMode) 0xFFB0B0B8.toInt() else 0xFF4A4A52.toInt(),
            plaqueLine2 = if (darkMode) 0xFF7C7C86.toInt() else 0xFF8E8E96.toInt(),
            primaryBg = if (darkMode) Color.WHITE else 0xFF111113.toInt(),
            primaryFg = if (darkMode) 0xFF0D0D0F.toInt() else Color.WHITE,
            coverInk = if (darkMode) 0xFFF5F5F3.toInt() else 0xFF111113.toInt(),
            coverDotDimAlpha = if (darkMode) 36 else 31,
            slotChipBg = if (darkMode) 0x42000000 else 0x85FFFFFF.toInt(),
            slotChipFg = if (darkMode) 0xC7F5F5F3.toInt() else 0xB8111113.toInt(),
            styleBadgeBg = if (darkMode) 0x5C000000 else 0xD1FFFFFF.toInt(),
            styleBadgeBorder = if (darkMode) 0x1FFFFFFF else Color.TRANSPARENT,
            styleBadgeFg = if (darkMode) 0xF0F5F5F3.toInt() else 0xFF1F1F23.toInt(),
            phasePillBg = if (darkMode) 0x47000000 else 0x8AFFFFFF.toInt(),
            phasePillFg = if (darkMode) 0xD6F5F5F3.toInt() else 0xC7111113.toInt(),
            lastCupBg = if (darkMode) Color.WHITE else 0xFF111113.toInt(),
            lastCupFg = if (darkMode) 0xFF0D0D0F.toInt() else Color.WHITE,
            modalSurface = modalSurface,
            modalBorder = modalBorder,
            sensoryBg = if (darkMode) 0x0FFFFFFF else 0xFFF6F5F1.toInt(),
            sensoryBorder = if (darkMode) 0x1AFFFFFF else 0xFFE6E5DE.toInt(),
            sensoryFg = if (darkMode) 0xFFD4D4D8.toInt() else 0xFF3F3F46.toInt(),
        )
    }

    private fun buildShell() {
        val palette = resolvePalette()
        val isPhone = resources.configuration.screenWidthDp <= TodayBeanMenuLayoutPolicy.PHONE_MAX_WIDTH_DP
        val sidePad = style.dp(if (isPhone) 16 else 24)

        rootFrame = FrameLayout(this).apply {
            tag = "today-menu/root"
            setBackgroundColor(palette.pageCanvas)
        }
        installPageBackdrop(rootFrame, palette.pageCanvas)

        wallpaperScrimView = View(this).apply {
            tag = "today-menu/wallpaper-scrim"
            visibility = View.GONE
            keepOwnBackdropTreatment()
            background = WallpaperScrimDrawable(dark)
        }
        rootFrame.addView(wallpaperScrimView, FrameLayout.LayoutParams(-1, -1))

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnApplyWindowInsetsListener { view, insets ->
                val cutout = WindowInsetsCompat.toWindowInsetsCompat(insets, view)
                    .getInsets(WindowInsetsCompat.Type.displayCutout())
                if (view.paddingLeft != cutout.left || view.paddingTop != cutout.top ||
                    view.paddingRight != cutout.right || view.paddingBottom != cutout.bottom
                ) {
                    view.setPadding(cutout.left, cutout.top, cutout.right, cutout.bottom)
                }
                insets
            }
        }

        topChrome = LinearLayout(this).apply {
            tag = "today-menu/top-chrome"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            setPadding(sidePad, style.dp(6), sidePad - style.dp(10), style.dp(2))
            keepOwnBackdropTreatment()
        }

        val leftGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        signatureView = styledText(
            text = menuPrefs.barSignature(),
            sizeSp = 13f,
            weight = 700,
            color = palette.ink,
            tag = "today-menu/signature",
        ).apply {
            letterSpacing = 0.11f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(wallpaperTint(palette.ink, 108))
            }
        }
        countView = styledText(
            text = "",
            sizeSp = 11.5f,
            weight = 400,
            color = wallpaperTint(palette.ink, 144),
            tag = "today-menu/count",
        ).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        leftGroup.addView(signatureView, LinearLayout.LayoutParams(-2, -2))
        leftGroup.addView(dot, LinearLayout.LayoutParams(style.dp(4), style.dp(4)).apply {
            marginStart = style.dp(8)
            marginEnd = style.dp(8)
        })
        leftGroup.addView(countView, LinearLayout.LayoutParams(0, -2, 1f))
        topChrome.addView(leftGroup, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginEnd = style.dp(8)
        })

        val manageBtn = topChromeAction(
            label = getString(R.string.today_menu_manage),
            tag = "today-menu/manage",
            palette = palette,
        ) { showManageDialog() }
        val exitBtn = topChromeAction(
            label = getString(R.string.today_menu_exit),
            tag = "today-menu/exit",
            palette = palette,
        ) { finish() }
        preheatChip = StudioPreheatChipView(this)
        topChrome.addView(preheatChip, LinearLayout.LayoutParams(-2, -2).apply {
            marginEnd = style.dp(4)
        })
        topChrome.addView(manageBtn, LinearLayout.LayoutParams(-2, style.dp(48)))
        topChrome.addView(exitBtn, LinearLayout.LayoutParams(-2, style.dp(48)).apply {
            marginStart = style.dp(2)
        })

        rootContainer.addView(topChrome, LinearLayout.LayoutParams(-1, -2))

        deckHost = FrameLayout(this).apply {
            tag = "today-menu/deck"
            clipChildren = false
            clipToPadding = false
            setPadding(0, style.dp(6), 0, style.dp(16))
        }
        rootContainer.addView(deckHost, LinearLayout.LayoutParams(-1, 0, 1f))
        rootFrame.addView(rootContainer, FrameLayout.LayoutParams(-1, -1))

        rootFrame.observeActiveWallpaper(app.pageBackgrounds) { active ->
            if (wallpaperActive != active) {
                wallpaperActive = active
                refreshWallpaperChromeStyle()
                renderDeck()
            }
        }

        setContentView(rootFrame)
        refreshWallpaperChromeStyle()
    }

    private fun topChromeAction(
        label: String,
        tag: String,
        palette: DeckPalette,
        onClick: () -> Unit,
    ): TextView = styledText(
        text = label,
        sizeSp = 12f,
        weight = 500,
        color = palette.ink,
        tag = tag,
    ).apply {
        alpha = 0.58f
        gravity = Gravity.CENTER
        minWidth = style.dp(48)
        minHeight = style.dp(48)
        setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
        isClickable = true
        isFocusable = true
        contentDescription = label
        background = RippleDrawable(
            ColorStateList.valueOf(wallpaperTint(palette.ink, 36)),
            null,
            GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = style.dp(999).toFloat()
            },
        )
        setOnClickListener { onClick() }
    }

    private fun refreshWallpaperChromeStyle() {
        val palette = resolvePalette()
        signatureView.setTextColor(palette.ink)
        countView.setTextColor(wallpaperTint(palette.ink, if (wallpaperActive) 172 else 144))
        wallpaperScrimView.visibility = if (wallpaperActive) View.VISIBLE else View.GONE
        if (wallpaperActive) {
            wallpaperScrimView.background = WallpaperScrimDrawable(dark)
        }
    }

    private fun reloadAndRender() {
        val inventory = app.beanInventoryResult.getOrNull()
        val batches = inventory?.batches().orEmpty().filterNot { app.isBatchDeleted(it.batch.id) }
        val journalEntries = app.journalResult.getOrNull()?.entries().orEmpty()
        val sequenceCurveIds = runCatching {
            app.curves.items.filter { it.sequenceDocument != null }.mapTo(mutableSetOf()) { it.id }
        }.getOrDefault(emptySet())
        manageBalanceByBatchId = batches.associate { it.batch.id to it.balanceMg }
        val sources = batches.map { balance ->
            val beanId = balance.batch.bean.id
            val beanMeta = app.beanMetadataFor(beanId)
            val resolvedCurveId = app.resolvedDefaultCurveIdForBean(beanId, journalEntries)
            val grindSummary = BeanGrindRecommendation.recommend(
                beanId = beanId,
                brewStyleCode = beanMeta.brewStyle,
                defaultCurveId = resolvedCurveId ?: beanMeta.defaultCurveId,
                entries = journalEntries,
                metadataLastGrind = beanMeta.lastGrind,
                curveDirectionResolver = { curveId ->
                    BeanGrindRecommendation.defaultCurveDirection(curveId, sequenceCurveIds)
                },
            )
            TodayBeanMenuLogic.BatchSource(
                balance = balance,
                beanMeta = beanMeta,
                batchMeta = app.beanBatchMetadataFor(balance.batch.id),
                resolvedDefaultCurveId = resolvedCurveId,
                grindRecommendation = grindSummary.recommendation,
                latestNextAdjustment = grindSummary.latestNextAdjustment,
            )
        }
        catalog = TodayBeanMenuLogic.buildCatalog(
            sources = sources,
            hiddenBatchIds = menuPrefs.hiddenBatchIds(),
            shownHoldBatchIds = menuPrefs.shownHoldBatchIds(),
        )
        val assigned = DeckPaletteAssigner.assign(catalog.visibleItems.size)
        visiblePaletteMap = catalog.visibleItems.mapIndexed { idx, item ->
            item.batchId to assigned[idx]
        }.toMap()

        signatureView.text = menuPrefs.barSignature()
        val count = catalog.visibleItems.size
        countView.text = if (count > 0) {
            getString(R.string.today_menu_on_shelf_count, count)
        } else {
            getString(R.string.today_menu_empty_count)
        }
        renderDeck()
    }

    private fun renderDeck() {
        deckHost.removeAllViews()
        val palette = resolvePalette()
        val widthDp = resources.configuration.screenWidthDp
        val fontScale = resources.configuration.fontScale
        val items = catalog.visibleItems
        val spec = TodayBeanMenuLayoutPolicy.resolve(widthDp, items.size, fontScale)

        when (spec.mode) {
            TodayBeanMenuLayoutPolicy.Mode.EMPTY -> renderEmptyState(palette, spec)
            TodayBeanMenuLayoutPolicy.Mode.PHONE_VERTICAL -> renderPhoneList(items, palette, spec)
            TodayBeanMenuLayoutPolicy.Mode.TABLET_CENTERED_1,
            TodayBeanMenuLayoutPolicy.Mode.TABLET_PAIR_2,
            TodayBeanMenuLayoutPolicy.Mode.TABLET_TRIPLE_3,
            TodayBeanMenuLayoutPolicy.Mode.TABLET_QUAD_4 -> renderTabletFixedDeck(items, palette, spec)
            TodayBeanMenuLayoutPolicy.Mode.TABLET_CAROUSEL -> renderTabletCarousel(items, palette, spec)
        }
    }

    private fun renderEmptyState(palette: DeckPalette, spec: TodayBeanMenuLayoutPolicy.Spec) {
        val container = LinearLayout(this).apply {
            tag = "today-menu/empty"
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(style.dp(24), style.dp(24), style.dp(24), style.dp(24))
            keepOwnBackdropTreatment()
        }
        val dots = StudioDotMatrixView(
            this,
            dotPitchSp = spec.dotPitchSp,
            dotColor = palette.ink,
            alignStart = false,
            dimAlpha = palette.coverDotDimAlpha,
        ).apply {
            value = "00"
            tag = "today-menu/empty-dot-matrix"
        }
        container.addView(dots, LinearLayout.LayoutParams(-2, -2))
        container.addView(
            styledText(getString(R.string.today_menu_empty_title), 18f, 700, palette.ink).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(14) },
        )
        container.addView(
            styledText(getString(R.string.today_menu_empty_subtitle), 13f, 400, palette.muted).apply {
                gravity = Gravity.CENTER
                maxWidth = style.dp(360)
            },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(8) },
        )

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val hasHiddenEligible = catalog.eligibleItems.isNotEmpty() || catalog.holdItems.isNotEmpty()
        if (hasHiddenEligible) {
            buttonRow.addView(
                capsuleButton(
                    label = getString(R.string.today_menu_empty_manage_action),
                    primary = true,
                    palette = palette,
                    tag = "today-menu/empty-action",
                ) { showManageDialog() },
                LinearLayout.LayoutParams(-2, style.dp(48)),
            )
            buttonRow.addView(
                capsuleButton(
                    label = getString(R.string.today_menu_empty_return_beans),
                    primary = false,
                    palette = palette,
                    tag = "today-menu/empty-return-beans",
                ) { openBeansInMain() },
                LinearLayout.LayoutParams(-2, style.dp(48)).apply { marginStart = style.dp(10) },
            )
        } else {
            buttonRow.addView(
                capsuleButton(
                    label = getString(R.string.today_menu_empty_return_beans),
                    primary = true,
                    palette = palette,
                    tag = "today-menu/empty-action",
                ) { openBeansInMain() },
                LinearLayout.LayoutParams(-2, style.dp(48)),
            )
        }
        container.addView(buttonRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(18) })
        deckHost.addView(container, FrameLayout.LayoutParams(-1, -1))
    }

    private fun renderPhoneList(
        items: List<TodayBeanMenuItem>,
        palette: DeckPalette,
        spec: TodayBeanMenuLayoutPolicy.Spec,
    ) {
        val sidePad = style.dp(16)
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setPadding(sidePad, 0, sidePad, 0)
            clipToPadding = false
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
        }
        val gapPx = style.dp(spec.gapDp)
        val showCardGrind = menuPrefs.showCardGrind()
        items.forEachIndexed { index, item ->
            val palIdx = visiblePaletteMap[item.batchId] ?: (index % DeckPaletteAssigner.PALETTE_COUNT)
            val card = buildPhoneCard(item, index + 1, palIdx, palette, spec.dotPitchSp, showCardGrind)
            column.addView(
                card,
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (index > 0) topMargin = gapPx
                },
            )
        }
        scroll.addView(column, FrameLayout.LayoutParams(-1, -2))
        deckHost.addView(scroll, FrameLayout.LayoutParams(-1, -1))
    }

    private fun renderTabletFixedDeck(
        items: List<TodayBeanMenuItem>,
        palette: DeckPalette,
        spec: TodayBeanMenuLayoutPolicy.Spec,
    ) {
        val sidePad = style.dp(24)
        val gapPx = style.dp(spec.gapDp)
        val row = object : LinearLayout(this) {
            init {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                isBaselineAligned = false
                setPadding(sidePad, 0, sidePad, 0)
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && availW > 0 && childCount > 0) {
                    val count = childCount
                    val totalGaps = gapPx * (count - 1)
                    val targetW = when (spec.mode) {
                        TodayBeanMenuLayoutPolicy.Mode.TABLET_CENTERED_1 -> {
                            val minW = style.dp(spec.cardMinWidthDp)
                            val maxW = style.dp(spec.cardMaxWidthDp)
                            availW.coerceIn(minOf(minW, availW), maxW)
                        }
                        TodayBeanMenuLayoutPolicy.Mode.TABLET_PAIR_2 -> {
                            val minW = style.dp(spec.cardMinWidthDp)
                            val maxW = style.dp(spec.cardMaxWidthDp)
                            val per = ((availW - totalGaps) / 2).coerceAtLeast(1)
                            per.coerceIn(minOf(minW, per), maxW)
                        }
                        TodayBeanMenuLayoutPolicy.Mode.TABLET_TRIPLE_3 -> {
                            val containerW = (availW * spec.maxContainerWidthFraction).roundToInt()
                            ((containerW - totalGaps) / 3).coerceAtLeast(1)
                        }
                        else -> ((availW - totalGaps) / count).coerceAtLeast(1)
                    }
                    for (i in 0 until count) {
                        val lp = getChildAt(i).layoutParams as LayoutParams
                        lp.width = targetW
                        lp.weight = 0f
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        val showCardGrind = menuPrefs.showCardGrind()
        val reserveGrindBaseline = showCardGrind && items.any { it.grindRecommendation != null }
        items.forEachIndexed { index, item ->
            val palIdx = visiblePaletteMap[item.batchId] ?: (index % DeckPaletteAssigner.PALETTE_COUNT)
            val card = buildTabletCard(item, index + 1, palIdx, palette, spec.dotPitchSp, showCardGrind, reserveGrindBaseline)
            row.addView(
                card,
                LinearLayout.LayoutParams(0, -1).apply {
                    if (index > 0) marginStart = gapPx
                },
            )
        }
        deckHost.addView(row, FrameLayout.LayoutParams(-1, -1))
    }

    private fun renderTabletCarousel(
        items: List<TodayBeanMenuItem>,
        palette: DeckPalette,
        spec: TodayBeanMenuLayoutPolicy.Spec,
    ) {
        val sidePad = style.dp(24)
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val gapPx = style.dp(spec.gapDp)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            clipChildren = false
            clipToPadding = false
        }
        val dotCount = ceil(items.size / maxOf(floor(spec.visibleCarouselCards).toInt(), 1).toDouble())
            .toInt()
            .coerceIn(2, 5)

        val horizontalScroll = object : HorizontalScrollView(this) {
            init {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                isFillViewport = false
                setPadding(sidePad, 0, sidePad, 0)
                clipToPadding = false
                clipChildren = false
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                if (availW > 0 && row.childCount > 0) {
                    val rawW = ((availW - gapPx * 3) / spec.visibleCarouselCards).roundToInt()
                    val cardW = rawW.coerceIn(style.dp(spec.cardMinWidthDp), style.dp(spec.cardMaxWidthDp))
                    for (i in 0 until row.childCount) {
                        val lp = row.getChildAt(i).layoutParams as LinearLayout.LayoutParams
                        if (lp.width != cardW) lp.width = cardW
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }

        val showCardGrind = menuPrefs.showCardGrind()
        val reserveGrindBaseline = showCardGrind && items.any { it.grindRecommendation != null }
        items.forEachIndexed { index, item ->
            val palIdx = visiblePaletteMap[item.batchId] ?: (index % DeckPaletteAssigner.PALETTE_COUNT)
            val card = buildTabletCard(item, index + 1, palIdx, palette, spec.dotPitchSp, showCardGrind, reserveGrindBaseline)
            row.addView(
                card,
                LinearLayout.LayoutParams(style.dp(260), -1).apply {
                    if (index > 0) marginStart = gapPx
                },
            )
        }
        horizontalScroll.addView(row, FrameLayout.LayoutParams(-2, -1))
        wrapper.addView(horizontalScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        if (spec.showCarouselHint) {
            val bottomBar = LinearLayout(this).apply {
                tag = "today-menu/bottom-rail"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(sidePad, 0, sidePad, 0)
                keepOwnBackdropTreatment()
            }
            val rail = TodayMenuProgressRailView(
                context = this,
                dotCount = dotCount,
                inkColor = palette.ink,
            ).apply {
                tag = "today-menu/progress-rail"
            }
            bottomBar.addView(rail, LinearLayout.LayoutParams(-2, -2))

            val caption = styledText(
                text = getString(R.string.today_menu_rail_caption),
                sizeSp = 10.5f,
                weight = 400,
                color = wallpaperTint(palette.ink, if (wallpaperActive) 142 else 112),
                tag = "today-menu/carousel-hint",
            ).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
            bottomBar.addView(caption, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = style.dp(10)
            })
            wrapper.addView(bottomBar, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = style.dp(14)
            })

            horizontalScroll.setOnScrollChangeListener { _, scrollX, _, _, _ ->
                val maxScroll = (row.width + horizontalScroll.paddingLeft + horizontalScroll.paddingRight - horizontalScroll.width)
                    .coerceAtLeast(1)
                val fraction = (scrollX.toFloat() / maxScroll).coerceIn(0f, 1f)
                val activeIdx = (fraction * (dotCount - 1)).roundToInt().coerceIn(0, dotCount - 1)
                rail.setActiveIndex(activeIdx)
            }
        }
        deckHost.addView(wrapper, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildTabletCard(
        item: TodayBeanMenuItem,
        displayIndex: Int,
        paletteIndex: Int,
        palette: DeckPalette,
        dotPitchSp: Float,
        showCardGrind: Boolean,
        reserveGrindBaseline: Boolean,
    ): View {
        val radiusPx = style.dp(20).toFloat()
        val coverRadiusPx = style.dp(13).toFloat()
        val glaze = DeckPaletteAssigner.glazeAt(paletteIndex, dark)
        val dotText = item.dotMatrixBadge(displayIndex)

        val card = LinearLayout(this).apply {
            tag = "today-menu/card/${item.batchId}"
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(style.dp(10), style.dp(10), style.dp(10), style.dp(10))
            elevation = if (!dark && !wallpaperActive) style.dp(2).toFloat() else 0f
            background = cardDrawable(palette.cardSurface, palette.cardBorder, radiusPx, palette.ink)
            clipToOutline = true
            outlineProvider = roundedOutline(radiusPx)
            keepOwnBackdropTreatment()
            contentDescription = buildCardAccessibilityDescription(item, dotText, showCardGrind)
            setOnClickListener { showBeanDetailDialog(item, displayIndex, paletteIndex) }
        }

        // Top Framed Dual-Tone Ceramic Cover (weight = 1f -> ~51% of full card height, 10dp mat frame)
        val cover = StudioCeramicCoverView(
            context = this,
            glaze = glaze,
            seedIndex = displayIndex - 1,
            dark = dark,
            cornerRadiusPx = coverRadiusPx,
            showInnerHighlight = true,
        ).apply {
            tag = "today-menu/card/${item.batchId}/cover"
            minimumHeight = style.dp(160)
            setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
        }
        val coverInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Cover Top Row: NO.01 frosted square chip + Brew style frosted capsule
        val coverTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val slotChip = styledText(
            text = item.slotNumberLabel(displayIndex),
            sizeSp = 10.5f,
            weight = 700,
            color = palette.slotChipFg,
            tag = "today-menu/card/${item.batchId}/slot",
        ).apply {
            fontFeatureSettings = "tnum"
            letterSpacing = 0.10f
            setSingleLine(true)
            setPadding(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
            background = GradientDrawable().apply {
                setColor(palette.slotChipBg)
                cornerRadius = style.dp(7).toFloat()
            }
        }
        coverTop.addView(slotChip, LinearLayout.LayoutParams(-2, -2))
        coverTop.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f))
        BeanArchivePresentation.brewStyleLabel(this, item.brewStyleCode)?.let { brewLabel ->
            coverTop.addView(
                brewStyleBadgeView(brewLabel, palette),
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        coverInner.addView(coverTop, LinearLayout.LayoutParams(-1, -2))
        coverInner.addView(Space(this), LinearLayout.LayoutParams(-1, 0, 1f))

        // Cover Bottom Row: 5x7 LED dot matrix flush to baseline + single-row status/last-cup capsule
        val coverBottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val dotMatrix = StudioDotMatrixView(
            this,
            dotPitchSp = dotPitchSp,
            dotColor = palette.coverInk,
            alignStart = true,
            dimAlpha = palette.coverDotDimAlpha,
        ).apply {
            value = dotText
            tag = "today-menu/card/${item.batchId}/dot-matrix"
        }
        coverBottom.addView(dotMatrix, LinearLayout.LayoutParams(-2, -2))
        coverBottom.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f))
        coverBottom.addView(
            buildCoverBottomBadgeView(item, palette, compact = false),
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(6) },
        )
        coverInner.addView(coverBottom, LinearLayout.LayoutParams(-1, -2))

        cover.addView(coverInner, FrameLayout.LayoutParams(-1, -1))
        card.addView(cover, LinearLayout.LayoutParams(-1, 0, 1f))

        // Lower Body (locked 4-section equal vertical rhythm, ~49% of card height)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(6), style.dp(16), style.dp(6), style.dp(4))
        }
        val textInset = style.dp(2)

        // 1. Roaster or auto-derived category eyebrow (single line, min 16dp)
        val eyebrow = styledText(
            text = resolveEyebrowText(item),
            sizeSp = 11f,
            weight = 500,
            color = palette.eyebrow,
            tag = "today-menu/card/${item.batchId}/eyebrow",
        ).apply {
            minimumHeight = style.dp(16)
            gravity = Gravity.CENTER_VERTICAL
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(textInset, 0, textInset, 0)
        }
        body.addView(eyebrow, LinearLayout.LayoutParams(-1, -2))

        // 2. Single-line cleaned main bean title (5dp top margin, min 25dp)
        val title = styledText(
            text = item.cardTitle,
            sizeSp = 17f,
            weight = 700,
            color = palette.ink,
            tag = "today-menu/card/${item.batchId}/title",
        ).apply {
            minimumHeight = style.dp(25)
            gravity = Gravity.CENTER_VERTICAL
            letterSpacing = -0.018f
            maxLines = 1
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(textInset, 0, textInset, 0)
        }
        body.addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(5) })

        // 3. Single-line dynamic flavor / quiet fallback profile pills row (15dp top margin, min 27dp)
        val pillsRow = buildSingleLinePillsRow(item, palette, compact = false).apply {
            setPadding(textInset, 0, textInset, 0)
        }
        body.addView(pillsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(15) })

        // 4. Inset tinted architectural spec plaque (15dp top margin, 12dp radius)
        val plaque = buildSpecPlaque(item, palette, compact = false, showCardGrind = showCardGrind, reserveGrindBaseline = reserveGrindBaseline)
        body.addView(plaque, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(15) })

        card.addView(body, LinearLayout.LayoutParams(-1, -2))
        return card
    }

    private fun buildPhoneCard(
        item: TodayBeanMenuItem,
        displayIndex: Int,
        paletteIndex: Int,
        palette: DeckPalette,
        dotPitchSp: Float,
        showCardGrind: Boolean,
    ): View {
        val radiusPx = style.dp(18).toFloat()
        val coverRadiusPx = style.dp(12).toFloat()
        val glaze = DeckPaletteAssigner.glazeAt(paletteIndex, dark)
        val dotText = item.dotMatrixBadge(displayIndex)

        val card = LinearLayout(this).apply {
            tag = "today-menu/card/${item.batchId}"
            orientation = LinearLayout.HORIZONTAL
            isClickable = true
            isFocusable = true
            setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(8))
            elevation = if (!dark && !wallpaperActive) style.dp(1).toFloat() else 0f
            background = cardDrawable(palette.cardSurface, palette.cardBorder, radiusPx, palette.ink)
            clipToOutline = true
            outlineProvider = roundedOutline(radiusPx)
            keepOwnBackdropTreatment()
            contentDescription = buildCardAccessibilityDescription(item, dotText, showCardGrind)
            setOnClickListener { showBeanDetailDialog(item, displayIndex, paletteIndex) }
        }

        // Left framed ceramic cover (114dp wide)
        val cover = StudioCeramicCoverView(
            context = this,
            glaze = glaze,
            seedIndex = displayIndex - 1,
            dark = dark,
            cornerRadiusPx = coverRadiusPx,
            showInnerHighlight = true,
            compactArt = true,
        ).apply {
            tag = "today-menu/card/${item.batchId}/cover"
            minimumHeight = style.dp(142)
            setPadding(style.dp(10), style.dp(10), style.dp(10), style.dp(10))
        }
        val coverCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        coverCol.addView(
            styledText(item.slotNumberLabel(displayIndex), 9.5f, 700, palette.slotChipFg).apply {
                fontFeatureSettings = "tnum"
                letterSpacing = 0.08f
                setSingleLine(true)
                setPadding(style.dp(6), style.dp(2), style.dp(6), style.dp(2))
                background = GradientDrawable().apply {
                    setColor(palette.slotChipBg)
                    cornerRadius = style.dp(6).toFloat()
                }
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        coverCol.addView(Space(this), LinearLayout.LayoutParams(-1, 0, 1f))
        coverCol.addView(
            StudioDotMatrixView(
                this,
                dotPitchSp = dotPitchSp,
                dotColor = palette.coverInk,
                alignStart = true,
                dimAlpha = palette.coverDotDimAlpha,
            ).apply {
                value = dotText
                tag = "today-menu/card/${item.batchId}/dot-matrix"
            },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(6) },
        )
        coverCol.addView(
            buildCoverBottomBadgeView(item, palette, compact = true),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(7) },
        )
        cover.addView(coverCol, FrameLayout.LayoutParams(-1, -1))
        card.addView(cover, LinearLayout.LayoutParams(style.dp(114), -1))

        // Right body (eyebrow + brew style, single-line title, single-line flavor pills, compact spec plaque)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(12), style.dp(4), style.dp(4), style.dp(4))
        }
        val eyebrowRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        eyebrowRow.addView(
            styledText(resolveEyebrowText(item), 10.5f, 500, palette.eyebrow).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) },
        )
        BeanArchivePresentation.brewStyleLabel(this, item.brewStyleCode)?.let { brewLabel ->
            eyebrowRow.addView(
                styledText(brewLabel, 10f, 550, palette.pillFg).apply {
                    setSingleLine(true)
                    setPadding(style.dp(7), style.dp(2), style.dp(7), style.dp(2))
                    background = GradientDrawable().apply {
                        setColor(palette.pillBg)
                        cornerRadius = style.dp(999).toFloat()
                        setStroke(1, palette.pillBorder)
                    }
                },
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        body.addView(eyebrowRow, LinearLayout.LayoutParams(-1, -2))

        body.addView(
            styledText(item.cardTitle, 15.5f, 700, palette.ink).apply {
                maxLines = 1
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) },
        )

        body.addView(
            buildSingleLinePillsRow(item, palette, compact = true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) },
        )

        body.addView(Space(this), LinearLayout.LayoutParams(-1, 0, 1f))

        body.addView(
            buildSpecPlaque(item, palette, compact = true, showCardGrind = showCardGrind, reserveGrindBaseline = false),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) },
        )

        card.addView(body, LinearLayout.LayoutParams(0, -1, 1f))
        return card
    }

    private fun brewStyleBadgeView(label: String, palette: DeckPalette): TextView =
        styledText(label, 10.5f, 550, palette.styleBadgeFg).apply {
            setSingleLine(true)
            setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
            background = GradientDrawable().apply {
                setColor(palette.styleBadgeBg)
                cornerRadius = style.dp(999).toFloat()
                if (palette.styleBadgeBorder != Color.TRANSPARENT) {
                    setStroke(1, palette.styleBadgeBorder)
                }
            }
        }

    private fun buildCoverBottomBadgeView(
        item: TodayBeanMenuItem,
        palette: DeckPalette,
        compact: Boolean,
    ): View {
        val badge = item.coverBottomBadge
        if (badge == TodayBeanMenuLogic.CoverBottomBadge.LAST_CUP) {
            return styledText(
                text = getString(R.string.today_menu_last_cup),
                sizeSp = if (compact) 9.5f else 10.5f,
                weight = 700,
                color = palette.lastCupFg,
                tag = "today-menu/card/${item.batchId}/last-cup",
            ).apply {
                letterSpacing = 0.02f
                setSingleLine(true)
                setPadding(
                    style.dp(if (compact) 7 else 9),
                    style.dp(if (compact) 3 else 4),
                    style.dp(if (compact) 7 else 9),
                    style.dp(if (compact) 3 else 4),
                )
                background = GradientDrawable().apply {
                    setColor(palette.lastCupBg)
                    cornerRadius = style.dp(999).toFloat()
                }
            }
        }

        val label = when (badge) {
            TodayBeanMenuLogic.CoverBottomBadge.RESTING -> getString(R.string.today_menu_phase_resting)
            TodayBeanMenuLogic.CoverBottomBadge.PEAK -> getString(R.string.today_menu_phase_peak)
            TodayBeanMenuLogic.CoverBottomBadge.DECLINE -> getString(R.string.today_menu_phase_decline)
            TodayBeanMenuLogic.CoverBottomBadge.ON_BAR -> getString(R.string.today_menu_status_on_bar)
            TodayBeanMenuLogic.CoverBottomBadge.LAST_CUP -> getString(R.string.today_menu_last_cup)
        }
        val row = LinearLayout(this).apply {
            tag = "today-menu/card/${item.batchId}/status-pill"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                style.dp(if (compact) 7 else 9),
                style.dp(if (compact) 3 else 4),
                style.dp(if (compact) 7 else 9),
                style.dp(if (compact) 3 else 4),
            )
            background = GradientDrawable().apply {
                setColor(palette.phasePillBg)
                cornerRadius = style.dp(999).toFloat()
            }
        }
        val dotSize = style.dp(5)
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                when (badge) {
                    TodayBeanMenuLogic.CoverBottomBadge.RESTING -> {
                        setColor(Color.TRANSPARENT)
                        setStroke(style.dp(1).coerceAtLeast(1), palette.phasePillFg)
                    }
                    TodayBeanMenuLogic.CoverBottomBadge.PEAK -> {
                        setColor(palette.phasePillFg)
                    }
                    else -> {
                        setColor(wallpaperTint(palette.phasePillFg, 132))
                    }
                }
            }
        }
        row.addView(dot, LinearLayout.LayoutParams(dotSize, dotSize).apply { marginEnd = style.dp(5) })
        row.addView(
            styledText(label, if (compact) 9.5f else 10.5f, 550, palette.phasePillFg).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        return row
    }

    private fun buildSingleLinePillsRow(
        item: TodayBeanMenuItem,
        palette: DeckPalette,
        compact: Boolean,
    ): View {
        val pills = item.flavorPills
        if (pills.isEmpty()) {
            val wrap = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(if (compact) 24 else 27)
            }
            wrap.addView(
                quietProfilePillView(resolveQuietProfileText(item), palette, compact),
                LinearLayout.LayoutParams(-2, -2),
            )
            return wrap
        }
        val pillViews = pills.map { flavorChipView(it, palette, compact) }
        val morePill = styledText(
            text = "+1",
            sizeSp = if (compact) 10.5f else 11.5f,
            weight = 550,
            color = wallpaperTint(palette.pillFg, 152),
        ).apply {
            setSingleLine(true)
            gravity = Gravity.CENTER
            minimumHeight = style.dp(if (compact) 24 else 27)
            setPadding(style.dp(if (compact) 7 else 9), style.dp(3), style.dp(if (compact) 7 else 9), style.dp(3))
            background = GradientDrawable().apply {
                setColor(palette.pillBg)
                cornerRadius = style.dp(999).toFloat()
                setStroke(1, palette.pillBorder)
            }
        }
        return SingleLinePillsRowLayout(
            context = this,
            hGapPx = style.dp(if (compact) 5 else 6),
            minRowHeightPx = style.dp(if (compact) 24 else 27),
            pillViews = pillViews,
            morePillView = morePill,
        )
    }

    private fun buildSpecPlaque(
        item: TodayBeanMenuItem,
        palette: DeckPalette,
        compact: Boolean,
        showCardGrind: Boolean,
        reserveGrindBaseline: Boolean,
    ): View {
        val plaque = LinearLayout(this).apply {
            tag = "today-menu/card/${item.batchId}/spec-plaque"
            orientation = LinearLayout.VERTICAL
            setPadding(
                style.dp(if (compact) 10 else 13),
                style.dp(if (compact) 8 else 12),
                style.dp(if (compact) 10 else 13),
                style.dp(if (compact) 8 else 12),
            )
            background = GradientDrawable().apply {
                setColor(palette.plaqueBg)
                cornerRadius = style.dp(if (compact) 10 else 12).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), palette.plaqueBorder)
            }
        }

        val line1Text = resolveSpecPlaqueLine1(item)
        plaque.addView(
            styledText(line1Text, if (compact) 11f else 11.5f, 500, palette.plaqueLine1).apply {
                minimumHeight = style.dp(16)
                gravity = Gravity.CENTER_VERTICAL
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2),
        )

        val line2Row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(16)
        }
        val roastLabel = resolveRoastDisplayLabel(item)
        val agtronText = item.agtron?.let { "#$it" }
        val roastCombined = listOfNotNull(roastLabel, agtronText).joinToString(" ")
        val roastSpec = item.roastScaleSpec

        if (roastCombined.isNotEmpty() || roastSpec != null) {
            val leftText = roastCombined.ifEmpty { resolvePlaqueStatusFallback(item) }
            line2Row.addView(
                styledText(leftText, if (compact) 10.5f else 11f, 400, palette.plaqueLine2).apply {
                    fontFeatureSettings = "tnum"
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
            )
            if (roastSpec != null) {
                line2Row.addView(
                    RoastScaleMicroView(this, style, roastSpec),
                    LinearLayout.LayoutParams(-2, -2),
                )
            } else {
                line2Row.addView(
                    styledText(getString(R.string.today_menu_tap_to_brew), if (compact) 10.5f else 11f, 400, palette.plaqueLine2).apply {
                        setSingleLine(true)
                    },
                    LinearLayout.LayoutParams(-2, -2),
                )
            }
        } else {
            line2Row.addView(
                styledText(resolvePlaqueStatusFallback(item), if (compact) 10.5f else 11f, 400, palette.plaqueLine2).apply {
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
            )
            line2Row.addView(
                styledText(getString(R.string.today_menu_tap_to_brew), if (compact) 10.5f else 11f, 400, palette.plaqueLine2).apply {
                    setSingleLine(true)
                },
                LinearLayout.LayoutParams(-2, -2),
            )
        }

        plaque.addView(line2Row, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = style.dp(if (compact) 4 else 5)
        })

        val grindVisibility = TodayBeanMenuLogic.cardGrindRowVisibility(
            showCardGrind = showCardGrind,
            hasGrind = item.grindRecommendation != null,
            reserveBaselineSpace = reserveGrindBaseline,
        )
        if (grindVisibility != TodayBeanMenuLogic.CardGrindRowVisibility.GONE) {
            val isVisible = grindVisibility == TodayBeanMenuLogic.CardGrindRowVisibility.VISIBLE
            val hairline = View(this).apply {
                setBackgroundColor(palette.plaqueBorder)
                visibility = if (isVisible) View.VISIBLE else View.INVISIBLE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            plaque.addView(
                hairline,
                LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)).apply {
                    topMargin = style.dp(if (compact) 6 else 7)
                },
            )
            val grindRow = LinearLayout(this).apply {
                tag = if (isVisible) "today-menu/card/${item.batchId}/grind-row" else null
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(16)
                visibility = if (isVisible) View.VISIBLE else View.INVISIBLE
                if (!isVisible) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            grindRow.addView(
                styledText(
                    text = getString(R.string.today_menu_card_grind_label),
                    sizeSp = if (compact) 10f else 10.5f,
                    weight = 400,
                    color = palette.plaqueLine2,
                ).apply {
                    setSingleLine(true)
                },
                LinearLayout.LayoutParams(-2, -2),
            )
            grindRow.addView(
                styledText(
                    text = if (isVisible) item.grindRecommendation!!.grindText else "0",
                    sizeSp = if (compact) 11f else 11.5f,
                    weight = 550,
                    color = palette.plaqueLine1,
                    tag = if (isVisible) "today-menu/card/${item.batchId}/grind" else null,
                ).apply {
                    fontFeatureSettings = "tnum"
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    maxLines = 1
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(8) },
            )
            plaque.addView(
                grindRow,
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = style.dp(if (compact) 5 else 6)
                },
            )
        }
        return plaque
    }

    private fun resolveEyebrowText(item: TodayBeanMenuItem): String {
        if (item.roaster.isNotEmpty()) return item.roaster
        return when (item.eyebrowKind) {
            TodayBeanMenuLogic.EyebrowKind.SINGLE_ORIGIN_ESP -> getString(R.string.today_menu_eyebrow_single_origin_esp)
            TodayBeanMenuLogic.EyebrowKind.SINGLE_ORIGIN_HAND -> getString(R.string.today_menu_eyebrow_single_origin_hand)
            TodayBeanMenuLogic.EyebrowKind.SINGLE_ORIGIN_OMNI -> getString(R.string.today_menu_eyebrow_single_origin_omni)
            TodayBeanMenuLogic.EyebrowKind.SEASONAL_ESP -> getString(R.string.today_menu_eyebrow_seasonal_esp)
            TodayBeanMenuLogic.EyebrowKind.SEASONAL_HAND -> getString(R.string.today_menu_eyebrow_seasonal_hand)
            TodayBeanMenuLogic.EyebrowKind.SEASONAL_LOT -> getString(R.string.today_menu_eyebrow_seasonal_lot)
            TodayBeanMenuLogic.EyebrowKind.CUSTOM_NATURAL -> getString(R.string.today_menu_eyebrow_custom_natural)
            TodayBeanMenuLogic.EyebrowKind.CUSTOM_LOT -> getString(R.string.today_menu_eyebrow_custom_lot)
            TodayBeanMenuLogic.EyebrowKind.ESPRESSO_BLEND -> getString(R.string.today_menu_eyebrow_espresso_blend)
            TodayBeanMenuLogic.EyebrowKind.BLEND -> getString(R.string.today_menu_eyebrow_blend)
            TodayBeanMenuLogic.EyebrowKind.BAR_SELECTION -> getString(R.string.today_menu_eyebrow_bar_selection)
        }
    }

    private fun resolveQuietProfileText(item: TodayBeanMenuItem): String = when (item.quietProfileKind) {
        TodayBeanMenuLogic.QuietProfileKind.CLASSIC_ESPRESSO_BLEND -> getString(R.string.today_menu_profile_classic_blend)
        TodayBeanMenuLogic.QuietProfileKind.CLASSIC_ESPRESSO -> getString(R.string.today_menu_profile_classic_esp)
        TodayBeanMenuLogic.QuietProfileKind.SPECIALTY_POUR_OVER -> getString(R.string.today_menu_profile_specialty_hand)
        TodayBeanMenuLogic.QuietProfileKind.OMNI_PROFILE -> getString(R.string.today_menu_profile_omni)
        TodayBeanMenuLogic.QuietProfileKind.BAR_SELECTION -> getString(R.string.today_menu_profile_bar_selection)
    }

    private fun resolveSpecPlaqueLine1(item: TodayBeanMenuItem): String {
        val concise = item.conciseTerroirLine
        val styleCode = item.brewStyleCode.trim().uppercase(Locale.ROOT)
        // If only a lone process was rescued without origin/variety, pair it cleanly with brew style
        if (concise.isNotEmpty()) {
            val onlyProcess = item.effectiveCountry.isEmpty() && item.effectiveRegion.isEmpty() &&
                item.variety.isEmpty() && item.effectiveProcess.isNotEmpty()
            if (onlyProcess) {
                return when (styleCode) {
                    "ESP" -> getString(R.string.today_menu_spec_process_esp, item.effectiveProcess)
                    "HAND" -> getString(R.string.today_menu_spec_process_hand, item.effectiveProcess)
                    else -> getString(R.string.today_menu_spec_process_omni, item.effectiveProcess)
                }
            }
            return concise
        }
        if (item.batchVersionTag.isNotEmpty()) {
            return when (styleCode) {
                "ESP" -> getString(R.string.today_menu_spec_esp_batch, item.batchVersionTag)
                "HAND" -> getString(R.string.today_menu_spec_hand_batch, item.batchVersionTag)
                else -> getString(R.string.today_menu_spec_lot_batch, item.batchVersionTag)
            }
        }
        return when (styleCode) {
            "ESP" -> getString(R.string.today_menu_spec_esp_house)
            "HAND" -> getString(R.string.today_menu_spec_hand_house)
            else -> getString(R.string.today_menu_spec_omni_house)
        }
    }

    private fun resolveRoastDisplayLabel(item: TodayBeanMenuItem): String? {
        val raw = item.effectiveRoastLevel
        if (raw.isEmpty()) return null
        val localized = BeanArchivePresentation.roastLevelLabel(this, raw)
        return localized?.let { TodayBeanMenuLogic.normalizeRoastDisplayText(it) }
    }

    private fun resolvePlaqueStatusFallback(item: TodayBeanMenuItem): String = when {
        item.hasMenuPhase && item.phase == BeanMetadataStore.BeanPhase.PEAK -> getString(R.string.today_menu_plaque_peak)
        item.hasMenuPhase && item.phase == BeanMetadataStore.BeanPhase.RESTING -> getString(R.string.today_menu_plaque_resting)
        item.hasMenuPhase && item.phase == BeanMetadataStore.BeanPhase.DECLINE -> getString(R.string.today_menu_phase_decline)
        else -> getString(R.string.today_menu_status_on_bar)
    }

    private fun phaseLabelForMenu(item: TodayBeanMenuItem): String? {
        if (!item.hasMenuPhase) return null
        return when (item.phase) {
            BeanMetadataStore.BeanPhase.RESTING -> getString(R.string.today_menu_phase_resting)
            BeanMetadataStore.BeanPhase.PEAK -> getString(R.string.today_menu_phase_peak)
            BeanMetadataStore.BeanPhase.DECLINE -> getString(R.string.today_menu_phase_decline)
            else -> null
        }
    }

    private fun flavorChipView(text: String, palette: DeckPalette, compact: Boolean): TextView =
        styledText(
            text = text,
            sizeSp = if (compact) 10.5f else 11.5f,
            weight = 500,
            color = palette.pillFg,
        ).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            minimumHeight = style.dp(if (compact) 24 else 27)
            setPadding(
                style.dp(if (compact) 8 else 11),
                style.dp(3),
                style.dp(if (compact) 8 else 11),
                style.dp(3),
            )
            background = GradientDrawable().apply {
                setColor(palette.pillBg)
                cornerRadius = style.dp(999).toFloat()
                setStroke(1, palette.pillBorder)
            }
        }

    private fun quietProfilePillView(text: String, palette: DeckPalette, compact: Boolean): TextView =
        styledText(
            text = text,
            sizeSp = if (compact) 10.5f else 11.5f,
            weight = 500,
            color = palette.quietPillFg,
        ).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            minimumHeight = style.dp(if (compact) 24 else 27)
            setPadding(
                style.dp(if (compact) 9 else 11),
                style.dp(3),
                style.dp(if (compact) 9 else 11),
                style.dp(3),
            )
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = style.dp(999).toFloat()
                setStroke(
                    style.dp(1).coerceAtLeast(1),
                    palette.quietPillBorder,
                    style.dp(4).toFloat(),
                    style.dp(3).toFloat(),
                )
            }
        }

    private fun buildCardAccessibilityDescription(
        item: TodayBeanMenuItem,
        dotText: String,
        showCardGrind: Boolean,
    ): String =
        listOfNotNull(
            item.displayName,
            item.roaster.takeIf { it.isNotEmpty() },
            dotText,
            phaseLabelForMenu(item) ?: getString(R.string.today_menu_status_on_bar),
            if (item.isLastCup) getString(R.string.today_menu_last_cup) else null,
            if (showCardGrind) item.grindRecommendation?.let {
                "${getString(R.string.today_menu_card_grind_label)} ${it.grindText}"
            } else null,
            item.flavorPills.takeIf { it.isNotEmpty() }?.joinToString(" · "),
        ).joinToString(" · ")

    private data class DetailSpecCell(
        val label: String,
        val value: String,
        val roastScale: RoastScaleSpec? = null,
    )

    private fun showBeanDetailDialog(item: TodayBeanMenuItem, displayIndex: Int, paletteIndex: Int) {
        activeDetailDialog?.dismiss()
        pendingDetailBatchId = item.batchId
        val palette = resolvePalette()
        val radiusPx = style.dp(20).toFloat()
        val glaze = DeckPaletteAssigner.glazeAt(paletteIndex, dark)
        val dotText = item.dotMatrixBadge(displayIndex)
        val fontScale = resources.configuration.fontScale

        val sheet = LinearLayout(this).apply {
            tag = "today-menu/detail/sheet"
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(palette.modalSurface)
                cornerRadius = radiusPx
                setStroke(style.dp(1).coerceAtLeast(1), palette.modalBorder)
            }
            clipToOutline = true
            outlineProvider = roundedOutline(radiusPx)
        }

        var dialogRef: AlertDialog? = null

        // Top Ceramic Mesh Banner (58dp min height)
        val banner = StudioCeramicCoverView(
            context = this,
            glaze = glaze,
            seedIndex = displayIndex - 1,
            dark = dark,
            cornerRadiusPx = 0f,
            showInnerHighlight = false,
            compactArt = true,
        ).apply {
            minimumHeight = style.dp(58)
        }
        val bandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(18), style.dp(6), style.dp(8), style.dp(6))
        }
        val bandLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bandLeft.addView(
            StudioDotMatrixView(
                this,
                dotPitchSp = TodayBeanMenuLayoutPolicy.resolvedDotPitchSp(2.4f, fontScale),
                dotColor = palette.coverInk,
                alignStart = true,
                dimAlpha = palette.coverDotDimAlpha,
            ).apply { value = dotText },
            LinearLayout.LayoutParams(-2, -2),
        )
        BeanArchivePresentation.brewStyleLabel(this, item.brewStyleCode)?.let { brewLabel ->
            bandLeft.addView(
                brewStyleBadgeView(brewLabel, palette),
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(10) },
            )
        }
        if (item.isLastCup) {
            bandLeft.addView(
                styledText(
                    text = getString(R.string.today_menu_last_cup),
                    sizeSp = 10f,
                    weight = 700,
                    color = palette.lastCupFg,
                    tag = "today-menu/detail/last-cup",
                ).apply {
                    setSingleLine(true)
                    setPadding(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
                    background = GradientDrawable().apply {
                        setColor(palette.lastCupBg)
                        cornerRadius = style.dp(999).toFloat()
                    }
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) },
            )
        }
        bandRow.addView(bandLeft, LinearLayout.LayoutParams(0, -2, 1f))
        bandRow.addView(
            closeCircleButton(
                fg = palette.coverInk,
                bg = palette.styleBadgeBg,
                tag = "today-menu/detail/close",
            ) { dialogRef?.dismiss() },
            LinearLayout.LayoutParams(style.dp(48), style.dp(48)),
        )
        banner.addView(bandRow, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
        sheet.addView(banner, LinearLayout.LayoutParams(-1, -2))

        // Scrollable detail content
        val scrollBody = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(20), style.dp(16), style.dp(20), style.dp(14))
        }
        // Full original bean title
        body.addView(
            styledText(item.displayName, 18.5f, 700, palette.ink).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(style.dp(3).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(-1, -2),
        )

        // All cleaned flavor pills (or quiet profile pill)
        if (item.flavorPills.isNotEmpty()) {
            val flow = ShareChipFlowLayout(this, style.dp(6), style.dp(6))
            item.flavorPills.forEach { flavor ->
                flow.addView(flavorChipView(flavor, palette, compact = false))
            }
            body.addView(flow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        } else {
            body.addView(
                quietProfilePillView(resolveQuietProfileText(item), palette, compact = false),
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(12) },
            )
        }

        // Sensory micro-chips strip (e.g. Sinloy official sensory bar)
        val filtered = item.filteredNote
        if (filtered.sensoryChips.isNotEmpty()) {
            val sensoryFlow = ShareChipFlowLayout(this, style.dp(6), style.dp(6)).apply {
                tag = "today-menu/detail/sensory-strip"
            }
            filtered.sensoryChips.forEach { chip ->
                sensoryFlow.addView(buildSensoryChipView(chip, palette))
            }
            body.addView(sensoryFlow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        }

        // Clean filtered tasting note (zero technical/MCP logs)
        if (filtered.cleanText.isNotEmpty()) {
            body.addView(
                styledText(filtered.cleanText, 12.5f, 400, palette.muted).apply {
                    setLineSpacing(style.dp(4).toFloat(), 1f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) },
            )
        }

        // 2x2 symmetric metadata grid (eliminates 3-col orphan wrapping like 王建/宁)
        val specs = buildDetailSpecs(item, displayIndex)
        if (specs.isNotEmpty()) {
            body.addView(
                View(this).apply { setBackgroundColor(palette.cardBorder) },
                LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)).apply { topMargin = style.dp(14) },
            )
            val grid = LinearLayout(this).apply {
                tag = "today-menu/detail/spec-grid"
                orientation = LinearLayout.VERTICAL
                setPadding(0, style.dp(12), 0, style.dp(4))
            }
            specs.chunked(2).forEachIndexed { rowIndex, rowSpecs ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                }
                rowSpecs.forEachIndexed { colIdx, specCell ->
                    val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    cell.addView(
                        styledText(specCell.label, 10.5f, 400, palette.subtle),
                        LinearLayout.LayoutParams(-1, -2),
                    )
                    if (specCell.roastScale != null) {
                        val valueFlow = ShareChipFlowLayout(this, style.dp(8), style.dp(4))
                        if (specCell.value.isNotEmpty()) {
                            valueFlow.addView(
                                styledText(specCell.value, 12.5f, 550, palette.ink).apply {
                                    fontFeatureSettings = "tnum"
                                    setLineSpacing(style.dp(2).toFloat(), 1f)
                                },
                            )
                        }
                        valueFlow.addView(
                            LinearLayout(this).apply {
                                gravity = Gravity.CENTER_VERTICAL
                                minimumHeight = style.dp(17)
                                addView(RoastScaleMicroView(this@TodayBeanMenuActivity, style, specCell.roastScale))
                            },
                        )
                        cell.addView(valueFlow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(3) })
                    } else {
                        cell.addView(
                            styledText(specCell.value, 12.5f, 550, palette.ink).apply {
                                fontFeatureSettings = "tnum"
                                setLineSpacing(style.dp(2).toFloat(), 1f)
                            },
                            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(3) },
                        )
                    }
                    row.addView(
                        cell,
                        LinearLayout.LayoutParams(0, -2, 1f).apply {
                            if (colIdx > 0) marginStart = style.dp(14)
                        },
                    )
                }
                if (rowSpecs.size < 2) {
                    row.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                        marginStart = style.dp(14)
                    })
                }
                grid.addView(
                    row,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        if (rowIndex > 0) topMargin = style.dp(10)
                    },
                )
            }
            body.addView(grid, LinearLayout.LayoutParams(-1, -2))
        }

        if (item.grindRecommendation != null || !item.latestNextAdjustment.isNullOrBlank()) {
            body.addView(
                buildDetailGrindCard(item, palette),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) },
            )
        }

        scrollBody.addView(body, FrameLayout.LayoutParams(-1, -2))
        sheet.addView(scrollBody, LinearLayout.LayoutParams(-1, 0, 1f))

        sheet.addView(
            View(this).apply { setBackgroundColor(palette.cardBorder) },
            LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)),
        )

        // Fixed bottom CTA footer
        val isNarrow = resources.configuration.screenWidthDp < 440
        val foot = LinearLayout(this).apply {
            orientation = if (isNarrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (isNarrow) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            setPadding(style.dp(20), style.dp(12), style.dp(20), style.dp(16))
        }
        val hintText = styledText(
            text = getString(R.string.today_menu_detail_brew_hint),
            sizeSp = 11.5f,
            weight = 400,
            color = palette.subtle,
        )
        val cta = capsuleButton(
            label = getString(R.string.today_menu_brew_this_cta),
            primary = true,
            palette = palette,
            tag = "today-menu/detail/brew-cta",
        ) {
            dialogRef?.dismiss()
            launchBrewForBean(item)
        }
        if (isNarrow) {
            foot.addView(cta, LinearLayout.LayoutParams(-1, style.dp(48)))
            foot.addView(
                hintText.apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) },
            )
        } else {
            foot.addView(hintText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
            foot.addView(cta, LinearLayout.LayoutParams(-2, style.dp(48)))
        }
        sheet.addView(foot, LinearLayout.LayoutParams(-1, -2))

        val dialog = AlertDialog.Builder(this)
            .setView(sheet)
            .create()
        dialogRef = dialog
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            if (activeDetailDialog === dialog) {
                activeDetailDialog = null
                pendingDetailBatchId = null
            }
            applyImmersiveSystemBars()
        }
        showImmersiveDialog(dialog, maxWidthDp = 470, dimAmount = 0.46f, allowImeInput = false)
        activeDetailDialog = dialog
    }

    private fun resolveGrindSourceLabel(source: BeanGrindRecommendation.Source): String = when (source) {
        is BeanGrindRecommendation.Source.Frequent -> getString(R.string.today_menu_grind_source_frequent, source.count)
        BeanGrindRecommendation.Source.Satisfied -> getString(R.string.today_menu_grind_source_satisfied)
        BeanGrindRecommendation.Source.Recent -> getString(R.string.today_menu_grind_source_recent)
        BeanGrindRecommendation.Source.InitialReference -> getString(R.string.today_menu_grind_source_initial)
    }

    private fun buildDetailGrindCard(item: TodayBeanMenuItem, palette: DeckPalette): View {
        val card = LinearLayout(this).apply {
            tag = "today-menu/detail/grind-card"
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(13), style.dp(10), style.dp(13), style.dp(10))
            background = GradientDrawable().apply {
                setColor(palette.plaqueBg)
                cornerRadius = style.dp(12).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), palette.plaqueBorder)
            }
        }
        val rec = item.grindRecommendation
        if (rec != null) {
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            topRow.addView(
                styledText(
                    text = getString(R.string.today_menu_detail_reference_grind),
                    sizeSp = 11f,
                    weight = 500,
                    color = palette.subtle,
                ).apply { setSingleLine(true) },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) },
            )
            topRow.addView(
                styledText(
                    text = rec.grindText,
                    sizeSp = 13f,
                    weight = 700,
                    color = palette.ink,
                    tag = "today-menu/detail/grind-value",
                ).apply {
                    fontFeatureSettings = "tnum"
                    setLineSpacing(style.dp(2).toFloat(), 1f)
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            topRow.addView(
                styledText(
                    text = resolveGrindSourceLabel(rec.source),
                    sizeSp = 10.5f,
                    weight = 400,
                    color = palette.subtle,
                    tag = "today-menu/detail/grind-source",
                ).apply { setSingleLine(true) },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) },
            )
            card.addView(topRow, LinearLayout.LayoutParams(-1, -2))
        } else {
            card.addView(
                styledText(
                    text = getString(R.string.today_menu_detail_reference_grind),
                    sizeSp = 11f,
                    weight = 500,
                    color = palette.subtle,
                ).apply { setSingleLine(true) },
                LinearLayout.LayoutParams(-1, -2),
            )
        }
        val nextAdj = item.latestNextAdjustment?.takeIf { it.isNotBlank() }
        if (nextAdj != null) {
            card.addView(
                styledText(
                    text = getString(R.string.today_menu_detail_next_adjustment, nextAdj),
                    sizeSp = 11.5f,
                    weight = 400,
                    color = palette.muted,
                    tag = "today-menu/detail/next-adjustment",
                ).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(style.dp(2).toFloat(), 1f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) },
            )
        }
        return card
    }

    private fun buildSensoryChipView(chip: BeanNoteFilter.SensoryChip, palette: DeckPalette): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(10), style.dp(5), style.dp(10), style.dp(5))
            background = GradientDrawable().apply {
                setColor(palette.sensoryBg)
                cornerRadius = style.dp(8).toFloat()
                setStroke(1, palette.sensoryBorder)
            }
        }
        row.addView(
            styledText(chip.label, 11f, 400, palette.subtle).apply { setSingleLine(true) },
            LinearLayout.LayoutParams(-2, -2),
        )
        row.addView(
            styledText(chip.value, 11f, 700, palette.sensoryFg).apply {
                fontFeatureSettings = "tnum"
                setSingleLine(true)
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(5) },
        )
        return row
    }

    private fun buildDetailSpecs(item: TodayBeanMenuItem, displayIndex: Int): List<DetailSpecCell> {
        val out = mutableListOf<DetailSpecCell>()
        if (item.roaster.isNotEmpty()) {
            out += DetailSpecCell(getString(R.string.bean_v3_roaster), item.roaster)
        }
        val originAlt = item.originAndAltitude
        if (originAlt.isNotEmpty()) {
            val originLabel = if (item.altitude.isEmpty() && (item.farm.isNotEmpty() || item.region.contains("处理站"))) {
                getString(R.string.today_menu_spec_origin_station)
            } else {
                getString(R.string.today_menu_spec_origin_altitude)
            }
            out += DetailSpecCell(originLabel, originAlt)
        }
        if (item.effectiveProcess.isNotEmpty()) {
            out += DetailSpecCell(getString(R.string.bean_v3_process), item.effectiveProcess)
        }
        if (item.variety.isNotEmpty()) {
            out += DetailSpecCell(getString(R.string.bean_v3_variety), item.variety)
        }
        val roastLabel = resolveRoastDisplayLabel(item)
        val agtron = item.agtron?.let { "#$it" }
        val roastCombined = listOfNotNull(roastLabel, agtron).joinToString(" · ")
        if (roastCombined.isNotEmpty() || item.roastScaleSpec != null) {
            out += DetailSpecCell(
                label = getString(R.string.bean_v3_roast_level),
                value = roastCombined,
                roastScale = item.roastScaleSpec,
            )
        }
        if (out.size < 2) {
            BeanArchivePresentation.brewStyleLabel(this, item.brewStyleCode)?.let { styleLabel ->
                out += DetailSpecCell(getString(R.string.bean_v3_brew_style), styleLabel)
            }
            val phaseText = phaseLabelForMenu(item)
            if (item.daysSinceRoast != null && phaseText != null) {
                out += DetailSpecCell(
                    label = getString(R.string.today_menu_spec_status_window),
                    value = "${item.dotMatrixBadge(displayIndex)} · $phaseText",
                )
            } else if (item.quietProfileKind == TodayBeanMenuLogic.QuietProfileKind.CLASSIC_ESPRESSO_BLEND) {
                out += DetailSpecCell(
                    label = getString(R.string.today_menu_spec_bean_type),
                    value = getString(R.string.today_menu_spec_blend_type_value),
                )
            }
        }
        return out
    }

    private fun launchBrewForBean(item: TodayBeanMenuItem) {
        val prepIntent = Intent(this, BeanPreparationActivity::class.java)
            .putExtra(BeanPreparationActivity.EXTRA_BATCH_ID, item.batchId)
            .putExtra(BeanPreparationActivity.EXTRA_LAUNCH_EXTRACTION, true)
        item.defaultCurveId?.takeIf { it.isNotBlank() }?.let { curveId ->
            prepIntent.putExtra(BeanPreparationActivity.EXTRA_CURVE_ID, curveId)
        }
        brewFromMenuLauncher.launch(prepIntent)
    }

    private fun manageStatusOrPhaseLabel(item: TodayBeanMenuItem): String? = when (item.storageStatus) {
        BeanMetadataStore.STATUS_TRANSIT -> getString(R.string.bean_v3_status_transit)
        BeanMetadataStore.STATUS_FROZEN -> getString(R.string.bean_v3_status_frozen)
        BeanMetadataStore.STATUS_CHILLED -> getString(R.string.bean_v3_status_chilled)
        else -> phaseLabelForMenu(item)
    }

    private fun buildManageBatchRow(
        item: TodayBeanMenuItem,
        swatch: Int,
        checked: Boolean,
        palette: DeckPalette,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            tag = "today-menu/manage/batch/${item.batchId}"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            setPadding(style.dp(12), style.dp(8), style.dp(10), style.dp(8))
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = style.dp(12).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), palette.cardBorder)
            }
            isClickable = true
            isFocusable = true
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(swatch)
            }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val label = styledText(item.displayName, 13.5f, 550, palette.ink).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(label, LinearLayout.LayoutParams(-1, -2))
        val remainingGrams = manageBalanceByBatchId[item.batchId]
            ?.takeIf { it > 0L }
            ?.let { "${BeanQuantity.formatGrams(it)} g" }
        val subtitleText = TodayBeanMenuLogic.formatManageBatchSubtitle(
            batchLabel = getString(R.string.today_menu_manage_batch_number, item.inventoryOrder + 1),
            daysSinceRoast = item.daysSinceRoast,
            statusOrPhaseLabel = manageStatusOrPhaseLabel(item),
            remainingGramsLabel = remainingGrams,
        )
        if (subtitleText.isNotEmpty()) {
            val subtitle = styledText(
                text = subtitleText,
                sizeSp = 11f,
                weight = 400,
                color = palette.subtle,
                tag = "today-menu/manage/batch/${item.batchId}/subtitle",
            ).apply {
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
        }
        val check = CheckBox(this).apply {
            isChecked = checked
            buttonTintList = ColorStateList.valueOf(palette.primaryBg)
            contentDescription = if (subtitleText.isNotEmpty()) "${item.displayName} · $subtitleText" else item.displayName
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        row.setOnClickListener { check.toggle() }
        row.addView(dot, LinearLayout.LayoutParams(style.dp(10), style.dp(10)).apply {
            marginEnd = style.dp(10)
        })
        row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        row.addView(check, LinearLayout.LayoutParams(-2, -2))
        return row
    }

    private fun showManageDialog() {
        activeManageDialog?.dismiss()
        val palette = resolvePalette()
        val radiusPx = style.dp(20).toFloat()
        val allManageCount = catalog.eligibleItems.size + catalog.holdItems.size
        val manageAssigned = DeckPaletteAssigner.assign(allManageCount)

        val sheet = LinearLayout(this).apply {
            tag = "today-menu/manage/sheet"
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            setPadding(style.dp(20), style.dp(16), style.dp(20), style.dp(18))
            background = GradientDrawable().apply {
                setColor(palette.modalSurface)
                cornerRadius = radiusPx
                setStroke(style.dp(1).coerceAtLeast(1), palette.modalBorder)
            }
            clipToOutline = true
            outlineProvider = roundedOutline(radiusPx)
        }

        var dialogRef: AlertDialog? = null

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            styledText(getString(R.string.today_menu_manage_title), 17f, 700, palette.ink),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        header.addView(
            closeCircleButton(
                fg = palette.ink,
                bg = palette.pillBg,
                tag = "today-menu/manage/close",
            ) { dialogRef?.dismiss() },
            LinearLayout.LayoutParams(style.dp(48), style.dp(48)),
        )
        sheet.addView(header, LinearLayout.LayoutParams(-1, -2))

        sheet.addView(
            styledText(getString(R.string.today_menu_manage_signature_label), 11.5f, 400, palette.subtle),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) },
        )
        val initialFallback = menuPrefs.fallbackBarSignature()
        val initialCustom = menuPrefs.customBarSignature()
        val signatureInput = EditText(this).apply {
            tag = "today-menu/manage/signature-input"
            hint = initialFallback
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(TodayMenuPreferences.MAX_SIGNATURE_CHARS))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = TaskTypography.face(context, 500)
            setTextColor(palette.ink)
            setHintTextColor(palette.subtle)
            minimumHeight = style.dp(48)
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = style.dp(10).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), palette.cardBorder)
            }
            if (initialCustom != null) {
                setText(initialCustom)
                setSelection(text.length)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val saved = menuPrefs.setBarSignature(s?.toString().orEmpty())
                    signatureView.text = saved
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        sheet.addView(signatureInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

        val showGrindRow = LinearLayout(this).apply {
            tag = "today-menu/manage/show-grind"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            setPadding(style.dp(12), style.dp(8), style.dp(10), style.dp(8))
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = style.dp(12).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), palette.cardBorder)
            }
            isClickable = true
            isFocusable = true
        }
        val showGrindTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        showGrindTextCol.addView(
            styledText(getString(R.string.today_menu_manage_show_grind), 13.5f, 550, palette.ink),
            LinearLayout.LayoutParams(-1, -2),
        )
        showGrindTextCol.addView(
            styledText(getString(R.string.today_menu_manage_show_grind_hint), 11f, 400, palette.subtle),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) },
        )
        val showGrindSwitch = HoyiSwitch(this).apply {
            tag = "today-menu/manage/show-grind-switch"
            isChecked = menuPrefs.showCardGrind()
            contentDescription = getString(R.string.today_menu_manage_show_grind)
            setOnCheckedChangeListener { _, isChecked ->
                menuPrefs.setShowCardGrind(isChecked)
                renderDeck()
            }
        }
        showGrindRow.setOnClickListener { showGrindSwitch.toggle() }
        showGrindRow.addView(showGrindTextCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        showGrindRow.addView(showGrindSwitch, LinearLayout.LayoutParams(-2, -2))
        sheet.addView(showGrindRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        sheet.addView(
            styledText(getString(R.string.today_menu_manage_filter_label), 11.5f, 400, palette.subtle),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) },
        )

        val listScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
        }
        val listCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val hiddenSet = menuPrefs.hiddenBatchIds().toMutableSet()
        val shownHoldSet = menuPrefs.shownHoldBatchIds().toMutableSet()
        if (catalog.eligibleItems.isEmpty() && catalog.holdItems.isEmpty()) {
            listCol.addView(
                styledText(getString(R.string.today_menu_manage_no_eligible), 13f, 400, palette.muted).apply {
                    setPadding(0, style.dp(12), 0, style.dp(12))
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        } else {
            catalog.eligibleItems.forEachIndexed { idx, item ->
                val palIdx = visiblePaletteMap[item.batchId] ?: manageAssigned[idx]
                val swatch = DeckPaletteAssigner.glazeAt(palIdx, dark).flatSwatch
                val row = buildManageBatchRow(
                    item = item,
                    swatch = swatch,
                    checked = item.batchId !in hiddenSet,
                    palette = palette,
                ) { checked ->
                    val nextHidden = menuPrefs.setBatchHidden(item.batchId, hidden = !checked)
                    hiddenSet.clear()
                    hiddenSet.addAll(nextHidden)
                    reloadAndRender()
                }
                listCol.addView(
                    row,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        if (idx > 0) topMargin = style.dp(8)
                    },
                )
            }
            if (catalog.holdItems.isNotEmpty()) {
                var holdExpanded = false
                val holdTitleView = styledText("", 12f, 500, palette.muted)
                val holdActionView = styledText(
                    getString(R.string.today_menu_manage_hold_expand),
                    11.5f,
                    500,
                    palette.subtle,
                )
                fun refreshHoldHeader() {
                    val total = catalog.holdItems.size
                    val shownCount = catalog.holdItems.count { it.batchId in shownHoldSet }
                    holdTitleView.text = if (shownCount > 0) {
                        getString(R.string.today_menu_manage_hold_section_shown, total, shownCount)
                    } else {
                        getString(R.string.today_menu_manage_hold_section, total)
                    }
                    holdActionView.text = getString(
                        if (holdExpanded) R.string.today_menu_manage_hold_collapse
                        else R.string.today_menu_manage_hold_expand,
                    )
                }
                val holdRowsHost = LinearLayout(this).apply {
                    tag = "today-menu/manage/hold-list"
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                }
                val holdToggle = LinearLayout(this).apply {
                    tag = "today-menu/manage/hold-toggle"
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = style.dp(48)
                    setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                    background = GradientDrawable().apply {
                        setColor(palette.plaqueBg)
                        cornerRadius = style.dp(12).toFloat()
                        setStroke(style.dp(1).coerceAtLeast(1), palette.plaqueBorder)
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        holdExpanded = !holdExpanded
                        holdRowsHost.visibility = if (holdExpanded) View.VISIBLE else View.GONE
                        refreshHoldHeader()
                    }
                }
                holdToggle.addView(holdTitleView, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginEnd = style.dp(8)
                })
                holdToggle.addView(holdActionView, LinearLayout.LayoutParams(-2, -2))
                refreshHoldHeader()

                catalog.holdItems.forEachIndexed { idx, item ->
                    val palIdx = visiblePaletteMap[item.batchId]
                        ?: manageAssigned[catalog.eligibleItems.size + idx]
                    val swatch = DeckPaletteAssigner.glazeAt(palIdx, dark).flatSwatch
                    val row = buildManageBatchRow(
                        item = item,
                        swatch = swatch,
                        checked = item.batchId in shownHoldSet,
                        palette = palette,
                    ) { checked ->
                        val nextShown = menuPrefs.setHoldBatchShown(item.batchId, shown = checked)
                        shownHoldSet.clear()
                        shownHoldSet.addAll(nextShown)
                        refreshHoldHeader()
                        reloadAndRender()
                    }
                    holdRowsHost.addView(
                        row,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            topMargin = style.dp(8)
                        },
                    )
                }

                listCol.addView(
                    holdToggle,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        if (catalog.eligibleItems.isNotEmpty()) topMargin = style.dp(12)
                    },
                )
                listCol.addView(holdRowsHost, LinearLayout.LayoutParams(-1, -2))
            }
        }
        listScroll.addView(listCol, FrameLayout.LayoutParams(-1, -2))
        sheet.addView(
            listScroll,
            LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = style.dp(8) },
        )

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        footer.addView(
            styledText(getString(R.string.today_menu_manage_hint), 11f, 400, palette.subtle),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(10) },
        )
        footer.addView(
            capsuleButton(
                label = getString(R.string.today_menu_manage_done),
                primary = true,
                palette = palette,
                tag = "today-menu/manage/done",
            ) { dialogRef?.dismiss() },
            LinearLayout.LayoutParams(-2, style.dp(48)),
        )
        sheet.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })

        val dialog = AlertDialog.Builder(this)
            .setView(sheet)
            .create()
        dialogRef = dialog
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            if (activeManageDialog === dialog) activeManageDialog = null
            applyImmersiveSystemBars()
        }
        sheet.requestFocus()
        showImmersiveDialog(dialog, maxWidthDp = 440, dimAmount = 0.42f, allowImeInput = true)
        activeManageDialog = dialog
    }

    private fun showImmersiveDialog(
        dialog: AlertDialog,
        maxWidthDp: Int,
        dimAmount: Float,
        allowImeInput: Boolean,
    ) {
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        dialog.show()
        styleModalWindow(dialog, maxWidthDp = maxWidthDp, dimAmount = dimAmount)
        dialog.window?.let { win ->
            applyImmersiveSystemBars(win)
            applyImmersiveSystemBars(window)
            win.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            if (allowImeInput) {
                win.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                @Suppress("DEPRECATION")
                win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            runCatching { windowManager.updateViewLayout(win.decorView, win.attributes) }
            win.decorView.post {
                if (dialog.isShowing) {
                    applyImmersiveSystemBars(win)
                    applyImmersiveSystemBars(window)
                }
            }
        }
    }

    private fun styleModalWindow(dialog: AlertDialog, maxWidthDp: Int, dimAmount: Float) {
        val metrics = resources.displayMetrics
        val widthPx = minOf(style.dp(maxWidthDp), metrics.widthPixels - style.dp(32)).coerceAtLeast(1)
        val maxHeightPx = (metrics.heightPixels * 0.88f).roundToInt().coerceAtLeast(style.dp(240))
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(dimAmount)
            setLayout(widthPx, WindowManager.LayoutParams.WRAP_CONTENT)
            decorView.setPadding(0, 0, 0, 0)
            decorView.viewTreeObserver.addOnGlobalLayoutListener {
                if (decorView.height > maxHeightPx) {
                    setLayout(widthPx, maxHeightPx)
                }
            }
        }
    }

    private fun closeCircleButton(fg: Int, bg: Int, tag: String, onClick: () -> Unit): View {
        val wrapper = FrameLayout(this).apply {
            this.tag = tag
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.today_menu_close_cd)
            minimumWidth = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { onClick() }
        }
        val circle = TextView(this).apply {
            text = "×"
            gravity = Gravity.CENTER
            isDuplicateParentStateEnabled = true
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = TaskTypography.face(context, 500)
            includeFontPadding = false
            background = RippleDrawable(
                ColorStateList.valueOf(wallpaperTint(fg, 40)),
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(bg)
                },
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                },
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        wrapper.addView(circle, FrameLayout.LayoutParams(style.dp(30), style.dp(30), Gravity.CENTER))
        return wrapper
    }

    private fun capsuleButton(
        label: String,
        primary: Boolean,
        palette: DeckPalette,
        tag: String,
        onClick: () -> Unit,
    ): Button = Button(this).apply {
        this.tag = tag
        text = label
        isAllCaps = false
        gravity = Gravity.CENTER
        elevation = 0f
        stateListAnimator = null
        backgroundTintList = null
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = TaskTypography.face(context, 700)
        setTextColor(if (primary) palette.primaryFg else palette.ink)
        minHeight = style.dp(48)
        minimumHeight = style.dp(48)
        setPadding(style.dp(20), style.dp(8), style.dp(20), style.dp(8))
        val fill = GradientDrawable().apply {
            setColor(if (primary) palette.primaryBg else palette.cardSurface)
            cornerRadius = style.dp(999).toFloat()
            if (!primary) setStroke(style.dp(1).coerceAtLeast(1), palette.cardBorder)
        }
        background = RippleDrawable(
            ColorStateList.valueOf(if (primary) 0x33888888 else wallpaperTint(palette.ink, 32)),
            fill,
            GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = style.dp(999).toFloat()
            },
        )
        setOnClickListener { onClick() }
    }

    private fun styledText(
        text: CharSequence,
        sizeSp: Float,
        weight: Int,
        color: Int,
        tag: String? = null,
    ): TextView = TextView(this).apply {
        this.text = text
        this.tag = tag
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = TaskTypography.face(context, weight)
        setTextColor(color)
        includeFontPadding = false
        paint.isFakeBoldText = false
    }

    private fun cardDrawable(fill: Int, border: Int, radiusPx: Float, rippleInk: Int): Drawable {
        val base = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx
            setStroke(style.dp(1).coerceAtLeast(1), border)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radiusPx
        }
        return RippleDrawable(ColorStateList.valueOf(wallpaperTint(rippleInk, 24)), base, mask)
    }

    private fun roundedOutline(radiusPx: Float): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    /**
     * Pure native Android Canvas dual-tone ceramic mesh cover (zero external images):
     * 1. 145° linear base glaze + top-left sunlit highlight RadialGradient + bottom-right mineral glaze RadialGradient
     * 2. Center-right 6x4 precision micro-dot matrix watermark (1dp radius, 14dp spacing, 5.5% contrast)
     * 3. 4 sweeping silk terroir cubic Bezier curves (1.1dp stroke, alternating light/ink strokes with subtle phase offset)
     * 4. Soft 1dp top inner highlight edge + subtle inner border
     */
    internal class StudioCeramicCoverView(
        context: Context,
        private val glaze: CeramicGlazeSpec,
        private val seedIndex: Int,
        private val dark: Boolean,
        private val cornerRadiusPx: Float,
        private val showInnerHighlight: Boolean = true,
        private val compactArt: Boolean = false,
    ) : FrameLayout(context) {
        private val density = resources.displayMetrics.density
        private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val deepOrbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val highlightOrbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (dark) 0x0EFFFFFF else 0x0E111113
        }
        private val curvePaintA = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.1f * density
            strokeCap = Paint.Cap.ROUND
            color = if (dark) 0x16FFFFFF else 0x6BFFFFFF
        }
        private val curvePaintB = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.1f * density
            strokeCap = Paint.Cap.ROUND
            color = if (dark) 0x0BFFFFFF else 0x11111113
        }
        private val topHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            color = if (dark) 0x26FFFFFF else 0xA6FFFFFF.toInt()
        }
        private val innerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            color = if (dark) 0x11FFFFFF else 0x0C111113
        }

        private val boundsRect = RectF()
        private val borderRect = RectF()
        private val curvePaths = Array(4) { Path() }
        private val orbMatrix = Matrix()
        private var cachedW = -1
        private var cachedH = -1

        init {
            setWillNotDraw(false)
            if (cornerRadiusPx > 0f) {
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                    }
                }
            }
        }

        private fun rebuildShadersAndGeometry(w: Float, h: Float) {
            boundsRect.set(0f, 0f, w, h)
            val halfStroke = 0.5f * density
            borderRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)

            // 1. 145° CSS linear gradient projection onto box
            val rad = Math.toRadians(145.0)
            val dx = sin(rad).toFloat()
            val dy = -cos(rad).toFloat()
            val halfLen = hypot(w, h) * 0.5f
            val cx = w * 0.5f
            val cy = h * 0.5f
            basePaint.shader = LinearGradient(
                cx - dx * halfLen,
                cy - dy * halfLen,
                cx + dx * halfLen,
                cy + dy * halfLen,
                intArrayOf(glaze.linearStart, glaze.linearEnd),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )

            // 2. Bottom-right deep mineral glaze elliptical RadialGradient at (92%, 95%)
            val deepX = w * 0.92f
            val deepY = h * 0.95f
            val deepRx = (w * 0.95f * 0.69f).coerceAtLeast(1f)
            val deepRy = (h * 0.90f * 0.69f).coerceAtLeast(1f)
            val deepGrad = RadialGradient(
                0f,
                0f,
                1f,
                intArrayOf(glaze.deepOrb, glaze.deepOrb and 0x00FFFFFF),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
            orbMatrix.reset()
            orbMatrix.setScale(deepRx, deepRy)
            orbMatrix.postTranslate(deepX, deepY)
            deepGrad.setLocalMatrix(orbMatrix)
            deepOrbPaint.shader = deepGrad

            // 3. Top-left warm highlight elliptical RadialGradient at (10%/12%, 8%)
            val hiX = w * if (dark) 0.12f else 0.10f
            val hiY = h * 0.08f
            val hiRx = (w * 0.90f * 0.66f).coerceAtLeast(1f)
            val hiRy = (h * 0.85f * 0.66f).coerceAtLeast(1f)
            val hiGrad = RadialGradient(
                0f,
                0f,
                1f,
                intArrayOf(glaze.highlightOrb, glaze.highlightOrb and 0x00FFFFFF),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
            orbMatrix.reset()
            orbMatrix.setScale(hiRx, hiRy)
            orbMatrix.postTranslate(hiX, hiY)
            hiGrad.setLocalMatrix(orbMatrix)
            highlightOrbPaint.shader = hiGrad

            // 4. 4 sweeping silk terroir cubic Bezier curves mapped from 260x210 coordinate system
            val sx = w / 260f
            val sy = h / 210f
            val shift = Math.floorMod(seedIndex, 3) * 18f
            for (i in 0 until 4) {
                val y1 = (42f + i * 32f + shift * 0.5f) * sy
                val c1y = (42f + i * 32f + shift * 0.5f - 36f - i * 4f) * sy
                val c2y = (42f + i * 32f + shift * 0.5f + 38f + i * 3f) * sy
                val y2 = (42f + i * 32f + shift * 0.5f - 14f) * sy
                curvePaths[i].reset()
                curvePaths[i].moveTo(-20f * sx, y1)
                curvePaths[i].cubicTo(75f * sx, c1y, 175f * sx, c2y, 280f * sx, y2)
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            if (width != cachedW || height != cachedH) {
                cachedW = width
                cachedH = height
                rebuildShadersAndGeometry(w, h)
            }

            // Layer 1: Dual-tone ambient ceramic glaze
            if (cornerRadiusPx > 0f) {
                canvas.drawRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, basePaint)
                canvas.drawRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, deepOrbPaint)
                canvas.drawRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, highlightOrbPaint)
            } else {
                canvas.drawRect(boundsRect, basePaint)
                canvas.drawRect(boundsRect, deepOrbPaint)
                canvas.drawRect(boundsRect, highlightOrbPaint)
            }

            // Layer 2: Right-center 6x4 precision micro-dot matrix watermark
            if (!compactArt || (w >= 96f * density && h >= 52f * density)) {
                val dotRadius = 1.0f * density
                val basePitch = 14f * density
                val pitch = minOf(basePitch, (w * 0.40f) / 5.5f).coerceAtLeast(6f * density)
                val gridStartX = (w * (148f / 260f)).coerceAtMost(w - pitch * 5.2f - 8f * density)
                val gridStartY = h * (64f / 210f)
                for (gx in 0 until 6) {
                    val cx = gridStartX + gx * pitch
                    if (cx > w - 4f * density) continue
                    for (gy in 0 until 4) {
                        val cy = gridStartY + gy * pitch
                        if (cy > h - 4f * density) continue
                        canvas.drawCircle(cx, cy, dotRadius, dotPaint)
                    }
                }
            }

            // Layer 3: 4 sweeping silk terroir cubic Bezier curves
            for (i in 0 until 4) {
                canvas.drawPath(curvePaths[i], if (i % 2 == 0) curvePaintA else curvePaintB)
            }

            // Layer 4: Subtle inner frame and soft top highlight edge
            if (showInnerHighlight && cornerRadiusPx > 0f) {
                val innerR = (cornerRadiusPx - 0.5f * density).coerceAtLeast(0f)
                canvas.drawRoundRect(borderRect, innerR, innerR, innerBorderPaint)
                canvas.drawLine(
                    cornerRadiusPx,
                    0.5f * density,
                    w - cornerRadiusPx,
                    0.5f * density,
                    topHighlightPaint,
                )
            }
        }
    }

    /**
     * Single-line dynamic flavor pills container: fits as many complete pills as width allows
     * and displays a compact `+N` pill when remaining flavors overflow, with zero row wrapping.
     */
    private class SingleLinePillsRowLayout(
        context: Context,
        private val hGapPx: Int,
        private val minRowHeightPx: Int,
        private val pillViews: List<TextView>,
        private val morePillView: TextView,
    ) : ViewGroup(context) {
        private var visibleCount = 0
        private var showMore = false

        init {
            pillViews.forEach { addView(it) }
            addView(morePillView)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val specWidth = MeasureSpec.getSize(widthMeasureSpec)
            val availW = if (widthMode == MeasureSpec.UNSPECIFIED) {
                Int.MAX_VALUE
            } else {
                (specWidth - paddingLeft - paddingRight).coerceAtLeast(1)
            }
            val freeSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val maxChildSpec = if (availW == Int.MAX_VALUE) {
                freeSpec
            } else {
                MeasureSpec.makeMeasureSpec(availW, MeasureSpec.AT_MOST)
            }

            pillViews.forEach { it.measure(maxChildSpec, freeSpec) }

            // Try fitting all pills first
            var totalAll = 0
            pillViews.forEachIndexed { idx, v ->
                if (idx > 0) totalAll += hGapPx
                totalAll += v.measuredWidth
            }

            if (totalAll <= availW) {
                visibleCount = pillViews.size
                showMore = false
            } else {
                // Find the largest k >= 1 such that k pills + "+remaining" fit cleanly
                var bestK = 0
                for (k in pillViews.size - 1 downTo 1) {
                    val rem = pillViews.size - k
                    val label = "+$rem"
                    if (morePillView.text?.toString() != label) {
                        morePillView.text = label
                    }
                    morePillView.measure(freeSpec, freeSpec)
                    var sum = morePillView.measuredWidth + hGapPx
                    for (i in 0 until k) {
                        if (i > 0) sum += hGapPx
                        sum += pillViews[i].measuredWidth
                    }
                    if (sum <= availW) {
                        bestK = k
                        break
                    }
                }
                if (bestK >= 1) {
                    visibleCount = bestK
                    showMore = true
                } else {
                    // Narrow card / large font fallback: show 1 truncated pill + "+remaining" if > 1
                    visibleCount = 1.coerceAtMost(pillViews.size)
                    val rem = pillViews.size - visibleCount
                    showMore = rem > 0
                    if (showMore) {
                        val label = "+$rem"
                        if (morePillView.text?.toString() != label) {
                            morePillView.text = label
                        }
                        morePillView.measure(freeSpec, freeSpec)
                        val firstMax = (availW - hGapPx - morePillView.measuredWidth).coerceAtLeast(1)
                        pillViews[0].measure(MeasureSpec.makeMeasureSpec(firstMax, MeasureSpec.AT_MOST), freeSpec)
                    } else if (visibleCount == 1) {
                        pillViews[0].measure(MeasureSpec.makeMeasureSpec(availW, MeasureSpec.AT_MOST), freeSpec)
                    }
                }
            }

            var rowH = minRowHeightPx
            var usedW = 0
            for (i in 0 until visibleCount) {
                if (i > 0) usedW += hGapPx
                usedW += pillViews[i].measuredWidth
                rowH = maxOf(rowH, pillViews[i].measuredHeight)
            }
            if (showMore) {
                if (visibleCount > 0) usedW += hGapPx
                usedW += morePillView.measuredWidth
                rowH = maxOf(rowH, morePillView.measuredHeight)
            }

            val desiredW = if (widthMode == MeasureSpec.EXACTLY) specWidth else usedW + paddingLeft + paddingRight
            val desiredH = rowH + paddingTop + paddingBottom
            setMeasuredDimension(resolveSize(desiredW, widthMeasureSpec), resolveSize(desiredH, heightMeasureSpec))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val contentH = (b - t) - paddingTop - paddingBottom
            var x = paddingLeft
            for (i in pillViews.indices) {
                val child = pillViews[i]
                if (i < visibleCount) {
                    val cw = child.measuredWidth
                    val ch = child.measuredHeight
                    val cy = paddingTop + ((contentH - ch) / 2).coerceAtLeast(0)
                    child.layout(x, cy, x + cw, cy + ch)
                    x += cw + hGapPx
                } else {
                    child.layout(0, 0, 0, 0)
                }
            }
            if (showMore) {
                val mw = morePillView.measuredWidth
                val mh = morePillView.measuredHeight
                val my = paddingTop + ((contentH - mh) / 2).coerceAtLeast(0)
                morePillView.layout(x, my, x + mw, my + mh)
            } else {
                morePillView.layout(0, 0, 0, 0)
            }
        }
    }

    /** Centered capsule scroll progress rail synchronized with the horizontal shelf carousel. */
    private class TodayMenuProgressRailView(
        context: Context,
        private val dotCount: Int,
        private val inkColor: Int,
    ) : LinearLayout(context) {
        private val density = resources.displayMetrics.density
        private val dots = ArrayList<View>(dotCount)
        private var activeIndex = 0

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            val gap = (5f * density).roundToInt()
            for (i in 0 until dotCount) {
                val dot = View(context).apply {
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                dots += dot
                addView(
                    dot,
                    LayoutParams(dotWidth(i == 0), (4.5f * density).roundToInt()).apply {
                        if (i > 0) marginStart = gap
                    },
                )
            }
            applyVisuals()
        }

        private fun dotWidth(active: Boolean): Int =
            ((if (active) 22f else 4.5f) * density).roundToInt().coerceAtLeast(2)

        fun setActiveIndex(index: Int) {
            val safe = index.coerceIn(0, dotCount - 1)
            if (safe == activeIndex) return
            activeIndex = safe
            applyVisuals()
        }

        private fun applyVisuals() {
            val r = 999f * density
            dots.forEachIndexed { idx, dot ->
                val active = idx == activeIndex
                val lp = dot.layoutParams as LayoutParams
                val targetW = dotWidth(active)
                if (lp.width != targetW) {
                    lp.width = targetW
                    dot.layoutParams = lp
                }
                dot.background = GradientDrawable().apply {
                    cornerRadius = r
                    setColor(wallpaperTint(inkColor, if (active) 184 else 56))
                }
            }
        }
    }

    /** Full-screen zero-blur 3-zone vertical gradient scrim for photo wallpaper mode. */
    private class WallpaperScrimDrawable(private val dark: Boolean) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var cachedH = -1

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            if (b.height() != cachedH) {
                cachedH = b.height()
                paint.shader = LinearGradient(
                    0f,
                    b.top.toFloat(),
                    0f,
                    b.bottom.toFloat(),
                    TodayMenuWallpaperScrim.colors(dark),
                    TodayMenuWallpaperScrim.POSITIONS,
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(b, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Drawable opacity")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val WAKEUP_POLL_MS = 250L
        private const val STATE_DETAIL_BATCH_ID = "todayMenuDetailBatchId"
        private const val STATE_MANAGE_OPEN = "todayMenuManageOpen"
    }
}
