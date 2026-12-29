/*
 * Sūci Lake · Delta, Iceberg and plain files, loaded and read as one lake.
 *
 * Copyright (c) 2026 Ashutosh Sinha <ajsinha@gmail.com>.
 * All rights reserved.
 *
 * PROPRIETARY AND CONFIDENTIAL.
 *
 * This file is the confidential and proprietary property of Ashutosh Sinha.
 * Unauthorised copying, use, modification, distribution or disclosure of this
 * file, via any medium, is strictly prohibited except with the express prior
 * written permission of the copyright holder.
 *
 * See the LICENSE file in the root of this repository for the full terms.
 */
package com.ash.suci.lake.read;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * The product's one id-map file format: {@code LKIDMAP1}, the count, the files (int each), the ids' end offsets (int each) and the ids'
 * UTF-8 bytes. Where the files live, how long and how many is the host's: it gives the path.
 *
 * <p>A mapped file is never replaced: Windows refuses to replace or delete a file while it is mapped, and elsewhere a reader would see it
 * change. Each {@link #write} makes a new version beside the name the host gave, {@code <name>.v<n>}, whole or not at all (a temporary file
 * linked to a name no one has used), and {@link #open} maps the newest. Older versions are deleted when they no longer are the newest; one
 * still mapped by a reader on Windows stays until a later write or {@link #delete} finds it released. A reader holding a map keeps reading the
 * version it mapped, which never changes.
 */
public final class IdMaps {

    private static final byte[] MAGIC = "LKIDMAP1".getBytes(StandardCharsets.US_ASCII);
    private static final String VERSION = ".v";
    private static final int TRIES = 20;

    private IdMaps() {
    }

    /** Writes {@code map} as the newest version of {@code file} (whole or not at all) and maps it (or a newer one another writer made meanwhile). */
    public static MappedIdMap write(IdMap map, Path file) throws IOException {
        int n = map.size();
        byte[][] ids = new byte[n][];
        long blob = 0;
        for (int i = 0; i < n; i++) {
            ids[i] = map.id(i).getBytes(StandardCharsets.UTF_8);
            blob += ids[i].length;
        }
        long total = MAGIC.length + 4L + 8L * n + blob;
        if (total > Integer.MAX_VALUE) {
            throw new IOException("an id map of " + n + " ids is too large for one file: " + total + " bytes");
        }
        ByteBuffer b = ByteBuffer.allocate((int) total).order(ByteOrder.LITTLE_ENDIAN);
        b.put(MAGIC).putInt(n);
        for (int i = 0; i < n; i++) {
            b.putInt(map.file(map.id(i)));
        }
        int end = 0;
        for (byte[] id : ids) {
            end += id.length;
            b.putInt(end);
        }
        for (byte[] id : ids) {
            b.put(id);
        }
        Path parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, file.getFileName().toString(), ".part");
        Path written;
        try {
            Files.write(tmp, b.array());
            written = claimNextVersion(tmp, file);
        } finally {
            Files.deleteIfExists(tmp);
        }
        MappedIdMap mapped;
        try {
            mapped = map(written);
        } catch (NoSuchFileException | AccessDeniedException superseded) {
            return open(file);                                       // another writer's newer version came and swept this one: that is current
        }
        sweep(file, version(written, file));
        return mapped;
    }

    /** Maps the newest version of an id-map file written by {@link #write} (or a file of the format at {@code file} itself, if none). */
    public static MappedIdMap open(Path file) throws IOException {
        IOException last = null;
        for (int t = 0; t < TRIES; t++) {
            Path newest = newest(file);
            try {
                return map(newest);
            } catch (NoSuchFileException | AccessDeniedException gone) {
                last = gone;                                         // a newer version was written and this one deleted meanwhile: look again
            }
        }
        throw last;
    }

    /** Deletes every version of {@code file} that no reader holds mapped; true when none is left. */
    public static boolean delete(Path file) throws IOException {
        sweep(file, Long.MAX_VALUE);
        return versions(file).isEmpty() && Files.notExists(file);
    }

    /** The temporary file linked to the first version name after the newest; another writer taking that name first moves it on. */
    private static Path claimNextVersion(Path tmp, Path file) throws IOException {
        for (int t = 0; t < TRIES; t++) {
            long next = versions(file).stream().mapToLong(v -> version(v, file)).max().orElse(0) + 1;
            Path target = file.resolveSibling(file.getFileName() + VERSION + next);
            try {
                try {
                    Files.createLink(target, tmp);                   // atomic and never replaces: a version once written never changes
                } catch (UnsupportedOperationException | FileSystemException noLinks) {
                    if (noLinks instanceof FileAlreadyExistsException taken) {
                        throw taken;
                    }
                    Files.move(tmp, target);                         // a file system without hard links: refuses a name that exists
                }
                return target;
            } catch (FileAlreadyExistsException taken) {
                // another writer took this version: the next one
            }
        }
        throw new IOException("no free version name for the id map " + file + " after " + TRIES + " tries");
    }

    private static Path newest(Path file) throws IOException {
        return versions(file).stream().max(java.util.Comparator.comparingLong(v -> version(v, file))).orElse(file);
    }

    /** Deletes the versions below {@code keep}, and the file of the host's name itself; one still mapped (Windows) is left for later. */
    private static void sweep(Path file, long keep) throws IOException {
        List<Path> old = new ArrayList<>(versions(file).stream().filter(v -> version(v, file) < keep).toList());
        old.add(file);
        for (Path v : old) {
            try {
                Files.deleteIfExists(v);
            } catch (IOException mapped) {
                // still mapped by a reader (Windows): the next write or delete removes it
            }
        }
    }

    private static List<Path> versions(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        String prefix = file.getFileName() + VERSION;
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(parent)) {
            return out;
        }
        try (DirectoryStream<Path> d = Files.newDirectoryStream(parent)) {
            for (Path p : d) {
                String name = p.getFileName().toString();
                if (name.startsWith(prefix) && name.length() > prefix.length() && name.substring(prefix.length()).chars().allMatch(Character::isDigit)
                        && name.length() - prefix.length() < 19) {
                    out.add(file.resolveSibling(name));
                }
            }
        }
        return out;
    }

    private static long version(Path v, Path file) {
        return Long.parseLong(v.getFileName().toString().substring(file.getFileName().toString().length() + VERSION.length()));
    }

    private static MappedIdMap map(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            ByteBuffer m = ch.map(FileChannel.MapMode.READ_ONLY, 0, size).order(ByteOrder.LITTLE_ENDIAN);
            byte[] magic = new byte[MAGIC.length];
            if (size < MAGIC.length + 4) {
                throw new IOException(file + " is not an id-map file");
            }
            m.get(0, magic);
            if (!java.util.Arrays.equals(magic, MAGIC)) {
                throw new IOException(file + " is not an id-map file");
            }
            return new Mapped(m, m.getInt(MAGIC.length), size);
        }
    }

    private static final class Mapped implements MappedIdMap {
        private final ByteBuffer m;
        private final int n;
        private final long size;
        private final int files;
        private final int ends;
        private final int blob;
        private volatile boolean closed;

        Mapped(ByteBuffer m, int n, long size) {
            this.m = m;
            this.n = n;
            this.size = size;
            this.files = MAGIC.length + 4;
            this.ends = files + 4 * n;
            this.blob = ends + 4 * n;
        }

        private void open() {
            if (closed) {
                throw new IllegalStateException("the id map was closed");
            }
        }

        @Override
        public int size() {
            return n;
        }

        @Override
        public String id(int i) {
            open();
            int from = i == 0 ? 0 : m.getInt(ends + 4 * (i - 1));
            int to = m.getInt(ends + 4 * i);
            byte[] b = new byte[to - from];
            m.get(blob + from, b);
            return new String(b, StandardCharsets.UTF_8);
        }

        @Override
        public int file(String id) {
            open();
            int lo = 0, hi = n - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                int c = id(mid).compareTo(id);
                if (c < 0) {
                    lo = mid + 1;
                } else if (c > 0) {
                    hi = mid - 1;
                } else {
                    return m.getInt(files + 4 * mid);
                }
            }
            return -1;
        }

        @Override
        public long bytes() {
            return 64;
        }

        @Override
        public long fileBytes() {
            return size;
        }

        @Override
        public boolean closed() {
            return closed;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
