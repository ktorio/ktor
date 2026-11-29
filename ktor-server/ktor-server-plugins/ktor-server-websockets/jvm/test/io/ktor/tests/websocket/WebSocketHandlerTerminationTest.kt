/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.websocket

import io.ktor.client.*
import io.ktor.client.plugins.websocket.*
import io.ktor.server.application.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.server.websocket.*
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * Tests for KTOR-6686: a server WebSocket handler must not outlive its connection.
 *
 * Once the peer closed the connection, a handler that never reads [incoming] and never sends
 * frames (e.g. it collects a shared flow waiting for data changes to push) used to keep running
 * forever: neither its `catch` nor its `finally` block were executed.
 */
class WebSocketHandlerTerminationTest {

    private fun ApplicationTestBuilder.createWebSocketsClient(): HttpClient = createClient {
        install(ClientWebSockets)
    }

    @Test
    fun testHandlerIsCancelledAfterClientClosesConnection() = testApplication {
        val handlerResult = CompletableDeferred<String>()

        install(WebSockets)

        routing {
            webSocket("/ws") {
                try {
                    // Mimic the ticket scenario: the handler neither reads incoming nor sends frames,
                    // it just waits for data to appear (e.g. collecting a MutableSharedFlow).
                    while (true) {
                        delay(100)
                    }
                } catch (cause: CancellationException) {
                    handlerResult.complete("cancelled")
                    throw cause
                } catch (cause: Throwable) {
                    handlerResult.complete("failed:${cause::class.simpleName}")
                    throw cause
                } finally {
                    handlerResult.complete("finally")
                }
            }
        }

        createWebSocketsClient().webSocket("/ws") {
            close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
        }

        val result = withTimeout(10.seconds) { handlerResult.await() }
        assertEquals(
            "cancelled",
            result,
            "The server handler must be cancelled once the client closed the connection"
        )
    }

    @Test
    fun testHandlerReadingIncomingUntilCloseCompletesNormally() = testApplication {
        val handlerResult = CompletableDeferred<String>()
        val received = mutableListOf<String>()

        install(WebSockets)

        routing {
            webSocket("/ws") {
                try {
                    // The canonical pattern: consume frames until the peer closes the session
                    for (frame in incoming) {
                        if (frame is Frame.Text) received.add(frame.readText())
                    }
                    handlerResult.complete("completed")
                } catch (cause: CancellationException) {
                    handlerResult.complete("cancelled")
                    throw cause
                } finally {
                    handlerResult.complete("finally")
                }
            }
        }

        createWebSocketsClient().webSocket("/ws") {
            send(Frame.Text("one"))
            send(Frame.Text("two"))
            close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
        }

        val result = withTimeout(10.seconds) { handlerResult.await() }
        assertEquals(listOf("one", "two"), received)
        assertEquals("completed", result)
    }

    @Test
    fun testSlowlyConsumedBufferedFramesAreNotAbandonedWhenClientCloses() = testApplication {
        val handlerResult = CompletableDeferred<String>()
        val processed = ConcurrentLinkedQueue<String>()

        install(WebSockets)

        routing {
            webSocket("/ws") {
                try {
                    // The handler is an active consumer of incoming, but each frame takes longer
                    // to process than the grace period: the frames buffered by the session must
                    // all be processed before the closed channel ends the loop on its own.
                    for (frame in incoming) {
                        if (frame is Frame.Text) {
                            processed.add(frame.readText())
                            delay(200.milliseconds)
                        }
                    }
                    handlerResult.complete("completed")
                } catch (cause: CancellationException) {
                    handlerResult.complete("cancelled")
                    throw cause
                } finally {
                    handlerResult.complete("finally")
                }
            }
        }

        createWebSocketsClient().webSocket("/ws") {
            repeat(8) { index -> send(Frame.Text("m$index")) }
            close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
        }

        val result = withTimeout(15.seconds) { handlerResult.await() }
        assertEquals(
            "completed",
            result,
            "An active consumer of incoming must not be cancelled while it drains buffered frames"
        )
        assertEquals(
            (0 until 8).map { "m$it" },
            processed.toList(),
            "Every frame received before the close must be processed"
        )
    }

    @Test
    fun testSelectBasedConsumerDrainingBufferedFramesIsNotCancelledWhenClientCloses() = testApplication {
        val handlerResult = CompletableDeferred<String>()
        val processed = ConcurrentLinkedQueue<String>()

        install(WebSockets)

        routing {
            webSocket("/ws") {
                try {
                    // The same active consumer as above, but it consumes the frames through the
                    // select clauses of `incoming`, which bypass the receive and iterator entry
                    // points of the tracking channel. The clauses must count as consumption as
                    // well: the frames buffered by the session must all be processed before the
                    // closed channel ends the loop on its own.
                    val first = select { incoming.onReceive { it } }
                    if (first is Frame.Text) {
                        processed.add(first.readText())
                        delay(200.milliseconds)
                    }
                    while (true) {
                        val result = select { incoming.onReceiveCatching { it } }
                        val frame = result.getOrNull() ?: break
                        if (frame is Frame.Text) {
                            processed.add(frame.readText())
                            delay(200.milliseconds)
                        }
                    }
                    handlerResult.complete("completed")
                } catch (cause: CancellationException) {
                    handlerResult.complete("cancelled")
                    throw cause
                } finally {
                    handlerResult.complete("finally")
                }
            }
        }

        createWebSocketsClient().webSocket("/ws") {
            repeat(8) { index -> send(Frame.Text("m$index")) }
            close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
        }

        val result = withTimeout(15.seconds) { handlerResult.await() }
        assertEquals(
            "completed",
            result,
            "A select-based consumer of incoming must not be cancelled while it drains buffered frames"
        )
        assertEquals(
            (0 until 8).map { "m$it" },
            processed.toList(),
            "Every frame received through the select clauses must be processed"
        )
    }

    @Test
    fun testHandlerObservingCleanClosureIsNotCancelledDuringSlowCleanup() = testApplication {
        val handlerResult = CompletableDeferred<String>()

        install(WebSockets)

        routing {
            webSocket("/ws") {
                try {
                    // The client closes without sending any data frame, so the loop observes the
                    // closed channel (`hasNext() == false`) and exits normally without ever
                    // consuming a frame. Observing the closure still means the handler noticed
                    // the session end and is finishing on its own, so the post-loop cleanup that
                    // takes longer than the grace period must not be cancelled midway.
                    for (frame in incoming) {
                        // The client sends no frames - the loop only observes the closure.
                    }
                    delay(1500.milliseconds)
                    handlerResult.complete("completed")
                } catch (cause: CancellationException) {
                    handlerResult.complete("cancelled")
                    throw cause
                } finally {
                    handlerResult.complete("finally")
                }
            }
        }

        createWebSocketsClient().webSocket("/ws") {
            close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
        }

        val result = withTimeout(15.seconds) { handlerResult.await() }
        assertEquals(
            "completed",
            result,
            "A handler that observed the clean closure of incoming must finish its cleanup"
        )
    }

    @Test
    fun testHandlerInitiatedCloseStillWorks() = testApplication {
        val handlerResult = CompletableDeferred<String>()
        var closeReasonFromClient: CloseReason? = null

        install(WebSockets)

        routing {
            webSocket("/ws") {
                try {
                    val frame = incoming.receive() as? Frame.Text ?: error("Expected a text frame")
                    send(Frame.Text(frame.readText().uppercase()))
                    close(CloseReason(CloseReason.Codes.NORMAL, "server done"))
                    handlerResult.complete("completed")
                } catch (cause: CancellationException) {
                    handlerResult.complete("cancelled")
                    throw cause
                } finally {
                    handlerResult.complete("finally")
                }
            }
        }

        createWebSocketsClient().webSocket("/ws") {
            send(Frame.Text("hello"))
            for (frame in incoming) {
                if (frame is Frame.Text) assertEquals("HELLO", frame.readText())
            }
            closeReasonFromClient = closeReason.await()
        }

        val result = withTimeout(10.seconds) { handlerResult.await() }
        val reason = requireNotNull(closeReasonFromClient) { "The server did not send a close reason" }
        assertEquals(CloseReason(CloseReason.Codes.NORMAL, "server done"), reason)
        assertEquals("completed", result)
    }

    @Test
    fun testSecondClientIsNotAffectedByFirstClientClosingSilently() = testApplication {
        install(WebSockets)

        val firstClientConnected = AtomicBoolean(false)
        val firstClientHandlerFinished = CompletableDeferred<String>()
        val secondClientReceived = CompletableDeferred<String>()

        routing {
            webSocket("/ws") {
                if (firstClientConnected.compareAndSet(false, true)) {
                    // First client's handler never reads incoming - it must be cancelled on close
                    try {
                        while (true) delay(100)
                    } catch (cause: CancellationException) {
                        firstClientHandlerFinished.complete("cancelled")
                        throw cause
                    } finally {
                        firstClientHandlerFinished.complete("finally")
                    }
                } else {
                    secondClientReceived.complete((incoming.receive() as Frame.Text).readText())
                }
            }
        }

        val client = createWebSocketsClient()
        client.webSocket("/ws") {
            // make sure the server handler is up before closing the connection
            delay(500)
            close(CloseReason(CloseReason.Codes.NORMAL, "first is gone"))
        }

        assertEquals("cancelled", firstClientHandlerFinished.await())

        client.webSocket("/ws") {
            send(Frame.Text("still alive"))
        }

        assertEquals("still alive", withTimeout(10.seconds) { secondClientReceived.await() })
    }

    @Test
    fun testHandlerOriginatedCancellationIsNotSwallowed() = testApplication {
        val handlerCancelled = CompletableDeferred<Unit>()

        install(WebSockets)

        routing {
            webSocket("/ws") {
                // A cancellation raised by the handler itself (here: an uncaught `withTimeout`)
                // must propagate to the caller and end the connection; swallowing it would leave
                // the upgraded socket open until the peer closes it on its own.
                try {
                    withTimeout(100.milliseconds) { awaitCancellation() }
                } catch (cause: CancellationException) {
                    handlerCancelled.complete(Unit)
                    throw cause
                }
            }
        }

        createWebSocketsClient().webSocket("/ws") {
            // If the server handler's cancellation is swallowed, this loop never sees the session
            // end and the whole call hangs; propagating the cancellation closes the connection.
            withTimeout(10.seconds) {
                for (frame in incoming) {
                    // Drain frames until the server ends the connection.
                }
            }
        }

        handlerCancelled.await()
    }

    @Test
    fun testHandlerCancelledBeforeItStartsStillEndsTheConnection() {
        val eventLoop = HandlerStarvingDispatcher()

        testApplication(parentCoroutineContext = eventLoop) {
            val handlerBodyStarted = AtomicBoolean(false)
            val clientFinished = CompletableDeferred<Unit>()

            install(WebSockets)

            routing {
                webSocket("/ws") {
                    // If this line ever executes, the handler started before the cancellation of
                    // its job reached it, and the scenario under test did not happen.
                    handlerBodyStarted.set(true)
                    awaitCancellation()
                }
            }

            coroutineScope {
                launch {
                    createWebSocketsClient().webSocket("/ws") {
                        close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
                    }
                    clientFinished.complete(Unit)
                }

                // The close watcher cancels the still undispatched handler task after the grace
                // period: its job is no longer active while its coroutine has not started.
                withTimeout(15.seconds) {
                    while (!eventLoop.handlerTaskCancelled) delay(50)
                }

                // Running the starved task delivers the cancellation to the never-started
                // coroutine and completes the handler result through the job completion handler,
                // so the suspended request resumes. Without it, the request would hang forever
                // on `handlerResult.await()`.
                eventLoop.release()
                withTimeout(15.seconds) {
                    while (!eventLoop.requestResumed) delay(50)
                }

                withTimeout(15.seconds) { clientFinished.await() }
            }

            assertFalse(
                handlerBodyStarted.get(),
                "The handler body must not run when the job is cancelled before the coroutine starts"
            )
        }
    }

    @Test
    fun testHandlerReturningWithLingeringChildCompletesTheSession() = testApplication {
        val handlerOutcome = CompletableDeferred<String>()
        val childJobDeferred = CompletableDeferred<Job>()

        install(WebSockets)

        routing {
            webSocket("/ws") {
                try {
                    incoming.receive() as Frame.Text
                    // Codex scenario: the handler starts a background child of its own job and
                    // returns. A job completes only after its children, so the handler result
                    // must be delivered when the handler returns, not when the job completes:
                    // the session must end (and the child must be cancelled by the teardown)
                    // instead of waiting forever for the child.
                    val child = CoroutineScope(currentCoroutineContext()).launch { awaitCancellation() }
                    childJobDeferred.complete(child)
                    handlerOutcome.complete("returned")
                } finally {
                    handlerOutcome.complete("finally")
                }
            }
        }

        try {
            withTimeout(10.seconds) {
                createWebSocketsClient().webSocket("/ws") {
                    send(Frame.Text("ping"))
                    for (frame in incoming) {
                        // Drain until the server ends the session after the handler returned.
                    }
                }
            }
        } catch (cause: TimeoutCancellationException) {
            throw AssertionError(
                "The session must end when the handler returns, even if it left a background child behind",
                cause
            )
        }

        assertEquals("returned", withTimeout(10.seconds) { handlerOutcome.await() })
        val child = withTimeout(10.seconds) { childJobDeferred.await() }
        try {
            // The child is observed through its job, and not through a signal from its body:
            // if the child is cancelled before its coroutine starts, the body never runs.
            withTimeout(10.seconds) { child.join() }
        } catch (cause: TimeoutCancellationException) {
            throw AssertionError(
                "The background child left behind by the returned handler must be cancelled",
                cause
            )
        }
        assertTrue(child.isCancelled, "The background child must be cancelled, not finished on its own")
    }

    @Test
    fun testHandlerReturningAfterClientClosedWithLingeringChildCompletesTheSession() = testApplication {
        val handlerOutcome = CompletableDeferred<String>()
        val childJobDeferred = CompletableDeferred<Job>()

        install(WebSockets)

        routing {
            webSocket("/ws") {
                try {
                    incoming.receive() as Frame.Text
                    // The same lingering child as above, but the handler finishes by observing
                    // the peer's closure instead of returning right away: consuming a frame
                    // marks the handler as an active consumer, so the close watcher does not
                    // cancel it, and the child must not leak the session after the peer closed.
                    val child = CoroutineScope(currentCoroutineContext()).launch { awaitCancellation() }
                    childJobDeferred.complete(child)
                    for (frame in incoming) {
                        // Drain until the client closes the session, then return.
                    }
                    handlerOutcome.complete("returned")
                } finally {
                    handlerOutcome.complete("finally")
                }
            }
        }

        try {
            withTimeout(10.seconds) {
                createWebSocketsClient().webSocket("/ws") {
                    send(Frame.Text("ping"))
                    close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
                }
            }
        } catch (cause: TimeoutCancellationException) {
            throw AssertionError(
                "The session must end after the peer closed, even if the returned handler left a background child behind",
                cause
            )
        }

        assertEquals("returned", withTimeout(10.seconds) { handlerOutcome.await() })
        val child = withTimeout(10.seconds) { childJobDeferred.await() }
        try {
            // The child is observed through its job, and not through a signal from its body:
            // if the child is cancelled before its coroutine starts, the body never runs. The
            // peer closed before the handler returned, so the session may have already replied
            // to the peer's close frame; in that case the handler's own close attempt ends the
            // session through the session teardown, which bounds its final flush by the plugin
            // timeout. The bound only has to cover that teardown (and stay well above the
            // never-cancelled hang).
            withTimeout(20.seconds) { child.join() }
        } catch (cause: TimeoutCancellationException) {
            throw AssertionError(
                "The background child left behind by the handler that finished after the peer closed must be cancelled",
                cause
            )
        }
        assertTrue(child.isCancelled, "The background child must be cancelled, not finished on its own")
    }

    @Test
    fun testHandlerCancellationIsDeliveredDespiteChildCleanupWaitingForTheConnection() = testApplication {
        val childJobDeferred = CompletableDeferred<Job>()
        val childCleanupFinished = CompletableDeferred<Unit>()

        install(WebSockets)

        routing {
            webSocket("/ws") {
                // Codex scenario: the handler leaves a child whose non-cancellable cleanup waits
                // for the incoming channel to close (e.g. state flushed only once the transport
                // is gone), and then exits with an uncaught cancellation (an expired `withTimeout`).
                // The handler job cannot complete until the child finishes, and the child cannot
                // finish until the connection teardown closes `incoming` — which happens only after
                // the handler outcome is delivered. Delivering the outcome at the catch breaks that
                // cycle; waiting for the job completion would deadlock the request and the socket.
                // UNDISPATCHED guarantees the child enters its try block at creation even on a
                // loaded dispatcher; otherwise a DEFAULT-start child could still be queued (New
                // state) when the handler's 100 ms timeout fires, its finally would never run,
                // and childCleanupFinished would never complete.
                val child = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            // Drain every buffered frame, then wait for the channel closure.
                            while (true) {
                                incoming.receiveCatching().getOrNull() ?: break
                            }
                            childCleanupFinished.complete(Unit)
                        }
                    }
                }
                childJobDeferred.complete(child)
                withTimeout(100.milliseconds) { awaitCancellation() }
            }
        }

        try {
            withTimeout(10.seconds) {
                createWebSocketsClient().webSocket("/ws") {
                    send(Frame.Text("ping"))
                    for (frame in incoming) {
                        // Drain until the server ends the session.
                    }
                }
            }
        } catch (cause: TimeoutCancellationException) {
            throw AssertionError(
                "The handler's own cancellation must be delivered even though its job still waits " +
                    "for a child whose cleanup needs the connection closed",
                cause
            )
        }

        withTimeout(10.seconds) { childCleanupFinished.await() }
    }
}

/**
 * A dispatcher that simulates a saturated engine event loop for the WebSocket handler: the
 * coroutine that runs the WebSocket plugin machinery (`raw-ws-handler`, see `WebSocketUpgrade`)
 * executes normally, but the user handler coroutine it launches (`raw-ws`, the dispatch happens
 * while the upgrade coroutine is running, which is detected via a thread-local mark) is kept
 * undispatched until [release] is called. Every other coroutine (session reader/writer,
 * processors, the close watcher on the plugin scope) runs normally, so the close sequence is
 * performed while the user handler coroutine has not started yet.
 */
private class HandlerStarvingDispatcher(
    private val delegate: CoroutineDispatcher = Dispatchers.Default
) : CoroutineDispatcher() {
    private val queue = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()
    private val upgradeTaskDispatchCount = AtomicInteger(0)
    private val runningUpgradeTask = ThreadLocal.withInitial { false }

    /** Whether the watcher cancelled the undispatched user handler task. */
    val handlerTaskCancelled: Boolean
        get() = queue.any { it.first[Job]?.isActive == false }

    /** Whether the suspended request resumed after the undispatched handler was cancelled. */
    val requestResumed: Boolean
        get() = upgradeTaskDispatchCount.get() >= 2

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val name = context[CoroutineName]?.name
        if (name == "raw-ws" && runningUpgradeTask.get()) {
            // The user handler coroutine launched by the WebSocket upgrade coroutine.
            queue.add(context to block)
            return
        }
        val wrapped = if (name == "raw-ws-handler") {
            // Mark the thread while the WebSocket upgrade coroutine runs: the user handler
            // coroutine is launched from it, which is how [dispatch] recognizes its task.
            upgradeTaskDispatchCount.incrementAndGet()
            Runnable {
                runningUpgradeTask.set(true)
                try {
                    block.run()
                } finally {
                    runningUpgradeTask.set(false)
                }
            }
        } else {
            block
        }
        delegate.dispatch(context, wrapped)
    }

    fun release() {
        while (true) {
            val (context, block) = queue.poll() ?: break
            delegate.dispatch(context, block)
        }
    }
}
