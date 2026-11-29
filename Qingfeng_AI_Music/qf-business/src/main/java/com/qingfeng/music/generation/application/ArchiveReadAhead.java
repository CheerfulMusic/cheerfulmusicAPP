package com.qingfeng.music.generation.application;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.logging.Logger;

/** Reads at most one subsequent candidate per task while the archive worker saves the primary. */
public final class ArchiveReadAhead implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ArchiveReadAhead.class.getName());
    private static final long MAX_BYTES = 20L * 1024 * 1024;
    private final ThreadPoolExecutor readers;
    private final Path directory;

    public ArchiveReadAhead(Path directory, int workers) throws IOException {
        if (workers < 1 || workers > 16) throw new IllegalArgumentException("归档预读线程数须在 1 到 16 之间");
        this.directory = Files.createDirectories(directory).toRealPath();
        readers = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.SECONDS, new SynchronousQueue<>(), job -> {
            var thread = new Thread(job, "archive-candidate-reader");
            thread.setDaemon(true);
            return thread;
        });
    }

    @FunctionalInterface public interface Source { InputStream open() throws IOException; }

    Pending tryStart(Source source) {
        FileChannel file;
        try {
            var path = directory.resolve("candidate-" + UUID.randomUUID() + ".part");
            file = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                    StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE);
        } catch (IOException unavailable) {
            LOG.warning("audio_read_ahead_staging_unavailable");
            return null;
        }
        try {
            Future<?> transfer = readers.submit(() -> {
                try (var input = source.open()) {
                    var buffer = ByteBuffer.allocate(64 * 1024);
                    long total = 0;
                    int count;
                    while ((count = input.read(buffer.array())) != -1) {
                        total += count;
                        if (total > MAX_BYTES) throw new IOException("归档预读文件超过大小上限");
                        buffer.clear().limit(count);
                        while (buffer.hasRemaining()) file.write(buffer);
                    }
                }
                return null;
            });
            return new Pending(file, transfer);
        } catch (RejectedExecutionException busy) {
            closeFile(file);
            return null;
        }
    }

    static final class Pending implements AutoCloseable {
        private final FileChannel file;
        private final Future<?> transfer;

        Pending(FileChannel file, Future<?> transfer) {
            this.file = file;
            this.transfer = transfer;
        }

        InputStream open(Source direct) throws IOException {
            try {
                transfer.get();
                file.position(0);
                return Channels.newInputStream(file);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("归档预读已中断");
            } catch (ExecutionException failure) {
                // A provider error follows the regular link-refresh/retry policy. A local spool error
                // can use the existing direct transfer without changing the task or settling any credits.
                if (failure.getCause() instanceof com.qingfeng.music.generation.application.port.AudioDownloader.DownloadFailure remote)
                    throw remote;
                if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
                if (failure.getCause() instanceof Error error) throw error;
                close();
                return direct.open();
            }
        }

        @Override public void close() {
            transfer.cancel(true);
            closeFile(file);
        }
    }

    private static void closeFile(FileChannel file) {
        try { file.close(); }
        catch (IOException error) { LOG.warning("audio_read_ahead_close_failed"); }
    }

    @Override public void close() { readers.shutdownNow(); }
}
