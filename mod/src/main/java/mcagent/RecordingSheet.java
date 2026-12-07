package mcagent;

import java.awt.Color;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.font.FontRenderContext;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Keeps a bounded sample of rendered frames. Call from the recording worker in capture order. */
final class RecordingSheet {
    private static final int MAX_TILES = 16;
    private static final int MAX_CANDIDATES = 2 * MAX_TILES;
    private static final int TILE_SIZE = 512;
    private static final int LABEL_HEIGHT = 22;
    private static final int LABEL_PADDING = 6;
    private static final Font LABEL_FONT = new Font(Font.MONOSPACED, Font.PLAIN, 14);
    private static final FontRenderContext LABEL_CONTEXT = new FontRenderContext(null, true, false);

    private record Frame(long tick, BufferedImage image) {
        String label() { return "tick " + tick; }
    }

    private final Path destination;
    private final ArrayList<Frame> candidates = new ArrayList<>(MAX_CANDIDATES);
    private long stride = 1;
    private long sampleIndex = -1;
    private Frame latest;

    RecordingSheet(Path destination) {
        this.destination = destination;
    }

    void add(long relativeTick, BufferedImage image) {
        if (latest != null && latest.tick == relativeTick) return;
        latest = new Frame(relativeTick, thumbnail(image));
        if (++sampleIndex % stride != 0) return;
        if (candidates.size() == MAX_CANDIDATES) {
            // The first candidate stays at index zero as the stride through samples doubles.
            for (int i = 1; i < MAX_CANDIDATES / 2; i++) candidates.set(i, candidates.get(i * 2));
            candidates.subList(MAX_CANDIDATES / 2, MAX_CANDIDATES).clear();
            stride *= 2;
        }
        candidates.add(latest);
    }

    void save() throws IOException {
        if (latest == null) throw new IOException("no frames captured for " + destination);
        var frames = selectFrames();
        int labelWidth = (int) Math.ceil(LABEL_FONT.getStringBounds(latest.label(), LABEL_CONTEXT).getWidth());
        int cellWidth = labelWidth + 2 * LABEL_PADDING;
        int imageHeight = 0;
        for (var frame : frames) {
            cellWidth = Math.max(cellWidth, frame.image.getWidth());
            imageHeight = Math.max(imageHeight, frame.image.getHeight());
        }
        int columns = (int) Math.ceil(Math.sqrt(frames.size()));
        int rows = (frames.size() + columns - 1) / columns;
        int cellHeight = imageHeight + LABEL_HEIGHT;
        var canvas = new BufferedImage(columns * cellWidth, rows * cellHeight, BufferedImage.TYPE_INT_RGB);
        var graphics = canvas.createGraphics();
        try {
            graphics.setColor(new Color(0x171717));
            graphics.fillRect(0, 0, canvas.getWidth(), canvas.getHeight());
            graphics.setFont(LABEL_FONT);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setColor(Color.WHITE);
            var labelMetrics = graphics.getFontMetrics();
            int labelBaseline = imageHeight + (LABEL_HEIGHT - labelMetrics.getHeight()) / 2 + labelMetrics.getAscent();
            for (int i = 0; i < frames.size(); i++) {
                var frame = frames.get(i);
                int x = i % columns * cellWidth;
                int y = i / columns * cellHeight;
                int insetX = (cellWidth - frame.image.getWidth()) / 2;
                int insetY = (imageHeight - frame.image.getHeight()) / 2;
                graphics.drawImage(frame.image, x + insetX, y + insetY, null);
                graphics.drawString(frame.label(), x + LABEL_PADDING, y + labelBaseline);
            }
        } finally {
            graphics.dispose();
        }
        FrameFiles.encode(canvas, List.of(destination));
    }

    private List<Frame> selectFrames() {
        var available = new ArrayList<>(candidates);
        if (available.getLast() != latest) available.add(latest);
        if (available.size() <= MAX_TILES) return available;

        var selected = new ArrayList<Frame>(MAX_TILES);
        var first = available.getFirst();
        selected.add(first);
        int next = 1;
        for (int i = 1; i < MAX_TILES - 1; i++) {
            double targetTick = first.tick + (latest.tick - first.tick) * (double) i / (MAX_TILES - 1);
            // Leave enough candidates for the remaining positions, including the last frame.
            int limit = available.size() - (MAX_TILES - i);
            while (next < limit && Math.abs(available.get(next + 1).tick - targetTick)
                < Math.abs(available.get(next).tick - targetTick)) next++;
            selected.add(available.get(next++));
        }
        selected.add(latest);
        return selected;
    }

    private static BufferedImage thumbnail(BufferedImage image) {
        double scale = Math.min(1.0, Math.min((double) TILE_SIZE / image.getWidth(),
            (double) (TILE_SIZE - LABEL_HEIGHT) / image.getHeight()));
        int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
        var thumbnail = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = thumbnail.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(image, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return thumbnail;
    }
}
