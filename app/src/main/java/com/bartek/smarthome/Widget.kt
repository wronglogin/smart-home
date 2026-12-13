package com.bartek.smarthome

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * One button on the home-screen widget: a Home Assistant entity, or "all lights in an area".
 * type = "entity" | "area"; icon = key from [WidgetIcons].
 */
data class WidgetTile(
    val type: String,
    val id: String,
    val name: String,
    val icon: String,
    val confirmOff: Boolean = false,
    /** Entity whose state the tile shows (empty = [id]); e.g. binary_sensor.komputer_wlaczony. */
    val stateId: String = "",
    /** Own action like on the dashboard button ("script.komputer_przelacz"); empty = switch [id] on/off. */
    val svc: String = "",
    /** JSON data for [svc] (entity_id etc.). */
    val sdata: String = "",
) {
    val isArea: Boolean get() = type == "area"
    val domain: String get() = if (isArea) "light" else id.substringBefore(".")
    val stateEntity: String get() = stateId.ifBlank { id }
    val key: String get() = if (isArea) "area:$id" else "entity:$stateEntity"
    /** Scripts, scenes and buttons have no on/off – a tap just runs them. */
    val isAction: Boolean get() = !isArea && svc.isBlank() && stateId.isBlank() && domain in setOf("script", "scene", "button", "input_button")

    fun toJson(): JSONObject = JSONObject().put("t", type).put("id", id).put("n", name).put("i", icon).put("c", confirmOff)
        .put("s", stateId).put("sv", svc).put("sd", sdata)

    companion object {
        fun from(o: JSONObject) = WidgetTile(
            o.optString("t", "entity"), o.optString("id"), o.optString("n"), o.optString("i"), o.optBoolean("c", false),
            o.optString("s"), o.optString("sv"), o.optString("sd"),
        )
    }
}

/** Icons for the tiles (drawable + colour used when the device is on). */
object WidgetIcons {
    data class Icon(val key: String, val res: Int, val accent: Int)

    val all = listOf(
        Icon("bulb", R.drawable.ic_w_bulb, 0xFFFFC107.toInt()),
        Icon("sofa", R.drawable.ic_w_sofa, 0xFFFFC107.toInt()),
        Icon("bed", R.drawable.ic_w_bed, 0xFFFFC107.toInt()),
        Icon("kitchen", R.drawable.ic_w_kitchen, 0xFFFFC107.toInt()),
        Icon("tree", R.drawable.ic_w_tree, 0xFF66BB6A.toInt()),
        Icon("pc", R.drawable.ic_w_pc, 0xFF4FC3F7.toInt()),
        Icon("tv", R.drawable.ic_w_tv, 0xFF9FA8DA.toInt()),
        Icon("plug", R.drawable.ic_w_plug, 0xFFFFC107.toInt()),
        Icon("blinds", R.drawable.ic_w_blinds, 0xFFA1887F.toInt()),
        Icon("play", R.drawable.ic_w_play, 0xFFA8C7FA.toInt()),
        Icon("power", R.drawable.ic_w_power, 0xFFA8C7FA.toInt()),
    )

    fun get(key: String): Icon = all.firstOrNull { it.key == key } ?: all.last()

    /** Picks an icon from the domain and the name. */
    fun guess(domain: String, name: String, id: String): String {
        val s = (name + " " + id).lowercase()
        return when {
            "choink" in s || "tree" in s -> "tree"
            "sofa" in s || "salon" in s -> "sofa"
            "bed" in s || "sypial" in s -> "bed"
            "kitchen" in s || "kuchni" in s || "silverware" in s -> "kitchen"
            "komputer" in s || " pc" in " $s" || "computer" in s -> "pc"
            domain == "media_player" || "tv" in s || "telewiz" in s -> "tv"
            domain == "light" || "światł" in s || "lamp" in s -> "bulb"
            domain == "cover" -> "blinds"
            domain in setOf("script", "scene", "button", "input_button") -> "play"
            domain == "switch" -> "plug"
            else -> "power"
        }
    }
}

/** Saved widget setup and last known states (in the app's normal settings). */
object WidgetStore {
    private const val K_STATES = "widget_states"
    private const val K_LAST = "widget_last"

    fun tiles(store: Store, widgetId: Int): List<WidgetTile> = parse(store.get("widget:$widgetId"))

    fun lastUsed(store: Store): List<WidgetTile> = parse(store.get(K_LAST))

    fun save(store: Store, widgetId: Int, list: List<WidgetTile>) {
        val a = JSONArray()
        list.forEach { a.put(it.toJson()) }
        store.set("widget:$widgetId", a.toString())
        store.set(K_LAST, a.toString())
    }

    fun remove(store: Store, widgetId: Int) = store.remove("widget:$widgetId")

    private fun parse(s: String): List<WidgetTile> = try {
        val a = JSONArray(s.ifBlank { "[]" })
        (0 until a.length()).map { WidgetTile.from(a.getJSONObject(it)) }
    } catch (e: Exception) {
        emptyList()
    }

    fun states(store: Store): Map<String, String> = try {
        val o = JSONObject(store.get(K_STATES).ifBlank { "{}" })
        o.keys().asSequence().associateWith { o.optString(it) }
    } catch (e: Exception) {
        emptyMap()
    }

    fun putStates(store: Store, m: Map<String, String>) {
        val o = JSONObject()
        (states(store) + m).forEach { (k, v) -> o.put(k, v) }
        store.set(K_STATES, o.toString())
    }

    fun isOn(t: WidgetTile, state: String?): Boolean {
        if (state == null || t.isAction) return false
        if (t.isArea) return (state.trim().toIntOrNull() ?: 0) > 0
        return when (state) {
            "off", "standby", "unavailable", "unknown", "closed", "" -> false
            else -> true
        }
    }

    fun label(t: WidgetTile, state: String?): String {
        if (t.isAction) return if (t.domain == "scene") "Aktywuj" else "Uruchom"
        if (state == null) return "…"
        if (t.isArea) {
            val n = state.trim().toIntOrNull() ?: return "Niedostępne"
            return if (n > 1) "Włączone ($n)" else if (n == 1) "Włączone" else "Wyłączone"
        }
        return when (state) {
            "unavailable" -> "Niedostępne"
            "unknown" -> "Nieznany"
            "on" -> "Włączone"
            "off" -> "Wyłączone"
            "standby" -> "Uśpiony"
            "playing" -> "Odtwarza"
            "paused" -> "Pauza"
            "idle" -> "Włączony"
            "open" -> "Otwarte"
            "closed" -> "Zamknięte"
            "opening" -> "Otwiera się"
            "closing" -> "Zamyka się"
            else -> state
        }
    }
}

/** Talks to Home Assistant for the widget. */
object WidgetActions {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun allTiles(ctx: Context, store: Store): List<WidgetTile> {
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = mgr.getAppWidgetIds(ComponentName(ctx, RozanaWidget::class.java))
        return ids.flatMap { WidgetStore.tiles(store, it) }.distinctBy { it.key }
    }

    /** Fetches the states of the given tiles (all widgets when null) in one request and saves them. */
    suspend fun fetch(ctx: Context, only: List<WidgetTile>? = null) {
        val store = Store(ctx)
        val ha = HomeAssistantSource(store)
        if (!ha.isConfigured()) return
        val tiles = (only ?: allTiles(ctx, store)).filter { !it.isAction }.distinctBy { it.key }
        if (tiles.isEmpty()) return
        val tpl = StringBuilder()
        for (t in tiles) {
            tpl.append(t.key).append('=')
            if (t.isArea) tpl.append("{{ area_entities('").append(t.id).append("') | select('search', '^light[.]') | select('is_state', 'on') | list | count }}")
            else tpl.append("{{ states('").append(t.stateEntity).append("') }}")
            tpl.append('\n')
        }
        val out = ha.render(tpl.toString())
        val m = out.lines().mapNotNull { l ->
            val i = l.indexOf('=')
            if (i <= 0) null else l.substring(0, i).trim() to l.substring(i + 1).trim()
        }.toMap()
        WidgetStore.putStates(store, m)
    }

    /** Switches the tile: fresh state first (so voice/automation changes are respected), then on/off. */
    suspend fun tap(ctx: Context, t: WidgetTile) {
        val store = Store(ctx)
        val ha = HomeAssistantSource(store)
        if (!ha.isConfigured()) throw IllegalStateException("Ustaw Home Assistant w aplikacji Różana")
        withTimeoutOrNull(3500) { runCatching { fetch(ctx, listOf(t)) } }
        val on = WidgetStore.isOn(t, WidgetStore.states(store)[t.key])
        val data = if (t.isArea) JSONObject().put("area_id", t.id) else JSONObject().put("entity_id", t.id)
        if (t.svc.contains('.')) {
            // Same action as the dashboard button.
            val d = runCatching { JSONObject(t.sdata.ifBlank { "{}" }) }.getOrDefault(JSONObject())
            ha.service(t.svc.substringBefore('.'), t.svc.substringAfter('.'), d)
        } else when (t.domain) {
            "script", "scene" -> ha.service(t.domain, "turn_on", data)
            "button", "input_button" -> ha.service(t.domain, "press", data)
            "group" -> ha.service("homeassistant", if (on) "turn_off" else "turn_on", data)
            "cover" -> ha.service("cover", if (on) "close_cover" else "open_cover", data)
            else -> ha.service(t.domain, if (on) "turn_off" else "turn_on", data)
        }
        if (!t.isAction) {
            val optimistic = when {
                t.isArea -> if (on) "0" else "1"
                t.svc.isBlank() && t.domain == "cover" -> if (on) "closed" else "open"
                else -> if (on) "off" else "on"
            }
            WidgetStore.putStates(store, mapOf(t.key to optimistic))
        }
    }

    /** Tap → switch → redraw at once → check the real state a moment later. */
    fun tapAndRefresh(ctx: Context, t: WidgetTile, done: () -> Unit = {}) {
        val app = ctx.applicationContext
        scope.launch {
            try {
                tap(app, t)
                RozanaWidget.redrawAll(app)
                delay(1500)
                runCatching { fetch(app) }
                RozanaWidget.redrawAll(app)
            } catch (e: Exception) {
                toast(app, "${t.name}: ${e.message ?: "błąd"}")
            } finally {
                done()
            }
        }
    }

    /** Refreshes every widget from HA (in the background). */
    fun refreshAll(ctx: Context, done: () -> Unit = {}) {
        val app = ctx.applicationContext
        scope.launch {
            try {
                runCatching { fetch(app) }
                RozanaWidget.redrawAll(app)
            } finally {
                done()
            }
        }
    }

    /** notify.mobile_app_… services in HA = phones with the Home Assistant app. */
    suspend fun phones(ha: HomeAssistantSource): List<String> {
        val a = JSONArray(ha.servicesJson())
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("domain") != "notify") continue
            val sv = o.optJSONObject("services") ?: continue
            return sv.keys().asSequence().filter { it.startsWith("mobile_app_") }.sorted().toList()
        }
        return emptyList()
    }

    /**
     * Instant refresh: a HA automation that, when any widget entity changes, tells the Home Assistant app on this
     * phone to send a broadcast straight to the widget (command_broadcast_intent). No polling, no battery cost.
     * One automation per phone, covering all Różana widgets on it.
     */
    suspend fun installPush(ctx: Context, notify: String): Int {
        val store = Store(ctx)
        val ha = HomeAssistantSource(store)
        val tiles = allTiles(ctx, store)
        val ents = tiles.filter { !it.isArea && !it.isAction }.map { it.stateEntity }.toMutableSet()
        val areas = tiles.filter { it.isArea }.map { it.id }
        if (areas.isNotEmpty()) {
            val tpl = areas.joinToString("") { "{{ area_entities('" + it + "') | select('search', '^light[.]') | join(',') }}," }
            ents += ha.render(tpl).split(',').map { it.trim() }.filter { it.contains('.') }
        }
        if (ents.isEmpty()) return 0
        val trigger = JSONObject().put("trigger", "state").put("entity_id", JSONArray(ents.sorted())).put("to", JSONObject.NULL)
        val push = JSONObject().put("message", "command_broadcast_intent").put(
            "data",
            JSONObject()
                .put("intent_package_name", ctx.packageName)
                .put("intent_action", RozanaWidget.ACTION_REFRESH)
                .put("intent_class_name", RozanaWidget::class.java.name),
        )
        val cfg = JSONObject()
            .put("alias", "Różana – odśwież widget (" + notify.removePrefix("mobile_app_") + ")")
            .put("description", "Utworzone przez aplikację Różana. Gdy zmieni się stan przycisku z widgetu, telefon od razu odświeża widget. Lista encji aktualizuje się przy zapisie widgetu.")
            .put("mode", "restart")
            .put("triggers", JSONArray().put(trigger))
            .put("conditions", JSONArray())
            .put(
                "actions",
                JSONArray()
                    .put(JSONObject().put("delay", JSONObject().put("seconds", 1)))
                    .put(JSONObject().put("action", "notify.$notify").put("data", push)),
            )
        ha.saveAutomation("rozana_widget_" + notify.removePrefix("mobile_app_"), cfg)
        return ents.size
    }

    fun toast(ctx: Context, msg: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() }
    }
}

/** Home-screen widget with up to 6 buttons styled like the Home Assistant dashboard tiles. */
class RozanaWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { draw(context, manager, it) }
        val pending = goAsync()
        WidgetActions.refreshAll(context) { pending.finish() }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val store = Store(context)
        appWidgetIds.forEach { WidgetStore.remove(store, it) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            // Sent by the Home Assistant app when HA pushes "something changed" (automation made in the widget setup).
            val pending = goAsync()
            WidgetActions.refreshAll(context) { pending.finish() }
            return
        }
        if (intent.action != ACTION_TAP) return
        // Only taps from our own widget switch devices (the receiver is reachable by other apps).
        if (intent.getStringExtra(EXTRA_SECRET) != secret(Store(context))) return
        val wid = intent.getIntExtra(EXTRA_WIDGET, -1)
        val slot = intent.getIntExtra(EXTRA_SLOT, -1)
        val tile = WidgetStore.tiles(Store(context), wid).getOrNull(slot) ?: return
        val pending = goAsync()
        WidgetActions.tapAndRefresh(context, tile) { pending.finish() }
    }

    companion object {
        const val ACTION_TAP = "com.bartek.smarthome.WIDGET_TAP"
        const val ACTION_REFRESH = "com.bartek.smarthome.WIDGET_REFRESH"
        const val EXTRA_SECRET = "s"

        fun secret(store: Store): String {
            val s = store.get("widget_secret")
            if (s.isNotBlank()) return s
            val n = java.util.UUID.randomUUID().toString()
            store.set("widget_secret", n)
            return n
        }
        const val EXTRA_WIDGET = "widget"
        const val EXTRA_SLOT = "slot"
        const val MAX = 6

        private val TILE = intArrayOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3, R.id.tile4, R.id.tile5)
        private val CIRCLE = intArrayOf(R.id.circle0, R.id.circle1, R.id.circle2, R.id.circle3, R.id.circle4, R.id.circle5)
        private val ICON = intArrayOf(R.id.icon0, R.id.icon1, R.id.icon2, R.id.icon3, R.id.icon4, R.id.icon5)
        private val NAME = intArrayOf(R.id.name0, R.id.name1, R.id.name2, R.id.name3, R.id.name4, R.id.name5)
        private val STATE = intArrayOf(R.id.state0, R.id.state1, R.id.state2, R.id.state3, R.id.state4, R.id.state5)

        private val OFF_CIRCLE = 0xFF3A3C3F.toInt()
        private val OFF_ICON = 0xFFC4C7C5.toInt()

        fun redrawAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            mgr.getAppWidgetIds(ComponentName(ctx, RozanaWidget::class.java)).forEach { draw(ctx, mgr, it) }
        }

        /** Small layout for a 4×2 widget, a big one once the widget is stretched taller (Android 12+ picks by size). */
        fun draw(ctx: Context, mgr: AppWidgetManager, wid: Int) {
            val views = if (android.os.Build.VERSION.SDK_INT >= 31) {
                RemoteViews(
                    mapOf(
                        android.util.SizeF(100f, 50f) to build(ctx, wid, R.layout.widget_tiles),
                        android.util.SizeF(100f, 260f) to build(ctx, wid, R.layout.widget_tiles_large),
                    ),
                )
            } else {
                build(ctx, wid, R.layout.widget_tiles)
            }
            mgr.updateAppWidget(wid, views)
        }

        private fun build(ctx: Context, wid: Int, layout: Int): RemoteViews {
            val store = Store(ctx)
            val tiles = WidgetStore.tiles(store, wid).take(MAX)
            val states = WidgetStore.states(store)
            val rv = RemoteViews(ctx.packageName, layout)

            if (tiles.isEmpty()) {
                rv.setViewVisibility(R.id.empty, View.VISIBLE)
                rv.setViewVisibility(R.id.row0, View.GONE)
                rv.setViewVisibility(R.id.row1, View.GONE)
                val i = Intent(ctx, WidgetConfigActivity::class.java)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, wid)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                rv.setOnClickPendingIntent(
                    R.id.empty,
                    PendingIntent.getActivity(ctx, wid * 10 + 9, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
                )
                return rv
            }

            rv.setViewVisibility(R.id.empty, View.GONE)
            rv.setViewVisibility(R.id.row0, View.VISIBLE)
            rv.setViewVisibility(R.id.row1, if (tiles.size > 3) View.VISIBLE else View.GONE)

            for (i in 0 until MAX) {
                val t = tiles.getOrNull(i)
                if (t == null) {
                    rv.setViewVisibility(TILE[i], View.INVISIBLE)
                    continue
                }
                rv.setViewVisibility(TILE[i], View.VISIBLE)
                val st = states[t.key]
                val on = WidgetStore.isOn(t, st)
                val icon = WidgetIcons.get(t.icon)
                rv.setImageViewResource(ICON[i], icon.res)
                rv.setInt(ICON[i], "setColorFilter", if (on || t.isAction) icon.accent else OFF_ICON)
                rv.setInt(CIRCLE[i], "setColorFilter", if (on || t.isAction) (icon.accent and 0x00FFFFFF) or 0x40000000 else OFF_CIRCLE)
                rv.setTextViewText(NAME[i], t.name)
                rv.setTextViewText(STATE[i], WidgetStore.label(t, st))

                val pi = if (t.confirmOff) {
                    val intent = Intent(ctx, WidgetConfirmActivity::class.java)
                        .putExtra(EXTRA_WIDGET, wid).putExtra(EXTRA_SLOT, i)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    PendingIntent.getActivity(ctx, wid * 10 + i, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                } else {
                    val intent = Intent(ctx, RozanaWidget::class.java).setAction(ACTION_TAP)
                        .putExtra(EXTRA_WIDGET, wid).putExtra(EXTRA_SLOT, i).putExtra(EXTRA_SECRET, secret(store))
                    PendingIntent.getBroadcast(ctx, wid * 10 + i, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                }
                rv.setOnClickPendingIntent(TILE[i], pi)
            }
            return rv
        }
    }
}

/**
 * Opened by tiles with "ask before switching off" (e.g. the computer plug):
 * switching on happens at once, switching off asks first.
 */
class WidgetConfirmActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val wid = intent.getIntExtra(RozanaWidget.EXTRA_WIDGET, -1)
        val slot = intent.getIntExtra(RozanaWidget.EXTRA_SLOT, -1)
        val tile = WidgetStore.tiles(Store(this), wid).getOrNull(slot)
        if (tile == null) {
            finish()
            return
        }
        val app = applicationContext
        WidgetActions.scope.launch {
            withTimeoutOrNull(3500) { runCatching { WidgetActions.fetch(app, listOf(tile)) } }
            val on = WidgetStore.isOn(tile, WidgetStore.states(Store(app))[tile.key])
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (!on) {
                    WidgetActions.tapAndRefresh(app, tile)
                    finish()
                } else {
                    AlertDialog.Builder(this@WidgetConfirmActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Wyłączyć: ${tile.name}?")
                        .setMessage(if (tile.icon == "pc" && tile.svc.isBlank()) "Gniazdko odetnie prąd – zamknij najpierw system." else "Na pewno wyłączyć?")
                        .setPositiveButton("Wyłącz") { _, _ -> WidgetActions.tapAndRefresh(app, tile) }
                        .setNegativeButton("Anuluj", null)
                        .setOnDismissListener { finish() }
                        .show()
                }
            }
        }
    }
}
