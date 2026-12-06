package com.agentbot.app.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.net.URLEncoder

@Serializable
data class BrowserBookmark(
    val url: String,
    val title: String = "",
    val addedAt: Long = 0,
)

@Serializable
data class BrowserHistoryItem(
    val url: String,
    val title: String = "",
    val visitedAt: Long = 0,
)

enum class BrowserSearchEngine(val id: String, val label: String, val template: String) {
    BING("bing", "Bing", "https://www.bing.com/search?q={query}"),
    GOOGLE("google", "Google", "https://www.google.com/search?q={query}"),
    DUCKDUCKGO("ddg", "DuckDuckGo", "https://duckduckgo.com/?q={query}"),
    BAIDU("baidu", "百度", "https://www.baidu.com/s?wd={query}");

    companion object {
        fun fromId(raw: String?): BrowserSearchEngine =
            entries.firstOrNull { it.id == raw } ?: BING
    }
}

/**
 * Lightweight local storage for browser bookmarks, recent page history, and preferred Omnibox
 * search engine. Stored in its own SharedPreferences file (`agent_bot_browser`) so chat history
 * serialization never contends with browser navigation updates.
 */
object BrowserPrefsStore {
    private const val PREFS_NAME = "agent_bot_browser"
    private const val KEY_BOOKMARKS = "bookmarks_v1"
    private const val KEY_HISTORY = "history_v1"
    private const val KEY_SEARCH_ENGINE = "search_engine_v1"
    private const val MAX_BOOKMARKS = 60
    private const val MAX_HISTORY = 30

    private val json = Json { ignoreUnknownKeys = true }
    private val bookmarksSerializer = ListSerializer(BrowserBookmark.serializer())
    private val historySerializer = ListSerializer(BrowserHistoryItem.serializer())

    private val starterBookmarks = listOf(
        BrowserBookmark(url = "https://www.bing.com", title = "Bing 搜索"),
        BrowserBookmark(url = "https://github.com", title = "GitHub"),
        BrowserBookmark(url = "https://news.ycombinator.com", title = "Hacker News"),
        BrowserBookmark(url = "https://zh.wikipedia.org", title = "维基百科"),
    )

    fun loadBookmarks(context: Context): List<BrowserBookmark> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_BOOKMARKS, null) ?: return starterBookmarks
        return runCatching { json.decodeFromString(bookmarksSerializer, raw) }.getOrDefault(starterBookmarks)
    }

    fun saveBookmarks(context: Context, list: List<BrowserBookmark>) {
        val capped = list.take(MAX_BOOKMARKS)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BOOKMARKS, json.encodeToString(bookmarksSerializer, capped))
            .apply()
    }

    fun loadHistory(context: Context): List<BrowserHistoryItem> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_HISTORY, null) ?: return emptyList()
        return runCatching { json.decodeFromString(historySerializer, raw) }.getOrDefault(emptyList())
    }

    fun saveHistory(context: Context, list: List<BrowserHistoryItem>) {
        val capped = list.take(MAX_HISTORY)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HISTORY, json.encodeToString(historySerializer, capped))
            .apply()
    }

    fun loadSearchEngine(context: Context): BrowserSearchEngine {
        val id = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SEARCH_ENGINE, null)
        return BrowserSearchEngine.fromId(id)
    }

    fun saveSearchEngine(context: Context, engine: BrowserSearchEngine) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SEARCH_ENGINE, engine.id)
            .apply()
    }

    /** Turns either a URL/domain or a natural-language search phrase into a navigable URL. */
    fun resolveOmniboxInput(raw: String, engine: BrowserSearchEngine = BrowserSearchEngine.BING): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (
            Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(trimmed) ||
            Regex("^(?:about|data|blob|file|javascript|mailto):", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
        ) {
            return trimmed
        }
        if (Regex("^(?:localhost|127\\.|10\\.|192\\.168\\.|172\\.(?:1[6-9]|2\\d|3[01])\\.|\\[::1\\])(?::|/|$)", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) {
            return "http://$trimmed"
        }
        val singleToken = !trimmed.any { it.isWhitespace() }
        if (
            singleToken && (
                Regex("^[^\\s/?#]+\\.[a-zA-Z0-9]{1,24}(?:[:/?#]|$)").containsMatchIn(trimmed) ||
                    Regex("^\\[[0-9a-fA-F:]+\\](?::\\d+)?(?:/|$)").containsMatchIn(trimmed) ||
                    Regex("^[a-zA-Z0-9-]+:\\d+(?:/|$)").containsMatchIn(trimmed)
                )
        ) {
            return "https://$trimmed"
        }
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        return engine.template.replace("{query}", encoded)
    }
}
