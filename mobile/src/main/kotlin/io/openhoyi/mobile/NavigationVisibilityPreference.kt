package io.openhoyi.mobile

import android.content.Context
import android.content.SharedPreferences
import android.widget.LinearLayout

/**
 * Pure visibility state for optional top-level navigation tabs.
 * Defaults keep both Beans and Scale visible; core pages (Home, Curves, History, Settings)
 * can never be hidden so Settings remains reachable.
 */
internal data class NavigationVisibility(
    val showBeans: Boolean = true,
    val showScale: Boolean = true,
) {
    fun isVisible(destination: TaskDestination): Boolean = when (destination) {
        TaskDestination.BEANS -> showBeans
        TaskDestination.SCALE -> showScale
        TaskDestination.BREW,
        TaskDestination.CURVES,
        TaskDestination.HISTORY,
        TaskDestination.SETTINGS -> true
    }

    fun visiblePrimary(): List<TaskDestination> = TaskNavigationModel.primary.filter(::isVisible)

    fun visibleTools(): List<TaskDestination> = TaskNavigationModel.tools.filter(::isVisible)

    fun visibleAll(): List<TaskDestination> = visiblePrimary() + visibleTools()

    fun visible(includeTools: Boolean): List<TaskDestination> =
        if (includeTools) visibleAll() else visiblePrimary()
}

/** Persists whether optional Beans and Scale destinations appear in the navigation bar. */
internal class NavigationVisibilityPreference(context: Context) {
    private companion object {
        const val PREFERENCES = "navigation_visibility"
        const val SHOW_BEANS = "show_beans"
        const val SHOW_SCALE = "show_scale"
    }

    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun read(): NavigationVisibility = NavigationVisibility(
        showBeans = preferences.getBoolean(SHOW_BEANS, true),
        showScale = preferences.getBoolean(SHOW_SCALE, true),
    )

    var showBeans: Boolean
        get() = preferences.getBoolean(SHOW_BEANS, true)
        set(value) {
            preferences.edit().putBoolean(SHOW_BEANS, value).apply()
        }

    var showScale: Boolean
        get() = preferences.getBoolean(SHOW_SCALE, true)
        set(value) {
            preferences.edit().putBoolean(SHOW_SCALE, value).apply()
        }

    fun observe(onChange: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == SHOW_BEANS || key == SHOW_SCALE) onChange()
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}

internal fun Context.navigationVisibility(): NavigationVisibility =
    NavigationVisibilityPreference(this).read()

/** Shared settings card for toggling optional Beans and Scale navigation tabs. */
internal class NavigationVisibilityPreferencesCard(
    activity: ThemedActivity,
    parent: LinearLayout,
    visual: SettingsVisualStyle,
    embedded: Boolean = false,
) {
    private val preference = NavigationVisibilityPreference(activity)
    private val style = visual.palette
    private var syncing = false
    private val beansSwitch: HoyiSwitch
    private val scaleSwitch: HoyiSwitch
    private var stopObserver: (() -> Unit)? = null

    init {
        val container = if (embedded) {
            settingsAppearanceSurface(style).also {
                it.tag = "product/settings/nav/card"
                style.add(parent, it, 8)
            }
        } else {
            style.column("product/settings/nav/card").also { style.add(parent, it, 8) }
        }
        style.add(container, style.text(activity.getString(R.string.settings_nav_visibility_title),
            TaskProductVisualStyle.action, "product/settings/nav/title"))
        style.add(container, style.text(activity.getString(R.string.settings_nav_visibility_hint),
            TaskProductVisualStyle.auxiliary, "product/settings/nav/hint", secondary = true), 4)
        val initial = preference.read()
        beansSwitch = HoyiSwitch(activity).apply {
            text = activity.getString(R.string.settings_nav_show_beans)
            isChecked = initial.showBeans
            tag = "product/settings/nav/show-beans"
            visual.switch(this, 52)
            setOnCheckedChangeListener { _, checked ->
                if (!syncing && preference.showBeans != checked) preference.showBeans = checked
            }
        }
        style.add(container, beansSwitch, 4)
        settingsDivider(activity, container, visual)
        scaleSwitch = HoyiSwitch(activity).apply {
            text = activity.getString(R.string.settings_nav_show_scale)
            isChecked = initial.showScale
            tag = "product/settings/nav/show-scale"
            visual.switch(this, 52)
            setOnCheckedChangeListener { _, checked ->
                if (!syncing && preference.showScale != checked) preference.showScale = checked
            }
        }
        style.add(container, scaleSwitch)
        stopObserver = preference.observe(::refresh)
    }

    fun refresh() {
        val state = preference.read()
        syncing = true
        if (beansSwitch.isChecked != state.showBeans) beansSwitch.isChecked = state.showBeans
        if (scaleSwitch.isChecked != state.showScale) scaleSwitch.isChecked = state.showScale
        syncing = false
    }

    fun close() {
        stopObserver?.invoke()
        stopObserver = null
    }
}
