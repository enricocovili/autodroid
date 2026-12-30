package org.autodroid.app.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.autodroid.app.svc.CaptureService

/**
 * Schermata trasparente con una scritta, non esportata. Android concede fotocamera e microfono solo a un'app visibile:
 * qui si scatta la foto, oppure si avvia [CaptureService], che può poi continuare a registrare da solo. Poi si chiude.
 */
class CaptureActivity : Activity() {
    private val scope = MainScope(); private var work: Job? = null; private var up = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val r = Captures.get(intent.getStringExtra("id")) ?: return finish()
        val me = WeakReference(this); r.close = { me.get()?.finish() }
        label(if (r is Snap) tr("AutoDroid sta scattando una foto…", "AutoDroid is taking a photo…") else tr("AutoDroid sta avviando una registrazione…", "AutoDroid is starting a recording…"))
        work = scope.launch {
            // A schermo spento l'activity può fermarsi e ripartire: si comincia quando è visibile e stabile.
            do delay(150) while (!up || !Kit.interactive())
            r.shown.complete(Unit)
            when (r) {
                is Snap -> try { r.result.complete(Cam.photo(r)) } catch (e: CancellationException) { throw e } catch (e: Throwable) { r.result.completeExceptionally(ActionError(e.message ?: e.javaClass.simpleName)) }
                is Take -> { CaptureService.start(this@CaptureActivity, r); select<Unit> { r.started.onJoin {}; r.ended.onJoin {} } }
            }
            finish()
        }
    }
    override fun onResume() { super.onResume(); up = true }
    override fun onStop() {
        super.onStop(); up = false
        // Coperta da un'altra schermata: la fotocamera non è più concessa. Le registrazioni invece sono già del servizio.
        val r = Captures.get(intent.getStringExtra("id")); if (r is Snap && r.shown.isCompleted && !isFinishing) scope.launch { delay(1_500); if (!up) { r.result.completeExceptionally(ActionError(tr("Foto interrotta: un'altra schermata ha coperto AutoDroid", "Photo interrupted: another screen covered AutoDroid"))); finish() } }
    }
    override fun finish() { super.finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
    override fun onDestroy() {
        (Captures.get(intent.getStringExtra("id")) as? Snap)?.result?.completeExceptionally(ActionError(tr("Foto annullata", "Photo cancelled")))
        scope.cancel(); super.onDestroy()
    }

    private fun label(s: String) {
        val d = resources.displayMetrics.density; fun dp(v: Int) = (v * d).toInt()
        val t = TextView(this).apply { text = s; setTextColor(Color.WHITE); textSize = 15f; setPadding(dp(18), dp(10), dp(18), dp(10)); background = GradientDrawable().apply { setColor(0xE6202124.toInt()); cornerRadius = 24 * d } }
        setContentView(FrameLayout(this).apply { fitsSystemWindows = true; addView(t, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(40) }) })
    }
}
