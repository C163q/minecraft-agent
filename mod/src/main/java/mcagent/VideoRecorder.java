package mcagent;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One wall-clock timeline. start and finish run on a background worker, offer never waits. */
final class VideoRecorder {
    private record Sample(BufferedImage image, long elapsed, boolean last) {}
    private final ArrayBlockingQueue<Sample> pending = new ArrayBlockingQueue<>(3);
    private final CompletableFuture<Void> done = new CompletableFuture<>();
    private final VideoEncoder encoder;
    private final int timeout;
    private volatile boolean closing;
    private volatile IOException failure;
    private BufferedImage canvas;
    private byte[] bytes;
    private volatile long written;

    VideoRecorder(Path target) {
        this(target, System.getenv().getOrDefault("MINECRAFT_AGENT_FFMPEG", "ffmpeg"), 5000);
    }

    VideoRecorder(Path target, String executable, int timeoutMillis) {
        encoder = new VideoEncoder(target, executable, timeoutMillis);
        timeout = timeoutMillis;
    }

    void start(BufferedImage first) throws IOException {
        double scale = Math.min(1, Math.min(1920.0/first.getWidth(), 1080.0/first.getHeight()));
        int width = Math.max(2, (int)(scale*first.getWidth()) & ~1);
        int height = Math.max(2, (int)(scale*first.getHeight()) & ~1);
        var ready = new CompletableFuture<Void>();
        Thread.ofPlatform().daemon().name("minecraft-agent-video").start(() -> {
            try {
                canvas = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
                bytes = ((DataBufferByte)canvas.getRaster().getDataBuffer()).getData();
                encoder.start(width, height);
                draw(first);
                encoder.write(bytes);
                written = 1;
                ready.complete(null);
                consume();
            } catch (Exception error) {
                encoder.cleanup();
                ready.completeExceptionally(encoder.failure(error));
            }
        });
        try {
            ready.get(timeout * 2L, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage() +
                ". Check MINECRAFT_AGENT_FFMPEG, install FFmpeg with libx264 and check the output directory.", e);
        } catch (TimeoutException | InterruptedException e) {
            cancel();
            throw new IOException("FFmpeg startup interrupted or timed out", e);
        }
    }

    void offer(BufferedImage image, long elapsed) {
        if (!closing) pending.offer(new Sample(image, elapsed, false));
    }

    IOException failure() { return failure; }

    void finish(BufferedImage image, long elapsed) throws IOException {
        closing = true;
        // Reserve the final frame even if the worker is behind.
        var last = new Sample(image, elapsed, true);
        while (!pending.offer(last)) pending.poll();
        try {
            // Slow encoding can leave many time slots to fill. Only time out a stalled worker.
            while (true) {
                long previous = written;
                try {
                    done.get(timeout * 2L, TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException e) {
                    if (previous == written) throw e;
                }
            }
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } catch (TimeoutException | InterruptedException e) {
            cancel();
            throw new IOException("FFmpeg finalization interrupted or timed out", e);
        }
    }

    void cancel() {
        closing = true;
        encoder.abort();
        done.cancel(false);
        pending.clear();
    }

    private void consume() {
        try {
            while (!done.isDone()) {
                var sample = pending.poll(100, TimeUnit.MILLISECONDS);
                if (encoder.exited()) throw new IOException("unexpected encoder exit");
                if (sample == null) continue;
                // Fill skipped time slots from the preceding frame, never from the future.
                long index = sample.elapsed * 30 / 1_000_000_000L;
                if (sample.last) index = Math.max(written, Math.round(sample.elapsed * 30.0 / 1_000_000_000) - 1);
                if (sample.elapsed > 0 && index >= written) {
                    while (written < index) {
                        encoder.write(bytes);
                        written++;
                    }
                    draw(sample.image);
                    encoder.write(bytes);
                    written++;
                }
                if (sample.last) {
                    encoder.save();
                    done.complete(null);
                    break;
                }
            }
        } catch (Exception e) {
            encoder.cleanup();
            failure = encoder.failure(e);
            done.completeExceptionally(failure);
        } finally {
            closing = true;
            encoder.cleanup();
            pending.clear();
        }
    }

    private void draw(BufferedImage image) {
        var g = canvas.createGraphics();
        try {
            int w = canvas.getWidth(), h = canvas.getHeight();
            double scale = Math.min((double)w / image.getWidth(), (double)h / image.getHeight());
            int dw = (int)Math.round(scale*image.getWidth()), dh = (int)Math.round(scale*image.getHeight());
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, w, h);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(image, (w-dw)/2, (h-dh)/2, dw, dh, null);
        } finally { g.dispose(); }
    }
}
