package com.mydeepdesign.phub

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry

/** Empty, debug-only surface for isolated runtime instrumentation. */
internal fun launchRuntimeFixture(): ActivityScenario<RuntimeFixtureActivity> {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val intent = Intent(context, RuntimeFixtureActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    return ActivityScenario.launch(intent)
}
