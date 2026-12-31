package com.agclio.data.agent.dsh

import com.agclio.data.agent.AgentPreferences
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.team.*
import com.agclio.data.agent.team.retainTeamMediaResources
import com.agclio.data.local.DshLocalRuntime
import com.agclio.data.local.RustLocalBridge
import com.agclio.data.local.RustPublicServices
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.*
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatAttachment
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean

internal class DshTeamProvider(private val app:Application,private val currentHost:()->RustLocalBridge.Session?):NativeTeamProvider {
    override val kinds=setOf(AgentKind.DSH)
    override val capabilities=TeamProviderCapabilities(supportsReadOnly=true,supportsWorktree=true,supportsSteer=true,supportsQueue=true,supportsInterrupt=false,supportsMultiHop=false)
    override fun supports(profile:TeamMemberProfile)=profile.agentKind==AgentKind.DSH&&profile.acpProviderId==null&&AcpPreferences.get(app).selection(AgentKind.DSH)!="acp"
    private fun enabled()=!AgentPreferences.hasChosenSync(app)||AgentKind.DSH in AgentPreferences.enabledSync(app)
    private fun current(binding:TeamRuntimeBinding)=currentHost()?.takeIf{binding.isLive()&&it.isAlive&&AgclioSessionClient.CAPABILITY in it.capabilities&&"team-control-v1" in it.capabilities&&enabled()&&!AuthPreferences.isRemoteEndpoint()&&!DshLocalRuntime.usesRemoteEndpoint(app)}
    private fun client(host:RustLocalBridge.Session)=AgclioSessionClient(baseUrlProvider={host.baseUrl},headersProvider={mapOf(host.authHeaderName to "1")})
    private fun dispatch(host:RustLocalBridge.Session)=TeamDispatchClient(baseUrlProvider={host.baseUrl},headersProvider={mapOf(host.authHeaderName to "1")},readTimeoutSeconds=150)
    override suspend fun profiles(binding:TeamRuntimeBinding,filter:AgentKind?):List<TeamMemberProfile>{
        if(filter!=null&&filter!=AgentKind.DSH||AcpPreferences.get(app).selection(AgentKind.DSH)=="acp")return emptyList();val host=current(binding)?:return emptyList()
        val catalog=client(host).providerControls(binding.profile,ProviderId.DSH,runtimeId=binding.runtime.id).getOrNull()?.catalog?:return emptyList()
        if(current(binding)!==host)return emptyList();val models=catalog.configOptions.firstOrNull{it.id=="model"}?:return emptyList()
        return models.choices.mapNotNull{val o=it as? JsonObject?:return@mapNotNull null;val id=o.str("id")?:return@mapNotNull null;TeamMemberProfile(id="dsh:$id",displayName=o.str("label")?:id,agentKind=AgentKind.DSH,modelId=id)}.ifEmpty{listOf(TeamMemberProfile(id="dsh",displayName="DeepSeek Harness",agentKind=AgentKind.DSH,modelId="",roleDescription="Use the DeepSeek Harness native default."))}
    }
    override suspend fun prepare(binding:TeamRuntimeBinding,request:TeamChildSpawnRequest):NativeTeamChild{
        val host=current(binding)?:throw TeamDispatchRefused("DSH team runtime unavailable");check(supports(request.profile));val client=client(host)
        val catalog=client.providerControls(binding.profile,ProviderId.DSH,runtimeId=binding.runtime.id).getOrThrow().catalog;check(current(binding)===host)
        val model=request.profile.modelId.ifBlank{(catalog.configOptions.firstOrNull{it.id=="model"}?.value as? JsonPrimitive)?.contentOrNull.orEmpty()}
        val preset=if(request.dotImMode&&catalog.configOptions.firstOrNull{it.id=="agentPreset"}?.choices.orEmpty().any{(it as? JsonObject)?.str("id")=="minimal"})"minimal" else null
        val cwd=resolveValidatedTeamCwd(binding,request.worktreePath)
        val created=client.createSession(binding.profile,ProviderId.DSH,buildJsonObject{put("runtimeId",binding.runtime.id);put("cwd",cwd);if(model.isNotBlank())put("model",model);put("dshDraft",buildDshTeamDraft(request.readOnly,request.dotImMode,preset,model,request.reasoningEffort,request.autonomousDotWork))}).getOrThrow()
        val owner=(created.nativeExt as? JsonObject)?.get("dshOwner") as? JsonObject?:error("DSH returned no native owner");val generation=owner.str("generation")?.takeIf(String::isNotBlank)?:error("DSH returned no native generation")
        val child=Child(app,client,dispatch(host),created,binding.runtime.id,generation,{current(binding)===host},capabilities,request.teamMcpEndpoint)
        check(child.belongs(created)&&created.key.profile==binding.profile&&created.key.provider==ProviderId.DSH&&created.key.conversationId.isNotBlank())
        try{if(request.isolatedDotBranch||request.dotImMode)DotIsolatedSessionRegistry.get(app).register(child.id);child.prepareScopedTeam();return child}catch(failure:Exception){withContext(NonCancellable){runCatching{child.close()}.exceptionOrNull()?.let(failure::addSuppressed)};throw failure}
    }
    private class Child(private val app:Application,private val client:AgclioSessionClient,private val dispatch:TeamDispatchClient,created:SessionSnapshot,private val runtimeId:String,private val generation:String,private val live:()->Boolean,private val baseCapabilities:TeamProviderCapabilities,private val endpoint:RustPublicServices.TeamMcpEndpoint?):NativeTeamChild,DotTurnObserver{
        private val key=created.key;override val id=key.conversationId;override val nativeOwner=TeamNativeOwner(key.profile,key.provider.wire,key.conversationId,runtimeId,generation=generation);private val closed=AtomicBoolean();private val cancelled=AtomicBoolean();private var lastObserved=created
        override val turnFeed = TeamTurnFeed(client, key, live)
        private var scopedActor:String?=null
        override val nativeCapabilities get()=baseCapabilities.copy(supportsMultiHop=scopedActor!=null)
        suspend fun prepareScopedTeam(){
            val target=endpoint?:return;val actor=target.headers.entries.firstOrNull{it.key.equals("X-Agclio-Team-Session",true)}?.value?:return;val token=target.headers.entries.firstOrNull{it.key.equals("X-Agclio-Team-Token",true)}?.value?:return
            val probe=client.nativeAction(key,"team_scope_probe",runtimeId=runtimeId).onFailure{if(it is CancellationException)throw it}.getOrNull() as? JsonObject
            if(probe?.get("scoped")?.jsonPrimitive?.booleanOrNull!=true)return
            val receipt=client.nativeAction(key,"team_scope_attach",buildJsonObject{put("generation",generation);put("actor",actor);put("actorToken",token)},runtimeId=runtimeId).getOrThrow() as? JsonObject
            check(receipt?.str("sessionId")==id && receipt?.str("actor")==actor && belongs(snapshot())){"DSH Team scope receipt changed"};scopedActor=actor
        }
        private fun owner(s:SessionSnapshot)=(s.nativeExt as? JsonObject)?.get("dshOwner") as? JsonObject
        fun belongs(s:SessionSnapshot)=live()&&s.key==key&&owner(s)?.str("kind")=="hosted"&&owner(s)?.str("runtimeId")==runtimeId&&owner(s)?.str("generation")==generation
        private suspend fun snapshot()=client.snapshot(key).getOrThrow().also{check(belongs(it)){"DSH Team owner changed"}}
        private fun marker(s:SessionSnapshot)=(s.nativeExt as? JsonObject)?.get("dshTeamTerminal") as? JsonObject
        private fun counter(s:SessionSnapshot)=marker(s)?.get("counter")?.jsonPrimitive?.longOrNull?:0L
        private suspend fun native(action:String){check(live());client.nativeAction(key,action,buildJsonObject{put("generation",generation);scopedActor?.let{put("actor",it)}},runtimeId=runtimeId).getOrThrow()}
        private suspend fun send(text:String,attachments:List<ChatAttachment>,mode:TeamDeliveryMode):Boolean{
            check(live()&&!closed.get()&&!cancelled.get());snapshot()
            val receipt=dispatch.dispatchSend(key,generation,JsonPrimitive(formatTeamPromptWithAttachments(text,attachments)),attachments.filter{!it.base64.isNullOrBlank()}.map{it.toSessionAttachment()},buildJsonObject{retainTeamMediaResources(app,attachments);put("mode",if(mode==TeamDeliveryMode.STEER)"steer" else "queue");put("generation",generation)}).getOrThrow() as? JsonObject
            return (receipt?.get("result") as? JsonObject)?.get("accepted")?.jsonPrimitive?.booleanOrNull==true
        }
        override suspend fun run(prompt:String,update:suspend(TeamSessionStatus)->Unit,onText:suspend(String)->Unit)=runWithAttachments(prompt,emptyList(),update,onText)
        override suspend fun runWithAttachments(prompt:String,attachments:List<ChatAttachment>,update:suspend(TeamSessionStatus)->Unit,onText:suspend(String)->Unit)=observe(update,onText){send(prompt,attachments,TeamDeliveryMode.QUEUE)}
        override suspend fun message(text:String,mode:TeamDeliveryMode)=messageWithAttachments(text,emptyList(),mode)
        override suspend fun messageWithAttachments(text:String,attachments:List<ChatAttachment>,mode:TeamDeliveryMode):Boolean{if(closed.get()||cancelled.get()||!live()||mode==TeamDeliveryMode.INTERRUPT)return false;return runCatching{send(text,attachments,mode)}.onFailure{if(it is CancellationException)throw it}.getOrDefault(false)}
        override suspend fun awaitNextTurn(update:suspend(TeamSessionStatus)->Unit,onText:suspend(String)->Unit):NativeTeamOutcome?=if(closed.get()||cancelled.get()||!live())null else observe(update,onText,null)
        override suspend fun queueAndObserveTurn(text:String,onText:suspend(String)->Unit)=queueAndObserveTurnWithAttachments(text,emptyList(),onText)
        override suspend fun queueAndObserveTurnWithAttachments(text:String,attachments:List<ChatAttachment>,onText:suspend(String)->Unit):NativeTeamOutcome?=if(closed.get()||cancelled.get()||!live())null else observe({},onText){send(text,attachments,TeamDeliveryMode.QUEUE)}
        override suspend fun close(){if(closed.compareAndSet(false,true)&&live())native("team_close")}
        override suspend fun cancel():Boolean{if(closed.get()||!live()||!cancelled.compareAndSet(false,true))return false;return runCatching{val r=dispatch.dispatchCancel(key,generation).getOrThrow() as? JsonObject;r?.get("accepted")?.jsonPrimitive?.booleanOrNull==true}.onFailure{if(it is CancellationException)throw it}.getOrDefault(false).also{if(!it)cancelled.set(false)}}
        private suspend fun observe(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
            enqueue: (suspend () -> Boolean)?,
        ): NativeTeamOutcome {
            val unconfirmed = NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
            return try {
                if (!live() || closed.get() || cancelled.get()) return unconfirmed
                val now = turnFeed.initialSnapshot()
                check(belongs(now)) { "DSH Team owner changed" }
                val initial = if (enqueue == null) lastObserved else now
                check(now.bridgeEpoch == initial.bridgeEpoch)
                val baseline = counter(initial)
                val before = initial.messages.associate { it.id to it.text }
                var lastText = ""
                var lastFallback = ""
                val nativeUpdates = currentCoroutineContext()[DotNativeAssistantUpdates]?.takeUnless { it.observationOnly }
                val nativeObservations = DotNativeAssistantObservations()
                turnFeed.observe(begin = enqueue?.let { once ->
                    suspend { if (once()) null else unconfirmed }
                }) consume@ { frame ->
                    if (frame.disconnected != null) return@consume TeamTurnFeed.Decision.Settled(unconfirmed)
                    if (frame.gap) return@consume TeamTurnFeed.Decision.Reconnect
                    val row = frame.snapshot ?: return@consume TeamTurnFeed.Decision.Await
                    if (!belongs(row) || row.bridgeEpoch != initial.bridgeEpoch) {
                        return@consume TeamTurnFeed.Decision.Settled(unconfirmed)
                    }
                    val terminal = counter(row) > baseline
                    frame.project(terminal)
                    val changed = row.messages.filter { it.role == "assistant" && before[it.id] != it.text }
                    val durable = changed.filter {
                        (it.meta as? JsonObject)?.str("type") in setOf("message/assistant", "assistant/message")
                    }
                    var text = durable.ifEmpty { changed }.joinToString("\n") { it.text }
                    if (nativeUpdates != null) {
                        val candidates = changed.filter { it.id !in before || !reliableNativeAssistant("dsh", it) }
                        val currentText = candidates.filter { (it.meta as? JsonObject)?.str("type") in setOf("assistant/message", "message/assistant") }.ifEmpty { candidates }.joinToString("\n") { it.text }
                        val projected = nativeObservations.project(row, candidates, terminal, currentText)
                        projected.changes.forEach { nativeUpdates.publish(it) }
                        projected.fallback?.let { if (it != lastFallback) { lastFallback = it; onText(it) } }
                        text = projected.summary
                    } else if (text.isNotBlank() && text != lastText) {
                        lastText = text
                        onText(text)
                    }
                    when (row.runState.phase) {
                        RunPhase.RUNNING -> update(TeamSessionStatus.RUNNING)
                        RunPhase.WAITING_APPROVAL -> update(if (row.pendingApprovals.any {
                            it.kind == "dsh_question"
                        }) TeamSessionStatus.WAITING_INPUT else TeamSessionStatus.WAITING_APPROVAL)
                        RunPhase.CANCELLING -> update(TeamSessionStatus.CANCEL_REQUESTED)
                        else -> Unit
                    }
                    if (terminal) {
                        lastObserved = row
                        val status = when (marker(row)?.str("kind")) {
                            "completed" -> TeamSessionStatus.COMPLETED
                            "cancelled" -> TeamSessionStatus.CANCELLED
                            "failed" -> TeamSessionStatus.FAILED
                            else -> TeamSessionStatus.UNCONFIRMED
                        }
                        TeamTurnFeed.Decision.Settled(NativeTeamOutcome(status, text))
                    } else TeamTurnFeed.Decision.Await
                } ?: unconfirmed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unconfirmed
            }
        }
    }
}
