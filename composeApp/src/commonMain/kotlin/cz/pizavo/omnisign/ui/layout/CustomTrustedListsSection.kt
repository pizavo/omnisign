package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.sharingAddressOf
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.ButtonVariant
import cz.pizavo.omnisign.lumo.components.Chip
import cz.pizavo.omnisign.lumo.components.Icon
import cz.pizavo.omnisign.lumo.components.IconButton
import cz.pizavo.omnisign.lumo.components.IconButtonVariant
import cz.pizavo.omnisign.lumo.components.SelectableContent
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.lumo.components.Tooltip
import cz.pizavo.omnisign.lumo.components.TooltipBox
import cz.pizavo.omnisign.lumo.components.rememberTooltipState
import cz.pizavo.omnisign.lumo.components.textfield.UnderlinedTextField
import cz.pizavo.omnisign.ui.platform.isReadableCertificateFile
import cz.pizavo.omnisign.ui.platform.isWebPlatform
import cz.pizavo.omnisign.ui.platform.platformFilePath
import cz.pizavo.omnisign.ui.platform.trustedListSourceUri
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import io.github.vinceglb.filekit.name
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Reusable section for listing, adding, and removing custom ETSI Trusted List sources.
 *
 * Displays a list of existing [CustomTrustedListConfig] entries with source and optional
 * signing certificate badge, followed by an inline form for adding new entries.
 * The component is agnostic of storage scope — callers wire it into the global settings
 * dialog or a profile edit panel.
 *
 * An entry that is loaded from the same address as another one names that one, because removing
 * only one of them changes nothing. The web app leaves this out: the server shows its addresses
 * without their queries, so two of them may only look the same, and nobody can remove one there.
 *
 * @param trustedLists The current list of custom trusted list sources to display.
 * @param onAdd Called with a newly constructed [CustomTrustedListConfig] to append.
 * @param onRemove Called with the index of the entry to remove.
 * @param addError Human-readable error from the last failed addition attempt, or `null`.
 * @param onClearError Called to dismiss [addError] when the user starts a new interaction.
 * @param onError Called with a human-readable message when adding a trusted list fails validation.
 * @param onBuild Called when the user clicks "Build Custom TL", with [onAdd], through which the Trusted
 *   List builder adds the list it compiles to these lists, as the add form does. When `null` the
 *   button is hidden (e.g., on Wasm where the compiler is unavailable).
 * @param globalLists The global lists that a profile with [trustedLists] takes over, or none when
 *   these are the global lists.
 */
@Composable
fun CustomTrustedListsSection(
	trustedLists: List<CustomTrustedListConfig>,
	onAdd: (CustomTrustedListConfig) -> Unit,
	onRemove: (Int) -> Unit,
	addError: String? = null,
	onClearError: () -> Unit = {},
	onError: (String) -> Unit = {},
	onBuild: ((register: (CustomTrustedListConfig) -> Unit) -> Unit)? = null,
	globalLists: List<CustomTrustedListConfig> = emptyList(),
) {
	if (trustedLists.isEmpty()) {
		Text(
			text = stringResource(Res.string.customtl_no_lists),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
		)
	} else {
		trustedLists.forEachIndexed { index, tl ->
			TrustedListRow(
				trustedList = tl,
				others = if (isWebPlatform()) emptyList() else namesAtAddressOf(tl, trustedLists, globalLists),
				onRemove = { onRemove(index) },
			)
			if (index < trustedLists.lastIndex) {
				Spacer(modifier = Modifier.height(4.dp))
			}
		}
	}

	if (!isWebPlatform()) {
		Spacer(modifier = Modifier.height(12.dp))

		TrustedListAddForm(
			onAdd = onAdd,
			error = addError,
			onClearError = onClearError,
			onError = onError,
		)
	}

	if (onBuild != null) {
		Spacer(modifier = Modifier.height(12.dp))
		Button(
			text = stringResource(Res.string.customtl_build_button),
			variant = ButtonVariant.SecondaryOutlined,
			onClick = { onBuild(onAdd) },
		)
	}
}

/** The names of those of [trustedLists] and [globalLists] that are loaded from the address of [list] beside it. */
@Composable
private fun namesAtAddressOf(
	list: CustomTrustedListConfig,
	trustedLists: List<CustomTrustedListConfig>,
	globalLists: List<CustomTrustedListConfig>,
): List<String> = trustedLists.sharingAddressOf(list).map { it.name } +
	globalLists.sharingAddressOf(list, replacing = trustedLists)
		.map { stringResource(Res.string.customtl_global_list, it.name) }

/**
 * Single row displaying a registered custom trusted list with its source and a remove button.
 *
 * @param trustedList The trusted list entry to display.
 * @param others The names of the other lists loaded from the same address, which a warning lists.
 * @param onRemove Callback invoked when the user clicks the remove button.
 */
@Composable
private fun TrustedListRow(
	trustedList: CustomTrustedListConfig,
	others: List<String>,
	onRemove: () -> Unit,
) {
	Row(
		modifier = Modifier.fillMaxWidth(),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.SpaceBetween,
	) {
		Column(modifier = Modifier.weight(1f)) {
			Row(
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Text(text = trustedList.name, style = LumoTheme.typography.label1)
				if (trustedList.signingCertPath != null) {
					Chip(
						label = {
							Text(
								text = stringResource(Res.string.customtl_signed_badge),
								style = LumoTheme.typography.body2,
							)
						},
						selected = false,
						enabled = false,
						onClick = {},
					)
				}
			}
			Text(
				text = trustedList.source,
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.textSecondary,
			)
			if (trustedList.signingCertPath != null) {
				Text(
					text = stringResource(Res.string.customtl_cert_path, trustedList.signingCertPath.orEmpty()),
					style = LumoTheme.typography.body2,
					color = LumoTheme.colors.textSecondary,
				)
			}
			if (others.isNotEmpty()) {
				TrustedListWarning(stringResource(Res.string.customtl_same_address, others.joinToString()))
			}
		}
		IconButton(
			variant = IconButtonVariant.Ghost,
			onClick = onRemove,
		) {
			Icon(
				painter = painterResource(Res.drawable.icon_x),
				contentDescription = stringResource(Res.string.customtl_remove_description, trustedList.name),
				modifier = Modifier.size(16.dp),
			)
		}
	}
}

/** A warning about a trusted list, or about the source of one, that says [text]. */
@Composable
private fun TrustedListWarning(text: String) {
	Row(
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(4.dp),
	) {
		Icon(
			painter = painterResource(Res.drawable.icon_alert_warning),
			contentDescription = null,
			tint = LumoTheme.colors.warning,
			modifier = Modifier.size(14.dp),
		)
		Text(
			text = text,
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.warning,
		)
	}
}

/**
 * Inline form for adding a new custom trusted list source.
 *
 * Provides a name field, a source URL/path field, and an optional signing certificate
 * path field with a file picker. A warning is shown while the source is a URL fetched without
 * TLS, over `http:`, `ftp:` or `ldap:`. On submission, an absolute file path is stored as its `file:`
 * URI, as the CLI stores one, and the [onAdd] callback receives the constructed
 * [CustomTrustedListConfig]. A source DSS could not load, or a signing certificate that is not a
 * readable file named by its absolute path, is reported through [onError] instead.
 *
 * @param onAdd Called with the new [CustomTrustedListConfig] on successful validation.
 * @param error Human-readable error message from the last failed attempt, or `null`.
 * @param onClearError Called to clear [error] when the user starts a new interaction.
 * @param onError Called with a human-readable message when validation fails.
 */
@Composable
private fun TrustedListAddForm(
	onAdd: (CustomTrustedListConfig) -> Unit,
	error: String? = null,
	onClearError: () -> Unit = {},
	onError: (String) -> Unit = {},
) {
	var name by remember { mutableStateOf("") }
	var source by remember { mutableStateOf("") }
	var signingCertPath by remember { mutableStateOf("") }

	val certFilePicker = rememberFilePickerLauncher(
		type = FileKitType.File(extensions = listOf("pem", "der", "crt", "cer")),
	) { file: PlatformFile? ->
		if (file != null) {
			signingCertPath = platformFilePath(file) ?: file.name
			onClearError()
		}
	}

	if (error != null) {
		SelectableContent {
			Text(
				text = error,
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.error,
			)
		}
		Spacer(modifier = Modifier.height(4.dp))
	}

	Row(
		modifier = Modifier.fillMaxWidth(),
		horizontalArrangement = Arrangement.spacedBy(8.dp),
		verticalAlignment = Alignment.Bottom,
	) {
		UnderlinedTextField(
			value = name,
			onValueChange = {
				name = it
				onClearError()
			},
			label = { Text(text = stringResource(Res.string.customtl_name_label)) },
			placeholder = { Text(text = stringResource(Res.string.customtl_name_placeholder)) },
			singleLine = true,
			modifier = Modifier.weight(1f),
		)
		UnderlinedTextField(
			value = source,
			onValueChange = {
				source = it
				onClearError()
			},
			label = { Text(text = stringResource(Res.string.customtl_source_label)) },
			placeholder = { Text(text = stringResource(Res.string.customtl_source_placeholder)) },
			singleLine = true,
			modifier = Modifier.weight(2f),
		)
	}

	val sourceWarning = trustedListSourceUri(source.trim())
			?.let { !it.startsWith("https://") && !it.startsWith("file:") } == true
	val invalidSourceMessage = stringResource(Res.string.customtl_source_invalid)
	val unreadableCertMessage = stringResource(Res.string.customtl_cert_unreadable, signingCertPath.trim())

	if (sourceWarning) {
		Spacer(modifier = Modifier.height(4.dp))
		TrustedListWarning(stringResource(Res.string.customtl_source_warning))
	}

	Spacer(modifier = Modifier.height(8.dp))

	Row(
		modifier = Modifier.fillMaxWidth(),
		horizontalArrangement = Arrangement.spacedBy(8.dp),
		verticalAlignment = Alignment.Bottom,
	) {
		UnderlinedTextField(
			value = signingCertPath,
			onValueChange = {
				signingCertPath = it
				onClearError()
			},
			label = { Text(text = stringResource(Res.string.customtl_cert_label)) },
			placeholder = { Text(text = stringResource(Res.string.customtl_cert_placeholder)) },
			singleLine = true,
			modifier = Modifier.weight(1f),
			trailingIcon = {
				TooltipBox(
					tooltip = { Tooltip { Text(text = stringResource(Res.string.action_browse)) } },
					state = rememberTooltipState(),
				) {
					IconButton(
						modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
						variant = IconButtonVariant.Ghost,
						onClick = { certFilePicker.launch() },
					) {
						Icon(
							painter = painterResource(Res.drawable.icon_folder),
							contentDescription = stringResource(Res.string.customtl_browse_cert_description),
							modifier = Modifier.size(18.dp),
						)
					}
				}
			},
		)
		Button(
			text = stringResource(Res.string.action_add),
			variant = ButtonVariant.PrimaryOutlined,
			enabled = name.isNotBlank() && source.isNotBlank(),
			onClick = {
				val trimmedCert = signingCertPath.trim().ifBlank { null }
				val sourceUri = trustedListSourceUri(source.trim())
				when {
					sourceUri == null -> onError(invalidSourceMessage)
					trimmedCert != null && !isReadableCertificateFile(trimmedCert) -> onError(unreadableCertMessage)
					else -> {
						onAdd(
							CustomTrustedListConfig(
								name = name.trim(),
								source = sourceUri,
								signingCertPath = trimmedCert,
							)
						)
						name = ""
						source = ""
						signingCertPath = ""
					}
				}
			},
		)
	}
}



