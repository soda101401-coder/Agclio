package ai.antigem.data.agent.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamNativeOwner
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.SessionSnapshot
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.agent.team.teamWorkspace
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Codex-native injection and delivery only. Shared team behavior lives in NativeTeamRuntime. */
class CodexLocalTeam internal constructor(private val codex: CodexSessionFacade) {
    private val runtime get() = NativeTeamRuntime.get(codex.application)
    val sessions get() = runtime.sessions
    val attemptReceiptChanges get() = runtime.attemptReceiptChanges
    fun receiptScope(conversation: Conversation) = runtime.receiptScope(conversation)
    fun receiptBelongsTo(node: TeamSessionNode, scope: String?) = runtime.receiptBelongsTo(node, scope)
    suspend fun recoveredAttempts(scope: String) = runtime.recoveredAttempts(scope)
    val statusFeedReady get() = runtime.statusFeedReady
    val unconfirmedWakeRoots get() = runtime.unconfirmedWakeRoots
    private val resumingThreads = ConcurrentHashMap.newKeySet<String>()

    suspend fun cancelChild(rootId: String, childId: String): Boolean = runtime.cancelChild(rootId, childId)

    internal fun cancel(id: String?) {
        if (id != null && sessions.value.any {
                it.nativeOwner?.provider=="codex" && it.parentSessionId != null && runtime.sessions.value.any{r->r.sessionId==it.rootSessionId&&r.nativeOwner?.conversationId==id&&r.nativeOwner?.provider=="codex"} && !it.status.isTerminal
            }) runtime.stopRoot(id,"codex")
    }

    internal fun onBindingsChanged() = runtime.retireUnavailableBindings()

    private fun sessionClient(binding:RustCodexRuntime.Binding)=AgclioSessionClient({binding.session.baseUrl},{mapOf(binding.session.authHeaderName to "1")})
    private fun route(binding:RustCodexRuntime.Binding)=mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to binding.runtime.id,AgclioSessionClient.CODEX_GENERATION_HEADER to binding.generation.toString())
    private fun nativeResult(snapshot:SessionSnapshot,binding:RustCodexRuntime.Binding):JsonElement {
        check(snapshot.key.profile==binding.profile && snapshot.key.provider==ProviderId.CODEX && snapshot.canonicalMeta.runtimeId==binding.runtime.id){"Codex native owner changed"}
        val ext=snapshot.nativeExt.obj()
        check(ext.o("thread").str("id")==snapshot.key.conversationId){"Codex thread identity missing"}
        return JsonObject(ext.o("nativeStartSettings").orEmpty()+mapOf("thread" to checkNotNull(ext.o("thread")),"agclioTeamRoot" to (ext?.get("codexTeamRoot")?:kotlinx.serialization.json.JsonNull)))
    }
    private fun boundRoot(raw:JsonObject?,binding:RustCodexRuntime.Binding,enrollment:NativeTeamRuntime.Enrollment):String? {
        val root=raw.o("agclioTeamRoot");val id=raw.o("thread").str("id")
        return id?.takeIf{root.str("actor")==enrollment.actor&&root.str("generation")==binding.generation.toString()&&RustCodexRuntime.isActiveBinding(codex.application,binding)}
    }
    private fun nativeEnrollment(enrollment:NativeTeamRuntime.Enrollment,binding:RustCodexRuntime.Binding,id:String):NativeTeamRuntime.Enrollment {
        val key=SessionKey(binding.profile,ProviderId.CODEX,id)
        return enrollment.copy(releaseNative={sessionClient(binding).nativeAction(key,"team_release",buildJsonObject{put("actor",enrollment.actor)},route(binding))})
    }

    internal suspend fun start(
        conversation: Conversation,
        binding: RustCodexRuntime.Binding?,
        params: JsonObject,
        validatePermission: () -> String? = { null },
        allowTeam:Boolean=true,
    ): Result<JsonElement> {
        suspend fun startNative(input: JsonObject): Result<JsonElement> {
            validatePermission()?.let { return Result.failure(IllegalStateException(it)) }
            if (binding == null) return runCatching {
                check(AuthPreferences.isRemoteEndpoint()) { "Codex native owner unavailable" }
                val scope = RustPublicServices.sharedBridgeScope()
                val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                fun current() = AuthPreferences.isRemoteEndpoint() &&
                    scope == RustPublicServices.sharedBridgeScope() && base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                    validatePermission() == null
                val session = AgclioSessionClient(baseUrlProvider = { base }, requestAuthorizer = { request ->
                    check(current()) { "Codex native owner changed" }
                    RustPublicServices.routeSharedBridge(request, scope, AgclioSessionClient.CAPABILITY)
                })
                check(current()) { "Codex native owner changed" }
                val created = session.createSession("default", ProviderId.CODEX, input).getOrThrow()
                check(current() && created.key.profile == "default" && created.key.provider == ProviderId.CODEX) { "Codex native owner changed" }
                val ext = created.nativeExt.obj()
                val thread = checkNotNull(ext.o("thread")) { "Codex thread identity missing" }
                check(thread.str("id") == created.key.conversationId) { "Codex thread identity changed" }
                JsonObject(ext.o("nativeStartSettings").orEmpty() + ("thread" to thread))
            }.onFailure { if (it is CancellationException) throw it }
            if(!RustCodexRuntime.isActiveBinding(codex.application,binding)) return Result.failure(IllegalStateException("Codex native owner changed"))
            return sessionClient(binding).createSession(binding.profile,ProviderId.CODEX,input,route(binding)).mapCatching{nativeResult(it,binding)}
        }
        val app = codex.application
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') }
        val cwd = params.str("cwd")
        val config = (params["config"] as? JsonObject).orEmpty()
        val teamKey = "mcp_servers.agclio_team"
        if (!allowTeam || binding == null || binding.sharedServerUrl != null || conversation.readOnly ||
            conversation.isCloud || conversation.paseo || conversation.acpProvider != null ||
            workspace == null || cwd == null || teamKey in config || !RustCodexRuntime.managesLocal(app) ||
            (AgentPreferences.hasChosenSync(app) && !runtime.hasEnabledMemberKind(AgentPreferences.enabledSync(app)))
        ) {
            return startNative(params)
        }

        val bound = TeamRuntimeBinding(binding.runtime, workspace, cwd, AgentPersistentStorage.activeProfile(app)) {
            RustCodexRuntime.isActiveBinding(app, binding)
        }
        val enrollment = runtime.enroll(binding.session)
            ?: return startNative(params)
        var registered = false
        try {
            val response=startNative(JsonObject(params+mapOf("agclioTeamActor" to JsonPrimitive(enrollment.actor))))
            response.exceptionOrNull()?.let{if(it is CancellationException)throw it}
            val id=boundRoot(response.getOrNull().obj(),binding,enrollment)?:return response
            val owned=nativeEnrollment(enrollment,binding,id)
            try {
                runtime.registerRoot(id,AgentKind.CODEX,params.str("model").orEmpty(),conversation.title,owned,bound,canDispatch={true},nativeOwner=TeamNativeOwner(binding.profile,ProviderId.CODEX.wire,id,binding.runtime.id,binding.generation.toString())){text,mode->deliver(id,binding,enrollment.actor,text,mode)}
                registered=true
            }catch(failure:Throwable){withContext(NonCancellable){runtime.revoke(owned)};if(failure is CancellationException)throw failure;codex._toasts.tryEmit(app.getString(R.string.chat_local_team_unavailable))}
            return response
        } finally {
            if (!registered) withContext(NonCancellable) { runtime.revoke(enrollment) }
        }
    }

    internal suspend fun resume(
        conversation: Conversation,
        binding: RustCodexRuntime.Binding?,
        params: JsonObject,
        cwd: String?,
        timeoutMs: Long = 5_000,
    ): Result<JsonElement> {
        suspend fun resumeNative(input:JsonObject):Result<JsonElement>{
            if(binding==null)return codex.client.rpc("thread/resume",input,timeoutMs=timeoutMs,binding=null)
            if(!RustCodexRuntime.isActiveBinding(codex.application,binding))return Result.failure(IllegalStateException("Codex native owner changed"))
            return sessionClient(binding).resumeSession(SessionKey(binding.profile,ProviderId.CODEX,conversation.id),input,route(binding)).mapCatching{nativeResult(it,binding)}
        }

        val app = codex.application
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') }
        val effectiveCwd = cwd?.takeIf { it.isNotBlank() } ?: workspace
        val config = (params["config"] as? JsonObject).orEmpty()
        val teamKey = "mcp_servers.agclio_team"
        val alreadyRegistered = sessions.value.any { it.sessionId == conversation.id && !it.status.isTerminal }
        if (alreadyRegistered || binding == null || binding.sharedServerUrl != null || conversation.readOnly ||
            conversation.isCloud || conversation.paseo || conversation.acpProvider != null ||
            workspace == null || effectiveCwd == null || teamKey in config || !RustCodexRuntime.managesLocal(app) ||
            (AgentPreferences.hasChosenSync(app) && !runtime.hasEnabledMemberKind(AgentPreferences.enabledSync(app))) ||
            !resumingThreads.add(conversation.id)
        ) {
            return resumeNative(params)
        }

        try {
            if (sessions.value.any { it.sessionId == conversation.id && !it.status.isTerminal }) {
                return resumeNative(params)
            }
            val bound = TeamRuntimeBinding(binding.runtime, workspace, effectiveCwd, AgentPersistentStorage.activeProfile(app)) {
                RustCodexRuntime.isActiveBinding(app, binding)
            }
            val enrollment = runtime.enroll(binding.session)
                ?: return resumeNative(params)
            var registered = false
            try {
                val response=resumeNative(JsonObject(params+mapOf("agclioTeamActor" to JsonPrimitive(enrollment.actor))))
                response.exceptionOrNull()?.let{if(it is CancellationException)throw it}
                val id=boundRoot(response.getOrNull().obj(),binding,enrollment)?:return response
                val owned=nativeEnrollment(enrollment,binding,id)
                try {
                    runtime.registerRoot(id,AgentKind.CODEX,conversation.modelId,conversation.title,owned,bound,canDispatch={true},nativeOwner=TeamNativeOwner(binding.profile,ProviderId.CODEX.wire,id,binding.runtime.id,binding.generation.toString())){text,mode->deliver(id,binding,enrollment.actor,text,mode)}
                    registered=true
                }catch(failure:Throwable){withContext(NonCancellable){runtime.revoke(owned)};if(failure is CancellationException)throw failure}
                return response
            } finally {
                if (!registered) withContext(NonCancellable) { runtime.revoke(enrollment) }
            }
        } finally {
            resumingThreads.remove(conversation.id)
        }
    }

    private suspend fun deliver(id:String,binding:RustCodexRuntime.Binding,actor:String,text:String,mode:TeamDeliveryMode):Boolean=withContext(codex.worker){
        if(mode!=TeamDeliveryMode.QUEUE||!RustCodexRuntime.isActiveBinding(codex.application,binding))return@withContext false
        val result=sessionClient(binding).nativeAction(SessionKey(binding.profile,ProviderId.CODEX,id),"team_deliver",buildJsonObject{
            put("actor",actor);put("text",text);put("receiptId","agclio-team-${UUID.nameUUIDFromBytes((id+':'+text).toByteArray())}")
        },route(binding)).getOrNull().obj()
        val wake=(result?.get("wakeConfirmed") as? JsonPrimitive)?.booleanOrNull
        if(wake!=null)runtime.setWakeUnconfirmed(id,!wake,"codex")
        val accepted=(result?.get("accepted") as? JsonPrimitive)?.booleanOrNull==true
        if(!accepted)codex._toasts.tryEmit(codex.application.getString(R.string.chat_local_team_delivery_unconfirmed))
        accepted
    }
}

internal fun codexTeamHasWriteScope(sandboxType: String?): Boolean =
    sandboxType == "workspaceWrite" || sandboxType == "dangerFullAccess"
