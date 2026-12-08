package com.qingfeng.music.lyrics.application;

import com.qingfeng.music.work.api.WorkApi;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

@FunctionalInterface
public interface PhotoLyricsWriter {
    LyricsStructure DEFAULT_STRUCTURE = new LyricsStructure("ABCD", false);
    String TITLE_INSTRUCTION = """
        歌曲 title 必须根据照片中可见的意象、氛围与歌词主题，自由构思一个简短、有辨识度的新歌名。
        每次创作可选择不同的画面细节或表达角度，不使用固定模板，也不在标题后加随机数字。
        不得使用「照片生成」「照片创作」「照片写歌」「歌曲标题」或 Photo creation 等功能占位名。
        标题使用所选歌词语言，不凭照片猜测人物身份或具体地点。
        """;

    LyricsWriter.Draft write(WorkApi.Work work, String language, List<byte[]> jpegs, LyricsWriter.Direction direction,
                             LyricsStructure structure);

    default LyricsWriter.Draft write(WorkApi.Work work, String language, List<byte[]> jpegs, LyricsWriter.Direction direction) {
        return write(work, language, jpegs, direction, DEFAULT_STRUCTURE);
    }

    default LyricsWriter.Draft writeValidated(WorkApi.Work work, String language, List<byte[]> jpegs,
                                             LyricsWriter.Direction direction, LyricsStructure structure,
                                             BiFunction<PhotoLyricsWriter, LyricsWriter.Draft, LyricsWriter.Draft> validate) {
        return validate.apply(this, write(work, language, jpegs, direction, structure));
    }

    default Map<Integer, String> repairSections(LyricsWriter.SectionRepair request) {
        throw LyricsStructure.mismatch();
    }
    default String correctMixedLanguage(LyricsWriter.SectionRepair request) { throw MixedLyrics.invalid(); }
}
