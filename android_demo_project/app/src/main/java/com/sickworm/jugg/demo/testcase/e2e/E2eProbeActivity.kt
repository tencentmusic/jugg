package com.sickworm.jugg.demo.testcase.e2e

import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.myapplication.R
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Self-contained runtime probe activity used by Jugg E2E suites to observe live
 * Java/Kotlin/resource/asset/const-ref values, process counters, and crash logs.
 */
class E2eProbeActivity : AppCompatActivity() {

    private lateinit var tvJava: TextView
    private lateinit var tvKotlin: TextView
    private lateinit var tvString: TextView
    private lateinit var tvColor: TextView
    private lateinit var tvDimen: TextView
    private lateinit var tvAsset: TextView
    private lateinit var tvConstRef: TextView
    private lateinit var tvMemCounter: TextView
    private lateinit var tvPrefCounter: TextView
    private var renderedInNewIntent: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_e2e_probe)

        tvJava = findViewById(R.id.tv_e2e_java)
        tvKotlin = findViewById(R.id.tv_e2e_kotlin)
        tvString = findViewById(R.id.tv_e2e_string)
        tvColor = findViewById(R.id.tv_e2e_color)
        tvDimen = findViewById(R.id.tv_e2e_dimen)
        tvAsset = findViewById(R.id.tv_e2e_asset)
        tvConstRef = findViewById(R.id.tv_e2e_constref)
        tvMemCounter = findViewById(R.id.tv_e2e_mem_counter)
        tvPrefCounter = findViewById(R.id.tv_e2e_pref_counter)

        findViewById<Button>(R.id.btn_e2e_increment).setOnClickListener {
            incrementCounters()
            renderState()
        }
        findViewById<Button>(R.id.btn_e2e_crash).setOnClickListener {
            throw IllegalStateException("E2E triggered crash")
        }
    }

    override fun onResume() {
        super.onResume()
        if (renderedInNewIntent) {
            renderedInNewIntent = false
            return
        }
        renderState()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        renderedInNewIntent = true
        renderState()
    }

    private fun incrementCounters() {
        memCounter.incrementAndGet()
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val nextPref = prefs.getInt(KEY_PREF_COUNTER, 0) + 1
        prefs.edit().putInt(KEY_PREF_COUNTER, nextPref).commit()
    }

    private fun readAssetValue(): String {
        return try {
            assets.open(ASSET_FILE_NAME).bufferedReader().use { it.readText().trim() }
        } catch (e: Exception) {
            "asset_error:${e.javaClass.simpleName}"
        }
    }

    /**
     * Refresh all probe TextViews and emit a single parseable PROBE_SNAPSHOT logcat line.
     */
    fun renderState() {
        val javaVal = E2eJavaProbe.getValue()
        val kotlinVal = E2eKotlinProbe.getValue()
        val stringVal = getString(R.string.e2e_probe_string)
        val colorInt = ContextCompat.getColor(this, R.color.e2e_probe_color)
        val colorHex = String.format("#%08X", colorInt)
        val dimenPx = resources.getDimension(R.dimen.e2e_probe_dimen)
        val density = resources.displayMetrics.density
        val dimenDp = if (density > 0f) "${(dimenPx / density).roundToInt()}dp" else "${dimenPx.roundToInt()}px"
        val assetVal = readAssetValue()
        val constRefVal = E2eConstRefConsumer.getValue()
        val memVal = memCounter.get()
        val prefVal = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getInt(KEY_PREF_COUNTER, 0)
        val pidVal = Process.myPid()
        val nonceVal = intent?.getStringExtra(EXTRA_NONCE) ?: ""
        val seqVal = snapshotSeq.incrementAndGet()

        tvJava.text = javaVal
        tvKotlin.text = kotlinVal
        tvString.text = stringVal
        tvColor.text = colorHex
        tvColor.setTextColor(colorInt)
        tvDimen.text = dimenDp
        tvAsset.text = assetVal
        tvConstRef.text = constRefVal
        tvMemCounter.text = memVal.toString()
        tvPrefCounter.text = prefVal.toString()

        Log.i(
            LOG_TAG,
            "PROBE_SNAPSHOT java=$javaVal kotlin=$kotlinVal string=$stringVal " +
                "color=$colorHex dimen=$dimenDp asset=$assetVal constref=$constRefVal " +
                "mem=$memVal pref=$prefVal pid=$pidVal nonce=$nonceVal seq=$seqVal",
        )
    }

    companion object {
        const val LOG_TAG = "JUGG_E2E_PROBE"
        const val EXTRA_NONCE = "e2e_nonce"
        private const val PREFS_NAME = "jugg_e2e_probe_prefs"
        private const val KEY_PREF_COUNTER = "pref_counter"
        private const val ASSET_FILE_NAME = "e2e_probe.txt"
        val memCounter = AtomicInteger(0)
        val snapshotSeq = AtomicInteger(0)
    }
}
