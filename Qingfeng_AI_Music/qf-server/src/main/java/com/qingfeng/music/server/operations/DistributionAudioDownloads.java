package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionRepository.Binary;
import com.qingfeng.music.media.api.MediaApi.Content;
import com.qingfeng.music.common.exception.DomainException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Converts only the authorized submission snapshot, never a URL supplied by the caller. */
final class DistributionAudioDownloads {
    private static final long MAX_BYTES = 128L * 1024 * 1024;
    private static final System.Logger LOG = System.getLogger(DistributionAudioDownloads.class.getName());
    private final Path staging;
    private final String ffmpeg;
    private final Semaphore conversions = new Semaphore(2);

    DistributionAudioDownloads(Path staging, String ffmpeg) {
        this.staging = staging;
        this.ffmpeg = ffmpeg;
    }

    Content convert(Binary source, String format) {
        String type = switch (format) {
            case "wav" -> "audio/wav";
            case "mp3" -> "audio/mpeg";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "下载格式仅支持 WAV 或 MP3");
        };
        String originalType = source.attachment().contentType();
        if (type.equals(originalType) || format.equals("wav") && "audio/x-wav".equals(originalType)
                || format.equals("mp3") && "audio/mp3".equals(originalType)) {
            return content(source.bytes(), type, format);
        }
        if (source.bytes().length == 0 || source.bytes().length > MAX_BYTES)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "录音大小超出格式转换范围");
        if (!conversions.tryAcquire())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "其他录音正在转换，请稍后重试");
        Path directory = null;
        try {
            Files.createDirectories(staging);
            directory = Files.createTempDirectory(staging, "distribution-download-");
            Path input = directory.resolve("source"), output = directory.resolve("audio." + format);
            Files.write(input, source.bytes());
            var command = new ArrayList<>(List.of(ffmpeg, "-nostdin", "-hide_banner", "-v", "error", "-xerror", "-y",
                    "-protocol_whitelist", "file", "-i", input.toString(), "-map", "0:a:0", "-vn", "-map_metadata", "-1",
                    "-threads", "1"));
            if (format.equals("wav")) command.addAll(List.of("-c:a", "pcm_s16le", "-ar", "44100", "-ac", "2"));
            else command.addAll(List.of("-c:a", "libmp3lame", "-b:a", "320k", "-ar", "44100", "-ac", "2"));
            command.addAll(List.of("-fs", Long.toString(MAX_BYTES + 1024 * 1024), output.toString()));
            final Process process;
            try {
                process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            } catch (IOException unavailable) {
                LOG.log(System.Logger.Level.WARNING, "Distribution audio encoder unavailable", unavailable);
                throw new DomainException("AUDIO_ENCODER_UNAVAILABLE", "服务器音频转换服务尚未就绪，请联系管理员。原格式下载仍可使用。");
            }
            try {
                if (!process.waitFor(40, TimeUnit.SECONDS)) throw new IOException("Audio conversion timed out");
                long size = Files.exists(output) ? Files.size(output) : 0;
                if (process.exitValue() != 0 || size <= 44 || size > MAX_BYTES)
                    throw new IOException("Audio conversion failed or exceeded the output limit");
                return content(Files.readAllBytes(output), type, format);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "录音转换中断，请重试");
        } catch (IOException failure) {
            LOG.log(System.Logger.Level.WARNING, "Distribution audio conversion failed", failure);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法转换录音格式，请稍后重试或联系管理员");
        } finally {
            if (directory != null) {
                try {
                    Files.deleteIfExists(directory.resolve("source"));
                    Files.deleteIfExists(directory.resolve("audio." + format));
                    Files.deleteIfExists(directory);
                } catch (IOException failure) {
                    LOG.log(System.Logger.Level.WARNING, "Could not remove distribution conversion files", failure);
                }
            }
            conversions.release();
        }
    }

    private static Content content(byte[] bytes, String type, String format) {
        return new Content(bytes.length, type, "release-audio." + format, () -> new ByteArrayInputStream(bytes));
    }
}
