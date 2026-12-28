package com.ritmo.musicdownloader

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

data class SavedTrack(
    val title: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val uri: Uri
)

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
        val resolvedAlbum = metaAlbum?.takeIf {
            it.isNotBlank() && !it.equals(SUBFOLDER, true) && !it.equals("NA", true)
        } ?: resolvedTitle
        val resolvedArtist = metaArtist?.takeIf { it.isNotBlank() && !it.equals("NA", true) }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, cleanName)
                put(MediaStore.Audio.Media.TITLE, resolvedTitle)
                put(MediaStore.Audio.Media.ALBUM, resolvedAlbum)
                if (resolvedArtist != null) {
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
                if (resolvedArtist != null) {
                    values.put(MediaStore.Audio.Media.ARTIST, resolvedArtist)
                }
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }

            SavedTrack(
                title = resolvedTitle,
                fileName = cleanName,
                mimeType = mimeType,
                sizeBytes = sourceFile.length(),
                dateAddedSec = System.currentTimeMillis() / 1000L,
                uri = uri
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
                title = destFile.nameWithoutExtension,
                fileName = destFile.name,
                mimeType = mimeType,
                sizeBytes = destFile.length(),
                dateAddedSec = destFile.lastModified() / 1000L,
                uri = uri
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
                    val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val displayName = cursor.getString(nameCol) ?: "audio"
                        val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() }
                            ?: displayName.substringBeforeLast('.')
                        val mime = cursor.getString(mimeCol) ?: "audio/mpeg"
                        val size = cursor.getLong(sizeCol)
                        val date = cursor.getLong(dateCol)
                        val contentUri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                            id
                        )
                        results.add(SavedTrack(title, displayName, mime, size, date, contentUri))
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
                        val mime = if (file.extension.equals("m4a", true)) "audio/mp4" else "audio/mpeg"
                        SavedTrack(
                            title = file.nameWithoutExtension,
                            fileName = file.name,
                            mimeType = mime,
                            sizeBytes = file.length(),
                            dateAddedSec = file.lastModified() / 1000L,
                            uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                file
                            )
                        )
                    } ?: emptyList()
            }
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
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
