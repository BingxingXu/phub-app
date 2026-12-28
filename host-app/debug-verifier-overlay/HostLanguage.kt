package __PACKAGE__

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import dev.irisui.content.IrisGroupedList
import dev.irisui.content.IrisListItem
import java.util.Locale

internal object HostLanguage {
    @Volatile private lateinit var localized: Context

    fun initialize(context: Context) {
        val app = context.applicationContext
        val locale = resolve(selection(app), app.resources.configuration.locales[0])
        localized = app.createConfigurationContext(Configuration().apply { setLocale(locale) })
    }

    private fun prefs(context: Context) = context.getSharedPreferences("host-language", Context.MODE_PRIVATE)
    fun selection(context: Context) = prefs(context).getString("language", "")
        ?.takeIf { it == "zh" || it == "en" }.orEmpty()

    fun resolve(choice: String, system: Locale): Locale = when (choice.ifBlank { system.language }) {
        "zh" -> Locale.SIMPLIFIED_CHINESE
        else -> Locale.ENGLISH
    }

    fun locale(): Locale = localized.resources.configuration.locales[0]

    fun save(activity: Activity, choice: String) {
        prefs(activity).edit().putString("language", choice).apply()
        activity.intent.putExtra("restoreMine", true)
        activity.recreate()
    }

    fun context(): Context = localized
}

internal fun tr(@androidx.annotation.StringRes id: Int, vararg args: Any): String =
    HostLanguage.context().getString(id, *args)

private fun languages() = linkedMapOf("" to tr(R.string.host_system_default), "zh" to "简体中文", "en" to "English")
internal fun languageLabel(activity: Activity) = languages().getValue(HostLanguage.selection(activity))
