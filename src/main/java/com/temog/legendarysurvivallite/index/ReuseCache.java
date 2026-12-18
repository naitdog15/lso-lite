package com.temog.legendarysurvivallite.index;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

import com.temog.legendarysurvivallite.config.LsoLiteConfig;

import net.minecraft.world.level.Level;

/**
 * Remembered answers of the block heat/cold scan. An answer is reused only when everything the scan depends on is proven
 * unchanged: the call (level, exact origin, sky flag, reach, the three distance multipliers, data epoch, config generation,
 * the count of LSO data loads and the Lite switches that change what the scan computes)
 * and the exact ordered (id, rev) of every index section the scan could read. Entries live in a small LRU per player (so
 * one player's walking cannot evict another's) or, for calls without a player (thermometer, item frame, breath), in one
 * shared positional LRU per level. Levels are held weakly; logout, dimension change, level unload and server stop drop
 * entries.
 */
public final class ReuseCache {
    private static final Object LOCK = new Object();
    private static final Map<Level, LevelCache> LEVELS = new WeakHashMap<>();
    /** Positional entries per level. */
    public static final int POSITIONAL = 64;
    private static long clock;
    private static final long[] EMPTY = new long[0];
    /** Answers not remembered because their vector alone was larger than the whole budget. */
    public static long DECLINED;
    /** Answers forgotten to stay inside the budget. */
    public static long EVICTED;

    private ReuseCache() {}

    /** One remembered answer. {@code valid} is false for a slot that was claimed but not (yet) filled. */
    public static final class Entry {
        long origin;
        int reach;
        boolean sky;
        long m0;
        long m1;
        long m2;
        int epoch;
        int gen;
        long flags;
        boolean valid;
        float result;
        long[] vec = new long[0];
        int len;
        long used;

        boolean keyEquals(long origin, int reach, boolean sky, long m0, long m1, long m2, int epoch, int gen, long flags) {
            return this.origin == origin && this.reach == reach && this.sky == sky && this.m0 == m0 && this.m1 == m1 && this.m2 == m2
                    && this.epoch == epoch && this.gen == gen && this.flags == flags;
        }

        /** The remembered answer, if the section vector of the call is exactly the one it was computed against. */
        public boolean matches(IndexQuery.Survey s) {
            synchronized (LOCK) {
                return valid && len == s.len && Arrays.equals(vec, 0, len, s.vec, 0, len);
            }
        }

        public float result() {
            synchronized (LOCK) {
                return result;
            }
        }

        /**
         * Remembers {@code value} for the survey's section vector, within the global byte budget: the array is exactly as
         * long as the vector (replaced whenever the length changes, so a past peak is never kept), least recently used
         * answers of any level are forgotten to make room, and a vector larger than the whole budget is not remembered.
         */
        public void store(IndexQuery.Survey s, float value) {
            synchronized (LOCK) {
                long budget = (long) LsoLiteConfig.indexReuseBudgetMb << 20;
                if (8L * s.len > budget) {
                    release();
                    DECLINED++;
                    return;
                }
                used = ++clock;
                if (vec.length != s.len) {
                    vec = EMPTY;
                    valid = false;
                    makeRoom(8L * s.len, budget);
                    vec = s.len == 0 ? EMPTY : new long[s.len];
                } else {
                    makeRoom(0, budget);
                }
                System.arraycopy(s.vec, 0, vec, 0, s.len);
                len = s.len;
                result = value;
                valid = true;
            }
        }

        public void invalidate() {
            synchronized (LOCK) {
                valid = false;
            }
        }

        private void release() {
            vec = EMPTY;
            len = 0;
            valid = false;
        }
    }

    private static final class Lru {
        final Entry[] slots;
        int size;

        Lru(int capacity) {
            slots = new Entry[capacity];
        }

        Entry find(long origin, int reach, boolean sky, long m0, long m1, long m2, int epoch, int gen, long flags) {
            Entry oldest = null;
            for (int i = 0; i < size; i++) {
                Entry e = slots[i];
                if (e.keyEquals(origin, reach, sky, m0, m1, m2, epoch, gen, flags)) {
                    e.used = ++clock;
                    return e;
                }
                if (oldest == null || e.used < oldest.used) {
                    oldest = e;
                }
            }
            Entry e;
            if (size < slots.length) {
                e = new Entry();
                slots[size++] = e;
            } else {
                e = oldest;
            }
            e.origin = origin;
            e.reach = reach;
            e.sky = sky;
            e.m0 = m0;
            e.m1 = m1;
            e.m2 = m2;
            e.epoch = epoch;
            e.gen = gen;
            e.flags = flags;
            e.valid = false;
            e.used = ++clock;
            return e;
        }
    }

    private static final class LevelCache {
        final Map<UUID, Lru> owners = new HashMap<>();
        Lru positional;
    }

    /**
     * The slot for this call: the entry with exactly this key (touched as most recent), or a claimed slot with the key set and
     * {@code valid == false} that the caller fills with {@link Entry#store} when the answer may be remembered.
     */
    public static Entry slot(Level level, UUID owner, int perOwner, long origin, int reach, boolean sky, long m0, long m1, long m2,
                             int epoch, int gen, long flags) {
        synchronized (LOCK) {
            LevelCache lc = LEVELS.computeIfAbsent(level, k -> new LevelCache());
            Lru lru;
            if (owner == null) {
                if (lc.positional == null) {
                    lc.positional = new Lru(POSITIONAL);
                }
                lru = lc.positional;
            } else {
                lru = lc.owners.get(owner);
                if (lru == null || lru.slots.length != perOwner) {
                    lru = new Lru(perOwner);
                    lc.owners.put(owner, lru);
                }
            }
            return lru.find(origin, reach, sky, m0, m1, m2, epoch, gen, flags);
        }
    }

    /** Logout or dimension change: forget one player's entries in every level. */
    public static void dropOwner(UUID owner) {
        synchronized (LOCK) {
            for (LevelCache lc : LEVELS.values()) {
                lc.owners.remove(owner);
            }
        }
    }

    /** Level unload or a latch on that level. */
    public static void dropLevel(Level level) {
        synchronized (LOCK) {
            LEVELS.remove(level);
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            LEVELS.clear();
        }
    }

    /** Number of live entries (for tests and stats). */
    public static int entries() {
        synchronized (LOCK) {
            int n = 0;
            for (LevelCache lc : LEVELS.values()) {
                for (Lru l : lc.owners.values()) {
                    n += valid(l);
                }
                if (lc.positional != null) {
                    n += valid(lc.positional);
                }
            }
            return n;
        }
    }

    public static int owners(Level level) {
        synchronized (LOCK) {
            LevelCache lc = LEVELS.get(level);
            return lc == null ? 0 : lc.owners.size();
        }
    }

    public static boolean hasLevel(Level level) {
        synchronized (LOCK) {
            return LEVELS.containsKey(level);
        }
    }

    public static int levels() {
        synchronized (LOCK) {
            return LEVELS.size();
        }
    }

    /** Retained bytes of the stored section vectors (their array capacity, every level together). */
    public static long vectorBytes() {
        synchronized (LOCK) {
            return retained();
        }
    }

    private static long retained() {
        long n = 0;
        for (LevelCache lc : LEVELS.values()) {
            for (Lru l : lc.owners.values()) {
                n += bytes(l);
            }
            if (lc.positional != null) {
                n += bytes(lc.positional);
            }
        }
        return n;
    }

    /** Forgets least recently used answers (every level) until {@code extra} more bytes fit under {@code budget}. */
    private static void makeRoom(long extra, long budget) {
        while (retained() + extra > budget) {
            Entry oldest = null;
            for (LevelCache lc : LEVELS.values()) {
                for (Lru l : lc.owners.values()) {
                    oldest = older(oldest, l);
                }
                if (lc.positional != null) {
                    oldest = older(oldest, lc.positional);
                }
            }
            if (oldest == null) {
                return;
            }
            oldest.release();
            EVICTED++;
        }
    }

    private static Entry older(Entry best, Lru l) {
        for (int i = 0; i < l.size; i++) {
            Entry e = l.slots[i];
            if (e.vec.length > 0 && (best == null || e.used < best.used)) {
                best = e;
            }
        }
        return best;
    }

    private static int valid(Lru l) {
        int n = 0;
        for (int i = 0; i < l.size; i++) {
            if (l.slots[i].valid) {
                n++;
            }
        }
        return n;
    }

    private static long bytes(Lru l) {
        long n = 0;
        for (int i = 0; i < l.size; i++) {
            n += 8L * l.slots[i].vec.length;
        }
        return n;
    }
}
