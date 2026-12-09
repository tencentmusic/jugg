package com.sickworm.jugg.demo.testcase.e2e

import com.sickworm.jugg.demo.lib.E2eLibConst

/**
 * Lightweight Kotlin probe fixture for incremental Kotlin compile/deploy E2E tests.
 */
object E2eKotlinProbe {
    fun getValue(): String = "kotlin_v1"
}

/**
 * Consumer of cross-module compile-time constant in library1 for const-ref E2E tests.
 */
object E2eConstRefConsumer {
    fun getValue(): String = E2eLibConst.VALUE
}
