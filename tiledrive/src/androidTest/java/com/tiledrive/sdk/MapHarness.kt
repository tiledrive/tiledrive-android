package com.tiledrive.sdk

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.os.Bundle
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

class MapHostActivity : Activity() {
    lateinit var root: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        TileDriveMap.initialize(this)
        root = FrameLayout(this)
        setContentView(root)
    }
}

/** Drives a [TileDriveMap] from an instrumentation thread. */
class MapHarness(client: TileDriveClient) {
    // AndroidJUnitRunner finishes open activities before each test, so each harness opens its own.
    private val activity: MapHostActivity = launch()
    lateinit var view: MapView
    lateinit var map: TileDriveMap
    val idle = AtomicInteger()
    val failure = AtomicReference<String?>()

    init {
        val ready = CountDownLatch(1)
        onMain {
            view = MapView(activity)
            activity.root.addView(view, FrameLayout.LayoutParams(-1, -1))
            view.onCreate(null)
            view.onStart()
            view.onResume()
            view.addOnDidBecomeIdleListener { idle.incrementAndGet() }
            view.addOnDidFailLoadingMapListener { failure.set(it) }
            map = TileDriveMap(client, view)
            map.attach { ready.countDown() }
        }
        check(ready.await(60, TimeUnit.SECONDS)) { "Map did not attach" }
    }

    fun load(block: TileDriveMap.((Style) -> Unit) -> Unit): Style {
        val loaded = AtomicReference<Style>()
        onMain { map.block { loaded.set(it) } }
        waitFor("style") { loaded.get() != null || failure.get() != null }
        check(failure.get() == null) { "Map failed: ${failure.get()}" }
        return loaded.get()
    }

    fun awaitIdle() {
        val before = idle.get()
        onMain { map.map!!.triggerRepaint() }
        val deadline = System.currentTimeMillis() + 60_000
        while (idle.get() == before && System.currentTimeMillis() < deadline) Thread.sleep(100)
        Thread.sleep(500)
    }

    fun snapshot(name: String? = null): Bitmap {
        val result = AtomicReference<Bitmap>()
        onMain { map.map!!.snapshot { result.set(it) } }
        waitFor("snapshot") { result.get() != null }
        val bitmap = result.get()
        if (name != null) {
            val dir = File(activity.getExternalFilesDir(null), "screens").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        return bitmap
    }

    fun renderedCount(layer: String): Int = onMain {
        map.map!!.queryRenderedFeatures(RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()), layer).size
    }

    /** Moves the app to the background and pauses the map, as a host activity would. */
    fun background() = onMain {
        view.onPause()
        view.onStop()
        InstrumentationRegistry.getInstrumentation().callActivityOnPause(activity)
        InstrumentationRegistry.getInstrumentation().callActivityOnStop(activity)
    }

    fun resume() = onMain {
        InstrumentationRegistry.getInstrumentation().callActivityOnRestart(activity)
        InstrumentationRegistry.getInstrumentation().callActivityOnStart(activity)
        InstrumentationRegistry.getInstrumentation().callActivityOnResume(activity)
        view.onStart()
        view.onResume()
    }

    fun close() = onMain {
        view.onPause()
        view.onStop()
        view.onDestroy()
        activity.root.removeView(view)
        activity.finish()
    }

    companion object {
        private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

        private fun launch(): MapHostActivity {
            val intent = Intent(instrumentation.targetContext, MapHostActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // The first launch after an emulator boots can exceed the 45-second limit.
            return try {
                instrumentation.startActivitySync(intent) as MapHostActivity
            } catch (error: RuntimeException) {
                instrumentation.startActivitySync(intent) as MapHostActivity
            }
        }

        fun <T> onMain(block: () -> T): T {
            var result: Result<T>? = null
            instrumentation.runOnMainSync { result = runCatching(block) }
            return result!!.getOrThrow()
        }

        fun waitFor(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!condition()) {
                check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
                Thread.sleep(100)
            }
        }

        /** Samples the middle of the image, away from the logo and attribution. */
        fun samples(bitmap: Bitmap, step: Int = 8): List<Int> {
            val out = ArrayList<Int>()
            for (y in bitmap.height / 5 until bitmap.height * 4 / 5 step step) {
                for (x in bitmap.width / 5 until bitmap.width * 4 / 5 step step) out.add(bitmap.getPixel(x, y))
            }
            return out
        }

        fun meanDifference(a: Bitmap, b: Bitmap): Double =
            samples(a).zip(samples(b)).map { (p, q) ->
                (abs(Color.red(p) - Color.red(q)) + abs(Color.green(p) - Color.green(q)) +
                    abs(Color.blue(p) - Color.blue(q))) / 3.0
            }.average()

        fun lumaSpread(bitmap: Bitmap): Int {
            val luma = samples(bitmap).map { (Color.red(it) + Color.green(it) + Color.blue(it)) / 3 }
            return luma.max() - luma.min()
        }
    }
}
