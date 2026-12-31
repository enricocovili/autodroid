package org.autodroid.app

import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.runBlocking
import org.autodroid.app.core.*
import org.junit.Assert.*
import org.junit.Test

class VoiceTest {
    /** Voce finta: armoniche decrescenti, con l'altezza che oscilla come nel parlato e pause tra le parole. */
    private fun voice(hz: Double, rate: Int = 24000, seconds: Double = 2.0): FloatArray { var p = 0.0; return FloatArray((rate * seconds).toInt()) { i ->
        val t = i / rate.toDouble(); p += 2 * PI * hz * (1 + .08 * sin(2 * PI * 1.5 * t)) / rate
        if (t % .5 > .4) 0f else ((1..12).sumOf { sin(it * p) / it.toDouble().pow(1.2) } * .2).toFloat() } }
    private fun wav(x: FloatArray, rate: Int, ch: Int = 1, size: Int = x.size * 2 * ch, extra: ByteArray = ByteArray(0)): ByteArray {
        val b = java.nio.ByteBuffer.allocate(44 + extra.size + x.size * 2 * ch).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(0).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(ch.toShort()).putInt(rate).putInt(rate * 2 * ch).putShort((2 * ch).toShort()).putShort(16)
        b.put(extra).put("data".toByteArray()).putInt(size); for (v in x) repeat(ch) { b.putShort((v * 32767).toInt().toShort()) }; return b.array()
    }

    @Test fun pitchTellsMaleFromFemale() {
        for (rate in listOf(16000, 22050, 24000, 48000)) for ((hz, sex) in listOf(85.0 to "m", 110.0 to "m", 135.0 to "m", 185.0 to "f", 210.0 to "f", 260.0 to "f")) {
            val h = Pitch.hz(voice(hz, rate), rate)!!; assertEquals("$hz a $rate", hz, h, hz * .08); assertEquals(sex, Pitch.sex(h))
        }
    }
    @Test fun noVoiceNoPitch() {
        assertNull(Pitch.hz(FloatArray(48000), 24000)); assertNull(Pitch.hz(FloatArray(10), 24000)); assertNull(Pitch.hz(FloatArray(0), 24000))
        val r = java.util.Random(1); assertNull(Pitch.hz(FloatArray(48000) { r.nextGaussian().toFloat() * .1f }, 24000))
    }
    @Test fun wavFiles() {
        val x = voice(120.0); val (y, r) = Pitch.wav(wav(x, 24000))!!; assertEquals(24000, r); assertEquals(x.size, y.size); assertEquals(x[1000], y[1000], .001f)
        assertEquals(x.size, Pitch.wav(wav(x, 24000, 2))!!.first.size)
        for (bad in listOf(0, -1, Int.MAX_VALUE)) assertEquals("lunghezza $bad", x.size, Pitch.wav(wav(x, 24000, size = bad))!!.first.size)
        assertEquals(x.size, Pitch.wav(wav(x, 24000, extra = "LIST".toByteArray() + byteArrayOf(4, 0, 0, 0, 1, 2, 3, 4)))!!.first.size)
        assertNull(Pitch.wav(ByteArray(0))); assertNull(Pitch.wav(ByteArray(100))); assertNull(Pitch.wav("RIFF0000WAVE".toByteArray() + ByteArray(60) { -1 }))
    }
    @Test fun languages() { for (l in listOf("it", "it-IT", "ita", "ita-ITA")) assertEquals(l, "it", Voices.lang(Locale.forLanguageTag(l))); assertEquals("en", Voices.lang(Locale.of("eng", "USA"))); assertEquals("fil", Voices.lang(Locale.forLanguageTag("fil-PH"))) }

    private val sex = mapOf("us-a-local" to "f", "us-b-local" to "m", "us-b-network" to "m", "gb-a-local" to "f", "gb-b-local" to "m", "us-c-network" to "f")
    private val all = listOf(SpeechVoice("us-c-network", "en", "US", 500, true), SpeechVoice("us-b-network", "en", "US", 400, true), SpeechVoice("us-a-local", "en", "US", 400), SpeechVoice("us-b-local", "en", "US", 400),
        SpeechVoice("gb-a-local", "en", "GB", 400), SpeechVoice("gb-b-local", "en", "GB", 400), SpeechVoice("gb-d-local", "en", "GB", 500, ready = false), SpeechVoice("it-a", "it", "IT", 400))
    private fun pick(chosen: String = "", want: String = "", country: String = "US", strict: Boolean = false, net: Boolean = true, heard: MutableList<String> = ArrayList()) =
        runBlocking { Voices.pick(Voices.ranked(all, "en", country, net), chosen, { sex[it] }, want, country, strict) { heard += it.name; sex[it.name] }?.name }

    @Test fun choosing() {
        assertNull(pick()); assertEquals("gb-b-local", pick("gb-b-local")); assertNull("voce rimossa", pick("sparita")); assertNull("altra lingua", pick("it-a"))
        assertEquals("us-b-local", pick(want = "m")); assertEquals("gb-b-local", pick(want = "m", country = "GB")); assertEquals("us-a-local", pick(want = "f"))
        assertEquals("quella scelta, se è del genere giusto", "gb-b-local", pick("gb-b-local", "m")); assertEquals("us-a-local", pick("gb-b-local", "f"))
    }
    @Test fun countryInTheBlockWins() {
        assertEquals("us-b-local", pick("gb-b-local", strict = true)); assertEquals("gb-b-local", pick("gb-b-local", country = "GB", strict = true))
        assertEquals("nessuna voce di quel paese", "gb-b-local", pick("gb-b-local", country = "IT", strict = true))
    }
    @Test fun withoutNetwork() { assertEquals("us-c-network", pick("us-c-network")); assertEquals("stesso genere, sul telefono", "us-a-local", pick("us-c-network", net = false)); assertEquals("us-b-local", pick("us-b-network", net = false)) }
    @Test fun listensToAsFewVoicesAsPossible() { val h = ArrayList<String>(); pick(heard = h); pick("gb-b-local", heard = h); assertEquals(emptyList<String>(), h); pick(want = "f", heard = h); assertEquals(listOf("us-a-local"), h) }
    @Test fun googleVoices() {
        for ((n, g) in listOf("it-it-x-itb-local" to "f", "it-it-x-kda-network" to "f", "it-it-x-itc-local" to "m", "it-it-x-itd-local" to "m", "en-us-x-iol-local" to "m", "en-us-x-tpc-network" to "f", "en-gb-x-rjs-local" to "m", "yue-hk-x-yuf-local" to "m", "bn-bd-x-ban-local" to "m", "id-id-x-dfz-local" to "f")) assertEquals(n, g, Voices.listed(n))
        assertNull(Voices.listed("it-it-x-zzz-local")); assertNull(Voices.listed("it")); assertTrue(Voices.alias("it-IT-language")); assertFalse(Voices.alias("it-it-x-itb-local"))
    }
    @Test fun onlineTwins() { assertEquals("us-b-local", Voices.twin("us-b-network")); assertEquals("us-b-local", Voices.twin("us-b-local")); assertEquals("x", Voices.twin("x")) }
}
