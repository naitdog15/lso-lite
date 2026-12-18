package com.temog.legendarysurvivallite.index;

/** Implemented onto LevelChunkSection by a mixin: one transient slot for the thermal index of that section. */
public interface ThermalSectionHolder {
    ThermalSectionData lsoLite$data();

    void lsoLite$setData(ThermalSectionData data);
}
