package com.temog.legendarysurvivallite.index;

import java.util.Arrays;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Public query for other mods that registered a {@link ThermalIndexProvider}: every position inside a box that carries
 * that provider's bit. An answer is given only when it is complete for every loaded chunk of the box; anything else
 * (index off, wrong thread, index not ready, a section that cannot be indexed now, the provider's data epoch not the one
 * the index was built with, a latched level) is {@code null}, and the caller then does its own work. A chunk that is not
 * loaded contributes nothing, so callers must treat a missing chunk the way their own scan does.
 */
public final class IndexCandidates {
    private IndexCandidates() {}

    /**
     * @param providerId    the id the provider registered with
     * @param providerEpoch the epoch the caller's data is at; the answer is refused unless the index was built at exactly
     *                      this epoch (the provider's {@code epoch()} is read by the index on every call)
     * @return packed {@link BlockPos#asLong} positions inside the inclusive box, in no particular order, or null
     */
    public static long[] find(Level level, String providerId, int providerEpoch, int x0, int y0, int z0, int x1, int y1, int z1) {
        if (!ThermalIndex.active() || !ThermalIndex.isOwnerThread(level) || IndexQuery.isLatched(level)) {
            return null;
        }
        int slot = ThermalIndex.slotOf(providerId);
        if (slot < 1) {
            return null;
        }
        IndexSide side = ThermalIndex.sideOf(level);
        IndexSnapshot snap = side.snapshot();
        if (!snap.ready || snap.providerKey == null || !snap.providerKey.contains(slot + "=" + providerId + "@" + providerEpoch + ";")) {
            return null;
        }
        y0 = Math.max(y0, level.getMinBuildHeight());
        y1 = Math.min(y1, level.getMaxBuildHeight() - 1);
        if (y0 > y1 || x0 > x1 || z0 > z1) {
            return null;
        }
        int bit = 1 << slot;
        long[] out = new long[16];
        int n = 0;
        var source = level.getChunkSource();
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) {
            for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
                LevelChunk chunk = source.getChunkNow(cx, cz);
                if (chunk == null) {
                    continue;
                }
                LevelChunkSection[] sections = chunk.getSections();
                int lo = Math.max(chunk.getSectionIndex(y0), 0);
                int hi = Math.min(chunk.getSectionIndex(y1), sections.length - 1);
                for (int s = lo; s <= hi; s++) {
                    ThermalSectionData d = side.sectionData(level, sections[s], snap);
                    if (d == null) {
                        return null;
                    }
                    if ((d.providerMask & bit) == 0) {
                        continue;
                    }
                    int bx = cx << 4;
                    int by = chunk.getSectionYFromSectionIndex(s) << 4;
                    int bz = cz << 4;
                    for (int i = 0; i < d.count; i++) {
                        if ((d.bitsAtSlot(i) & bit) == 0) {
                            continue;
                        }
                        int local = d.positionAt(i);
                        int x = bx + (local & 15);
                        int z = bz + ((local >> 4) & 15);
                        int y = by + ((local >> 8) & 15);
                        if (x < x0 || x > x1 || y < y0 || y > y1 || z < z0 || z > z1) {
                            continue;
                        }
                        if (n == out.length) {
                            out = Arrays.copyOf(out, n * 2);
                        }
                        out[n++] = BlockPos.asLong(x, y, z);
                    }
                }
            }
        }
        return Arrays.copyOf(out, n);
    }
}
