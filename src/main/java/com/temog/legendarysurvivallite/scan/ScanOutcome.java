package com.temog.legendarysurvivallite.scan;

/**
 * Side result of a block scan. {@code capped}: the scan reached the visited-position backstop and was redone without it (its
 * value is LSO's own answer; reuse remembers it). {@code fallback}: the index could not vouch for the area it read (unknown
 * chunk or section, unusual configuration, other thread, latched level, mismatch), so the answer must not be remembered.
 */
public final class ScanOutcome {
    public boolean capped;
    /** The index declined to vouch for this call (unknown area, unusual configuration, other thread, latched level, mismatch). */
    public boolean fallback;

    public boolean uncacheable() {
        return capped || fallback;
    }
}
