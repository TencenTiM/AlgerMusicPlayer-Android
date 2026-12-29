package com.algermusic.player.data.lyric

import com.algermusic.player.model.LyricLine
import com.algermusic.player.model.ParsedLyric

/**
 * 歌词净化器：
 * 智能过滤歌词开头/结尾的「作词 / 作曲 / 编曲 / 混音 / 制作人 / 版权 / 平台推广」等非演唱信息行，
 * 保留纯正演唱歌词；带安全阈值保护，避免误伤短歌词或纯提示曲目。
 */
object LyricCreditFilter {

    private val CREDIT_LABEL_REGEX = Regex(
        """^\s*(?:作词|作詞|词|詞|作曲|曲|编曲|編曲|制作人|製作人|执行制作人|监制|監製|出品|出品人|出品方|发行|發行|联合出品|版权|版權|词曲|詞曲|混音|混音师|混音師|母带|母帶|母带处理|母带工程师|录音|錄音|录音师|录音室|录音棚|和声|和聲|和声编写|伴唱|配唱制作人|吉他|木吉他|电吉他|贝斯|貝斯|鼓|架子鼓|弦乐|弦樂|弦乐编写|钢琴|鋼琴|键盘|鍵盤|合成器|统筹|統籌|企划|企劃|宣传|宣傳|推广|推廣|营销|封面设计|视觉设计|文案|人声编辑|音频编辑|音乐总监|项目统筹|艺人统筹|OP|SP|OP/SP|Lyricist|Lyrics\s*by|Composer|Music\s*by|Arranger|Arranged\s*by|Producer|Produced\s*by|Written\s*by|Mixing|Mixed\s*by|Mastering|Mastered\s*by|Recording|Recorded\s*by|Studio|Vocal|Backing\s*Vocals|Guitar|Bass|Drums|Piano|Keyboard|Strings|Copyright)\s*[:：\-—/]\s*.+$""",
        RegexOption.IGNORE_CASE
    )

    private val STANDALONE_CREDIT_REGEX = Regex(
        """^\s*(?:Written\s+by|Produced\s+by|Composed\s+by|Arranged\s+by|Lyrics\s+by|Music\s+by|Mixed\s+by|Mastered\s+by|Recorded\s+by|Vocal\s+Producer)\b.*$""",
        RegexOption.IGNORE_CASE
    )

    private val WATERMARK_AD_REGEX = Regex(
        """(?:未经著作权人许可|未经许可[,，]?不得翻唱|本歌词由|歌词由.{0,16}提供|QQ音乐|网易云音乐|酷狗音乐|酷我音乐|咪咕音乐|汽水音乐|LRC\s*by|www\.[a-z0-9\-]+\.[a-z]{2,}|https?://|关注公众号|加QQ群|版权所有.{0,12}违者必究)""",
        RegexOption.IGNORE_CASE
    )

    private val TITLE_ARTIST_HEADER_REGEX = Regex("""^[^\-—]{1,40}\s*[-—]\s*[^\-—]{1,40}$""")

    fun isCreditOrNoiseLine(
        text: String,
        lineIndex: Int,
        totalLines: Int,
        startTimeMs: Double
    ): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (WATERMARK_AD_REGEX.containsMatchIn(clean)) return true
        if (CREDIT_LABEL_REGEX.matches(clean)) return true
        if (STANDALONE_CREDIT_REGEX.matches(clean)) return true

        // 仅在前 3 行且时间 < 12s 时过滤形如「歌名 - 歌手」的元信息标题行
        if (lineIndex <= 2 && startTimeMs <= 12_000.0 && TITLE_ARTIST_HEADER_REGEX.matches(clean)) {
            return true
        }
        // 结尾最后 2 行的版权/制作尾部声明（例如 "（版权所有）"、"© 2024 ..."）
        if (totalLines >= 6 && lineIndex >= totalLines - 2) {
            if (clean.startsWith("©") || clean.startsWith("℗") || clean.startsWith("(P)") || clean.startsWith("(C)")) {
                return true
            }
        }
        return false
    }

    fun filterLines(lines: List<LyricLine>): List<LyricLine> {
        if (lines.size <= 2) return lines
        val filtered = lines.filterIndexed { idx, line ->
            !isCreditOrNoiseLine(line.text, idx, lines.size, line.startTimeMs)
        }
        // 安全保护：若过滤后仅剩不足 2 行，保留原文防止空屏
        if (filtered.size < 2) return lines
        if (filtered.size == lines.size) return lines
        return filtered.mapIndexed { newIdx, line ->
            if (line.index == newIdx) line else line.copy(index = newIdx)
        }
    }

    fun applyIfEnabled(parsed: ParsedLyric, enabled: Boolean): ParsedLyric {
        if (!enabled || parsed.lines.size <= 2) return parsed
        val cleaned = filterLines(parsed.lines)
        return if (cleaned.size == parsed.lines.size) parsed else parsed.copy(lines = cleaned)
    }
}
