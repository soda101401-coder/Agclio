package com.agclio.data.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ComponentTasksTest {
    @Test fun sameCliDeploymentOwnerSurvivesWorkerAndVerificationWhileOtherKeysRun() = runBlocking {
        val runtime = "app:linux:test-one"
        val owner = ComponentTasks.cliTaskId(runtime, "codex")
        val verification = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Throwable?>()
        try {
            assertTrue(ComponentTasks.start(owner, onStart = {}, onComplete = { completed.complete(it) }) {
                // The native install worker has returned, but APP still owns verification and attestation.
                entered.complete(Unit)
                verification.await()
            })
            withTimeout(5000) { entered.await() }
            val conflict = runCatching {
                ComponentTasks.awaitOwned(ComponentTasks.cliTaskId(runtime, "codex"), "CLI task is busy") {
                    error("bulk import must not replace the active deployment receipt")
                }
            }.exceptionOrNull()
            assertEquals("CLI task is busy", conflict?.message)
            assertFalse(completed.isCompleted)
            assertEquals("other tool", withTimeout(5000) {
                ComponentTasks.awaitOwned(ComponentTasks.cliTaskId(runtime, "claude"), "busy") { "other tool" }
            })
            assertEquals("other environment", withTimeout(5000) {
                ComponentTasks.awaitOwned(ComponentTasks.cliTaskId("app:linux:test-two", "codex"), "busy") {
                    "other environment"
                }
            })
            verification.complete(Unit)
            assertNull(withTimeout(5000) { completed.await() })
            assertEquals("retry", withTimeout(5000) {
                ComponentTasks.awaitOwned(owner, "busy") { "retry" }
            })
        } finally {
            verification.complete(Unit)
            ComponentTasks.cancel(owner)
        }
    }

    @Test fun dshExplicitGlobalProgressStaysSerialWithoutBlockingOtherToolOrEnvironmentImports() = runBlocking {
        val first = ComponentTasks.cliTaskId("app:linux:test-one", "dsh")
        val second = ComponentTasks.cliTaskId("app:linux:test-two", "dsh")
        val gate = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Throwable?>()
        try {
            assertTrue(ComponentTasks.start(first, ComponentTasks.DSH_INSTALL_TASK_GROUP,
                onStart = {}, onComplete = { done.complete(it) }) { gate.await() })
            assertFalse(ComponentTasks.start(second, ComponentTasks.DSH_INSTALL_TASK_GROUP,
                onStart = {}, onComplete = {}) { error("must not replace DSH's single install progress") })
            assertFalse(ComponentTasks.start(first, onStart = {}, onComplete = {}) {
                error("same-environment bulk import must not run")
            })
            assertEquals("independent", withTimeout(5000) {
                ComponentTasks.awaitOwned(second, "busy") { "independent" }
            })
            gate.complete(Unit)
            assertNull(withTimeout(5000) { done.await() })
        } finally {
            gate.complete(Unit)
            ComponentTasks.cancel(first)
            ComponentTasks.cancel(second)
        }
    }

    @Test fun appExitFencesNewComponentWorkBeforeStartingIt() {
        synchronized(ComponentTasks.lock) { LocalServerManager.appExitInProgress = true }
        try {
            var began = false
            assertFalse(ComponentTasks.start("test:late-install", "native-packages:test",
                onStart = { began = true }, onComplete = {}) { error("must not execute") })
            assertFalse(began)
        } finally {
            synchronized(ComponentTasks.lock) { LocalServerManager.appExitInProgress = false }
        }
    }

    @Test fun failureIsReportedAndDoesNotStopOtherTasks() = runBlocking {
        val first = "test:component-failure"
        val second = "test:component-independent"
        val fail = CompletableDeferred<Throwable?>()
        val done = CompletableDeferred<Throwable?>()
        assertTrue(ComponentTasks.start(first, onStart = {}, onComplete = { fail.complete(it) }) {
            error("fixture")
        })
        assertTrue(ComponentTasks.start(second, onStart = {}, onComplete = { done.complete(it) }) {})
        assertEquals("fixture", withTimeout(5000) { fail.await() }?.message)
        assertNull(withTimeout(5000) { done.await() })
        val retry = CompletableDeferred<Throwable?>()
        assertTrue(ComponentTasks.start(first, onStart = {}, onComplete = { retry.complete(it) }) {})
        assertNull(withTimeout(5000) { retry.await() })
    }

    @Test fun cancellationReleasesOnlyItsOwnTask() = runBlocking {
        val first = "test:component-cancel"
        val second = "test:component-survivor"
        val gate = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Throwable?>()
        val completed = CompletableDeferred<Throwable?>()
        try {
            assertTrue(ComponentTasks.start(first, onStart = {}, onComplete = { cancelled.complete(it) }) {
                gate.await()
            })
            assertFalse(ComponentTasks.start(first, onStart = {}, onComplete = {}) {})
            assertTrue(ComponentTasks.start(second, onStart = {}, onComplete = { completed.complete(it) }) {
                gate.await()
            })
            assertTrue(ComponentTasks.busy.value)
            assertTrue(ComponentTasks.cancel(first))
            assertTrue(withTimeout(5000) { cancelled.await() } is CancellationException)
            assertFalse(completed.isCompleted)
            assertTrue(ComponentTasks.busy.value)
            gate.complete(Unit)
            assertNull(withTimeout(5000) { completed.await() })
            assertFalse(ComponentTasks.busy.value)
        } finally {
            gate.complete(Unit)
            ComponentTasks.cancel(first)
            ComponentTasks.cancel(second)
        }
    }
}
