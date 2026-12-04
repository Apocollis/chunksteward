package com.apocollis.chunksteward.server;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Chunk sets another mod asked the workers to generate ({@code ChunkStewardAPI.requestTerrain}, version 8): a mod that
 * loads a known footprint one chunk at a time hands over the whole ordered list once. Pure bookkeeping;
 * {@link TerrainPipeline#rank} reads it. A request lives until it is released, expires, or all its chunks are loaded.
 */
final class ApiTerrainRequests {

    /** What the pipeline can tell about a chunk. */
    interface View {
        /** Loaded, or already generated on disk: no terrain job is needed and the chunk leaves the request. */
        boolean done(int dimension, int x, int z);

        /** A worker result is waiting for the server thread to install it: keep it wanted, queue nothing. */
        boolean ready(int dimension, int x, int z);
    }

    private static final class Request {
        final int id;
        final int dimension;
        final long[] chunks;
        final BitSet satisfied = new BitSet();
        final long expiresNanos;
        int left;

        Request(int id, int dimension, long[] chunks, long expiresNanos) {
            this.id = id;
            this.dimension = dimension;
            this.chunks = chunks;
            this.expiresNanos = expiresNanos;
            this.left = chunks.length;
        }
    }

    /** Result of one {@link #collect}: jobs to queue, and every chunk a request still wants. */
    static final class Wanted {
        final List<int[]> queue = new ArrayList<int[]>();
        final Set<PipelineKey> keep = new HashSet<PipelineKey>();
        int ready;
    }

    private final Map<Integer, Request> requests = new LinkedHashMap<Integer, Request>();
    private final Set<PipelineKey> members = new HashSet<PipelineKey>();
    private int nextId = 1;
    private long statRequests;
    private long statChunks;
    private long statInstalled;
    private long statExpired;

    /**
     * Accepts a request: the first {@code maxPerRequest} positions (packed {@code ChunkPos.asLong} (same packing)), in order, as long as
     * the total of all live requests stays within {@code maxTotal}. Returns its id, or 0 when nothing was accepted.
     */
    synchronized int add(int dimension, long[] chunks, long nowNanos, long ttlNanos, int maxPerRequest, int maxTotal) {
        if (chunks == null || chunks.length == 0 || maxPerRequest <= 0) {
            return 0;
        }
        int room = maxTotal - total();
        int take = Math.min(Math.min(chunks.length, maxPerRequest), room);
        if (take <= 0) {
            return 0;
        }
        long[] copy = new long[take];
        System.arraycopy(chunks, 0, copy, 0, take);
        int id = nextId++;
        Request request = new Request(id, dimension, copy, nowNanos + ttlNanos);
        requests.put(id, request);
        for (long packed : copy) {
            members.add(key(dimension, packed));
        }
        statRequests++;
        statChunks += take;
        return id;
    }

    synchronized void release(int id) {
        Request request = requests.remove(id);
        if (request != null) {
            forget(request);
        }
    }

    /**
     * Walks the live requests oldest first, in array order. A chunk the view calls done leaves its request; a ready one
     * stays wanted. Up to {@code window} others are returned to queue, none once {@code readyCap} of this mod's results
     * wait for the server thread. Expired requests are dropped here.
     */
    synchronized Wanted collect(int window, int readyCap, long nowNanos, View view) {
        Wanted out = new Wanted();
        Iterator<Request> it = requests.values().iterator();
        while (it.hasNext()) {
            Request request = it.next();
            if (request.expiresNanos < nowNanos || request.left <= 0) {
                if (request.left > 0) {
                    statExpired += request.left;
                }
                forget(request);
                it.remove();
                continue;
            }
            for (int i = request.satisfied.nextClearBit(0); i < request.chunks.length;
                 i = request.satisfied.nextClearBit(i + 1)) {
                long packed = request.chunks[i];
                int x = ChunkLong.x(packed);
                int z = ChunkLong.z(packed);
                if (view.done(request.dimension, x, z)) {
                    request.satisfied.set(i);
                    request.left--;
                    members.remove(key(request.dimension, packed));
                    continue;
                }
                PipelineKey key = new PipelineKey(request.dimension, x, z);
                out.keep.add(key);
                if (view.ready(request.dimension, x, z)) {
                    out.ready++;
                } else if (out.queue.size() < window && out.ready < readyCap) {
                    out.queue.add(new int[] {request.dimension, x, z});
                }
            }
        }
        return out;
    }

    /** A worker result for this chunk was installed: counts when some request asked for it. */
    synchronized void installed(int dimension, int x, int z) {
        if (!members.isEmpty() && members.contains(new PipelineKey(dimension, x, z))) {
            statInstalled++;
        }
    }

    synchronized boolean empty() {
        return requests.isEmpty();
    }

    synchronized int total() {
        int n = 0;
        for (Request request : requests.values()) {
            n += request.left;
        }
        return n;
    }

    synchronized void clear() {
        requests.clear();
        members.clear();
    }

    /** Status fragment for the interval that ends now (counters reset), or null when nothing happened and nothing is live. */
    synchronized String reportAndReset() {
        if (statRequests == 0 && statChunks == 0 && statInstalled == 0 && statExpired == 0 && requests.isEmpty()) {
            return null;
        }
        String out = "api terrain: requests " + statRequests + ", chunks asked " + statChunks + ", installed "
                + statInstalled + ", expired unused " + statExpired + ", live " + requests.size();
        statRequests = statChunks = statInstalled = statExpired = 0L;
        return out;
    }

    private void forget(Request request) {
        for (int i = request.satisfied.nextClearBit(0); i < request.chunks.length;
             i = request.satisfied.nextClearBit(i + 1)) {
            members.remove(key(request.dimension, request.chunks[i]));
        }
    }

    private static PipelineKey key(int dimension, long packed) {
        return new PipelineKey(dimension, ChunkLong.x(packed), ChunkLong.z(packed));
    }
}
