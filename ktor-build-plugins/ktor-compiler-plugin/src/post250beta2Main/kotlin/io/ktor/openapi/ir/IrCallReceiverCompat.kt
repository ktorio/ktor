/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.openapi.ir

import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression

internal actual fun IrCall.receiverExpression(receiver: IrValueParameter): IrExpression? = when (receiver.kind) {
    IrParameterKind.DispatchReceiver -> dispatchReceiver

    IrParameterKind.ExtensionReceiver -> {
        val index = symbol.owner.parameters.indexOf(receiver)
        val argument = arguments.getOrNull(index)
        argument
    }

    else -> null
}
