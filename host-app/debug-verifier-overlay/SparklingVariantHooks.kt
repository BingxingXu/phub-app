// Copyright (c) 2026 TikTok Pte. Ltd.
// Licensed under the Apache License Version 2.0 that can be found in the
// LICENSE file in the root directory of this source tree.
package __PACKAGE__

import android.app.Activity
import android.app.Application
import androidx.activity.ComponentActivity
import com.tiktok.sparkling.SparklingContext

interface SparklingVariantHooks {
    fun onApplicationCreate(application: Application)

    fun showLauncher(activity: ComponentActivity): Boolean = false

    fun createMainContext(
        activity: Activity,
        initialDataJson: String,
    ): SparklingContext

    /**
     * Debug builds may resolve the first page asynchronously (manifest download and
     * verification). Release builds inherit this synchronous default.
     */
    fun loadMainPage(
        activity: Activity,
        initialDataJson: String,
        onReady: (SparklingContext) -> Unit,
        onError: (String) -> Unit,
    ) {
        onReady(createMainContext(activity, initialDataJson))
    }
}

internal fun createSparklingVariantHooks(): SparklingVariantHooks = SparklingVariantHooksImpl()
