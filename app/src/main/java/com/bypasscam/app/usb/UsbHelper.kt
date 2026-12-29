package com.bypasscam.app.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Represents the user-facing connection state of an external USB microphone.
 */
enum class UsbMicStatus {
    DISCONNECTED,
    CONNECTED,
    UNSUPPORTED
}

/**
 * Helper class to manage USB Audio device connections.
 * This class detects when a USB_CLASS_AUDIO device is connected,
 * claims its interface, and starts the Rust user-space driver.
 */
class UsbHelper(private val context: Context) {

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var usbDevice: UsbDevice? = null
    private var usbConnection: UsbDeviceConnection? = null
    private var claimedInterface: UsbInterface? = null
    private var targetEndpoint: UsbEndpoint? = null
    private var isPermissionRequestInFlight = false
    private val deniedDeviceNames = mutableSetOf<String>()

    private val _isUsbMicConnected = MutableStateFlow(false)
    val isUsbMicConnected: StateFlow<Boolean> = _isUsbMicConnected

    private val _usbMicStatus = MutableStateFlow(UsbMicStatus.DISCONNECTED)
    val usbMicStatus: StateFlow<UsbMicStatus> = _usbMicStatus

    val usbDeviceInfo = MutableStateFlow("USB Mic: Disconnected")
    var hardwareAuditText: String = ""
        private set

    private val actionUsbPermission = "com.bypasscam.app.USB_PERMISSION"

    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                when (intent.action) {
                    actionUsbPermission -> {
                        synchronized(this) {
                            isPermissionRequestInFlight = false
                            val device = extractUsbDevice(intent)
                            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                            if (granted && device != null) {
                                deniedDeviceNames.remove(device.deviceName)
                                checkAndSetUsbAudioDevice(device)
                            } else if (device != null) {
                                deniedDeviceNames.add(device.deviceName)
                                Log.w("UsbHelper", "USB permission denied for ${device.deviceName}")
                            }
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        val device = extractUsbDevice(intent)
                        device?.let {
                            deniedDeviceNames.remove(it.deviceName)
                            requestUsbPermission(it)
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        val device = extractUsbDevice(intent)
                        device?.let {
                            deniedDeviceNames.remove(it.deviceName)
                            isPermissionRequestInFlight = false
                            if (it.deviceName == usbDevice?.deviceName || isAudioDevice(it)) {
                                stopUsbAudioDriver()
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.e("UsbHelper", "Error handling USB broadcast (${intent.action})", e)
                isPermissionRequestInFlight = false
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(actionUsbPermission)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(usbReceiver, filter)
        }
    }

    /**
     * Scans already-connected USB audio devices and requests permission if needed.
     * Should be called after runtime camera/audio permissions are granted to avoid
     * competing system dialogs on cold start.
     */
    fun scanConnectedDevices() {
        if (_isUsbMicConnected.value || isPermissionRequestInFlight) return
        try {
            usbManager.deviceList.values.firstOrNull { isAudioDevice(it) }?.let { device ->
                if (!deniedDeviceNames.contains(device.deviceName)) {
                    requestUsbPermission(device)
                }
            }
        } catch (e: Throwable) {
            Log.e("UsbHelper", "Error scanning connected USB devices", e)
        }
    }

    fun handleUsbDeviceAttached(device: UsbDevice) {
        deniedDeviceNames.remove(device.deviceName)
        requestUsbPermission(device)
    }

    private fun requestUsbPermission(device: UsbDevice) {
        if (!isAudioDevice(device)) return
        if (_isUsbMicConnected.value && usbDevice?.deviceName == device.deviceName) return

        try {
            if (!usbManager.hasPermission(device)) {
                if (isPermissionRequestInFlight) return
                val intent = Intent(actionUsbPermission).apply {
                    setPackage(context.packageName)
                }
                // UsbManager must mutate this Intent to attach EXTRA_DEVICE and EXTRA_PERMISSION_GRANTED.
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val permissionIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
                isPermissionRequestInFlight = true
                usbManager.requestPermission(device, permissionIntent)
            } else {
                checkAndSetUsbAudioDevice(device)
            }
        } catch (e: Throwable) {
            isPermissionRequestInFlight = false
            Log.e("UsbHelper", "Error requesting USB permission for ${device.deviceName}", e)
        }
    }

    private val _audioChannels = MutableStateFlow(1)
    val audioChannelsFlow: StateFlow<Int> = _audioChannels
    val audioChannels: Int get() = _audioChannels.value

    private val _audioSampleRate = MutableStateFlow(48000)
    val audioSampleRateFlow: StateFlow<Int> = _audioSampleRate
    val audioSampleRate: Int get() = _audioSampleRate.value

    private fun checkAndSetUsbAudioDevice(device: UsbDevice) {
        if (isAudioDevice(device)) {
            val details = findAudioInputDetails(device)
            if (details != null) {
                val (usbInterface, endpoint) = details
                try {
                    val connection = usbManager.openDevice(device)
                    if (connection != null) {
                        if (connection.claimInterface(usbInterface, true)) {
                            usbDevice = device
                            usbConnection = connection
                            claimedInterface = usbInterface
                            targetEndpoint = endpoint

                            val maxPacketSize = endpoint.maxPacketSize
                            val resolvedChannels = if (maxPacketSize >= 192) 2 else 1
                            val resolvedSampleRate = if (maxPacketSize == 32 || maxPacketSize == 64) 16000 else 48000

                            _audioChannels.value = resolvedChannels
                            _audioSampleRate.value = resolvedSampleRate

                            generateHardwareAudit(device)

                            val epTypeStr = if (endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK) "BULK" else "ISOC"
                            val infoStr = "Mic 0x${device.vendorId.toString(16)}:0x${device.productId.toString(16)} ($epTypeStr, ${maxPacketSize}B, alt${usbInterface.alternateSetting})"
                            usbDeviceInfo.value = infoStr

                            _isUsbMicConnected.value = true
                            _usbMicStatus.value = UsbMicStatus.CONNECTED
                            Log.i("UsbHelper", "USB Audio Microphone ready: $infoStr [channels=$resolvedChannels, rate=$resolvedSampleRate] (waiting for REC)")
                        } else {
                            Log.e("UsbHelper", "Failed to claim USB interface ${usbInterface.id}")
                            connection.close()
                            markUnsupportedDevice(device, "Failed to claim USB interface")
                        }
                    } else {
                        Log.e("UsbHelper", "Failed to open USB device connection.")
                        markUnsupportedDevice(device, "Failed to open USB device")
                    }
                } catch (e: Exception) {
                    Log.e("UsbHelper", "Error establishing USB device connection", e)
                    markUnsupportedDevice(device, "USB connection error")
                }
            } else {
                Log.w("UsbHelper", "No suitable audio input endpoint found on device.")
                generateHardwareAudit(device)
                markUnsupportedDevice(device, "Unsupported USB Mic")
            }
        }
    }

    private fun markUnsupportedDevice(device: UsbDevice, reason: String) {
        _isUsbMicConnected.value = false
        _usbMicStatus.value = UsbMicStatus.UNSUPPORTED
        usbDeviceInfo.value = "$reason (0x${device.vendorId.toString(16)}:0x${device.productId.toString(16)})"
    }

    /**
     * Wakes up the USB microphone and starts audio streaming when recording begins.
     * Compatible with both standard wired UAC mics and generic 2.4GHz wireless dongles.
     */
    fun startMicStreaming(): Boolean {
        val connection = usbConnection ?: run {
            Log.e("UsbHelper", "Cannot start streaming: usbConnection is null")
            return false
        }
        val intf = claimedInterface ?: run {
            Log.e("UsbHelper", "Cannot start streaming: claimedInterface is null")
            return false
        }
        val endpoint = targetEndpoint ?: run {
            Log.e("UsbHelper", "Cannot start streaming: targetEndpoint is null")
            return false
        }

        return try {
            // Ensure interface is claimed
            connection.claimInterface(intf, true)

            // Only switch alternate setting if the endpoint is on an alternate setting > 0 (standard wired UAC).
            // For generic wireless dongles whose endpoint is on alternate setting 0, do NOT call setInterface!
            val altSetting = intf.alternateSetting
            if (altSetting > 0) {
                val setIntfSuccess = connection.setInterface(intf)
                Log.i("UsbHelper", "Activating wired UAC streaming (setInterface alt=$altSetting): $setIntfSuccess")
            } else {
                Log.i("UsbHelper", "Endpoint is on default altSetting 0; skipping setInterface for wireless receiver compatibility")
            }

            val fd = connection.fileDescriptor
            val started = BypassAudioJni.startAudioStream(
                fd,
                intf.id,
                endpoint.address,
                audioSampleRate,
                audioChannels,
                endpoint.maxPacketSize,
                altSetting,
                endpoint.type
            )
            Log.i("UsbHelper", "BypassAudioJni.startAudioStream result: $started (fd=$fd, endpoint=0x${endpoint.address.toString(16)}, pktSize=${endpoint.maxPacketSize})")
            started
        } catch (e: Exception) {
            Log.e("UsbHelper", "Error starting microphone streaming", e)
            false
        }
    }

    /**
     * Informs the USB microphone to stop transmitting audio.
     * Triggered when the user presses STOP.
     */
    fun stopMicStreaming() {
        Log.i("UsbHelper", "Stopping microphone streaming (REC stopped)...")
        // Stop native Rust driver thread and reap loop safely
        try {
            BypassAudioJni.stopAudioStream()
        } catch (e: Throwable) {
            Log.w("UsbHelper", "Error stopping native audio stream: ${e.message}")
        }

        // Only set back to standby if this was a wired microphone with alternate setting > 0
        val connection = usbConnection
        val device = usbDevice
        val intf = claimedInterface
        if (connection != null && device != null && intf != null && intf.alternateSetting > 0) {
            try {
                val zeroAlt = findInterfaceByAltSetting(device, intf.id, 0)
                if (zeroAlt != null) {
                    val res = connection.setInterface(zeroAlt)
                    Log.i("UsbHelper", "Wired mic returned to standby (altSetting=0): $res")
                }
            } catch (e: Exception) {
                Log.w("UsbHelper", "Error setting standby alternate setting: ${e.message}")
            }
        }
    }

    private fun findInterfaceByAltSetting(device: UsbDevice, interfaceId: Int, altSetting: Int): UsbInterface? {
        for (c in 0 until device.configurationCount) {
            val config = device.getConfiguration(c)
            for (i in 0 until config.interfaceCount) {
                val intf = config.getInterface(i)
                if (intf.id == interfaceId && intf.alternateSetting == altSetting) {
                    return intf
                }
            }
        }
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.id == interfaceId && intf.alternateSetting == altSetting) {
                return intf
            }
        }
        return null
    }

    /**
     * Universal search for audio streaming IN endpoint.
     * Prioritizes AudioStreaming subclasses for wired mics, but seamlessly falls back
     * to any Audio class interface with an IN endpoint for wireless 2.4GHz dongles.
     */
    private fun findAudioInputDetails(device: UsbDevice): Pair<UsbInterface, UsbEndpoint>? {
        // Priority 1: AudioStreaming subclass (subclass 2) with active endpoints (standard wired UAC mics)
        for (c in 0 until device.configurationCount) {
            val config = device.getConfiguration(c)
            for (i in 0 until config.interfaceCount) {
                val intf = config.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_AUDIO && intf.interfaceSubclass == 2) {
                    for (j in 0 until intf.endpointCount) {
                        val ep = intf.getEndpoint(j)
                        if (ep.direction == UsbConstants.USB_DIR_IN && (ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC || ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK)) {
                            Log.d("UsbHelper", "Priority 1: Found UAC streaming interface ${intf.id} alt=${intf.alternateSetting}")
                            return Pair(intf, ep)
                        }
                    }
                }
            }
        }

        // Priority 2: Any Audio class interface with IN endpoint (wireless 2.4GHz dongles)
        for (c in 0 until device.configurationCount) {
            val config = device.getConfiguration(c)
            for (i in 0 until config.interfaceCount) {
                val intf = config.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_AUDIO) {
                    for (j in 0 until intf.endpointCount) {
                        val ep = intf.getEndpoint(j)
                        if (ep.direction == UsbConstants.USB_DIR_IN && (ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC || ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK)) {
                            Log.d("UsbHelper", "Priority 2: Found audio class interface ${intf.id} alt=${intf.alternateSetting}")
                            return Pair(intf, ep)
                        }
                    }
                }
            }
        }

        // Priority 3: Fallback across top-level interfaces
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                if (ep.direction == UsbConstants.USB_DIR_IN && (ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC || ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK)) {
                    Log.d("UsbHelper", "Priority 3: Found fallback interface ${intf.id} alt=${intf.alternateSetting}")
                    return Pair(intf, ep)
                }
            }
        }
        return null
    }

    private fun generateHardwareAudit(device: UsbDevice) {
        hardwareAuditText = buildString {
            appendLine("Device: ${device.deviceName} (VendorID: 0x${device.vendorId.toString(16)}, ProductID: 0x${device.productId.toString(16)})")
            appendLine("Device Class: ${device.deviceClass}, Subclass: ${device.deviceSubclass}, Protocol: ${device.deviceProtocol}")
            appendLine("Resolved Audio Pipeline: Channels=$audioChannels, SampleRate=$audioSampleRate Hz")
            appendLine("Configurations: ${device.configurationCount}, Root Interfaces: ${device.interfaceCount}")
            for (c in 0 until device.configurationCount) {
                val config = device.getConfiguration(c)
                appendLine("Config $c (id=${config.id}, interfaces=${config.interfaceCount}):")
                for (i in 0 until config.interfaceCount) {
                    val intf = config.getInterface(i)
                    appendLine("  Interface ${intf.id} (alt=${intf.alternateSetting}, class=${intf.interfaceClass}, subClass=${intf.interfaceSubclass}, endpoints=${intf.endpointCount})")
                    for (j in 0 until intf.endpointCount) {
                        val ep = intf.getEndpoint(j)
                        val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                        val type = when (ep.type) {
                            UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
                            UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                            UsbConstants.USB_ENDPOINT_XFER_INT -> "INT"
                            else -> "CONTROL"
                        }
                        appendLine("    Endpoint $j: addr=0x${ep.address.toString(16)} $dir $type maxPkt=${ep.maxPacketSize}")
                    }
                }
            }
        }
        Log.i("UsbHelper", "Hardware Audit:\n$hardwareAuditText")
    }

    fun stopUsbAudioDriver() {
        stopMicStreaming()
        try {
            claimedInterface?.let {
                usbConnection?.releaseInterface(it)
            }
        } catch (e: Exception) {
            Log.w("UsbHelper", "Error releasing interface: ${e.message}")
        }
        try {
            usbConnection?.close()
        } catch (e: Exception) {
            Log.w("UsbHelper", "Error closing connection: ${e.message}")
        }
        usbConnection = null
        claimedInterface = null
        targetEndpoint = null
        usbDevice = null
        _isUsbMicConnected.value = false
        _usbMicStatus.value = UsbMicStatus.DISCONNECTED
        usbDeviceInfo.value = "USB Mic: Disconnected"
        Log.i("UsbHelper", "USB Audio Driver stopped and clean up complete.")
    }

    private fun isAudioDevice(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_AUDIO) {
                return true
            }
        }
        for (c in 0 until device.configurationCount) {
            val config = device.getConfiguration(c)
            for (i in 0 until config.interfaceCount) {
                if (config.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_AUDIO) {
                    return true
                }
            }
        }
        return false
    }

    fun unregister() {
        stopUsbAudioDriver()
        try {
            context.unregisterReceiver(usbReceiver)
        } catch (e: IllegalArgumentException) {
            // Receiver not registered
        }
    }
}
