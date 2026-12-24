package com.xisha.guojing.speech

import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SpeechState { Idle, Speaking, Unavailable }

private val idleSpeech = MutableStateFlow(SpeechState.Idle).asStateFlow()

interface SpeechPort {
    val state: StateFlow<SpeechState> get() = idleSpeech
    fun setRangeListener(listener: (Int, Int) -> Unit) {}
    fun speak(text: String)
    fun stop()
    fun close()
}

/** Higher values prefer mainland Mandarin. An absent rank excludes the voice entirely. */
internal fun offlineChineseRank(locale: Locale, network: Boolean, installed: Boolean): Int? {
    if (network || !installed || (locale.language != "zh" && locale.language != "cmn")) return null
    return when {
        locale.country == "CN" -> 4
        locale.language == "cmn" || locale.country == "SG" || locale.script == "Hans" -> 3
        locale.country == "HK" || locale.country == "MO" -> 1
        else -> 2
    }
}

data class SpeechSegment(val start: Int, val end: Int)

/** Small natural phrases keep the active phrase visible even without range callbacks. */
fun speechSegments(text: String): List<SpeechSegment> {
    val result = mutableListOf<SpeechSegment>()
    var start = 0
    var cursor = 0
    var count = 0
    while (cursor < text.length) {
        val codePoint = text.codePointAt(cursor)
        cursor += Character.charCount(codePoint)
        count++
        if (count >= 14 || codePoint.toChar() in "，。；！？、\n") {
            result += SpeechSegment(start, cursor)
            start = cursor
            count = 0
        }
    }
    if (start < text.length) result += SpeechSegment(start, text.length)
    return result
}

/** All engine callbacks are delivered on the main thread. Only the latest request owns ranges. */
internal class SpeechPlayback(
    private val enqueue: (text: String, id: String, flush: Boolean) -> Boolean,
    private val halt: () -> Unit,
) : SpeechPort {
    private enum class Engine { Initializing, Ready, Missing, Closed }

    private val mutableState = MutableStateFlow(SpeechState.Idle)
    override val state = mutableState.asStateFlow()
    private var engine = Engine.Initializing
    private var pending: String? = null
    private var generation = 0L
    private val ranges = mutableMapOf<String, SpeechSegment>()
    private var listener: (Int, Int) -> Unit = { _, _ -> }

    fun initialized(available: Boolean) {
        if (engine != Engine.Initializing) return
        val waiting = pending
        pending = null
        engine = if (available) Engine.Ready else Engine.Missing
        if (!available) mutableState.value = SpeechState.Unavailable
        else if (waiting != null) queue(waiting)
    }

    override fun setRangeListener(listener: (Int, Int) -> Unit) { this.listener = listener }

    override fun speak(text: String) {
        if (engine == Engine.Closed) return
        clearQueue()
        listener(0, 0)
        if (engine == Engine.Missing) return
        if (text.isBlank()) {
            mutableState.value = SpeechState.Idle
            return
        }
        mutableState.value = SpeechState.Speaking
        if (engine == Engine.Initializing) pending = text else queue(text)
    }

    private fun queue(text: String) {
        generation++
        for ((index, segment) in speechSegments(text).withIndex()) {
            val id = "$generation:$index"
            ranges[id] = segment
            if (!enqueue(text.substring(segment.start, segment.end), id, index == 0)) {
                failed(id)
                return
            }
        }
    }

    fun range(id: String, start: Int = 0, end: Int? = null) {
        val segment = ranges[id] ?: return
        val length = segment.end - segment.start
        val from = start.coerceIn(0, length)
        val to = (end ?: length).coerceIn(from, length)
        listener(segment.start + from, segment.start + to)
    }

    fun finished(id: String) {
        if (ranges.remove(id) != null && ranges.isEmpty()) mutableState.value = SpeechState.Idle
    }

    fun failed(id: String) {
        if (id !in ranges) return
        clearQueue()
        mutableState.value = SpeechState.Unavailable
    }

    fun interrupted(id: String) {
        if (id in ranges) stop()
    }

    private fun clearQueue() {
        pending = null
        if (ranges.isEmpty()) return
        ranges.clear()
        halt()
    }

    override fun stop() {
        clearQueue()
        if (engine != Engine.Missing) mutableState.value = SpeechState.Idle
    }

    override fun close() {
        engine = Engine.Closed
        stop()
        listener = { _, _ -> }
    }
}
