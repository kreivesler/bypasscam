package com.bypasscam.app.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.bypasscam.app.R
import com.bypasscam.app.usb.UsbMicStatus

private val ConnectedGreen = Color(0xFF00E676)

@Composable
fun UsbMicStatusIndicator(
    status: UsbMicStatus,
    deviceInfo: String,
    modifier: Modifier = Modifier
) {
    when (status) {
        UsbMicStatus.UNSUPPORTED -> {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color.Black.copy(alpha = 0.75f),
                modifier = modifier
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "USB Mic: Unsupported",
                        color = Color(0xFFFFB300),
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                    if (deviceInfo.isNotBlank()) {
                        Text(
                            text = deviceInfo,
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
        UsbMicStatus.CONNECTED -> {
            val pulseTransition = rememberInfiniteTransition(label = "micPulse")
            val pulseScale by pulseTransition.animateFloat(
                initialValue = 0.85f,
                targetValue = 1.25f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 900),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "micPulseScale"
            )
            val pulseAlpha by pulseTransition.animateFloat(
                initialValue = 0.55f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 900),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "micPulseAlpha"
            )

            Surface(
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.45f),
                modifier = modifier.size(38.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_mic),
                        contentDescription = "USB microphone connected",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .size(9.dp)
                            .scale(pulseScale)
                            .alpha(pulseAlpha)
                            .background(ConnectedGreen, CircleShape)
                    )
                }
            }
        }
        UsbMicStatus.DISCONNECTED -> {
            Surface(
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.35f),
                modifier = modifier.size(38.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_mic),
                        contentDescription = "USB microphone disconnected",
                        tint = Color.White.copy(alpha = 0.45f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun AppInfoDialog(
    appVersion: String,
    usbMicStatus: UsbMicStatus,
    usbDeviceInfo: String,
    onReportClick: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF1E1E1E),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "ByPassCam",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp
                )
                Text(
                    text = "Version $appVersion  |  Kreive Tech",
                    color = Color.White.copy(alpha = 0.7f),
                    fontSize = 12.sp
                )
                Text(
                    text = "USB Audio Class bypass recorder for Android devices that restrict external USB microphones. Built with a user-space Rust driver and Media3.",
                    color = Color.White.copy(alpha = 0.88f),
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
                HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                Text(
                    text = "USB Mic: ${usbMicStatus.name.lowercase().replaceFirstChar { it.uppercase() }}",
                    color = when (usbMicStatus) {
                        UsbMicStatus.CONNECTED -> ConnectedGreen
                        UsbMicStatus.UNSUPPORTED -> Color(0xFFFFB300)
                        UsbMicStatus.DISCONNECTED -> Color.White.copy(alpha = 0.7f)
                    },
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp
                )
                if (usbDeviceInfo.isNotBlank() && usbMicStatus != UsbMicStatus.DISCONNECTED) {
                    Text(
                        text = usbDeviceInfo,
                        color = Color.White.copy(alpha = 0.75f),
                        fontSize = 11.sp
                    )
                }
                Text(
                    text = "kreive.com.br",
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 11.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = Color.White.copy(alpha = 0.8f))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = onReportClick,
                        colors = ButtonDefaults.buttonColors(containerColor = ConnectedGreen),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Report",
                            color = Color.Black,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}
