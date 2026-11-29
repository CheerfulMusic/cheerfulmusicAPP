package com.qingfeng.music.server.operations;

import com.qingfeng.music.operations.EditorialService;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.web.multipart.MultipartFile;

final class CarouselImage {
    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final int MAX_SIDE = 8192;
    private static final long MAX_PIXELS = 20_000_000L;
    private static final int OUTPUT_SIDE = 1920;

    private CarouselImage() {}

    static byte[] jpeg(MultipartFile file) {
        if (file.isEmpty() || file.getSize() > MAX_BYTES) throw invalid();
        try (var stream = file.getInputStream(); var input = new MemoryCacheImageInputStream(stream)) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalid();
            var reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (!"JPEG".equalsIgnoreCase(format) && !"PNG".equalsIgnoreCase(format)) throw invalid();
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > MAX_SIDE || height > MAX_SIDE || (long) width * height > MAX_PIXELS)
                    throw EditorialService.invalid("图片尺寸过大，请缩小图片后重试。");
                double scale = Math.min(1.0, (double) OUTPUT_SIDE / Math.max(width, height));
                var output = new BufferedImage(Math.max(1, (int) Math.round(width * scale)),
                        Math.max(1, (int) Math.round(height * scale)), BufferedImage.TYPE_INT_RGB);
                var params = reader.getDefaultReadParam();
                int sample = Math.max(1, Math.max(width, height) / OUTPUT_SIDE);
                params.setSourceSubsampling(sample, sample, 0, 0);
                var graphic = output.createGraphics();
                try {
                    graphic.setColor(Color.WHITE);
                    graphic.fillRect(0, 0, output.getWidth(), output.getHeight());
                    graphic.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    graphic.drawImage(reader.read(0, params), 0, 0, output.getWidth(), output.getHeight(), null);
                } finally {
                    graphic.dispose();
                }
                var bytes = new ByteArrayOutputStream();
                if (!ImageIO.write(output, "jpeg", bytes)) throw new IllegalStateException("JPEG writer unavailable");
                return bytes.toByteArray();
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException error) {
            throw invalid();
        }
    }

    private static EditorialService.Rejected invalid() {
        return EditorialService.invalid("请选择 5 MB 以内、可正常读取的 JPG 或 PNG 图片。");
    }
}
