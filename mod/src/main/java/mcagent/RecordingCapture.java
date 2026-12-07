package mcagent;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Client-thread scheduling. A detached batch is processed on the image worker before playback continues. */
final class RecordingCapture {
    private RecordingSheet active;
    private long interval, tick, sampledTick;
    private final List<FrameAction> pending = new ArrayList<>();

    void advance() {
        if (active != null) tick++;
    }

    void apply(List<InputQueue.CaptureAction> commands) {
        for (var command : commands) {
            switch (command.kind()) {
                case SHOT -> pending.add(new FrameAction(command.path(), null, 0, false));
                case BEGIN -> {
                    active = new RecordingSheet(command.path());
                    interval = command.interval();
                    tick = 0;
                    sampledTick = -1;
                    sample();
                }
                case END -> finish();
            }
        }
        if (active != null && Long.remainderUnsigned(tick, interval) == 0) sample();
    }

    private void sample() {
        if (sampledTick == tick) return;
        sampledTick = tick;
        pending.add(new FrameAction(null, active, tick, false));
    }

    void finish() {
        if (active == null) return;
        sample();
        pending.add(new FrameAction(null, active, tick, true));
        active = null;
    }

    boolean hasWork() { return !pending.isEmpty(); }
    boolean inProgress() { return active != null || hasWork(); }

    void discard() {
        active = null;
        pending.clear();
    }

    Batch detach() {
        var batch = new Batch(List.copyOf(pending), active, tick);
        pending.clear();
        return batch;
    }

    private record FrameAction(Path screenshot, RecordingSheet sheet, long tick, boolean save) {}

    record Batch(List<FrameAction> actions, RecordingSheet continuing, long tick) {
        boolean empty() { return actions.isEmpty(); }

        byte[] process(NativeImage image, boolean returnImage) throws IOException {
            var rgb = FrameFiles.rgb(image);
            byte[] png = null;
            IOException failure = null;
            for (var action : actions) {
                try {
                    if (action.screenshot != null) {
                        if (png == null) png = FrameFiles.encode(rgb, List.of());
                        FrameFiles.write(action.screenshot, png);
                    } else if (action.save) {
                        action.sheet.save();
                    } else {
                        action.sheet.add(action.tick, rgb);
                    }
                } catch (IOException error) {
                    if (failure == null) failure = error;
                    else failure.addSuppressed(error);
                }
            }
            if (failure != null) {
                // An unrelated file error also ends this tool call. Keep its recording when possible.
                if (continuing != null) {
                    continuing.add(tick, rgb);
                    try { continuing.save(); }
                    catch (IOException error) { failure.addSuppressed(error); }
                }
                throw failure;
            }
            if (!returnImage) return null;
            return png != null ? png : FrameFiles.encode(rgb, List.of());
        }
    }
}
