package com.intec.immichfire.update

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import com.intec.immichfire.BuildConfig
import com.intec.immichfire.core.Constants
import com.intec.immichfire.core.appContainer
import com.intec.immichfire.ui.theme.ImmichColors
import kotlinx.coroutines.launch

/**
 * Lightweight session state for the update prompt. The composable observes it, the
 * background check writes into it. Not kept across process death on purpose — each cold
 * launch re-checks GitHub.
 */
private var sharedAvailable: Updater.CheckResult.Available? = null
    @Synchronized get
    @Synchronized set

/**
 * Top-level host: runs a background check on first composition, then shows [UpdateAvailableDialog]
 * when GitHub has something newer. Drop into [ImmichFireApp] once near the root.
 */
@Composable
fun UpdatePromptHost() {
    val context = LocalContext.current
    val container = context.appContainer
    val available = runUpdateCheck(context).value
    val now = System.currentTimeMillis()
    val suppressed = (now - container.lastPromptDismissedAt) < Constants.Update.PROMPT_DEBOUNCE_MS

    if (available != null && !suppressed) {
        UpdateAvailableDialog(
            available = available,
            onDismiss = {
                container.lastPromptDismissedAt = System.currentTimeMillis()
                sharedAvailable = null
            },
        )
    }
}

/**
 * Fires a single GitHub check per [Constants.Update.CHECK_INTERVAL_MS], reusing the cached
 * result for the rest of the process. The State mirrors [sharedAvailable] for Compose.
 */
@Composable
private fun runUpdateCheck(context: Context): State<Updater.CheckResult.Available?> {
    val container = context.appContainer
    return produceState<Updater.CheckResult.Available?>(initialValue = sharedAvailable) {
        val now = System.currentTimeMillis()
        val due = (now - container.lastUpdateCheckAt) >= Constants.Update.CHECK_INTERVAL_MS
        if (!due && container.lastUpdateCheckResult != null) {
            value = sharedAvailable
            return@produceState
        }
        val result = container.updater.check()
        container.lastUpdateCheckAt = System.currentTimeMillis()
        container.lastUpdateCheckResult = result
        val new = (result as? Updater.CheckResult.Available)
        sharedAvailable = new
        value = new
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun UpdateAvailableDialog(
    available: Updater.CheckResult.Available,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val container = context.appContainer
    val scope = rememberCoroutineScope()
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false),
    ) {
        Box(
            Modifier
                .widthIn(max = 560.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(ImmichColors.Surface)
                .border(1.dp, ImmichColors.PrimaryBorder, RoundedCornerShape(16.dp))
                .padding(24.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(
                    "Update available",
                    color = ImmichColors.OnSurface,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Version ${available.version} is ready to install. " +
                        "You're running ${BuildConfig.VERSION_NAME}.",
                    color = ImmichColors.OnSurfaceSecondary,
                    fontSize = 14.sp,
                )
                if (available.notes.isNotBlank()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(160.dp)
                            .background(ImmichColors.Background, RoundedCornerShape(10.dp))
                            .padding(12.dp),
                    ) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Text(
                                available.notes,
                                color = ImmichColors.OnSurface,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
                if (downloading) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Downloading… ${(progress * 100).toInt()}%",
                            color = ImmichColors.OnSurfaceSecondary,
                            fontSize = 13.sp,
                        )
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(ImmichColors.Background),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(progress)
                                    .fillMaxSize()
                                    .background(ImmichColors.Primary, RoundedCornerShape(3.dp)),
                            )
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        DialogButton("Not now", primary = false, onClick = onDismiss)
                        DialogButton(
                            label = "Install ${available.version}",
                            primary = true,
                            onClick = install@{
                                if (UpdateInstaller.requiresUnknownSourcesConsent(context)) {
                                    Toast.makeText(
                                        context,
                                        "Allow ImmichFire to install apps, then try again.",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                    UpdateInstaller.openUnknownSourcesSettings(context)
                                    return@install
                                }
                                downloading = true
                                scope.launch {
                                    val dest = UpdateInstaller.stagingFile(context, available.version)
                                    val ok = container.updater.download(
                                        url = available.apkUrl,
                                        destination = dest,
                                    ) { downloaded, total ->
                                        progress = if (total > 0) {
                                            (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                        } else 0f
                                    }
                                    if (ok) {
                                        UpdateInstaller.install(context, dest)
                                        onDismiss()
                                    } else {
                                        downloading = false
                                        Toast.makeText(
                                            context,
                                            "Download failed. Try again later.",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DialogButton(label: String, primary: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val bg = when {
        focused -> ImmichColors.Primary
        primary -> ImmichColors.Primary
        else -> ImmichColors.Surface
    }
    val fg = if (primary || focused) Color.White else ImmichColors.Primary
    Box(
        Modifier
            .clip(RoundedCornerShape(22.dp))
            .background(bg)
            .border(
                1.dp,
                if (focused) ImmichColors.PrimaryFocus else ImmichColors.PrimaryBorder,
                RoundedCornerShape(22.dp),
            )
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

/**
 * Entry point for the Settings "Check for updates" button. Forces a fresh check and shows a
 * toast when nothing new is available, so the user gets feedback either way.
 */
suspend fun manualUpdateCheck(context: Context) {
    val container = context.appContainer
    val result = container.updater.check()
    container.lastUpdateCheckAt = System.currentTimeMillis()
    container.lastUpdateCheckResult = result
    when (result) {
        is Updater.CheckResult.Available -> {
            sharedAvailable = result
            container.lastPromptDismissedAt = 0L
        }
        Updater.CheckResult.UpToDate -> {
            sharedAvailable = null
            Toast.makeText(context, "You're on the latest version.", Toast.LENGTH_SHORT).show()
        }
        is Updater.CheckResult.Failed -> {
            Toast.makeText(context, "Update check failed: ${result.reason}", Toast.LENGTH_LONG).show()
        }
    }
}
