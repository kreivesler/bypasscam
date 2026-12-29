package com.bypasscam.app.diagnostics

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.bypasscam.app.usb.BypassAudioJni
import com.bypasscam.app.usb.UsbMicStatus
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Builds and dispatches anonymized hardware/audio diagnostic reports.
 *
 * Uses [API_ENDPOINT] when configured (POST JSON with explicit timeouts).
 * While [API_ENDPOINT] is null, falls back to a user-approved `mailto:` intent
 * targeting [SUPPORT_EMAIL], which requires no extra Play Store permissions.
 */
object DiagnosticReporter {

    private const val TAG = "DiagnosticReporter"
    const val SUPPORT_EMAIL = "contact@kreive.com.br"
    const val API_ENDPOINT: String? = null

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000

    fun getAppVersionName(context: Context): String {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.versionName ?: "unknown"
        } catch (e: Exception) {
            "unknown"
        }
    }

    fun buildReportText(
        context: Context,
        usbMicStatus: UsbMicStatus,
        usbDeviceInfo: String,
        hardwareAuditText: String
    ): String {
        val driverStatus = try {
            BypassAudioJni.getDriverStatus()
        } catch (e: Throwable) {
            "Unavailable: ${e.message}"
        }

        return buildString {
            appendLine("ByPassCam Diagnostic Report")
            appendLine("App Version: ${getAppVersionName(context)}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("USB Mic Status: $usbMicStatus")
            appendLine("USB Mic Info: $usbDeviceInfo")
            appendLine("Driver Status: $driverStatus")
            appendLine()
            appendLine("USB Hardware Audit:")
            appendLine(hardwareAuditText.ifBlank { "No USB hardware audit captured yet." })
        }
    }

    fun sendReport(
        context: Context,
        usbMicStatus: UsbMicStatus,
        usbDeviceInfo: String,
        hardwareAuditText: String,
        onResult: (Boolean) -> Unit = {}
    ) {
        val reportText = buildReportText(context, usbMicStatus, usbDeviceInfo, hardwareAuditText)
        val endpoint = API_ENDPOINT

        if (!endpoint.isNullOrBlank()) {
            sendViaApi(context, endpoint, reportText, usbMicStatus, onResult)
        } else {
            val opened = openMailClient(context, reportText)
            onResult(opened)
        }
    }

    private fun sendViaApi(
        context: Context,
        endpoint: String,
        reportText: String,
        usbMicStatus: UsbMicStatus,
        onResult: (Boolean) -> Unit
    ) {
        Thread {
            var connection: HttpURLConnection? = null
            var success = false
            try {
                val payload = JSONObject().apply {
                    put("app", "ByPassCam")
                    put("version", getAppVersionName(context))
                    put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                    put("androidSdk", Build.VERSION.SDK_INT)
                    put("usbMicStatus", usbMicStatus.name)
                    put("report", reportText)
                }.toString()

                connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }

                OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(payload)
                    writer.flush()
                }

                success = connection.responseCode in 200..299
            } catch (e: Exception) {
                Log.e(TAG, "Failed to submit diagnostic report via API", e)
            } finally {
                connection?.disconnect()
            }

            if (!success) {
                ContextCompat.getMainExecutor(context).execute {
                    openMailClient(context, reportText)
                }
            }
            onResult(success)
        }.start()
    }

    private fun openMailClient(context: Context, reportText: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_SENDTO).apply {
                data = Uri.parse("mailto:$SUPPORT_EMAIL")
                putExtra(Intent.EXTRA_EMAIL, arrayOf(SUPPORT_EMAIL))
                putExtra(Intent.EXTRA_SUBJECT, "ByPassCam Diagnostic Report")
                putExtra(Intent.EXTRA_TEXT, reportText)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Send Report"))
            true
        } catch (e: Exception) {
            Log.e(TAG, "No email app available to send report", e)
            ContextCompat.getMainExecutor(context).execute {
                Toast.makeText(context, "No email app found on this device", Toast.LENGTH_SHORT).show()
            }
            false
        }
    }
}
