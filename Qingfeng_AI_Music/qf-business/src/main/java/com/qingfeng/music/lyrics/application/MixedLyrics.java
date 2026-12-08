package com.qingfeng.music.lyrics.application;

import com.qingfeng.music.common.exception.DomainException;
import java.util.regex.Pattern;

/** Check sung text rather than English section labels or a repeated foreign hook. */
public final class MixedLyrics {
    public static final String ERROR = "LYRICS_MIXED_LANGUAGE_MISMATCH";
    private static final Pattern LABEL = Pattern.compile("\\[[^]\\r\\n]*]");
    private static final Pattern WORD = Pattern.compile("[A-Za-z]+(?:['’][A-Za-z]+)*");
    public static final String INSTRUCTION = """
        【中英混合歌词要求】
        歌词正文必须同时包含有实际意义的中文和英文演唱内容，不能写成纯中文或纯英文。
        未指定段落语言时，以中文推进叙事，用英文写部分副歌或Hook；明确指定段落语言时遵守指定。
        去掉段落标签、去重重复句后，至少有2行各含4个汉字以上的中文歌词，
        以及2行各含3个英文单词以上的英文歌词；两者各覆盖至少20%的有效歌词行。
        同一行可以自然混合两种语言。英文标签、专名或孤立的Love等单词不算英文歌词。
        不逐句附加翻译，不为凑比例破坏原意、用户明确保留的原句或所选段落结构。
        """;
    private MixedLyrics() {}

    public static boolean matches(String lyrics) {
        var lines = lyrics.lines().map(line -> LABEL.matcher(line).replaceAll(""))
            .map(line -> java.text.Normalizer.normalize(line, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}\\s']", " ").replaceAll("\\s+", " ").strip())
            .filter(line -> line.codePoints().anyMatch(Character::isLetter)).distinct().toList();
        int chinese = 0, english = 0;
        for (String line : lines) {
            if (line.codePoints().filter(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN).count() >= 4) chinese++;
            if (WORD.matcher(line).results().count() >= 3) english++;
        }
        int minimum = Math.max(2, (lines.size() + 4) / 5);
        return chinese >= minimum && english >= minimum;
    }

    public static DomainException invalid() {
        return new DomainException(ERROR, "本次中英混合歌词自动纠正后仍未达标，未交付歌词；本次扣除的积分会退回，请重新编写。");
    }
}
