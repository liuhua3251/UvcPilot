package org.uvcpilot.camera;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

public final class PairingTest {
    private static String read(String text) throws IOException {
        return Pairing.read(new ByteArrayInputStream(text.getBytes(StandardCharsets.US_ASCII)));
    }

    public static void main(String[] args) throws Exception {
        String line = Files.readString(Paths.get(args[0]), StandardCharsets.US_ASCII);
        byte[] expected = System.in.readAllBytes();
        String hex = read(line);
        if (expected.length != 32 || !Arrays.equals(Pairing.decode(hex), expected))
            throw new AssertionError("Phone and board keys differ");
        if (!hex.equals(read(line.trim())) || !hex.equals(read(line.trim()+"\r\n")))
            throw new AssertionError("Line ending");
        for (String invalid : new String[]{"", line + line, line.trim() + " ", line.substring(1),
                line.substring(0, 73), "UVCPILOT1:" + "0".repeat(64), "X".repeat(97)}) {
            try { read(invalid); throw new AssertionError("Invalid file accepted"); }
            catch (IOException | IllegalArgumentException expectedError) { /* rejected */ }
        }
        System.out.println("Pairing: key equality, extraction, CRLF and rejection cases passed");
    }
}
