package org.localcaptions.data

import org.json.JSONArray
import org.json.JSONObject
import org.localcaptions.ui.UiCaption

/** Only changed rows. Do not copy the history or expose contact and session IDs. */
internal fun phoneTextChanges(previous: List<UiCaption>, current: List<UiCaption>): String? {
    val rows = JSONArray()
    val before = previous.associateBy { it.id }
    for (row in current) {
        if (row == before[row.id]) continue
        rows.put(JSONObject().put("startMs", row.startMs).put("endMs", row.endMs)
            .put("speaker", if (row.isSelf) "Я" else row.speakerName)
            .put("text", row.text).put("final", row.isFinal).put("overlap", row.overlap)
            .put("uncertain", row.uncertain))
    }
    return if (rows.length() == 0) null else JSONObject().put("changed", rows).toString()
}
