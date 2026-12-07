package com.deniscerri.ytdl.ui.lyrics

import java.net.URLEncoder

/**
 * lyrics.ovh: letras sin tiempos (la mayoría sacadas de Genius) por artista y canción exactos. Es el último recurso
 * de texto, para canciones que las demás fuentes no tienen. A veces tarda: se le da poco tiempo.
 *
 * Todo bloquea: llamar desde un hilo de fondo.
 */
internal object LyricsOvh {

    private const val API = "https://api.lyrics.ovh/v1/"

    /** Encabezados que no son letra: "[Letra de "X"]", "Paroles de la chanson X par Y". */
    private val heading = Regex("""^(\[?\s*(letra de|lyrics of|lyrics for)\b.*|paroles de la chanson .* par .*)$""", RegexOption.IGNORE_CASE)

    /** Partes de la canción ("[Coro]", "[Verso 1: Bad Bunny]"): se dejan como separación entre estrofas. */
    private val section = Regex("""^\[[^\]]{1,60}]$""")

    private const val MIN_LETTERS = 40

    /** La letra (texto con las estrofas separadas por una línea en blanco), o null si no la tiene. */
    fun lyrics(title: String, artist: String): String? {
        if (title.isBlank() || artist.isBlank()) return null
        val url = API + encode(artist) + "/" + encode(title)
        val json = LyricsHttp.getJson(url, quick = true) ?: return null
        val raw = json.optString("lyrics").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (raw.isBlank()) return null

        var rows = raw.split('\n').map { it.trim() }
        // algunas llegan con una línea en blanco entre cada verso: se quitan si son casi todas así
        val blanks = rows.count { it.isEmpty() }
        if (blanks > 0 && blanks >= (rows.size - blanks) * 8 / 10) rows = collapseDoubleSpacing(rows)

        val out = ArrayList<String>()
        for (row in rows) {
            when {
                heading.matches(row) -> continue
                section.matches(row) -> if (out.isNotEmpty() && out.last().isNotEmpty()) out.add("")
                row.isEmpty() -> if (out.isNotEmpty() && out.last().isNotEmpty()) out.add("")
                else -> out.add(row)
            }
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.size - 1)
        val text = out.joinToString("\n").trim()
        return text.takeIf { it.count { c -> c.isLetter() } >= MIN_LETTERS }
    }

    /** "a", "", "b", "", "", "c" -> "a", "b", "", "c": solo los saltos dobles son separación de estrofa. */
    private fun collapseDoubleSpacing(rows: List<String>): List<String> {
        val out = ArrayList<String>()
        var blankRun = 0
        for (row in rows) {
            if (row.isEmpty()) {
                blankRun++
                continue
            }
            if (blankRun >= 2 && out.isNotEmpty()) out.add("")
            blankRun = 0
            out.add(row)
        }
        return out
    }

    private fun encode(value: String): String = URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")
}
