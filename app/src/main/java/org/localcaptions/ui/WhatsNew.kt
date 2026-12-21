package org.localcaptions.ui

import android.content.SharedPreferences
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.localcaptions.BuildConfig

internal class ReleaseNotice(private val preferences: SharedPreferences) {
    private val key = "acknowledgedVersionCode"

    fun pending(code: Int, updatedInstall: Boolean): Boolean {
        val seen = preferences.getInt(key, 0)
        // Older builds had no marker. Seed a fresh install without interrupting onboarding.
        if (seen == 0 && !updatedInstall) {
            acknowledge(code)
            return false
        }
        return seen < code
    }

    fun acknowledge(code: Int) {
        if (code > preferences.getInt(key, 0)) preferences.edit().putInt(key, code).apply()
    }
}

@Composable
internal fun WhatsNew(onRead: () -> Unit) {
    AlertDialog(
        onDismissRequest = {}, // Only the explicit button acknowledges an update.
        title = { Text("Что нового в версии " + BuildConfig.VERSION_NAME) },
        text = { Text(BuildConfig.RELEASE_NOTES, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { Button(onClick = onRead) { Text("Понятно") } },
    )
}
