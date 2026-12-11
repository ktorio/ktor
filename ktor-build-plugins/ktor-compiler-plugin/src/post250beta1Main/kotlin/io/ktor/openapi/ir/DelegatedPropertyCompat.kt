/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.openapi.ir

import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrRichPropertyReference

internal actual fun IrExpression.delegatedPropertyInfo(): DelegatedPropertyInfo? {
    val propertyReference = this as? IrRichPropertyReference ?: return null
    val getter = propertyReference.getterFunction
    val propertyName = getter.name.asString().removePrefix("<get-").removeSuffix(">")
    return DelegatedPropertyInfo(propertyName, getter.returnType)
}
