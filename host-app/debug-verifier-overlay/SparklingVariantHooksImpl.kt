// Copyright (c) 2026 TikTok Pte. Ltd.
// Licensed under the Apache License Version 2.0 that can be found in the
// LICENSE file in the root directory of this source tree.
package __PACKAGE__

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.activity.ComponentActivity
import com.lynx.tasm.LynxView
import com.lynx.tasm.behavior.ImageInterceptor
import com.tiktok.sparkling.SparklingContext
import com.tiktok.sparkling.SparklingLifecycleDelegate
import com.tiktok.sparkling.debugtool.SparklingDebugTool
import com.tiktok.sparkling.hybridkit.base.IKitView
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.xml.transform.Transformer

/**
 * Debug-only host wiring. The official debug tool still provides the floating inspector;
 * the main page source is resolved by [DebugBundleVerifier] so this build can load either
 * a live WorkBench native URL or a verified release manifest.
 */
class SparklingVariantHooksImpl : SparklingVariantHooks {
    override fun onApplicationCreate(application: Application) {
        // Isolated workers share the Application class but run under a different UID.
        if (android.os.Process.myUid() != application.applicationInfo.uid) return
        SparklingDebugTool.init(
            application,
            SparklingDebugTool.Config(
                enableJsConsole = true,
                enableFloatingBall = true,
            ),
        )
        HostBootstrap.install(application)
    }

    override fun showLauncher(activity: ComponentActivity): Boolean {
        if (DebugBundleVerifier.hasAdbSource(activity)) return false
        DebugBundleVerifier.clearAdbConfigIfRequested(activity)
        activity.startActivity(android.content.Intent(activity, HostFlutterActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
        activity.finish()
        return true
    }

    override fun createMainContext(
        activity: Activity,
        initialDataJson: String,
    ): SparklingContext {
        // Default synchronous path: the official debug dev URL / packaged bundle.
        return contextFor(DebugDevUrlSupport.currentMainBundleSource(activity), initialDataJson)
    }

    override fun loadMainPage(
        activity: Activity,
        initialDataJson: String,
        onReady: (SparklingContext) -> Unit,
        onError: (String) -> Unit,
    ) {
        DebugBundleVerifier.resolve(
            activity,
            defaultBundle = { DebugDevUrlSupport.currentMainBundleSource(activity) },
            onReady = { source ->
                try {
                    Log.i(TAG, "loading the resolved Lynx bundle")
                    onReady(contextFor(source, initialDataJson))
                } catch (error: Throwable) {
                    onError("构建 Sparkling 页面失败：${error.message ?: error.javaClass.simpleName}")
                }
            },
            onError = onError,
        )
    }

    private fun contextFor(
        source: String,
        initialDataJson: String,
    ): SparklingContext {
        val scheme = DebugDevUrlSupport.buildMainPageSchemeWithSource(source)
        return SparklingContext().apply {
            this.scheme = scheme
            sparklingUIProvider = DebugSparklingUiProvider(initialDataJson, scheme)
            source.toHttpUrlOrNull()?.let { bundle ->
                val images = BundleRelativeImages(bundle)
                lifecycleDelegate = object : SparklingLifecycleDelegate {
                    override fun onLoadStart(view: IKitView, url: String) {
                        (view as? LynxView)?.let {
                            it.setImageInterceptor(images)
                            it.setAsyncImageInterceptor(images)
                        }
                    }
                }
            }
            withInitData(initialDataJson)
        }
    }

    /** Keep bundled images under the bundle directory, including its signed or loopback prefix. */
    private class BundleRelativeImages(private val bundle: HttpUrl) : ImageInterceptor {
        private val directory = bundle.encodedPath.substringBeforeLast('/') + "/"

        override fun shouldRedirectImageUrl(url: String): String {
            if (!url.startsWith("./")) return url
            val resolved = bundle.resolve(url) ?: return url
            if (resolved.scheme != bundle.scheme || resolved.host != bundle.host ||
                resolved.port != bundle.port || !resolved.encodedPath.startsWith(directory)
            ) return url
            return resolved.toString()
        }

        override fun loadImage(
            context: Context,
            cacheKey: String?,
            src: String?,
            width: Float,
            height: Float,
            transformer: Transformer?,
            handler: ImageInterceptor.CompletionHandler,
        ) = handler.imageLoadCompletion(null, null)
    }

    private companion object {
        const val TAG = "WorkBenchVerify"
    }
}
