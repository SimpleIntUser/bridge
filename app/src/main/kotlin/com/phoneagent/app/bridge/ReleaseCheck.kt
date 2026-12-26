package com.phoneagent.app.bridge

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request

internal object ReleaseCheck {
    private const val REPO = "SimpleIntUser/bridge"
    const val RELEASES = "https://github.com/$REPO/releases"
    private const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private val stable = Regex("""(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})""")
    private val client by lazy {
        OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).followRedirects(false).build()
    }

    data class Release(val version: String, val url: String)

    private fun parts(version: String): List<Int> {
        require(stable.matches(version))
        return version.split('.').map { it.toInt() }
    }

    fun parse(body: String, current: String): Release? {
        val json = Json.parseToJsonElement(body).jsonObject
        require(json.getValue("draft").jsonPrimitive.booleanOrNull == false)
        require(json.getValue("prerelease").jsonPrimitive.booleanOrNull == false)
        val tag = json.getValue("tag_name").jsonPrimitive.content
        require(tag.startsWith("v"))
        val version = tag.drop(1)
        val difference = parts(version).zip(parts(current)).firstOrNull { (a, b) -> a != b }
        if (difference == null || difference.first < difference.second) return null
        val expected = "$RELEASES/download/$tag/bridge.apk"
        require(json.getValue("assets").jsonArray.any {
            val file = it.jsonObject
            file["name"]?.jsonPrimitive?.content == "bridge.apk" &&
                file["browser_download_url"]?.jsonPrimitive?.content == expected &&
                file["state"]?.jsonPrimitive?.content == "uploaded"
        })
        return Release(version, expected)
    }

    suspend fun latest(current: String): Release? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(LATEST)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "bridge-android/$current").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("GitHub HTTP " + response.code)
            parse(response.body?.string().orEmpty(), current)
        }
    }
}
