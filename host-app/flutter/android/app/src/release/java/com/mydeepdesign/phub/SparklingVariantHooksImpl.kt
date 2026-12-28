package com.mydeepdesign.phub

import android.app.Activity
import android.app.Application
import androidx.activity.ComponentActivity
import com.tiktok.sparkling.SparklingContext

/** Production always enters the Flutter host. Intent extras cannot select a bundle. */
class SparklingVariantHooksImpl : SparklingVariantHooks {
    override fun onApplicationCreate(application: Application) = HostBootstrap.install(application)

    override fun showLauncher(activity: ComponentActivity): Boolean {
        activity.startActivity(android.content.Intent(activity, HostFlutterActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
        activity.finish()
        return true
    }

    override fun createMainContext(activity: Activity, initialDataJson: String): SparklingContext =
        error("Release bundles must be opened through the verified miniapp host")
}
