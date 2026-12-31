package org.autodroid.app.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.*
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.autodroid.app.core.*

@Serializable sealed interface Route {
    @Serializable data object Home : Route
    @Serializable data object Editor : Route
    @Serializable data class Block(val id: String) : Route
    @Serializable data class Picker(val ref: ListRef, val index: Int) : Route
    @Serializable data object Templates : Route
    @Serializable data object Import : Route
    @Serializable data object Permissions : Route
    @Serializable data object Privileged : Route
    @Serializable data object Http : Route
    @Serializable data object Mqtt : Route
    @Serializable data object Smtp : Route
    @Serializable data object Services : Route
    @Serializable data object Ai : Route
    @Serializable data object Assistant : Route
    @Serializable data object Voice : Route
    @Serializable data object Licences : Route
    @Serializable data class Licence(val name: String, val file: String, val url: String) : Route
    @Serializable data object Imap : Route
    @Serializable data object Hue : Route
    @Serializable data object Language : Route
    @Serializable data object Scenes : Route
    @Serializable data class SceneEdit(val id: String) : Route
    @Serializable data class Run(val id: String) : Route
    @Serializable data class Runs(val macro: String) : Route
}
@Serializable data class Entry(val route: Route, val key: Int)
@Serializable private data class Saved(val stack: List<Entry>, val next: Int)

class Nav(entries: List<Entry> = listOf(Entry(Route.Home, 0)), private var next: Int = 1) {
    var stack by mutableStateOf(entries); private set
    var forward by mutableStateOf(true); private set
    val top get() = stack.last()
    /** Un doppio tocco non deve aprire due volte la stessa schermata. */
    fun push(r: Route) { if (top.route == r) return; forward = true; stack = stack + Entry(r, next++) }
    fun replace(r: Route) { forward = true; stack = stack.dropLast(1) + Entry(r, next++) }
    fun pop() { if (stack.size > 1) { forward = false; stack = stack.dropLast(1) } }
    /** Scheda da mostrare al ritorno nella schermata principale; null = quella di prima. */
    var tab by mutableStateOf<Int?>(null)
    fun home(show: Int? = null) { forward = false; tab = show; stack = stack.take(1) }
    companion object {
        val saver = Saver<Nav, String>({ Json.encodeToString(Saved.serializer(), Saved(it.stack, it.next)) }, { s -> runCatching { Json.decodeFromString(Saved.serializer(), s) }.getOrNull()?.let { Nav(it.stack, it.next) } })
    }
}
val LocalNav = staticCompositionLocalOf<Nav> { error("Nav") }
/** Falso per la schermata sottostante, visibile solo durante il gesto indietro: i suoi BackHandler devono tacere. */
val LocalIsTop = compositionLocalOf { true }

@Composable fun NavHost(nav: Nav, screen: @Composable (Route) -> Unit) {
    val holder = rememberSaveableStateHolder(); val scope = rememberCoroutineScope()
    val state = remember { SeekableTransitionState(nav.top) }
    var gesture by remember { mutableStateOf(false) }
    val known = remember { HashSet<Int>() }

    LaunchedEffect(nav.top) { if (state.currentState != nav.top || state.targetState != nav.top) state.animateTo(nav.top, tween(if (nav.forward) 260 else 220)) }
    PredictiveBackHandler(nav.stack.size > 1) { progress ->
        val under = nav.stack[nav.stack.size - 2]
        try {
            gesture = true
            progress.collect { state.seekTo(it.progress * 0.6f, under) }
            nav.pop()
        } catch (e: CancellationException) { scope.launch { state.animateTo(nav.top) }; throw e } finally { gesture = false }
    }
    rememberTransition(state, "nav").AnimatedContent(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        transitionSpec = {
            val back = gesture || !nav.forward
            (if (back) (slideInHorizontally(tween(260)) { -it / 5 } + fadeIn(tween(200), 0.4f)) togetherWith (slideOutHorizontally(tween(260)) { it / 3 } + scaleOut(tween(260), 0.94f) + fadeOut(tween(160, 60)))
            else (slideInHorizontally(tween(260)) { it / 5 } + fadeIn(tween(180))) togetherWith (slideOutHorizontally(tween(260)) { -it / 8 } + fadeOut(tween(160))))
                .apply { targetContentZIndex = nav.stack.indexOfFirst { it.key == targetState.key }.let { if (it < 0) 99f else it.toFloat() } }
        },
        contentKey = { it.key },
    ) { entry ->
        val top = entry.key == nav.top.key
        CompositionLocalProvider(LocalIsTop provides top) {
            // Durante la transizione la schermata che esce non riceve tocchi.
            Box(if (top) Modifier.fillMaxSize() else Modifier.fillMaxSize().pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } } }) {
                holder.SaveableStateProvider(entry.key) { screen(entry.route) }
            }
        }
    }
    LaunchedEffect(nav.stack) { val now = nav.stack.map { it.key }.toSet(); (known - now).forEach { holder.removeState(it) }; known.clear(); known.addAll(now) }
}
