package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionArtwork;
import com.qingfeng.music.common.exception.DomainException;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DistributionArtworkTest {
    @Test void cropsFromOriginalAndProducesRgb3000ArtworkWithoutReplacingTheSource() throws Exception {
        var image = new BufferedImage(4000, 3000, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics(); g.setColor(Color.RED); g.fillRect(0, 0, 4000, 3000);
        g.setColor(Color.BLUE); g.fillRect(1000, 0, 3000, 3000); g.dispose();
        var original = encode(image, "png"); image.flush();
        var result = DistributionArtwork.prepare(original, new DistributionArtwork.Crop(1000, 0, 3000));
        assertArrayEquals(original, result.original());
        assertTrue(DistributionArtwork.inspect(result.bytes()).ready());
        var delivered = ImageIO.read(new ByteArrayInputStream(result.bytes()));
        assertEquals(BufferedImage.TYPE_3BYTE_BGR, delivered.getType());
        var pixel = new Color(delivered.getRGB(30, 30));
        assertTrue(pixel.getBlue() > 240 && pixel.getRed() < 20);
        delivered.flush();
        assertEquals(3000, result.attachment().width());
    }

    @Test void normalizesLargeSmallAndNonSquareArtwork() throws Exception {
        var large = new BufferedImage(3200, 3200, BufferedImage.TYPE_INT_RGB);
        assertTrue(DistributionArtwork.inspect(DistributionArtwork.prepare(encode(large, "png"), null).bytes()).ready()); large.flush();
        var small = new BufferedImage(1024, 800, BufferedImage.TYPE_INT_ARGB);
        var result = DistributionArtwork.prepare(encode(small, "png"), new DistributionArtwork.Crop(0, 0, 800)); small.flush();
        assertTrue(DistributionArtwork.inspect(result.bytes()).ready());
        assertEquals(3000, result.attachment().width());
        var decoded = ImageIO.read(new ByteArrayInputStream(result.bytes()));
        assertEquals(Color.WHITE.getRGB(), decoded.getRGB(0, 0)); decoded.flush();
        var rectangle = new BufferedImage(160, 320, BufferedImage.TYPE_INT_RGB);
        var graphics = rectangle.createGraphics();
        graphics.setColor(Color.RED); graphics.fillRect(0, 0, 160, 320);
        graphics.setColor(Color.BLUE); graphics.fillRect(0, 80, 160, 160); graphics.dispose();
        var centered = DistributionArtwork.prepare(encode(rectangle, "png"), null); rectangle.flush();
        assertTrue(DistributionArtwork.inspect(centered.bytes()).ready());
        var output = ImageIO.read(new ByteArrayInputStream(centered.bytes()));
        assertTrue(new Color(output.getRGB(20, 20)).getBlue() > 240);
        assertTrue(new Color(output.getRGB(2980, 2980)).getBlue() > 240); output.flush();
    }

    @Test void rejectsInvalidCropsFakeImagesAndOversizedInputs() throws Exception {
        var image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        var bytes = encode(image, "png"); image.flush();
        assertThrows(DomainException.class, () -> DistributionArtwork.prepare(bytes, new DistributionArtwork.Crop(-1, 0, 32)));
        assertThrows(DomainException.class, () -> DistributionArtwork.prepare(bytes, new DistributionArtwork.Crop(0, 0, Integer.MAX_VALUE)));
        assertThrows(DomainException.class, () -> DistributionArtwork.inspect(new byte[DistributionArtwork.MAX_BYTES + 1]));
        assertThrows(DomainException.class, () -> DistributionArtwork.inspect("not an image".getBytes()));
    }

    @Test void exifOrientationMatchesBrowserCropCoordinatesAndIsRemovedFromDelivery() throws Exception {
        var image = new BufferedImage(3200, 3000, BufferedImage.TYPE_INT_RGB);
        byte[] jpeg = encode(image, "jpeg"); image.flush();
        byte[] exif = { (byte)255,(byte)225,0,34,'E','x','i','f',0,0,'I','I',42,0,8,0,0,0,1,0,18,1,3,0,1,0,0,0,6,0,0,0,0,0,0,0 };
        var bytes = new ByteArrayOutputStream(); bytes.write(jpeg, 0, 2); bytes.write(exif); bytes.write(jpeg, 2, jpeg.length - 2);
        assertEquals(3000, DistributionArtwork.inspect(bytes.toByteArray()).width());
        var result = DistributionArtwork.prepare(bytes.toByteArray(), new DistributionArtwork.Crop(0, 200, 3000));
        assertTrue(DistributionArtwork.inspect(result.bytes()).ready());
    }

    static byte[] encode(BufferedImage image, String format) throws Exception {
        var bytes = new ByteArrayOutputStream(); assertTrue(ImageIO.write(image, format, bytes)); return bytes.toByteArray();
    }
}
