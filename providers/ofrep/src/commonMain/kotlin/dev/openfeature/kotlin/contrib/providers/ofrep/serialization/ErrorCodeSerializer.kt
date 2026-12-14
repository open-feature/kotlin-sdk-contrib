package dev.openfeature.kotlin.contrib.providers.ofrep.serialization

import dev.openfeature.kotlin.sdk.exceptions.ErrorCode
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

// an error code this SDK doesn't know is still an error, not an unreadable response
internal object ErrorCodeSerializer : KSerializer<ErrorCode> {
    override val descriptor = PrimitiveSerialDescriptor("ErrorCode", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): ErrorCode =
        decoder.decodeString().let { code -> ErrorCode.entries.firstOrNull { it.name == code } ?: ErrorCode.GENERAL }

    override fun serialize(
        encoder: Encoder,
        value: ErrorCode,
    ) = encoder.encodeString(value.name)
}
