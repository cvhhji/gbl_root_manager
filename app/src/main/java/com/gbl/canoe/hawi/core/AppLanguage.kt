package com.gbl.canoe.hawi.core

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

object AppLanguage {
    fun current(context: Context): String {
        val saved = context.getSharedPreferences("appearance", Context.MODE_PRIVATE).getString("language", null)
        if (saved == "zh" || saved == "en") return saved
        return if (context.resources.configuration.locales[0].language == "zh") "zh" else "en"
    }

    fun context(context: Context, language: String = current(context)): Context {
        require(language == "zh" || language == "en")
        val configuration = Configuration(context.resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(language))
        return context.createConfigurationContext(configuration)
    }
}
