package com.temog.legendarysurvivallite.index;

import java.util.Arrays;

/**
 * Index of one 16x16x16 chunk section: the packed local positions of every candidate block with the provider bits it
 * carries. Unsorted; removal swaps the last entry in, so entry order carries no meaning. Everything except {@link #stale}
 * is touched by the owning thread only.
 */
public final class ThermalSectionData {
    /** A section with more candidates than this gets a position-to-slot table so that edits stay O(1). */
    public static final int DENSE_THRESHOLD = 32;

    /** Never reused within the JVM; (id, rev) is a unique pair. */
    public final long id;
    /** Bumped on every real state change in the section, source or not. */
    public long rev;
    /** True once rev can no longer be told apart (saturated); reuse must be off for any box touching this section. */
    public boolean retired;
    /** Set from any thread when this data can no longer be trusted; the owner rebuilds. */
    public volatile boolean stale;
    public final int builtEpoch;
    public final IndexSide side;
    public final Thread owner;

    public int count;
    short[] pos = new short[4];
    byte[] bits = new byte[4];
    /** slot + 1 per local position; null until the section is dense. */
    short[] slotOf;
    /** Number of cells whose state is unsafe for reuse. */
    public int unsafeCount;
    /** OR of the provider bits present. */
    public byte providerMask;
    private int[] perProvider;
    /** Edits that disagreed with what the index held (must stay 0). */
    public int inconsistencies;
    /** Highest candidate count seen. */
    public int maxCount;

    ThermalSectionData(long id, int builtEpoch, IndexSide side, Thread owner) {
        this.id = id;
        this.builtEpoch = builtEpoch;
        this.side = side;
        this.owner = owner;
    }

    public static int pack(int x, int y, int z) {
        return x | (z << 4) | (y << 8);
    }

    public boolean isDense() {
        return slotOf != null;
    }

    public int find(int local) {
        if (slotOf != null) {
            return slotOf[local] - 1;
        }
        for (int i = 0; i < count; i++) {
            if (pos[i] == local) {
                return i;
            }
        }
        return -1;
    }

    /** Provider bits held for a local position, 0 if it is not a candidate. */
    public int bitsAt(int local) {
        int slot = find(local);
        return slot < 0 ? 0 : bits[slot];
    }

    public int positionAt(int slot) {
        return pos[slot];
    }

    public int bitsAtSlot(int slot) {
        return bits[slot];
    }

    public int countFor(int providerSlot) {
        return perProvider == null ? 0 : perProvider[providerSlot];
    }

    /** Applies a mask change at a local position: {@code oldMask} is what the write path believes was there. */
    void change(int local, int oldMask, int newMask) {
        int slot = find(local);
        int held = slot < 0 ? 0 : bits[slot];
        if (held != oldMask) {
            inconsistencies++;
        }
        if (newMask == 0) {
            if (slot >= 0) {
                remove(slot);
            }
        } else if (slot >= 0) {
            setBits(slot, newMask);
        } else {
            add(local, newMask);
        }
    }

    void add(int local, int mask) {
        if (count == pos.length) {
            int cap = count * 2;
            pos = Arrays.copyOf(pos, cap);
            bits = Arrays.copyOf(bits, cap);
        }
        pos[count] = (short) local;
        bits[count] = (byte) mask;
        if (slotOf != null) {
            slotOf[local] = (short) (count + 1);
        }
        count++;
        if (slotOf == null && count > DENSE_THRESHOLD) {
            slotOf = new short[4096];
            for (int i = 0; i < count; i++) {
                slotOf[pos[i]] = (short) (i + 1);
            }
        }
        counted(0, mask);
        if (count > maxCount) {
            maxCount = count;
        }
    }

    void remove(int slot) {
        int mask = bits[slot];
        int last = count - 1;
        if (slotOf != null) {
            slotOf[pos[slot]] = 0;
        }
        if (slot != last) {
            pos[slot] = pos[last];
            bits[slot] = bits[last];
            if (slotOf != null) {
                slotOf[pos[slot]] = (short) (slot + 1);
            }
        }
        count = last;
        counted(mask, 0);
    }

    void setBits(int slot, int mask) {
        int old = bits[slot];
        bits[slot] = (byte) mask;
        counted(old, mask);
    }

    private void counted(int oldMask, int newMask) {
        int changed = oldMask ^ newMask;
        if (changed == 0) {
            return;
        }
        if (perProvider == null) {
            perProvider = new int[8];
        }
        for (int b = 0; b < 8; b++) {
            int bit = 1 << b;
            if ((changed & bit) != 0) {
                perProvider[b] += (newMask & bit) != 0 ? 1 : -1;
                if (perProvider[b] == 0) {
                    providerMask &= (byte) ~bit;
                } else {
                    providerMask |= (byte) bit;
                }
            }
        }
    }

    /** Frees capacity left over from earlier peaks. */
    void trim() {
        if (pos.length > 4 && pos.length > count * 2) {
            int cap = Math.max(4, count);
            pos = Arrays.copyOf(pos, cap);
            bits = Arrays.copyOf(bits, cap);
        }
        if (slotOf != null && count <= DENSE_THRESHOLD) {
            slotOf = null;
        }
    }

    /** Internal invariants (counts, slot table, uniqueness); null if fine. */
    public String selfCheck() {
        int[] recount = new int[8];
        boolean[] seen = new boolean[4096];
        for (int i = 0; i < count; i++) {
            int p = pos[i] & 0xFFFF;
            if (p >= 4096 || seen[p]) {
                return "duplicate or out-of-range position " + p;
            }
            seen[p] = true;
            if (bits[i] == 0) {
                return "candidate with no provider bits at " + p;
            }
            for (int b = 0; b < 8; b++) {
                if ((bits[i] & (1 << b)) != 0) {
                    recount[b]++;
                }
            }
            if (slotOf != null && slotOf[p] != i + 1) {
                return "slot table disagrees at " + p;
            }
        }
        if (slotOf != null) {
            int mapped = 0;
            for (short s : slotOf) {
                if (s != 0) {
                    mapped++;
                }
            }
            if (mapped != count) {
                return "slot table holds " + mapped + " entries for " + count + " candidates";
            }
        }
        int mask = 0;
        for (int b = 0; b < 8; b++) {
            if (recount[b] != countFor(b)) {
                return "provider " + b + " count " + countFor(b) + " but recount " + recount[b];
            }
            if (recount[b] > 0) {
                mask |= 1 << b;
            }
        }
        if ((providerMask & 0xFF) != mask) {
            return "providerMask " + providerMask + " but recount " + mask;
        }
        if (inconsistencies != 0) {
            return "inconsistent edits " + inconsistencies;
        }
        return null;
    }

    /** Same candidate set, bits, unsafe count and provider counts as {@code other}; null if equal. */
    public String differences(ThermalSectionData other) {
        if (count != other.count) {
            return "count " + count + " vs " + other.count;
        }
        if (unsafeCount != other.unsafeCount) {
            return "unsafeCount " + unsafeCount + " vs " + other.unsafeCount;
        }
        if (providerMask != other.providerMask) {
            return "providerMask " + providerMask + " vs " + other.providerMask;
        }
        for (int b = 0; b < 8; b++) {
            if (countFor(b) != other.countFor(b)) {
                return "provider " + b + " count " + countFor(b) + " vs " + other.countFor(b);
            }
        }
        for (int i = 0; i < count; i++) {
            int mine = bits[i];
            int theirs = other.bitsAt(pos[i]);
            if (mine != theirs) {
                return "position " + pos[i] + " bits " + mine + " vs " + theirs;
            }
        }
        return null;
    }
}
