package com.ncm.phonebridge

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater
import kotlin.math.abs

/**
 * 酷我音乐歌词源。
 *
 * 用于两种情况：
 *   1. 网易云完全没有歌词（或只有制作人信息）时，作为第二歌词源；
 *   2. 网易云只有行级歌词时，用酷我的逐字歌词补全逐字时间轴。
 *
 * 酷我客户端歌词接口返回加密的 LRCX（逐字）数据：
 *   - 参数用 "yeelion" 循环异或后 Base64 编码；
 *   - 响应是 "tp=content\r\n\r\n" 前缀 + zlib 数据；
 *   - 解压后是 Base64，再与 "yeelion" 异或得到 GB18030 的 LRCX 文本。
 * 格式：[kuwo:127] ... [mm:ss.mmm]<a,b>字< a,b>字...
 * 词开始时间 = abs((a + b) / (o1 * 2))，时长 = abs((a - b) / (o2 * 2))，
 * o1 / o2 来自 [kuwo:xxx]（按八进制解析后取十位和个位）。
 */
object KuwoApi {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/69.0.3497.100 Safari/537.36"
    private val XOR_KEY = "yeelion".toByteArray(Charsets.US_ASCII)
    private val GB18030: Charset = Charset.forName("GB18030")

    data class Song(
        val rid: Long,
        val name: String,
        val artist: String,
        val album: String,
        val durationMs: Long
    )

    private val resolveCache = ConcurrentHashMap<String, List<LrcLine>>()
    private val lyricCache = ConcurrentHashMap<Long, List<LrcLine>>()

    private val kuwoTag = Regex("\\[kuwo:(\\d+)]")
    private val lineRegex = Regex("^\\[(\\d{1,3}):(\\d{1,2})[.:](\\d{1,3})](.*)$")
    private val wordRegex = Regex("<(-?\\d+),(-?\\d+)>([^<]*)")
    private val tagRegex = Regex("<[^>]*>")

    fun search(query: String, limit: Int = 10): List<Song> {
        if (query.isBlank()) return emptyList()
        val q = URLEncoder.encode(query, "UTF-8")
        val url = "https://search.kuwo.cn/r.s?client=kt&all=$q&pn=0&rn=$limit&uid=0" +
            "&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music" +
            "&cluster=0&strategy=2012&encoding=utf8&rformat=json&mobi=1&issubtitle=1"
        val bytes = httpGet(url, 5000, "https://m.kuwo.cn/") ?: return emptyList()
        return try {
            val body = String(bytes, Charsets.UTF_8)
            val arr = JSONObject(body).optJSONArray("abslist") ?: return emptyList()
            val out = ArrayList<Song>()
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val rid = Regex("\\d+").find(s.optString("MUSICRID", ""))?.value?.toLongOrNull() ?: continue
                val name = clean(s.optString("SONGNAME", "").ifBlank { s.optString("NAME", "") })
                if (name.isBlank()) continue
                val durSec = s.optString("DURATION", "").toDoubleOrNull()
                    ?: s.optDouble("DURATION", 0.0)
                out.add(
                    Song(
                        rid = rid,
                        name = name,
                        artist = clean(s.optString("ARTIST", "")),
                        album = clean(s.optString("ALBUM", "")),
                        durationMs = if (durSec > 0) (durSec * 1000).toLong() else 0L
                    )
                )
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 按歌名 / 歌手 / 时长在酷我找歌并取歌词（带逐字）。找不到或匹配不上返回空列表。
     */
    fun resolve(
        title: String,
        artist: String,
        album: String,
        durationMs: Long
    ): MutableList<LrcLine> {
        if (title.isBlank()) return ArrayList()
        val key = "$title|$artist|${durationMs / 1000}"
        resolveCache[key]?.let { return if (it.isEmpty()) ArrayList() else ArrayList(it) }

        val queries = LinkedHashSet<String>()
        queries.add(listOf(title, artist).filter { it.isNotBlank() }.joinToString(" "))
        if (album.isNotBlank()) {
            queries.add(listOf(title, album).filter { it.isNotBlank() }.joinToString(" "))
        }
        queries.add(title)

        val candidates = ArrayList<Song>()
        val seen = HashSet<Long>()
        for (q in queries) {
            for (s in search(q, 10)) {
                if (!seen.add(s.rid)) continue
                if (!NeteaseApi.acceptable(
                        s.name, s.artist, s.durationMs, title, artist, durationMs
                    )
                ) continue
                candidates.add(s)
            }
            if (candidates.isNotEmpty()) {
                val strong = candidates.any { s ->
                    NeteaseApi.similarity(s.name, title) >= 95 &&
                        (artist.isBlank() || NeteaseApi.similarity(s.artist, artist) >= 60) &&
                        (durationMs <= 0 || s.durationMs <= 0 || abs(s.durationMs - durationMs) <= 5000)
                }
                if (strong) break
            }
        }

        val sorted = candidates.sortedByDescending { score(it, title, artist, durationMs) }
        for (s in sorted.take(2)) {
            val lines = fetchLyrics(s.rid)
            if (lines.isNotEmpty()) {
                if (resolveCache.size > 40) resolveCache.clear()
                resolveCache[key] = lines
                return ArrayList(lines)
            }
        }
        if (resolveCache.size > 40) resolveCache.clear()
        resolveCache[key] = emptyList()
        return ArrayList()
    }

    private fun score(s: Song, title: String, artist: String, durationMs: Long): Int {
        var score = NeteaseApi.similarity(s.name, title) * 2
        if (artist.isNotBlank()) {
            val a = NeteaseApi.similarity(s.artist, artist)
            score += a
            if (a >= 60) score += 40
        }
        if (durationMs > 0 && s.durationMs > 0) {
            val diff = abs(s.durationMs - durationMs)
            if (diff <= 3000) score += 50 else if (diff <= 8000) score += 15
        }
        return score
    }

    private fun fetchLyrics(rid: Long): MutableList<LrcLine> {
        lyricCache[rid]?.let { return if (it.isEmpty()) ArrayList() else ArrayList(it) }
        val lines = fetchLyricsRemote(rid)
        if (lyricCache.size > 60) lyricCache.clear()
        lyricCache[rid] = lines
        return lines
    }

    private fun fetchLyricsRemote(rid: Long): MutableList<LrcLine> {
        val params = "user=12345,web,web,web&requester=localhost&req=1&rid=MUSIC_$rid&lrcx=1"
        val raw = params.toByteArray(Charsets.UTF_8)
        val xored = ByteArray(raw.size) { i ->
            (raw[i].toInt() xor XOR_KEY[i % XOR_KEY.size].toInt()).toByte()
        }
        val query = Base64.encodeToString(xored, Base64.NO_WRAP)
        val url = "https://newlyric.kuwo.cn/newlyric.lrc?$query"
        val resp = httpGet(url, 6000, "https://www.kuwo.cn/") ?: return ArrayList()
        if (!startsWith(resp, "tp=content")) return ArrayList()
        val sep = indexOf(resp, "\r\n\r\n".toByteArray(Charsets.US_ASCII))
        if (sep < 0) return ArrayList()
        val body = resp.copyOfRange(sep + 4, resp.size)
        val inflated = inflate(body) ?: return ArrayList()
        val text = try {
            val ascii = String(inflated, Charsets.US_ASCII).trim()
            if (ascii.startsWith("[")) {
                String(inflated, GB18030)
            } else {
                val decoded = Base64.decode(ascii, Base64.DEFAULT)
                val plain = ByteArray(decoded.size) { i ->
                    (decoded[i].toInt() xor XOR_KEY[i % XOR_KEY.size].toInt()).toByte()
                }
                String(plain, GB18030)
            }
        } catch (e: Exception) {
            return ArrayList()
        }
        return parseLrcx(text)
    }

    private fun parseLrcx(text: String): MutableList<LrcLine> {
        val out = ArrayList<LrcLine>()
        val tag = kuwoTag.find(text)?.groupValues?.get(1)
        val kv = tag?.toIntOrNull(8) ?: 0
        var o1 = kv / 10
        var o2 = kv % 10
        if (o1 <= 0 || o2 <= 0) {
            o1 = 1
            o2 = 1
        }

        for (rawLine in text.split('\n')) {
            val line = rawLine.trim('\r', ' ', '\t')
            if (line.isEmpty()) continue
            val m = lineRegex.find(line) ?: continue
            val min = m.groupValues[1].toLongOrNull() ?: 0L
            val sec = m.groupValues[2].toLongOrNull() ?: 0L
            val frac = m.groupValues[3]
            val ms = when (frac.length) {
                1 -> frac.toLong() * 100
                2 -> frac.toLong() * 10
                else -> frac.take(3).padEnd(3, '0').toLongOrNull() ?: 0L
            }
            val lineTime = min * 60000 + sec * 1000 + ms
            val content = m.groupValues[4].trim('\r', ' ')
            if (content.isEmpty()) continue

            // 酷我用 <0,0> 开头的相邻行表示上一句的翻译
            if (content.startsWith("<0,0>")) {
                val tr = content.replace(tagRegex, "").trim()
                val last = out.lastOrNull()
                if (tr.isNotEmpty() && last != null) last.trans = tr
                continue
            }

            val words = ArrayList<LrcWord>()
            val sb = StringBuilder()
            for (wm in wordRegex.findAll(content)) {
                val a = wm.groupValues[1].toLongOrNull() ?: continue
                val b = wm.groupValues[2].toLongOrNull() ?: continue
                val tx = wm.groupValues[3]
                if (tx.isEmpty()) continue
                val startOff = abs((a + b).toDouble() / (o1 * 2.0)).toLong()
                val dur = abs((a - b).toDouble() / (o2 * 2.0)).toLong()
                words.add(LrcWord(lineTime + startOff, dur, tx))
                sb.append(tx)
            }
            if (words.isNotEmpty()) {
                val txt = sb.toString().trim()
                if (txt.isEmpty()) continue
                out.add(LrcLine(lineTime, txt, null, words))
            } else {
                val txt = content.replace(tagRegex, "").trim()
                if (txt.isEmpty()) continue
                out.add(LrcLine(lineTime, txt))
            }
        }
        out.sortBy { it.time }
        return out
    }

    private fun clean(s: String): String = s
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace('\u00a0', ' ')
        .trim()

    private fun httpGet(
        url: String,
        timeoutMs: Int = 7000,
        referer: String = "https://m.kuwo.cn/"
    ): ByteArray? {
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "GET"
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Referer", referer)
            val code = c.responseCode
            if (code !in 200..299) {
                c.disconnect()
                return null
            }
            val out = ByteArrayOutputStream()
            c.inputStream.use { it.copyTo(out) }
            c.disconnect()
            out.toByteArray()
        } catch (e: Exception) {
            null
        }
    }

    private fun inflate(data: ByteArray): ByteArray? {
        val inf = Inflater()
        return try {
            inf.setInput(data)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n > 0) {
                    out.write(buf, 0, n)
                } else if (inf.needsInput() || inf.needsDictionary()) {
                    break
                }
            }
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) null else bytes
        } catch (e: Exception) {
            null
        } finally {
            inf.end()
        }
    }

    private fun startsWith(data: ByteArray, prefix: String): Boolean {
        val p = prefix.toByteArray(Charsets.US_ASCII)
        if (data.size < p.size) return false
        for (i in p.indices) if (data[i] != p[i]) return false
        return true
    }

    private fun indexOf(data: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || data.size < needle.size) return -1
        var i = 0
        val last = data.size - needle.size
        outer@ while (i <= last) {
            for (j in needle.indices) {
                if (data[i + j] != needle[j]) {
                    i++
                    continue@outer
                }
            }
            return i
        }
        return -1
    }
}
