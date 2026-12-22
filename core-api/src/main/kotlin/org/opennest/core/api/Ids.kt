package org.opennest.core.api

/** `"<deviceId>:r<ingressSequence>"` (RFC-003 §3). */
@JvmInline value class RecordId(val value: String)

/** `"<kind>:<ref>"` (RFC-003 §6). */
@JvmInline value class EvidenceId(val value: String)

/** `"<deviceId>:s<n>"` (RFC-003 §7.1). */
@JvmInline value class SessionId(val value: String)

enum class SessionOrigin { EVIDENCE, STATE_LOSS }

/** `"<deviceId>:i<n>"` oppure `"phone:i<n>"` (RFC-004 §5). */
@JvmInline value class IncidentId(val value: String)
