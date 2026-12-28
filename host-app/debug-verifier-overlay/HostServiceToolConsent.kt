package __PACKAGE__

import android.app.Activity
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Non-modal native panel. Removing the panel or leaving the page never implicitly accepts. */
internal object HostServiceToolConsent {
    fun show(activity: Activity, offer: ServiceToolOffer, done: (AgentToolSession?) -> Unit) {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !offer.pending()) {
                offer.cancel()
                return@runOnUiThread done(null)
            }
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val panel = ScrollView(activity)
            val body = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 24, 32, 24)
                setBackgroundResource(android.R.drawable.dialog_holo_light_frame)
            }
            panel.addView(body)
            body.addView(TextView(activity).apply {
                setTextColor(android.graphics.Color.BLACK)
                text = tr(R.string.host_tool_consent, offer.app.appName ?: offer.app.appId,
                    offer.service.serviceId, offer.service.version)
            })
            val choices = offer.choices.map { binding ->
                val tool = binding.review
                val label = if (tool.access == "read") R.string.host_tool_read else R.string.host_tool_write
                CheckBox(activity).apply {
                    setTextColor(android.graphics.Color.BLACK)
                    text = tr(label, tool.description, tool.method, tool.resultFields.joinToString())
                    isChecked = false
                    body.addView(this)
                } to tool.method
            }
            var finished = false
            fun finish(session: AgentToolSession?) {
                if (finished) return
                finished = true
                offer.cancel()
                root.removeView(panel)
                if (session != null) showRevoke(activity, root, session)
                done(session)
            }
            fun button(label: Int, click: () -> Unit) = body.addView(Button(activity).apply {
                text = tr(label)
                setOnClickListener { click() }
            })
            button(R.string.host_tool_allow) {
                finish(offer.attach(choices.filter { it.first.isChecked }.map { it.second }.toSet()))
            }
            button(R.string.host_tool_deny) { finish(null) }
            panel.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: android.view.View) {}
                override fun onViewDetachedFromWindow(v: android.view.View) {
                    if (!finished) {
                        finished = true
                        offer.cancel()
                        done(null)
                    }
                }
            })
            root.addView(panel, FrameLayout.LayoutParams(-1, activity.resources.displayMetrics.heightPixels / 2,
                Gravity.BOTTOM))
            panel.post(object : Runnable {
                override fun run() {
                    if (finished) return
                    if (activity.isFinishing || activity.isDestroyed || !offer.pending()) finish(null)
                    else panel.postDelayed(this, 500)
                }
            })
        }
    }

    private fun showRevoke(activity: Activity, root: ViewGroup, session: AgentToolSession) {
        val button = Button(activity)
        fun stop() {
            session.revoke()
            root.removeView(button)
        }
        button.setOnClickListener { stop() }
        root.addView(button, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        button.post(object : Runnable {
            override fun run() {
                if (!button.isAttachedToWindow || session.revoked) {
                    stop()
                    return
                }
                button.text = tr(R.string.host_tool_revoke, session.lastAction.orEmpty())
                button.postDelayed(this, 1000)
            }
        })
    }
}
