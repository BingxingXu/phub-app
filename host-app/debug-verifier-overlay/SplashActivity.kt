// Copyright (c) 2026 TikTok Pte. Ltd.
// Licensed under the Apache License Version 2.0 that can be found in the
// LICENSE file in the root directory of this source tree.
package __PACKAGE__

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.tiktok.sparkling.Sparkling
import com.tiktok.sparkling.SparklingContext
import com.tiktok.sparkling.method.registry.core.utils.JsonUtils

class SplashActivity : ComponentActivity() {
    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(HostEnvironment.themedContext(base))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gotoSparklingPage()
    }

    private fun gotoSparklingPage() {
        val hooks = createSparklingVariantHooks()
        try {
            if (hooks.showLauncher(this)) return
            val initialData = mapOf<Any, Any>()
            val initialDataJson = "{ \"initial_data\":${JsonUtils.toJson(initialData)}}"
            hooks.loadMainPage(
                this,
                initialDataJson,
                onReady = { context ->
                    try {
                        launchPage(context)
                        finish()
                    } catch (error: Exception) {
                        showVerificationError("启动 Sparkling 页面失败：${error.message ?: error.javaClass.simpleName}")
                    }
                },
                onError = ::showVerificationError,
            )
        } catch (error: Throwable) {
            showVerificationError(
                "应用初始化失败：${error.message ?: error.javaClass.simpleName}",
            )
        }
    }

    private fun launchPage(context: SparklingContext) {
        Sparkling.build(this, context).navigate()
    }

    private fun showVerificationError(message: String) {
        Log.e(TAG, message)
        if (isFinishing || isDestroyed) return
        // There is no underlying page to return to: show an inline failure, not a modal.
        val colors = obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground, android.R.attr.textColorPrimary))
        val surface = colors.getColor(0, android.graphics.Color.WHITE)
        val ink = colors.getColor(1, android.graphics.Color.BLACK)
        colors.recycle()
        fun dp(size: Int) = (size * resources.displayMetrics.density + .5f).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(28), dp(28), dp(28))
            addView(TextView(context).apply {
                text = "无法打开页面"; textSize = 25f; setTextColor(ink); setTypeface(typeface, Typeface.BOLD)
            })
            addView(TextView(context).apply {
                text = message; textSize = 16f; setTextColor(ink); setTextIsSelectable(true)
                setPadding(0, dp(12), 0, dp(24))
            })
            addView(Button(context).apply {
                text = "关闭"; minHeight = dp(48); setTextColor(surface); stateListAnimator = null
                background = RippleDrawable(ColorStateList.valueOf(0x44888888),
                    GradientDrawable().apply { setColor(ink); cornerRadius = dp(24).toFloat() }, null)
                setOnClickListener { finish() }
            })
        }
        setContentView(ScrollView(this).apply { isFillViewport = true; setBackgroundColor(surface); addView(content) })
    }

    private companion object {
        const val TAG = "WorkBenchVerify"
    }
}
