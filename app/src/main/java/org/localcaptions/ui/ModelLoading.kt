package org.localcaptions.ui

import android.animation.ValueAnimator
import android.graphics.drawable.AnimatedVectorDrawable
import android.widget.ImageView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.localcaptions.R
import org.localcaptions.audio.LoadStage

@Composable
internal fun ModelLoading(stage: LoadStage?) {
    val ink = MaterialTheme.colorScheme.onBackground.toArgb()
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            AndroidView(modifier = Modifier.size(144.dp), factory = { context ->
                ImageView(context).apply {
                    setImageResource(if (ValueAnimator.areAnimatorsEnabled()) R.drawable.loading_quotes else R.drawable.launcher_quotes)
                    (drawable as? AnimatedVectorDrawable)?.start()
                }
            }, update = { it.setColorFilter(ink) }, onRelease = { (it.drawable as? AnimatedVectorDrawable)?.stop() })
            Text(when (stage) {
                LoadStage.SPEECH -> "Готовим распознавание речи…"
                LoadStage.VOICES -> "Готовим различение голосов…"
                LoadStage.BUNDLED -> "Проверяем локальные модели…"
                LoadStage.STARTING, null -> "Готовимся к чтению…"
            }, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}
