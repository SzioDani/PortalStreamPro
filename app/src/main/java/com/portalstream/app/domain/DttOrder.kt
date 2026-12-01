package com.portalstream.app.domain

/**
 * Ordine dei canali come sul digitale terrestre italiano.
 * L'ordine è dato dalla POSIZIONE nella lista: per cambiare l'ordine basta spostare le righe.
 * Ogni riga contiene i nomi alternativi con cui lo stesso canale può comparire nelle playlist.
 */
object DttOrder {

    private val order: List<List<String>> = listOf(
        listOf("rai 1", "rai uno", "Rai 1", "Rai Uno", "Rai1"),                          // 1
        listOf("rai 2", "rai due", "Rai 2", "Rai Due", "Rai2"),                          // 2
        listOf("rai 3", "rai tre", "Rai 3", "Rai Tre", "Rai3"),                          // 3
        listOf("rete 4", "Rete 4","Rete4"),                                    // 4
        listOf("canale 5", "Canale 5"),                                  // 5
        listOf("italia 1", "Italia 1"),                                  // 6
        listOf("la7", "la 7", "La7", "La 7"),                               // 7
        listOf("tv8", "tv 8", "Tv8", "Tv 8"),                               // 8
        listOf("nove", "Nove"),                                 // 9
        listOf("20", "20 mediaset", "mediaset 20"),          // 20
        listOf("rai 4", "Rai4", "Rai 4"),
        listOf("iris", "Iris"),
        listOf("rai 5", "Rai5", "Rai 5"),
        listOf("rai movie", "RaiMovie", "Rai Movie"),
        listOf("rai premium", "RaiPremium", "Rai Premium"),
        listOf("cielo", "cielo TV", "Cielo Tv", "Cielo TV"),
        listOf("twenty seven", "27 twenty seven", "27", "27 Twenty Seven", "27 TwentySeven", "Twentyseven"),
        listOf("tv2000", "tv 2000", "TV2000", "TV 2000"),
        listOf("la7d", "la7 d", "LA7 cinema", "La7 Cinema", "La7cinema"),
        listOf("la5", "la 5", "La 5", "La5", "LA5", "LA 5"),
        listOf("real time", "Real Time", "RealTime", "Realtime", "REALTIME", "REAL TIME"),
        listOf("qvc", "Qvc", "QVC"),
        listOf("food network", "Food Network", "Food network"),
        listOf("cine34", "cine 34", "Cine34", "Cine 34", "CINE 34", "CINE34"),
        listOf("focus", "Focus", "focus tv", "FOCUS", "FOCUS TV"),
        listOf("rtl 102 5", "rtl 102.5"),
        listOf("warner tv","Warner Tv", "WARNER TV"),
        listOf("giallo", "Giallo", "GIALLO"),
        listOf("top crime", "topcrime"),
        listOf("boing", "Boing"),
        listOf("k2", "K2"),
        listOf("rai gulp", "Rai Gulp", "Rai gulp"),
        listOf("rai yoyo", "Rai Yoyo", " Rai yoyo"),
        listOf("frisbee", "Frisbee"),
        listOf("cartoonito", "Cartoonito"),
        listOf("super", "Super"),
        listOf("rai news 24", "rai news", "Rai News", "Rai news"),
        listOf("rai storia", "Rai Storia", " Rai storia"),
        listOf("mediaset italia 2", "italia 2"),
        listOf("rai sport", "Rai Sport", "Rai sport"),
        listOf("rai scuola", "Rai Scuola", "Rai scuola"),
        listOf("sky tg24", "sky tg 24", "Sky Tg24", "Sky tg24"),
        listOf("tgcom24", "tgcom 24", "TgCom", " Tgcom"),
        listOf("dmax", "d max", "DMAX", "DMax", "Dmax"),
        listOf("Hgtv-Home & Garden", "HGTV-Home & Garden", "HGTV – Home & Garden Tv"),
        listOf("Motor Trend", "MOTOR TREND", "motor trend", "Turbo", "turbo", "TURBO"),
        listOf("Company Tv", "COMPANY TV", "Company TV", "Company tv"),
        listOf("Deejay TV", "DEEJAY TV", "Deejay Tv", "Deejay tv"),
        listOf("R101", "r101"),
        listOf("Radio 105", "radio 105", "Radio 105 Tv", "Radio 105 TV"),
        listOf("RSI La 1"),
        listOf("RSI La 2"),
        listOf("Sky 1", "Sky Uno", "SKY UNO"),
        listOf("Sky Serie", "SKY SERIE", "SKY Serie"),
        listOf("Sky investigation", "SKY Investigation", "SKY INVESTIGATION"),
        listOf("SKY ATLANTIC", "sky atlantic", "SKY Atlantic"),
        listOf("SKY CINEMA UNO", "sky cinema uno", "SKY Cinema Uno"),
        listOf("SKY CINEMA DUE", "sky cinema due", "SKY Cinema Due"),
        listOf("SKY CINEMA DRAMA", "sky cinema drama", "SKY Cinema Drama"),
        listOf("SKY CINEMA ACTION", "sky cinema action", "SKY Cinema Action"),
        listOf("SKY CINEMA COLLECTION", "sky cinema collection", "SKY Cinema Collection"),
        listOf("SKY CINEMA FAMILY", "sky cinema family", "SKY Cinema Family"),
        listOf("SKY CINEMA OSCAR COLLECTION", "sky cinema oscar collection", "SKY Cinema Oscar Collection"),
        listOf("SKY CINEMA SUSPENSE", "sky cinema suspense", "SKY Cinema Suspense"),
        listOf("SKY CINEMA STORIES", "sky cinema stories", "SKY Cinema Stories"),
        listOf("Dazn 1", "DAZN 1"),
        listOf("DAZN 2", "Dazn 2"),
        listOf("Dazn 3", "DAZN 3"),
        listOf("Dazn 4", "DAZN 4"),
        listOf("zona dazn", "ZONA DAZN", "Zona Dazn"),
        listOf("Sky sport uno", "SKY SPORT UNO", "SKY Sport Uno"),
        listOf("Sky sport arena", "SKY SPORT ARENA", "Sky Sport Arena"),
        listOf("Sky sport max", "SKY SPORT MAX", "SKY Sport Max"),
        listOf("Sky sport motogp", "SKY SPORT MOTOGP", "Sky Sport MotoGP"),
        listOf("Sky sport f1", "SKY SPORT F1", "SKY Sport F1"),
        listOf("Sky sport calcio", "SKY SPORT CALCIO", "SKY Sport Calcio"),
        listOf("Sky sport 1", "Sky Sport 1", "SKY SPORT 1"),
        listOf("Sky sport 2", "Sky Sport 2", "SKY SPORT 2"),
        listOf("Sky sport 3", "Sky Sport 3", "SKY SPORT 3"),
        listOf("Sky sport 4", "Sky Sport 4", "SKY SPORT 4")
               
    )

    private val noiseWords = setOf(
        "hd", "fhd", "uhd", "4k", "sd", "hevc", "h265", "h264", "fullhd", "raw"
    )

    private val countryPrefix =
        Regex("""^\s*[\[(|]?\s*(it|IT|ita|italia|italy)\s*[\])|:\-]+\s*""", RegexOption.IGNORE_CASE)

    // Tag/prefissi esteri comuni (es. (CH) Rai 1 [IT] HD, [ES], (SE), (TR), ecc.)
    private val foreignCountryRegex = Regex(
        """(?:^\s*[\[(|]?\s*(ch|es|se|tr|fr|de|uk|us|al|ro|at|be|nl|pt|pl|gr|ru)\s*[\])|:\-]+\s*)|(?:[\[(]\s*(ch|es|se|tr|fr|de|uk|us|al|ro|at|be|nl|pt|pl|gr|ru|br|fi|no|ua|dk|bg)\s*[\])])""",
        RegexOption.IGNORE_CASE
    )

    private val foreignGroupRegex = Regex(
        """\b(zwitserland|swiss|svizzera|spain|spagna|sweden|svezia|turkey|turchia|france|francia|germany|germania|uk|united kingdom|usa|albania|romania|brasil|ua-ochobhi|norway|finland|børn)\b""",
        RegexOption.IGNORE_CASE
    )

    private val bracketContent = Regex("""[\[(].*?[\])]""")
    private val nonAlnum = Regex("""[^a-z0-9]+""")

    fun isForeignChannel(raw: String, groupName: String? = null): Boolean {
        val name = raw.trim()
        val group = groupName?.trim().orEmpty()
        return foreignCountryRegex.containsMatchIn(name) ||
            (group.isNotEmpty() && foreignGroupRegex.containsMatchIn(group))
    }

    fun isItalianChannel(raw: String, groupName: String? = null): Boolean {
        return !isForeignChannel(raw, groupName)
    }

    /** "|IT| Rai 1 HD [FHD]" -> "rai 1" */
    fun normalize(raw: String): String {
        var s = raw.lowercase()
        s = countryPrefix.replace(s, "")
        s = bracketContent.replace(s, " ")
        s = nonAlnum.replace(s, " ")
        return s.trim()
            .split(" ")
            .filter { it.isNotEmpty() && it !in noiseWords }
            .joinToString(" ")
    }

    private val rankByName: Map<String, Int> = buildMap {
        order.forEachIndexed { index, aliases ->
            aliases.forEach { alias -> putIfAbsent(normalize(alias), index) }
        }
    }

    /** Posizione DTT del canale, oppure null se non è nella tabella o se è un canale straniero. */
    fun rankOf(channelName: String, groupName: String? = null): Int? {
        if (isForeignChannel(channelName, groupName)) return null
        return rankByName[normalize(channelName)]
    }
}
