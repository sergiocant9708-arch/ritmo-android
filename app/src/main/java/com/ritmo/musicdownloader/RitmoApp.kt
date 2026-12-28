package com.ritmo.musicdownloader

import android.app.Application
import android.content.Context
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RitmoApp : Application() {

    companion object {
        private const val PREFS_NAME = "ritmo_prefs"
        private const val KEY_LAST_YTDLP_UPDATE = "last_ytdlp_update_ms"
        private const val UPDATE_INTERVAL_MS = 24L * 60L * 60L * 1000L

        private val initMutex = Mutex()
        private val updateMutex = Mutex()

        @Volatile
        private var initialized = false

        @Volatile
        var aria2Available = false
            private set

        suspend fun ensureEngineReady(context: Context) {
            if (initialized) return
            initMutex.withLock {
                if (initialized) return
                withContext(Dispatchers.IO) {
                    val appContext = context.applicationContext
                    YoutubeDL.getInstance().init(appContext)
                    FFmpeg.getInstance().init(appContext)
                    aria2Available = runCatching {
                        Aria2c.getInstance().init(appContext)
                        true
                    }.getOrDefault(false)
                    initialized = true
                }
            }
        }

        /**
         * Silently updates yt-dlp once every 24h to prevent YouTube's n-challenge
         * bandwidth throttling (~50 KB/s) caused by outdated yt-dlp builds.
         */
        suspend fun autoUpdateYtDlpIfStale(context: Context, force: Boolean = false): Boolean {
            return updateMutex.withLock {
                withContext(Dispatchers.IO) {
                    val appContext = context.applicationContext
                    val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    val last = prefs.getLong(KEY_LAST_YTDLP_UPDATE, 0L)
                    val now = System.currentTimeMillis()
                    if (!force && now - last < UPDATE_INTERVAL_MS) return@withContext false

                    ensureEngineReady(appContext)
                    runCatching {
                        YoutubeDL.getInstance().updateYoutubeDL(
                            appContext,
                            YoutubeDL.UpdateChannel.STABLE
                        )
                        prefs.edit().putLong(KEY_LAST_YTDLP_UPDATE, now).apply()
                        true
                    }.getOrDefault(false)
                }
            }
        }
    }
}
