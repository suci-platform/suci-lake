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

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The id-map file: written whole as a new version and never replaced while mapped (Windows refuses that), the newest opened, older ones
 * swept; readers that refresh while another thread writes always see one whole map, and a map once opened never changes under its reader.
 */
class IdMapsTest {

    @TempDir
    Path tmp;

    /** A map of {@code n} ids, each filed under {@code generation}, so that a reader can tell which write it sees. */
    static IdMap generation(int generation, int n) {
        String[] ids = new String[n];
        int[] files = new int[n];
        for (int i = 0; i < n; i++) {
            ids[i] = String.format("id-%06d", i);
            files[i] = generation;
        }
        return IdMap.of(ids, files);
    }

    @Test
    void eachWriteIsANewVersionAndTheOldOnesGo() throws Exception {
        Path file = tmp.resolve("maps/trades.idmap");
        try (MappedIdMap a = IdMaps.write(generation(1, 10), file)) {
            assertThat(a.size()).isEqualTo(10);
            assertThat(a.file("id-000003")).isEqualTo(1);
            assertThat(a.file("absent")).isEqualTo(-1);
        }
        MappedIdMap held = IdMaps.open(file);
        try (MappedIdMap b = IdMaps.write(generation(2, 20), file)) {
            assertThat(b.size()).isEqualTo(20);
        }
        assertThat(held.size()).isEqualTo(10);                       // the reader's version never changes under it
        assertThat(held.file("id-000009")).isEqualTo(1);
        try (MappedIdMap c = IdMaps.open(file)) {
            assertThat(c.size()).isEqualTo(20);
            assertThat(c.file("id-000019")).isEqualTo(2);
        }
        try (Stream<Path> s = Files.list(file.getParent())) {
            List<String> left = s.map(p -> p.getFileName().toString()).toList();
            assertThat(left).noneMatch(n -> n.endsWith(".part"));
            assertThat(left).contains("trades.idmap.v2");
            if (!System.getProperty("os.name").toLowerCase().startsWith("windows")) {
                assertThat(left).containsExactly("trades.idmap.v2"); // elsewhere a mapped file can be deleted; Windows keeps it until released
            }
        }
        held.close();
        assertThat(IdMaps.delete(file) || System.getProperty("os.name").toLowerCase().startsWith("windows")).isTrue();
    }

    @Test
    void aFileOfTheFormatAtTheHostsNameIsStillOpened() throws Exception {
        Path file = tmp.resolve("old.idmap");
        try (MappedIdMap m = IdMaps.write(generation(7, 5), tmp.resolve("other.idmap"))) {
            Files.copy(tmp.resolve("other.idmap.v1"), file);
        }
        try (MappedIdMap m = IdMaps.open(file)) {
            assertThat(m.size()).isEqualTo(5);
            assertThat(m.file("id-000004")).isEqualTo(7);
        }
    }

    @Test
    void readersRefreshingWhileAnotherThreadWritesAlwaysSeeOneWholeMap() throws Exception {
        Path file = tmp.resolve("live.idmap");
        IdMaps.write(generation(0, 1), file).close();
        AtomicBoolean writing = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            Future<Integer> writer = pool.submit(() -> {
                for (int g = 1; g <= 200; g++) {
                    IdMaps.write(generation(g, 1 + g % 50), file).close();
                }
                writing.set(false);
                return 200;
            });
            List<Future<Integer>> readers = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                readers.add(pool.submit(() -> {
                    int seen = 0;
                    int last = -1;
                    while (writing.get() || seen == 0) {
                        try (MappedIdMap m = IdMaps.open(file)) {
                            int g = m.file("id-000000");
                            assertThat(m.size()).isEqualTo(1 + g % 50);        // the count and the ids are one write's
                            for (int i = 0; i < m.size(); i++) {
                                assertThat(m.file(m.id(i))).isEqualTo(g);
                            }
                            assertThat(g).isGreaterThanOrEqualTo(last);      // never an older map after a newer one
                            last = g;
                            seen++;
                        }
                    }
                    return seen;
                }));
            }
            assertThat(writer.get(60, TimeUnit.SECONDS)).isEqualTo(200);
            for (Future<Integer> r : readers) {
                assertThat(r.get(60, TimeUnit.SECONDS)).isPositive();
            }
            try (MappedIdMap m = IdMaps.open(file)) {
                assertThat(m.file("id-000000")).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void writersAtOnceEachTakeTheirOwnVersion() throws Exception {
        Path file = tmp.resolve("raced.idmap");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> all = new ArrayList<>();
            for (int w = 1; w <= 4; w++) {
                int writer = w;
                all.add(pool.submit(() -> {
                    for (int i = 0; i < 50; i++) {
                        try (MappedIdMap m = IdMaps.write(generation(writer, 3), file)) {
                            assertThat(m.size()).isEqualTo(3);
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : all) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        try (MappedIdMap m = IdMaps.open(file)) {
            assertThat(m.size()).isEqualTo(3);
            assertThat(m.file("id-000002")).isBetween(1, 4);
        }
    }
}
