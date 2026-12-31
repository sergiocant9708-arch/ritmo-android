package com.ritmo.musicdownloader

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.Locale

/**
 * Tracks downloaded songs so duplicate links/songs are blocked with a clear message.
 * Uses canonical YouTube video IDs (ignoring ?si=, &t=, &list= tracking params),
 * normalized URLs for other platforms, and a yt-dlp archive file for playlists.
 */
object DownloadHistory {

    private const val PREFS_NAME = "ritmo_download_history"
    private const val KEY_IDS = "downloaded_ids"
    private const val KEY_PREFIX_TITLE = "title_"
    private const val KEY_PREFIX_URL_ID = "url_id_"
    private const val ARCHIVE_FILENAME = "ytdlp_archive.txt"

    private val YT_ID_REGEX = Regex("""^[A-Za-z0-9_-]{11}$""")
    private val SHORT_OR_LIVE_PATH = Regex("""^/(?:shorts|live|embed|v)/([A-Za-z0-9_-]{11})""")

    fun getArchiveFile(context: Context): File {
        val dir = File(context.noBackupFilesDir, "ritmo")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, ARCHIVE_FILENAME)
    }

    /**
     * Returns a canonical key for a single-song URL (e.g. "yt:dQw4w9WgXcQ"),
     * or null if the URL is a pure playlist page without a single video ID.
     */
    fun extractCanonicalKey(rawUrl: String): String? {
        val cleaned = rawUrl.trim()
        if (cleaned.isEmpty()) return null
        val uri = runCatching { Uri.parse(cleaned) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val path = uri.path.orEmpty()

        val isYouTube = host.contains("youtube.com") || host.contains("youtu.be")
        if (isYouTube) {
            if (path.startsWith("/playlist")) return null

            val ytId = extractYouTubeVideoId(uri, host, path)
            if (ytId != null) return "yt:$ytId"
            return null
        }

        // Fallback for non-YouTube URLs: normalize scheme/host/path, strip tracking query/fragment
        val normalizedHost = host.removePrefix("www.")
        val normalizedPath = path.trimEnd('/')
        if (normalizedHost.isEmpty()) return null
        return "url:$normalizedHost$normalizedPath"
    }

    fun extractYouTubeIdOnly(rawUrl: String): String? {
        val uri = runCatching { Uri.parse(rawUrl.trim()) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (!host.contains("youtube.com") && !host.contains("youtu.be")) return null
        return extractYouTubeVideoId(uri, host, uri.path.orEmpty())
    }

    private fun extractYouTubeVideoId(uri: Uri, host: String, path: String): String? {
        if (host.endsWith("youtu.be")) {
            val seg = path.trim('/').substringBefore('/')
            if (YT_ID_REGEX.matches(seg)) return seg
        }
        val vParam = uri.getQueryParameter("v")
        if (vParam != null && YT_ID_REGEX.matches(vParam)) return vParam

        val match = SHORT_OR_LIVE_PATH.find(path)
        if (match != null) return match.groupValues[1]

        return null
    }

    /**
     * Checks if the song for this URL was already downloaded.
     * Returns the saved title (if known) or "" if downloaded without title,
     * or null if it has NOT been downloaded yet.
     */
    @Synchronized
    fun findDownloadedTitleByUrl(context: Context, url: String): String? {
        val key = extractCanonicalKey(url) ?: return null
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_IDS, emptySet()).orEmpty()
        if (ids.contains(key)) {
            return prefs.getString("$KEY_PREFIX_TITLE$key", "").orEmpty()
        }
        return null
    }

    /**
     * Checks if a song with the exact same normalized title already exists in the
     * user's library (catches songs downloaded in older versions before v1.6.0).
     */
    fun isTitleAlreadyInLibrary(existingTitles: Set<String>, title: String): Boolean {
        val normalized = normalizeTitle(title)
        if (normalized.isBlank()) return false
        return existingTitles.contains(normalized)
    }

    fun normalizeTitle(raw: String): String {
        return raw.lowercase(Locale.ROOT)
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
    }

    @Synchronized
    fun recordDownloaded(context: Context, url: String?, title: String) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_IDS, emptySet())?.toMutableSet() ?: mutableSetOf()
        val editor = prefs.edit()

        if (!url.isNullOrBlank()) {
            val key = extractCanonicalKey(url)
            if (key != null) {
                ids.add(key)
                if (title.isNotBlank()) {
                    editor.putString("$KEY_PREFIX_TITLE$key", title)
                    editor.putString("$KEY_PREFIX_URL_ID${normalizeTitle(title)}", key)
                }
            }
            val ytId = extractYouTubeIdOnly(url)
            if (ytId != null) {
                appendToArchiveIfMissing(appContext, "youtube $ytId")
            }
        }
        editor.putStringSet(KEY_IDS, ids).apply()
    }

    @Synchronized
    fun recordYoutubeArchiveId(context: Context, ytId: String, title: String?) {
        if (!YT_ID_REGEX.matches(ytId)) return
        val appContext = context.applicationContext
        val key = "yt:$ytId"
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_IDS, emptySet())?.toMutableSet() ?: mutableSetOf()
        ids.add(key)
        val editor = prefs.edit().putStringSet(KEY_IDS, ids)
        if (!title.isNullOrBlank()) {
            editor.putString("$KEY_PREFIX_TITLE$key", title)
            editor.putString("$KEY_PREFIX_URL_ID${normalizeTitle(title)}", key)
        }
        editor.apply()
        appendToArchiveIfMissing(appContext, "youtube $ytId")
    }

    /**
     * When the user deletes a song from the Biblioteca, remove it from history
     * and the yt-dlp archive so they are allowed to download it again if they want.
     */
    @Synchronized
    fun removeByTitle(context: Context, title: String) {
        val appContext = context.applicationContext
        val normTitle = normalizeTitle(title)
        if (normTitle.isBlank()) return

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = prefs.getString("$KEY_PREFIX_URL_ID$normTitle", null) ?: run {
            // Fallback search by stored title value
            val ids = prefs.getStringSet(KEY_IDS, emptySet()).orEmpty()
            ids.firstOrNull { id ->
                normalizeTitle(prefs.getString("$KEY_PREFIX_TITLE$id", "").orEmpty()) == normTitle
            }
        } ?: return

        val ids = prefs.getStringSet(KEY_IDS, emptySet())?.toMutableSet() ?: mutableSetOf()
        ids.remove(key)
        prefs.edit()
            .putStringSet(KEY_IDS, ids)
            .remove("$KEY_PREFIX_TITLE$key")
            .remove("$KEY_PREFIX_URL_ID$normTitle")
            .apply()

        if (key.startsWith("yt:")) {
            val ytId = key.removePrefix("yt:")
            removeFromArchive(appContext, "youtube $ytId")
        }
    }

    private fun appendToArchiveIfMissing(context: Context, line: String) {
        runCatching {
            val file = getArchiveFile(context)
            val existing = if (file.exists()) file.readLines().toSet() else emptySet()
            if (!existing.contains(line)) {
                file.appendText("$line\n")
            }
        }
    }

    private fun removeFromArchive(context: Context, line: String) {
        runCatching {
            val file = getArchiveFile(context)
            if (!file.exists()) return
            val kept = file.readLines().filter { it.trim() != line }
            file.writeText(if (kept.isEmpty()) "" else kept.joinToString("\n") + "\n")
        }
    }
}
