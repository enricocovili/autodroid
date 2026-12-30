package org.autodroid.app

import org.autodroid.app.engine.JsRunner
import org.junit.Assert.*
import org.junit.Test

class JsTest {
    private val vars = HashMap<String, Any?>(mapOf("n" to 3.0, "l" to listOf(1.0, "due"), "d" to mapOf("k" to true)))
    private val logs = ArrayList<String>()
    private fun js(c: String, ms: Long = 3000) = JsRunner.run(c, ms, { vars[it] }, { k, v -> vars[k] = v }, { logs += it })
    private fun err(c: String, ms: Long = 3000) = assertThrows(c, JsRunner.JsError::class.java) { js(c, ms) }.message!!

    @Test fun values() {
        assertEquals(7.0, js("getVar('n') * 2 + 1")); assertEquals("due", js("getVar('l')[1]")); assertEquals(true, js("getVar('d').k")); assertNull(js("getVar('manca')")); assertNull(js("undefined"))
        assertEquals(mapOf("a" to listOf(1.0, mapOf("b" to "x"))), js("({a:[1,{b:'x'}]})")); assertEquals("ciao 3", js("let x = 3; `ciao \${x}`"))
        js("setVar('nuovo', [1,2].map(x => x * 2)); log('fatto', {a:1})"); assertEquals(listOf(2.0, 4.0), vars["nuovo"]); assertEquals(listOf("fatto {\"a\":1}"), logs)
    }
    @Test fun noAccessToJava() {
        for (c in listOf("java.lang.System.exit(1)", "Packages.java.lang.Runtime.getRuntime()", "getClass()", "new JavaImporter()", "JavaAdapter", "importClass", "getVar.getClass()", "'a'.getClass()", "getVar('l').getClass()", "log.constructor('return java')().lang")) err(c)
        for (g in listOf("java", "Packages", "getClass", "JavaAdapter", "importPackage", "javax", "org")) assertEquals(g, "undefined", js("typeof $g"))
        assertEquals("undefined undefined", js("try { getVar(Symbol()) } catch (e) { typeof e.javaException + ' ' + typeof e.rhinoException }"))
        assertEquals("undefined", js("var o = {}; Object.getOwnPropertyNames(getVar).indexOf('class') < 0 ? typeof getVar['class'] : 'esposto'"))
    }
    @Test(timeout = 20_000) fun endlessLoopsStop() {
        for (c in listOf("while(true){}", "while(true){ try { while(true){} } catch(e) {} }", "while(true){ try { while(true){} } finally { continue } }", "for(;;) { [1,2,3].forEach(function(){}) }", "function f(){ try { f() } catch(e) { f() } } f(); while(true){}")) { val t = System.nanoTime(); err(c, 300); assertTrue(c, (System.nanoTime() - t) / 1e6 < 3000) }
        Thread.sleep(300); assertTrue("Nessuno script deve restare in esecuzione", Thread.getAllStackTraces().keys.none { it.name == "js" && it.isAlive })
    }
    @Test fun recursionAndErrors() { err("function f(){ return f() + 1 } f()"); assertTrue("riga 2" in err("var a = 1;\nboh()")); assertTrue(err("var = 1").isNotEmpty()); assertTrue("x!" in err("throw new Error('x!')")) }
    @Test fun cancel() { val t = System.nanoTime(); assertThrows(JsRunner.JsError::class.java) { JsRunner.run("while(true){}", 10_000, { null }, { _, _ -> }, {}, { System.nanoTime() - t > 200_000_000 }) }; assertTrue((System.nanoTime() - t) / 1e6 < 2000) }
}
