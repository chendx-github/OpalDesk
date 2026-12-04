package io.github.lengsukq.opaldesk.prefs

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class DesktopThemeScheme(
    val id: String, val name: String, val themeMode: Int, val wallpaperPreset: Int,
    val customWallpaper: Boolean, val accent: DesktopAccent, val icons: DesktopIconStyle,
    val glassStyle: DockGlassStyle, val dockOpacity: Float,
)

/** Independent theme snapshots. Wallpaper files are copied, not linked to the active wallpaper. */
object DesktopThemeSchemeStore {
    const val LIMIT = 12
    private val lock = Any()
    private val state = MutableStateFlow<List<DesktopThemeScheme>>(emptyList())
    private var hydrated = false
    val schemes = state.asStateFlow()
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("desktop_theme_schemes_v1", Context.MODE_PRIVATE)
    private fun wallpaper(ctx: Context, id: String) = File(ctx.applicationContext.filesDir, "opal_theme_scheme_${id}.jpg")

    fun hydrate(ctx: Context) = synchronized(lock) {
        if (hydrated) return@synchronized
        val array = runCatching { JSONArray(prefs(ctx).getString("schemes", "[]")) }.getOrDefault(JSONArray())
        state.value = (0 until array.length()).mapNotNull { i ->
            runCatching {
                val o = array.getJSONObject(i)
                val id = UUID.fromString(o.getString("id")).toString()
                DesktopThemeScheme(id, o.getString("name").take(60), o.getInt("theme").coerceIn(0,2),
                    o.getInt("preset").coerceIn(0,3), o.getBoolean("custom"), DesktopAccent.valueOf(o.getString("accent")),
                    DesktopIconStyle.valueOf(o.getString("icons")), DockGlassStyle.valueOf(o.getString("glass")),
                    o.getDouble("opacity").toFloat().coerceIn(0f, 1f))
            }.getOrNull()
        }.distinctBy { it.id }.take(LIMIT)
        hydrated = true
    }

    private fun persist(ctx: Context, next: List<DesktopThemeScheme>): Boolean {
        val array = JSONArray()
        next.forEach { s -> array.put(JSONObject().put("id", s.id).put("name", s.name)
            .put("theme", s.themeMode).put("preset", s.wallpaperPreset).put("custom", s.customWallpaper)
            .put("accent", s.accent.name).put("icons", s.icons.name).put("glass", s.glassStyle.name).put("opacity", s.dockOpacity.toDouble())) }
        if (!prefs(ctx).edit().putString("schemes", array.toString()).commit()) return false
        state.value = next
        return true
    }

    /** Call from IO dispatcher. */
    fun save(ctx: Context, name: String): Boolean = synchronized(lock) {
        hydrate(ctx)
        val label = name.trim().take(60)
        if (label.isBlank() || state.value.size >= LIMIT) return@synchronized false
        val id = UUID.randomUUID().toString()
        val path = AppPrefs.customWallpaperPathFlow.value
        val config = DesktopThemePrefs.observe(ctx).value
        val dock = DockCustomizationStore.observe(ctx).value
        val file = wallpaper(ctx, id)
        if (path.isNotBlank()) {
            if (!runCatching { File(path).copyTo(file, overwrite = false); file.length() > 0 }.getOrDefault(false)) {
                file.delete()
                return@synchronized false
            }
        }
        val scheme = DesktopThemeScheme(id, label, AppPrefs.themeModeFlow.value, AppPrefs.wallpaperPresetFlow.value,
            path.isNotBlank(), config.accent, config.iconStyle, dock.glassStyle, AppPrefs.dockOpacityFlow.value)
        if (!persist(ctx, state.value + scheme)) { file.delete(); return@synchronized false }
        true
    }

    fun apply(ctx: Context, id: String): Boolean = synchronized(lock) {
        hydrate(ctx)
        val s = state.value.firstOrNull { it.id == id } ?: return@synchronized false
        if (s.customWallpaper) {
            val file = wallpaper(ctx, s.id)
            if (!file.isFile || WallpaperStorage.importWallpaperFromUri(ctx, Uri.fromFile(file)) == null) return@synchronized false
        } else AppPrefs.clearCustomWallpaper(ctx)
        AppPrefs.setWallpaperPreset(ctx, s.wallpaperPreset)
        AppPrefs.setThemeMode(ctx, s.themeMode)
        DesktopThemePrefs.update(ctx) { it.copy(accent = s.accent, iconStyle = s.icons) }
        DockCustomizationStore.update(ctx) { it.copy(glassStyle = s.glassStyle) }
        AppPrefs.setDockOpacity(ctx, s.dockOpacity)
        true
    }

    fun rename(ctx: Context, id: String, name: String): Boolean = synchronized(lock) {
        hydrate(ctx)
        val label = name.trim().take(60)
        if (label.isBlank() || state.value.none { it.id == id }) return@synchronized false
        persist(ctx, state.value.map { if (it.id == id) it.copy(name = label) else it })
    }

    fun remove(ctx: Context, id: String): Boolean = synchronized(lock) {
        hydrate(ctx)
        if (state.value.none { it.id == id } || !persist(ctx, state.value.filterNot { it.id == id })) return@synchronized false
        wallpaper(ctx, id).delete()
        true
    }
}
