package mcagent;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Owns FFmpeg and a private output file. Only abort() may run from the game thread. */
final class VideoEncoder {
    private final String executable;
    private final Path target;
    private final long timeout;
    private volatile Process process;
    private volatile boolean cancelled, timedOut;
    private volatile long since;
    private Path temp;
    private OutputStream input;
    private Thread reader;
    private volatile String diagnostics = "";

    VideoEncoder(Path target, String executable, int timeoutMillis) {
        this.target = target;
        this.executable = executable;
        timeout = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    }

    void start(int width, int height) throws IOException {
        // Exercise the encoder, including runtime libraries, without touching the requested path.
        launch(2, 2, List.of("-f", "null", "-"));
        write(new byte[12]);
        end();
        temp = Files.createTempFile(target.getParent(), ".minecraft-agent-", ".mp4");
        launch(width, height, List.of("-f", "mp4", "-y", temp.toString()));
    }

    private void launch(int width, int height, List<String> destination) throws IOException {
        if (cancelled) throw new IOException("recording cancelled");
        var args = new ArrayList<>(List.of(executable, "-hide_banner", "-loglevel", "error",
            "-f", "rawvideo", "-pixel_format", "bgr24", "-video_size", width+"x"+height,
            "-framerate", "30", "-i", "pipe:0", "-an", "-c:v", "libx264", "-preset", "veryfast",
            "-threads", "4", "-pix_fmt", "yuv420p"));
        args.addAll(destination);
        var child = new ProcessBuilder(args).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        process = child;
        if (cancelled) {
            terminate(child);
            throw new IOException("recording cancelled");
        }
        input = child.getOutputStream();
        reader = Thread.ofVirtual().start(() -> {
            try (var err = child.getErrorStream()) {
                diagnostics = new String(err.readNBytes(4096), StandardCharsets.UTF_8).strip();
                err.transferTo(OutputStream.nullOutputStream());
            } catch (IOException ignored) {}
        });
        // A pipe write can block indefinitely. Killing via ProcessHandle does not lock the stream.
        Thread.ofVirtual().start(() -> {
            while (child.isAlive()) {
                long start = since;
                if (start != 0 && System.nanoTime()-start >= timeout && start == since) {
                    timedOut = true;
                    terminate(child);
                    break;
                }
                try { Thread.sleep(100); }
                catch (InterruptedException ignored) { break; }
            }
        });
    }

    void write(byte[] bytes) throws IOException {
        since = System.nanoTime();
        try {
            input.write(bytes);
            input.flush();
        } finally { since = 0; }
    }

    boolean exited() { return process != null && !process.isAlive(); }

    private void end() throws IOException {
        since = System.nanoTime();
        try {
            input.close();
            if (!process.waitFor(timeout, TimeUnit.NANOSECONDS)) {
                timedOut = true;
                throw new IOException("FFmpeg timeout");
            }
            reader.join(500);
            if (process.exitValue() != 0) throw new IOException("exit " + process.exitValue());
        } catch (InterruptedException e) {
            throw new IOException("encoding interrupted", e);
        } finally { since = 0; }
    }

    void save() throws IOException {
        end();
        if (cancelled || Files.size(temp) == 0) throw new IOException("no completed video");
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        temp = null;
    }

    private static void terminate(Process child) {
        // A configured wrapper may leave its child holding the input pipe open.
        child.descendants().forEach(ProcessHandle::destroyForcibly);
        child.toHandle().destroyForcibly();
    }

    void abort() {
        cancelled = true;
        var child = process;
        if (child != null && child.isAlive()) terminate(child);
    }

    IOException failure(Exception cause) {
        return new IOException("FFmpeg (" + executable + ") " +
            (timedOut ? "timed out" : cause.getMessage()) +
            (diagnostics.isBlank() ? "" : ": " + diagnostics), cause);
    }

    void cleanup() {
        abort();
        if (temp != null) {
            try { Files.deleteIfExists(temp); }
            catch (IOException error) { System.getLogger("minecraft-agent").log(System.Logger.Level.WARNING, error); }
        }
    }
}
