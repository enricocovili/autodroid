package org.autodroid.app.svc

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.*
import kotlin.math.abs
import org.autodroid.app.core.*
import org.autodroid.app.ui.AssistActivity

/**
 * Tenere premuta la linea in basso apre l'assistente. Android non permette di riassegnare quel gesto, quindi il servizio di accessibilità
 * mette sulla linea una striscia invisibile grande quanto lei: riconosce solo la pressione prolungata, mentre gli scorrimenti
 * (Home, app recenti, cambio app) restano al sistema, che li osserva prima di qualsiasi finestra.
 */
class NavHold(private val s: A11yService) {
    private val wm = s.getSystemService(WindowManager::class.java)
    private var view: View? = null

    fun show(on: Boolean) {
        view?.let { runCatching { wm.removeViewImmediate(it) } }; view = null
        // Con i tre pulsanti in quel punto c'è il tasto Home: non va coperto.
        if (!on || !gestures(s)) return
        val d = s.resources.displayMetrics.density; val inset = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom else 0
        val p = WindowManager.LayoutParams((WIDTH * d).toInt(), inset.takeIf { it > 0 } ?: (24 * d).toInt(), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; title = "AutoDroid hold"; if (Build.VERSION.SDK_INT >= 30) { fitInsetsTypes = 0; layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        }
        val v = Strip(); try { wm.addView(v, p); view = v } catch (e: RuntimeException) { Store.log("E", "", tr("Pressione prolungata sulla linea", "Holding the line") + ": ${e.message}") }
    }

    @SuppressLint("ViewConstructor", "ClickableViewAccessibility") private inner class Strip : View(s) {
        private var x0 = 0f; private var y0 = 0f; private val slop = ViewConfiguration.get(s).scaledTouchSlop
        private var armed = false
        private val arm = Runnable { if (!s.getSystemService(KeyguardManager::class.java).isKeyguardLocked) { armed = true; performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } }
        /**
         * Si apre quando il dito si alza: finché è sulla linea il launcher tiene in sospeso il passaggio alle app recenti, e un'attività
         * avviata in quel momento lascerebbe sotto di sé la schermata Home invece dell'app in uso.
         */
        private val fire = Runnable {
            try { s.startActivity(AssistActivity.intent(s)) } catch (e: RuntimeException) { Store.log("E", "", tr("Assistente", "Assistant") + ": ${e.message}") }
        }
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.rawX; y0 = e.rawY; stop(); postDelayed(arm, ViewConfiguration.getLongPressTimeout().toLong()) }
                MotionEvent.ACTION_MOVE -> if (abs(e.rawX - x0) > slop || abs(e.rawY - y0) > slop) stop()
                MotionEvent.ACTION_UP -> { val go = armed; stop(); if (go) postDelayed(fire, SETTLE) }
                MotionEvent.ACTION_CANCEL -> stop()
            }
            return true
        }
        private fun stop() { armed = false; removeCallbacks(arm) }
        override fun onDetachedFromWindow() { stop(); removeCallbacks(fire); super.onDetachedFromWindow() }
    }
    companion object {
        /** Larghezza della striscia in dp: poco più della linea, così il resto del bordo continua a funzionare come prima. */
        private const val WIDTH = 150
        /** Tempo in millisecondi perché il launcher chiuda il suo gesto. */
        private const val SETTLE = 120L
        fun gestures(c: android.content.Context) = Settings.Secure.getInt(c.contentResolver, "navigation_mode", 0) == 2
    }
}
