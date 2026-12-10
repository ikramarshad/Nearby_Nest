package io.github.ikramarshad.nearbynest.core.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Every control message. The JSON field `type` selects the class. See docs/PROTOCOL.md. */
@Serializable
sealed class Message

@Serializable @SerialName("hello")
data class Hello(
    val protocol: Int,
    val minProtocol: Int,
    val id: String,
    val name: String,
    val deviceType: String,
    val appVersion: String,
) : Message()

@Serializable @SerialName("pair_request")
data class PairRequest(val name: String? = null) : Message()

@Serializable @SerialName("pair_challenge")
data class PairChallenge(val salt: String, val b: String) : Message()

@Serializable @SerialName("pair_proof")
data class PairProof(val a: String, val m1: String, val confirm: String) : Message()

@Serializable @SerialName("pair_verify")
data class PairVerify(val m2: String, val confirm: String) : Message()

@Serializable @SerialName("pair_result")
data class PairResult(val ok: Boolean, val reason: String? = null) : Message()

@Serializable @SerialName("unpair")
data class Unpair(val id: String? = null) : Message()

@Serializable
data class OfferItem(val index: Int, val path: String, val size: Long, val mtime: Long)

@Serializable @SerialName("offer")
data class Offer(
    val transferId: String,
    val kind: String,
    val items: List<OfferItem> = emptyList(),
    val totalSize: Long = 0,
    val totalCount: Int = 0,
    val text: String? = null,
    val blockSize: Int = Protocol.BLOCK_SIZE,
) : Message() {
    companion object {
        const val KIND_FILES = "files"
        const val KIND_TEXT = "text"
    }
}

/** Blocks a receiver already holds and has verified, with their SHA-256 (hex). */
@Serializable
data class HaveBlock(val block: Int, val sha256: String)

@Serializable
data class FileBlocks(
    val index: Int,
    /** Missing blocks as [start, endExclusive] ranges. */
    val missing: List<List<Int>> = emptyList(),
    val have: List<HaveBlock> = emptyList(),
    /** True if the receiver already holds the finished file (resume only). */
    val done: Boolean = false,
)

@Serializable @SerialName("accept")
data class Accept(
    val transferId: String,
    val laneToken: String,
    val lanes: Int,
    val files: List<FileBlocks> = emptyList(),
) : Message()

@Serializable @SerialName("decline")
data class Decline(val transferId: String, val reason: String) : Message() {
    companion object {
        const val USER = "user"
        const val BUSY = "busy"
        const val DISK_FULL = "disk_full"
        const val UNKNOWN_TRANSFER = "unknown_transfer"
        const val TOO_LARGE = "too_large"
    }
}

@Serializable @SerialName("resume")
data class Resume(val transferId: String) : Message()

@Serializable @SerialName("join")
data class Join(val transferId: String, val laneToken: String) : Message()

@Serializable @SerialName("block_end")
data class BlockEnd(val index: Int, val block: Int, val sha256: String) : Message()

@Serializable @SerialName("block_nack")
data class BlockNack(val index: Int, val block: Int) : Message()

@Serializable @SerialName("file_end")
data class FileEnd(val index: Int, val size: Long, val fileHash: String) : Message()

@Serializable @SerialName("file_ack")
data class FileAck(val index: Int, val ok: Boolean, val reason: String? = null) : Message()

@Serializable @SerialName("transfer_done")
data class TransferDone(val transferId: String) : Message()

@Serializable @SerialName("cancel")
data class Cancel(val transferId: String, val reason: String) : Message()

@Serializable @SerialName("ping")
data class Ping(val t: Long? = null) : Message()

@Serializable @SerialName("pong")
data class Pong(val t: Long? = null) : Message()

@Serializable @SerialName("error")
data class ErrorMessage(
    val code: String,
    val message: String = "",
    val supported: List<Int>? = null,
) : Message()

object MessageCodec {
    val json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(m: Message): String = json.encodeToString(Message.serializer(), m)

    fun decode(s: String): Message = try {
        json.decodeFromString(Message.serializer(), s)
    } catch (e: Exception) {
        throw ProtocolException(ErrorCodes.BAD_FRAME, "bad control message: ${e.message}")
    }
}

fun FrameWriter.send(m: Message) = writeControl(MessageCodec.encode(m))
