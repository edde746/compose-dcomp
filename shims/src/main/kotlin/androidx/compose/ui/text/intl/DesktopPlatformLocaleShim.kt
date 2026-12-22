@file:JvmName("DesktopPlatformLocale_desktopKt")

package androidx.compose.ui.text.intl

import java.util.Locale as JavaLocale

private val RTL_SCRIPTS: Set<String> = setOf(
    "arab", "hebr", "syrc", "thaa", "nkoo", "adlm", "mand", "samr", "mend", "rohg", "yezi",
)

private val RTL_LANGUAGES: Set<String> = setOf(
    "ar", "arc", "dv", "fa", "he", "iw", "ji", "khw", "ks", "ps", "syr", "ug", "ur", "yi",
)

internal fun createPlatformLocaleDelegate(): PlatformLocaleDelegate = object : PlatformLocaleDelegate {
    @Suppress("OVERRIDE_DEPRECATION")
    override val current: LocaleList
        get() = LocaleList(listOf(Locale(JavaLocale.getDefault())))
}

public fun Locale.isRtl(): Boolean {
    val script = platformLocale.script.lowercase(JavaLocale.ROOT)
    if (script.isNotEmpty()) {
        return script in RTL_SCRIPTS
    }
    val lang = platformLocale.language.lowercase(JavaLocale.ROOT)
    return lang in RTL_LANGUAGES
}
