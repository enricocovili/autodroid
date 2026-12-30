package org.autodroid.app

import java.time.LocalDateTime
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Decisioni di foto e registrazioni: durate, nomi, spazio, e soprattutto chi ferma cosa. */
class CaptureTest {
    companion object {
        private var next: Take? = null
        init {
            fun act(t: String, run: suspend (Args) -> Unit) = Registry.add(Def(Kind.ACTION, t, Cat.AUDIO, t, t, emptyList(), emptySet(), run = run))
            // Come «Avvia» senza attesa: la macro prosegue e la registrazione resta al servizio.
            act("t_rec") { a -> val t = next!!; Captures.open(t); t.accept(); t.started.complete("content://x"); Captures.follow(t, currentCoroutineContext()[Job]!!) }
            act("t_sleep") { delay(it.num("ms").toLong()) }
        }
    }
    private fun take(k: Medium = Medium.AUDIO, id: String? = "m1", wait: Boolean = false) = Take(k, "M", id, 60_000, wait)
    private fun saved(t: Take, w: Why) = t.finish(End("content://x", w))
    private fun refused(f: () -> Unit) = assertThrows(ActionError::class.java) { f() }
    @After fun free() { Captures.current?.finish(End(null, Why.ERROR)); Medium.entries.forEach { k -> Captures.find(k)?.let(Captures::collected) } }

    @Test fun durationsAlwaysHaveALimit() {
        assertEquals(60_000L, Medium.VIDEO.millis(60.0)); assertEquals(1_800_000L, Medium.VIDEO.millis(1e12)); assertEquals(10_800_000L, Medium.AUDIO.millis(Double.POSITIVE_INFINITY))
        assertEquals(1_000L, Medium.AUDIO.millis(0.01)); assertEquals(2_500L, Medium.AUDIO.millis(2.5))
        for (bad in listOf(0.0, -5.0, Double.NaN)) assertNull(Medium.VIDEO.millis(bad))
        // I limiti interni dei registratori sono Int in millisecondi.
        for (m in Medium.entries) assertTrue(m.cap * 1000L + 3_000 < Int.MAX_VALUE)
    }
    @Test fun namesSortByTimeAndFoldersMatchTheAndroidVersion() {
        val t = LocalDateTime.of(2026, 3, 4, 5, 6, 7, 8_000_000)
        assertEquals("AutoDroid_20260304_050607_008.mp4", Medium.VIDEO.file(t)); assertTrue(Medium.PHOTO.file(t) < Medium.PHOTO.file(t.plusNanos(1_000_000)))
        assertEquals("Music/AutoDroid", Medium.AUDIO.folder(30)); assertEquals("Recordings/AutoDroid", Medium.AUDIO.folder(31)); assertEquals("Movies/AutoDroid", Medium.VIDEO.folder(36)); assertEquals("Pictures/AutoDroid", Medium.PHOTO.folder(29))
    }
    @Test fun roomLeavesFreeSpace() {
        assertNull(CaptureRules.room(0)); assertNull(CaptureRules.room(CaptureRules.KEEP + CaptureRules.LEAST - 1))
        assertEquals(CaptureRules.LEAST, CaptureRules.room(CaptureRules.KEEP + CaptureRules.LEAST)); assertEquals(CaptureRules.BIGGEST, CaptureRules.room(500_000_000_000))
    }
    @Test fun rotationFollowsThePhone() {
        assertEquals(listOf(0, 3, 2, 1, 0), listOf(0, 90, 180, 270, 359).map { CaptureRules.rotation(it) }); assertNull(CaptureRules.rotation(-1))
    }
    @Test fun clock() = assertEquals(listOf("0:00", "1:05", "1:02:03"), listOf(999L, 65_000L, 3_723_000L).map { CaptureRules.clock(it) })
    @Test fun lostCameraAndFullStorageAreNotNormalEndings() {
        assertEquals(listOf(Why.TIME, Why.SIZE, Why.STORAGE, Why.CAMERA, Why.ERROR), listOf(9, 2, 3, 4, 8).map { CaptureRules.videoEnd(it) })
        assertEquals(setOf(0, 2, 9), (0..10).filter { CaptureRules.whole(it) }.toSet())
        assertFalse(Why.CAMERA.expected); assertFalse(Why.STORAGE.expected); assertFalse(Why.MACRO.expected); assertTrue(Why.USER.expected)
    }

    @Test fun onlyOneRecordingAtATime() {
        val a = take(Medium.VIDEO); Captures.open(a); refused { Captures.open(take()) }
        assertSame(a, Captures.find(Medium.VIDEO)); assertNull(Captures.find(Medium.AUDIO))
        saved(a, Why.TIME); Captures.open(take())
    }
    @Test fun firstReasonAndFirstOutcomeWin() = runBlocking {
        val t = take(); assertTrue(t.ask(Why.USER)); assertFalse(t.ask(Why.TIME)); assertEquals(Why.USER, t.stop.await())
        assertTrue(saved(t, Why.USER)); assertFalse(t.finish(End(null, Why.ERROR))); assertEquals("content://x", t.ended.await().uri)
    }
    @Test fun givingUpBeforeTheServiceStartsFreesThePlace() {
        val t = take(); Captures.open(t); t.drop(Why.MACRO)
        assertTrue(t.ended.isCompleted); assertNull(Captures.current); assertFalse("il servizio non deve più registrare", t.accept()); assertNull(Captures.find(Medium.AUDIO))
    }
    @Test fun givingUpAfterTheServiceStartedLeavesTheFileToIt() {
        val t = take(); Captures.open(t); assertTrue(t.accept()); assertFalse(t.accept()); t.drop(Why.MACRO)
        assertTrue(t.stop.isCompleted); assertFalse(t.ended.isCompleted); assertSame(t, Captures.current)
    }
    @Test fun stopFindsARecordingThatEndedByItselfOnlyOnce() {
        val t = take(); Captures.open(t); t.accept(); t.started.complete("content://x"); t.ask(Why.TIME); saved(t, Why.TIME)
        assertNull(Captures.current); assertSame(t, Captures.find(Medium.AUDIO)); assertNull(Captures.find(Medium.VIDEO)); Captures.collected(t); assertNull(Captures.find(Medium.AUDIO))
        // Se una macro ne aspettava la fine, il file l'ha già ricevuto lei.
        val w = take(wait = true); Captures.open(w); w.accept(); w.started.complete("content://y"); saved(w, Why.TIME); assertNull(Captures.find(Medium.AUDIO))
    }

    private fun run(t: Take, vararg after: Node): Pair<Macro, Job> { next = t; val m = Macro(id = t.macroId!!, name = "M", actions = listOf(Node("t_rec")) + after); return m to Engine.start(m, Scope(m), "t")!! }
    private val long = Node("t_sleep", mapOf("ms" to "60000"))
    private suspend fun Take.why() = withTimeout(3_000) { stop.await() }

    @Test fun recordingOutlivesAMacroThatEndsNormally() = runBlocking {
        val t = take(id = "r1"); val (m, j) = run(t); j.join(); delay(50); assertFalse(t.stop.isCompleted)
        // …ma «Ferma» su un'altra macro non la tocca, e «Ferma» sulla sua sì, anche se è già finita.
        Engine.cancel("altra"); assertFalse(t.stop.isCompleted); Engine.cancel(m.id); assertEquals(Why.MACRO, t.why())
    }
    @Test fun cancellingTheRunStopsTheRecording() = runBlocking {
        val t = take(id = "r2"); val (_, j) = run(t, long); withTimeout(3_000) { t.started.await() }; delay(50); assertFalse(t.stop.isCompleted)
        j.cancel(); assertEquals(Why.MACRO, t.why())
    }
    @Test fun stopAllStopsEveryRecordingEvenWithoutAMacro() = runBlocking {
        val t = take(id = null); Captures.open(t); Engine.cancelAll(); assertEquals(Why.MACRO, t.why())
    }
}
