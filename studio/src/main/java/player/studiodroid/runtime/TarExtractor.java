package player.studiodroid.runtime;

import android.system.ErrnoException;
import android.system.Os;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Unpacks a (decompressed) tar stream as an unprivileged app, which Android's own tar cannot do
 * for a Linux root filesystem: directories are created owner-writable (a read-only one would stop
 * its own contents being written), hard links become copies (apps may not call link()), and
 * device nodes and FIFOs are skipped. Understands ustar, GNU long names and pax path headers.
 */
public final class TarExtractor {
    interface Progress {
        void entry(String name);
    }

    private final File root;
    private final int stripComponents;
    private final List<String[]> hardLinks = new ArrayList<>();
    /** One buffer for every entry: a new 64 KB array per entry (directories and links too) came to ~1.6 GB of
     *  garbage over the Void rootfs's ~25,000 entries. */
    private final byte[] buf = new byte[1 << 16];

    TarExtractor(File root, int stripComponents) {
        this.root = root;
        this.stripComponents = stripComponents;
    }

    void extract(InputStream in, Progress progress) throws IOException {
        byte[] header = new byte[512];
        String longName = null, longLink = null;
        while (true) {
            if (!readFully(in, header))
                break;
            if (isZero(header))
                break;
            String name = longName != null ? longName : headerName(header);
            String link = longLink != null ? longLink : string(header, 157, 100);
            longName = longLink = null;
            char type = (char) (header[156] == 0 ? '0' : header[156]);
            long size = octal(header, 124, 12);
            int mode = (int) octal(header, 100, 8);

            if (type == 'L' || type == 'K') {               // GNU long name / long link
                String value = new String(readData(in, size), StandardCharsets.UTF_8).replaceAll("\0+$", "");
                if (type == 'L') longName = value; else longLink = value;
                continue;
            }
            if (type == 'x') {                               // pax extended header for the next entry
                for (String record : new String(readData(in, size), StandardCharsets.UTF_8).split("\n")) {
                    int space = record.indexOf(' '), eq = record.indexOf('=');
                    if (space < 0 || eq < 0) continue;
                    String key = record.substring(space + 1, eq), value = record.substring(eq + 1);
                    if (key.equals("path")) longName = value;
                    if (key.equals("linkpath")) longLink = value;
                }
                continue;
            }
            if (type == 'g') {                               // pax global header: nothing we use
                skip(in, size);
                continue;
            }

            String relative = strip(name);
            File target = relative == null ? null : safe(relative);
            if (target == null) {
                skip(in, size);
                continue;
            }
            if (progress != null)
                progress.entry(relative);
            switch (type) {
                case '5':
                    mkdirs(target);
                    break;
                case '2':
                    mkdirs(target.getParentFile());
                    target.delete();
                    try {
                        Os.symlink(link, target.getPath());
                    } catch (ErrnoException e) {
                        throw new IOException("symlink " + target + " -> " + link, e);
                    }
                    break;
                case '1':
                    String from = strip(link);
                    if (from != null)
                        hardLinks.add(new String[]{from, relative});
                    break;
                case '0': case '7':
                    mkdirs(target.getParentFile());
                    target.delete();
                    try (FileOutputStream out = new FileOutputStream(target)) {
                        copy(in, out, size);
                    }
                    chmod(target, (mode & 0777) | 0600);
                    skipPadding(in, size);
                    continue;
                default:                                     // devices, FIFOs: not usable by an app
                    break;
            }
            skip(in, size);
        }
        for (String[] pair : hardLinks) {                    // copies, once every source exists
            File from = safe(pair[0]), to = safe(pair[1]);
            if (from == null || to == null || !from.exists())
                continue;
            mkdirs(to.getParentFile());
            Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private String strip(String name) {
        String[] parts = name.split("/");
        StringBuilder out = new StringBuilder();
        int skipped = 0;
        for (String part : parts) {
            if (part.isEmpty() || part.equals("."))
                continue;
            if (skipped < stripComponents) {
                skipped++;
                continue;
            }
            if (out.length() > 0) out.append('/');
            out.append(part);
        }
        return out.length() == 0 ? null : out.toString();
    }

    /** The target inside root, or null for names that would escape it ("..", absolute). */
    private File safe(String relative) {
        if (relative.startsWith("/") || relative.equals("..") || relative.startsWith("../") || relative.contains("/../"))
            return null;
        return new File(root, relative);
    }

    private static void mkdirs(File dir) throws IOException {
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            throw new IOException("mkdir " + dir);
        if (dir != null)
            chmod(dir, 0755);
    }

    private static void chmod(File f, int mode) {
        try {
            Os.chmod(f.getPath(), mode);
        } catch (ErrnoException ignored) {
        }
    }

    private static String headerName(byte[] h) {
        String name = string(h, 0, 100);
        String prefix = string(h, 345, 155);
        boolean ustar = new String(h, 257, 5, StandardCharsets.US_ASCII).equals("ustar");
        return ustar && !prefix.isEmpty() ? prefix + "/" + name : name;
    }

    private static String string(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) end++;
        return new String(h, off, end - off, StandardCharsets.UTF_8);
    }

    private static long octal(byte[] h, int off, int len) {
        if ((h[off] & 0x80) != 0) {                          // base-256 for big sizes
            long v = h[off] & 0x7f;
            for (int i = off + 1; i < off + len; i++) v = (v << 8) | (h[i] & 0xff);
            return v;
        }
        long v = 0;
        for (int i = off; i < off + len; i++) {
            byte b = h[i];
            if (b == 0 || b == ' ') { if (v > 0) break; else continue; }
            v = v * 8 + (b - '0');
        }
        return v;
    }

    private static boolean isZero(byte[] h) {
        for (byte b : h) if (b != 0) return false;
        return true;
    }

    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int got = 0;
        while (got < buf.length) {
            int n = in.read(buf, got, buf.length - got);
            if (n < 0) return got > 0 && false;
            got += n;
        }
        return true;
    }

    private byte[] readData(InputStream in, long size) throws IOException {
        byte[] data = new byte[(int) size];
        if (!readFully(in, data)) throw new IOException("truncated tar");
        skipPadding(in, size);
        return data;
    }

    private void copy(InputStream in, FileOutputStream out, long size) throws IOException {
        long left = size;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new IOException("truncated tar");
            out.write(buf, 0, n);
            left -= n;
        }
    }

    private void skip(InputStream in, long size) throws IOException {
        long total = size + pad(size);   // (0 for directories and links: nothing read)
        while (total > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, total));
            if (n < 0) throw new IOException("truncated tar");
            total -= n;
        }
    }

    private void skipPadding(InputStream in, long size) throws IOException {
        long p = pad(size);
        while (p > 0) {
            int n = in.read(buf, 0, (int) p);
            if (n < 0) throw new IOException("truncated tar");
            p -= n;
        }
    }

    private static long pad(long size) {
        return (512 - (size % 512)) % 512;
    }
}
