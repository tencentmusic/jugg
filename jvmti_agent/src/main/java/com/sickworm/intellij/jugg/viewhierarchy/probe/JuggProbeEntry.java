package com.sickworm.intellij.jugg.viewhierarchy.probe;

/**
 * Entry point implemented by dynamically compiled Jugg runtime probes.
 */
public interface JuggProbeEntry {
    Object run(ProbeContext ctx) throws Throwable;
}
