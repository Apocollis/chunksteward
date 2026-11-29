package com.apocollis.chunksteward.server;

/**
 * Why the server thread is generating a chunk itself: the entry point that asked for it tags the thread
 * ({@code urgent}, {@code warm}, {@code starved}, {@code finished}, {@code idle preload}, {@code stage 2 pregen}) and
 * {@link TerrainPipeline#takeGenerated} reads the tag when no worker chunk is installed. With no tag the first mod frame
 * of the stack names the caller.
 */
final class GenCause {
    private static final ThreadLocal<String> TAG = new ThreadLocal<String>();

    private GenCause() {
    }

    /** Tags the thread and returns the previous tag, to be passed to {@link #restore}. */
    static String set(String tag) {
        String previous = TAG.get();
        TAG.set(tag);
        return previous;
    }

    static void restore(String previous) {
        if (previous == null) {
            TAG.remove();
        } else {
            TAG.set(previous);
        }
    }

    static String current() {
        return TAG.get();
    }

    /**
     * The label for a server-thread generation: the tag, else {@code other: Class.method} of the first mod frame
     * <em>below</em> the chunk provider (frames above it are the generator itself, which says nothing about who asked),
     * else {@code vanilla: Class.method}, else {@code other}.
     */
    static String label(String tag, StackTraceElement[] stack) {
        if (tag != null) {
            return tag;
        }
        if (stack == null || stack.length == 0) {
            return "other";
        }
        int from = 0;
        for (int i = 0; i < stack.length; i++) {
            if (stack[i].getClassName().endsWith("ChunkProviderServer")) {
                from = i + 1;
                break;
            }
        }
        StackTraceElement[] callers = java.util.Arrays.copyOfRange(stack, from, stack.length);
        String culprit = FeatureStats.culpritOf(callers);
        if (culprit != null) {
            for (StackTraceElement frame : callers) {
                String cls = frame.getClassName();
                int dollar = cls.indexOf('$');
                if ((dollar > 0 ? cls.substring(0, dollar) : cls).equals(culprit)) {
                    return "other: " + simple(culprit) + "." + frame.getMethodName();
                }
            }
            return "other: " + simple(culprit);
        }
        for (StackTraceElement frame : callers) {
            String cls = frame.getClassName();
            if (!cls.endsWith("ChunkProviderServer") && !cls.equals("net.minecraft.world.World")
                    && !cls.equals("net.minecraft.world.WorldServer")) {
                return "vanilla: " + simple(cls) + "." + frame.getMethodName();
            }
        }
        return "other";
    }

    private static String simple(String cls) {
        int dot = cls.lastIndexOf('.');
        return dot < 0 ? cls : cls.substring(dot + 1);
    }
}
