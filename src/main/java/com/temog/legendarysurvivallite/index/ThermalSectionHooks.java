package com.temog.legendarysurvivallite.index;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** Called from the LevelChunkSection mixin; kept out of the mixin so the logic is plain, testable code. */
public final class ThermalSectionHooks {
    private ThermalSectionHooks() {}

    /**
     * After a section write. Only reached for a section that holds index data. Same-state writes are ignored; any real
     * change bumps rev and keeps the candidate list in step. A write from any thread but the one that built the data, or
     * against data from an older epoch, cannot be applied safely, so the data is marked stale and rebuilt by its owner.
     */
    public static void afterSet(ThermalSectionData d, int x, int y, int z, BlockState old, BlockState now) {
        if (old == now) {
            return;
        }
        IndexSide side = d.side;
        if (d.stale) {
            return;
        }
        if (Thread.currentThread() != d.owner) {
            d.stale = true;
            side.offThreadWrites.increment();
            return;
        }
        IndexSnapshot snap = side.published();
        if (snap.dataEpoch != d.builtEpoch) {
            d.stale = true;
            side.writesDropped.increment();
            return;
        }
        int oid = Block.BLOCK_STATE_REGISTRY.getId(old);
        int nid = Block.BLOCK_STATE_REGISTRY.getId(now);
        int om = snap.maskAt(oid);
        int nm = snap.maskAt(nid);
        boolean ou = snap.unsafeAt(oid);
        boolean nu = snap.unsafeAt(nid);
        if (d.rev == Long.MAX_VALUE) {
            d.retired = true;
        } else {
            d.rev++;
        }
        if (ou != nu) {
            d.unsafeCount += nu ? 1 : -1;
        }
        if (om != nm) {
            d.change(ThermalSectionData.pack(x, y, z), om, nm);
            int c = d.count;
            if (c > side.maxCandidates) {
                side.maxCandidates = c;
            }
        }
        side.writesMaintained.increment();
    }

    /** After a whole-section read (client packet): everything known about the old contents is void. */
    public static void afterRead(ThermalSectionData d) {
        d.stale = true;
        d.side.resets.increment();
    }
}
