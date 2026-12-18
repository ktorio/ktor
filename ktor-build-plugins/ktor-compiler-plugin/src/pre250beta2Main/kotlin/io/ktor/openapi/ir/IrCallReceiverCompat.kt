/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.openapi.ir

import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrLocalDelegatedPropertyReference

internal actual fun IrCall.receiverExpression(receiver: IrValueParameter): IrExpression? = when (receiver.kind) {
    IrParameterKind.DispatchReceiver -> dispatchReceiver
    IrParameterKind.ExtensionReceiver -> arguments.getOrNull(receiver.indexInParameters)
    else -> null
}
