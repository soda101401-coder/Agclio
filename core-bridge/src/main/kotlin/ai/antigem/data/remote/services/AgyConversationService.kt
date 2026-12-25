package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import exa.language_server_pb.ClientTrajectoryVerbosity
import exa.language_server_pb.GetCascadeTrajectoryStepsRequest
import exa.language_server_pb.Step
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Dedicated RPC service for loading conversation trajectory steps.
 */
class AgyConversationService {
    companion object {
        private const val TAG = "AgyConversationService"
        val instance by lazy { AgyConversationService() }
    }

    /**
     * Loads raw trajectory steps for a conversation via Wire typed RPC
     */
    suspend fun getCascadeTrajectorySteps(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<Step>> = withContext(Dispatchers.IO) {
        val req = GetCascadeTrajectoryStepsRequest(
            cascade_id = cascadeId,
            trajectory_verbosity = ClientTrajectoryVerbosity.CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_UNSPECIFIED
        )
        withAgyHubCascade(hubUrl, cascadeId) { client -> client.GetCascadeTrajectorySteps().execute(req) }.map { res ->
            res.steps
        }
    }

}
