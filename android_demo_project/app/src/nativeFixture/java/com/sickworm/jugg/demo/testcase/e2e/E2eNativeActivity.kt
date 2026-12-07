package com.sickworm.jugg.demo.testcase.e2e

import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * JNI bridge used by native SO hot-update E2E tests.
 */
object E2eNativeProbe {
    init {
        System.loadLibrary("e2e_native")
    }

    @JvmStatic
    external fun getNativeValue(): String
}

/**
 * Minimal exported activity that loads libe2e_native.so and logs NATIVE_SNAPSHOT to logcat.
 */
class E2eNativeActivity : AppCompatActivity() {

    private lateinit var tvValue: TextView
    private var renderedInNewIntent: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tvValue = TextView(this)
        setContentView(tvValue)
    }

    override fun onResume() {
        super.onResume()
        if (renderedInNewIntent) {
            renderedInNewIntent = false
            return
        }
        renderState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        renderedInNewIntent = true
        renderState()
    }

    private fun renderState() {
        val nativeValue = E2eNativeProbe.getNativeValue()
        val nonce = intent?.getStringExtra(EXTRA_NONCE) ?: ""
        val pid = Process.myPid()
        tvValue.text = nativeValue
        Log.i(LOG_TAG, "NATIVE_SNAPSHOT value=$nativeValue nonce=$nonce pid=$pid")
    }

    companion object {
        const val LOG_TAG = "JUGG_E2E_NATIVE"
        const val EXTRA_NONCE = "e2e_nonce"
    }
}
