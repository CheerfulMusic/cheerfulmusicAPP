package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionService.DeliveryMaterials;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class DistributionDeliveryPackage {
    private static final Map<String, String> PLATFORM_NAMES = Map.ofEntries(
            Map.entry("spotify", "Spotify"), Map.entry("apple", "Apple Music"),
            Map.entry("youtube", "YouTube Music"), Map.entry("qq", "QQ音乐"),
            Map.entry("kugou", "酷狗音乐"), Map.entry("kuwo", "酷我音乐"),
            Map.entry("netease", "网易云音乐"), Map.entry("huawei", "华为音乐"),
            Map.entry("qishui", "汽水音乐"), Map.entry("tiktok", "TikTok"),
            Map.entry("amazon", "Amazon Music"));

    record MailDraft(String recipient, String subject, String body) {}

    private DistributionDeliveryPackage() {}

    static MailDraft mail(DeliveryMaterials materials, String recipient) {
        var submission = materials.submission();
        var metadata = submission.draft();
        String id = materials.platform().id();
        String platform = PLATFORM_NAMES.getOrDefault(id, id);
        String body = String.join("\n", "您好，请协助处理以下单曲发行申请。", "",
                "发行平台：" + platform, "发行单号：" + submission.id(), "发行歌名：" + metadata.title(),
                "艺人：" + metadata.artist(), "录音版本：" + value(submission.recording().version()),
                "歌词语言：" + value(metadata.language()), "曲风：" + value(metadata.genre()),
                "作词：" + value(metadata.lyricist()), "作曲：" + value(metadata.composer()),
                "期望发行日：" + value(metadata.requestedDate()),
                "平台艺人主页：" + value(metadata.artistProfileUrls().get(id)), "",
                "请查收发行录音、封面及平台要求的资料，并回复处理进度或平台单号。");
        return new MailDraft(recipient, "[" + platform + "] 发行申请 " + submission.id() + " · " + metadata.title(), body);
    }

    static Map<String, Object> metadata(DeliveryMaterials materials) {
        var submission = materials.submission();
        var draft = materials.deliveryDraft();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("orderId", submission.id());
        values.put("submissionRevision", submission.revision());
        values.put("platform", materials.platform().id());
        values.put("title", draft.title());
        values.put("artist", draft.artist());
        values.put("recordingVersion", submission.recording().version());
        values.put("language", draft.language());
        values.put("genre", draft.genre());
        values.put("lyricist", draft.lyricist());
        values.put("composer", draft.composer());
        values.put("explicit", draft.explicit());
        values.put("requestedDate", draft.requestedDate());
        values.put("artistProfileUrl", draft.artistProfileUrls().get(materials.platform().id()));
        values.put("aiUses", draft.aiUses());
        values.put("coverRights", draft.coverRights());
        return values;
    }

    static byte[] mailFile(MailDraft mail) {
        return ("收件人：" + mail.recipient() + "\n主题：" + mail.subject() + "\n\n" + mail.body() + "\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    static void writeEntry(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private static String value(Object value) {
        return value == null || value.toString().isBlank() ? "—" : value.toString();
    }
}
