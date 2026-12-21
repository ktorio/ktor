/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

import ktorbuild.targets.configureFlakyTests

// Opt-in: apply alongside a module's usual `ktorbuild.project.*` plugin when its tests use
// `io.ktor.test.Flaky`. See `configureFlakyTests()` for what this wires up.
configureFlakyTests()
