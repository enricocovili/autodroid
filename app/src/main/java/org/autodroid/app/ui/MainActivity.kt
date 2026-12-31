package org.autodroid.app.ui

import android.app.UiModeManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.*
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import org.autodroid.app.core.*
import org.autodroid.app.engine.Engine

class MainActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) {
        applyLanguage(); syncNightMode()
        super.onCreate(b); read(intent)
        Drafts.init(filesDir, Engine.bg); Access.register()
        setContent {
            val dark = darkWanted()
            LaunchedEffect(dark) {
                val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
                enableEdgeToEdge(style, style); if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = true
                window.setBackgroundDrawable(ColorDrawable(if (dark) 0xFF101815.toInt() else 0xFFF2F5F2.toInt()))
            }
            AutoDroidTheme { Root(wanted) { wanted = null } }
        }
    }
    private var wanted by mutableStateOf<Route?>(null)
    /** L'indicazione si toglie dall'intent: ruotando lo schermo non deve riaprire la schermata. */
    private fun read(i: Intent) { when (i.getStringExtra(OPEN)) { "ai" -> wanted = Route.Ai; "assistant" -> wanted = Route.Assistant }; i.removeExtra(OPEN) }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); read(i) }
    override fun onResume() { super.onResume(); Access.bump() }
    override fun onStop() { super.onStop(); Drafts.flush() }
    override fun onDestroy() { Access.unregister(); super.onDestroy() }

    companion object { /** Schermata da mostrare subito: «ai» o «assistant». */ const val OPEN = "open" }
    /** Il sistema disegna la finestra di avvio prima dell'app: deve già conoscere il tema scelto. */
    fun syncNightMode() {
        val t = Store.setting("theme")
        if (Build.VERSION.SDK_INT >= 31) getSystemService(UiModeManager::class.java).setApplicationNightMode(when (t) { "dark" -> UiModeManager.MODE_NIGHT_YES; "light" -> UiModeManager.MODE_NIGHT_NO; else -> UiModeManager.MODE_NIGHT_AUTO })
        val sys = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        window.setBackgroundDrawable(ColorDrawable(if (if (t.isEmpty() || t == "system") sys else t == "dark") 0xFF101815.toInt() else 0xFFF2F5F2.toInt()))
    }
}

@Composable fun Root(wanted: Route? = null, opened: () -> Unit = {}) {
    val nav = rememberSaveable(saver = Nav.saver) { Nav() }; val host = remember { SnackbarHostState() }; val scope = rememberCoroutineScope(); val say = remember { Say(host, scope) }
    LaunchedEffect(wanted) { wanted?.let { nav.push(it); opened() } }
    CompositionLocalProvider(LocalNav provides nav, LocalSay provides say) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize()) {
                NavHost(nav) { Screen(it) }
                SnackbarHost(host, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)).padding(bottom = if (nav.top.route == Route.Home) 80.dp else 0.dp))
            }
        }
    }
}

@Composable private fun Screen(r: Route) {
    when (r) {
        Route.Home -> HomeScreen(); Route.Editor -> EditorScreen(); is Route.Block -> BlockScreen(r.id); is Route.Picker -> PickerScreen(r.ref, r.index)
        Route.Templates -> TemplatesScreen(); Route.Import -> ImportScreen(); Route.Permissions -> PermissionsScreen(); Route.Privileged -> PrivilegedScreen()
        Route.Http -> HttpScreen(); Route.Mqtt -> MqttScreen(); Route.Smtp -> SmtpScreen(); Route.Services -> ServicesScreen()
        Route.Imap -> ImapScreen(); Route.Hue -> HueScreen(); Route.Language -> LanguageScreen(); Route.Scenes -> ScenesScreen(); is Route.SceneEdit -> SceneEditScreen(r.id)
        Route.Assistant -> AssistScreen(); Route.Voice -> VoiceScreen(); Route.Licences -> LicencesScreen(); is Route.Licence -> LicenceScreen(r)
        Route.Ai -> AiScreen(); is Route.Run -> RunScreen(r.id); is Route.Runs -> RunsScreen(r.macro)
    }
}
