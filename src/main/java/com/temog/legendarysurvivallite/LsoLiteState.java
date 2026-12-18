package com.temog.legendarysurvivallite;

/** Plain flags set by the mixin plugin before any mixin is applied. No Minecraft or LSO types, safe to load early. */
public final class LsoLiteState {
    /** False when LSO's tickUpdate no longer has the timer shape the throttle scales; the throttle then stays off. */
    public static volatile boolean timerShapeOk = true;

    /** False when a member the block scan replacement depends on (or its reload invalidation) is missing; the scan then stays LSO's own. */
    public static volatile boolean scanOk = true;

    /** True once the plugin has seen both LevelChunkSection injections land (set after the mixin is applied). */
    public static volatile boolean indexMixinOk = false;

    /** Run counters, read by the dev self-test only. Plain ints; only written on the server thread. */
    public static int fullRuns;
    public static int idleSkips;
    public static int intervalSkips;
    public static int undergroundMisses;

    private LsoLiteState() {}
}
