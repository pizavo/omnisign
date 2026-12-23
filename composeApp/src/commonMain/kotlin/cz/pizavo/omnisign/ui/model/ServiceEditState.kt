package cz.pizavo.omnisign.ui.model

import kotlin.uuid.Uuid

/**
 * Editable state for a single trust service within a [TspEditState].
 *
 * @property name Human-readable name of the service.
 * @property typeIdentifier ETSI service type identifier URI.
 * @property status ETSI service status URI.
 * @property certificatePath Path to the PEM or DER certificate file.
 * @property id Tells this service's row from the others while the form is open, so that the row keeps
 *   what it shows when another one is removed. It is no part of the trusted list.
 */
data class ServiceEditState(
	val name: String = "",
	val typeIdentifier: String = "",
	val status: String = "",
	val certificatePath: String = "",
	val id: Uuid = Uuid.random(),
)
