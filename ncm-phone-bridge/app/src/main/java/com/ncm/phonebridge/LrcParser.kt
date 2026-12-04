package com.ncm.phonebridge

import org.json.JSONArray
import org.json.JSONObject

data class LrcWord(val time: Long, val duration: Long, val text: String)

data class LrcLine(
    val time: Long,
    var text: String,
    var trans: String? = null,
    var words: List<LrcWord>? = null
)

object LrcParser {
    private val timeTag = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")
    private val offsetTag = Regex("\\[offset:([+-]?\\d+)]", RegexOption.IGNORE_CASE)
    private val yrcHead = Regex("^\\[(\\d+),(\\d+)]")
    private val yrcWord = Regex("\\((\\d+),(\\d+),\\d+\\)([^()]*)")

    /** 文本一致时允许的时间偏移：LRC 显示早于 YRC 开口是常态。 */
    private const val MATCH_EARLY_MS = 1200L
    private const val MATCH_LATE_MS = 2000L

    /** 文本只能模糊对上时，要求两边几乎同时。 */
    private const val NEAR_MS = 400L

    fun parse(lrc: String?, offsetMs: Long = 0L): MutableList<LrcLine> {
        val out = ArrayList<LrcLine>()
        if (lrc.isNullOrBlank()) return out
        var extra = 0L
        offsetTag.find(lrc)?.let { extra = it.groupValues[1].toLongOrNull() ?: 0L }
        for (raw in lrc.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val times = ArrayList<Long>()
            for (m in timeTag.findAll(line)) {
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                val frac = m.groupValues[3]
                var ms = 0L
                if (frac.isNotEmpty()) {
                    ms = when {
                        frac.length == 1 -> frac.toLong() * 100
                        frac.length == 2 -> frac.toLong() * 10
                        else -> frac.substring(0, 3).toLong()
                    }
                }
                times.add(min * 60000 + sec * 1000 + ms)
            }
            if (times.isEmpty()) continue
            val text = line.replace(timeTag, "").trim()
            for (t in times) out.add(LrcLine(t + offsetMs + extra, text))
        }
        out.sortBy { it.time }
        return out
    }

    /**
     * 解析网易云逐字歌词（YRC）。
     * 行格式：[lineStart,lineDuration](wordStart,wordDuration,flag)词(…)
     * 词时间既可能是相对行首的偏移，也可能是绝对毫秒，按行首做一次判定。
     */
    fun parseYrc(yrc: String?, offsetMs: Long = 0L): MutableList<LrcLine> {
        val out = ArrayList<LrcLine>()
        if (yrc.isNullOrBlank()) return out
        for (raw in yrc.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val head = yrcHead.find(line) ?: continue
            val lineStart = (head.groupValues[1].toLongOrNull() ?: 0L) + offsetMs
            val rest = line.substring(head.range.last + 1)
            val words = ArrayList<LrcWord>()
            for (m in yrcWord.findAll(rest)) {
                val rawStart = m.groupValues[1].toLongOrNull() ?: continue
                val dur = m.groupValues[2].toLongOrNull() ?: 0L
                val wordText = m.groupValues[3]
                if (wordText.isEmpty()) continue
                val start = if (rawStart < (head.groupValues[1].toLongOrNull() ?: 0L)) {
                    lineStart + rawStart
                } else {
                    rawStart + offsetMs
                }
                words.add(LrcWord(start, dur, wordText))
            }
            if (words.isEmpty()) continue
            out.add(LrcLine(lineStart, words.joinToString("") { it.text }, null, words))
        }
        out.sortBy { it.time }
        return out
    }

    /**
     * 把 YRC 的逐字时间挂到 LRC 的行上。
     *
     * 两边的「行首」含义不一样：LRC 的行首是这一行**开始显示**的时间，YRC 的行首是
     * 第一个字**开口**的时间。同一个句子，两者差 100~500ms 很常见，句子前面有拖音
     * 或伴奏时能差到 1~2 秒。所以不能只按时间 ±N 毫秒去对，会大面积漏挂、逐字忽有忽无。
     *
     * 这里的做法是「文本优先、时间兜底」：
     *   1. 去掉空白后文本完全一致 —— 视为同一行，时间窗放到 -1.2s ~ +2s；
     *   2. 文本对不上时，只在 ±400ms 内、且去掉标点后互为包含的行上挂；
     *   3. 一行 YRC 只能被用一次，避免副歌重复句把同一份逐字反复挂到多行上。
     *
     * 另外，空行（伴奏间隔）不参与匹配 —— 它一旦参与，就会抢走下一行真正歌词的逐字数据。
     */
    fun attachWords(lines: List<LrcLine>, yrcLines: List<LrcLine>) {
        if (lines.isEmpty() || yrcLines.isEmpty()) return
        val pool = yrcLines.filter { !it.words.isNullOrEmpty() }.sortedBy { it.time }
        if (pool.isEmpty()) return
        val times = LongArray(pool.size) { pool[it].time }
        val used = BooleanArray(pool.size)

        for (line in lines) {
            val key = squash(line.text)
            if (key.isEmpty()) continue
            var i = lowerBound(times, line.time - MATCH_EARLY_MS)
            var best = -1
            var bestScore = Long.MIN_VALUE
            while (i < pool.size && pool[i].time <= line.time + MATCH_LATE_MS) {
                if (!used[i]) {
                    val dt = pool[i].time - line.time
                    val exact = squash(pool[i].text) == key
                    val loose = !exact && kotlin.math.abs(dt) <= NEAR_MS &&
                        looseMatch(loose(pool[i].text), loose(line.text))
                    if (exact || loose) {
                        val score = (if (exact) 1_000_000L else 0L) - kotlin.math.abs(dt)
                        if (score > bestScore) {
                            bestScore = score
                            best = i
                        }
                    }
                }
                i++
            }
            if (best >= 0) {
                line.words = pool[best].words
                used[best] = true
            }
        }
    }

    private fun lowerBound(times: LongArray, value: Long): Int {
        var lo = 0
        var hi = times.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (times[mid] < value) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private val PUNCT = " \u3000,，.。、!！?？:：;；'\"“”‘’()（）[]【】{}<>《》-—–~～·…&/|+".toSet()

    /** 只去掉空白：用来判断两行是不是同一句。 */
    private fun squash(s: String?): String =
        if (s == null) "" else s.filterNot { it.isWhitespace() }

    /** 去掉空白和标点：用来容忍标点/空格写法差异。 */
    private fun loose(s: String?): String =
        if (s == null) "" else s.filterNot { it.isWhitespace() || it in PUNCT }

    private fun looseMatch(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val short = if (a.length <= b.length) a else b
        val long = if (a.length <= b.length) b else a
        if (!long.contains(short)) return false
        return long.startsWith(short) || short.length * 100 / long.length >= 55
    }

    fun mergeTranslation(main: List<LrcLine>, trans: List<LrcLine>, tolerance: Long = 60L) {
        if (main.isEmpty() || trans.isEmpty()) return
        val pool = trans.sortedBy { it.time }
        var cursor = 0
        for (line in main) {
            while (cursor < pool.size && pool[cursor].time < line.time - tolerance) cursor++
            if (cursor < pool.size && kotlin.math.abs(pool[cursor].time - line.time) <= tolerance) {
                if (pool[cursor].text.isNotBlank()) line.trans = pool[cursor].text
            }
        }
    }

    fun toJson(lines: List<LrcLine>): JSONArray {
        val arr = JSONArray()
        for (l in lines) {
            val o = JSONObject()
            o.put("t", l.time)
            o.put("x", l.text)
            if (!l.trans.isNullOrBlank()) o.put("r", l.trans)
            l.words?.let { ws ->
                if (ws.isNotEmpty()) {
                    val wa = JSONArray()
                    for (w in ws) {
                        wa.put(JSONObject().put("t", w.time).put("d", w.duration).put("x", w.text))
                    }
                    o.put("w", wa)
                }
            }
            arr.put(o)
        }
        return arr
    }
}
