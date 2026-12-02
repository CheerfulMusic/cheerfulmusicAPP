package com.qingfeng.music.distribution;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.distribution.DistributionOrder.Attachment;
import com.qingfeng.music.distribution.DistributionRepository.Binary;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HexFormat;
import javax.imageio.*;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** Release artwork has its own master image and never uses a web thumbnail. */
public final class DistributionArtwork {
    public static final int SIDE = 3000, MAX_BYTES = 20 * 1024 * 1024;
    private static final java.util.concurrent.Semaphore PROCESSING = new java.util.concurrent.Semaphore(1);
    public record Crop(int x, int y, int size) {}
    public record Info(int width, int height, String type) {
        public boolean ready() { return width == SIDE && height == SIDE; }
    }
    private DistributionArtwork() {}
    private static DomainException invalid(String message) { return new DomainException("INVALID_DISTRIBUTION_COVER", message); }

    public static Info inspect(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw invalid("发行封面需为 20 MB 以内的 JPG 或 PNG。");
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalid("无法读取封面，请选择有效的 JPG 或 PNG。");
            var reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (!format.equalsIgnoreCase("JPEG") && !format.equalsIgnoreCase("PNG")) throw invalid("发行封面仅支持 JPG 或 PNG。");
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 10000 || height > 10000 || (long) width * height > 40_000_000)
                    throw invalid("图片尺寸过大，请使用单边不超过 10000、总像素不超过 4000 万的图片。");
                int orientation = orientation(bytes);
                return new Info(orientation >= 5 ? height : width, orientation >= 5 ? width : height,
                        format.equalsIgnoreCase("JPEG") ? "image/jpeg" : "image/png");
            } finally { reader.dispose(); }
        } catch (IOException error) { throw invalid("封面无法解码，请更换图片。"); }
    }

    public static Binary prepare(byte[] original, Crop crop) {
        if (!PROCESSING.tryAcquire()) throw new DomainException("DISTRIBUTION_COVER_BUSY", "有封面正在处理，请稍后重试。");
        try { return render(original, crop); }
        finally { PROCESSING.release(); }
    }

    private static Binary render(byte[] original, Crop crop) {
        var info = inspect(original);
        if (crop != null && (crop.x() < 0 || crop.y() < 0 || crop.size() < 1
                || (long) crop.x() + crop.size() > info.width() || (long) crop.y() + crop.size() > info.height()))
            throw invalid("裁剪范围无效，请重新选择。");
        // Small images remain editable drafts. Never manufacture resolution by upscaling them.
        boolean square = crop != null || info.width() == info.height();
        int size = crop == null ? Math.min(info.width(), info.height()) : crop.size();
        boolean ready = square && size >= SIDE;
        int width = ready ? SIDE : crop == null ? info.width() : size;
        int height = ready ? SIDE : crop == null ? info.height() : size;
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(original))) {
            var reader = ImageIO.getImageReaders(input).next();
            BufferedImage decoded;
            try { reader.setInput(input, true, true); decoded = reader.read(0); }
            finally { reader.dispose(); }
            if (decoded == null) throw invalid("封面无法解码，请更换图片。");
            BufferedImage oriented = orient(decoded, orientation(original));
            var output = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            try {
                var graphics = output.createGraphics();
                try {
                    graphics.setColor(Color.WHITE); graphics.fillRect(0, 0, width, height);
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    if (crop != null) graphics.drawImage(oriented, 0, 0, width, height,
                            crop.x(), crop.y(), crop.x() + size, crop.y() + size, null);
                    else graphics.drawImage(oriented, 0, 0, width, height, null);
                } finally { graphics.dispose(); }
                var encoded = new ByteArrayOutputStream();
                var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
                try (var target = new MemoryCacheImageOutputStream(encoded)) {
                    writer.setOutput(target);
                    var params = writer.getDefaultWriteParam();
                    params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT); params.setCompressionQuality(0.95f);
                    writer.write(null, new IIOImage(output, null, null), params);
                } finally { writer.dispose(); }
                if (encoded.size() > 15 * 1024 * 1024) throw invalid("处理后的封面过大，请更换图片。");
                return new Binary(new Attachment("cover-" + width + "x" + height + ".jpg", "image/jpeg", width, height), encoded.toByteArray(), original);
            } finally { decoded.flush(); if (oriented != decoded) oriented.flush(); output.flush(); }
        } catch (IOException error) { throw invalid("封面处理失败，请更换图片。"); }
    }

    public static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static BufferedImage orient(BufferedImage image, int value) {
        if (value == 1) return image;
        int w = image.getWidth(), h = image.getHeight();
        var target = new BufferedImage(value >= 5 ? h : w, value >= 5 ? w : h, BufferedImage.TYPE_INT_ARGB);
        var transform = switch (value) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, w, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, w, h);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, h);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, h, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, h, w);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, w);
            default -> new AffineTransform();
        };
        var g = target.createGraphics(); try { g.drawImage(image, transform, null); } finally { g.dispose(); }
        return target;
    }

    /** Read just the bounded JPEG EXIF orientation tag; output JPEG contains no orientation metadata. */
    private static int orientation(byte[] bytes) {
        if (bytes.length < 4 || (bytes[0] & 255) != 255 || (bytes[1] & 255) != 216) return 1;
        try {
            int p = 2;
            while (p + 4 <= bytes.length && (bytes[p] & 255) == 255) {
                int marker = bytes[p + 1] & 255;
                if (marker == 218 || marker == 217) break;
                int length = (bytes[p + 2] & 255) * 256 + (bytes[p + 3] & 255);
                if (length < 2 || p + 2L + length > bytes.length) break;
                if (marker == 225 && length >= 16 && bytes[p + 4] == 'E' && bytes[p + 5] == 'x'
                        && bytes[p + 6] == 'i' && bytes[p + 7] == 'f' && bytes[p + 8] == 0 && bytes[p + 9] == 0) {
                    var tiff = ByteBuffer.wrap(bytes, p + 10, length - 8).slice();
                    int endian = tiff.getShort(0) & 65535;
                    if (endian != 0x4949 && endian != 0x4d4d) return 1;
                    tiff.order(endian == 0x4949 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
                    int offset = tiff.getInt(4), count = tiff.getShort(offset) & 65535;
                    for (int i = 0; i < Math.min(count, 512); i++) {
                        int entry = offset + 2 + i * 12;
                        if ((tiff.getShort(entry) & 65535) == 274 && tiff.getShort(entry + 2) == 3 && tiff.getInt(entry + 4) == 1) {
                            int value = tiff.getShort(entry + 8) & 65535;
                            return value >= 1 && value <= 8 ? value : 1;
                        }
                    }
                }
                p += 2 + length;
            }
        } catch (IndexOutOfBoundsException | IllegalArgumentException ignored) { /* Malformed EXIF must not control the crop. */ }
        return 1;
    }
}
