/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.openapi.ir

import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrLocalDelegatedPropertyReference

internal actual fun IrExpression.delegatedPropertyInfo(): DelegatedPropertyInfo? {
    val propertyReference = this as? IrLocalDelegatedPropertyReference ?: return null
    val property = propertyReference.symbol.owner
    return DelegatedPropertyInfo(property.name.asString(), property.getter?.returnType ?: property.type)
}
