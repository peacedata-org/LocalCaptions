package org.localcaptions.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

// A track ID still selects/binds a microphone voice. A resolved person ID controls appearance.
internal fun UiCaption.personKey() = if (contactId != null && !uncertain) "contact:$contactId" else "voice:$speakerId"
internal fun contactMarker(hue: Long, dark: Boolean) = lerp(Color(hue), if (dark) Color.Black else Color.White, if (dark) .32f else .62f)
