package com.qingfeng.music.server.sharing;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.qingfeng.music.media.api.MediaApi.Content;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.font.LineBreakMeasurer;
import java.awt.font.TextAttribute;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.AttributedString;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

final class SongShareVideoRenderer {
    static final int SECONDS = 15;
    private static final int WIDTH = 1080, HEIGHT = 1920;
    private static final int ART_X = 106, ART_Y = 334, ART_SIZE = 868;
    private static final long MAX_AUDIO_BYTES = 128L * 1024 * 1024;
    private final String ffmpeg;

    SongShareVideoRenderer(String ffmpeg) {
        this.ffmpeg = ffmpeg;
    }

    void render(Path directory, Content audio, Content cover, String title, String artist, String shareUrl, int startMillis, boolean full)
            throws IOException, InterruptedException {
        copyAudio(directory, audio);
        BufferedImage artwork = null;
        if (cover != null) {
            try (var content = cover.source().open()) {
                artwork = ImageIO.read(content);
            }
        }
        if (full) {
            horizontalFrame(directory.resolve("cover.png"), artwork, title, artist);
            renderFull(directory);
            return;
        }
        frame(directory.resolve("cover.png"), artwork, title, artist, shareUrl);
        renderExcerpt(directory, title, artist, startMillis);
    }

    void renderCard(Path directory, Content audio, byte[] png, String title, String artist, int startMillis)
            throws IOException, InterruptedException {
        var card = readCard(png, true);
        ImageIO.write(card, "png", directory.resolve("cover.png").toFile());
        copyAudio(directory, audio);
        renderExcerpt(directory, title, artist, startMillis);
    }

    static void checkCard(byte[] png) throws IOException {
        readCard(png, false);
    }

    private static BufferedImage readCard(byte[] png, boolean decode) throws IOException {
        var reader = ImageIO.getImageReadersByFormatName("png").next();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(png))) {
            reader.setInput(input, true, true);
            if (reader.getWidth(0) != WIDTH || reader.getHeight(0) != HEIGHT) {
                throw new IOException("Invalid share card dimensions");
            }
            return decode ? reader.read(0) : null;
        } finally {
            reader.dispose();
        }
    }

    private static void copyAudio(Path directory, Content audio) throws IOException {
        if (audio.size() <= 0 || audio.size() > MAX_AUDIO_BYTES) throw new IOException("Audio exceeds share rendering limits");
        Path source = directory.resolve("source-audio");
        try (var input = audio.source().open(); var output = Files.newOutputStream(source)) {
            var buffer = new byte[64 * 1024];
            long remaining = audio.size();
            while (remaining > 0) {
                int size = input.readNBytes(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (size == 0) throw new IOException("Audio ended early during rendering");
                output.write(buffer, 0, size);
                remaining -= size;
            }
            if (input.read() != -1) throw new IOException("Audio changed during rendering");
        }
    }

    private void renderFull(Path directory) throws IOException, InterruptedException {
        run(directory, 90, "-loop", "1", "-framerate", "2", "-protocol_whitelist", "file", "-i", "cover.png",
                    "-protocol_whitelist", "file", "-i", "source-audio", "-map", "0:v:0", "-map", "1:a:0",
                    "-c:v", "libx264", "-threads", "2", "-preset", "veryfast", "-tune", "stillimage,zerolatency",
                    "-pix_fmt", "yuv420p", "-c:a", "aac", "-ar", "48000", "-ac", "2", "-b:a", "160k",
                    "-shortest", "-movflags", "+faststart", "video.mp4");
        exportAudio(directory);
    }

    private void renderExcerpt(Path directory, String title, String artist, int startMillis)
            throws IOException, InterruptedException {
        String start = java.math.BigDecimal.valueOf(startMillis, 3).toPlainString();
        run(directory, "-ss", start, "-protocol_whitelist", "file", "-i", "source-audio", "-map", "0:a:0", "-t", Integer.toString(SECONDS),
                "-c:a", "pcm_s16le", "-ar", "48000", "-ac", "2", "excerpt.wav");
        if (Files.size(directory.resolve("excerpt.wav")) < 512) throw new IOException("No samples at the selected start");
        run(directory, "-loop", "1", "-framerate", "30", "-protocol_whitelist", "file", "-i", "cover.png",
                "-protocol_whitelist", "file", "-i", "excerpt.wav",
                "-map", "0:v:0", "-map", "1:a:0", "-t", Integer.toString(SECONDS), "-af", "apad",
                "-c:v", "libx264", "-threads", "2", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "160k", "-movflags", "+faststart",
                "-metadata", "title=" + title, "-metadata", "artist=" + artist, "video.mp4");
        exportAudio(directory);
    }

    private void exportAudio(Path directory) throws IOException, InterruptedException {
        run(directory, "-protocol_whitelist", "file", "-i", "video.mp4", "-map", "0:a:0", "-c:a", "copy", "-movflags", "+faststart", "audio.m4a");
    }

    private void run(Path directory, String... arguments) throws IOException, InterruptedException {
        run(directory, 40, arguments);
    }

    private void run(Path directory, int timeout, String... arguments) throws IOException, InterruptedException {
        var command = new java.util.ArrayList<>(List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y"));
        command.addAll(Arrays.asList(arguments));
        var process = new ProcessBuilder(command).directory(directory.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(timeout, TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new IOException("FFmpeg could not render the share video");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static void frame(Path file, BufferedImage artwork, String title, String artist, String shareUrl) throws IOException {
        var image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            var accent = artwork == null ? new Color(102, 24, 42)
                    : new Color(artwork.getRGB(artwork.getWidth() / 2, artwork.getHeight() / 2)).darker().darker();
            graphics.setPaint(new GradientPaint(0, 0, new Color(36, 27, 34), WIDTH, HEIGHT, accent));
            graphics.fillRect(0, 0, WIDTH, HEIGHT);
            graphics.setColor(new Color(23, 20, 24, 230));
            graphics.fillRoundRect(72, 214, 936, 1526, 62, 62);

            var font = typeface();
            graphics.drawImage(brandLogo(), ART_X - 8, 236, 82, 82, null);
            graphics.setColor(new Color(255, 244, 236));
            graphics.setFont(font.deriveFont(34f));
            graphics.drawString("Cheerful Music", ART_X + 90, 289);

            var clip = graphics.getClip();
            graphics.clip(new RoundRectangle2D.Double(ART_X, ART_Y, ART_SIZE, ART_SIZE, 42, 42));
            if (artwork == null) {
                graphics.setPaint(new GradientPaint(ART_X, ART_Y, new Color(199, 97, 79), 920, 1120, accent));
                graphics.fillRect(ART_X, ART_Y, ART_SIZE, ART_SIZE);
                graphics.setColor(new Color(255, 244, 236));
                graphics.fillOval(364, 590, 352, 352);
                graphics.setColor(accent);
                graphics.fillOval(481, 707, 118, 118);
            } else {
                int square = Math.min(artwork.getWidth(), artwork.getHeight());
                int left = (artwork.getWidth() - square) / 2, top = (artwork.getHeight() - square) / 2;
                graphics.drawImage(artwork, ART_X, ART_Y, ART_X + ART_SIZE, ART_Y + ART_SIZE,
                        left, top, left + square, top + square, null);
            }
            graphics.setClip(clip);
            int next = draw(graphics, font.deriveFont(57f), title, 1288, 2, new Color(255, 244, 236));
            draw(graphics, font.deriveFont(38f), artist, next + 6, 1, new Color(209, 194, 202));
            graphics.setColor(new Color(94, 75, 88));
            graphics.fillRect(ART_X, 1492, ART_SIZE, 2);
            graphics.setColor(new Color(255, 244, 236));
            graphics.setFont(font.deriveFont(46f));
            graphics.drawString("扫码试听", ART_X, 1596);
            graphics.setColor(new Color(209, 194, 202));
            graphics.setFont(font.deriveFont(33f));
            graphics.drawString("cheerfulmusic.com", ART_X, 1648);
            var qr = listeningCode(shareUrl);
            graphics.drawImage(qr, ART_X + ART_SIZE - qr.getWidth(), 1512, null);
        } finally {
            graphics.dispose();
        }
        ImageIO.write(image, "png", file.toFile());
    }

    private static BufferedImage brandLogo() throws IOException {
        try (var input = SongShareVideoRenderer.class.getResourceAsStream("/share-brand/favicon-symbol-96.png")) {
            if (input == null) throw new IOException("Share video brand logo missing");
            var image = ImageIO.read(input);
            if (image == null) throw new IOException("Share video brand logo is invalid");
            return image;
        }
    }

    private static BufferedImage listeningCode(String shareUrl) throws IOException {
        try {
            var matrix = new QRCodeWriter().encode(shareUrl, BarcodeFormat.QR_CODE, 204, 204,
                    Map.of(EncodeHintType.MARGIN, 4, EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M));
            var image = new BufferedImage(matrix.getWidth(), matrix.getHeight(), BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    image.setRGB(x, y, matrix.get(x, y) ? Color.BLACK.getRGB() : Color.WHITE.getRGB());
                }
            }
            return image;
        } catch (WriterException invalid) {
            throw new IOException("Song listening QR code could not be generated", invalid);
        }
    }

    private static void horizontalFrame(Path file, BufferedImage artwork, String title, String artist) throws IOException {
        var image = new BufferedImage(1280, 720, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setPaint(new GradientPaint(0, 0, new Color(36, 27, 34), 1280, 720, new Color(102, 24, 42)));
            graphics.fillRect(0, 0, 1280, 720);
            if (artwork != null) {
                int square = Math.min(artwork.getWidth(), artwork.getHeight());
                int x = (artwork.getWidth() - square) / 2, y = (artwork.getHeight() - square) / 2;
                graphics.drawImage(artwork, 80, 80, 640, 640, x, y, x + square, y + square, null);
            } else {
                graphics.setColor(new Color(230, 162, 151));
                graphics.fillOval(170, 170, 380, 380);
                graphics.setColor(new Color(102, 24, 42));
                graphics.fillOval(310, 310, 100, 100);
            }
            var font = typeface();
            int next = drawAt(graphics, font.deriveFont(53f), title, 714, 500, 305, 3, new Color(255, 244, 236));
            drawAt(graphics, font.deriveFont(32f), artist, 714, 500, next + 8, 2, new Color(232, 216, 214));
            graphics.setColor(new Color(254, 218, 201));
            graphics.setFont(font.deriveFont(25f));
            graphics.drawString("Cheerful Music", 714, 601);
            graphics.drawString("cheerfulmusic.com", 714, 635);
        } finally {
            graphics.dispose();
        }
        ImageIO.write(image, "png", file.toFile());
    }

    private static Font typeface() throws IOException {
        try (var input = SongShareVideoRenderer.class.getResourceAsStream("/fonts/NotoSansCJKsc-Bold.otf")) {
            if (input == null) throw new IOException("Share cover font missing");
            return Font.createFont(Font.TRUETYPE_FONT, input);
        } catch (FontFormatException invalid) {
            throw new IOException("Share cover font unreadable", invalid);
        }
    }

    private static int draw(Graphics2D graphics, Font font, String text, int baseline, int maxLines, Color color) {
        return drawAt(graphics, font, text, ART_X, ART_SIZE - 35, baseline, maxLines, color);
    }

    private static int drawAt(Graphics2D graphics, Font font, String text, int x, int width,
                              int baseline, int maxLines, Color color) {
        if (text.isBlank()) return baseline;
        var attributed = new AttributedString(text);
        attributed.addAttribute(TextAttribute.FONT, font);
        var lines = new LineBreakMeasurer(attributed.getIterator(), graphics.getFontRenderContext());
        graphics.setColor(color);
        for (int i = 0; i < maxLines && lines.getPosition() < text.length(); i++) {
            var layout = lines.nextLayout(width);
            layout.draw(graphics, x, baseline);
            if (i + 1 == maxLines && lines.getPosition() < text.length()) {
                graphics.setFont(font);
                graphics.drawString("…", x + layout.getAdvance(), baseline);
            }
            baseline += (int) (layout.getAscent() + layout.getDescent()) + 8;
        }
        return baseline;
    }
}