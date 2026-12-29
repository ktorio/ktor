/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.compression

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.util.*
import io.ktor.utils.io.*

/**
 * A configuration for the [Compression] plugin.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionOptions)
 */
public data class CompressionOptions(
    /**
     * Provides access to a map of encoders.
     */
    val encoders: Map<String, CompressionEncoderConfig> = emptyMap(),
    /**
     * Conditions for all encoders.
     */
    val conditions: List<ApplicationCall.(OutgoingContent) -> Boolean> = emptyList()
)

/**
 * An encoder configuration for the [Compression] plugin.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionEncoderConfig)
 */
public data class CompressionEncoderConfig(
    /**
     * An encoder implementation.
     */
    val encoder: ContentEncoder,
    /**
     * Conditions for an encoder.
     */
    val conditions: List<ApplicationCall.(OutgoingContent) -> Boolean>,
    /**
     * A priority of an encoder.
     */
    val priority: Double,
)

/**
 * A configuration for the [Compression] plugin.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionConfig)
 */
@KtorDsl
public class CompressionConfig : ConditionsHolderBuilder {

    public enum class Mode(internal val request: Boolean, internal val response: Boolean) {
        CompressResponse(false, true),
        DecompressRequest(true, false),
        All(true, true),
    }

    /**
     * Specifies if the plugin should compress response, decompress request, or both.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionConfig.mode)
     */
    public var mode: Mode = Mode.All

    /**
     * The maximum number of chained content encodings that will be decoded automatically.
     *
     * Requests whose `Content-Encoding` header lists more than this number of codecs will be
     * rejected with a [ContentEncodingChainTooLongException]. This protects against
     * "decompression bomb" attacks where a small request chains many encodings to expand into
     * a huge payload.
     *
     * Set to a non-positive value to disable the chain length check. Defaults to
     * [DEFAULT_MAX_ENCODING_CHAIN_LENGTH].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionConfig.maxEncodingChainLength)
     */
    public var maxEncodingChainLength: Int = DEFAULT_MAX_ENCODING_CHAIN_LENGTH

    /**
     * The maximum size (in bytes) of the decoded request body.
     *
     * If decompression produces more than this number of bytes, a
     * [PayloadTooLargeException] is thrown and the decoded channel is cancelled. This protects
     * against "decompression bomb" attacks where a small compressed body decompresses to a huge
     * payload.
     *
     * Set to a non-positive value to disable the size cap. Defaults to
     * [DEFAULT_MAX_DECODED_CONTENT_LENGTH] (disabled).
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionConfig.maxDecodedContentLength)
     */
    public var maxDecodedContentLength: Long = DEFAULT_MAX_DECODED_CONTENT_LENGTH

    /**
     * Provides access to a map of encoders.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionConfig.encoders)
     */
    public val encoders: MutableMap<String, CompressionEncoderBuilder> = hashMapOf()

    override val conditions: MutableList<ApplicationCall.(OutgoingContent) -> Boolean> = arrayListOf()

    /**
     * Appends an [encoder] with the [block] configuration.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionConfig.encoder)
     */
    @OptIn(InternalAPI::class)
    public fun encoder(
        encoder: ContentEncoder,
        block: CompressionEncoderBuilder.() -> Unit = {}
    ) {
        if (encoder.name in encoders) {
            throw IllegalArgumentException("Encoder ${encoder.name} is already registered")
        }

        encoders[encoder.name] = CompressionEncoderBuilder(encoder).apply(block)
    }

    /**
     * Appends the default configuration with the `gzip`, `deflate`, and `identity` encoders.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionConfig.default)
     */
    public fun default() {
        gzip()
        deflate()
        identity()
    }

    /**
     * Builds [CompressionOptions].
     */
    internal fun buildOptions(): CompressionOptions = CompressionOptions(
        encoders = encoders.mapValues { (_, builder) ->
            if (conditions.none() && builder.conditions.none()) {
                builder.defaultConditions()
            }

            builder.buildConfig()
        },
        conditions = conditions.toList()
    )
}

/**
 * A builder for conditions.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.ConditionsHolderBuilder)
 */
public interface ConditionsHolderBuilder {
    /**
     * Preconditions applied to every response object to check if it should be compressed.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.ConditionsHolderBuilder.conditions)
     */
    public val conditions: MutableList<ApplicationCall.(OutgoingContent) -> Boolean>
}

/**
 * A builder for compression encoder configuration.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionEncoderBuilder)
 *
 * @property encoder instance
 */
public class CompressionEncoderBuilder @InternalAPI constructor(
    public val encoder: ContentEncoder
) : ConditionsHolderBuilder {

    /**
     * A list of conditions for this encoder
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionEncoderBuilder.conditions)
     */
    override val conditions: ArrayList<ApplicationCall.(OutgoingContent) -> Boolean> = arrayListOf()

    /**
     * A priority for this encoder.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.CompressionEncoderBuilder.priority)
     */
    public var priority: Double = 1.0

    internal fun buildConfig(): CompressionEncoderConfig {
        return CompressionEncoderConfig(encoder, conditions.toList(), priority)
    }
}

/**
 * Appends the `gzip` encoder with the [block] configuration. Uses compression level 1 by default.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.gzip)
 */
public fun CompressionConfig.gzip(block: CompressionEncoderBuilder.() -> Unit = {}) {
    encoder(GZipEncoder, block)
}

/**
 * Appends the `gzip` encoder with the specified compression [level] and [block] configuration.
 *
 * Valid compression levels are from 0 (no compression) through 9 (best compression).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.gzip)
 *
 * @param level compression level from 0 (no compression) through 9 (best compression)
 * @param block additional configuration for this encoder
 * @return `Unit`
 */
public fun CompressionConfig.gzip(level: Int, block: CompressionEncoderBuilder.() -> Unit = {}) {
    encoder(LevelledContentEncoder("gzip", GZip(level)), block)
}

/**
 * Appends the `deflate` encoder with the [block] configuration, the 0.9 priority, and compression level 1 by default.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.deflate)
 */
public fun CompressionConfig.deflate(block: CompressionEncoderBuilder.() -> Unit = {}) {
    encoder(DeflateEncoder) {
        priority = 0.9
        block()
    }
}

/**
 * Appends the `deflate` encoder with the specified compression [level] and the 0.9 priority.
 *
 * Valid compression levels are from 0 (no compression) through 9 (best compression).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.deflate)
 *
 * @param level compression level from 0 (no compression) through 9 (best compression)
 * @param block additional configuration for this encoder
 * @return `Unit`
 */
public fun CompressionConfig.deflate(level: Int, block: CompressionEncoderBuilder.() -> Unit = {}) {
    encoder(LevelledContentEncoder("deflate", Deflate(level))) {
        priority = 0.9
        block()
    }
}

private class LevelledContentEncoder(
    override val name: String,
    encoder: Encoder
) : ContentEncoder, Encoder by encoder

/**
 * Appends the `identity` encoder with the [block] configuration.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.identity)
 */
public fun CompressionConfig.identity(block: CompressionEncoderBuilder.() -> Unit = {}) {
    encoder(IdentityEncoder, block)
}

/**
 * Appends a custom condition to the encoder or the [Compression] configuration.
 * A predicate returns `true` when a response need to be compressed.
 * If at least one condition is not met, a response isn't compressed.
 *
 * Note that adding a single condition removes the default configuration.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.condition)
 */
public fun ConditionsHolderBuilder.condition(predicate: ApplicationCall.(OutgoingContent) -> Boolean) {
    conditions.add(predicate)
}

/**
 * Appends a minimum size condition to the encoder or the [Compression] configuration.
 *
 * Note that adding a single minimum size condition removes the default configuration.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.minimumSize)
 */
public fun ConditionsHolderBuilder.minimumSize(minSize: Long) {
    condition { content -> content.contentLength?.let { it >= minSize } ?: true }
}

/**
 * Appends a content type condition to the encoder or the [Compression] configuration.
 *
 * Note that adding a single condition removes the default configuration.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.matchContentType)
 */
public fun ConditionsHolderBuilder.matchContentType(vararg mimeTypes: ContentType) {
    condition { content ->
        val contentType = content.contentType ?: return@condition false
        mimeTypes.any { contentType.match(it) }
    }
}

/**
 * Appends a content type exclusion condition to the encoder or the [Compression] configuration.
 *
 * Note that adding a single match condition removes the default configuration.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.compression.excludeContentType)
 */
public fun ConditionsHolderBuilder.excludeContentType(vararg mimeTypes: ContentType) {
    condition { content ->
        val contentType =
            content.contentType ?: response.headers[HttpHeaders.ContentType]?.let { ContentType.parse(it) }
                ?: return@condition true

        mimeTypes.none { excludePattern -> contentType.match(excludePattern) }
    }
}

/**
 * Configures default compression options.
 */
private fun ConditionsHolderBuilder.defaultConditions() {
    excludeContentType(
        ContentType.Video.Any,
        ContentType.Image.JPEG,
        ContentType.Image.PNG,
        ContentType.Audio.Any,
        ContentType.MultiPart.Any,
        ContentType.Text.EventStream
    )

    minimumSize(DEFAULT_MINIMAL_COMPRESSION_SIZE)
}
