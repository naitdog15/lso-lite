package com.temog.legendarysurvivallite.scan;

import net.minecraft.core.BlockPos;

/**
 * Dev self-test recorder for {@link BlockScanEngine}: how far from the scan origin it scored positions, how many it
 * visited, whether it stopped at its backstop, and the four raw sums. Single-threaded use only.
 */
public final class ScanProbe {
    private int ox;
    private int oy;
    private int oz;

    /** Largest horizontal (Chebyshev) offset from the origin, largest drop below it and largest rise above it. */
    public int maxLateral;
    public int maxBelow;
    public int maxAbove;
    public int visited;
    /** Positions visited when a capped attempt stopped (0 when no attempt stopped). */
    public int abortVisited;
    public boolean capHit;
    public boolean rejected;
    public boolean finished;
    public float hottest;
    public float coldest;
    public float hotSum;
    public float coldSum;

    void begin(BlockPos origin) {
        ox = origin.getX();
        oy = origin.getY();
        oz = origin.getZ();
        maxLateral = 0;
        maxBelow = 0;
        maxAbove = 0;
        visited = 0;
        abortVisited = 0;
        capHit = false;
        rejected = false;
        finished = false;
    }

    void note(int x, int y, int z) {
        int lateral = Math.max(Math.abs(x - ox), Math.abs(z - oz));
        if (lateral > maxLateral) {
            maxLateral = lateral;
        }
        int dy = y - oy;
        if (dy < 0) {
            if (-dy > maxBelow) {
                maxBelow = -dy;
            }
        } else if (dy > maxAbove) {
            maxAbove = dy;
        }
    }

    void finish(float hottest, float coldest, float hotSum, float coldSum) {
        this.hottest = hottest;
        this.coldest = coldest;
        this.hotSum = hotSum;
        this.coldSum = coldSum;
        finished = true;
    }
}
