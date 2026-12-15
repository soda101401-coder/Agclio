package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshRemoteException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class DshDefaultModelCompatibilityTest {
    private val modern = "models/initializeDefaultModel"
    private val legacy = "session/initializeDefaultModel"

    @Test fun currentHostIsAskedOnlyOnce() = runBlocking {
        val endpoints = mutableListOf<String>()
        initializeDshDefaultModel { endpoints.add(it) }
        assertEquals(listOf(modern), endpoints)
    }

    @Test fun onlyMissingModernRouteFallsBack() = runBlocking {
        for (missing in listOf(
            DshConnection.HttpStatusException(404, "no route"),
            DshRemoteException("gateway/invocation-unavailable", "no active Remote method"),
        )) {
            val endpoints = mutableListOf<String>()
            initializeDshDefaultModel {
                endpoints.add(it)
                if (it == modern) throw missing
            }
            assertEquals(listOf(modern, legacy), endpoints)
        }
    }

    @Test fun errorsCannotTriggerAnotherWrite() = runBlocking {
        for (failure in listOf(
            DshConnection.HttpStatusException(401, "unauthorized"),
            DshConnection.HttpStatusException(403, "denied"),
            IOException("transport interrupted"),
            CancellationException("caller cancelled"),
            DshRemoteException("gateway/definition-unavailable", "strict definition withdrawn"),
            DshRemoteException("models/provider-models-unavailable", "no account models"),
        )) {
            val endpoints = mutableListOf<String>()
            val observed = runCatching {
                initializeDshDefaultModel {
                    endpoints.add(it)
                    throw failure
                }
            }.exceptionOrNull()
            assertSame(failure, observed)
            assertEquals(listOf(modern), endpoints)
        }
    }
}
