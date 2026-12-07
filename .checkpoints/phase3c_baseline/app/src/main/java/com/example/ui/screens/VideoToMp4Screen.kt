package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Transform
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.VideoConversionState
import com.example.model.VideoConversionStatus
import com.example.ui.theme.AmberPro
import com.example.ui.theme.BurgundyAccent
import com.example.ui.theme.BurgundyDeep
import com.example.ui.theme.BurgundyHeader
import com.example.ui.theme.CoralError
import com.example.ui.theme.CreamBackground
import com.example.ui.theme.CreamCardBorder
import com.example.ui.theme.DarkCardBorder
import com.example.ui.theme.DarkContainer
import com.example.ui.theme.DarkContainerElevated
import com.example.ui.theme.EmeraldDone
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.TextSecondaryDark

@Composable
fun VideoToMp4Screen(
    state: VideoConversionState,
    onBack: () -> Unit,
    onVideoPicked: (Uri) -> Unit,
    onStartConversion: () -> Unit,
    onCancelConversion: () -> Unit,
    onSaveToGallery: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    BackHandler {
        onBack()
    }

    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onVideoPicked(uri)
        }
    }

    val isBusy = state.status == VideoConversionStatus.INSPECTING ||
        state.status == VideoConversionStatus.CONVERTING
    val source = state.sourceInfo

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CreamBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .padding(bottom = 110.dp)
    ) {
        // Header Row with Back Button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .border(1.dp, CreamCardBorder, CircleShape)
                    .testTag("video_mp4_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back to Home",
                    tint = BurgundyHeader,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column {
                Text(
                    text = "Video to MP4",
                    color = BurgundyHeader,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                Text(
                    text = "Convert MKV, MOV, WEBM, AVI, FLV, 3GP & more cleanly to MP4",
                    color = TextSecondaryDark,
                    fontSize = 12.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        // Main Dark Tool Card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(12.dp, RoundedCornerShape(26.dp), ambientColor = BurgundyDeep.copy(alpha = 0.25f))
                .clip(RoundedCornerShape(26.dp))
                .background(DarkContainer)
                .border(1.dp, DarkCardBorder, RoundedCornerShape(26.dp))
                .padding(20.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(BurgundyAccent.copy(alpha = 0.25f))
                                .border(1.dp, GoldAccent.copy(alpha = 0.5f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Transform,
                                contentDescription = "Video to MP4 Converter",
                                tint = GoldAccent,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Local Video Converter",
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Runs offline on your device",
                                color = Color.White.copy(alpha = 0.6f),
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                // Select Video Button (allow */* so MKV/TS/unindexed files without strict MIME types can still be picked)
                Button(
                    onClick = { videoPickerLauncher.launch(arrayOf("*/*")) },
                    enabled = !isBusy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .testTag("select_video_button"),
                    colors = ButtonDefaults.buttonColors(containerColor = DarkContainerElevated),
                    shape = RoundedCornerShape(16.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, GoldAccent.copy(alpha = 0.55f))
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null, tint = GoldAccent, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (source == null) "Select Video" else "Choose Different Video",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Selected File Metadata Card
                if (source != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(DarkContainerElevated)
                            .border(1.dp, DarkCardBorder, RoundedCornerShape(16.dp))
                            .padding(14.dp)
                            .testTag("selected_video_info_card")
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Default.Movie, contentDescription = null, tint = GoldAccent, modifier = Modifier.size(18.dp))
                                Text(
                                    text = source.displayName,
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Text(
                                text = "${source.resolutionLabel} • ${source.dynamicRangeLabel} • ${source.frameRateLabel} • ${source.durationFormatted} • ${source.fileSizeFormatted}",
                                color = Color.White.copy(alpha = 0.78f),
                                fontSize = 12.sp
                            )

                            Text(
                                text = "Container: ${source.actualContainer.uppercase()} • Video: ${source.videoCodec} • Audio: ${source.audioCodec}",
                                color = Color.White.copy(alpha = 0.6f),
                                fontSize = 11.sp
                            )

                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (source.canDirectRemux) EmeraldDone.copy(alpha = 0.16f)
                                        else AmberPro.copy(alpha = 0.16f)
                                    )
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = "${source.strategyLabel}: ${source.strategyExplanation}",
                                    color = if (source.canDirectRemux) EmeraldDone else GoldAccent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            if (!state.compatibilityNote.isNullOrBlank()) {
                                Text(
                                    text = state.compatibilityNote,
                                    color = Color.White.copy(alpha = 0.65f),
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }

                // Status & Progress Banner
                if (state.status != VideoConversionStatus.IDLE) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            when (state.status) {
                                VideoConversionStatus.COMPLETED -> Icon(
                                    Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = EmeraldDone,
                                    modifier = Modifier.size(16.dp)
                                )
                                VideoConversionStatus.FAILED -> Icon(
                                    Icons.Default.Error,
                                    contentDescription = null,
                                    tint = CoralError,
                                    modifier = Modifier.size(16.dp)
                                )
                                else -> Unit
                            }
                            Text(
                                text = state.errorMessage ?: state.statusMessage,
                                color = when (state.status) {
                                    VideoConversionStatus.FAILED -> CoralError
                                    VideoConversionStatus.COMPLETED -> EmeraldDone
                                    else -> Color.White.copy(alpha = 0.85f)
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.testTag("video_mp4_status_text")
                            )
                        }

                        if (isBusy) {
                            val progressPct = (state.progress * 100).toInt().coerceIn(0, 100)
                            LinearProgressIndicator(
                                progress = { state.progress.coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(CircleShape)
                                    .testTag("video_mp4_progress_bar"),
                                color = GoldAccent,
                                trackColor = Color.White.copy(alpha = 0.15f)
                            )
                            Text(
                                text = "$progressPct% completed",
                                color = GoldAccent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                // Convert / Cancel Action Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onStartConversion,
                        enabled = source != null && !isBusy,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("convert_to_mp4_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    if (source != null && !isBusy) {
                                        Brush.horizontalGradient(listOf(BurgundyAccent, AmberPro))
                                    } else {
                                        Brush.horizontalGradient(listOf(Color.Gray.copy(alpha = 0.4f), Color.Gray.copy(alpha = 0.4f)))
                                    },
                                    shape = RoundedCornerShape(16.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (state.status == VideoConversionStatus.CONVERTING) "Converting..." else "Convert to MP4",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (state.status == VideoConversionStatus.CONVERTING) {
                        Button(
                            onClick = onCancelConversion,
                            modifier = Modifier
                                .height(50.dp)
                                .testTag("cancel_conversion_button"),
                            colors = ButtonDefaults.buttonColors(containerColor = CoralError.copy(alpha = 0.2f)),
                            shape = RoundedCornerShape(16.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, CoralError)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Cancel", tint = CoralError, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Cancel", color = CoralError, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                // Completed Output Card & Save / Open / Share Actions
                if (state.status == VideoConversionStatus.COMPLETED && !state.outputFileName.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(EmeraldDone.copy(alpha = 0.1f))
                            .border(1.dp, EmeraldDone.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                            .padding(14.dp)
                            .testTag("video_mp4_output_card")
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = "Output: ${state.outputFileName}",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = buildString {
                                    val validatedSummary = state.validation?.summaryLine?.takeIf { it.isNotBlank() }
                                    if (validatedSummary != null) {
                                        append(validatedSummary)
                                    } else {
                                        append(if (state.usedRemux) "Fast MP4 remux (H.264/AAC)" else "Universal H.264/AAC SDR MP4")
                                    }
                                    if (state.outputSizeFormatted.isNotBlank()) {
                                        append(" • ").append(state.outputSizeFormatted)
                                    }
                                },
                                color = EmeraldDone,
                                fontSize = 11.sp
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = onSaveToGallery,
                                    enabled = !state.isSavedToGallery,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("save_mp4_button"),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (state.isSavedToGallery) EmeraldDone.copy(alpha = 0.3f) else BurgundyAccent
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp)
                                ) {
                                    Icon(Icons.Default.Save, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = if (state.isSavedToGallery) "Saved" else "Save",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }

                                Button(
                                    onClick = {
                                        val uriStr = state.outputUriString
                                        if (!uriStr.isNullOrBlank()) {
                                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                                setDataAndType(Uri.parse(uriStr), "video/mp4")
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            runCatching { context.startActivity(intent) }.onFailure {
                                                Toast.makeText(context, "No video player app found.", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                    enabled = !state.outputUriString.isNullOrBlank(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("open_mp4_button"),
                                    colors = ButtonDefaults.buttonColors(containerColor = DarkContainerElevated),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp)
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, tint = GoldAccent, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Open", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }

                                Button(
                                    onClick = {
                                        val uriStr = state.outputUriString
                                        if (!uriStr.isNullOrBlank()) {
                                            val share = Intent(Intent.ACTION_SEND).apply {
                                                type = "video/mp4"
                                                putExtra(Intent.EXTRA_STREAM, Uri.parse(uriStr))
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            runCatching {
                                                context.startActivity(Intent.createChooser(share, "Share MP4 Video"))
                                            }.onFailure {
                                                Toast.makeText(context, "No compatible app found to share MP4.", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                    enabled = !state.outputUriString.isNullOrBlank(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("share_mp4_button"),
                                    colors = ButtonDefaults.buttonColors(containerColor = DarkContainerElevated),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp)
                                ) {
                                    Icon(Icons.Default.Share, contentDescription = null, tint = GoldAccent, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Share", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
