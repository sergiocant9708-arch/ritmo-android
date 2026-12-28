package com.ritmo.musicdownloader

import android.app.Application
import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RitmoApp : Application() {

    companion object {
        private val initMutex = Mutex()
        @Volatile
        private var initialized = false

        suspend fun ensureEngineReady(context: Context) {
            if (initialized) return
            initMutex.withLock {
                if (initialized) return
                withContext(Dispatchers.IO) {
                    val appContext = context.applicationContext
                    YoutubeDL.getInstance().init(appContext)
                    FFmpeg.getInstance().init(appContext)
                    initialized = true
                }
            }
        }
    }
}
