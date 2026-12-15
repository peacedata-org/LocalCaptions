package org.localcaptions.ui

import android.animation.ValueAnimator
import android.graphics.drawable.AnimatedVectorDrawable
import android.widget.ImageView
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.localcaptions.R

@Composable
internal fun ModelLoading() {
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
            Row(Modifier.semantics(mergeDescendants = true) { contentDescription = "Пара слов, загрузка" },
                verticalAlignment = Alignment.CenterVertically) {
                val style = MaterialTheme.typography.headlineMedium
                Text("Пара", style = style)
                // A soft wave runs through the dots, like someone choosing the next word; static when animations are off.
                val beat = if (ValueAnimator.areAnimatorsEnabled()) rememberInfiniteTransition(label = "dots")
                    .animateFloat(0f, 2.6f, infiniteRepeatable(tween(1500, easing = LinearEasing)), label = "beat").value else null
                Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    repeat(3) { i ->
                        val lit = beat?.let { (1 - kotlin.math.abs(it - .5f - i * .5f) * 2).coerceIn(0f, 1f) } ?: 1f
                        Box(Modifier.graphicsLayer { alpha = .3f + .7f * lit; translationY = -8.dp.toPx() * lit }
                            .size(8.dp).background(MaterialTheme.colorScheme.onBackground, CircleShape))
                    }
                }
                Text("слов", style = style)
            }
        }
    }
}
