package app.mobile.json

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A field of a request body that may be null (UL-879). `scripts/gen-mobile.mjs` gives this type to every
 * such field of the generated client, because the app's JSON leaves out a property that is null
 * (`explicitNulls = false`), and for the API null and absent are different requests:
 *
 * - an optional field is `Nullable<T>?`: null leaves it out (nothing changes), `Nullable(null)` sends
 *   null (the field is cleared), `Nullable(x)` sends the value;
 * - a required field is `Nullable<T>`: it is always sent.
 *
 * Requests are only sent. Reading one back takes a null in an optional field for an absent one.
 */
@Serializable(with = NullableSerializer::class)
data class Nullable<out T : Any>(val value: T?)

/** Writes the value itself, or null: the wrapper is not in the JSON. */
class NullableSerializer<T : Any>(private val inner: KSerializer<T>) : KSerializer<Nullable<T>> {
    override val descriptor: SerialDescriptor = inner.descriptor

    @OptIn(ExperimentalSerializationApi::class)
    override fun serialize(encoder: Encoder, value: Nullable<T>) {
        val content = value.value
        if (content == null) encoder.encodeNull() else encoder.encodeSerializableValue(inner, content)
    }

    @OptIn(ExperimentalSerializationApi::class)
    override fun deserialize(decoder: Decoder): Nullable<T> =
        Nullable(if (decoder.decodeNotNullMark()) decoder.decodeSerializableValue(inner) else decoder.decodeNull())
}
