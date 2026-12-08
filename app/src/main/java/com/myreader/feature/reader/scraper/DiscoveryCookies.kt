package com.myreader.feature.reader.scraper

import android.content.Context
import android.webkit.CookieManager
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** OkHttp retains RFC cookie matching and persists cookies with their original scope and expiry. */
internal class DiscoveryCookies(
    private val read: () -> Set<String>,
    private val write: (Set<String>) -> Unit
) : CookieJar {
    private val cookies = linkedMapOf<Triple<String, String, String>, Cookie>()
    private var loaded = false

    private fun load() {
        if (loaded) return
        loaded = true
        for (entry in read().take(MAX_COOKIES)) {
            val url = entry.substringBefore('\t').toHttpUrlOrNull() ?: continue
            val cookie = Cookie.parse(url, entry.substringAfter('\t', "")) ?: continue
            remember(cookie)
        }
    }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        load()
        cookies.forEach(::remember)
        write(this.cookies.values.filter { it.persistent }.mapTo(mutableSetOf()) { cookie ->
            "https://${cookie.domain}/\t$cookie"
        })
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        load()
        cookies.values.removeAll { it.expiresAt <= System.currentTimeMillis() }
        return cookies.values.filter { it.matches(url) }.sortedByDescending { it.path.length }
    }

    private fun remember(cookie: Cookie) {
        val key = Triple(cookie.name, cookie.domain, cookie.path)
        cookies.remove(key)
        if (cookie.expiresAt > System.currentTimeMillis()) cookies[key] = cookie
        while (cookies.size > MAX_COOKIES) cookies.remove(cookies.keys.first())
    }

    companion object {
        private const val MAX_COOKIES = 512

        @Suppress("DEPRECATION")
        fun persistent(context: Context): DiscoveryCookies {
            val prefs by lazy { runCatching {
                EncryptedSharedPreferences.create(
                    context, "myreader_discovery_cookies",
                    MasterKey.Builder(context, "myreader_discovery_cookie_key")
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            }.getOrNull() }
            return DiscoveryCookies(
                read = { runCatching { prefs?.getStringSet("cookies", emptySet()).orEmpty() }.getOrDefault(emptySet()) },
                write = { values -> runCatching { prefs?.edit()?.putStringSet("cookies", values)?.apply() } }
            )
        }
    }
}

/** Web login is opt-in per HTTPS origin. Query CookieManager at the exact request URL. */
internal class DiscoveryWebLogin(context: Context) {
    private val prefs = context.getSharedPreferences("myreader_source_web_login", Context.MODE_PRIVATE)

    fun approve(url: HttpUrl) {
        require(url.isHttps)
        prefs.edit().putBoolean(origin(url), true).apply()
        runCatching { CookieManager.getInstance().flush() }
    }

    fun cookiesFor(url: HttpUrl, source: HttpUrl?): String? = runCatching {
        if (url.isHttps && source?.isHttps == true && origin(url) == origin(source) &&
            prefs.getBoolean(origin(url), false)) CookieManager.getInstance().getCookie(url.toString())
        else null
    }.getOrNull()

    private fun origin(url: HttpUrl) = "${url.host}:${url.port}"
}
