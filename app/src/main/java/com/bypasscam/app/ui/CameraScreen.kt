package com.bypasscam.app.ui

import androidx.activity.compose.BackHandler
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.bypasscam.app.R
import com.bypasscam.app.camera.CameraManager
import com.bypasscam.app.diagnostics.DiagnosticReporter
import com.bypasscam.app.usb.UsbMicStatus
import java.util.Locale

@Composable
fun CameraScreen(
    cameraManager: CameraManager,
    isUsbMicConnected: Boolean,
    usbMicStatus: UsbMicStatus = if (isUsbMicConnected) UsbMicStatus.CONNECTED else UsbMicStatus.DISCONNECTED,
    usbChannels: Int = 2,
    usbDeviceInfo: String = "",
    onReportClick: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isRecording by remember { mutableStateOf(false) }
    var showInfoDialog by remember { mutableStateOf(false) }
    val appVersion = remember(context) { DiagnosticReporter.getAppVersionName(context) }
    val isProcessingVideo by cameraManager.isProcessingVideo.collectAsState()
    val isRecordingActive by cameraManager.isRecordingActive.collectAsState()
    val isRecordingPaused by cameraManager.isRecordingPaused.collectAsState()
    val recordingDurationSeconds by cameraManager.recordingDurationSeconds.collectAsState()
    val uiRotationTarget by cameraManager.uiRotationDegrees.collectAsState()
    val uiRotation by animateFloatAsState(
        targetValue = uiRotationTarget,
        animationSpec = tween(durationMillis = 250),
        label = "uiControlRotation"
    )

    val formattedDuration = remember(recordingDurationSeconds) {
        val minutes = recordingDurationSeconds / 60
        val seconds = recordingDurationSeconds % 60
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    // Keep isRecording state in sync when session ends from camera manager
    LaunchedEffect(isRecordingActive, isProcessingVideo) {
        if (!isRecordingActive && !isProcessingVideo) {
            isRecording = false
        }
    }

    // Prevent closing the app accidentally while video is being processed and saved
    BackHandler(enabled = isProcessingVideo) {
        // App close blocked while processing
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // Camera Preview
        AndroidView(
            factory = { ctx ->
                val previewView = PreviewView(ctx)
                previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                cameraManager.startCamera(lifecycleOwner, previewView.surfaceProvider)
                previewView
            },
            modifier = Modifier.fillMaxSize()
        )

        // Top Bar: discrete Info button on the left, Mic status indicator on the right
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp)
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { showInfoDialog = true },
                modifier = Modifier
                    .size(38.dp)
                    .background(Color.Black.copy(alpha = 0.35f), CircleShape)
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_info),
                    contentDescription = "App information",
                    tint = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier
                        .size(20.dp)
                        .graphicsLayer { rotationZ = uiRotation }
                )
            }

            UsbMicStatusIndicator(
                status = usbMicStatus,
                deviceInfo = usbDeviceInfo,
                modifier = Modifier.graphicsLayer { rotationZ = uiRotation }
            )
        }

        if (showInfoDialog) {
            AppInfoDialog(
                appVersion = appVersion,
                usbMicStatus = usbMicStatus,
                usbDeviceInfo = usbDeviceInfo,
                onReportClick = {
                    showInfoDialog = false
                    onReportClick()
                },
                onDismiss = { showInfoDialog = false }
            )
        }

        // Bottom Controls Container
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 36.dp)
                .align(Alignment.BottomCenter),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Recording Timer Clock Badge (Appears above the 3 buttons once camera is ready)
            if (isRecordingActive) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Black.copy(alpha = 0.70f),
                    border = BorderStroke(
                        1.dp,
                        if (isRecordingPaused) Color(0xFFFFB300) else Color.Red.copy(alpha = 0.75f)
                    ),
                    modifier = Modifier
                        .padding(bottom = 16.dp)
                        .graphicsLayer { rotationZ = uiRotation }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(
                                    color = if (isRecordingPaused) Color(0xFFFFB300) else Color.Red,
                                    shape = CircleShape
                                )
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (isRecordingPaused) "$formattedDuration (Paused)" else formattedDuration,
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                }
            }

            // Bottom Buttons Row (Flip, Photo, Record)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Switch Camera lens (Front / Rear)
                Button(
                    onClick = {
                        cameraManager.flipCamera(lifecycleOwner)
                    },
                    enabled = !isProcessingVideo && !isRecordingPaused,
                    colors = ButtonDefaults.buttonColors(containerColor = Color.Black.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .graphicsLayer { rotationZ = uiRotation }
                        .border(width = 2.dp, color = Color.White, shape = RoundedCornerShape(8.dp)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Flip", color = Color.White)
                }

                // Capture Photo (Clean shutter button: outer ring with inner solid circle)
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .border(width = 4.dp, color = Color.White, shape = CircleShape)
                        .padding(6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Button(
                        onClick = { cameraManager.takePhoto() },
                        enabled = !isProcessingVideo && !isRecording && !isRecordingActive,
                        shape = CircleShape,
                        modifier = Modifier.fillMaxSize(),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White),
                        contentPadding = PaddingValues(0.dp)
                    ) {}
                }

                // Record Video (Shutter button: Red circle for record, White rounded square for stop)
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .border(
                            width = 4.dp,
                            color = Color.White,
                            shape = CircleShape
                        )
                        .padding(if (isRecording || isRecordingActive) 18.dp else 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Button(
                        onClick = {
                            cameraManager.toggleRecording(isUsbMicConnected, usbChannels) { recordingState ->
                                isRecording = recordingState
                            }
                        },
                        enabled = !isProcessingVideo,
                        shape = if (isRecording || isRecordingActive) RoundedCornerShape(6.dp) else CircleShape,
                        modifier = Modifier.fillMaxSize(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRecording || isRecordingActive) Color.White else Color.Red
                        ),
                        contentPadding = PaddingValues(0.dp)
                    ) {}
                }
            }
        }

        // Modal Overlay Alert: Blocks UI and instructs user not to close app while saving
        if (isProcessingVideo) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.82f)),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = Color(0xFF1E1E1E),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                    modifier = Modifier
                        .padding(horizontal = 28.dp)
                        .fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(
                            color = Color(0xFF00E676),
                            strokeWidth = 3.dp,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(20.dp))
                        Text(
                            text = "Saving your video...",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Please do not close the app while the video is being processed and saved.",
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}
