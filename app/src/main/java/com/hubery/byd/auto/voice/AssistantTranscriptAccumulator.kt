package com.hubery.byd.auto.voice

/**
 * Accumulates assistant answer text for one user turn.
 *
 * The duplex server may split a single spoken answer into multiple output items (same response)
 * and/or multiple responses (for example after built-in web search or tool calls). Every
 * `response.output_text.delta` / `.done` event only covers one item, so the floating overlay must
 * keep all segments received during the turn instead of replacing the previous text.
 *
 * The accumulator is intentionally free of Android dependencies so it can be unit tested.
 */
class AssistantTranscriptAccumulator {

    data class DeltaOutcome(
        val displayText: String,
        val itemText: String,
        val itemStarted: Boolean,
        val segmentSwitched: Boolean
    )

    data class DoneOutcome(
        val itemText: String,
        val displayText: String,
        val draftChars: Int,
        val eventChars: Int,
        val usedDraftFallback: Boolean
    )

    private val finishedSegments = ArrayList<String>()
    private val draft = StringBuilder()
    private var active = false
    private var currentResponseId = ""
    private var currentItemId = ""
    private var lastCompletedKey = ""
    private var lastCompletedText = ""
    private val completedResponseIds = HashSet<String>()

    fun beginNewTurn() {
        finishedSegments.clear()
        draft.setLength(0)
        active = false
        currentResponseId = ""
        currentItemId = ""
        lastCompletedKey = ""
        lastCompletedText = ""
        completedResponseIds.clear()
    }

    fun displayText(): String = buildString {
        finishedSegments.forEach { append(it) }
        append(draft)
    }

    fun onDelta(responseId: String, itemId: String, delta: String): DeltaOutcome {
        val target = keyOf(responseId, itemId)
        var switched = false
        if (active && target != currentKey()) {
            finalizeDraftIntoFinished()
            switched = true
        }
        if (!active) {
            active = true
            currentResponseId = responseId
            currentItemId = itemId
        }
        val itemStarted = draft.isEmpty()
        if (delta.isNotEmpty()) {
            val existing = draft.toString()
            val merged = mergeDelta(existing, delta)
            draft.setLength(0)
            draft.append(merged)
        }
        return DeltaOutcome(
            displayText = displayText(),
            itemText = draft.toString(),
            itemStarted = itemStarted,
            segmentSwitched = switched
        )
    }

    /**
     * Finalizes the current output item. [doneText] may be the full item text, the cumulative
     * response text, an incremental tail, or empty (in which case the streamed draft is kept).
     */
    fun onDone(responseId: String, itemId: String, doneText: String): DoneOutcome {
        val target = keyOf(responseId, itemId)
        if (active && target != currentKey()) {
            finalizeDraftIntoFinished()
        }
        if (!active) {
            active = true
            currentResponseId = responseId
            currentItemId = itemId
        }
        val draftText = draft.toString()
        val chosen = chooseItemText(draftText, doneText)
        val usedFallback = doneText.isEmpty() && draftText.isNotEmpty()
        if (chosen.isNotEmpty()) {
            val isDuplicate = target == lastCompletedKey && chosen == lastCompletedText
            if (!isDuplicate) addFinishedSegment(chosen)
            lastCompletedKey = target
            lastCompletedText = chosen
        }
        draft.setLength(0)
        active = false
        currentResponseId = ""
        currentItemId = ""
        return DoneOutcome(
            itemText = chosen,
            displayText = displayText(),
            draftChars = draftText.length,
            eventChars = doneText.length,
            usedDraftFallback = usedFallback
        )
    }

    /**
     * Handles `response.done`. Some servers attach the complete response text there; it is used
     * as a compatibility fallback / completion source without duplicating already shown text.
     */
    fun onResponseDone(responseId: String, fullText: String): String {
        if (responseId.isNotEmpty() && !completedResponseIds.add(responseId)) {
            return displayText()
        }
        if (active && (responseId.isEmpty() || currentResponseId.isEmpty() || currentResponseId == responseId)) {
            finalizeDraftIntoFinished()
        }
        val trimmed = fullText.trim()
        if (trimmed.isNotEmpty()) {
            val combined = finishedText()
            when {
                combined.isEmpty() -> finishedSegments.add(trimmed)
                combined == trimmed -> Unit
                combined.endsWith(trimmed) -> Unit
                // 仅当服务端回传的全文确实以已累积文本开头时，补上新增尾段；
                // 不再用「combined.contains(trimmed)」直接丢弃中间子串，避免吞掉新句子。
                trimmed.startsWith(combined) -> finishedSegments.add(trimmed.substring(combined.length))
                combined.startsWith(trimmed) -> Unit
                // 只有在回传文本显著长于已累积文本时，才认为是包含历史的完整版并替换，
                // 避免短文本碰巧包含某个词就反向覆盖长历史。
                trimmed.contains(combined) &&
                    combined.length >= 8 &&
                    trimmed.length >= combined.length * 2 -> {
                    finishedSegments.clear()
                    finishedSegments.add(trimmed)
                }
                else -> finishedSegments.add(trimmed)
            }
        }
        return displayText()
    }

    /** Keeps the text already received/displayed when the current response is canceled. */
    fun onCancel(): String {
        if (active) {
            finalizeDraftIntoFinished()
        }
        return displayText()
    }

    private fun keyOf(responseId: String, itemId: String): String = "$responseId\u0000$itemId"

    private fun currentKey(): String = keyOf(currentResponseId, currentItemId)

    private fun finishedText(): String {
        if (finishedSegments.isEmpty()) return ""
        if (finishedSegments.size == 1) return finishedSegments[0]
        return buildString {
            finishedSegments.forEach { append(it) }
        }
    }

    private fun finalizeDraftIntoFinished() {
        val text = draft.toString()
        if (text.isNotEmpty()) addFinishedSegment(text)
        draft.setLength(0)
        active = false
        currentResponseId = ""
        currentItemId = ""
    }

    private fun addFinishedSegment(segment: String) {
        if (segment.isEmpty()) return
        val combined = finishedText()
        when {
            combined.isEmpty() -> finishedSegments.add(segment)
            combined == segment -> Unit
            combined.endsWith(segment) -> Unit
            else -> finishedSegments.add(segment)
        }
    }

    companion object {
        internal fun mergeDelta(existing: String, incoming: String): String {
            if (existing.isEmpty()) return incoming
            if (incoming.isEmpty()) return existing
            if (incoming == existing) return existing
            if (incoming.startsWith(existing)) return incoming
            if (existing.startsWith(incoming)) return existing
            return existing + incoming
        }

        internal fun chooseItemText(draftText: String, doneText: String): String {
            if (doneText.isEmpty()) return draftText
            if (draftText.isEmpty()) return doneText
            if (doneText == draftText) return draftText
            if (doneText.startsWith(draftText)) return doneText
            if (draftText.startsWith(doneText)) return draftText
            if (draftText.endsWith(doneText)) return draftText
            if (doneText.contains(draftText)) return doneText
            if (draftText.contains(doneText)) return draftText
            return draftText + doneText
        }
    }
}
