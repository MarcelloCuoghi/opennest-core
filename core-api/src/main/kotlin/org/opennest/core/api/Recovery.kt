package org.opennest.core.api

enum class TerminationCause {
    USER_REQUESTED, CRASH, ANR, LOW_MEMORY, SYSTEM_KILLED,
    PERMISSION_CHANGE, DEVICE_REBOOT, APP_UPDATED, UNKNOWN,
}

/** Fornito dal runtime con la causa della terminazione precedente, se nota (RFC-007 §3). */
data class RecoveryGap(val cause: TerminationCause, val detail: String?)
