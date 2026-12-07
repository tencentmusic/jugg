package com.sickworm.jugg.demo.lib;

/**
 * Compile-time constant fixture in library1 for cross-module const-ref E2E tests.
 */
public final class E2eLibConst {
    public static final String VALUE = "lib_const_v1";

    private E2eLibConst() {
    }
}
