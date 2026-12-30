package org.autodroid.app.engine

import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import org.autodroid.app.core.*
import org.mozilla.javascript.*

/** JavaScript interpretato e isolato: nessuna classe Java, tempo e profondità limitati. Nessun import Android. */
object JsRunner {
    class JsError(m: String) : Exception(m)
    /** È un Error, quindi gli script non possono intercettarlo con try/catch. */
    private class Halt(m: String) : Error(m)

    private class Limited(val deadline: Long, val cancelled: () -> Boolean) : ContextFactory() {
        @Volatile var killed: String? = null
        override fun makeContext(): Context = super.makeContext().apply {
            optimizationLevel = -1; instructionObserverThreshold = 5_000; maximumInterpreterStackDepth = 2_000
            languageVersion = Context.VERSION_ES6; setClassShutter { false }
        }
        override fun hasFeature(cx: Context, f: Int) = if (f == Context.FEATURE_ENHANCED_JAVA_ACCESS) false else super.hasFeature(cx, f)
        override fun observeInstructionCount(cx: Context, n: Int) {
            if (killed == null) killed = if (cancelled()) "Interrotto" else if (System.nanoTime() > deadline) "Tempo massimo superato" else null
            killed?.let { throw Halt(it) }
        }
    }

    fun run(code: String, timeoutMs: Long, getVar: (String) -> Any?, setVar: (String, Any?) -> Unit, log: (String) -> Unit, cancelled: () -> Boolean = { false }): Any? {
        val res = AtomicReference<Result<Any?>>()
        val f = Limited(System.nanoTime() + timeoutMs * 1_000_000, cancelled)
        // Thread dedicato: la ricorsione ha uno stack ampio e una funzione nativa lenta (regex) non blocca la macro.
        val t = Thread(null, {
            res.set(runCatching {
                val cx = f.enterContext()
                try {
                    val s = cx.initSafeStandardObjects()
                    fun def(name: String, n: Int, body: (Array<out Any?>) -> Any?) = ScriptableObject.putProperty(s, name, object : BaseFunction(s, ScriptableObject.getFunctionPrototype(s)) {
                        override fun getFunctionName() = name
                        override fun getArity() = n
                        override fun call(c: Context, sc: Scriptable, th: Scriptable?, a: Array<out Any?>): Any? =
                            try { body(a) } catch (e: Exception) { throw ScriptRuntime.constructError("Error", e.message ?: "errore") }
                    })
                    def("getVar", 1) { a -> toJs(cx, s, getVar(Context.toString(a.getOrNull(0)))) }
                    def("setVar", 2) { a -> setVar(Context.toString(a.getOrNull(0)), fromJs(cx, s, a.getOrNull(1))); Undefined.instance }
                    def("log", 1) { a -> log(a.joinToString(" ") { fromJs(cx, s, it).show() }); Undefined.instance }
                    fromJs(cx, s, cx.evaluateString(s, code, "script", 1, null))
                } finally { Context.exit() }
            })
        }, "js", 4L shl 20).apply { isDaemon = true; start() }
        val hard = System.nanoTime() + (timeoutMs + 1500) * 1_000_000
        while (t.isAlive && System.nanoTime() < hard && !cancelled()) t.join(20)
        val r = res.get() ?: throw JsError(if (cancelled()) "Interrotto" else "Tempo massimo superato")
        return r.getOrElse { e ->
            throw when (e) {
                is Halt -> JsError(e.message!!)
                is RhinoException -> JsError("riga ${e.lineNumber()}: ${e.details()}")
                is StackOverflowError -> JsError("Ricorsione troppo profonda")
                is OutOfMemoryError -> JsError("Memoria esaurita")
                else -> JsError(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun toJs(cx: Context, s: Scriptable, v: Any?): Any? = when (v) {
        null -> null
        is String, is Boolean -> v
        is Number -> v.toDouble()
        else -> NativeJSON.parse(cx, s, v.toJson().toString()) { _, _, _, a -> a[1] }
    }
    private fun fromJs(cx: Context, s: Scriptable, v: Any?): Any? = when (v) {
        null, is Undefined -> null
        is Boolean -> v
        is Number -> v.toDouble()
        is CharSequence -> v.toString()
        is Scriptable -> when (val j = NativeJSON.stringify(cx, s, v, null, null)) { is CharSequence -> Json.parseToJsonElement(j.toString()).toValue(); else -> Context.toString(v) }
        else -> Context.toString(v)
    }
}
