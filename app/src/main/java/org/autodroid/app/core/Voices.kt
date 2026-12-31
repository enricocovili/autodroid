package org.autodroid.app.core

import java.util.Locale
import kotlin.math.sqrt

// Nessun import Android: provato in JVM.

/** Voce del motore di sintesi. [ready] = già scaricata; [online] = il testo passa dai server del motore. */
data class SpeechVoice(val name: String, val lang: String, val country: String, val quality: Int = 300, val online: Boolean = false, val ready: Boolean = true)

object Voices {
    const val FEMALE = "f"; const val MALE = "m"
    /** Voce scelta dall'utente per una lingua. */
    fun key(lang: String) = "tts_voice_$lang"

    private val short by lazy { Locale.getISOLanguages().associateBy { runCatching { Locale.forLanguageTag(it).isO3Language }.getOrDefault(it) } }
    /** Lingua in due lettere: alcuni motori usano «ita» invece di «it». */
    fun lang(l: Locale): String = Locale.forLanguageTag(l.toLanguageTag()).language.let { short[it] ?: it }

    /** Google ha la stessa voce in due versioni, «…-local» e «…-network»: basta ascoltarne una. */
    fun twin(name: String) = if (name.endsWith("-network")) name.removeSuffix("-network") + "-local" else name

    /**
     * Genere delle voci di Google, che nei nomi non lo dicono: lingua, femminili / maschili.
     * Dati di github.com/HadrienGardeur/web-speech-recommended-voices, pubblico dominio (CC0 1.0).
     * In indonesiano dfz e idd erano scambiate: misurate a 200 e 126 Hz.
     */
    private val google: Map<String, String> by lazy { """
        ar-xa arc,arz/ard,are; bg-bg ifk/; bn-bd /ban; bn-in bnf,bnx/bin,bnm; ca-es caf/; cmn-cn ccc,ssa/ccd,cce; cmn-tw ctc/ctd,cte; cs-cz jfs/; da-dk kfm,sfp,vfb/nmm; de-de dea,nfh/deb,deg; el-gr vfz/;
        en-au aua,aub,auc,aud/; en-gb gba,gbc,gbg/gbb,gbd,rjs; en-in ena,enc/end,ene; en-us iob,iog,sfg,tpc,tpf/iol,iom,tpd; es-es eea,eec,eee/eed,eef; es-us esc,sfb/esd,esf; fi-fi afi/; fr-ca
        caa,cac/cab,cad; fr-fr fra,frc,vlf/frb,frd; he-il hec,hee/heb,hed; hi-in hia,hic/hid,hie; hr-hr hra/hrb; hu-hu kfl/; id-id idc,dfz/idd,ide; it-it itb,kda/itc,itd; ja-jp htm,jab/jac,jad; kn-in knf/knm;
        ko-kr ism,kob/koc,kod; mr-in mrf/; ms-my msc,mse/msd,msg; nb-no cfl,rfj,tfs/cmj,tmg; nl-be bec/bed; nl-nl lfc,tfb,yfr/bmh,dma; pl-pl afb,oda,zfg/bmg,jmk; pt-br afs,pte/ptd; pt-pt jfb,sfs/jmn,pmj;
        ro-ro vfv/; ru-ru dfc,ruc,rue/rud,ruf; sk-sk sfk/; sl-si frm/; sv-se afp,cfg,lfs/cmh,dmc; ta-in tac/tad; te-in tef/tem; th-th mol/; tr-tr cfs,efu,mfm/ama,tmc; uk-ua hfd/; vi-vn vic,vid,vif/gft,vie;
        yue-hk jar,yuc/yud,yue,yuf
    """.trim().split(";").flatMap { r -> val (l, v) = r.trim().split(Regex("\\s+"), 2); v.split("/").zip(listOf(FEMALE, MALE)).flatMap { (n, s) -> n.split(",").filter { it.isNotBlank() }.map { "$l-x-${it.trim()}" to s } } }.toMap() }
    fun listed(name: String): String? = google[twin(name).lowercase().removeSuffix("-local")]
    /** «it-IT-language» è un altro nome della voce predefinita. */
    fun alias(name: String) = name.endsWith("-language")

    /** Voci utilizzabili per [lang], dalla più adatta: stesso paese, sul telefono, qualità migliore. */
    fun ranked(all: List<SpeechVoice>, lang: String, country: String, network: Boolean): List<SpeechVoice> =
        all.filter { it.lang == lang && it.ready && (network || !it.online) }.sortedWith(compareBy<SpeechVoice> { it.country != country }.thenBy { it.online }.thenByDescending { it.quality }.thenBy { it.name })

    /**
     * Voce da usare, null = quella predefinita del motore. [chosen] è quella delle impostazioni, [want] il genere chiesto dal blocco.
     * [strict] = il paese è scritto nel blocco: «en-GB» vale più di una voce americana scelta nelle impostazioni.
     */
    suspend fun pick(ranked: List<SpeechVoice>, chosen: String, known: (String) -> String?, want: String, country: String, strict: Boolean, sex: suspend (SpeechVoice) -> String?): SpeechVoice? {
        val c = ranked.firstOrNull { it.name == chosen }
        if (c != null && (!strict || c.country == country || ranked.none { it.country == country }) && (want.isEmpty() || sex(c) == want)) return c
        // La voce scelta ora non è disponibile, per esempio senza rete: se ne cerca una dello stesso genere.
        val w = want.ifEmpty { if (chosen.isEmpty()) "" else known(chosen).orEmpty() }
        if (w.isEmpty()) return null
        for (v in ranked) if (sex(v) == w) return v
        return null
    }
}

/** Android non dice se una voce è maschile o femminile: si misura l'altezza di una frase di prova. */
object Pitch {
    private const val RATE = 8000
    /** Su 32 voci di Google le maschili arrivano a 135 Hz e le femminili partono da 170. */
    fun sex(hz: Double) = if (hz < 152) Voices.MALE else Voices.FEMALE

    /** Campioni e frequenza di un WAV PCM a 16 bit; null se è altro. */
    fun wav(b: ByteArray): Pair<FloatArray, Int>? {
        fun u16(i: Int) = (b[i].toInt() and 255) or ((b[i + 1].toInt() and 255) shl 8)
        fun i32(i: Int) = u16(i) or (u16(i + 2) shl 16)
        fun id(i: Int) = String(b, i, 4, Charsets.ISO_8859_1)
        if (b.size < 44 || id(0) != "RIFF" || id(8) != "WAVE") return null
        var p = 12; var ch = 0; var rate = 0
        while (p + 8 <= b.size) {
            val size = i32(p + 4)
            if (id(p) == "fmt " && p + 24 <= b.size) { if (u16(p + 8) != 1 || u16(p + 22) != 16) return null; ch = u16(p + 10); rate = i32(p + 12) }
            if (id(p) == "data") {
                if (ch !in 1..8 || rate !in RATE..192_000) return null
                // Alcuni motori non aggiornano la lunghezza: si legge fino in fondo al file.
                val n = (if (size <= 0 || size > b.size - p - 8) b.size - p - 8 else size) / (2 * ch); val at = p + 8
                return FloatArray(n) { u16(at + it * 2 * ch).toShort() / 32768f } to rate
            }
            if (size < 0 || size > b.size) return null
            p += 8 + size + (size and 1)
        }
        return null
    }

    /** Altezza della voce in hertz, null se non c'è abbastanza parlato. È il quartile basso: l'intonazione alza la media, ma il fondo di una voce maschile resta basso. */
    fun hz(samples: FloatArray, rate: Int): Double? {
        val k = maxOf(1, rate / RATE); val r = rate.toDouble() / k
        val x = FloatArray(samples.size / k) { i -> var s = 0f; for (j in 0 until k) s += samples[i * k + j]; s / k }
        val lo = (r / 400).toInt(); val hi = (r / 65).toInt(); val w = (r * .04).toInt(); val step = (r * .02).toInt()
        val starts = (0..x.size - w - hi step step).toList(); if (starts.isEmpty()) return null
        fun energy(a: Int): Double { var e = 0.0; for (i in a until a + w) e += x[i] * x[i]; return e }
        val loud = starts.maxOf(::energy) * .02; if (loud < 1e-6) return null
        val found = ArrayList<Double>(); val c = DoubleArray(hi + 1)
        for (a in starts) {
            val e = energy(a); if (e < loud) continue
            for (l in lo..hi) { var s = 0.0; for (i in a until a + w) s += x[i] * x[i + l]; c[l] = s / sqrt(e * energy(a + l) + 1e-12) }
            val top = (lo..hi).maxOf { c[it] }; if (top < .6) continue
            // Il primo picco quasi alto quanto il massimo: i successivi sono multipli del periodo.
            val l = (lo + 1 until hi).firstOrNull { c[it] >= top * .88 && c[it] >= c[it - 1] && c[it] >= c[it + 1] } ?: continue
            found += r / l
        }
        return if (found.size < 8) null else found.sorted()[found.size / 4]
    }
}
