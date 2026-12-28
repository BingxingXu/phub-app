package __PACKAGE__

import android.content.Context
import android.content.res.Configuration
import android.util.AtomicFile
import java.io.File

/** Reads the same cross-process preference as the installed host appearance settings. */
internal object HostEnvironment {
    fun themedContext(base: Context): Context {
        HostLanguage.initialize(base)
        val night = overrideNight(base)
        val configuration = Configuration()
        configuration.setLocale(HostLanguage.locale())
        if (night != null) configuration.uiMode = (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        return base.createConfigurationContext(configuration)
    }

    fun theme(context: Context): String {
        val night = overrideNight(context) ?: (context.applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        return if (night == Configuration.UI_MODE_NIGHT_YES) "dark" else "light"
    }

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "host-appearance"))

    fun appearance(context: Context) = runCatching {
        file(context).readFully().toString(Charsets.UTF_8)
    }.getOrDefault("auto")

    fun saveAppearance(context: Context, mode: String) {
        val target = file(context)
        val output = target.startWrite()
        try {
            output.write(mode.toByteArray())
            target.finishWrite(output)
        } catch (error: Exception) {
            target.failWrite(output)
            throw error
        }
    }

    private fun overrideNight(context: Context): Int? = when (appearance(context)) {
        "dark" -> Configuration.UI_MODE_NIGHT_YES
        "light" -> Configuration.UI_MODE_NIGHT_NO
        else -> null
    }
}
