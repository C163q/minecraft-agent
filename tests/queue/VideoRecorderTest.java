package mcagent;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public final class VideoRecorderTest {
    private static final Path OUTPUT = Path.of("test video.mp4").toAbsolutePath();

    private static BufferedImage frame(int w, int h, Color color) {
        var rgb = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = rgb.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        return rgb;
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }

    private static byte[] run(String... args) throws Exception {
        var p = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        byte[] result = p.getInputStream().readAllBytes();
        check(p.waitFor() == 0, args[0]);
        return result;
    }

    private static void slowEncoder(BufferedImage first) throws Exception {
        var script = Files.createTempFile(Path.of("."), "slow", ".py").toAbsolutePath();
        Files.writeString(script, """
            #!/usr/bin/env python3
            import sys, time
            if sys.argv[-1] == '-':
                sys.stdin.buffer.read()
            else:
                with open(sys.argv[-1], 'wb') as output:
                    while sys.stdin.buffer.read(80*60*3):
                        time.sleep(.06)
                        output.write(b'.')
            """);
        check(script.toFile().setExecutable(true), "executable");
        var slow = new VideoRecorder(OUTPUT, script.toString(), 500);
        try {
            slow.start(first);
            slow.finish(first, 1_000_000_000L);
            check(Files.size(OUTPUT) == 30, "slow encoding lost frames");
        } finally { slow.cancel(); Files.delete(script); }
    }

    private static void inheritedPipe() throws Exception {
        var script = Files.createTempFile(Path.of("."), "wrapper", ".sh").toAbsolutePath();
        Files.writeString(script, "#!/bin/sh\ncase \"$*\" in *'-f null -') exec cat >/dev/null;; esac\nsleep 4; exit 1\n");
        check(script.toFile().setExecutable(true), "executable");
        var stuck = new VideoRecorder(OUTPUT, script.toString(), 500);
        long now = System.nanoTime();
        try {
            stuck.start(frame(800, 480, Color.BLACK));
            throw new AssertionError("accepted stalled first frame");
        } catch (IOException expected) {
            check(expected.getMessage().contains("timed out"), expected.toString());
        } finally { stuck.cancel(); Files.delete(script); }
        check(System.nanoTime() - now < TimeUnit.SECONDS.toNanos(3), "inherited stdin still blocked");
    }

    public static void main(String[] args) throws Exception {
        var first = frame(81, 61, Color.RED);
        var last = frame(40, 60, Color.BLUE);
        Files.writeString(OUTPUT, "keep");
        for (String script : new String[]{"exit 8", "exec sleep 5", "echo unknown encoder >&2; exit 1"}) {
            Path fake = Files.createTempFile(Path.of("."), "encoder", ".sh").toAbsolutePath();
            Files.writeString(fake, "#!/bin/sh\n"+script+"\n");
            check(fake.toFile().setExecutable(true), "executable");
            var video = new VideoRecorder(OUTPUT, fake.toString(), 500);
            long started = System.nanoTime();
            try {
                video.start(first);
                throw new AssertionError("accepted bad encoder");
            } catch (IOException expected) {
                check(expected.getMessage().contains("FFmpeg"), expected.toString());
            } finally { video.cancel(); Files.delete(fake); }
            check(System.nanoTime()-started < TimeUnit.SECONDS.toNanos(3), "startup timeout");
            check(Files.readString(OUTPUT).equals("keep"), "overwrote output");
        }
        Path stalled = Files.createTempFile(Path.of("."), "stalled", ".sh").toAbsolutePath();
        Files.writeString(stalled, "#!/bin/sh\ncase \"$*\" in *'-f null -') exec cat >/dev/null;; esac\nexec sleep 5\n");
        check(stalled.toFile().setExecutable(true), "executable");
        var broken = new VideoRecorder(OUTPUT, stalled.toString(), 500);
        broken.start(first);
        try {
            broken.finish(last, 2_000_000_000L);
            throw new AssertionError("saved a stalled recording");
        } catch (IOException expected) {
            check(expected.getMessage().contains("timed out"), expected.toString());
        } finally { broken.cancel(); Files.delete(stalled); }
        check(Files.readString(OUTPUT).equals("keep"), "partial recording replaced target");
        var video = new VideoRecorder(OUTPUT, "ffmpeg", 5000);
        video.start(first);
        var middle = frame(80, 60, Color.GREEN);
        video.offer(middle, 500_000_000L);
        video.finish(last, 2_000_000_000L);
        String result = new String(run("ffprobe", "-v", "error", "-show_entries",
            "stream=width,height,nb_frames,codec_name,duration,avg_frame_rate", OUTPUT.toString()));
        for (var field : new String[]{"width=80", "height=60", "nb_frames=60", "codec_name=h264",
                "duration=2.000000", "avg_frame_rate=30/1"}) check(result.contains(field), result);
        var pixels = run("ffmpeg", "-loglevel", "error", "-i", OUTPUT.toString(), "-f", "rawvideo",
            "-pix_fmt", "rgb24", "pipe:1");
        int center = (30*80+40)*3, end = 59*80*60*3;
        check((pixels[center]&255)>220 && (pixels[end+center+2]&255)>220 && (pixels[end+2]&255)<20, "endpoints");
        check((pixels[30*80*60*3+center+1]&255)>220, "missing intermediate frame");
        var cancelled = new VideoRecorder(OUTPUT, "ffmpeg", 5000);
        cancelled.start(first);
        for (int i=1; i<2000; i++) cancelled.offer(middle, i * 500_000L);
        cancelled.cancel();
        var one = new VideoRecorder(OUTPUT, "ffmpeg", 5000);
        one.start(first);
        one.finish(first, 0);
        check(new String(run("ffprobe", "-v", "error", "-show_entries", "stream=nb_frames",
            OUTPUT.toString())).contains("nb_frames=1\n"), "single frame");
        slowEncoder(first);
        inheritedPipe();
        Files.delete(OUTPUT);
        System.out.println("PASS video endpoints, encoder errors, fixed canvas and timing");
    }
}
