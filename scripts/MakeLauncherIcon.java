// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import org.jetbrains.skia.Data;
import org.jetbrains.skia.EncodedImageFormat;
import org.jetbrains.skia.Surface;
import org.jetbrains.skia.svg.SVGDOM;
import org.jetbrains.skia.svg.SVGLength;

/** Build-time only. Render the packaged SVG with the same Skia as Compose, without a window. */
class MakeLauncherIcon {
    public static void main(String[] args) throws Exception {
        byte[] source;
        try (var stream = Objects.requireNonNull(MakeLauncherIcon.class.getResourceAsStream("/icons/launcher.svg"),
                "Missing packaged resource: icons/launcher.svg")) {
            source = stream.readAllBytes();
        }
        int[] sizes = {16, 20, 24, 32, 40, 48, 64, 96, 128, 256};
        byte[][] frames = new byte[sizes.length][];
        try (var data = Data.Companion.makeFromBytes(source, 0, source.length);
             var svg = new SVGDOM(data);
             var root = Objects.requireNonNull(svg.getRoot(), "Invalid launcher SVG")) {
            for (int i = 0; i < sizes.length; i++) {
                var extent = new SVGLength(sizes[i]);
                root.setWidth(extent);
                root.setHeight(extent);
                try (var surface = Surface.Companion.makeRasterN32Premul(sizes[i], sizes[i])) {
                    svg.render(surface.getCanvas());
                    try (var image = surface.makeImageSnapshot();
                         var png = Objects.requireNonNull(image.encodeToData(EncodedImageFormat.PNG, 100, 6))) {
                        frames[i] = png.getBytes();
                    }
                }
            }
        }

        // Windows accepts RGBA PNG frames directly in an ICO; extent 0 encodes 256.
        int offset = 6 + 16 * sizes.length;
        var dir = ByteBuffer.allocate(offset).order(ByteOrder.LITTLE_ENDIAN);
        dir.putShort((short) 0).putShort((short) 1).putShort((short) sizes.length);
        for (int i = 0; i < sizes.length; i++) {
            dir.put((byte) sizes[i]).put((byte) sizes[i]).putShort((short) 0);
            dir.putShort((short) 1).putShort((short) 32).putInt(frames[i].length).putInt(offset);
            offset += frames[i].length;
        }
        try (var output = Files.newOutputStream(Path.of(args[0]))) {
            output.write(dir.array());
            for (var frame : frames) output.write(frame);
        }
    }
}
