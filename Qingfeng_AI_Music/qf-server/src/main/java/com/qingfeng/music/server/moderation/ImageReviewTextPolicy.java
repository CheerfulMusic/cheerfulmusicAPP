package com.qingfeng.music.server.moderation;

import com.qingfeng.music.server.moderation.ImageModerationGateway.Status;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class ImageReviewTextPolicy {
    private static final Pattern SPACING = Pattern.compile("[\\p{Z}\\s\\p{Cf}]+");
    private static final List<Rule> RULES = List.of(
            new Rule("ocr_pornography", "色情(?:视频|視頻|影片|电影|電影|裸聊)|成人视频专区|成人影片專區|裸聊招嫖|sexchat|explicitporn",
                    "色情|成人视频|成人影片|成人視頻|裸聊|pornographic",
                    "扫黄|掃黃|反色情|抵制色情|禁止传播|禁止傳播"),
            new Rule("ocr_gambling", "在线赌博|在線賭博|网络赌场|網絡賭場|真人百家乐|真人百家樂|赌博开户|賭博開戶|赌博充值|onlinecasino|betnow",
                    "赌博|賭博|赌场|賭場|百家乐|百家樂|博彩|casino",
                    "反赌|禁赌|戒赌|防范赌博|远离赌博|反賭|禁賭|戒賭|antigambling"),
            new Rule("ocr_drugs", "毒品(?:出售|贩卖|販賣|交易)|(?:出售|兜售|贩卖|販賣)毒品|(?:冰毒|海洛因)出售|buyheroin|buycocaine|buymethamphetamine",
                    "毒品|冰毒|海洛因|摇头丸|搖頭丸|贩毒|販毒|heroin|cocaine|methamphetamine",
                    "禁毒|反毒|拒绝毒品|遠離毒品|远离毒品|缉毒|緝毒|戒毒|antidrug|saynotodrugs"));

    private ImageReviewTextPolicy() {}

    record Verdict(Status status, List<String> labels) {}

    private record Rule(String label, Pattern promotion, Pattern mention, Pattern safetyContext) {
        Rule(String label, String promotion, String mention, String safetyContext) {
            this(label, Pattern.compile(promotion), Pattern.compile(mention), Pattern.compile(safetyContext));
        }
    }

    static Verdict evaluate(String recognizedText) {
        var normalized = Normalizer.normalize(recognizedText, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        String text = SPACING.matcher(normalized).replaceAll("");
        boolean reject = false;
        var labels = new ArrayList<String>();
        for (var rule : RULES) {
            boolean promotion = rule.promotion().matcher(text).find();
            if (promotion || rule.mention().matcher(text).find()) {
                labels.add(rule.label());
                reject |= promotion && !rule.safetyContext().matcher(text).find();
            }
        }
        return new Verdict(reject ? Status.REJECTED : labels.isEmpty() ? Status.APPROVED : Status.PENDING, labels);
    }
}
