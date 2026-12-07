package mcagent;

import com.mojang.blaze3d.platform.NativeImage;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import javax.imageio.ImageIO;

/** Encodes a readback once for both the MCP image and explicitly named files. */
final class FrameFiles {
    static BufferedImage rgb(NativeImage image) {
        var rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        rgb.setRGB(0, 0, image.getWidth(), image.getHeight(), image.getPixels(), 0, image.getWidth());
        return rgb;
    }

    static byte[] encode(NativeImage image, List<Path> destinations) throws IOException {
        return encode(rgb(image), destinations);
    }

    static byte[] encode(BufferedImage image, List<Path> destinations) throws IOException {
        var buffer = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "PNG", buffer)) throw new IOException("PNG encoder is unavailable");
        byte[] png = buffer.toByteArray();
        for (Path path : destinations) write(path, png);
        return png;
    }

    static void write(Path destination, byte[] png) throws IOException {
        Path path = destination.toAbsolutePath();
        Path parent = path.getParent();
        if (parent == null) throw new IOException("image path has no parent: " + path);
        Path temp = Files.createTempFile(parent, ".minecraft-agent-", ".png");
        try {
            Files.write(temp, png);
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
