import com.example.tiksub.SubtitleParser
import java.io.File
fun main() {
    val txt = SubtitleParser.parse(File("sample.txt").readText())
    check(txt.size == 3 && txt[1].startMs == 3000L)
    check(SubtitleParser.limit(txt,0) == 2950L)
    check(SubtitleParser.limit(txt,2) == 5000L)
    val srt = SubtitleParser.parse(File("sample.srt").readText())
    check(srt.size == 2 && SubtitleParser.limit(srt,0) == 2500L)
    check(SubtitleParser.time("00:01:05") == 65000L)
    check(SubtitleParser.time("00:00:05,123") == 5123L)
    val overlap = SubtitleParser.parse("1\n00:00:00,000 --> 00:00:04,000\nMột\n\n2\n00:00:03,000 --> 00:00:05,000\nHai")
    check(SubtitleParser.limit(overlap,0) == 2950L)
    check(runCatching { SubtitleParser.parse("00:00 | A\n00:00 | B") }.isFailure)
    println("Parser tests passed")
}
