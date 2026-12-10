package io.github.ikramarshad.nearbynest.core.protocol

/** Constants shared with docs/PROTOCOL.md. Changing any of these is a protocol change. */
object Protocol {
    const val VERSION = 1
    const val MIN_VERSION = 1

    const val SERVICE_TYPE = "_nearbynest._tcp"
    const val DEFAULT_TCP_PORT = 47800
    const val BEACON_PORT = 47801

    const val FRAME_CONTROL: Byte = 0x01
    const val FRAME_DATA: Byte = 0x02

    /** Largest JSON payload accepted in a control frame. */
    const val MAX_CONTROL_BYTES = 1 shl 20
    /** Largest number of file bytes in one data frame. */
    const val MAX_DATA_BYTES = 1 shl 20
    /** fileIndex (uint32) + offset (uint64). */
    const val DATA_HEADER_BYTES = 12

    /** Files are verified in blocks of this size. */
    const val BLOCK_SIZE = 4 shl 20
    /** Each block is sent as frames of this size. */
    const val FRAME_CHUNK = 1 shl 20

    const val MAX_LANES = 4
    /** Below this total size a transfer uses a single lane. */
    const val MULTI_LANE_THRESHOLD = 16L shl 20

    const val MAX_ITEMS = 10_000
    const val MAX_TEXT_BYTES = 64 * 1024

    const val PIN_TTL_MS = 120_000L
    const val PIN_MAX_FAILURES = 3

    const val PING_INTERVAL_MS = 15_000L
    const val IDLE_TIMEOUT_MS = 45_000
    const val BLOCK_MAX_RETRIES = 3

    /** SRP identity string; the PIN is the password. */
    const val SRP_IDENTITY = "nearbynest"
    const val PAIR_CONFIRM_LABEL = "NN-PAIR-v1"
}

/** Error codes for the `error` message. */
object ErrorCodes {
    const val NOT_PAIRED = "not_paired"
    const val INCOMPATIBLE_VERSION = "incompatible_version"
    const val IDENTITY_CHANGED = "identity_changed"
    const val DISK_FULL = "disk_full"
    const val PERMISSION_DENIED = "permission_denied"
    const val BAD_FRAME = "bad_frame"
    const val INTERNAL = "internal"
}

class ProtocolException(val code: String, message: String) : Exception(message)
