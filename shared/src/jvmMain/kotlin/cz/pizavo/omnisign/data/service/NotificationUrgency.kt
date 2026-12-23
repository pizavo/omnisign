package cz.pizavo.omnisign.data.service

/**
 * Maps to the urgency levels supported across all three platforms.
 */
enum class NotificationUrgency {
	/** Purely informational — may be shown silently or suppressed in Do-Not-Disturb. */
	LOW,
	
	/** Default importance. */
	NORMAL,
	
	/** Critical — bypasses Do-Not-Disturb on supported platforms. */
	CRITICAL,
}
