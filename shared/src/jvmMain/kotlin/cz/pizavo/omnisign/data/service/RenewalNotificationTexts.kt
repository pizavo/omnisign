package cz.pizavo.omnisign.data.service

import java.util.Locale
import java.util.ResourceBundle

/** Base name of the renewal-notification message bundle on the classpath. */
private const val BUNDLE: String = "renewal-notifications"

/**
 * Bundle-lookup control that disables the default-locale fallback: a requested locale resolves to its own bundle
 * (and parent chain) or the English base, never the machine default. This keeps a Czech or Slovak default locale
 * from leaking into an explicitly English- or other-locale run.
 */
private val NO_FALLBACK: ResourceBundle.Control =
	ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES)

/**
 * The texts of the renewal notifications, those of [RenewalNotifier] and the label of the button with which
 * [WindowsNotificationService] lets the user close one.
 *
 * @param locale The locale to give them in.
 * @return The texts in the language of [locale], or in English where they are not translated into it.
 */
internal fun renewalNotificationTexts(locale: Locale): ResourceBundle =
	ResourceBundle.getBundle(BUNDLE, locale, NO_FALLBACK)
