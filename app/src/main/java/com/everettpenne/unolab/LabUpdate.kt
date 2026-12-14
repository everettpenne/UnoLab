package com.everettpenne.unolab

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/**
 * Updating Uno Lab. Lab has no network permission and is not given one for this: Uno Launcher, which already fetches its own
 * updates from GitHub, fetches Lab's too. The button here only sends the person to that page in the launcher; nothing is
 * downloaded by Lab, and nothing about Lab is sent with the request.
 */
internal object LabUpdate {
    const val LAUNCHER = "com.jake.duolauncher"
    private const val LAUNCHER_ACTIVITY = "com.jake.duolauncher.MainActivity"
    /** The first Uno Launcher that can update Uno Lab (0.166.0-uno01). */
    const val MIN_LAUNCHER_CODE = 253L
    const val MIN_LAUNCHER_NAME = "0.166.0"

    /** What stands in the way of handing off, or null: [launcherCode] is the installed launcher's version code, null when it is not installed. */
    fun obstacle(launcherCode: Long?): String? = when {
        launcherCode == null -> "Uno Launcher is not installed. It downloads Uno Lab's updates, because Uno Lab has no network access."
        launcherCode < MIN_LAUNCHER_CODE -> "Update Uno Launcher to $MIN_LAUNCHER_NAME or later first (its Settings, under General). From then on it updates Uno Lab too."
        else -> null
    }

    fun launcherCode(context: Context): Long? = runCatching { context.packageManager.getPackageInfo(LAUNCHER, 0).longVersionCode }.getOrNull()

    fun version(context: Context): String = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()

    /** Opens the launcher's settings on its updates. One fixed word goes with it; false when the launcher could not be opened. */
    fun open(context: Context): Boolean = runCatching {
        context.startActivity(Intent().setComponent(ComponentName(LAUNCHER, LAUNCHER_ACTIVITY))
            .putExtra("duo_destination", "lab_update").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess
}

@Composable
internal fun UpdateCard() {
    val context = LocalContext.current
    val version = remember { LabUpdate.version(context) }
    var problem by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Updates", style = MaterialTheme.typography.titleSmall)
        Text("This is Uno Lab $version. Uno Lab has no network access, so Uno Launcher looks for its updates on GitHub and installs them.",
            style = MaterialTheme.typography.bodySmall)
        Button({
            problem = LabUpdate.obstacle(LabUpdate.launcherCode(context))
                ?: if (LabUpdate.open(context)) null else "Uno Launcher could not be opened."
        }, Modifier.testTag("lab-update")) { Text("Check for updates in Uno Launcher") }
        problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = .7f), modifier = Modifier.testTag("lab-update-problem")) }
    }
}
