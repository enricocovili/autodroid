package org.autodroid.app.ui.dialog

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import java.lang.ref.WeakReference
import org.autodroid.app.core.tr
import org.autodroid.app.engine.Dialogs

/** Activity trasparente, non esportata: mostra una finestra richiesta da un'azione e ne consegna l'esito. */
class DialogActivity : Activity() {
    private var req: Dialogs.Request? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val r = Dialogs.get(intent.getStringExtra("id")) ?: return finish()
        req = r; r.activity = WeakReference(this); r.started.complete(Unit)
        when (r.spec.kind) { "voice" -> if (b == null) voice(r.spec); "clip" -> {}; else -> show(r.spec) }
    }

    private fun done(r: Dialogs.Result?) { req?.result?.complete(r); close() }
    fun close() { dialog?.setOnDismissListener(null); runCatching { dialog?.dismiss() }; dialog = null; if (!isFinishing) finish() }
    override fun finish() { super.finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
    override fun onDestroy() { if (isFinishing) req?.result?.complete(null); dialog?.setOnDismissListener(null); dialog?.dismiss(); super.onDestroy() }

    /** Senza voce nelle app recenti la finestra andrebbe persa: uscire equivale ad annullare. */
    override fun onUserLeaveHint() { super.onUserLeaveHint(); if (dialog != null) done(null) }

    private fun show(s: Dialogs.Spec) {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val b = AlertDialog.Builder(this, if (night) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
        if (s.title.isNotBlank()) b.setTitle(s.title)
        val ok = s.buttons.getOrElse(0) { "OK" }; val cancel = tr("Annulla", "Cancel")
        when (s.kind) {
            "input" -> {
                val e = EditText(b.context).apply {
                    inputType = when (s.input) { "number" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED; "password" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                        "multi" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES }
                    setText(s.initial); setSelection(text.length); contentDescription = s.text.ifBlank { s.title }
                }
                val pad = (20 * resources.displayMetrics.density).toInt()
                b.setView(FrameLayout(b.context).apply { setPadding(pad, pad / 2, pad, 0); addView(e) })
                if (s.text.isNotBlank()) b.setMessage(s.text)
                b.setPositiveButton(ok) { _, _ -> done(Dialogs.Result(0, e.text.toString())) }.setNegativeButton(cancel) { _, _ -> done(null) }
                dialog = b.create().also { it.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE); it.setOnShowListener { _ -> e.requestFocus() } }
            }
            "choice" -> {
                val o = s.options.toTypedArray<CharSequence>()
                if (s.title.isBlank() && s.text.isNotBlank()) b.setTitle(s.text)
                if (s.multi) {
                    val on = BooleanArray(o.size)
                    b.setMultiChoiceItems(o, on) { _, i, v -> on[i] = v }.setPositiveButton(ok) { _, _ -> done(Dialogs.Result(0, picked = on.indices.filter { on[it] })) }
                } else b.setItems(o) { _, i -> done(Dialogs.Result(0, picked = listOf(i))) }
                b.setNegativeButton(cancel) { _, _ -> done(null) }; dialog = b.create()
            }
            else -> {
                b.setMessage(s.text).setPositiveButton(ok) { _, _ -> done(Dialogs.Result(0, ok)) }
                s.buttons.getOrNull(1)?.let { t -> b.setNegativeButton(t) { _, _ -> done(Dialogs.Result(1, t)) } }
                s.buttons.getOrNull(2)?.let { t -> b.setNeutralButton(t) { _, _ -> done(Dialogs.Result(2, t)) } }
                dialog = b.create()
            }
        }
        dialog!!.apply { setCanceledOnTouchOutside(false); setOnCancelListener { done(null) }; show() }
    }

    private fun voice(s: Dialogs.Spec) {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        if (s.text.isNotBlank()) i.putExtra(RecognizerIntent.EXTRA_PROMPT, s.text)
        if (s.initial.isNotBlank()) i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, s.initial)
        try { @Suppress("DEPRECATION") startActivityForResult(i, 1) } catch (e: ActivityNotFoundException) { done(Dialogs.Result(error = tr("Nessuna app di riconoscimento vocale installata", "No speech recognition app installed"))) }
    }
    @Deprecated("API di Activity") override fun onActivityResult(q: Int, code: Int, d: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(q, code, d)
        done(d?.takeIf { code == RESULT_OK }?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { Dialogs.Result(0, it) })
    }

    /** Android consente di leggere gli appunti solo all'app con il focus. */
    override fun onWindowFocusChanged(f: Boolean) {
        super.onWindowFocusChanged(f)
        if (!f || req?.spec?.kind != "clip") return
        val c = getSystemService(ClipboardManager::class.java).primaryClip
        done(Dialogs.Result(0, c?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()))
    }
}
