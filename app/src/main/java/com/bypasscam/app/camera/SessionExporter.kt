package com.bypasscam.app.camera

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.bypasscam.app.usb.AudioEncoder
import com.bypasscam.app.usb.BypassAudioJni
import com.bypasscam.app.usb.MuxerHelper
import com.bypasscam.app.usb.TransformerHelper
import java.io.File

/**
 * Handles post-recording take muxing, multi-camera merging, MediaStore export,
 * optional USB audio/diagnostic log saving, and temporary cache cleanup.
 */
object SessionExporter {

    private const val TAG = "SessionExporter"
    private const val OUTPUT_RELATIVE_PATH = "Movies/Camera Vox"

    fun exportSession(
        context: Context,
        takes: List<CameraTake>,
        muxedFile: File?,
        contentValues: ContentValues?,
        isUsingUsbMic: Boolean,
        activeEncoder: AudioEncoder?,
        hardwareAuditText: String,
        onComplete: (videoSavedSuccessfully: Boolean) -> Unit
    ) {
        var videoSavedSuccessfully = false
        try {
            val validTakes = takes.filter { it.videoFile.exists() && it.videoFile.length() > 0L }
            if (validTakes.isEmpty() || contentValues == null) {
                return
            }

            val baseName = contentValues.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
                ?: "CameraVox_${System.currentTimeMillis()}"
            val intermediateFiles = mutableListOf<File>()

            val muxSuccess = mergeTakes(
                context = context,
                validTakes = validTakes,
                muxedFile = muxedFile,
                isUsingUsbMic = isUsingUsbMic,
                intermediateFiles = intermediateFiles
            )

            val fileToSave = when {
                muxSuccess && muxedFile != null && muxedFile.exists() && muxedFile.length() > 0L -> muxedFile
                validTakes.size == 1 && !isUsingUsbMic -> validTakes[0].videoFile
                else -> {
                    Log.w(TAG, "Muxing was not successful or produced an empty file. Falling back to first take.")
                    validTakes[0].videoFile
                }
            }

            videoSavedSuccessfully = saveVideoToMediaStore(
                context = context,
                sourceFile = fileToSave,
                contentValues = contentValues,
                takeCount = validTakes.size
            )

            val primaryAudioFile = validTakes.firstOrNull { it.audioFile != null && it.audioFile.exists() }?.audioFile
            if (isUsingUsbMic && primaryAudioFile != null) {
                saveStandaloneAudio(context, primaryAudioFile, baseName)
            }

            if (isUsingUsbMic && activeEncoder != null) {
                saveAudioObservationLog(context, activeEncoder, baseName, hardwareAuditText)
            }

            showResultToast(context, videoSavedSuccessfully)

            if (videoSavedSuccessfully) {
                cleanupCacheFiles(validTakes, intermediateFiles, muxedFile)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error exporting recording session", e)
        } finally {
            onComplete(videoSavedSuccessfully)
        }
    }

    private fun mergeTakes(
        context: Context,
        validTakes: List<CameraTake>,
        muxedFile: File?,
        isUsingUsbMic: Boolean,
        intermediateFiles: MutableList<File>
    ): Boolean {
        if (validTakes.size == 1) {
            val singleTake = validTakes[0]
            return if (isUsingUsbMic && singleTake.audioFile != null && singleTake.audioFile.exists()) {
                muxedFile != null && MuxerHelper.muxVideoAndAudio(
                    listOf(singleTake.videoFile),
                    singleTake.audioFile,
                    muxedFile
                )
            } else {
                // Single take with internal mic: video already contains its audio track.
                true
            }
        }

        Log.d(TAG, "Merging ${validTakes.size} takes after camera flip...")
        val takesToMerge = if (isUsingUsbMic) {
            muxIndividualTakes(context, validTakes, intermediateFiles)
        } else {
            validTakes.map { it.videoFile }
        }

        if (muxedFile == null || takesToMerge.isEmpty()) return false

        // Media3 Transformer normalizes rotation matrices (front 270 deg, rear 90 deg)
        // and preserves the audio track embedded in each take.
        return TransformerHelper.mergeSegmentsWithAudioSync(
            context = context,
            videoFiles = takesToMerge,
            audioFile = null,
            outputFile = muxedFile
        )
    }

    private fun muxIndividualTakes(
        context: Context,
        validTakes: List<CameraTake>,
        intermediateFiles: MutableList<File>
    ): List<File> {
        val result = mutableListOf<File>()
        for ((index, take) in validTakes.withIndex()) {
            val audioFile = take.audioFile
            if (audioFile != null && audioFile.exists() && audioFile.length() > 0L) {
                val muxedTake = File(context.cacheDir, "temp_take_${index}_muxed.mp4")
                if (muxedTake.exists()) muxedTake.delete()
                val muxed = MuxerHelper.muxVideoAndAudio(listOf(take.videoFile), audioFile, muxedTake)
                if (muxed && muxedTake.exists() && muxedTake.length() > 0L) {
                    result.add(muxedTake)
                    intermediateFiles.add(muxedTake)
                } else {
                    result.add(take.videoFile)
                }
            } else {
                result.add(take.videoFile)
            }
        }
        return result
    }

    private fun saveVideoToMediaStore(
        context: Context,
        sourceFile: File,
        contentValues: ContentValues,
        takeCount: Int
    ): Boolean {
        return try {
            val finalUri = context.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                contentValues
            ) ?: run {
                Log.e(TAG, "Could not insert final video record into MediaStore.")
                return false
            }

            context.contentResolver.openOutputStream(finalUri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            }
            Log.d(TAG, "Video with $takeCount take(s) saved to MediaStore: $finalUri")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy video file to MediaStore", e)
            false
        }
    }

    private fun saveStandaloneAudio(context: Context, audioFile: File, baseName: String) {
        try {
            val audioValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${baseName}_audio.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, OUTPUT_RELATIVE_PATH)
            }
            val audioUri = context.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                audioValues
            )
            if (audioUri != null) {
                context.contentResolver.openOutputStream(audioUri)?.use { out ->
                    audioFile.inputStream().use { input -> input.copyTo(out) }
                }
                Log.d(TAG, "Standalone audio file saved: $audioUri")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save standalone audio file", e)
        }
    }

    private fun saveAudioObservationLog(
        context: Context,
        activeEncoder: AudioEncoder,
        baseName: String,
        hardwareAuditText: String
    ) {
        try {
            val jniStatus = try {
                BypassAudioJni.getDriverStatus()
            } catch (e: Throwable) {
                "Error reading JNI status: ${e.message}"
            }
            val logContent = activeEncoder.generateObservationReport(hardwareAuditText, jniStatus)

            val logValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${baseName}_audio_log.txt")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.Video.Media.RELATIVE_PATH, OUTPUT_RELATIVE_PATH)
            }
            val logUri = context.contentResolver.insert(
                MediaStore.Files.getContentUri("external"),
                logValues
            )
            if (logUri != null) {
                context.contentResolver.openOutputStream(logUri)?.use { out ->
                    out.write(logContent.toByteArray(Charsets.UTF_8))
                }
                Log.d(TAG, "Audio observation diagnostic log saved: $logUri")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save audio observation log", e)
        }
    }

    private fun showResultToast(context: Context, videoSavedSuccessfully: Boolean) {
        ContextCompat.getMainExecutor(context).execute {
            val message = if (videoSavedSuccessfully) {
                "Video saved to $OUTPUT_RELATIVE_PATH"
            } else {
                "Failed to save video to gallery"
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun cleanupCacheFiles(
        validTakes: List<CameraTake>,
        intermediateFiles: List<File>,
        muxedFile: File?
    ) {
        validTakes.forEach { take ->
            take.videoFile.delete()
            take.audioFile?.delete()
        }
        intermediateFiles.forEach { it.delete() }
        muxedFile?.delete()
        Log.d(TAG, "Temporary cache files cleaned up after successful save")
    }
}
