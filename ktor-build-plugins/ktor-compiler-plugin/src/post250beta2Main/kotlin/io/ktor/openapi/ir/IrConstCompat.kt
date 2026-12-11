/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.openapi.ir

import org.jetbrains.kotlin.DeprecatedForRemovalCompilerApi
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.util.toIrConst

@OptIn(ExperimentalCompilerApi::class, DeprecatedForRemovalCompilerApi::class)
context(context: CodeGenContext)
actual fun String.toConst(): IrConst = this@toConst.toIrConst(context.irBuiltIns.stringType)

@OptIn(ExperimentalCompilerApi::class, DeprecatedForRemovalCompilerApi::class)
context(context: CodeGenContext)
actual fun Int.toConst(): IrConst = this@toConst.toIrConst(context.irBuiltIns.intType)

@OptIn(ExperimentalCompilerApi::class, DeprecatedForRemovalCompilerApi::class)
context(context: CodeGenContext)
actual fun Boolean.toConst(): IrConst = this@toConst.toIrConst(context.irBuiltIns.booleanType)

@OptIn(ExperimentalCompilerApi::class, DeprecatedForRemovalCompilerApi::class)
context(context: CodeGenContext)
actual fun Double.toConst(): IrConst = this@toConst.toIrConst(context.irBuiltIns.doubleType)
