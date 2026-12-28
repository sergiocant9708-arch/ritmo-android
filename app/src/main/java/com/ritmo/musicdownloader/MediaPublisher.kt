package com.ritmo.musicdownloader

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.UUID

data class SavedTrack(
    val title: String,
    val artist: String,
    val album: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val uri: Uri,
    val needsAlbumRepair: Boolean
)

sealed class RepairResult {
    data object Repaired : RepairResult()
    data class NeedsPermission(val uri: Uri) : RepairResult()
    data class Failed(val reason: String) : RepairResult()
}

object MediaPublisher {
    const val SUBFOLDER = "Ritmo"
    private val RELATIVE_MUSIC_PATH = "${Environment.DIRECTORY_MUSIC}/$SUBFOLDER"

    fun publishAudio(context: Context, sourceFile: File): SavedTrack {
        val ext = sourceFile.extension.lowercase()
        val mimeType = when (ext) {
            "mp3" -> "audio/mpeg"
            "m4a", "mp4", "aac" -> "audio/mp4"
            "opus" -> "audio/opus"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "webm" -> "audio/webm"
            else -> "audio/*"
        }

        val cleanName = sanitizeFileName(sourceFile.name)
        val fallbackTitle = sourceFile.nameWithoutExtension
        val (metaTitle, metaArtist, metaAlbum) = readAudioTags(sourceFile)
        val resolvedTitle = metaTitle?.takeIf { it.isNotBlank() && !it.equals("NA", true) } ?: fallbackTitle
        val resolvedAlbum = metaAlbum?.takeIf { !isBadAlbumTag(it) } ?: resolvedTitle
        val resolvedArtist = metaArtist?.takeIf { it.isNotBlank() && !it.equals("NA", true) }.orEmpty()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, cleanName)
                put(MediaStore.Audio.Media.TITLE, resolvedTitle)
                put(MediaStore.Audio.Media.ALBUM, resolvedAlbum)
                if (resolvedArtist.isNotEmpty()) {
                    put(MediaStore.Audio.Media.ARTIST, resolvedArtist)
                }
                put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, RELATIVE_MUSIC_PATH)
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }

            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
                ?: throw IOException("No se pudo crear el archivo en Música/$SUBFOLDER.")

            try {
                resolver.openOutputStream(uri)?.use { output ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                } ?: throw IOException("No se pudo escribir el audio en la galería.")

                values.clear()
                values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                values.put(MediaStore.Audio.Media.ALBUM, resolvedAlbum)
                values.put(MediaStore.Audio.Media.TITLE, resolvedTitle)
                if (resolvedArtist.isNotEmpty()) {
                    values.put(MediaStore.Audio.Media.ARTIST, resolvedArtist)
                }
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }

            SavedTrack(
                title = resolvedTitle,
                artist = resolvedArtist,
                album = resolvedAlbum,
                fileName = cleanName,
                mimeType = mimeType,
                sizeBytes = sourceFile.length(),
                dateAddedSec = System.currentTimeMillis() / 1000L,
                uri = uri,
                needsAlbumRepair = false
            )
        } else {
            @Suppress("DEPRECATION")
            val musicDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                SUBFOLDER
            )
            if (!musicDir.exists() && !musicDir.mkdirs()) {
                throw IOException("No se pudo crear la carpeta Música/$SUBFOLDER.")
            }

            val destFile = resolveUniqueFile(musicDir, cleanName)
            sourceFile.copyTo(destFile, overwrite = false)
            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf(mimeType),
                null
            )

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                destFile
            )

            SavedTrack(
                title = resolvedTitle,
                artist = resolvedArtist,
                album = resolvedAlbum,
                fileName = destFile.name,
                mimeType = mimeType,
                sizeBytes = destFile.length(),
                dateAddedSec = destFile.lastModified() / 1000L,
                uri = uri,
                needsAlbumRepair = false
            )
        }
    }

    fun listTracks(context: Context): List<SavedTrack> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val results = mutableListOf<SavedTrack>()
                val projection = arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.ALBUM,
                    MediaStore.Audio.Media.MIME_TYPE,
                    MediaStore.Audio.Media.SIZE,
                    MediaStore.Audio.Media.DATE_ADDED,
                    MediaStore.Audio.Media.RELATIVE_PATH
                )
                val selection = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
                val selectionArgs = arrayOf("$RELATIVE_MUSIC_PATH%")
                val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

                context.contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                    val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                    val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                    val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                    val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val displayName = cursor.getString(nameCol) ?: "audio"
                        val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() }
                            ?: displayName.substringBeforeLast('.')
                        val rawArtist = cursor.getString(artistCol).orEmpty()
                        val artist = if (rawArtist.equals("<unknown>", true)) "" else rawArtist
                        val album = cursor.getString(albumCol).orEmpty()
                        val mime = cursor.getString(mimeCol) ?: "audio/mpeg"
                        val size = cursor.getLong(sizeCol)
                        val date = cursor.getLong(dateCol)
                        val contentUri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                            id
                        )
                        results.add(
                            SavedTrack(
                                title = title,
                                artist = artist,
                                album = album,
                                fileName = displayName,
                                mimeType = mime,
                                sizeBytes = size,
                                dateAddedSec = date,
                                uri = contentUri,
                                needsAlbumRepair = isBadAlbumTag(album)
                            )
                        )
                    }
                }
                results
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                    SUBFOLDER
                )
                if (!dir.exists()) return emptyList()

                dir.listFiles()
                    ?.filter { it.isFile && it.extension.lowercase() in setOf("mp3", "m4a", "opus", "ogg", "flac", "webm") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.map { file ->
                        val (t, a, al) = readAudioTags(file)
                        val mime = if (file.extension.equals("m4a", true)) "audio/mp4" else "audio/mpeg"
                        val album = al.orEmpty()
                        SavedTrack(
                            title = t?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension,
                            artist = a.orEmpty(),
                            album = album,
                            fileName = file.name,
                            mimeType = mime,
                            sizeBytes = file.length(),
                            dateAddedSec = file.lastModified() / 1000L,
                            uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                file
                            ),
                            needsAlbumRepair = isBadAlbumTag(album)
                        )
                    } ?: emptyList()
            }
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun loadEmbeddedCover(context: Context, uri: Uri, targetSizePx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val data = retriever.embeddedPicture ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > targetSizePx * 2 || bounds.outHeight / sample > targetSizePx * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun deleteTrack(context: Context, track: SavedTrack): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.contentResolver.delete(track.uri, null, null) > 0
        } else {
            @Suppress("DEPRECATION")
            val file = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                "$SUBFOLDER/${track.fileName}"
            )
            if (file.exists()) {
                val deleted = file.delete()
                MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
                deleted
            } else {
                false
            }
        }
    }

    /**
     * Patches the internal audio album tag (zero re-encoding, preserves embedded cover art)
     * so Android MediaStore gives the song its own unique album_id instead of grouping it
     * under the parent folder name "Ritmo".
     */
    fun repairTrackAlbum(context: Context, track: SavedTrack): RepairResult {
        val targetAlbum = track.title.ifBlank { track.fileName.substringBeforeLast('.') }
        val ext = track.fileName.substringAfterLast('.', "mp3").lowercase()
        val workDir = File(context.cacheDir, "repair_${UUID.randomUUID()}").apply { mkdirs() }
        val inFile = File(workDir, "in.$ext")
        val outFile = File(workDir, "out.$ext")

        try {
            val resolver = context.contentResolver
            // First copy to cache
            resolver.openInputStream(track.uri)?.use { input ->
                inFile.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            } ?: return RepairResult.Failed("No se pudo leer el archivo.")

            val ffmpegSuccess = runFfmpegRemuxAlbum(context, inFile, outFile, targetAlbum)
            val fileToWrite = if (ffmpegSuccess && outFile.exists() && outFile.length() >= (inFile.length() * 0.7).toLong()) {
                outFile
            } else {
                null
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    if (fileToWrite != null) {
                        resolver.openOutputStream(track.uri, "wt")?.use { output ->
                            fileToWrite.inputStream().use { input ->
                                input.copyTo(output, bufferSize = 64 * 1024)
                            }
                        } ?: return RepairResult.Failed("No se pudo escribir el archivo.")
                    }
                    val values = ContentValues().apply {
                        put(MediaStore.Audio.Media.ALBUM, targetAlbum)
                    }
                    resolver.update(track.uri, values, null, null)
                    return RepairResult.Repaired
                } catch (_: SecurityException) {
                    return RepairResult.NeedsPermission(track.uri)
                }
            } else {
                @Suppress("DEPRECATION")
                val destFile = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                    "$SUBFOLDER/${track.fileName}"
                )
                if (fileToWrite != null && destFile.exists()) {
                    fileToWrite.copyTo(destFile, overwrite = true)
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(destFile.absolutePath),
                        arrayOf(track.mimeType),
                        null
                    )
                    return RepairResult.Repaired
                }
                return RepairResult.Failed("No se pudo actualizar la etiqueta.")
            }
        } catch (e: SecurityException) {
            return RepairResult.NeedsPermission(track.uri)
        } catch (e: Exception) {
            return RepairResult.Failed(e.message ?: "Error al reparar.")
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    private fun runFfmpegRemuxAlbum(context: Context, input: File, output: File, album: String): Boolean {
        return try {
            val ffmpegBin = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
            val ffmpegLibDir = File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib")
            if (!ffmpegBin.exists() || !ffmpegLibDir.exists()) return false

            val pb = ProcessBuilder(
                ffmpegBin.absolutePath,
                "-y",
                "-i", input.absolutePath,
                "-map", "0",
                "-c", "copy",
                "-metadata", "album=$album",
                output.absolutePath
            )
            val env = pb.environment()
            val prevLd = env["LD_LIBRARY_PATH"]
            env["LD_LIBRARY_PATH"] = if (prevLd.isNullOrBlank()) {
                ffmpegLibDir.absolutePath
            } else {
                "${ffmpegLibDir.absolutePath}:$prevLd"
            }
            pb.redirectErrorStream(true)
            val proc = pb.start()
            // Drain output so buffer never blocks
            proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor() == 0
        } catch (_: Exception) {
            false
        }
    }

    fun isBadAlbumTag(album: String?): Boolean {
        if (album.isNullOrBlank()) return true
        val trimmed = album.trim()
        return trimmed.equals(SUBFOLDER, ignoreCase = true) ||
            trimmed.equals("NA", ignoreCase = true) ||
            trimmed.equals("<unknown>", ignoreCase = true) ||
            trimmed.equals("Music", ignoreCase = true)
    }

    private fun readAudioTags(file: File): Triple<String?, String?, String?> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            Triple(
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            )
        } catch (_: Exception) {
            Triple(null, null, null)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return cleaned.ifEmpty { "audio_${System.currentTimeMillis()}.mp3" }
    }

    private fun resolveUniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "")
        var index = 1
        while (candidate.exists()) {
            val next = if (ext.isNotEmpty()) "$base ($index).$ext" else "$base ($index)"
            candidate = File(dir, next)
            index++
        }
        return candidate
    }
}
