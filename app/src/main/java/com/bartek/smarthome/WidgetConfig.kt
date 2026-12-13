package com.bartek.smarthome

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Something from Home Assistant that can go on the widget. */
data class WidgetOption(val type: String, val id: String, val name: String, val sub: String)

/** Opens when the widget is added (and when it's edited): choose up to 6 buttons. */
/** Chosen phone (notify.mobile_app_… without "notify."), "-" = live refresh off. */
const val K_PHONE = "widget_phone"

class WidgetConfigActivity : ComponentActivity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetId = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        setResult(Activity.RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        val store = Store(this)
        val start = WidgetStore.tiles(store, widgetId).ifEmpty { WidgetStore.lastUsed(store) }
        setContent {
            SmartHomeTheme {
                Surface(color = Palette.Bg, modifier = Modifier.fillMaxSize()) {
                    WidgetConfigScreen(store, start) { tiles, phone -> save(store, tiles, phone) }
                }
            }
        }
    }

    private fun save(store: Store, tiles: List<WidgetTile>, phone: String?) {
        WidgetStore.save(store, widgetId, tiles)
        store.set(K_PHONE, phone ?: "-")
        if (phone != null) {
            val app = applicationContext
            WidgetActions.scope.launch {
                try {
                    val n = WidgetActions.installPush(app, phone)
                    WidgetActions.toast(app, if (n > 0) "Widget: odświeżanie na żywo włączone ($n encji)" else "Widget: brak encji do śledzenia")
                } catch (e: Exception) {
                    WidgetActions.toast(app, "Nie udało się dodać automatyzacji w HA: ${e.message}")
                }
            }
        }
        val mgr = AppWidgetManager.getInstance(this)
        RozanaWidget.draw(this, mgr, widgetId)
        WidgetActions.refreshAll(this)
        setResult(Activity.RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        finish()
    }
}

private suspend fun loadOptions(ha: HomeAssistantSource): List<WidgetOption> {
    val areasTpl = "{% for a in areas() %}{{ a }}|{{ area_name(a) }}\n{% endfor %}"
    val entTpl = "{% for s in states if s.domain in ['light', 'switch', 'input_boolean', 'fan', 'media_player', 'script', 'scene', " +
        "'button', 'input_button', 'cover', 'automation', 'climate'] %}{{ s.entity_id }}|{{ area_name(s.entity_id) or '' }}|{{ s.name }}\n{% endfor %}"
    val areas = ha.render(areasTpl).lines().mapNotNull { l ->
        val p = l.split("|", limit = 2)
        if (p.size < 2 || p[0].isBlank()) null else WidgetOption("area", p[0].trim(), p[1].trim(), "Wszystkie światła w pokoju")
    }.sortedBy { it.name.lowercase() }
    val ents = ha.render(entTpl).lines().mapNotNull { l ->
        val p = l.split("|", limit = 3)
        if (p.size < 3 || p[0].isBlank()) null
        else WidgetOption("entity", p[0].trim(), p[2].trim().ifBlank { p[0].trim() }, p[0].trim() + if (p[1].isNotBlank()) " · " + p[1].trim() else "")
    }.sortedBy { it.name.lowercase() }
    return areas + ents
}

private fun tileFrom(o: WidgetOption): WidgetTile {
    val domain = if (o.type == "area") "light" else o.id.substringBefore(".")
    val name = if (o.type == "area") "Światła " + o.name.lowercase() else o.name
    val icon = WidgetIcons.guess(domain, name, o.id)
    return WidgetTile(o.type, o.id, name, icon, confirmOff = icon == "pc")
}

/** First suggestion: Choinka, Komputer, TV and the lights of bedroom, living room and kitchen. */
private fun suggest(opts: List<WidgetOption>): List<WidgetTile> {
    val ents = opts.filter { it.type == "entity" }
    val areas = opts.filter { it.type == "area" }
    fun has(o: WidgetOption, vararg w: String) = w.any { o.name.lowercase().contains(it) || o.id.lowercase().contains(it) }
    val picks = listOfNotNull(
        ents.firstOrNull { has(it, "choink") },
        ents.firstOrNull { it.id.startsWith("switch.") && has(it, "komputer") } ?: ents.firstOrNull { has(it, "komputer") },
        ents.firstOrNull { it.id.startsWith("media_player.") && has(it, "tv", "tcl", "telewiz") },
        areas.firstOrNull { has(it, "sypial") },
        areas.firstOrNull { has(it, "salon") },
        areas.firstOrNull { has(it, "kuchni") },
    )
    return picks.map { tileFrom(it) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WidgetConfigScreen(store: Store, start: List<WidgetTile>, onSave: (List<WidgetTile>, String?) -> Unit) {
    val ha = remember { HomeAssistantSource(store) }
    val resolver = LocalContext.current.contentResolver
    val tiles = remember { mutableStateListOf<WidgetTile>().apply { addAll(start) } }
    var options by remember { mutableStateOf<List<WidgetOption>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var picking by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var phones by remember { mutableStateOf<List<String>>(emptyList()) }
    val savedPhone = remember { store.get(K_PHONE) }
    var phone by remember { mutableStateOf<String?>(null) }
    var live by remember { mutableStateOf(savedPhone != "-") }

    LaunchedEffect(Unit) {
        if (!ha.isConfigured()) {
            error = "Najpierw dodaj Home Assistant w Ustawieniach aplikacji Różana."
        } else {
            try {
                options = loadOptions(ha)
                if (tiles.isEmpty()) {
                    // First choice: the buttons from the phone dashboard, exactly as they work there.
                    val fromDash = runCatching {
                        val dash = loadDashboards(ha)
                        val path = dash.firstOrNull { it.first?.contains("telefon") == true }?.first ?: dash.firstOrNull()?.first
                        preselect(loadButtons(ha, path))
                    }.getOrDefault(emptyList())
                    tiles.addAll(fromDash.ifEmpty { suggest(options) })
                }
                phones = runCatching { WidgetActions.phones(ha) }.getOrDefault(emptyList())
                phone = phones.firstOrNull { it == savedPhone } ?: guessPhone(phones, resolver)
            } catch (e: Exception) {
                error = "Nie udało się pobrać listy z Home Assistant: ${e.message}"
            }
        }
        loading = false
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Widget Różana", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Do 6 przycisków. Stuknięcie włącza lub wyłącza. Większe kafelki: rozciągnij widget na ekranie wyżej (np. 4×3).",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        error?.let { Text(it, color = Color(0xFFFFB4AB)) }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())

        if (tiles.isNotEmpty()) {
            Text("Układ widgetu – przytrzymaj kafelek i przeciągnij, by zmienić kolejność. Stuknij, by edytować.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ReorderGrid(tiles) { editing = it }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (i in tiles.indices) {
                val t = tiles[i]
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Palette.Tile)
                        .clickable { editing = i }.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TileIcon(t.icon, true)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            (if (t.isArea) "Wszystkie światła: " + t.id else if (t.svc.isNotBlank()) t.svc + " · stan: " + t.id else t.id) + if (t.confirmOff) " · pyta przed wyłączeniem" else "",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = { if (i > 0) tiles.add(i - 1, tiles.removeAt(i)) }, enabled = i > 0) {
                        Icon(Icons.Filled.KeyboardArrowUp, "W górę")
                    }
                    IconButton(onClick = { if (i < tiles.lastIndex) tiles.add(i + 1, tiles.removeAt(i)) }, enabled = i < tiles.lastIndex) {
                        Icon(Icons.Filled.KeyboardArrowDown, "W dół")
                    }
                    IconButton(onClick = { tiles.removeAt(i) }) { Icon(Icons.Outlined.Delete, "Usuń") }
                }
            }
        }

        if (phones.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Palette.Tile).padding(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Odświeżanie na żywo")
                        Text(
                            "Różana doda w HA automatyzację: gdy coś się przełączy (też głosem), aplikacja Home Assistant na tym telefonie od razu odświeży widget.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(live, { live = it })
                }
                if (live && phones.size > 1) {
                    Text("Ten telefon w Home Assistant:", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                    phones.forEach { p ->
                        Row(
                            Modifier.fillMaxWidth().clickable { phone = p },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(phone == p, { phone = p })
                            Text(p.removePrefix("mobile_app_"))
                        }
                    }
                }
            }
        }

        OutlinedButton(onClick = { importing = true }, enabled = !loading && error == null, modifier = Modifier.fillMaxWidth()) {
            Text("Pobierz przyciski z dashboardu HA")
        }

      }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = { picking = true },
                enabled = tiles.size < RozanaWidget.MAX && options.isNotEmpty(),
                modifier = Modifier.weight(1f),
            ) { Text("Dodaj przycisk") }
            Button(onClick = { onSave(tiles.toList(), if (live && phones.isNotEmpty()) phone ?: phones.first() else null) }, enabled = tiles.isNotEmpty(), modifier = Modifier.weight(1f)) {
                Text("Zapisz")
            }
        }
    }

    if (importing) ImportDialog(ha, onDismiss = { importing = false }) {
        tiles.clear()
        tiles.addAll(it)
        importing = false
    }

    if (picking) PickDialog(options, onDismiss = { picking = false }) {
        tiles.add(tileFrom(it))
        picking = false
    }

    val editIndex = editing
    val editTile = editIndex?.let { tiles.getOrNull(it) }
    if (editIndex != null && editTile != null) {
        EditDialog(editTile, onDismiss = { editing = null }) {
            tiles[editIndex] = it
            editing = null
        }
    }
}

@Composable
private fun TileIcon(key: String, on: Boolean) {
    val ic = WidgetIcons.get(key)
    val accent = Color(ic.accent)
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(if (on) accent.copy(alpha = 0.25f) else Color(0xFF3A3C3F)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(ic.res), null, tint = if (on) accent else Color(0xFFC4C7C5), modifier = Modifier.size(22.dp))
    }
}

@Composable
private fun PickDialog(options: List<WidgetOption>, onDismiss: () -> Unit, onPick: (WidgetOption) -> Unit) {
    var q by remember { mutableStateOf("") }
    val shown = options.filter { q.isBlank() || it.name.contains(q, true) || it.id.contains(q, true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Anuluj") } },
        title = { Text("Wybierz") },
        text = {
            Column {
                OutlinedTextField(q, { q = it }, label = { Text("Szukaj") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(shown, key = { it.type + ":" + it.id }) { o ->
                        Column(Modifier.fillMaxWidth().clickable { onPick(o) }.padding(vertical = 10.dp)) {
                            Text(if (o.type == "area") "Światła – " + o.name else o.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(o.sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun EditDialog(t: WidgetTile, onDismiss: () -> Unit, onSave: (WidgetTile) -> Unit) {
    var name by remember { mutableStateOf(t.name) }
    var icon by remember { mutableStateOf(t.icon) }
    var confirm by remember { mutableStateOf(t.confirmOff) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onSave(t.copy(name = name.trim().ifBlank { t.name }, icon = icon, confirmOff = confirm)) }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Anuluj") } },
        title = { Text("Przycisk") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Nazwa") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Ikona", style = MaterialTheme.typography.labelLarge)
                WidgetIcons.all.chunked(4).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { ic ->
                            Box(Modifier.clip(CircleShape).clickable { icon = ic.key }) { TileIcon(ic.key, ic.key == icon) }
                        }
                    }
                }
                if (!t.isAction) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { confirm = !confirm }) {
                        Checkbox(confirm, { confirm = it })
                        Text("Pytaj przed wyłączeniem")
                    }
                }
            }
        },
    )
}

/** Picks this phone's notify service by its name (e.g. "Galaxy S23" → mobile_app_galaxy_s23). */
private fun guessPhone(phones: List<String>, resolver: android.content.ContentResolver): String? {
    if (phones.isEmpty()) return null
    fun slug(x: String?) = (x ?: "").lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
    val names = listOf(
        slug(runCatching { android.provider.Settings.Global.getString(resolver, android.provider.Settings.Global.DEVICE_NAME) }.getOrNull()),
        slug(android.os.Build.MODEL),
    ).filter { it.isNotBlank() }
    return names.firstNotNullOfOrNull { n -> phones.firstOrNull { it.removePrefix("mobile_app_") == n } ?: phones.firstOrNull { it.contains(n) } }
        ?: phones.first()
}

/** Dashboards: url_path (null = the default one) to title. */
private suspend fun loadDashboards(ha: HomeAssistantSource): List<Pair<String?, String>> {
    val r = ha.ws(JSONObject().put("type", "lovelace/dashboards/list")).firstOrNull() as? JSONArray ?: JSONArray()
    val list = (0 until r.length()).map { r.getJSONObject(it) }
        .filter { it.optString("url_path").isNotBlank() }
        .map { Pair<String?, String>(it.optString("url_path"), it.optString("title").ifBlank { it.optString("url_path") }) }
        .filter { it.first != "map" }
    return list + listOf<Pair<String?, String>>(null to "Przegląd")
}

/** Every button/tile card with an entity on the dashboard, with the same tap action. */
private suspend fun loadButtons(ha: HomeAssistantSource, urlPath: String?): List<WidgetTile> {
    val msg = JSONObject().put("type", "lovelace/config")
    if (urlPath != null) msg.put("url_path", urlPath)
    val cfg = ha.ws(msg).firstOrNull() as? JSONObject ?: return emptyList()
    val out = LinkedHashMap<String, WidgetTile>()
    fun walk(x: Any?) {
        when (x) {
            is JSONArray -> for (i in 0 until x.length()) walk(x.opt(i))
            is JSONObject -> {
                cardTile(x)?.let { t -> if (!out.containsKey(t.name.lowercase())) out[t.name.lowercase()] = t }
                for (k in x.keys()) if (k !in setOf("tap_action", "hold_action", "double_tap_action")) walk(x.opt(k))
            }
        }
    }
    walk(cfg.opt("views"))
    return out.values.toList()
}

private val NOT_BUTTONS = setOf(
    "sensor", "binary_sensor", "weather", "person", "device_tracker", "sun", "zone", "todo", "calendar", "camera", "image", "event", "update",
)

private fun cardTile(o: JSONObject): WidgetTile? {
    val entity = o.optString("entity")
    if (o.optString("type").isBlank() || !entity.contains('.') || entity.contains("[[[")) return null
    val domain = entity.substringBefore('.')
    val ta = o.optJSONObject("tap_action")
    val action = ta?.optString("action").orEmpty()
    if (action in setOf("none", "navigate", "url", "fire-dom-event", "assist", "more-info")) return null
    val svc = if (action == "perform-action" || action == "call-service") {
        ta?.optString("perform_action").orEmpty().ifBlank { ta?.optString("service").orEmpty() }
    } else ""
    if (svc.isBlank() && domain in NOT_BUTTONS) return null
    val data = JSONObject()
    if (svc.isNotBlank() && ta != null) {
        for (k in listOf("data", "service_data", "target")) {
            val src = ta.optJSONObject(k) ?: continue
            for (kk in src.keys()) data.put(kk, src.get(kk))
        }
    }
    val raw = o.optString("name")
    val name = if (raw.isBlank() || raw.contains("[[[")) entity.substringAfter('.') else raw
    val icon = WidgetIcons.guess(domain, name + " " + o.optString("icon"), entity)
    return WidgetTile(
        "entity", entity, name, icon,
        confirmOff = ta?.has("confirmation") == true || icon == "pc",
        svc = svc, sdata = if (svc.isBlank()) "" else data.toString(),
    )
}

/** Choinka, Komputer, Telewizor, Sypialnia, Salon, Kuchnia – in that order – when they're on the dashboard. */
private fun preselect(all: List<WidgetTile>): List<WidgetTile> {
    val words = listOf(listOf("choink"), listOf("komputer"), listOf("telewiz", "tv"), listOf("sypial"), listOf("salon"), listOf("kuchni"))
    return words.mapNotNull { w -> all.firstOrNull { t -> w.any { t.name.lowercase().contains(it) } } }.distinct().take(RozanaWidget.MAX)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImportDialog(ha: HomeAssistantSource, onDismiss: () -> Unit, onDone: (List<WidgetTile>) -> Unit) {
    var dashboards by remember { mutableStateOf<List<Pair<String?, String>>>(emptyList()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var picked by remember { mutableStateOf(false) }
    var buttons by remember { mutableStateOf<List<WidgetTile>>(emptyList()) }
    val checked = remember { mutableStateListOf<WidgetTile>() }
    var msg by remember { mutableStateOf<String?>("Wczytuję…") }

    LaunchedEffect(Unit) {
        try {
            dashboards = loadDashboards(ha)
            selected = dashboards.firstOrNull { it.first?.contains("telefon") == true }?.first ?: dashboards.firstOrNull()?.first
            picked = true
        } catch (e: Exception) {
            msg = "Błąd: ${e.message}"
        }
    }
    LaunchedEffect(selected, picked) {
        if (!picked) return@LaunchedEffect
        msg = "Wczytuję…"
        try {
            buttons = loadButtons(ha, selected)
            checked.clear()
            checked.addAll(preselect(buttons))
            msg = if (buttons.isEmpty()) "Brak przycisków na tym dashboardzie" else null
        } catch (e: Exception) {
            buttons = emptyList()
            msg = "Błąd: ${e.message}"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onDone(checked.toList()) }, enabled = checked.isNotEmpty()) { Text("Użyj (${checked.size})") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Anuluj") } },
        title = { Text("Z dashboardu") },
        text = {
            Column {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    dashboards.forEach { d ->
                        FilterChip(selected = selected == d.first, onClick = { selected = d.first }, label = { Text(d.second) })
                    }
                }
                Text("Zaznacz do 6 – kolejność jak zaznaczasz.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                msg?.let { Text(it, modifier = Modifier.padding(vertical = 8.dp)) }
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    items(buttons.size) { i ->
                        val t = buttons[i]
                        val on = checked.contains(t)
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                if (on) checked.remove(t) else if (checked.size < RozanaWidget.MAX) checked.add(t)
                            }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(on, null)
                            Column(Modifier.weight(1f)) {
                                Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    if (t.svc.isNotBlank()) t.svc + " · stan: " + t.id else t.id,
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
    )
}

/** Preview of the widget (3 × 2) where tiles are dragged into a new order. */
@Composable
private fun ReorderGrid(tiles: SnapshotStateList<WidgetTile>, onEdit: (Int) -> Unit) {
    var dragIndex by remember { mutableStateOf<Int?>(null) }
    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    var cell by remember { mutableStateOf(IntSize.Zero) }
    val gapPx = with(LocalDensity.current) { 8.dp.toPx() }
    val rows = if (tiles.size > 3) 2 else 1

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (r in 0 until rows) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (c in 0 until 3) {
                    val i = r * 3 + c
                    Box(Modifier.weight(1f).height(92.dp)) {
                        val t = tiles.getOrNull(i)
                        if (t != null) {
                            val dragging = dragIndex == i
                            Column(
                                Modifier.fillMaxSize()
                                    .onSizeChanged { cell = it }
                                    .zIndex(if (dragging) 1f else 0f)
                                    .offset { if (dragging) IntOffset(dragOffset.x.roundToInt(), dragOffset.y.roundToInt()) else IntOffset.Zero }
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(if (dragging) Color(0xFF3D4A66) else Palette.Tile)
                                    .pointerInput(i, tiles.size) {
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = { dragIndex = i; dragOffset = Offset.Zero },
                                            onDrag = { change, amount -> change.consume(); dragOffset += amount },
                                            onDragEnd = {
                                                val from = dragIndex
                                                if (from != null && cell.width > 0) {
                                                    val dc = (dragOffset.x / (cell.width + gapPx)).roundToInt()
                                                    val dr = (dragOffset.y / (cell.height + gapPx)).roundToInt()
                                                    val col = (from % 3 + dc).coerceIn(0, 2)
                                                    val row = (from / 3 + dr).coerceIn(0, 1)
                                                    val to = (row * 3 + col).coerceIn(0, tiles.lastIndex)
                                                    if (to != from) tiles.add(to, tiles.removeAt(from))
                                                }
                                                dragIndex = null
                                                dragOffset = Offset.Zero
                                            },
                                            onDragCancel = { dragIndex = null; dragOffset = Offset.Zero },
                                        )
                                    }
                                    .clickable { onEdit(i) }
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.Center,
                            ) {
                                TileIcon(t.icon, true)
                                Spacer(Modifier.height(6.dp))
                                Text(t.name, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}
