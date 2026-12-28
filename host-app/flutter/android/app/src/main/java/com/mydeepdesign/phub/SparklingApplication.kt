// Copyright (c) 2025 TikTok Pte. Ltd.
// Licensed under the Apache License Version 2.0 that can be found in the
// LICENSE file in the root directory of this source tree.
package com.mydeepdesign.phub

import android.app.Application
import android.util.Log

import com.facebook.drawee.backends.pipeline.Fresco
import com.facebook.imagepipeline.core.ImagePipelineConfig
import com.facebook.imagepipeline.memory.PoolConfig
import com.facebook.imagepipeline.memory.PoolFactory
import com.tiktok.sparkling.hybridkit.HybridKit
import com.tiktok.sparkling.hybridkit.config.BaseInfoConfig
import com.tiktok.sparkling.hybridkit.config.SparklingHybridConfig
import com.tiktok.sparkling.hybridkit.config.SparklingLynxConfig
import com.tiktok.sparkling.method.registry.core.IDLBridgeMethod
import com.tiktok.sparkling.method.registry.core.SparklingBridgeManager
import com.tiktok.sparkling.method.router.close.RouterCloseMethod
import com.tiktok.sparkling.method.router.open.RouterOpenMethod
import com.tiktok.sparkling.method.router.utils.RouterProvider
import com.mydeepdesign.phub.BuiltinTemplateProvider

open class SparklingApplication : Application() {
    private val shared = java.util.concurrent.ConcurrentHashMap<String, android.content.SharedPreferences>()
    override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
        if (SlotProcess.index == null || !sharedNamespace(name)) return super.getSharedPreferences(name,mode)
        return shared.getOrPut(name) { SlotPreferences(this,name) }
    }

    override fun onCreate() {
        super.onCreate()
        // An isolated QuickJS service has no access to the app UID's caches or credentials.
        if (android.os.Process.myUid() != applicationInfo.uid) return
        val process = if (android.os.Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName()
            else runCatching { java.io.File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrNull()
        SlotProcess.initialize(this,process)
        HostNetworkSettings.initialize(this)
        if (process == "$packageName:godot") return
        initFresco()
        initSparkling()
    }

    private fun initFresco() {
        val factory = PoolFactory(PoolConfig.newBuilder().build())
        val builder = ImagePipelineConfig.newBuilder(applicationContext).setPoolFactory(factory)
        Fresco.initialize(applicationContext, builder.build())
    }

    private fun initSparkling() {
        createSparklingVariantHooks().onApplicationCreate(this)
        initHybridKit()
        initSparklingMethods()
    }

    private fun initHybridKit() {
        HybridKit.init(this)
        val baseInfoConfig = BaseInfoConfig(isDebug = BuildConfig.DEBUG)
        val lynxConfig =
            SparklingLynxConfig.build(this) {
                setTemplateProvider(BuiltinTemplateProvider(this@SparklingApplication))
            }
        val hybridConfig =
            SparklingHybridConfig.build(baseInfoConfig) {
                setLynxConfig(lynxConfig)
            }
        HybridKit.setHybridConfig(hybridConfig, this)
        HybridKit.initLynxKit()
    }

    private fun initSparklingMethods() {
        val autolinked = registerAutolinkMethods()
        if (!autolinked) {
            SparklingBridgeManager.registerIDLMethod(RouterOpenMethod::class.java)
            SparklingBridgeManager.registerIDLMethod(RouterCloseMethod::class.java)
        }
        RouterProvider.hostRouterDepend = SparklingHostRouterDepend()
    }

    private fun registerAutolinkMethods(): Boolean {
        var registered = false
        for (module in SparklingAutolink.modules) {
            for (className in module.methodClassNames) {
                val clazz =
                    runCatching {
                        Class.forName(className).asSubclass(IDLBridgeMethod::class.java)
                    }.getOrElse { error ->
                        Log.w(TAG, "Failed to load ${module.name} method $className", error)
                        null
                    }
                if (clazz == null) continue
                SparklingBridgeManager.registerIDLMethod(clazz)
                registered = true
            }
        }
        return registered
    }

    private companion object {
        const val TAG = "SparklingApplication"
    }
}
