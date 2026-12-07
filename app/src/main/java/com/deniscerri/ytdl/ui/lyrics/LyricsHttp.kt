package com.deniscerri.ytdl.ui.lyrics

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * La conexión que comparten las fuentes de letras: una sola (reutiliza las conexiones abiertas) y con tiempos
 * máximos, para que una fuente lenta no deje esperando a las demás.
 *
 * Todo bloquea: llamar desde un hilo de fondo.
 */
internal object LyricsHttp {

    const val BROWSER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val JSON = "application/json".toMediaType()

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** Para fuentes que a veces tardan mucho: si no contestan pronto, se sigue sin ellas. */
    val quickClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /** El texto de la respuesta; null si no existe (404). IOException si no se pudo preguntar. */
    fun get(url: String, headers: Map<String, String> = emptyMap(), quick: Boolean = false): String? {
        val builder = Request.Builder().url(url).header("User-Agent", BROWSER_AGENT)
        headers.forEach { (name, value) -> builder.header(name, value) }
        (if (quick) quickClient else client).newCall(builder.build()).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            return response.body.string()
        }
    }

    fun getJson(url: String, headers: Map<String, String> = emptyMap(), quick: Boolean = false): JSONObject? =
        get(url, headers, quick)?.let { JSONObject(it) }

    /** POST con JSON; null si no existe (400/404). IOException si no se pudo preguntar. */
    fun postJson(url: String, body: JSONObject, headers: Map<String, String> = emptyMap()): JSONObject? {
        val builder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON))
            .header("User-Agent", BROWSER_AGENT)
        headers.forEach { (name, value) -> builder.header(name, value) }
        client.newCall(builder.build()).execute().use { response ->
            if (response.code == 400 || response.code == 404) return null
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            return JSONObject(response.body.string())
        }
    }
}
