package com.apocollis.chunksteward.server;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiTerrainRequestsTest {
    private static final long TTL = 1_000_000_000L;

    private static long[] row(int count) {
        long[] out = new long[count];
        for (int i = 0; i < count; i++) {
            out[i] = ChunkLong.pack(i, 0);
        }
        return out;
    }

    private static final class Fake implements ApiTerrainRequests.View {
        final Set<Long> done = new HashSet<Long>();
        final Set<Long> ready = new HashSet<Long>();

        @Override
        public boolean done(int dimension, int x, int z) {
            return done.contains(ChunkLong.pack(x, z));
        }

        @Override
        public boolean ready(int dimension, int x, int z) {
            return ready.contains(ChunkLong.pack(x, z));
        }
    }

    @Test
    void chunksAreQueuedInRequestOrderUpToTheWindow() {
        ApiTerrainRequests requests = new ApiTerrainRequests();
        int id = requests.add(0, row(10), 0L, TTL, 100, 400);
        assertTrue(id > 0);
        ApiTerrainRequests.Wanted wanted = requests.collect(3, 32, 1L, new Fake());
        assertEquals(3, wanted.queue.size());
        assertEquals(0, wanted.queue.get(0)[1]);
        assertEquals(2, wanted.queue.get(2)[1]);
        assertEquals(10, wanted.keep.size());
    }

    @Test
    void loadedChunksLeaveTheRequestAndTheNextOnesMoveUp() {
        ApiTerrainRequests requests = new ApiTerrainRequests();
        requests.add(0, row(10), 0L, TTL, 100, 400);
        Fake view = new Fake();
        view.done.add(ChunkLong.pack(0, 0));
        view.done.add(ChunkLong.pack(1, 0));
        ApiTerrainRequests.Wanted wanted = requests.collect(2, 32, 1L, view);
        assertEquals(2, wanted.queue.get(0)[1]);
        assertEquals(3, wanted.queue.get(1)[1]);
        assertEquals(8, requests.total());
    }

    @Test
    void aReadyResultStaysWantedButIsNotQueuedAgain() {
        ApiTerrainRequests requests = new ApiTerrainRequests();
        requests.add(0, row(4), 0L, TTL, 100, 400);
        Fake view = new Fake();
        view.ready.add(ChunkLong.pack(0, 0));
        ApiTerrainRequests.Wanted wanted = requests.collect(8, 32, 1L, view);
        assertEquals(3, wanted.queue.size());
        assertEquals(1, wanted.ready);
        assertTrue(wanted.keep.contains(new PipelineKey(0, 0, 0)));
    }

    @Test
    void nothingMoreIsQueuedOnceTheReadyCapIsReached() {
        ApiTerrainRequests requests = new ApiTerrainRequests();
        requests.add(0, row(6), 0L, TTL, 100, 400);
        Fake view = new Fake();
        view.ready.add(ChunkLong.pack(0, 0));
        view.ready.add(ChunkLong.pack(1, 0));
        ApiTerrainRequests.Wanted wanted = requests.collect(8, 2, 1L, view);
        assertTrue(wanted.queue.isEmpty());
    }

    @Test
    void aRequestExpiresAndASecondRequestFollowsTheFirst() {
        ApiTerrainRequests requests = new ApiTerrainRequests();
        requests.add(0, row(2), 0L, TTL, 100, 400);
        long[] other = {ChunkLong.pack(50, 50)};
        requests.add(0, other, 0L, 5 * TTL, 100, 400);
        ApiTerrainRequests.Wanted first = requests.collect(8, 32, 1L, new Fake());
        assertEquals(3, first.queue.size());
        assertEquals(50, first.queue.get(2)[1]);
        ApiTerrainRequests.Wanted later = requests.collect(8, 32, 2 * TTL, new Fake());
        assertEquals(1, later.queue.size());
        assertEquals(50, later.queue.get(0)[1]);
    }

    @Test
    void releaseEndsARequestAndCapsAreEnforced() {
        ApiTerrainRequests requests = new ApiTerrainRequests();
        int id = requests.add(0, row(10), 0L, TTL, 4, 6);
        assertEquals(4, requests.total());
        assertEquals(2, requests.add(0, row(10), 0L, TTL, 4, 6) > 0 ? 2 : 0);
        assertEquals(6, requests.total());
        assertEquals(0, requests.add(0, row(10), 0L, TTL, 4, 6));
        requests.release(id);
        assertEquals(2, requests.total());
        requests.release(id);
        requests.release(999);
        assertEquals(2, requests.total());
    }

    @Test
    void emptyOrMissingInputIsNotAccepted() {
        ApiTerrainRequests requests = new ApiTerrainRequests();
        assertEquals(0, requests.add(0, null, 0L, TTL, 100, 400));
        assertEquals(0, requests.add(0, new long[0], 0L, TTL, 100, 400));
        assertTrue(requests.empty());
        assertNull(requests.reportAndReset());
    }

    @Test
    void installedChunksAreCountedWhenSomeRequestAskedForThem() {
        ApiTerrainRequests requests = new ApiTerrainRequests();
        requests.add(0, row(3), 0L, TTL, 100, 400);
        requests.installed(0, 1, 0);
        requests.installed(0, 99, 0);
        String report = requests.reportAndReset();
        assertNotNull(report);
        assertTrue(report.contains("installed 1"));
        assertTrue(report.contains("chunks asked 3"));
    }
}
