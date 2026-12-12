package com.nasahacker.convertit.util

import android.Manifest
import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Log
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.nasahacker.convertit.nativecore.AudioCore
import com.nasahacker.convertit.nativecore.ConvertTask
import com.nasahacker.convertit.nativecore.ConvertRequest
import com.nasahacker.convertit.R
import com.nasahacker.convertit.model.AudioBitrate
import com.nasahacker.convertit.model.AudioCodec
import com.nasahacker.convertit.model.AudioFormat
import com.nasahacker.convertit.util.Constants.AUDIO_FORMAT
import com.nasahacker.convertit.util.Constants.FORMAT_ARRAY
import com.nasahacker.convertit.util.Constants.STORAGE_PERMISSION_CODE
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import kotlin.math.log10
import kotlin.math.pow

object FileUtils {

    fun openFilePicker(activity: Activity, pickFileLauncher: ActivityResultLauncher<Intent>) {
        if (isStoragePermissionGranted(activity)) {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                // Allow multiple file selection
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            pickFileLauncher.launch(intent)
        } else {
            requestStoragePermissions(activity)
        }
    }

    fun openLink(context: Context, link: String) {
        val intent = Intent(Intent.ACTION_VIEW)
        intent.setData(Uri.parse(link))
        context.startActivity(intent)
    }


    fun shareMusicFile(context: Context, file: File) {
        if (!file.exists()) {
            Toast.makeText(context, "File does not exist.", Toast.LENGTH_SHORT).show()
            return
        }

        // Create a Uri for the file using FileProvider
        val fileUri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.provider",  // Ensure the authority matches your FileProvider setup
            file
        )

        // Create the sharing intent
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/*" // Set MIME type as audio
            putExtra(Intent.EXTRA_STREAM, fileUri) // Pass the file URI
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) // Grant temporary read permission to the content
        }

        // Start the share intent
        if (shareIntent.resolveActivity(context.packageManager) != null) {
            context.startActivity(Intent.createChooser(shareIntent, "Share Music File"))
        } else {
            // Display a toast if no app is available to share the file
            Toast.makeText(context, "No app found to share this file.", Toast.LENGTH_SHORT).show()
        }
    }


    fun getFileSizeInReadableFormat(context: Context, file: File): String {
        val sizeInBytes = file.length()
        if (sizeInBytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (log10(sizeInBytes.toDouble()) / log10(1024.0)).toInt()
        return String.format(
            context.getString(R.string.label_file_size), sizeInBytes / 1024.0.pow(
                digitGroups.toDouble()
            ), units[digitGroups]
        )
    }


    fun openMusicFileInPlayer(context: Context, file: File) {
        if (!file.exists()) {
            Toast.makeText(context, "File does not exist.", Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(Intent.ACTION_VIEW)

        // For Android Nougat (API 24) and above, use FileProvider to handle file URIs securely
        val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        } else {
            Uri.fromFile(file)  // For Android versions below Nougat
        }

        // Set the type as audio and the file's Uri
        intent.setDataAndType(uri, "audio/*")
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

        // Ensure there is an app that can handle this intent
        if (intent.resolveActivity(context.packageManager) != null) {
            context.startActivity(intent)
        } else {
            Toast.makeText(context, "No app found to open the file.", Toast.LENGTH_SHORT).show()
        }
    }


    fun getFilesFromUris(context: Context, uriList: List<Uri>): List<File> {
        val files = mutableListOf<File>()

        uriList.forEach { uri ->
            val file = getFileFromUri(context, uri)
            file?.let { files.add(it) }
        }

        return files
    }

    fun getFileFromUri(context: Context, uri: Uri): File? {
        return try {
            val fileName = getFileName(context, uri) ?: return null
            val file = File(context.cacheDir, fileName)  // Store in cache

            val inputStream: InputStream? = context.contentResolver.openInputStream(uri)
            val outputStream = FileOutputStream(file)
            inputStream?.copyTo(outputStream)

            outputStream.close()
            inputStream?.close()

            file
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun getFileName(context: Context, uri: Uri): String? {
        var name: String? = null
        if (uri.scheme == "content") {
            val cursor: Cursor? = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                }
            }
        } else if (uri.scheme == "file") {
            name = File(uri.path!!).name
        }
        return name
    }

    fun getAudioFilesFromConvertedFolder(context: Context): List<File> {
        // Get the Music/ConvertIt directory in the device's external storage
        val convertedDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            "ConvertIt"
        )
        val audioExtensions = FORMAT_ARRAY

        // Ensure the folder exists and is a directory
        if (convertedDir.exists() && convertedDir.isDirectory) {
            // Filter files that match the audio extensions
            return convertedDir.listFiles()?.filter { file ->
                audioExtensions.any { file.extension.equals(it.trimStart('.'), ignoreCase = true) }
            }?.toList() ?: emptyList()  // Return an empty list if no files match
        }
        return emptyList()  // Return an empty list if folder does not exist
    }


    fun getFileName(contentResolver: ContentResolver, uri: Uri): String {
        var result: String? = null
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) {
                result = cursor.getString(nameIndex)
            }
        }
        return result ?: "unknown"
    }

    private fun copyUriToInternalStorage(context: Context, uri: Uri): String? {
        return try {
            val fileName = getFileName(context.contentResolver, uri)
            val inputStream = context.contentResolver.openInputStream(uri)
            val tempFile = File(context.cacheDir, fileName)
            val outputStream = FileOutputStream(tempFile)

            inputStream?.copyTo(outputStream)
            outputStream.close()
            inputStream?.close()

            tempFile.absolutePath
        } catch (e: Exception) {
            Log.e("FileUtils", "Error copying file: ${e.message}")
            null
        }
    }

    /** Legacy UI compatibility: route all encoding through the same native task. */
    fun editAudioMetadata(
        context: Context, inputUri: Uri, title: String? = null, artist: String? = null,
        album: String? = null, genre: String? = null, track: String? = null,
        year: String? = null, coverArtUri: Uri? = null,
        onSuccess: (String) -> Unit, onFailure: (String) -> Unit
    ) {
        try {
            val tags = mapOf("title" to title,"artist" to artist,"album" to album,
                "genre" to genre,"track" to track,"date" to year).mapNotNull { (key,value) -> value?.let { key to it } }.toMap()
            val name = safeStem(context,inputUri) + "-output"
            val request = ConvertRequest(inputUri,name,AudioCore.MergeFormat.MP3,44100,2,24,
                bitrate = 192,options = AudioCore.ConvertOptions(metadata = true,covers = true,tags = tags),coverUri = coverArtUri)
            onSuccess(ConvertTask(context,request).run {}.toString())
        } catch (e: Exception) { onFailure(e.message ?: "Metadata update failed") }
        catch (_: LinkageError) { onFailure("Native audio core unavailable") }
    }

    private fun safeStem(context: Context, uri: Uri): String =
        getFileName(context.contentResolver,uri).substringAfterLast('/').substringAfterLast('\\')
            .substringBeforeLast('.').replace("\u0000","").take(100).ifBlank { "audio" }

    fun convertAudio(context: Context, uris: List<Uri>, outputFormat: AudioFormat,
        bitrate: AudioBitrate = AudioBitrate.BITRATE_192K,
        onSuccess: (List<String>) -> Unit, onFailure: (String) -> Unit) {
        val outputs = mutableListOf<String>()
        try {
            require(uris.isNotEmpty())
            val format = AudioCore.MergeFormat.valueOf(outputFormat.name)
            for (uri in uris) {
                val request = ConvertRequest(uri,safeStem(context,uri),format,
                    if (format == AudioCore.MergeFormat.MP3) 44100 else 48000,2,24,
                    bitrate = bitrate.bitrate.removeSuffix("k").toInt())
                outputs.add(ConvertTask(context,request).run {}.toString())
            }
        } catch (e: Exception) { onFailure(e.message ?: "Conversion failed"); return }
        catch (_: LinkageError) { onFailure("Native audio core unavailable"); return }
        onSuccess(outputs)
    }

    fun handleNotificationPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ActivityCompat.checkSelfPermission(
                    activity,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    1011
                )
            }
        }
    }


    private fun isStoragePermissionGranted(activity: Activity): Boolean {
        val readPermission =
            ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_EXTERNAL_STORAGE)
        val writePermission =
            ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) true else readPermission == PackageManager.PERMISSION_GRANTED &&
                writePermission == PackageManager.PERMISSION_GRANTED
    }

    fun requestStoragePermissions(activity: Activity) {
        if (!isStoragePermissionGranted(activity)) {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ),
                STORAGE_PERMISSION_CODE
            )
        } else {
            Toast.makeText(activity, "Storage permissions are already granted", Toast.LENGTH_SHORT)
                .show()
        }
    }
}
