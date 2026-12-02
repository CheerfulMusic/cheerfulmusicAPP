package com.qingfeng.music.server;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import javax.imageio.ImageIO;

/** Artwork fixture for isolated HTTP contracts; callers supply their H2 test server and session. */
public final class DistributionArtworkFixture {
    private DistributionArtworkFixture() {}
    public static HttpResponse<String> upload(HttpClient client, URI order, long revision, String csrf) throws Exception {
        if (!"127.0.0.1".equals(order.getHost())) throw new IllegalArgumentException("Artwork fixtures require a loopback test server");
        var image = new BufferedImage(3000, 3000, BufferedImage.TYPE_INT_RGB);
        var png = new ByteArrayOutputStream(); ImageIO.write(image, "png", png); image.flush();
        var body = new ByteArrayOutputStream();
        body.writeBytes("--artwork\r\nContent-Disposition: form-data; name=\"file\"; filename=\"cover.png\"\r\nContent-Type: image/png\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        body.writeBytes(png.toByteArray()); body.writeBytes("\r\n--artwork--\r\n".getBytes(StandardCharsets.UTF_8));
        return client.send(HttpRequest.newBuilder(URI.create(order + "/files/COVER?revision=" + revision))
                .header("X-XSRF-TOKEN", csrf).header("Content-Type", "multipart/form-data; boundary=artwork")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(), HttpResponse.BodyHandlers.ofString());
    }
}
