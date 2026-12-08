package io.openhoyi.mobile

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat

internal data class SystemBarInsets(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
) {
    companion object {
        val ZERO = SystemBarInsets()
    }
}

internal data class TaskPageFrameInsetLayout(
    val rail: SystemBarInsets,
    val topBar: SystemBarInsets,
    val bottomNav: SystemBarInsets,
    val content: SystemBarInsets,
)

/** Routes system bar, cutout, and IME insets so navigation chrome and page backdrops extend edge-to-edge. */
internal object TaskPageFrameInsetPolicy {
    fun resolve(
        mode: TaskNavigationMode,
        secondaryPage: Boolean,
        hasShellStatus: Boolean,
        bars: SystemBarInsets,
        imeBottom: Int = 0,
        bottomNavHeight: Int = 0,
        rtl: Boolean = false,
    ): TaskPageFrameInsetLayout {
        val safeImeBottom = imeBottom.coerceAtLeast(0)
        val safeBottomNavHeight = bottomNavHeight.coerceAtLeast(0)
        if (secondaryPage) {
            return TaskPageFrameInsetLayout(
                rail = SystemBarInsets.ZERO,
                topBar = SystemBarInsets.ZERO,
                bottomNav = SystemBarInsets.ZERO,
                content = SystemBarInsets(
                    left = bars.left,
                    top = bars.top,
                    right = bars.right,
                    bottom = maxOf(bars.bottom, safeImeBottom),
                ),
            )
        }
        return when (mode) {
            TaskNavigationMode.RAIL -> TaskPageFrameInsetLayout(
                rail = SystemBarInsets(
                    left = if (rtl) 0 else bars.left,
                    top = bars.top,
                    right = if (rtl) bars.right else 0,
                    bottom = bars.bottom,
                ),
                topBar = SystemBarInsets.ZERO,
                bottomNav = SystemBarInsets.ZERO,
                content = SystemBarInsets(
                    left = if (rtl) bars.left else 0,
                    top = bars.top,
                    right = if (rtl) 0 else bars.right,
                    bottom = maxOf(bars.bottom, safeImeBottom),
                ),
            )
            TaskNavigationMode.BOTTOM -> TaskPageFrameInsetLayout(
                rail = SystemBarInsets.ZERO,
                topBar = if (hasShellStatus) {
                    SystemBarInsets(left = bars.left, top = bars.top, right = bars.right, bottom = 0)
                } else {
                    SystemBarInsets.ZERO
                },
                bottomNav = SystemBarInsets(
                    left = bars.left,
                    top = 0,
                    right = bars.right,
                    bottom = bars.bottom,
                ),
                content = SystemBarInsets(
                    left = bars.left,
                    top = if (hasShellStatus) 0 else bars.top,
                    right = bars.right,
                    bottom = if (safeImeBottom > 0) {
                        (safeImeBottom - safeBottomNavHeight).coerceAtLeast(0)
                    } else {
                        0
                    },
                ),
            )
        }
    }
}

/** Unified transparent Edge-to-Edge window chrome matching the active in-app dark/light appearance. */
internal object EdgeToEdgeWindow {
    private const val API_26_LIGHT_NAV_SCRIM = 0x4D000000

    fun apply(activity: Activity, dark: Boolean) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        run {
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.clearFlags(
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
                    WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION,
            )
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = if (Build.VERSION.SDK_INT < 27 && !dark) {
                API_26_LIGHT_NAV_SCRIM
            } else {
                Color.TRANSPARENT
            }
        }
        if (Build.VERSION.SDK_INT >= 28) {
            window.navigationBarDividerColor = Color.TRANSPARENT
            val cutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (window.attributes.layoutInDisplayCutoutMode != cutoutMode) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = cutoutMode
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
    }

    fun extractSystemBarInsets(insets: WindowInsets): SystemBarInsets =
        if (Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            SystemBarInsets(bars.left, bars.top, bars.right, bars.bottom)
        } else {
            @Suppress("DEPRECATION")
            SystemBarInsets(
                insets.systemWindowInsetLeft,
                insets.systemWindowInsetTop,
                insets.systemWindowInsetRight,
                insets.systemWindowInsetBottom,
            )
        }

    fun extractImeBottom(insets: WindowInsets): Int =
        if (Build.VERSION.SDK_INT >= 30) {
            insets.getInsets(WindowInsets.Type.ime()).bottom
        } else {
            0
        }

    fun applyPaddingPreservingBase(view: View, insets: SystemBarInsets) {
        val base = (view.getTag(R.id.edge_to_edge_base_padding) as? SystemBarInsets)
            ?: SystemBarInsets(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom).also {
                view.setTag(R.id.edge_to_edge_base_padding, it)
            }
        val left = base.left + insets.left
        val top = base.top + insets.top
        val right = base.right + insets.right
        val bottom = base.bottom + insets.bottom
        if (view.paddingLeft != left || view.paddingTop != top ||
            view.paddingRight != right || view.paddingBottom != bottom
        ) {
            view.setPadding(left, top, right, bottom)
        }
    }
}
