import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/** JDK 21 build tool. Keep the loader JAR executable and the engine independently runnable. */
public final class ReleaseJar {
    // Class names, descriptors, generic signatures and literal Class.forName names
    // are ASCII substrings of the class file. Conservative matches are intentional.
    static final Pattern NETTY = Pattern.compile("io[./]netty(?:[./][a-zA-Z0-9_$]+)+");
    static final String PREFIX = "io/netty/";
    static final LocalDateTime DATE = LocalDateTime.of(2000, 1, 1, 0, 0);

    static Set<String> reachable(Map<String,byte[]> files) {
        Map<String,List<String>> families = new HashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        for (String path : files.keySet()) {
            if (!path.endsWith(".class")) continue;
            if (!path.startsWith(PREFIX)) {
                queue.add(path);
                continue;
            }
            String name = path.substring(0, path.length()-6).split("[$]", 2)[0];
            families.computeIfAbsent(name, k -> new ArrayList<>()).add(path);
            // Retain platform detection, internal logging, and shaded queues
            // that Netty can load dynamically on different JDKs.
            if (name.startsWith("io/netty/util/")) queue.add(path);
        }
        Set<String> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            String path = queue.removeFirst();
            if (!seen.add(path)) continue;
            var matcher = NETTY.matcher(new String(files.get(path), StandardCharsets.ISO_8859_1));
            while (matcher.find()) {
                String name = matcher.group().replace('.', '/').split("[$]", 2)[0];
                var family = families.remove(name);
                if (family != null) queue.addAll(family);
            }
        }
        return seen;
    }

    public static void main(String[] args) throws IOException {
        boolean engine = args[0].equals("engine");
        Map<String,byte[]> files = new TreeMap<>();
        try (ZipFile input = new ZipFile(args[1])) {
            var entries = input.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (engine && e.isDirectory()) continue;
                try (InputStream in = input.getInputStream(e)) {
                    files.put(e.getName(), in.readAllBytes());
                }
            }
        }
        if (engine) {
            Set<String> keep = reachable(files);
            int before = files.size();
            files.keySet().removeIf(n -> n.startsWith(PREFIX) && n.endsWith(".class") && !keep.contains(n));
            System.out.println("Omitted " + (before-files.size()) + " unreachable Netty classes");
        }
        try (var out = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(Path.of(args[2]))))) {
            out.setLevel(Deflater.BEST_COMPRESSION);
            // Compress the entire engine once, across class boundaries.
            String manifest = "META-INF/MANIFEST.MF";
            add(out, manifest, files.remove(manifest), engine);
            for (var entry : files.entrySet()) add(out, entry.getKey(), entry.getValue(), engine);
        }
    }

    static void add(ZipOutputStream out, String name, byte[] data, boolean stored) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTimeLocal(DATE);
        if (stored || name.endsWith("/")) {
            CRC32 crc = new CRC32();
            crc.update(data);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(data.length);
            entry.setCrc(crc.getValue());
        }
        out.putNextEntry(entry);
        out.write(data);
        out.closeEntry();
    }
}
