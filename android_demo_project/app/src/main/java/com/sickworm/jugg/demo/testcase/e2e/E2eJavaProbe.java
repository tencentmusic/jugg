package com.sickworm.jugg.demo.testcase.e2e;

/**
 * Lightweight Java probe fixture for incremental Java compile/deploy E2E tests.
 */
public final class E2eJavaProbe {
    private E2eJavaProbe() {
    }

    public static String getValue() {
        return "java_v1";
    }
}
