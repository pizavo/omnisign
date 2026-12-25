package cz.pizavo.omnisign.ui.layout

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.ButtonVariant
import cz.pizavo.omnisign.lumo.components.Chip
import cz.pizavo.omnisign.lumo.components.HorizontalDivider
import cz.pizavo.omnisign.lumo.components.Icon
import cz.pizavo.omnisign.lumo.components.IconButton
import cz.pizavo.omnisign.lumo.components.IconButtonVariant
import cz.pizavo.omnisign.lumo.components.SelectableContent
import cz.pizavo.omnisign.lumo.components.Switch
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.lumo.components.Tooltip
import cz.pizavo.omnisign.lumo.components.TooltipBox
import cz.pizavo.omnisign.lumo.components.TriStateToggle
import cz.pizavo.omnisign.lumo.components.TriToggleState
import cz.pizavo.omnisign.lumo.components.rememberTooltipState
import cz.pizavo.omnisign.lumo.components.textfield.UnderlinedTextField
import cz.pizavo.omnisign.ui.model.ProfileEditState
import cz.pizavo.omnisign.ui.model.TrustedCertAddError
import cz.pizavo.omnisign.ui.model.resolve
import cz.pizavo.omnisign.ui.viewmodel.undoStagedTrustedCertRemoval
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Edit form rendered inside the Profiles side panel when the user is editing a profile.
 *
 * The form is organized into sections separated by dividers:
 * 1. Profile name (read-only header)
 * 2. Description text field
 * 3. Algorithm selectors (dropdowns) and timestamp level overrides (tri-state toggles)
 * 4. Timestamp server toggle and fields
 * 5. Disabled algorithm chip selectors
 * 6. Save button, disabled while the file of a certificate to trust is read, since the save would leave
 *    the certificate out
 *
 * @param state The current [ProfileEditState] holding all form field values.
 * @param onFieldChange Callback accepting a transform function to update a single field.
 * @param onSave Called when the user clicks the Save button.
 * @param hasChanges Whether any persistable field differs from the originally loaded state.
 * @param readOnly When `true` (web target, read-only server config) every input is disabled, the
 *   Save button and the editable Trusted Lists section are hidden, so the profile is view-only.
 * @param globalDisabledHashAlgorithms Hash algorithms disabled at the global level.
 *   These appear greyed-out in the algorithm selector and are always shown as
 *   disabled in the chip toggles.
 * @param globalDisabledEncryptionAlgorithms Encryption algorithms disabled at the global level.
 *   Same behavior as [globalDisabledHashAlgorithms].
 * @param globalSignatureLevel The global default signature level. When the archival timestamp is
 *   active, set on the profile or inherited from this level, the signature timestamp toggle is
 *   forced to `ENABLED` and disabled; a toggle left on Inherit otherwise keeps showing Inherit.
 * @param onBuildTl Called when the user clicks "Build Custom TL", with the function that adds a
 *   compiled list to this profile's trusted lists, staged like one added with the add form and
 *   saved with the profile, or `null` when unavailable.
 * @param onStageTrustedCert Called with the picked certificate bytes, type, and source to parse and
 *   stage an addition to this profile's scope (dedup-checked by the ViewModel); committed on Save.
 * @param globalTrustedLists The global trusted lists, which this profile takes over: a list of the
 *   profile that is loaded from the same address as one of them says so.
 */
@Composable
fun ProfileEditPanel(
    state: ProfileEditState,
    onFieldChange: ((ProfileEditState) -> ProfileEditState) -> Unit,
    onSave: () -> Unit,
    hasChanges: Boolean = true,
    readOnly: Boolean = false,
    globalDisabledHashAlgorithms: Set<HashAlgorithm> = emptySet(),
    globalDisabledEncryptionAlgorithms: Set<EncryptionAlgorithm> = emptySet(),
    globalSignatureLevel: SignatureLevel = SignatureLevel.PADES_BASELINE_B,
    onBuildTl: ((register: (CustomTrustedListConfig) -> Unit) -> Unit)? = null,
    onStageTrustedCert: (ByteArray, TrustedCertificateType, String) -> Unit = { _, _, _ -> },
    globalTrustedLists: List<CustomTrustedListConfig> = emptyList(),
) {
    var readingCertificate by remember { mutableStateOf(false) }

    state.error?.let { error ->
        SelectableContent {
            Text(
                text = error.resolve(),
                style = LumoTheme.typography.body2,
                color = LumoTheme.colors.error,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
    }

    Text(
        text = state.profileName,
        style = LumoTheme.typography.h4,
        color = LumoTheme.colors.text,
    )

    Spacer(modifier = Modifier.height(12.dp))

    DescriptionSection(state = state, onFieldChange = onFieldChange, readOnly = readOnly)

    SectionDivider()

    AlgorithmSection(
        state = state,
        onFieldChange = onFieldChange,
        readOnly = readOnly,
        globalDisabledHashAlgorithms = globalDisabledHashAlgorithms,
        globalDisabledEncryptionAlgorithms = globalDisabledEncryptionAlgorithms,
        globalSignatureLevel = globalSignatureLevel,
    )

    SectionDivider()

    TimestampSection(
        state = state,
        onFieldChange = onFieldChange,
        readOnly = readOnly,
        globalDisabledHashAlgorithms = globalDisabledHashAlgorithms,
    )

    SectionDivider()

    DisabledAlgorithmsSection(
        state = state,
        onFieldChange = onFieldChange,
        readOnly = readOnly,
        globalDisabledHashAlgorithms = globalDisabledHashAlgorithms,
        globalDisabledEncryptionAlgorithms = globalDisabledEncryptionAlgorithms,
    )

    SectionDivider()

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = stringResource(Res.string.label_alert_not_eu_lotl), style = LumoTheme.typography.body2)
            InfoTooltip(text = stringResource(Res.string.profileedit_alert_eu_lotl_tooltip))
        }
        TriStateToggle(
            state = state.alertIfNotEuLotlOverride,
            onStateChange = { value -> if (!readOnly) onFieldChange { it.copy(alertIfNotEuLotlOverride = value) } },
            enabled = !readOnly,
        )
    }

    if (!readOnly) {
    SectionDivider()

    var tlsExpanded by remember { mutableStateOf(false) }

    CollapsibleSectionHeader(
        title = stringResource(Res.string.profileedit_trusted_lists_title),
        count = state.customTrustedLists.size,
        expanded = tlsExpanded,
        onToggle = { tlsExpanded = !tlsExpanded },
    )

    AnimatedVisibility(
        visible = tlsExpanded,
        enter = expandVertically(),
        exit = shrinkVertically(),
    ) {
        Column {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(Res.string.profileedit_trusted_lists_description),
                style = LumoTheme.typography.body2,
                color = LumoTheme.colors.textSecondary,
            )
            Spacer(modifier = Modifier.height(8.dp))

            CustomTrustedListsSection(
                trustedLists = state.customTrustedLists,
                onAdd = { tl ->
                    onFieldChange {
                        it.copy(
                            customTrustedLists = it.customTrustedLists.filter { existing -> existing.name != tl.name } + tl
                        )
                    }
                },
                onRemove = { index ->
                    onFieldChange {
                        it.copy(customTrustedLists = it.customTrustedLists.toMutableList().apply { removeAt(index) })
                    }
                },
                addError = state.tlAddError,
                onClearError = { onFieldChange { it.copy(tlAddError = null) } },
                onError = { message -> onFieldChange { it.copy(tlAddError = message) } },
                onBuild = onBuildTl,
                globalLists = globalTrustedLists,
            )
        }
    }
    }

    SectionDivider()

    var certsExpanded by remember { mutableStateOf(false) }

    val trustedCertCount = (
        state.trustedCertificates.count { it.fingerprint !in state.pendingTrustedCertRemovals } +
            state.pendingTrustedCertAdds.size
        ).takeIf { state.trustedCertsReadError == null }

    CollapsibleSectionHeader(
        title = stringResource(Res.string.profileedit_trusted_certs_title),
        count = trustedCertCount,
        expanded = certsExpanded,
        onToggle = { certsExpanded = !certsExpanded },
    )

    AnimatedVisibility(
        visible = certsExpanded,
        enter = expandVertically(),
        exit = shrinkVertically(),
    ) {
        Column {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(Res.string.profileedit_trusted_certs_description),
                style = LumoTheme.typography.body2,
                color = LumoTheme.colors.textSecondary,
            )
            Spacer(modifier = Modifier.height(8.dp))

            if (!state.trustedCertsAvailable) {
                Text(
                    text = stringResource(Res.string.msg_trusted_certs_unavailable),
                    style = LumoTheme.typography.body2,
                    color = LumoTheme.colors.textSecondary,
                )
            } else if (readOnly) {
                TrustedCertificateList(
                    certificates = state.trustedCertificates,
                    readError = state.trustedCertsReadError,
                )
            } else {
                TrustedCertificatesSection(
                    certificates = state.trustedCertificates,
                    readError = state.trustedCertsReadError,
                    pendingAdditions = state.pendingTrustedCertAdds,
                    pendingRemovals = state.pendingTrustedCertRemovals,
                    onStageAddition = onStageTrustedCert,
                    onReadingChange = { readingCertificate = it },
                    onStageRemoval = { fingerprint ->
                        onFieldChange {
                            it.copy(pendingTrustedCertRemovals = it.pendingTrustedCertRemovals + fingerprint)
                        }
                    },
                    onUnstageRemoval = { fingerprint ->
                        onFieldChange { current ->
                            undoStagedTrustedCertRemoval(
                                fingerprint = fingerprint,
                                additions = current.pendingTrustedCertAdds,
                                removals = current.pendingTrustedCertRemovals,
                            ) { additions, removals ->
                                current.copy(pendingTrustedCertAdds = additions, pendingTrustedCertRemovals = removals)
                            }
                        }
                    },
                    onUnstageAddition = { index ->
                        onFieldChange {
                            it.copy(
                                pendingTrustedCertAdds =
                                    it.pendingTrustedCertAdds.filterIndexed { i, _ -> i != index },
                            )
                        }
                    },
                    addError = state.trustedCertAddError?.resolve(),
                    onClearError = { onFieldChange { it.copy(trustedCertAddError = null) } },
                    onError = { message -> onFieldChange { it.copy(trustedCertAddError = TrustedCertAddError.Domain(LocalizableText.Literal(message))) } },
                )
            }
        }
    }

    if (!readOnly) {
        Spacer(modifier = Modifier.height(16.dp))

        Button(
            text = stringResource(Res.string.action_save),
            variant = ButtonVariant.Primary,
            enabled = hasChanges && !state.saving && !readingCertificate,
            loading = state.saving,
            onClick = onSave,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(8.dp))
    }
}

/**
 * Description textarea section.
 */
@Composable
private fun DescriptionSection(
    state: ProfileEditState,
    onFieldChange: ((ProfileEditState) -> ProfileEditState) -> Unit,
    readOnly: Boolean,
) {
    UnderlinedTextField(
        value = state.description,
        onValueChange = { value -> onFieldChange { it.copy(description = value) } },
        label = { Text(text = stringResource(Res.string.profileedit_description_label)) },
        placeholder = { Text(text = stringResource(Res.string.profileedit_description_placeholder)) },
        singleLine = false,
        minLines = 3,
        enabled = !readOnly,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * Hash algorithm, encryption algorithm selectors, and timestamp level overrides.
 *
 * Algorithms that are disabled at the global level are shown as greyed-out
 * in the dropdown and cannot be selected. Timestamp overrides use a tri-state
 * toggle (Disable / Inherit / Enable).
 *
 * The signature timestamp toggle is forced to `ENABLED` and disabled whenever
 * archival timestamps are effectively active — either because the profile
 * explicitly sets archival to ENABLED, or because it inherits B-LTA from global.
 * It works this out with [ProfileEditState.archivalTimestampActive], the rule Save resolves
 * the toggles by, from the global level the panel last read. Save resolves them against the
 * global level as stored when it is clicked, so the form can differ from what is saved only
 * while a global level changed outside the app, such as with the CLI, has not been read yet.
 */
@Composable
private fun AlgorithmSection(
    state: ProfileEditState,
    onFieldChange: ((ProfileEditState) -> ProfileEditState) -> Unit,
    readOnly: Boolean,
    globalDisabledHashAlgorithms: Set<HashAlgorithm>,
    globalDisabledEncryptionAlgorithms: Set<EncryptionAlgorithm>,
    globalSignatureLevel: SignatureLevel,
) {
    val archivalEffectivelyEnabled = state.archivalTimestampActive(globalSignatureLevel)

    Text(text = stringResource(Res.string.profileedit_algorithms_timestamps_section), style = LumoTheme.typography.label1)
    Spacer(modifier = Modifier.height(8.dp))

    DropdownSelector(
        selected = state.hashAlgorithm,
        options = HashAlgorithm.entries.toList(),
        onSelect = { value -> onFieldChange { it.copy(hashAlgorithm = value) } },
        label = { Text(text = stringResource(Res.string.label_hash_algorithm)) },
        disabledOptions = globalDisabledHashAlgorithms,
        itemLabel = { it.name },
        enabled = !readOnly,
        modifier = Modifier.fillMaxWidth(),
    )

    Spacer(modifier = Modifier.height(8.dp))

    DropdownSelector(
        selected = state.encryptionAlgorithm,
        options = EncryptionAlgorithm.entries.toList(),
        onSelect = { value -> onFieldChange { it.copy(encryptionAlgorithm = value) } },
        label = { Text(text = stringResource(Res.string.label_encryption_algorithm)) },
        disabledOptions = globalDisabledEncryptionAlgorithms,
        itemLabel = { it.name },
        enabled = !readOnly,
        modifier = Modifier.fillMaxWidth(),
    )

    Spacer(modifier = Modifier.height(12.dp))

    Text(text = stringResource(Res.string.profileedit_timestamp_overrides_section), style = LumoTheme.typography.label1)
    Spacer(modifier = Modifier.height(8.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = stringResource(Res.string.label_signature_timestamp), style = LumoTheme.typography.body2)
            InfoTooltip(text = stringResource(Res.string.label_produces_b_lt))
        }
        if (archivalEffectivelyEnabled) {
            val reason = if (state.archivalTimestampOverride == TriToggleState.ENABLED) {
                stringResource(Res.string.profileedit_archival_required_by_profile)
            } else {
                stringResource(Res.string.profileedit_archival_required_by_global)
            }
            TooltipBox(
                tooltip = { Tooltip { Text(text = reason) } },
                state = rememberTooltipState(),
            ) {
                TriStateToggle(
                    state = TriToggleState.ENABLED,
                    onStateChange = {},
                    enabled = false,
                )
            }
        } else {
            TriStateToggle(
                state = state.signatureTimestampOverride,
                onStateChange = { value -> if (!readOnly) onFieldChange { it.copy(signatureTimestampOverride = value) } },
                enabled = !readOnly,
            )
        }
    }

    Spacer(modifier = Modifier.height(8.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = stringResource(Res.string.label_archival_timestamp), style = LumoTheme.typography.body2)
            InfoTooltip(text = stringResource(Res.string.label_produces_b_lta))
        }
        TriStateToggle(
            state = state.archivalTimestampOverride,
            onStateChange = { value ->
                if (!readOnly) onFieldChange {
                    if (value == TriToggleState.ENABLED) {
                        it.copy(
                            archivalTimestampOverride = value,
                            signatureTimestampOverride = TriToggleState.ENABLED,
                        )
                    } else {
                        it.copy(archivalTimestampOverride = value)
                    }
                }
            },
            enabled = !readOnly,
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = stringResource(Res.string.profileedit_allow_expired_cert), style = LumoTheme.typography.body2)
            InfoTooltip(text = stringResource(Res.string.profileedit_allow_expired_cert_tooltip))
        }
        TriStateToggle(
            state = state.allowExpiredCertificateOverride,
            onStateChange = { value -> if (!readOnly) onFieldChange { it.copy(allowExpiredCertificateOverride = value) } },
            enabled = !readOnly,
        )
    }
}

/**
 * Timestamp server toggle switch and configuration fields.
 */
@Composable
private fun TimestampSection(
    state: ProfileEditState,
    onFieldChange: ((ProfileEditState) -> ProfileEditState) -> Unit,
    readOnly: Boolean,
    globalDisabledHashAlgorithms: Set<HashAlgorithm>,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = stringResource(Res.string.profileedit_timestamp_server_label), style = LumoTheme.typography.label1)
        Switch(
            checked = state.timestampEnabled,
            onCheckedChange = { value -> onFieldChange { it.copy(timestampEnabled = value) } },
            enabled = !readOnly,
        )
    }

    if (state.timestampEnabled) {
        Spacer(modifier = Modifier.height(8.dp))

        UnderlinedTextField(
            value = state.timestampUrl,
            onValueChange = { value -> onFieldChange { it.copy(timestampUrl = value) } },
            label = { Text(text = stringResource(Res.string.label_url)) },
            placeholder = { Text(text = "https://tsa.example.com/tsr") },
            singleLine = true,
            enabled = !readOnly,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(8.dp))

        UnderlinedTextField(
            value = state.timestampUsername,
            onValueChange = { value -> onFieldChange { it.copy(timestampUsername = value) } },
            label = { Text(text = stringResource(Res.string.label_username)) },
            placeholder = { Text(text = stringResource(Res.string.label_optional)) },
            singleLine = true,
            enabled = !readOnly,
            modifier = Modifier.fillMaxWidth(),
        )

        TimestampPasswordInClearWarning(url = state.timestampUrl, username = state.timestampUsername)

        Spacer(modifier = Modifier.height(8.dp))

        PasswordField(
            value = state.timestampPassword,
            onValueChange = { value -> onFieldChange { it.copy(timestampPassword = value) } },
            keepsStoredPassword = state.keepsStoredPassword,
            leavesStoredPasswordBehind = state.leavesStoredPasswordBehind,
            readOnly = readOnly,
        )

        Spacer(modifier = Modifier.height(8.dp))

        UnderlinedTextField(
            value = state.timestampTimeout,
            onValueChange = { value ->
                if (value.all { c -> c.isDigit() }) {
                    onFieldChange { it.copy(timestampTimeout = value) }
                }
            },
            label = { Text(text = stringResource(Res.string.label_timeout_ms)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            enabled = !readOnly,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(8.dp))

        DropdownSelector(
            selected = state.timestampHashAlgorithm,
            options = HashAlgorithm.entries.toList(),
            onSelect = { value ->
                onFieldChange { it.copy(timestampHashAlgorithm = value ?: TimestampServerConfig.DEFAULT_HASH_ALGORITHM) }
            },
            label = { Text(text = stringResource(Res.string.label_timestamp_hash_algorithm)) },
            showNullOption = false,
            disabledOptions = globalDisabledHashAlgorithms,
            itemLabel = { it.name },
            enabled = !readOnly,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * Chip-based toggles for disabling specific hash and encryption algorithms.
 *
 * Algorithms already disabled at the global level are shown as selected and
 * non-interactive (greyed-out) because they cannot be re-enabled from a profile.
 *
 * When [readOnly] (web view-only) the chips keep their normal — not greyed — appearance and
 * only their toggle is suppressed, so a profile's own disabled algorithms stay visually distinct
 * from the globally-disabled (greyed) ones.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DisabledAlgorithmsSection(
    state: ProfileEditState,
    onFieldChange: ((ProfileEditState) -> ProfileEditState) -> Unit,
    readOnly: Boolean,
    globalDisabledHashAlgorithms: Set<HashAlgorithm>,
    globalDisabledEncryptionAlgorithms: Set<EncryptionAlgorithm>,
) {
    Text(text = stringResource(Res.string.label_disabled_hash_algorithms), style = LumoTheme.typography.label1)
    Spacer(modifier = Modifier.height(4.dp))

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        HashAlgorithm.entries.forEach { algo ->
            val globallyDisabled = algo in globalDisabledHashAlgorithms
            val disabled = globallyDisabled || algo in state.disabledHashAlgorithms
            Chip(
                label = { Text(text = algo.name, style = LumoTheme.typography.body2) },
                selected = disabled,
                enabled = !globallyDisabled,
                onClick = {
                    if (!readOnly) onFieldChange {
                        val updated = if (disabled) {
                            it.disabledHashAlgorithms - algo
                        } else {
                            it.disabledHashAlgorithms + algo
                        }
                        it.copy(disabledHashAlgorithms = updated)
                    }
                },
            )
        }
    }

    Spacer(modifier = Modifier.height(12.dp))

    Text(text = stringResource(Res.string.label_disabled_encryption_algorithms), style = LumoTheme.typography.label1)
    Spacer(modifier = Modifier.height(4.dp))

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        EncryptionAlgorithm.entries.forEach { algo ->
            val globallyDisabled = algo in globalDisabledEncryptionAlgorithms
            val disabled = globallyDisabled || algo in state.disabledEncryptionAlgorithms
            Chip(
                label = { Text(text = algo.name, style = LumoTheme.typography.body2) },
                selected = disabled,
                enabled = !globallyDisabled,
                onClick = {
                    if (!readOnly) onFieldChange {
                        val updated = if (disabled) {
                            it.disabledEncryptionAlgorithms - algo
                        } else {
                            it.disabledEncryptionAlgorithms + algo
                        }
                        it.copy(disabledEncryptionAlgorithms = updated)
                    }
                },
            )
        }
    }
}

/**
 * Password text field with a trailing visibility toggle icon.
 *
 * When [keepsStoredPassword] is true and the field is empty, a dot placeholder indicates
 * that a password is already stored in the OS credential store. Entering a new
 * value will replace the stored password on save. When [leavesStoredPasswordBehind]
 * is true and the field is empty, a hint says the stored password is for another server.
 *
 * @param value The current password; only the text field reads its text.
 * @param onValueChange Called with the new password when its text changes.
 * @param keepsStoredPassword Whether a save without a new password keeps using the stored one.
 * @param leavesStoredPasswordBehind Whether the stored password is for another server than the
 *   one the form names, so a save without a new password sends none.
 * @param readOnly Whether the field only shows its value.
 */
@Composable
private fun PasswordField(
    value: Sensitive<String>,
    onValueChange: (Sensitive<String>) -> Unit,
    keepsStoredPassword: Boolean,
    leavesStoredPasswordBehind: Boolean,
    readOnly: Boolean,
) {
    var visible by remember { mutableStateOf(false) }

    UnderlinedTextField(
        value = value.value,
        onValueChange = { onValueChange(it.sensitive()) },
        label = { Text(text = stringResource(Res.string.label_password)) },
        placeholder = {
            Text(
                text = if (keepsStoredPassword) "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022"
                else stringResource(Res.string.label_optional),
            )
        },
        supportingText = when {
            value.value.isNotEmpty() -> null
            keepsStoredPassword -> {
                { Text(text = stringResource(Res.string.hint_password_stored)) }
            }
            leavesStoredPasswordBehind -> {
                { Text(text = stringResource(Res.string.hint_password_stored_for_other_server)) }
            }
            else -> null
        },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        enabled = !readOnly,
        modifier = Modifier.fillMaxWidth(),
        trailingIcon = {
            IconButton(
                variant = IconButtonVariant.Ghost,
                onClick = { visible = !visible },
            ) {
                Icon(
                    painter = painterResource(
                        if (visible) Res.drawable.icon_eye_off else Res.drawable.icon_eye
                    ),
                    contentDescription = if (visible) stringResource(Res.string.action_hide_password) else stringResource(Res.string.action_show_password),
                    modifier = Modifier.size(18.dp),
                )
            }
        },
    )
}

/**
 * Clickable header row for a collapsible section in the profile edit form.
 *
 * Renders a chevron indicator that rotates between pointing right (collapsed)
 * and pointing down (expanded), followed by the section title and an item count badge.
 *
 * @param title Section heading text.
 * @param count Number of items currently in the section, or `null` when it is not known, which leaves
 *   the badge out.
 * @param expanded Whether the section content is currently visible.
 * @param onToggle Callback invoked when the header is clicked.
 */
@Composable
private fun CollapsibleSectionHeader(
    title: String,
    count: Int?,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val chevronRotation = if (expanded) 0f else -90f

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onToggle)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            painter = painterResource(Res.drawable.icon_chevron_down),
            contentDescription = if (expanded) stringResource(Res.string.action_collapse) else stringResource(Res.string.action_expand),
            modifier = Modifier
                .size(14.dp)
                .graphicsLayer(rotationZ = chevronRotation),
            tint = LumoTheme.colors.textSecondary,
        )
        Text(text = title, style = LumoTheme.typography.label1)
        count?.let {
            Text(
                text = "($it)",
                style = LumoTheme.typography.body2,
                color = LumoTheme.colors.textSecondary,
            )
        }
    }
}

/**
 * Horizontal divider with standard vertical spacing for form sections.
 */
@Composable
private fun SectionDivider() {
    Spacer(modifier = Modifier.height(12.dp))
    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    Spacer(modifier = Modifier.height(4.dp))
}
