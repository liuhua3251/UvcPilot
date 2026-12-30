package org.uvcpilot.camera;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** One short ASCII line, imported through Android's document picker. */
final class Pairing {
    static String read(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (in == null) throw new IOException("Missing document");
        int next;
        while ((next = in.read()) != -1) {
            if (bytes.size() >= 96) throw new IOException("Oversize document");
            bytes.write(next);
        }
        String line = new String(bytes.toByteArray(), StandardCharsets.US_ASCII);
        if (!line.matches("UVCPILOT1:[a-f0-9]{64}(\\r?\\n)?")) throw new IOException("Invalid pairing file");
        String hex = line.substring(10, 74);
        decode(hex);
        return hex;
    }

    static byte[] decode(String hex) {
        if (hex == null || !hex.matches("[a-f0-9]{64}") || hex.matches("0+"))
            throw new IllegalArgumentException("Invalid pairing key");
        byte[] result = new byte[32];
        for (int i = 0; i < result.length; i++)
            result[i] = (byte) Integer.parseInt(hex.substring(2*i, 2*i+2), 16);
        return result;
    }
}
