package com.interstellar.proxy.ui.scan

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.interstellar.proxy.R
import com.interstellar.proxy.ui.components.iosPressable
import com.interstellar.proxy.ui.pages.ActionChip
import com.interstellar.proxy.ui.theme.LocalInterstellarColors

/**
 * Scanner UI over the camera feed: a dimmed mask with the scan frame as its
 * hole, or — while the camera permission is missing — the card asking for it.
 * The frame's placement is published to [frame] for the crop in the analyser.
 */
@Composable
internal fun ScannerScreen(
    permissionGranted: Boolean,
    /** False once the system stopped showing the prompt — the way back is app settings. */
    canAskAgain: Boolean,
    frame: FrameGeometry,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    onCancel: () -> Unit,
    onDecoded: (String) -> Unit,
    onCameraError: () -> Unit,
) {
    val colors = LocalInterstellarColors.current
    // the frame's hole in the dim mask, in window pixels
    var frameRect by remember { mutableStateOf<Rect?>(null) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // the camera preview fills this box, so the frame maps 1:1 against it
        val viewWidth = constraints.maxWidth.toFloat()
        val viewHeight = constraints.maxHeight.toFloat()
        val frameSide = minOf(maxWidth, maxHeight) * 0.66f
        if (permissionGranted) {
            QrCamera(frame, onDecoded, onCameraError)
            ScanMask(frameRect, colors.primary)
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars),
        ) {
            CloseButton(onCancel, Modifier.align(Alignment.Start).padding(10.dp))
            if (permissionGranted) {
                Spacer(Modifier.weight(0.4f))
                Box(
                    modifier = Modifier
                        .size(frameSide)
                        .onGloballyPositioned { coords ->
                            val offset = coords.positionInRoot()
                            val placed = coords.size
                            frameRect = Rect(
                                offset.x,
                                offset.y,
                                offset.x + placed.width,
                                offset.y + placed.height,
                            )
                            frame.update(
                                offset.x,
                                offset.y,
                                placed.width.toFloat(),
                                placed.height.toFloat(),
                                viewWidth,
                                viewHeight,
                            )
                        },
                )
                Spacer(Modifier.height(26.dp))
                Text(
                    stringResource(R.string.scan_hint),
                    color = Color.White.copy(alpha = 0.9f),
                    fontSize = 13.sp,
                )
                Spacer(Modifier.weight(0.6f))
            } else {
                Spacer(Modifier.weight(1f))
                PermissionCard(canAskAgain, onRequestPermission, onOpenSettings, onCancel)
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Dims everything but the frame and marks its corners. */
@Composable
private fun ScanMask(frame: Rect?, accent: Color) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val rect = frame ?: return@drawBehind
                val dim = Color.Black.copy(alpha = 0.55f)
                drawRect(dim, size = Size(size.width, rect.top))
                drawRect(dim, topLeft = Offset(0f, rect.bottom), size = Size(size.width, size.height - rect.bottom))
                drawRect(dim, topLeft = Offset(0f, rect.top), size = Size(rect.left, rect.height))
                drawRect(dim, topLeft = Offset(rect.right, rect.top), size = Size(size.width - rect.right, rect.height))

                val corner = rect.minDimension * 0.14f
                val stroke = 3.dp.toPx()
                fun bracket(x: Float, y: Float, dx: Float, dy: Float) {
                    drawLine(
                        color = accent,
                        start = Offset(x, y),
                        end = Offset(x + dx * corner, y),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = accent,
                        start = Offset(x, y),
                        end = Offset(x, y + dy * corner),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
                bracket(rect.left, rect.top, 1f, 1f)
                bracket(rect.right, rect.top, -1f, 1f)
                bracket(rect.left, rect.bottom, 1f, -1f)
                bracket(rect.right, rect.bottom, -1f, -1f)

                drawRect(
                    color = accent.copy(alpha = 0.25f),
                    topLeft = Offset(rect.left, rect.top),
                    size = Size(rect.width, rect.height),
                    style = Stroke(1.dp.toPx()),
                )
            },
    )
}

@Composable
private fun CloseButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.14f))
            .iosPressable(onClick),
    ) {
        Icon(
            imageVector = Icons.Filled.Close,
            contentDescription = stringResource(R.string.scan_close),
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun PermissionCard(
    canAskAgain: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = LocalInterstellarColors.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .padding(horizontal = 32.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.panelSolid)
            .padding(22.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.PhotoCamera,
            contentDescription = null,
            tint = colors.primary,
            modifier = Modifier.size(30.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.scan_permission_title),
            color = colors.text,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(R.string.scan_permission_body),
            color = colors.textSecondary,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        Row {
            ActionChip(text = stringResource(R.string.adddlg_cancel)) { onCancel() }
            Spacer(Modifier.width(10.dp))
            ActionChip(
                text = stringResource(
                    if (canAskAgain) R.string.scan_permission_grant else R.string.scan_permission_settings,
                ),
                primary = true,
            ) {
                if (canAskAgain) onRequestPermission() else onOpenSettings()
            }
        }
    }
}
