package com.hubery.byd.auto.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantTranscriptAccumulatorTest {

    @Test
    fun `accumulates multiple output items within one response`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "item_1", "北京今天")
        val firstDone = acc.onDone("r1", "item_1", "北京今天晴，")
        assertEquals("北京今天晴，", firstDone.displayText)

        acc.onDelta("r1", "item_2", "最高气温")
        val secondDone = acc.onDone("r1", "item_2", "最高气温18度。")
        assertEquals("北京今天晴，最高气温18度。", secondDone.displayText)
    }

    @Test
    fun `keeps earlier response text when a follow-up response arrives in same turn`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "", "我帮你查一下。")
        acc.onDone("r1", "", "我帮你查一下。")

        acc.onDelta("r2", "", "北京今天多云转晴。")
        val done = acc.onDone("r2", "", "北京今天多云转晴。")
        assertEquals("我帮你查一下。北京今天多云转晴。", done.displayText)
    }

    @Test
    fun `falls back to streamed draft when done text is empty`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "i1", "你好，")
        acc.onDelta("r1", "i1", "有什么可以帮你？")
        val done = acc.onDone("r1", "i1", "")
        assertTrue(done.usedDraftFallback)
        assertEquals("你好，有什么可以帮你？", done.displayText)
        assertEquals("你好，有什么可以帮你？", done.itemText)
    }

    @Test
    fun `does not drop prefix when done text is only an incremental tail`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "i1", "好的，已经为你打开")
        val done = acc.onDone("r1", "i1", "天窗。")
        assertEquals("好的，已经为你打开天窗。", done.displayText)
    }

    @Test
    fun `snapshot style deltas replace instead of duplicating`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "i1", "今天")
        acc.onDelta("r1", "i1", "今天天气")
        val outcome = acc.onDelta("r1", "i1", "今天天气不错")
        assertEquals("今天天气不错", outcome.displayText)
        val done = acc.onDone("r1", "i1", "今天天气不错")
        assertEquals("今天天气不错", done.displayText)
    }

    @Test
    fun `response done full text fills missing text without duplication`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "i1", "第一段。")
        acc.onDone("r1", "i1", "第一段。")

        val display = acc.onResponseDone("r1", "第一段。第二段。")
        assertEquals("第一段。第二段。", display)

        val again = acc.onResponseDone("r1", "第一段。第二段。")
        assertEquals("第一段。第二段。", again)
    }

    @Test
    fun `response done without prior text displays full text`() {
        val acc = AssistantTranscriptAccumulator()
        val display = acc.onResponseDone("r1", "完整回答内容")
        assertEquals("完整回答内容", display)
    }

    @Test
    fun `cancel keeps already streamed text and new turn clears it`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "i1", "已说出的部分")
        assertEquals("已说出的部分", acc.onCancel())
        assertEquals("已说出的部分", acc.displayText())

        acc.beginNewTurn()
        assertEquals("", acc.displayText())
        assertFalse(acc.displayText().contains("已说出"))
    }

    @Test
    fun `response done does not swallow a new sentence that matches an interior substring`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "i1", "天气晴朗，适合出行。")
        acc.onDone("r1", "i1", "天气晴朗，适合出行。")

        val display = acc.onResponseDone("r2", "适合出行")
        assertEquals("天气晴朗，适合出行。适合出行", display)
    }

    @Test
    fun `response done does not let a short superset overwrite accumulated text`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "i1", "天气不错")
        acc.onDone("r1", "i1", "天气不错")

        val display = acc.onResponseDone("r2", "今天天气不错呀")
        assertEquals("天气不错今天天气不错呀", display)
    }

    @Test
    fun `duplicate done for same item is ignored`() {
        val acc = AssistantTranscriptAccumulator()
        acc.onDelta("r1", "i1", "同一段")
        acc.onDone("r1", "i1", "同一段")
        val duplicate = acc.onDone("r1", "i1", "同一段")
        assertEquals("同一段", duplicate.displayText)
    }
}
