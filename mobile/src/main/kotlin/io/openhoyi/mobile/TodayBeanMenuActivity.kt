package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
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
import kotlin.math.roundToInt

/**
 * Full-screen bar tasting board ("今日豆单" · Tasting Deck v3).
 * Displays only customer-facing tasting information: zero stock meters, zero gram/cup counts,
 * zero grind/dose/curve/price fields, and zero empty placeholders.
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
    private var catalog = TodayBeanMenuCatalog(emptyList(), emptyList())
    private var resumed = false
    private var service: MobileService? = null
    private var burnInStep = 0

    private lateinit var rootContainer: LinearLayout
    private lateinit var topChrome: LinearLayout
    private lateinit var signatureView: TextView
    private lateinit var countView: TextView
    private lateinit var deckHost: FrameLayout

    private var activeDetailDialog: AlertDialog? = null
    private var activeManageDialog: AlertDialog? = null
    private var pendingDetailBatchId: String? = null
    private var pendingManageOpen = false

    private val brewFromMenuLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val curveId = result.data?.getStringExtra(BeanPreparationActivity.RESULT_START_CURVE_ID)
            ?.takeIf { it.isNotBlank() }
        if (curveId != null) {
            openLiveExtractionInMain(curveId)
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
                val idx = catalog.visibleItems.indexOf(item) + 1
                showBeanDetailDialog(item, idx)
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
        val owner = service ?: return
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
        val muted: Int,
        val subtle: Int,
        val chipBg: Int,
        val chipFg: Int,
        val primaryBg: Int,
        val primaryFg: Int,
        val sleeveInk: Int,
        val sleeveSub: Int,
        val sleeveDotDimAlpha: Int,
        val sleevePillBg: Int,
        val sleevePillFg: Int,
        val lastCupBg: Int,
        val lastCupFg: Int,
        val modalSurface: Int,
        val sheenTop: Int,
        val sheenBottom: Int,
        val roastOn: Int,
        val roastOff: Int,
    )

    private fun resolvePalette(): DeckPalette {
        val basePage = style.page
        val darkMode = dark
        val baseSurface = if (darkMode) 0xFF161618.toInt() else Color.WHITE
        val baseBorder = if (darkMode) 0xFF26262A.toInt() else 0xFFE4E4E0.toInt()
        val cardSurface = if (wallpaperActive) wallpaperTint(baseSurface, 224) else baseSurface
        val cardBorder = if (wallpaperActive) {
            if (darkMode) wallpaperTint(0xFF424248.toInt(), 180) else wallpaperTint(Color.WHITE, 138)
        } else {
            baseBorder
        }
        val modalSurface = if (wallpaperActive) wallpaperTint(baseSurface, 245) else baseSurface
        return DeckPalette(
            pageCanvas = basePage,
            cardSurface = cardSurface,
            cardBorder = cardBorder,
            ink = if (darkMode) Color.WHITE else 0xFF0D0D0F.toInt(),
            muted = if (darkMode) 0xFF9A9AA0.toInt() else if (wallpaperActive) 0xFF4D4D54.toInt() else 0xFF66666B.toInt(),
            subtle = if (darkMode) 0xFF66666B.toInt() else if (wallpaperActive) 0xFF74747C.toInt() else 0xFF9A9AA0.toInt(),
            chipBg = when {
                darkMode -> 0xFF232327.toInt()
                wallpaperActive -> 0x11111113
                else -> 0xFFF2F2EF.toInt()
            },
            chipFg = if (darkMode) 0xFFE6E6EA.toInt() else if (wallpaperActive) 0xFF18181B.toInt() else 0xFF26262A.toInt(),
            primaryBg = if (darkMode) Color.WHITE else 0xFF111113.toInt(),
            primaryFg = if (darkMode) Color.BLACK else Color.WHITE,
            sleeveInk = if (darkMode) 0xFFF5F5F3.toInt() else 0xFF111113.toInt(),
            sleeveSub = if (darkMode) 0xADF5F5F3.toInt() else 0x9E111113.toInt(),
            sleeveDotDimAlpha = if (darkMode) 36 else 34,
            sleevePillBg = if (darkMode) 0x47000000 else 0x8FFFFFFF.toInt(),
            sleevePillFg = if (darkMode) 0xFFF5F5F3.toInt() else 0xFF111113.toInt(),
            lastCupBg = if (darkMode) Color.WHITE else 0xFF111113.toInt(),
            lastCupFg = if (darkMode) 0xFF0D0D0F.toInt() else Color.WHITE,
            modalSurface = modalSurface,
            sheenTop = if (darkMode) 0x1AFFFFFF else 0x47FFFFFF,
            sheenBottom = if (darkMode) 0x2E000000 else 0x0D000000,
            roastOn = if (darkMode) Color.WHITE else 0xFF111113.toInt(),
            roastOff = if (darkMode) 0x2EFFFFFF else 0x29111113,
        )
    }

    private fun sleeveColorFor(batchId: String): Int {
        val base = if (dark) StudioMorandiPalette.forSeedNocturnal(batchId) else StudioMorandiPalette.forSeed(batchId)
        return if (wallpaperActive) wallpaperTint(base, 240) else base
    }

    private fun buildShell() {
        val palette = resolvePalette()
        val isPhone = resources.configuration.screenWidthDp <= TodayBeanMenuLayoutPolicy.PHONE_MAX_WIDTH_DP
        val sidePad = style.dp(if (isPhone) 16 else 24)

        rootContainer = LinearLayout(this).apply {
            tag = "today-menu/root"
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.pageCanvas)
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
        installPageBackdrop(rootContainer, palette.pageCanvas)

        topChrome = LinearLayout(this).apply {
            tag = "today-menu/top-chrome"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            setPadding(sidePad, style.dp(8), sidePad, style.dp(4))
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
            letterSpacing = 0.10f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.subtle)
            }
        }
        countView = styledText(
            text = "",
            sizeSp = 12f,
            weight = 400,
            color = palette.muted,
            tag = "today-menu/count",
        ).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        leftGroup.addView(signatureView, LinearLayout.LayoutParams(-2, -2))
        leftGroup.addView(dot, LinearLayout.LayoutParams(style.dp(4), style.dp(4)).apply {
            marginStart = style.dp(10)
            marginEnd = style.dp(10)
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
        topChrome.addView(manageBtn, LinearLayout.LayoutParams(-2, style.dp(48)))
        topChrome.addView(exitBtn, LinearLayout.LayoutParams(-2, style.dp(48)).apply {
            marginStart = style.dp(2)
        })

        rootContainer.addView(topChrome, LinearLayout.LayoutParams(-1, -2))

        deckHost = FrameLayout(this).apply {
            tag = "today-menu/deck"
            clipChildren = false
            clipToPadding = false
            setPadding(sidePad, style.dp(6), sidePad, style.dp(if (isPhone) 16 else 20))
        }
        rootContainer.addView(deckHost, LinearLayout.LayoutParams(-1, 0, 1f))

        rootContainer.observeActiveWallpaper(app.pageBackgrounds) { active ->
            if (wallpaperActive != active) {
                wallpaperActive = active
                refreshTopChromeStyle()
                renderDeck()
            }
        }

        setContentView(rootContainer)
        refreshTopChromeStyle()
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
        alpha = 0.55f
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

    private fun refreshTopChromeStyle() {
        val palette = resolvePalette()
        val isPhone = resources.configuration.screenWidthDp <= TodayBeanMenuLayoutPolicy.PHONE_MAX_WIDTH_DP
        val sidePad = style.dp(if (isPhone) 16 else 24)
        signatureView.setTextColor(palette.ink)
        countView.setTextColor(palette.muted)
        if (wallpaperActive) {
            topChrome.setPadding(sidePad, style.dp(8), sidePad, style.dp(10))
            topChrome.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                TodayMenuChromeScrim.colors(dark),
            )
            if (::deckHost.isInitialized) {
                deckHost.setPadding(sidePad, style.dp(2), sidePad, style.dp(if (isPhone) 16 else 20))
            }
        } else {
            topChrome.setPadding(sidePad, style.dp(8), sidePad, style.dp(4))
            topChrome.background = null
            if (::deckHost.isInitialized) {
                deckHost.setPadding(sidePad, style.dp(6), sidePad, style.dp(if (isPhone) 16 else 20))
            }
        }
    }

    private fun reloadAndRender() {
        val inventory = app.beanInventoryResult.getOrNull()
        val sources = inventory?.batches().orEmpty().map { balance ->
            TodayBeanMenuLogic.BatchSource(
                balance = balance,
                beanMeta = app.beanMetadataFor(balance.batch.bean.id),
                batchMeta = app.beanBatchMetadataFor(balance.batch.id),
                resolvedDefaultCurveId = app.resolvedDefaultCurveIdForBean(balance.batch.bean.id),
            )
        }
        catalog = TodayBeanMenuLogic.buildCatalog(
            sources = sources,
            hiddenBatchIds = menuPrefs.hiddenBatchIds(),
        )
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
            dimAlpha = palette.sleeveDotDimAlpha,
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
        val hasHiddenEligible = catalog.eligibleItems.isNotEmpty()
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
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
        }
        val gapPx = style.dp(spec.gapDp)
        items.forEachIndexed { index, item ->
            val card = buildPhoneCard(item, index + 1, palette, spec.dotPitchSp)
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
        val gapPx = style.dp(spec.gapDp)
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val row = object : LinearLayout(this) {
            init {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                isBaselineAligned = false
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
        items.forEachIndexed { index, item ->
            val card = buildTabletCard(item, index + 1, palette, spec.dotPitchSp)
            row.addView(
                card,
                LinearLayout.LayoutParams(0, -1).apply {
                    if (index > 0) marginStart = gapPx
                },
            )
        }
        scroll.addView(row, FrameLayout.LayoutParams(-1, -1))
        deckHost.addView(scroll, FrameLayout.LayoutParams(-1, -1))
    }

    private fun renderTabletCarousel(
        items: List<TodayBeanMenuItem>,
        palette: DeckPalette,
        spec: TodayBeanMenuLayoutPolicy.Spec,
    ) {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val gapPx = style.dp(spec.gapDp)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }
        val horizontalScroll = object : HorizontalScrollView(this) {
            init {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                isFillViewport = false
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availW = MeasureSpec.getSize(widthMeasureSpec)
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

        items.forEachIndexed { index, item ->
            val card = buildTabletCard(item, index + 1, palette, spec.dotPitchSp)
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
            val hint = styledText(
                text = getString(R.string.today_menu_carousel_hint, items.size),
                sizeSp = 11f,
                weight = 400,
                color = palette.subtle,
                tag = "today-menu/carousel-hint",
            ).apply {
                gravity = Gravity.CENTER
                keepOwnBackdropTreatment()
            }
            wrapper.addView(hint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        }

        deckHost.addView(wrapper, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildTabletCard(
        item: TodayBeanMenuItem,
        displayIndex: Int,
        palette: DeckPalette,
        dotPitchSp: Float,
    ): View {
        val radiusPx = style.dp(20).toFloat()
        val sleeveColor = sleeveColorFor(item.batchId)
        val dotText = item.dotMatrixBadge(displayIndex)

        val card = object : LinearLayout(this) {
            private var sleeveRef: View? = null
            fun attachSleeve(view: View) {
                sleeveRef = view
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val sleeve = sleeveRef
                if (sleeve != null && MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
                    val totalH = MeasureSpec.getSize(heightMeasureSpec)
                    val targetSleeveH = (totalH * 0.38f).roundToInt()
                        .coerceIn(style.dp(132), style.dp(236))
                    val lp = sleeve.layoutParams as LayoutParams
                    if (lp.height != targetSleeveH) lp.height = targetSleeveH
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            tag = "today-menu/card/${item.batchId}"
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            elevation = 0f
            background = cardDrawable(palette.cardSurface, palette.cardBorder, radiusPx, palette.ink)
            clipToOutline = true
            outlineProvider = roundedOutline(radiusPx)
            keepOwnBackdropTreatment()
            contentDescription = buildCardAccessibilityDescription(item, dotText)
            setOnClickListener { showBeanDetailDialog(item, displayIndex) }
        }

        // Top Morandi Sleeve (38% height, min 132dp)
        val sleeve = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = style.dp(132)
            setPadding(style.dp(18), style.dp(16), style.dp(18), style.dp(16))
            background = MorandiSleeveDrawable(sleeveColor, palette.sheenTop, palette.sheenBottom)
        }
        val sleeveTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (item.roaster.isNotEmpty()) {
            sleeveTop.addView(
                styledText(item.roaster, 11f, 550, palette.sleeveSub).apply {
                    letterSpacing = 0.08f
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) },
            )
        } else {
            sleeveTop.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f))
        }
        BeanArchivePresentation.brewStyleLabel(this, item.brewStyleCode)?.let { brewLabel ->
            sleeveTop.addView(
                styledText(brewLabel, 10.5f, 550, palette.sleevePillFg).apply {
                    setSingleLine(true)
                    setPadding(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
                    background = GradientDrawable().apply {
                        setColor(palette.sleevePillBg)
                        cornerRadius = style.dp(999).toFloat()
                    }
                },
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        if (item.roaster.isNotEmpty() || item.brewStyleCode.isNotEmpty()) {
            sleeve.addView(sleeveTop, LinearLayout.LayoutParams(-1, -2))
        }
        sleeve.addView(Space(this), LinearLayout.LayoutParams(-1, 0, 1f))

        val sleeveBottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val dotColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val dotMatrix = StudioDotMatrixView(
            this,
            dotPitchSp = dotPitchSp,
            dotColor = palette.sleeveInk,
            alignStart = true,
            dimAlpha = palette.sleeveDotDimAlpha,
        ).apply {
            value = dotText
            tag = "today-menu/card/${item.batchId}/dot-matrix"
        }
        dotColumn.addView(dotMatrix, LinearLayout.LayoutParams(-2, -2))
        buildPhaseRow(item, palette, reserveBaselineSpace = true)?.let { phaseRow ->
            dotColumn.addView(phaseRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(7) })
        }
        sleeveBottom.addView(dotColumn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        if (item.isLastCup) {
            sleeveBottom.addView(
                lastCupTagView(palette, "today-menu/card/${item.batchId}/last-cup"),
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        sleeve.addView(sleeveBottom, LinearLayout.LayoutParams(-1, -2))
        card.attachSleeve(sleeve)
        card.addView(sleeve, LinearLayout.LayoutParams(-1, style.dp(160)))

        // Middle Porcelain Body + Bottom Terroir Footer
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(18), style.dp(18), style.dp(18), style.dp(16))
        }
        body.addView(
            styledText(item.displayName, 19f, 700, palette.ink).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(style.dp(2).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(-1, -2),
        )

        val cardFlavors = item.flavorPills.take(TodayBeanMenuLogic.MAX_CARD_FLAVOR_CHIPS)
        if (cardFlavors.isNotEmpty()) {
            val flow = ShareChipFlowLayout(this, style.dp(6), style.dp(6), maxRows = 2)
            cardFlavors.forEach { flavor ->
                flow.addView(flavorChipView(flavor, palette, compact = false))
            }
            body.addView(flow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        }

        if (item.story.isNotEmpty()) {
            body.addView(
                styledText(item.story, 12.5f, 400, palette.muted).apply {
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(style.dp(4).toFloat(), 1f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) },
            )
        }

        body.addView(Space(this), LinearLayout.LayoutParams(-1, 0, 1f))

        buildCardFooter(item, palette, compact = false)?.let { footer ->
            body.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        }

        card.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        return card
    }

    private fun buildPhoneCard(
        item: TodayBeanMenuItem,
        displayIndex: Int,
        palette: DeckPalette,
        dotPitchSp: Float,
    ): View {
        val radiusPx = style.dp(18).toFloat()
        val sleeveColor = sleeveColorFor(item.batchId)
        val dotText = item.dotMatrixBadge(displayIndex)

        val card = LinearLayout(this).apply {
            tag = "today-menu/card/${item.batchId}"
            orientation = LinearLayout.HORIZONTAL
            isClickable = true
            isFocusable = true
            elevation = 0f
            background = cardDrawable(palette.cardSurface, palette.cardBorder, radiusPx, palette.ink)
            clipToOutline = true
            outlineProvider = roundedOutline(radiusPx)
            keepOwnBackdropTreatment()
            contentDescription = buildCardAccessibilityDescription(item, dotText)
            setOnClickListener { showBeanDetailDialog(item, displayIndex) }
        }

        // Left vertical Morandi sleeve (112dp wide)
        val sleeve = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = style.dp(132)
            setPadding(style.dp(11), style.dp(12), style.dp(11), style.dp(12))
            background = MorandiSleeveDrawable(sleeveColor, palette.sheenTop, palette.sheenBottom)
        }
        if (item.roaster.isNotEmpty()) {
            sleeve.addView(
                styledText(item.roaster, 10.5f, 550, palette.sleeveSub).apply {
                    letterSpacing = 0.06f
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        }
        sleeve.addView(Space(this), LinearLayout.LayoutParams(-1, 0, 1f))
        sleeve.addView(
            StudioDotMatrixView(
                this,
                dotPitchSp = dotPitchSp,
                dotColor = palette.sleeveInk,
                alignStart = true,
                dimAlpha = palette.sleeveDotDimAlpha,
            ).apply {
                value = dotText
                tag = "today-menu/card/${item.batchId}/dot-matrix"
            },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(8) },
        )
        buildPhaseRow(item, palette, reserveBaselineSpace = !item.isLastCup)?.let { phaseRow ->
            sleeve.addView(phaseRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(6) })
        }
        if (item.isLastCup) {
            sleeve.addView(
                lastCupTagView(palette, "today-menu/card/${item.batchId}/last-cup"),
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(7) },
            )
        }
        card.addView(sleeve, LinearLayout.LayoutParams(style.dp(112), -1))

        // Right porcelain body (compact — omits long tasting story per spec)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(13), style.dp(12), style.dp(13), style.dp(12))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            styledText(item.displayName, 15.5f, 700, palette.ink).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        BeanArchivePresentation.brewStyleLabel(this, item.brewStyleCode)?.let { brewLabel ->
            titleRow.addView(
                styledText(brewLabel, 10f, 550, palette.chipFg).apply {
                    setSingleLine(true)
                    setPadding(style.dp(7), style.dp(2), style.dp(7), style.dp(2))
                    background = GradientDrawable().apply {
                        setColor(palette.chipBg)
                        cornerRadius = style.dp(999).toFloat()
                    }
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(6) },
            )
        }
        body.addView(titleRow, LinearLayout.LayoutParams(-1, -2))

        val cardFlavors = item.flavorPills.take(TodayBeanMenuLogic.MAX_CARD_FLAVOR_CHIPS)
        if (cardFlavors.isNotEmpty()) {
            val flow = ShareChipFlowLayout(this, style.dp(5), style.dp(5), maxRows = 2)
            cardFlavors.forEach { flavor ->
                flow.addView(flavorChipView(flavor, palette, compact = true))
            }
            body.addView(flow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(7) })
        }

        body.addView(Space(this), LinearLayout.LayoutParams(-1, 0, 1f))

        buildCardFooter(item, palette, compact = true)?.let { footer ->
            body.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        }
        card.addView(body, LinearLayout.LayoutParams(0, -1, 1f))
        return card
    }

    private fun buildPhaseRow(
        item: TodayBeanMenuItem,
        palette: DeckPalette,
        reserveBaselineSpace: Boolean = false,
    ): View? {
        val visibilityState = TodayBeanMenuLogic.phaseRowVisibility(item.hasMenuPhase, reserveBaselineSpace)
        if (visibilityState == TodayBeanMenuLogic.PhaseRowVisibility.GONE) return null
        val isPlaceholder = visibilityState == TodayBeanMenuLogic.PhaseRowVisibility.INVISIBLE_PLACEHOLDER
        val label = if (isPlaceholder) " " else (phaseLabelForMenu(item) ?: return null)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (isPlaceholder) {
                visibility = View.INVISIBLE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }
        val dotSize = style.dp(6)
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                when (item.phase) {
                    BeanMetadataStore.BeanPhase.RESTING -> {
                        setColor(Color.TRANSPARENT)
                        setStroke(style.dp(1).coerceAtLeast(1), palette.sleeveInk)
                    }
                    BeanMetadataStore.BeanPhase.DECLINE -> {
                        setColor(wallpaperTint(palette.sleeveInk, 102))
                    }
                    else -> {
                        setColor(palette.sleeveInk)
                    }
                }
            }
        }
        row.addView(dot, LinearLayout.LayoutParams(dotSize, dotSize).apply { marginEnd = style.dp(5) })
        row.addView(
            styledText(label, 11f, 500, palette.sleeveSub).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                if (isPlaceholder) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        return row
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

    private fun buildCardFooter(
        item: TodayBeanMenuItem,
        palette: DeckPalette,
        compact: Boolean,
    ): View? {
        val terroir = item.terroirLine
        val roastLabel = BeanArchivePresentation.roastLevelLabel(this, item.roastLevel)
        val agtronText = item.agtron?.let { "#$it" }
        val roastLine = listOfNotNull(roastLabel, agtronText).joinToString(" ")
        val hasRoastDots = item.roastLevelIndex >= 0
        if (terroir.isEmpty() && roastLine.isEmpty() && !hasRoastDots) return null

        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        foot.addView(
            View(this).apply { setBackgroundColor(palette.cardBorder) },
            LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)).apply {
                bottomMargin = style.dp(if (compact) 7 else 10)
            },
        )
        if (terroir.isNotEmpty()) {
            foot.addView(
                styledText(terroir, if (compact) 11f else 11.5f, 400, palette.muted).apply {
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        }
        if (roastLine.isNotEmpty() || hasRoastDots) {
            val roastRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (roastLine.isNotEmpty()) {
                roastRow.addView(
                    styledText(roastLine, if (compact) 10.5f else 11f, 400, palette.subtle).apply {
                        fontFeatureSettings = "tnum"
                        setSingleLine(true)
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) },
                )
            } else {
                roastRow.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f))
            }
            if (hasRoastDots) {
                roastRow.addView(
                    RoastScaleMicroView(this, style, item.roastLevelIndex),
                    LinearLayout.LayoutParams(-2, -2),
                )
            }
            foot.addView(
                roastRow,
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (terroir.isNotEmpty()) topMargin = style.dp(if (compact) 5 else 6)
                },
            )
        }
        return foot
    }

    private fun flavorChipView(text: String, palette: DeckPalette, compact: Boolean): TextView =
        styledText(
            text = text,
            sizeSp = if (compact) 11f else 12f,
            weight = 500,
            color = palette.chipFg,
        ).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(
                style.dp(if (compact) 8 else 10),
                style.dp(if (compact) 3 else 4),
                style.dp(if (compact) 8 else 10),
                style.dp(if (compact) 3 else 4),
            )
            background = GradientDrawable().apply {
                setColor(palette.chipBg)
                cornerRadius = style.dp(999).toFloat()
            }
        }

    private fun lastCupTagView(palette: DeckPalette, tag: String): TextView =
        styledText(
            text = getString(R.string.today_menu_last_cup),
            sizeSp = 10f,
            weight = 700,
            color = palette.lastCupFg,
            tag = tag,
        ).apply {
            letterSpacing = 0.03f
            setSingleLine(true)
            setPadding(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
            background = GradientDrawable().apply {
                setColor(palette.lastCupBg)
                cornerRadius = style.dp(999).toFloat()
            }
        }

    private fun buildCardAccessibilityDescription(item: TodayBeanMenuItem, dotText: String): String =
        listOfNotNull(
            item.displayName,
            item.roaster.takeIf { it.isNotEmpty() },
            dotText,
            phaseLabelForMenu(item),
            if (item.isLastCup) getString(R.string.today_menu_last_cup) else null,
            item.flavorPills.takeIf { it.isNotEmpty() }?.joinToString(" · "),
        ).joinToString(" · ")

    private fun showBeanDetailDialog(item: TodayBeanMenuItem, displayIndex: Int) {
        activeDetailDialog?.dismiss()
        pendingDetailBatchId = item.batchId
        val palette = resolvePalette()
        val radiusPx = style.dp(22).toFloat()
        val sleeveColor = sleeveColorFor(item.batchId)
        val dotText = item.dotMatrixBadge(displayIndex)
        val fontScale = resources.configuration.fontScale

        val sheet = LinearLayout(this).apply {
            tag = "today-menu/detail/sheet"
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(palette.modalSurface)
                cornerRadius = radiusPx
                setStroke(style.dp(1).coerceAtLeast(1), palette.cardBorder)
            }
            clipToOutline = true
            outlineProvider = roundedOutline(radiusPx)
        }

        var dialogRef: AlertDialog? = null

        // Top Morandi color band
        val band = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(22), style.dp(12), style.dp(10), style.dp(12))
            background = MorandiSleeveDrawable(sleeveColor, palette.sheenTop, palette.sheenBottom)
        }
        val bandLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bandLeft.addView(
            StudioDotMatrixView(
                this,
                dotPitchSp = TodayBeanMenuLayoutPolicy.resolvedDotPitchSp(2.7f, fontScale),
                dotColor = palette.sleeveInk,
                alignStart = true,
                dimAlpha = palette.sleeveDotDimAlpha,
            ).apply { value = dotText },
            LinearLayout.LayoutParams(-2, -2),
        )
        val bandMeta = listOfNotNull(
            phaseLabelForMenu(item),
            BeanArchivePresentation.brewStyleLabel(this, item.brewStyleCode),
        ).joinToString(" · ")
        if (bandMeta.isNotEmpty()) {
            bandLeft.addView(
                styledText(bandMeta, 12f, 550, palette.sleeveSub).apply {
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(10) },
            )
        }
        if (item.isLastCup) {
            bandLeft.addView(
                lastCupTagView(palette, "today-menu/detail/last-cup"),
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) },
            )
        }
        band.addView(bandLeft, LinearLayout.LayoutParams(0, -2, 1f))
        band.addView(
            closeCircleButton(
                fg = palette.sleeveInk,
                bg = palette.sleevePillBg,
                tag = "today-menu/detail/close",
            ) { dialogRef?.dismiss() },
            LinearLayout.LayoutParams(style.dp(48), style.dp(48)),
        )
        sheet.addView(band, LinearLayout.LayoutParams(-1, -2))

        // Scrollable detail body
        val scrollBody = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(22), style.dp(18), style.dp(22), style.dp(14))
        }
        body.addView(
            styledText(item.displayName, 21f, 700, palette.ink).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2),
        )

        if (item.flavorPills.isNotEmpty()) {
            val flow = ShareChipFlowLayout(this, style.dp(6), style.dp(6))
            item.flavorPills.forEach { flavor ->
                flow.addView(flavorChipView(flavor, palette, compact = false))
            }
            body.addView(flow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        }

        val detailStory = item.detailStory
        if (detailStory.isNotEmpty()) {
            body.addView(
                styledText(detailStory, 13.5f, 400, palette.muted).apply {
                    setLineSpacing(style.dp(4).toFloat(), 1f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) },
            )
        }

        val specs = buildDetailSpecs(item)
        if (specs.isNotEmpty()) {
            val grid = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, style.dp(12), 0, style.dp(12))
            }
            body.addView(
                View(this).apply { setBackgroundColor(palette.cardBorder) },
                LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)).apply { topMargin = style.dp(14) },
            )
            val cols = if (resources.configuration.screenWidthDp < 440) 2 else 3
            specs.chunked(cols).forEachIndexed { rowIndex, rowSpecs ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                }
                rowSpecs.forEachIndexed { colIdx, (k, v) ->
                    val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    cell.addView(styledText(k, 10.5f, 400, palette.subtle), LinearLayout.LayoutParams(-1, -2))
                    cell.addView(
                        styledText(v, 13f, 500, palette.ink).apply {
                            fontFeatureSettings = "tnum"
                        },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) },
                    )
                    row.addView(
                        cell,
                        LinearLayout.LayoutParams(0, -2, 1f).apply {
                            if (colIdx > 0) marginStart = style.dp(12)
                        },
                    )
                }
                if (rowSpecs.size < cols) {
                    repeat(cols - rowSpecs.size) {
                        row.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                            marginStart = style.dp(12)
                        })
                    }
                }
                grid.addView(
                    row,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        if (rowIndex > 0) topMargin = style.dp(10)
                    },
                )
            }
            body.addView(grid, LinearLayout.LayoutParams(-1, -2))
            body.addView(
                View(this).apply { setBackgroundColor(palette.cardBorder) },
                LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)),
            )
        }

        scrollBody.addView(body, FrameLayout.LayoutParams(-1, -2))
        sheet.addView(scrollBody, LinearLayout.LayoutParams(-1, 0, 1f))

        // Fixed bottom CTA footer
        val isNarrow = resources.configuration.screenWidthDp < 460
        val foot = LinearLayout(this).apply {
            orientation = if (isNarrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (isNarrow) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            setPadding(style.dp(22), style.dp(12), style.dp(22), style.dp(20))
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
            foot.addView(cta, LinearLayout.LayoutParams(-1, style.dp(52)))
            foot.addView(
                hintText.apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) },
            )
        } else {
            foot.addView(hintText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
            foot.addView(cta, LinearLayout.LayoutParams(-2, style.dp(52)))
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
        showImmersiveDialog(dialog, maxWidthDp = 520, dimAmount = 0.36f, allowImeInput = false)
        activeDetailDialog = dialog
    }

    private fun buildDetailSpecs(item: TodayBeanMenuItem): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        if (item.roaster.isNotEmpty()) {
            out += getString(R.string.bean_v3_roaster) to item.roaster
        }
        val originAlt = item.originAndAltitude
        if (originAlt.isNotEmpty()) {
            out += getString(R.string.today_menu_spec_origin_altitude) to originAlt
        }
        if (item.process.isNotEmpty()) {
            out += getString(R.string.bean_v3_process) to item.process
        }
        if (item.variety.isNotEmpty()) {
            out += getString(R.string.bean_v3_variety) to item.variety
        }
        val roastLabel = BeanArchivePresentation.roastLevelLabel(this, item.roastLevel)
        val agtron = item.agtron?.let { "#$it" }
        val roastCombined = listOfNotNull(roastLabel, agtron).joinToString(" · ")
        if (roastCombined.isNotEmpty()) {
            out += getString(R.string.bean_v3_roast_level) to roastCombined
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

    private fun showManageDialog() {
        activeManageDialog?.dismiss()
        val palette = resolvePalette()
        val radiusPx = style.dp(20).toFloat()

        val sheet = LinearLayout(this).apply {
            tag = "today-menu/manage/sheet"
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            setPadding(style.dp(20), style.dp(16), style.dp(20), style.dp(18))
            background = GradientDrawable().apply {
                setColor(palette.modalSurface)
                cornerRadius = radiusPx
                setStroke(style.dp(1).coerceAtLeast(1), palette.cardBorder)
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
                bg = palette.chipBg,
                tag = "today-menu/manage/close",
            ) { dialogRef?.dismiss() },
            LinearLayout.LayoutParams(style.dp(48), style.dp(48)),
        )
        sheet.addView(header, LinearLayout.LayoutParams(-1, -2))

        sheet.addView(
            styledText(getString(R.string.today_menu_manage_signature_label), 11.5f, 400, palette.subtle),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) },
        )
        val signatureInput = EditText(this).apply {
            tag = "today-menu/manage/signature-input"
            hint = TodayMenuPreferences.DEFAULT_BAR_SIGNATURE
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
            setText(menuPrefs.barSignature())
            setSelection(text.length)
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
        if (catalog.eligibleItems.isEmpty()) {
            listCol.addView(
                styledText(getString(R.string.today_menu_manage_no_eligible), 13f, 400, palette.muted).apply {
                    setPadding(0, style.dp(12), 0, style.dp(12))
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        } else {
            catalog.eligibleItems.forEachIndexed { idx, item ->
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
                        setColor(
                            if (dark) StudioMorandiPalette.forSeedNocturnal(item.batchId)
                            else StudioMorandiPalette.forSeed(item.batchId),
                        )
                    }
                }
                val label = styledText(item.displayName, 13.5f, 550, palette.ink).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                val check = CheckBox(this).apply {
                    isChecked = item.batchId !in hiddenSet
                    buttonTintList = ColorStateList.valueOf(palette.primaryBg)
                    contentDescription = item.displayName
                    setOnCheckedChangeListener { _, checked ->
                        val nextHidden = menuPrefs.setBatchHidden(item.batchId, hidden = !checked)
                        hiddenSet.clear()
                        hiddenSet.addAll(nextHidden)
                        reloadAndRender()
                    }
                }
                row.setOnClickListener { check.toggle() }
                row.addView(dot, LinearLayout.LayoutParams(style.dp(10), style.dp(10)).apply {
                    marginEnd = style.dp(10)
                })
                row.addView(label, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
                row.addView(check, LinearLayout.LayoutParams(-2, -2))
                listCol.addView(
                    row,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        if (idx > 0) topMargin = style.dp(8)
                    },
                )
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
        showImmersiveDialog(dialog, maxWidthDp = 440, dimAmount = 0.36f, allowImeInput = true)
        activeManageDialog = dialog
    }

    private fun showImmersiveDialog(
        dialog: AlertDialog,
        maxWidthDp: Int,
        dimAmount: Float,
        allowImeInput: Boolean,
    ) {
        // Keep the dialog window non-focusable during initial attach so WindowManager does not
        // flash the system navigation/gesture bar before the dialog applies immersive insets.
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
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
        wrapper.addView(circle, FrameLayout.LayoutParams(style.dp(32), style.dp(32), Gravity.CENTER))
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
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = TaskTypography.face(context, 700)
        setTextColor(if (primary) palette.primaryFg else palette.ink)
        minHeight = style.dp(48)
        minimumHeight = style.dp(48)
        setPadding(style.dp(22), style.dp(8), style.dp(22), style.dp(8))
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

    /** Morandi glaze background with subtle diagonal matte-paper sheen (zero Gaussian blur). */
    private class MorandiSleeveDrawable(
        private val baseColor: Int,
        private val sheenTop: Int,
        private val sheenBottom: Int,
    ) : Drawable() {
        private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = baseColor }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var cachedW = -1
        private var cachedH = -1

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            rect.set(b)
            canvas.drawRect(rect, basePaint)
            if (b.width() != cachedW || b.height() != cachedH) {
                cachedW = b.width()
                cachedH = b.height()
                sheenPaint.shader = LinearGradient(
                    rect.left,
                    rect.top,
                    rect.right,
                    rect.bottom,
                    intArrayOf(sheenTop, Color.TRANSPARENT, sheenBottom),
                    floatArrayOf(0f, 0.56f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(rect, sheenPaint)
        }

        override fun setAlpha(alpha: Int) {
            basePaint.alpha = alpha
            sheenPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            basePaint.colorFilter = colorFilter
            sheenPaint.colorFilter = colorFilter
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
