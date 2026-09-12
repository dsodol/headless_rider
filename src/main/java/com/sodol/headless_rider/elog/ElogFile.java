// Copy of com.sodol.elog_engine.ElogFile from the elog_ide project.
package com.sodol.headless_rider.elog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;

/** File bytes and encoding are kept independently of the editor's undo history. */
public final class ElogFile {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    public record Contents(String text, byte[] bytes, Charset charset, byte[] bom, String delimiter) {}

    private ElogFile() {}

    public static Contents empty() {
        return new Contents("", new byte[0], StandardCharsets.UTF_8, new byte[0], "\r\n");
    }

    /** Normalize the opened path without expanding symbolic links or junctions. */
    public static Path canonicalPath(Path path) throws IOException {
        log.trace("Normalizing Elog document path {}", path);
        Path absolute = path.toAbsolutePath().normalize();
        return Files.exists(absolute) ? absolute.toRealPath(LinkOption.NOFOLLOW_LINKS) : absolute;
    }

    public static Contents read(Path path) throws IOException {
        log.trace("Reading Elog document {}", path);
        byte[] bytes = Files.readAllBytes(path);
        Charset charset = StandardCharsets.UTF_8;
        int skip = 0;
        if (bytes.length >= 3 && bytes[0] == (byte) 0xEF
                && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF) {
            skip = 3;
        } else if (bytes.length >= 2 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE) {
            charset = StandardCharsets.UTF_16LE;
            skip = 2;
        } else if (bytes.length >= 2 && bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xFF) {
            charset = StandardCharsets.UTF_16BE;
            skip = 2;
        }
        String text = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, skip, bytes.length - skip)).toString();
        return new Contents(text, bytes, charset, Arrays.copyOf(bytes, skip), delimiter(text));
    }

    public static boolean unchanged(Path path, Contents saved) throws IOException {
        log.trace("Checking Elog document bytes {}", path);
        return Files.exists(path) && Arrays.equals(Files.readAllBytes(path), saved.bytes());
    }

    /** File bytes for the text using the charset and BOM of a previously read document. */
    public static byte[] encode(String text, Contents previous) throws IOException {
        ByteBuffer encoded = previous.charset().newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(text));
        byte[] bytes = new byte[previous.bom().length + encoded.remaining()];
        System.arraycopy(previous.bom(), 0, bytes, 0, previous.bom().length);
        encoded.get(bytes, previous.bom().length, encoded.remaining());
        return bytes;
    }

    public static Contents write(Path path, String text, Contents previous) throws IOException {
        byte[] bytes = encode(text, previous);

        log.trace("Writing {} bytes to Elog document {}", bytes.length, path);
        // Replace the target of a file symlink, keeping the link and the editor path intact.
        Path destination = Files.isSymbolicLink(path) ? path.toRealPath() : path;
        log.trace("Using Elog save destination {}", destination);
        Path temporary = Files.createTempFile(destination.getParent(), ".elog-save-", ".tmp");
        boolean moved = false;
        try {
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                log.trace("Removing unsuccessful Elog save temporary file {}", temporary);
                Files.deleteIfExists(temporary);
            }
        }
        return new Contents(text, bytes, previous.charset(), previous.bom(), previous.delimiter());
    }

    /** Editor and engines work on LF text; the file delimiter returns on save. */
    public static String normalize(String source) {
        return source.indexOf('\r') < 0 ? source : source.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String delimiter(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') return "\n";
            if (c == '\r') return i + 1 < text.length() && text.charAt(i + 1) == '\n' ? "\r\n" : "\r";
        }
        return "\r\n";
    }
}
