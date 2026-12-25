/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import net.shibboleth.shared.xml.ParserPool
import org.opensaml.core.xml.XMLObject
import org.opensaml.core.xml.XMLObjectBuilderFactory
import org.opensaml.core.xml.io.MarshallingException
import org.opensaml.core.xml.io.UnmarshallingException
import org.opensaml.saml.common.SAMLObject
import org.opensaml.saml.common.SAMLObjectBuilder
import org.w3c.dom.Element
import java.io.ByteArrayOutputStream
import java.io.StringWriter
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.xml.namespace.QName
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlin.io.encoding.Base64
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
internal fun generateSamlId(): String = "_" + Uuid.random()

internal fun XMLObject.marshalToString(): String {
    val marshallerFactory = LibSaml.marshallerFactory
    val marshaller = marshallerFactory.getMarshaller(this)
        ?: throw MarshallingException("No marshaller found for object: $elementQName")

    val element = marshaller.marshall(this)

    val transformerFactory = TransformerFactory.newInstance()
    val transformer = transformerFactory.newTransformer()
    val stringWriter = StringWriter()
    transformer.transform(DOMSource(element), StreamResult(stringWriter))
    return stringWriter.toString()
}

internal inline fun <reified T : XMLObject> Element.unmarshall(): T {
    val unmarshallerFactory = LibSaml.unmarshallerFactory
    val unmarshaller = unmarshallerFactory.getUnmarshaller(this)
        ?: throw UnmarshallingException("No unmarshaller found for the element")
    return unmarshaller.unmarshall(this) as? T
        ?: throw UnmarshallingException("The root element is not a ${T::class.simpleName}")
}

internal inline fun <reified T : XMLObject> ParserPool.parseXmlBytes(xml: ByteArray): T =
    parse(xml.inputStream()).documentElement.unmarshall()

internal fun String.encodeSamlMessage(deflate: Boolean): String {
    val bytes = toByteArray(Charsets.UTF_8)
    if (!deflate) {
        return Base64.encode(source = bytes)
    }
    val bytesOut = ByteArrayOutputStream()
    val deflater = Deflater(Deflater.DEFLATED, true)
    try {
        DeflaterOutputStream(bytesOut, deflater).use { it.write(bytes) }
    } finally {
        deflater.end()
    }
    return Base64.encode(source = bytesOut.toByteArray())
}

internal fun String.decodeSamlBase64OrNull(): ByteArray? = try {
    Base64.decode(source = filterNot { it.isWhitespace() })
} catch (_: IllegalArgumentException) {
    null
}

internal fun String.decodeSamlBase64(): ByteArray =
    decodeSamlBase64OrNull() ?: throw SamlValidationException("The SAML message is not valid Base64")

/**
 * Decodes a Base64 SAML message, which is also deflated when sent with the HTTP-Redirect binding.
 */
internal fun String.decodeSamlMessage(isDeflated: Boolean, maxInflatedSize: Int): String {
    val decodedBytes = decodeSamlBase64()
    if (!isDeflated) {
        return decodedBytes.toString(Charsets.UTF_8)
    }
    val inflater = Inflater(true)
    try {
        val inflaterInputStream = InflaterInputStream(decodedBytes.inputStream(), inflater)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = inflaterInputStream.read(buffer)
            if (read < 0) break
            if (out.size() + read > maxInflatedSize) {
                throw SamlValidationException("The SAML message is larger than $maxInflatedSize bytes when inflated")
            }
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8)
    } finally {
        inflater.end()
    }
}

@Suppress("UNCHECKED_CAST")
internal inline fun <O : SAMLObject> XMLObjectBuilderFactory.build(
    key: QName,
    crossinline configure: O.() -> Unit
): O {
    val builder = getBuilder(key) as SAMLObjectBuilder<O>
    return builder.buildObject().apply(configure)
}

@Suppress("UNCHECKED_CAST")
internal inline fun <O : XMLObject> XMLObjectBuilderFactory.buildXmlObject(
    key: QName,
    crossinline configure: O.() -> Unit
): O {
    val builder = getBuilder(key) as org.opensaml.core.xml.XMLObjectBuilder<O>
    return builder.buildObject(key).apply(configure)
}
