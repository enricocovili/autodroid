package org.autodroid.app.engine

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.autodroid.app.core.*

// Nessun import Android: provato in JVM.

/** Dati di una lingua per Tesseract: dimensione e impronta sono fissate qui, quindi un file diverso viene rifiutato. */
class OcrLang(val code: String, val size: Long, val sha: String, val it: String, val en: String) { val label get() = tr(it, en) }

object OcrLangs {
    /** Revisione del repository ufficiale tesseract-ocr/tessdata_fast da cui vengono i file e la tabella. */
    const val REVISION = "88169441a5a6de8aa40939d709b3db1ab4270774"
    const val BASE = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/$REVISION"
    val all: List<OcrLang> by lazy { TABLE.trim().lines().map { l -> l.trim().split("|").let { OcrLang(it[0], it[1].toLong(), it[2], it[3], it[4]) } } }
    fun get(code: String) = all.firstOrNull { it.code == code }
    fun file(dir: File, code: String) = File(dir, "$code.traineddata")
    fun installed(dir: File): Set<String> = all.map { it.code }.filterTo(LinkedHashSet()) { file(dir, it).isFile }

    /** «ita+eng», «ita, eng» o «ita eng»: solo codici della tabella, perché diventano nomi di file. */
    fun parse(s: String): List<String> = s.split('+', ',', ' ', ';', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().onEach { c -> if (get(c) == null) fail(tr("Lingua sconosciuta per la lettura del testo", "Unknown language for reading text") + ": ${c.take(20)}") }
    /** Lingue da usare: la prima pesa di più, quindi tra quelle scaricate viene prima la lingua dell'app. */
    fun choose(want: List<String>, have: Set<String>, first: String): List<String> {
        val page = tr("Scaricala in Impostazioni → Testo, traduzione e trascrizione", "Download it in Settings → Text, translation and transcription")
        if (want.isEmpty() && have.isEmpty()) fail(tr("Nessuna lingua scaricata per leggere le immagini. ", "No language downloaded for reading pictures. ") + page)
        (want - have).firstOrNull()?.let { fail(tr("Lingua non scaricata", "Language not downloaded") + ": ${get(it)?.label ?: it} ($it). " + page) }
        return want.ifEmpty { have.sortedByDescending { it == first } }
    }

    /** Impronta di un file come la calcola git: è quella pubblicata dal repository. */
    fun gitSha(f: File): String {
        val d = MessageDigest.getInstance("SHA-1"); d.update("blob ${f.length()}\u0000".toByteArray())
        f.inputStream().use { i -> val b = ByteArray(65536); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }
    /** Il file prende il suo nome definitivo solo dopo il controllo: un download interrotto o alterato non viene mai usato. */
    fun fetch(l: OcrLang, dir: File, base: String = BASE) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException(tr("Impossibile creare la cartella", "Cannot create folder"))
        val tmp = File(dir, "${l.code}.download")
        try {
            val r = HttpClient.send(HttpCall("$base/${l.code}.traineddata", timeoutMs = 30_000, follow = false, file = tmp, maxBytes = l.size))
            if (r.code != 200) throw IOException("HTTP ${r.code}")
            if (tmp.length() != l.size || gitSha(tmp) != l.sha) throw IOException(tr("Il file scaricato non corrisponde a quello ufficiale: non è stato salvato", "The downloaded file does not match the official one: it was not saved"))
            if (!tmp.renameTo(file(dir, l.code))) throw IOException(tr("Impossibile salvare il file", "Cannot save the file"))
        } finally { tmp.delete() }
    }

    /** codice|byte|impronta git|italiano|inglese. Esclusi i file che non sono lingue (equ, osd) e il segnaposto frk. */
    private const val TABLE = """
        afr|2652786|09e69cf5478cd6a0fb3ec5e7e7fa95a04f5cafb3|Afrikaans|Afrikaans
        amh|5470094|7a302b2bf6306c34177f594e0824eafc48906965|Amarico|Amharic
        ara|1432056|c8d129c67821c1592cac46836686b057ecc203dc|Arabo|Arabic
        asm|2045427|086035c6eacd5788c1f06d58c250023cee2aeb28|Assamese|Assamese
        aze|3524817|86fb79d3a90f5a1a076634e73690a0ca30517442|Azero|Azerbaijani
        aze_cyrl|1943690|90c085bca100b8afbdac06e5a3357ddbc81a0d50|Azero (cirillico)|Azerbaijani (Cyrillic)
        bel|3692098|65d83dad535f876de31847f5fa2ff1bdd57c7bab|Bielorusso|Belarusian
        ben|855841|7e9054d1de309714009a85555f5276168d41af9c|Bengalese|Bengali
        bod|1966440|7bb5029466eaef46aad59fc23b96648df0e4f176|Tibetano|Tibetan
        bos|2498242|95bed5c32e3759347db0471569303f06e3485f42|Bosniaco|Bosnian
        bre|6335007|c01691329561938fb7d491ea7611c591202952dd|Bretone|Breton
        bul|1675212|1e65588d127d918ef3ba95b785b446f15827d60f|Bulgaro|Bulgarian
        cat|1146012|3fcd350dd2bb76503de90249111fff4e3c6aa0f0|Catalano|Catalan
        ceb|716214|5a1b96928e54b175db96f00d2aa84b5878d301b9|Cebuano|Cebuano
        ces|3795684|dd6fc79a62f9fcd1c7c6da06b31bb4fdb10dc173|Ceco|Czech
        chi_sim|2469156|388bac276d033d06e5ed5ba7a7ad14ae58f97dab|Cinese semplificato|Chinese, simplified
        chi_sim_vert|1927902|f9898e91068a9d04bcacf6d2a244da40e9f30c0c|Cinese semplificato (verticale)|Chinese, simplified (vertical)
        chi_tra|2366642|1955cd8b8d076b898616e9c2c1ace65b43105356|Cinese tradizionale|Chinese, traditional
        chi_tra_vert|1824756|94bc5dbd7fa25dd89ac9c5bd18f3fc6d8409aa0e|Cinese tradizionale (verticale)|Chinese, traditional (vertical)
        chr|374944|e0799a2b888466e5bc2ca60f1f2fb4a7ff4c6990|Cherokee|Cherokee
        cos|2299099|3105b7fb0cd6c26f4fb144ec5d594430e88927cb|Corso|Corsican
        cym|2208919|900cf17f74514934f87e9a8df3b29cb16b5606fe|Gallese|Welsh
        dan|2580059|85501b582937493f9ae6a64ccd0a6bb0a2ea33d5|Danese|Danish
        deu|1525436|97ed7b2b60f2771c07040660ef0f6daf596dc7bf|Tedesco|German
        deu_latf|6423085|5c99b94fe94d08f58aac9e14b75f65a31c3152f7|Tedesco (caratteri gotici)|German (Fraktur)
        div|1774535|53b46df7d6ae94f75913d6377182867ea09d950b|Maldiviano|Dhivehi
        dzo|449596|3c31175be56ab4db42af614f384ea52ce949082c|Dzongkha|Dzongkha
        ell|1419514|ed98ae1a88d84414da316e6eeab3232f2c68639b|Greco|Greek
        eng|4113088|bbef4675053b5b468cdb477053e28b1c698ba08e|Inglese|English
        enm|3101551|e49b5b86da60f2e728ff2b7f4357692ac32b6a6d|Inglese medio|Middle English
        epo|4728393|235fc67adf52f43d34b409d44d426d560aefc8e3|Esperanto|Esperanto
        est|4458101|a2b52c3388358e6dfc4eb8d64d8fc6afbb3630ea|Estone|Estonian
        eus|5175921|6247f975443ec82c219c39e0b5ea76b4833c82fe|Basco|Basque
        fao|3439772|1b845e73759785908aef57161ae4c86a70cce622|Faroese|Faroese
        fas|431500|1a17ee02076107e73abd15d2038389150c8f824f|Persiano|Persian
        fil|1841715|785f80decce6ddb6b50bd99f4840414359c806ff|Filippino|Filipino
        fin|7865732|73f92402f1891b9066e0e145f245145a2402105c|Finlandese|Finnish
        fra|1130365|d9e2b2160be0d1ca3b8f1bf2730fae476ef3b4a6|Francese|French
        frm|2024948|ed06039efef821b78f22c86abb6c5aea7f02461e|Francese medio|Middle French
        fry|1906018|17199d2c33e201d6ad4003a6c86db5f8f273ddc1|Frisone occidentale|Western Frisian
        gla|3068307|e8bae7f1863dd1872ab7d2b2e7f319874c480e60|Gaelico scozzese|Scottish Gaelic
        gle|1181824|a7abc7be9aadc862b31ab7c7bc672051cd0245fb|Irlandese|Irish
        glg|2554555|7bc00b38f40f8de1575397f7d05387e5fbbacca4|Galiziano|Galician
        grc|2246328|e94990006fc18e88ab120e7ca6681cc3b290269b|Greco antico|Ancient Greek
        guj|1418394|151b9aad2945e3103118e5d36eee288f631d985a|Gujarati|Gujarati
        hat|1976902|30d3baeaeef791781d782e58feb415b25921df3f|Creolo haitiano|Haitian Creole
        heb|961404|7356caf3cddc9c867fe6727e17726727b8284608|Ebraico|Hebrew
        hin|1122751|a8f0aaec09378115b12a2c6287c57695d082aea2|Hindi|Hindi
        hrv|4103348|6dd4f8638a58eb0663e8f9a80a355c505dcf01a6|Croato|Croatian
        hun|5296273|5d24fa8e922d6b57853dcb0cc490060c76643cab|Ungherese|Hungarian
        hye|3463717|ec2e2f3adea785e8964b9771871c44349a6e1b40|Armeno|Armenian
        iku|2802266|6eab87ffe818b5f89baa869c458cb0a6dbed6b2d|Inuktitut|Inuktitut
        ind|1122661|3013f50cd2af9aceca00e865ed889144865f0848|Indonesiano|Indonesian
        isl|2278973|20d3bdf8cb8f2289a1f45aa9cdf4ddf2a22e7462|Islandese|Icelandic
        ita|2701314|edbffbe0e51892b240630b5eeabededa7e7c9c4f|Italiano|Italian
        ita_old|3286123|c8a2c3c3d8c82a2d953b0fc64b949c1aa0918c09|Italiano antico|Old Italian
        jav|2982741|3155b8184d50af28dbf8dcbd972e26b388ab1581|Giavanese|Javanese
        jpn|2471260|c4178f89991bde90b7fdc647e3e1901868423bd0|Giapponese|Japanese
        jpn_vert|3037480|43f38defe4b83588876d0d7a6dee928be1b73af0|Giapponese (verticale)|Japanese (vertical)
        kan|3608331|78252baeed24bcf327e62226c321c60242108a24|Kannada|Kannada
        kat|2524769|1a3ae11fdd248891dd3fc74f156a0ce246ec1a15|Georgiano|Georgian
        kat_old|423167|f4ae5ab4b3fe4bb3226639d9b23fa71513a40ec8|Georgiano antico|Old Georgian
        kaz|4734644|f889e2b8ffd093d4f2dff8ffca2fa0b73296c028|Kazako|Kazakh
        khm|1446926|d466dc2a7e35bf90cb7b54364985703728398687|Khmer|Khmer
        kir|9928497|3e04f2954f33dd021b95de4befffb68904d9e142|Kirghiso|Kyrgyz
        kmr|3568615|d1afefb7c5a67e273c6612aba77753021506b557|Curdo (kurmanji)|Kurdish (Kurmanji)
        kor|1677415|60986d44497689f3abace0b148199476d93292e1|Coreano|Korean
        kor_vert|1113715|ea0a4963591f153a21c8f237de2a1c644b57f2b9|Coreano (verticale)|Korean (vertical)
        lao|6386744|10bd41ae9352889f85a489eb3183eb0cbebc2516|Lao|Lao
        lat|3187463|30dab6a24339f262d1eb21a3ee272d16c46aeba3|Latino|Latin
        lav|2717247|71d925c8b6c73980157fd0128412b46e6e8396b5|Lettone|Latvian
        lit|3154896|af9e2b3cd6a65650206b7d89f1b93b51683b9692|Lituano|Lithuanian
        ltz|2606426|c1ac5b922bbcad34b2654ba471c0a752c0397404|Lussemburghese|Luxembourgish
        mal|5275996|70e96f02cbc2f26630225112cd323a7f0b6ccdf3|Malayalam|Malayalam
        mar|2118233|79138fadcdb256ec7b59e3bf9df18bd5fb492bee|Marathi|Marathi
        mkd|1600188|fb0b245fb9ec61696e818887a70d8413b2914905|Macedone|Macedonian
        mlt|2308796|4242f9cd016987f16feb06973e988eced9604787|Maltese|Maltese
        mon|2137042|2ef212c519edc66ff2508f48dbe1bb836a4ea274|Mongolo|Mongolian
        mri|862973|eab6b1a98e4b6ed510d6443a5e3d14519da3b338|Maori|Maori
        msa|1747801|f0e2b8bef0a681f09baac99a418529205ee80201|Malese|Malay
        mya|4640561|cf28ddca604dc7f46bc34f2f4c6a193a0706c03b|Birmano|Burmese
        nep|1002911|948e365b55f9fe8179dde2ff0134feffb210496e|Nepalese|Nepali
        nld|6050296|53ce95a9c2488a9a0228939944a184157373d0ae|Olandese|Dutch
        nor|3610079|9209df2c9904c127437c07e16c287cdefd024e7c|Norvegese|Norwegian
        oci|6322087|4017d4405b09333f22a3de2a4d30cf009bdb4a9b|Occitano|Occitan
        ori|1480066|ae0f9ed13d5c9ad4a4de57c7266c434b83a9f583|Odia|Odia
        pan|497721|d4f00533a6c76ce4045aa6ad40b39f47eeaa333f|Punjabi|Punjabi
        pol|4765518|2382f568f0ce0c4c0a7f4380a291255514e5e97f|Polacco|Polish
        por|1982756|e9f373e95c66b4bf557c263721ef31f78e5bc301|Portoghese|Portuguese
        pus|1772087|220cdf92efdc76a227439c0b8734196af9743b98|Pashto|Pashto
        que|5026336|d80c1f308973b3129183843759f23fdcb1c5c2be|Quechua|Quechua
        ron|2376323|04cd2bc7b471431354e9446e973f3472f442e189|Rumeno|Romanian
        rus|3861738|b146cb2263acbc6383f8e92ea0ce759537687bb8|Russo|Russian
        san|12404677|3df043f3247fd41a21ac47c3b199bc87643e984b|Sanscrito|Sanskrit
        sin|1727413|d0c8584e78c44666efcd7fbd47940a8a1121550d|Singalese|Sinhala
        slk|4427661|ca99e3e82f69a0e16b48cdfec3c4e706758269f2|Slovacco|Slovak
        slv|3003829|835954e891897d3c8b63db48cb5c2712ef2e6b11|Sloveno|Slovenian
        snd|1694035|1ef6548d22977dc1f236be879dce3a62ac6a47ed|Sindhi|Sindhi
        spa|2294433|72e901f13ca52cfe34cf239a368b9ed3c0ddaf26|Spagnolo|Spanish
        spa_old|2894755|42b281f55736b2f714598accfc2a78f409db1f0c|Spagnolo antico|Old Spanish
        sqi|1874705|9624fbf33452a95dd5a0a3a93fe9876108104895|Albanese|Albanian
        srp|2149931|530fb4b1cb27f369bbee7eb0add89bfd73d6f15c|Serbo|Serbian
        srp_latn|3281787|5f81e591adad58a179a2d371aacccaf0801f93a2|Serbo (latino)|Serbian (Latin)
        sun|1369500|894891425c1fe302ce1d8f115a3c00967c6c2832|Sundanese|Sundanese
        swa|2167651|633d73b35869600452eec58dcd9036cc702c3e48|Swahili|Swahili
        swe|4167034|684e1fa66e4a55b983febf5f9ed04f26ad946e59|Svedese|Swedish
        syr|2207208|462aefc8a1485ae4c38db82f7f50fd105bf30195|Siriaco|Syriac
        tam|3237963|fa1793d68f9aba8bf191e8ff1036e2271d288e44|Tamil|Tamil
        tat|1072896|9485ca27d48bb161a47584f8381420462ef6fa27|Tataro|Tatar
        tel|2769654|ee8a33b0f658fc75b8cbfe8c10413eac4f41e6ad|Telugu|Telugu
        tgk|2602685|044766728ce9cb2cc73976175b970a4cea9a870a|Tagico|Tajik
        tha|1072600|ea28de3985668cac00d261c5b91f023ea66e19cd|Thailandese|Thai
        tir|378822|55e62eb0297e07360db5e9dc5dd86aab8e0a1e9c|Tigrino|Tigrinya
        ton|947249|9eff0fd002798089f5f7d8307be968a36f1ce433|Tongano|Tongan
        tur|4550554|1f0b331ef29f50ceb7c44da58e38c7ec42314d0a|Turco|Turkish
        uig|2794272|36124d6b0ed1c2654a13551203c25b44b4013978|Uiguro|Uyghur
        ukr|3825102|d02cf90b2911a3da66dac6ae380bcefb18dd7663|Ucraino|Ukrainian
        urd|1398718|715a159d4abea25294c82971be28be215b3d1c4a|Urdu|Urdu
        uzb|6470721|5754519d0fcf06191602a90047aa91a49a07adc2|Uzbeco|Uzbek
        uzb_cyrl|1563519|c4540779487b4d655b6d81d1eecf99ec276d4453|Uzbeco (cirillico)|Uzbek (Cyrillic)
        vie|531275|e54a5912fb634c581c4a45ae9f37cbc021ec7140|Vietnamita|Vietnamese
        yid|545606|6349588bbabf99f8a812e8231c98c015ea7b60c6|Yiddish|Yiddish
        yor|963400|3e0cd582f65f17844039173057dfc015bf19f61d|Yoruba|Yoruba
"""
}
