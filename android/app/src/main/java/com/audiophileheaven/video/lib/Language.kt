// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video.lib

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import com.audiophileheaven.video.core.Lang
import com.audiophileheaven.video.core.Texts
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/** The app's own text files in the language [tag], whatever the phone speaks. */
private class FromApp(app: Context, override val tag: String) : Texts {
    override val locale: Locale = Locale.forLanguageTag(tag)
    // (English asks as somebody in the USA would: the plain "en" could find the made-up language of the test builds, en-XA)
    // (not written as one block with the phone's settings: in there "locale" would be the phone's own, and every change of language came one change late)
    private val res: Resources = LocaleList(if (tag == Lang.ENGLISH) Locale.US else locale).let { asked ->
        app.createConfigurationContext(Configuration(app.resources.configuration).also { it.setLocales(asked) }).resources
    }

    override fun one(id: Int): String = res.getString(id)
    override fun many(id: Int, n: Int): String = res.getQuantityText(id, n).toString()
}

/**
 * Which language the app speaks: the phone's own, or one that was chosen. Android 13 and newer keeps the choice for each app itself and offers it in its own
 * settings too; before that it lies in ours ([kept]). Nobody asks where the phone is.
 */
class Language(private val app: Application, private val kept: () -> String, private val keep: (String) -> Unit) {
    private val android = if (Build.VERSION.SDK_INT >= 33) app.getSystemService(LocaleManager::class.java) else null
    private val _chosen = MutableStateFlow("")

    /** One of [Lang.OWN], or "": as the phone. */
    val chosen: StateFlow<String> = _chosen
    private val _phone = MutableStateFlow(Lang.ENGLISH)

    /** What "as the phone" means now. */
    val phone: StateFlow<String> = _phone

    /** Told when other words are in use than before. */
    var onChange: () -> Unit = {}

    init {
        Lang.english = FromApp(app, Lang.ENGLISH)
        // (chosen on an older Android, and the phone was brought to 13: the choice goes to where it lies now)
        if (Build.VERSION.SDK_INT >= 33 && android != null && kept().isNotEmpty()) {
            if (android.applicationLocales.isEmpty) android.applicationLocales = LocaleList.forLanguageTags(kept())
            keep("")
        }
        again()
    }

    /** The phone speaks another language now, or Android's settings chose one for this app. */
    fun again() {
        val own = if (Build.VERSION.SDK_INT >= 33 && android != null) android.applicationLocales.let { if (it.isEmpty) "" else tag(it) } else kept()
        use(own)
    }

    /** [tag]: one of [Lang.OWN], or "": as the phone. At once, whatever plays goes on. */
    fun choose(tag: String) {
        if (Build.VERSION.SDK_INT >= 33 && android != null) android.applicationLocales = if (tag.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
        else keep(tag)
        use(tag)
    }

    private fun use(own: String) {
        val phones = if (Build.VERSION.SDK_INT >= 33 && android != null) android.systemLocales else Resources.getSystem().configuration.locales
        _phone.value = tag(phones)
        _chosen.value = own
        val now = own.ifEmpty { _phone.value }
        if ((Lang.now as? FromApp)?.tag == now) return
        Lang.now = if (now == Lang.ENGLISH) Lang.english else FromApp(app, now)
        onChange()
    }

    private fun tag(l: LocaleList): String {
        val all = (0 until l.size()).map { l[it] }
        // (the made-up language of the test builds: every text longer and with accents)
        if (com.audiophileheaven.video.BuildConfig.DEBUG && all.firstOrNull()?.toLanguageTag() == MADE_UP) return MADE_UP
        return Lang.match(all)
    }

    companion object {
        const val MADE_UP = "en-XA"
    }
}
