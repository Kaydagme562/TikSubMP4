package com.example.tiksub

data class Cue(val startMs: Long, val endMs: Long?, val text: String)

object SubtitleParser {
    private val stamp = Regex("(?:\\d{1,4}:)?\\d{1,4}:\\d{2}(?:[,.]\\d{1,3})?")
    private val range = Regex("^\\s*(${stamp.pattern})\\s*-->\\s*(${stamp.pattern})(?:\\s+.*)?$")
    fun time(value: String): Long {
        require(stamp.matches(value)) { "Mốc thời gian không hợp lệ: $value" }
        val pieces = value.replace(',', '.').split(':')
        val seconds = pieces.last().split('.')
        val s = seconds[0].toLong()
        val m = pieces[pieces.size - 2].toLong()
        val h = if (pieces.size == 3) pieces[0].toLong() else 0L
        require(s < 60 && (pieces.size == 2 || m < 60)) { "Mốc thời gian không hợp lệ: $value" }
        val ms = seconds.getOrNull(1)?.padEnd(3, '0')?.toLong() ?: 0L
        return ((h * 60 + m) * 60 + s) * 1000 + ms
    }
    fun parse(raw: String): List<Cue> {
        val lines = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').lines()
        val cues = mutableListOf<Cue>()
        if (lines.any { it.contains("-->") }) {
            var i = 0
            while (i < lines.size) {
                if (lines[i].isBlank()) { i++; continue }
                if (lines[i].trim().matches(Regex("\\d+"))) i++
                require(i < lines.size) { "SRT thiếu timestamp" }
                val match = range.matchEntire(lines[i]) ?: error("SRT lỗi tại dòng ${i + 1}: ${lines[i]}")
                val start = time(match.groupValues[1]); val end = time(match.groupValues[2]); i++
                val body = mutableListOf<String>()
                while (i < lines.size && lines[i].isNotBlank()) {
                    if (range.matches(lines[i]) || (lines[i].trim().matches(Regex("\\d+")) && i + 1 < lines.size && range.matches(lines[i+1]))) break
                    body.add(lines[i++].trim())
                }
                val text = body.joinToString(" ").replace(Regex("</?(?:i|b|u|font)(?:\\s+[^>]*)?>", RegexOption.IGNORE_CASE), "").trim()
                require(end > start && text.isNotBlank()) { "SRT có câu rỗng hoặc thời lượng không hợp lệ tại $start ms" }
                cues.add(Cue(start, end, text))
            }
        } else {
            lines.forEachIndexed { index, line ->
                if (line.isNotBlank()) {
                    val parts = line.split('|', limit = 2)
                    require(parts.size == 2 && parts[1].isNotBlank()) { "TXT lỗi tại dòng ${index+1}" }
                    cues.add(Cue(time(parts[0].trim()), null, parts[1].trim()))
                }
            }
        }
        require(cues.isNotEmpty()) { "Không có phụ đề" }
        val sorted = cues.sortedBy { it.startMs }
        require(sorted.zipWithNext().all { (a,b) -> b.startMs - a.startMs > 50 }) { "Có mốc trùng hoặc cách nhau không quá 50ms" }
        require(sorted.all { it.startMs <= 7_200_000 && (it.endMs ?: it.startMs) <= 7_200_000 }) { "Giới hạn video 2 giờ" }
        return sorted
    }
    fun limit(cues: List<Cue>, index: Int): Long {
        val c = cues[index]
        val next = cues.getOrNull(index + 1)?.startMs
        val own = c.endMs?.minus(c.startMs) ?: (next?.minus(c.startMs) ?: 5000L)
        return minOf(own, next?.minus(c.startMs)?.minus(50L) ?: own)
    }
}
