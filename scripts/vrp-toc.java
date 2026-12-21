// Reads the table of contents of one Rookie (VRP) release without downloading it.
//
// The mirror publishes a release as one password-protected 7z archive cut into `.7z.001`, `.002`, …
// volumes, and 7z keeps its header at the END of the last volume. So the names and sizes of the files
// inside a release can be had for a few megabytes of ranged reads - no game download - which is the
// only practical way to ask "how many releases carry an install.txt, save data, or a nested archive".
// This is a PC tool, not app code (AGENTS.md section 9: scripts live in scripts/). The app itself reads
// a whole downloaded release (unpack/ReleaseArchive.kt); nothing here is compiled into it.
//
// Run with a Java 17+ JDK and the two jars the app already uses:
//   "C:/Program Files/Android/Android Studio/jbr/bin/java" \
//     -cp "E:/gradle/caches/.../commons-compress-1.21.jar;E:/gradle/caches/.../xz-1.10.jar" \
//     scripts/vrp-toc.java --name "BattleGlide v52+0.4.0 -VRP"
//
// Options:
//   --name "Release name"   the release, as the mirror's own list spells it (fetched from --base)
//   --base URL              mirror root (default the one in data/VrpMirror.kt)
//   --key KEY               X-API-Key (default the one in data/VrpMirror.kt)
//   --password PASSWORD     archive password (default the one in data/VrpMirror.kt)
//   --parts f1,f2,...       local volume files instead of the network (for offline testing)
//   --sheet                 also print install.txt, if the release has one (this can be SLOW: a solid
//                           archive has to be decoded up to that entry, which may mean gigabytes)
//   --quiet                 summary lines only, no entry list
//
// Checked offline, without the mirror: --parts reads the two real fixtures the tests use
// (app/src/test/resources/vrp/release and release-sheet, password S3cretTest). To exercise the HTTP
// path, copy one fixture into a tree named the way the mirror names it - <md5(name + newline)> as a
// folder and <md5>.7z.NNN as the files - and serve it with any server that answers Range:206
// (Python's http.server needs a small Range handler; it does not answer one on its own). Both paths
// give the same answer for the same archive, which is the point of the check.

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;

public class VrpToc {

    private static final String DEFAULT_BASE = "https://go.srcdl1.xyz/";
    private static final String DEFAULT_KEY = "6ca62a7d57d5eff818789f441eac3af033877be9eed862865aea6d2afb6f2091";
    private static final String DEFAULT_PASSWORD = "gL59VfgPxoHR";
    private static final String USER_AGENT = "rclone/v1.70";
    private static final int BLOCK = 1024 * 1024;
    private static final int CACHE_BLOCKS = 6;

    /** A byte source that answers `from..from+length`, however it is stored: one volume of a release. */
    interface Part {
        long size();

        byte[] read(long from, int length) throws IOException;
    }

    /** The volumes of one archive, seen as a single seekable stream (the app has the same idea locally). */
    static final class Volumes implements SeekableByteChannel {
        final List<Part> parts = new ArrayList<>();
        long position;
        boolean open = true;
        long fetched;
        final Map<String, byte[]> cache =
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                        return size() > CACHE_BLOCKS;
                    }
                };

        long total() {
            long sum = 0;
            for (Part p : parts) sum += p.size();
            return sum;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            if (position >= total()) return -1;
            long offset = position;
            int index = 0;
            long start = 0;
            while (index < parts.size()) {
                long end = start + parts.get(index).size();
                if (offset < end) break;
                start = end;
                index++;
            }
            if (index == parts.size()) return -1;
            Part part = parts.get(index);
            long inPart = offset - start;
            int want = (int) Math.min((long) dst.remaining(), Math.min(part.size() - inPart, total() - offset));
            byte[] data = block(index, part, inPart, want);
            int skip = (int) (inPart - (inPart / BLOCK) * BLOCK);
            int available = Math.min(data.length - skip, want);
            dst.put(data, skip, available);
            position += available;
            return available;
        }

        /** One block-aligned fetch, reused between calls: a header walk asks for the same pages twice. */
        private byte[] block(int partIndex, Part part, long inPart, int want) throws IOException {
            long blockStart = (inPart / BLOCK) * BLOCK;
            int length = (int) Math.min((long) BLOCK, part.size() - blockStart);
            String key = partIndex + ":" + blockStart;
            byte[] cached = cache.get(key);
            if (cached != null) return cached;
            fetched += length;
            byte[] data = part.read(blockStart, length);
            cache.put(key, data);
            return data;
        }

        @Override
        public int write(ByteBuffer src) {
            throw new UnsupportedOperationException("read only");
        }

        @Override
        public long position() {
            return position;
        }

        @Override
        public SeekableByteChannel position(long newPosition) {
            position = newPosition;
            return this;
        }

        @Override
        public long size() {
            return total();
        }

        @Override
        public SeekableByteChannel truncate(long size) {
            throw new UnsupportedOperationException("read only");
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }

    static final class FilePart implements Part {
        private final Path path;
        private final long size;

        FilePart(Path path) throws IOException {
            this.path = path;
            this.size = Files.size(path);
        }

        @Override
        public long size() {
            return size;
        }

        @Override
        public byte[] read(long from, int length) throws IOException {
            try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(path.toFile(), "r")) {
                file.seek(from);
                byte[] out = new byte[length];
                file.readFully(out);
                return out;
            } catch (java.io.EOFException e) {
                throw new IOException("part " + path + " is shorter than stated", e);
            }
        }
    }

    static final class HttpPart implements Part {
        private final HttpClient http;
        private final String url;
        private final String key;
        private final long size;

        HttpPart(HttpClient http, String url, String key, long size) {
            this.http = http;
            this.url = url;
            this.key = key;
            this.size = size;
        }

        @Override
        public long size() {
            return size;
        }

        @Override
        public byte[] read(long from, int length) throws IOException {
            long to = Math.min(size - 1, from + length - 1);
            HttpRequest request =
                    HttpRequest.newBuilder(URI.create(url))
                            .header("X-API-Key", key)
                            .header("User-Agent", USER_AGENT)
                            .header("Range", "bytes=" + from + "-" + to)
                            .GET()
                            .build();
            try {
                HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() == 416) return new byte[0];
                if (response.statusCode() != 206) {
                    throw new IOException(
                            url + " answered " + response.statusCode() + " to a range request (206 expected)");
                }
                return response.body();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted fetching " + url, e);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        String base = DEFAULT_BASE;
        String key = DEFAULT_KEY;
        String password = DEFAULT_PASSWORD;
        String name = null;
        String partsArg = null;
        boolean sheet = false;
        boolean quiet = false;
        // Written as a loop rather than a switch chain: an option that takes a value reads the next
        // argument, so the loop reads every argument and skips over a value it has just consumed.
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--base": base = args[++i]; break;
                case "--key": key = args[++i]; break;
                case "--password": password = args[++i]; break;
                case "--name": name = args[++i]; break;
                case "--parts": partsArg = args[++i]; break;
                case "--sheet": sheet = true; break;
                case "--quiet": quiet = true; break;
                default: System.out.println("IGNORING unknown argument " + args[i]); break;
            }
        }
        if (name == null && partsArg == null) {
            System.out.println("give --name or --parts");
            System.exit(2);
            return;
        }

        Volumes volumes = new Volumes();
        if (partsArg != null) {
            for (String p : partsArg.split(",")) volumes.parts.add(new FilePart(Path.of(p.trim())));
        } else {
            HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(
                            java.time.Duration.ofSeconds(30))
                    .build();
            String folder = md5Hex(name + "\n");
            String root = base.endsWith("/") ? base : base + "/";
            for (int index = 1; index <= 999; index++) {
                String url = root + folder + "/" + folder + ".7z." + String.format("%03d", index);
                Long size = lengthOf(http, url, key);
                if (size == null) break;
                volumes.parts.add(new HttpPart(http, url, key, size));
            }
            if (volumes.parts.isEmpty()) {
                System.out.println("PARTS: none found at " + root + folder + "/");
                System.exit(1);
                return;
            }
        }

        long total = volumes.total();
        System.out.println("PARTS: " + volumes.parts.size() + " bytes=" + total);

        List<SevenZArchiveEntry> entries = new ArrayList<>();
        long uncompressed = 0;
        try (SevenZFile archive = new SevenZFile(volumes, password.toCharArray())) {
            for (SevenZArchiveEntry entry : archive.getEntries()) {
                entries.add(entry);
                if (!entry.isDirectory()) {
                    uncompressed += entry.getSize();
                    if (!quiet) {
                        System.out.println(
                                "  " + (entry.isDirectory() ? "d" : "-") + " " + entry.getSize() + "\t"
                                        + entry.getName());
                    }
                }
            }
        }

        String sheetName = null;
        boolean saveData = false;
        boolean nested = false;
        for (SevenZArchiveEntry entry : entries) {
            String n = entry.getName().replace('\\', '/');
            String leaf = n.substring(n.lastIndexOf('/') + 1);
            if (!entry.isDirectory() && leaf.equals("install.txt") && sheetName == null) sheetName = entry.getName();
            if (n.contains("/Android/data/") || n.startsWith("Android/data/")) saveData = true;
            if (!entry.isDirectory() && leaf.toLowerCase().endsWith(".7z")) nested = true;
        }
        System.out.println("ENTRIES: " + entries.size() + " uncompressed=" + uncompressed);
        System.out.println("SHEET: " + (sheetName == null ? "no" : "yes " + sheetName));
        System.out.println("SAVEDATA: " + (saveData ? "yes" : "no"));
        System.out.println("NESTED7Z: " + (nested ? "yes" : "no"));
        double ratio = total > 0 ? (double) uncompressed / (double) total : 0;
        System.out.printf("RATIO: %.2f%n", ratio);
        System.out.println("FETCH: bytes=" + volumes.fetched + " of " + total);

        if (sheet && sheetName != null) {
            // The header walk left the stream part way through. A second SevenZFile over the same
            // volumes starts from the signature like any other reader, so the position goes back to
            // zero. (The app never hits this: ReleaseArchive.open builds a fresh channel each time.)
            volumes.position(0);
            volumes.open = true;
            try (SevenZFile archive = new SevenZFile(volumes, password.toCharArray())) {
                SevenZArchiveEntry entry = null;
                for (SevenZArchiveEntry candidate : archive.getEntries()) {
                    if (candidate.getName().equals(sheetName)) {
                        entry = candidate;
                        break;
                    }
                }
                if (entry != null) {
                    java.io.InputStream in = archive.getInputStream(entry);
                    byte[] buffer = new byte[8192];
                    int count = in.read(buffer);
                    java.io.ByteArrayOutputStream text = new java.io.ByteArrayOutputStream();
                    while (count > 0) {
                        text.write(buffer, 0, count);
                        count = in.read(buffer);
                    }
                    System.out.println("SHEET-TEXT-BEGIN");
                    System.out.println(text.toString("UTF-8"));
                    System.out.println("SHEET-TEXT-END");
                }
            }
        }
    }

    /** The length the mirror states for [url], or null when it says the part is not there (404). */
    private static Long lengthOf(HttpClient http, String url, String key) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("X-API-Key", key)
                .header("User-Agent", USER_AGENT)
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();
        try {
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() == 404) return null;
            if (response.statusCode() != 200) {
                throw new IOException(url + " answered " + response.statusCode());
            }
            long stated = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
            return stated > 0 ? stated : 0L;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted asking about " + url, e);
        }
    }

    private static String md5Hex(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("MD5");
        byte[] hash = digest.digest(value.getBytes("UTF-8"));
        StringBuilder out = new StringBuilder();
        for (byte b : hash) out.append(String.format("%02x", b));
        return out.toString();
    }

}
