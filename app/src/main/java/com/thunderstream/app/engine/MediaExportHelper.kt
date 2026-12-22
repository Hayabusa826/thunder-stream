package com.thunderstream.app.engine

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.thunderstream.app.data.VideoFileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Exports completed files from app-private native storage (filesDir) to the phone's public
 * Downloads/ThunderStream directory via MediaStore (Android 10+) or direct copy (Android 8-9),
 * so videos and files appear in the system File Manager and Gallery without triggering FUSE crashes
 * during active BitTorrent I/O.
 */
object MediaExportHelper {

    suspend fun exportToPublicDownloads(
        context: Context,
        sourceFile: File,
        displayName: String = sourceFile.name
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (!sourceFile.exists() || !sourceFile.isFile) {
                throw IllegalStateException("本地文件不存在：${sourceFile.name}")
            }

            val mime = VideoFileUtils.guessMimeType(displayName)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/ThunderStream"
                    )
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }

                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("无法在系统下载目录创建目标文件")

                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { input ->
                            input.copyTo(out, bufferSize = 128 * 1024)
                        }
                    } ?: throw IllegalStateException("无法打开目标文件输出流")

                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
                "Download/ThunderStream/$displayName"
            } else {
                @Suppress("DEPRECATION")
                val publicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "ThunderStream"
                ).apply { mkdirs() }
                val dest = File(publicDir, displayName)
                sourceFile.copyTo(dest, overwrite = true)
                dest.absolutePath
            }
        }
    }
}
