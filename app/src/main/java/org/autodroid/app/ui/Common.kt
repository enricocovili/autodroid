package org.autodroid.app.ui

import android.content.*
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.autodroid.app.core.*
import org.autodroid.app.engine.Needs

// ---- icone ----

val Cat.icon: ImageVector get() = when (this) {
    Cat.FLOW -> Icons.Outlined.AltRoute; Cat.AI -> Icons.Outlined.AutoAwesome; Cat.TIME -> Icons.Outlined.Schedule; Cat.CONN -> Icons.Outlined.Wifi; Cat.WEB -> Icons.Outlined.Language
    Cat.NOTIF -> Icons.Outlined.Notifications; Cat.COMM -> Icons.Outlined.Call; Cat.DEVICE -> Icons.Outlined.PhoneAndroid; Cat.SCREEN -> Icons.Outlined.BrightnessMedium
    Cat.AUDIO -> Icons.AutoMirrored.Outlined.VolumeUp; Cat.SENSOR -> Icons.Outlined.Sensors; Cat.LOCATION -> Icons.Outlined.Place; Cat.APPS -> Icons.Outlined.Apps
    Cat.UI -> Icons.Outlined.TouchApp; Cat.USER -> Icons.Outlined.Person; Cat.DATA -> Icons.Outlined.DataObject; Cat.FILES -> Icons.Outlined.Folder; Cat.MACRO -> Icons.Outlined.Bolt
}
val Kind.title get() = when (this) { Kind.TRIGGER -> "Trigger"; Kind.ACTION -> tr("Azioni", "Actions"); Kind.CONSTRAINT -> tr("Vincoli", "Constraints") }
val Kind.one get() = when (this) { Kind.TRIGGER -> "trigger"; Kind.ACTION -> tr("azione", "action"); Kind.CONSTRAINT -> tr("vincolo", "constraint") }

@Composable fun KindBadge(kind: Kind, icon: ImageVector, modifier: Modifier = Modifier, size: Dp = 36.dp, off: Boolean = false, filled: Boolean = false) {
    val t = LocalPalette.current.of(kind); val back = MaterialTheme.colorScheme.surface
    val outer = if (kind == Kind.CONSTRAINT) size * 1.12f else size
    Box(modifier.requiredSize(outer).clip(kind.shape).background(back).background(if (off) MaterialTheme.colorScheme.surfaceVariant else if (filled) t.color else t.soft), Alignment.Center) {
        Icon(icon, null, Modifier.size(size * if (kind == Kind.CONSTRAINT) 0.44f else 0.55f), tint = if (off) MaterialTheme.colorScheme.outline else if (filled) t.on else t.color)
    }
}

// ---- messaggi e appunti ----

class Say(private val host: SnackbarHostState, private val scope: CoroutineScope) {
    operator fun invoke(msg: String, action: String? = null, onAction: () -> Unit = {}) {
        scope.launch { host.currentSnackbarData?.dismiss(); if (host.showSnackbar(msg, action, duration = if (action != null) SnackbarDuration.Long else SnackbarDuration.Short) == SnackbarResult.ActionPerformed) onAction() }
    }
}
val LocalSay = staticCompositionLocalOf<Say> { error("Say") }

@Composable fun rememberCopy(): (String, Boolean) -> Unit {
    val c = LocalContext.current; val say = LocalSay.current
    return remember(c, say) { { s, secret ->
        val clip = ClipData.newPlainText("AutoDroid", s.takeLast(200_000))
        if (secret) clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        c.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
        // Da Android 13 il sistema mostra già una conferma.
        if (android.os.Build.VERSION.SDK_INT < 33) say(tr("Copiato", "Copied"))
    } }
}
operator fun ((String, Boolean) -> Unit).invoke(s: String) = this(s, false)

// ---- struttura delle pagine ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun Page(title: String, back: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}, fab: @Composable () -> Unit = {}, subtitle: String? = null, content: @Composable (PaddingValues) -> Unit) {
    val bar = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        Modifier.nestedScroll(bar.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Column { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() }); if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                navigationIcon = { if (back != null) Act(Icons.AutoMirrored.Outlined.ArrowBack, tr("Indietro", "Back"), onClick = back) },
                actions = actions, scrollBehavior = bar,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface, scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer),
                windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            )
        },
        floatingActionButton = fab,
        contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
    ) { pad -> Box(Modifier.fillMaxSize().consumeWindowInsets(pad).imePadding()) { content(pad) } }
}

/** Contenuto scorrevole centrato: righe leggibili anche su tablet e in orizzontale. */
@Composable fun PageList(pad: PaddingValues, state: LazyListState = rememberLazyListState(), gap: Dp = 0.dp, extraBottom: Dp = 24.dp, content: LazyListScope.() -> Unit) {
    val dir = LocalLayoutDirection.current
    Box(Modifier.fillMaxSize(), Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize(), state, contentPadding = PaddingValues(pad.calculateStartPadding(dir) + 16.dp, pad.calculateTopPadding() + 8.dp, pad.calculateEndPadding(dir) + 16.dp, pad.calculateBottomPadding() + extraBottom), verticalArrangement = Arrangement.spacedBy(gap), content = content)
    }
}

@Composable fun Act(icon: ImageVector, label: String, modifier: Modifier = Modifier, enabled: Boolean = true, tint: Color = LocalContentColor.current, onClick: () -> Unit) =
    IconButton(onClick, modifier.size(48.dp), enabled) { Icon(icon, label, tint = if (enabled) tint else tint.copy(alpha = .38f)) }

class MenuEntry(val label: String, val icon: ImageVector, val danger: Boolean = false, val enabled: Boolean = true, val run: () -> Unit)
@Composable fun OverflowMenu(label: String, entries: () -> List<MenuEntry>) {
    var open by remember { mutableStateOf(false) }
    Box {
        Act(Icons.Outlined.MoreVert, label, tint = MaterialTheme.colorScheme.onSurfaceVariant) { open = true }
        DropdownMenu(open, { open = false }) {
            if (open) for (e in entries()) {
                val col = if (e.danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                DropdownMenuItem({ Text(e.label, color = if (e.enabled) col else col.copy(alpha = .38f)) }, { open = false; e.run() }, leadingIcon = { Icon(e.icon, null, tint = if (e.enabled) col else col.copy(alpha = .38f)) }, enabled = e.enabled)
            }
        }
    }
}

@Composable fun SearchBox(q: String, hint: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    val focus = LocalFocusManager.current
    OutlinedTextField(q, onChange, modifier.fillMaxWidth(), placeholder = { Text(hint) }, singleLine = true, shape = MaterialTheme.shapes.medium,
        leadingIcon = { Icon(Icons.Outlined.Search, null) }, trailingIcon = if (q.isNotEmpty()) ({ Act(Icons.Outlined.Close, tr("Cancella ricerca", "Clear search")) { onChange("") } }) else null,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions { focus.clearFocus() }, colors = fieldColors())
}
@Composable fun fieldColors() = OutlinedTextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest, unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest, errorContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest, unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant)

@Composable fun Heading(t: String, modifier: Modifier = Modifier) = Text(t, modifier.padding(top = 20.dp, bottom = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)

@Composable fun Panel(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.surfaceContainerLow, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val m = modifier.fillMaxWidth(); val b = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    if (onClick != null) Surface(onClick, m, shape = MaterialTheme.shapes.large, color = color, border = b) { Column(content = content) } else Surface(m, shape = MaterialTheme.shapes.large, color = color, border = b) { Column(content = content) }
}

/** Riga di impostazione o di elenco: titolo, dettaglio, elemento a destra. */
@Composable fun Line(title: String, detail: String? = null, icon: ImageVector? = null, onClick: (() -> Unit)? = null, detailColor: Color = MaterialTheme.colorScheme.onSurfaceVariant, trailing: @Composable (() -> Unit)? = null) {
    Row((if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.width(16.dp)) }
        Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.bodyLarge); if (!detail.isNullOrEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = detailColor) }
        if (trailing != null) { Spacer(Modifier.width(12.dp)); trailing() }
    }
}
@Composable fun SwitchLine(title: String, detail: String? = null, on: Boolean, icon: ImageVector? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange).fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.width(16.dp)) }
        Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.bodyLarge); if (!detail.isNullOrEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.width(12.dp)); Switch(on, null, enabled = enabled)
    }
}

@Composable fun Divide() = HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

@Composable fun CodeBox(s: String, onCopy: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        Row(verticalAlignment = Alignment.CenterVertically) { Text(s, Modifier.weight(1f).padding(12.dp), fontFamily = Mono, style = MaterialTheme.typography.bodySmall); Act(Icons.Outlined.ContentCopy, tr("Copia", "Copy"), onClick = onCopy) }
    }
}

@Composable fun Confirm(title: String, text: String, yes: String, danger: Boolean = false, no: String = tr("Annulla", "Cancel"), onDismiss: () -> Unit, onYes: () -> Unit) = AlertDialog(onDismiss, title = { Text(title) }, text = { Text(text) },
    confirmButton = { Button({ onDismiss(); onYes() }, colors = if (danger) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError) else ButtonDefaults.buttonColors()) { Text(yes) } }, dismissButton = { TextButton(onDismiss) { Text(no) } })

/** Avvisa prima di abbandonare modifiche non salvate. Restituisce l'azione «indietro» da usare nella barra. */
@Composable fun unsavedGuard(dirty: Boolean, onSave: () -> Unit, onLeave: () -> Unit): () -> Unit {
    var ask by rememberSaveable { mutableStateOf(false) }
    BackHandler(dirty && LocalIsTop.current) { ask = true }
    if (ask) AlertDialog({ ask = false }, title = { Text(tr("Salvare le modifiche?", "Save changes?")) }, text = { Text(tr("Se esci senza salvare vanno perse.", "They will be lost if you leave without saving.")) },
        confirmButton = { Button({ ask = false; onSave() }) { Text(tr("Salva", "Save")) } },
        dismissButton = { Row { TextButton({ ask = false; onLeave() }) { Text(tr("Non salvare", "Don't save"), color = MaterialTheme.colorScheme.error) }; TextButton({ ask = false }) { Text(tr("Resta", "Stay")) } } })
    return { if (dirty) ask = true else onLeave() }
}

/** Scelta singola con menu: il valore corrente è sempre visibile. */
@Composable fun SelectBox(label: String, value: String, options: List<Pair<String, String>>, modifier: Modifier = Modifier, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }; val shown = options.firstOrNull { it.first == value }?.second ?: value
    Box(modifier) {
        BoxButton(shown, label, Icons.Outlined.ArrowDropDown) { open = true }
        DropdownMenu(open, { open = false }) { for ((v, t) in options) DropdownMenuItem({ Text(t, fontWeight = if (v == value) androidx.compose.ui.text.font.FontWeight.SemiBold else null) }, { open = false; onPick(v) }, trailingIcon = if (v == value) ({ Icon(Icons.Outlined.Check, tr("Selezionato", "Selected")) }) else null) }
    }
}
/** Campo che si tocca invece di digitare: stesso aspetto dei campi di testo. */
@Composable fun BoxButton(shown: String, label: String, icon: ImageVector, muted: Boolean = false, onClick: () -> Unit) {
    Surface(onClick, Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = "$label: $shown"; role = Role.Button }, shape = MaterialTheme.shapes.extraSmall, color = MaterialTheme.colorScheme.surfaceContainerLowest, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.heightIn(min = 56.dp).padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(shown, Modifier.weight(1f).clearAndSetSemantics { }, color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface, maxLines = 3, overflow = TextOverflow.Ellipsis); Spacer(Modifier.width(8.dp)); Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable fun NeedLine(n: Need, grant: (Need) -> Unit) {
    val ok = rememberOk(n); val p = LocalPalette.current
    Line(Needs.title(n), needReason(n), onClick = { grant(n) }) {
        if (ok) Icon(Icons.Outlined.CheckCircle, tr("Concesso", "Granted"), tint = p.ok)
        else OutlinedButton({ grant(n) }, contentPadding = PaddingValues(horizontal = 14.dp)) { Text(if (n in setOf(Need.HTTP, Need.MQTT, Need.SMTP, Need.AI, Need.SHELL, Need.IMAP, Need.HUE)) tr("Configura", "Set up") else tr("Concedi", "Grant")) }
    }
}
/** Riquadro degli accessi mancanti, con concessione diretta. */
@Composable fun MissingNeeds(needs: Set<Need>, modifier: Modifier = Modifier, what: String) {
    val miss = rememberMissing(needs); val grant = rememberGrant()
    AnimatedVisibility(miss.isNotEmpty(), modifier) {
        Panel(color = MaterialTheme.colorScheme.tertiaryContainer) {
            Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Outlined.LockOpen, null, Modifier.size(20.dp)); Spacer(Modifier.width(10.dp)); Text(what, style = MaterialTheme.typography.titleSmall) }
            miss.forEach { NeedLine(it, grant) }
        }
    }
}

@Composable fun Empty(title: String, text: String, icon: ImageVector, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}) = Column(modifier.fillMaxWidth().padding(vertical = 40.dp, horizontal = 8.dp), horizontalAlignment = Alignment.Start) {
    Icon(icon, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.height(12.dp)); Text(title, style = MaterialTheme.typography.titleLarge); Spacer(Modifier.height(4.dp)); Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.height(16.dp)); action()
}

fun Modifier.focusWatch(f: (Boolean) -> Unit) = onFocusChanged { f(it.isFocused) }
