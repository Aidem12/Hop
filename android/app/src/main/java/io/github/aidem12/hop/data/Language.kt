package io.github.aidem12.hop.data

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import java.util.Locale

/** Spanish of any country, or English for every other language. */
fun spoken(system: Locale): Locale = if (system.language == "es" || system.language == "en") system else Locale.ENGLISH

/** The first language of the phone decides. Android by itself would take Spanish when it is only the second one of the list;
 * this list keeps the order of the person, also then. */
fun language(): Configuration = Configuration().apply {
    fontScale = 0f                              // not said here: the one of the phone
    setLocale(spoken(LocaleList.getDefault()[0]))
}

/** For the texts outside the screen. */
fun Context.inItsLanguage(): Context = createConfigurationContext(language())
