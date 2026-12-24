package com.xisha.guojing.speech

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechPlaybackTest {
    private data class Request(val text: String, val id: String, val flush: Boolean)

    private val queued = mutableListOf<Request>()
    private val ranges = mutableListOf<Pair<Int, Int>>()
    private var stops = 0
    private var rejectAt = 0
    private val speech = SpeechPlayback(
        enqueue = { text, id, flush ->
            queued += Request(text, id, flush)
            queued.size != rejectAt
        },
        halt = { stops++ },
    ).apply {
        setRangeListener { start, end -> ranges += start to end }
    }

    @Test
    fun only_installed_offline_chinese_voices_qualify_and_mandarin_is_preferred() {
        fun rank(tag: String, network: Boolean = false, installed: Boolean = true) =
            offlineChineseRank(Locale.forLanguageTag(tag), network, installed)

        assertNull(rank("en-US"))
        assertNull(rank("zh-CN", network = true))
        assertNull(rank("zh-Hans", installed = false))
        assertTrue(requireNotNull(rank("zh-CN")) > requireNotNull(rank("zh-HK")))
        assertTrue(requireNotNull(rank("cmn-CN")) > requireNotNull(rank("zh-TW")))
    }

    @Test
    fun newest_pending_request_is_spoken_in_full_and_only_finishes_after_last_segment() {
        assertEquals(SpeechState.Idle, speech.state.value)
        speech.speak("旧指引")
        speech.speak("点这里，再返回。")
        assertEquals(SpeechState.Speaking, speech.state.value)
        assertTrue(queued.isEmpty())
        speech.initialized(true)
        assertEquals(listOf("点这里，", "再返回。"), queued.map { it.text })
        assertEquals(listOf(true, false), queued.map { it.flush })
        speech.range(queued.first().id)
        assertEquals(0 to 4, ranges.last())
        speech.finished(queued.first().id)
        assertEquals(SpeechState.Speaking, speech.state.value)
        speech.range(queued.last().id, 1, 3)
        assertEquals(5 to 7, ranges.last())
        speech.finished(queued.last().id)
        assertEquals(SpeechState.Idle, speech.state.value)
    }

    @Test
    fun initialization_failure_discards_pending_text_and_stays_unavailable() {
        speech.speak("不要播出")
        speech.initialized(false)
        speech.stop()
        speech.speak("没有离线语音")
        assertTrue(queued.isEmpty())
        assertEquals(SpeechState.Unavailable, speech.state.value)
    }

    @Test
    fun stop_during_initialization_and_close_prevent_late_playback() {
        speech.speak("等待中")
        speech.stop()
        speech.initialized(true)
        assertTrue(queued.isEmpty())
        assertEquals(SpeechState.Idle, speech.state.value)
        speech.speak("新提示")
        speech.close()
        speech.failed(queued.single().id)
        speech.speak("已经关闭")
        assertEquals(1, queued.size)
        assertEquals(1, stops)
        assertEquals(SpeechState.Idle, speech.state.value)
    }

    @Test
    fun queue_rejection_or_engine_error_stops_remaining_phrases_and_allows_replay() {
        speech.initialized(true)
        rejectAt = 2
        speech.speak("第一句。第二句。第三句。")
        assertEquals(2, queued.size)
        assertEquals(1, stops)
        assertEquals(SpeechState.Unavailable, speech.state.value)
        speech.finished(queued.first().id)
        assertEquals(SpeechState.Unavailable, speech.state.value)
        speech.speak("再试一次。")
        assertEquals(SpeechState.Speaking, speech.state.value)
        speech.failed(queued.last().id)
        assertEquals(2, stops)
        assertEquals(SpeechState.Unavailable, speech.state.value)
    }

    @Test
    fun stale_callbacks_cannot_scroll_or_interrupt_new_speech() {
        speech.initialized(true)
        speech.speak("旧内容")
        val old = queued.single().id
        speech.speak("新内容")
        speech.range(old)
        speech.failed(old)
        speech.interrupted(old)
        speech.finished(old)
        assertEquals(0 to 0, ranges.last())
        assertEquals(SpeechState.Speaking, speech.state.value)
        speech.interrupted(queued.last().id)
        assertEquals(SpeechState.Idle, speech.state.value)
        assertEquals(2, stops)
    }
}
