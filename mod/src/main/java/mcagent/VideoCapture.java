package mcagent;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

/** One readback in flight; callbacks capture this session, never a later recording. */
final class VideoCapture {
    private final VideoRecorder recorder;
    private long origin, lastSlot;
    private volatile boolean reading, closed;
    private volatile IOException readError;

    VideoCapture(Path path) { recorder = new VideoRecorder(path); }

    void start(BufferedImage first) throws IOException {
        recorder.start(first);
        origin = System.nanoTime();
    }

    IOException failure() { return readError != null ? readError : recorder.failure(); }

    void render(Minecraft mc) {
        if (reading || closed || failure() != null) return;
        long elapsed = System.nanoTime() - origin;
        long slot = elapsed * 30 / 1_000_000_000L;
        if (slot <= lastSlot) return;
        lastSlot = slot;
        reading = true;
        try {
            Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> {
                CompletableFuture.runAsync(() -> {
                    try (image) {
                        if (!closed) recorder.offer(FrameFiles.rgb(image), elapsed);
                    } catch (RuntimeException error) {
                        readError = new IOException("video frame conversion failed", error);
                    } finally { reading = false; }
                });
            });
        } catch (RuntimeException error) {
            reading = false;
            readError = new IOException("video readback failed", error);
        }
    }

    void finish(BufferedImage last, long now) throws IOException {
        closed = true;
        if (failure() != null) {
            recorder.cancel();
            throw failure();
        }
        recorder.finish(last, Math.max(0, now-origin));
    }

    void cancel() {
        closed = true;
        recorder.cancel();
    }
}
