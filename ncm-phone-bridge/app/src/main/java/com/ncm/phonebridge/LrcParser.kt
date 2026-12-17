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

    /** 文本只能模糊对上时，允许的最大时间差。 */
    private const val LOOSE_WINDOW_MS = 4000L

    /** 模糊匹配的最低相似度（百分比）。 */
    private const val LOOSE_SIMILARITY = 70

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
     * 把逐字歌词（网易云 YRC 或酷我 LRCX 转成的 LrcLine）挂到 LRC 行上。
     *
     * LRC 的行首是「这一行开始显示」的时间，YRC/KRC 的行首是「第一个字开口」的时间；
     * 同一句两者差 0.1~3 秒很常见（前奏、拖音越长差得越多）。旧做法按 ±N 秒时间窗
     * 匹配，超窗的整行就拿不到逐字，表现是同一首歌有的行逐字、有的行只能整行高亮。
     *
     * 现在改为整首歌词顺序对齐（动态规划）：
     *   1. 去空白后文本完全一致 —— 不管时间差多少都算同一行，时间只用来在重复句里挑最近一次；
     *   2. 文本只差个别字/标点（如「呐」与「吶」）—— 相似度 >= 70% 且时间差 <= 4 秒；
     *   3. 对齐严格保持前后顺序、一行逐字只用一次，副歌重复句不会串行；
     *   4. 空行 / 制作信息等没有逐字的行不占用逐字数据。
     *
     * @param onlyMissing 只给还没有逐字的行补，已有逐字的行保持原样。
     * @return 成功挂上逐字的行数。
     */
    fun attachWords(
        lines: List<LrcLine>,
        wordLines: List<LrcLine>,
        onlyMissing: Boolean = false
    ): Int {
        if (lines.isEmpty() || wordLines.isEmpty()) return 0
        val pool = wordLines
            .filter { !it.words.isNullOrEmpty() && squash(it.text).isNotEmpty() }
            .sortedBy { it.time }
        if (pool.isEmpty()) return 0

        val targets = ArrayList<Int>()
        for (i in lines.indices) {
            if (squash(lines[i].text).isEmpty()) continue
            targets.add(i)
        }
        if (targets.isEmpty()) return 0

        val n = targets.size
        val m = pool.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        // 0 = 跳过 LRC 行，1 = 跳过逐字行，2 = 匹配
        val bt = Array(n + 1) { ByteArray(m + 1) }

        val targetText = Array(n) { squash(lines[targets[it]].text) }
        val targetLoose = Array(n) { loose(lines[targets[it]].text) }
        val poolText = Array(m) { squash(pool[it].text) }
        val poolLoose = Array(m) { loose(pool[it].text) }

        for (i in 1..n) {
            val line = lines[targets[i - 1]]
            val a = targetText[i - 1]
            val la = targetLoose[i - 1]
            for (j in 1..m) {
                var best = dp[i - 1][j]
                var how: Byte = 0
                if (dp[i][j - 1] > best) {
                    best = dp[i][j - 1]
                    how = 1
                }
                val cand = pool[j - 1]
                val dt = kotlin.math.abs(cand.time - line.time)
                var match = 0
                if (a == poolText[j - 1]) {
                    // 文本完全一致：时间只作为重复句的优先级，不设窗口上限
                    match = 100_000 - kotlin.math.min(dt, 90_000L).toInt()
                } else if (dt <= LOOSE_WINDOW_MS) {
                    val sim = similarity(la, poolLoose[j - 1])
                    if (sim >= LOOSE_SIMILARITY) {
                        match = 200 + sim * 10 - (dt / 50).toInt()
                    }
                }
                if (match > 0) {
                    val total = dp[i - 1][j - 1] + match
                    if (total > best) {
                        best = total
                        how = 2
                    }
                }
                dp[i][j] = best
                bt[i][j] = how
            }
        }

        var i = n
        var j = m
        var attached = 0
        while (i > 0 && j > 0) {
            when (bt[i][j].toInt()) {
                2 -> {
                    val line = lines[targets[i - 1]]
                    if (!onlyMissing || line.words.isNullOrEmpty()) {
                        line.words = pool[j - 1].words
                        attached++
                    }
                    i--
                    j--
                }
                1 -> j--
                else -> i--
            }
        }
        return attached
    }

    private val PUNCT = " \u3000,，.。、!！?？:：;；'\"“”‘’()（）[]【】{}<>《》-—–~～·…&/|+".toSet()

    /** 只去掉空白：用来判断两行是不是同一句。 */
    private fun squash(s: String?): String =
        if (s == null) "" else s.filterNot { it.isWhitespace() }

    /** 去掉空白和标点：用来容忍标点/空格写法差异。 */
    private fun loose(s: String?): String =
        if (s == null) "" else s.filterNot { it.isWhitespace() || it in PUNCT }

    private fun similarity(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b) return 100
        val x = a.lowercase()
        val y = b.lowercase()
        val maxLen = maxOf(x.length, y.length)
        if (kotlin.math.abs(x.length - y.length) * 100 > maxLen * 30) return 0
        var prev = IntArray(y.length + 1) { it }
        var cur = IntArray(y.length + 1)
        for (i in 1..x.length) {
            cur[0] = i
            for (j in 1..y.length) {
                val cost = if (x[i - 1] == y[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        val dist = prev[y.length]
        return ((1.0 - dist.toDouble() / maxLen) * 100.0).toInt().coerceIn(0, 100)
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
