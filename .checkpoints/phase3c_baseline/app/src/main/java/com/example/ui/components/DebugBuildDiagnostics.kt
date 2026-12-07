package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.BuildConfig
import com.example.ui.theme.AmberPro
import com.example.ui.theme.CoralError
import com.example.ui.theme.DarkCardBorder
import com.example.ui.theme.DarkContainer
import com.example.ui.theme.DarkContainerElevated
import com.example.ui.theme.EmeraldDone
import com.example.ui.theme.GoldAccent
import com.example.util.BuildIdentityInspector

@Composable
fun DebugBuildIdentityCard(
    onOpenDiagnostics: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    if (!BuildConfig.DEBUG) return

    val context = LocalContext.current
    val snapshot = remember(context) { BuildIdentityInspector.inspect(context) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(DarkContainer.copy(alpha = 0.78f))
            .border(
                width = 1.dp,
                color = if (snapshot.isRuntimeIdentityConsistent) {
                    EmeraldDone.copy(alpha = 0.45f)
                } else {
                    CoralError.copy(alpha = 0.7f)
                },
                shape = RoundedCornerShape(14.dp)
            )
            .then(
                if (onOpenDiagnostics != null) {
                    Modifier.clickable { onOpenDiagnostics() }
                } else {
                    Modifier
                }
            )
            .padding(12.dp)
            .testTag("debug_build_identity_card")
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = if (snapshot.isRuntimeIdentityConsistent) {
                        Icons.Default.CheckCircle
                    } else {
                        Icons.Default.Warning
                    },
                    contentDescription = null,
                    tint = if (snapshot.isRuntimeIdentityConsistent) EmeraldDone else CoralError,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = if (snapshot.isRuntimeIdentityConsistent) {
                        "DEBUG BUILD IDENTITY VERIFIED"
                    } else {
                        "STALE BUILD MISMATCH DETECTED"
                    },
                    color = if (snapshot.isRuntimeIdentityConsistent) EmeraldDone else CoralError,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.6.sp
                )
            }

            DebugIdentityRow("Version", "${snapshot.versionName} (code ${snapshot.versionCode})")
            DebugIdentityRow("Variant", snapshot.buildVariant)
            DebugIdentityRow("Build ID", snapshot.uniqueBuildId)
            DebugIdentityRow("Revision", snapshot.sourceRevision)
            DebugIdentityRow("Built UTC", snapshot.buildTimestampUtc)
            DebugIdentityRow("Package", snapshot.applicationId)
        }
    }
}

@Composable
fun DebugBuildDiagnosticsDialog(
    isOpen: Boolean,
    onDismiss: () -> Unit
) {
    if (!BuildConfig.DEBUG || !isOpen) return

    val context = LocalContext.current
    val snapshot = remember(context) { BuildIdentityInspector.inspect(context) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DarkContainerElevated,
        titleContentColor = Color.White,
        textContentColor = Color.White,
        icon = {
            Icon(
                imageVector = Icons.Default.Build,
                contentDescription = "Debug Build Diagnostics",
                tint = GoldAccent
            )
        },
        title = {
            Text(
                text = "Debug Build Diagnostics",
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("debug_build_diagnostics_dialog"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DebugIdentityRow("Version Name", snapshot.versionName)
                DebugIdentityRow("Version Code", snapshot.versionCode.toString())
                DebugIdentityRow("Variant", snapshot.buildVariant)
                DebugIdentityRow("Unique Build ID", snapshot.uniqueBuildId)
                DebugIdentityRow("Source Revision", snapshot.sourceRevision)
                DebugIdentityRow("Build Timestamp", snapshot.buildTimestampUtc)
                DebugIdentityRow("Package ID", snapshot.applicationId)
                DebugIdentityRow(
                    "APK Asset Check",
                    when {
                        !snapshot.packagedAssetPresent -> "Asset not bundled (test host)"
                        snapshot.isRuntimeIdentityConsistent -> "Matched (${snapshot.packagedUniqueBuildId})"
                        else -> "MISMATCH: ${snapshot.mismatchReason}"
                    }
                )

                Spacer(modifier = Modifier.height(4.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(DarkContainer)
                        .border(1.dp, DarkCardBorder, RoundedCornerShape(10.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "To verify workspace vs. APK vs. emulator from host:\nRun ./scripts/preview_sync.sh or gradle :app:verifyDebugPreview",
                        color = AmberPro,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("debug_diagnostics_close_button")
            ) {
                Text("Close", color = GoldAccent, fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
private fun DebugIdentityRow(
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.6f),
            fontSize = 11.sp,
            modifier = Modifier.padding(end = 8.dp)
        )
        Text(
            text = value,
            color = Color.White.copy(alpha = 0.92f),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}
