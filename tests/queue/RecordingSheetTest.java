package mcagent;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;

public final class RecordingSheetTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static BufferedImage frame(int tick, int width, int height) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var pixels = new int[width];
        Arrays.fill(pixels, 0xB80000 | tick);
        for (int y = 0; y < height; y++) image.setRGB(0, y, width, 1, pixels, 0, width);
        return image;
    }

    private static BufferedImage read(Path path) throws IOException {
        var image = ImageIO.read(path.toFile());
        check(image != null, "expected a PNG at " + path);
        check(image.getWidth() <= 2048 && image.getHeight() <= 2048, "canvas exceeds 2048 pixels");
        return image;
    }

    private static Map<Integer, Rectangle> frames(BufferedImage image) {
        var result = new LinkedHashMap<Integer, Rectangle>();
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int rgb = image.getRGB(x, y) & 0xFFFFFF;
                if ((rgb & 0xFF0000) != 0xB80000 || (rgb & 0xFFFF) > 600) continue;
                int tick = rgb & 0xFFFF;
                var bounds = result.get(tick);
                if (bounds == null) result.put(tick, new Rectangle(x, y, 1, 1));
                else bounds.add(new Rectangle(x, y, 1, 1));
            }
        }
        return result;
    }

    private static void coincidentEndpoints(Path path) throws IOException {
        var sheet = new RecordingSheet(path);
        var image = frame(0, 180, 120);
        sheet.add(0, image);
        sheet.add(0, image);
        sheet.save();
        var saved = read(path);
        var tiles = frames(saved);
        check(tiles.size() == 1 && tiles.containsKey(0), "frame at tick 0 is missing");
        check(saved.getWidth() == 180 && saved.getHeight() < 240, "duplicate tile at tick 0");
    }

    private static void nonPeriodicEndpoint(Path path) throws IOException {
        var sheet = new RecordingSheet(path);
        List<Integer> ticks = List.of(0, 5, 10, 12);
        for (int tick : ticks) sheet.add(tick, frame(tick, 180, 120));
        sheet.save();
        var saved = read(path);
        var tiles = frames(saved);
        check(new ArrayList<>(tiles.keySet()).equals(ticks), "expected frames at ticks " + ticks);
        for (var tile : tiles.values()) {
            boolean labeled = false;
            int bottom = tile.y + tile.height;
            for (int y = bottom; y < Math.min(bottom + 20, saved.getHeight()); y++) {
                for (int x = tile.x; x < tile.x + tile.width; x++) {
                    if ((saved.getRGB(x, y) & 0xFFFFFF) == 0xFFFFFF) labeled = true;
                }
            }
            check(labeled, "missing tick label below tile " + tile);
        }
    }

    private static void samplesLongRecording(Path path) throws IOException {
        for (int last : new int[]{15, 16, 600}) {
            var sheet = new RecordingSheet(path);
            for (int tick = 0; tick <= last; tick++) sheet.add(tick, frame(tick, 1024, 512));
            sheet.save();
            var ticks = new ArrayList<>(frames(read(path)).keySet());
            check(ticks.size() == 16, "expected 16 frames for final tick " + last + ", got " + ticks);
            check(ticks.getFirst() == 0 && ticks.getLast() == last, "recording lost an endpoint");
            for (int i = 1; i < ticks.size(); i++) {
                int gap = ticks.get(i) - ticks.get(i - 1);
                check(gap > 0 && gap <= Math.ceil(last / 15.0 * 1.8),
                    "frames leave a large gap in time: " + ticks);
            }
        }
    }

    private static void mixedAspectRatios(Path path) throws IOException {
        var sheet = new RecordingSheet(path);
        sheet.add(0, frame(0, 720, 360));
        sheet.add(1, frame(1, 360, 720));
        sheet.save();
        var tiles = frames(read(path));
        var wide = tiles.get(0);
        var tall = tiles.get(1);
        check(wide != null && tall != null && wide.x + wide.width <= tall.x, "tiles overlap or are missing");
        check(Math.abs(wide.width - wide.height * 2) <= 1, "wide thumbnail is stretched");
        check(Math.abs(tall.height - tall.width * 2) <= 1, "tall thumbnail is stretched");
    }

    private static void replacesDestinationAndCleansUpOnFailure(Path directory) throws IOException {
        var path = directory.resolve("replace.png");
        Files.writeString(path, "old contents");
        var sheet = new RecordingSheet(path);
        try {
            sheet.save();
            throw new AssertionError("empty recording saved successfully");
        } catch (IOException expected) {
            check(Files.readString(path).equals("old contents"), "empty recording replaced old file");
        }
        sheet.add(0, frame(0, 180, 120));
        sheet.save();
        read(path);

        var occupied = Files.createDirectory(directory.resolve("occupied.png"));
        var marker = occupied.resolve("marker");
        Files.createFile(marker);
        sheet = new RecordingSheet(occupied);
        sheet.add(0, frame(0, 180, 120));
        try {
            sheet.save();
            throw new AssertionError("replaced a nonempty directory");
        } catch (IOException expected) {
            check(Files.isRegularFile(marker), "failed save modified the destination");
            try (var files = Files.list(directory)) {
                check(files.noneMatch(file -> file.getFileName().toString().startsWith(".minecraft-agent-")),
                    "failed save left a temporary file nearby");
            }
        }
    }

    public static void main(String[] args) throws IOException {
        var directory = Files.createTempDirectory("recording-sheet-test-");
        try {
            var path = directory.resolve("sheet.png");
            coincidentEndpoints(path);
            nonPeriodicEndpoint(path);
            samplesLongRecording(path);
            mixedAspectRatios(path);
            replacesDestinationAndCleansUpOnFailure(directory);
        } finally {
            try (var files = Files.walk(directory)) {
                for (var path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
