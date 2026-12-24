package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.team.*
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.*
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean

internal class OpenCodeTeamProvider(private val app:Application):NativeTeamProvider {
    override val kinds=setOf(AgentKind.OPENCODE)
    override val capabilities=TeamProviderCapabilities(supportsReadOnly=true,supportsWorktree=true,supportsSteer=true,supportsQueue=true,supportsInterrupt=false,supportsMultiHop=false)
    override fun supports(profile:TeamMemberProfile)=profile.agentKind==AgentKind.OPENCODE&&profile.acpProviderId==null&&!profile.id.startsWith("opencode-acp")&&AcpPreferences.get(app).selection(AgentKind.OPENCODE)!="acp"
    private fun enabled()=!AgentPreferences.hasChosenSync(app)||AgentKind.OPENCODE in AgentPreferences.enabledSync(app)
    override suspend fun profiles(binding:TeamRuntimeBinding,filter:AgentKind?):List<TeamMemberProfile>{
        if(filter!=null&&filter!=AgentKind.OPENCODE||!binding.isLive()||!enabled()||AuthPreferences.isRemoteEndpoint()||AcpPreferences.get(app).selection(AgentKind.OPENCODE)=="acp")return emptyList()
        val backend=OpenCodeSessionFacade.activeInstance?:return emptyList()
        val target=backend.client.catalogLocation(expectedRuntimeId=binding.runtime.id);val conn=target.connection?:return emptyList()
        val client=AgclioSessionClient(baseUrlProvider={conn.host.baseUrl},headersProvider={mapOf(conn.host.authHeaderName to "1")})
        val models=client.providerControls(binding.profile,ProviderId.OPENCODE,runtimeId=conn.runtimeId,extraHeaders=mapOf("x-agclio-opencode-generation" to conn.generation),cwd=binding.cwd).getOrNull()?.catalog?.configOptions?.firstOrNull{it.id=="model"}?:return emptyList()
        backend.client.verifyLocation(target);if(!binding.isLive())return emptyList()
        return models.choices.mapNotNull{val o=it as? JsonObject?:return@mapNotNull null;val id=o.str("id")?:return@mapNotNull null;TeamMemberProfile(id="opencode:$id",displayName=o.str("label")?:id,agentKind=AgentKind.OPENCODE,modelId=id)}.ifEmpty{listOf(TeamMemberProfile(id="opencode",displayName="OpenCode",agentKind=AgentKind.OPENCODE,modelId="",roleDescription="OpenCode native default model."))}
    }
    override suspend fun prepare(binding:TeamRuntimeBinding,request:TeamChildSpawnRequest):NativeTeamChild{
        check(binding.isLive()&&enabled()&&!AuthPreferences.isRemoteEndpoint()&&supports(request.profile))
        val backend=OpenCodeSessionFacade.activeInstance?:error("OpenCode backend unavailable")
        val cwd=resolveValidatedTeamCwd(binding,request.worktreePath);val target=backend.client.catalogLocation(expectedRuntimeId=binding.runtime.id)
        val conn=checkNotNull(target.connection);check(target.native&&conn.runtimeId==binding.runtime.id)
        val headers=mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to conn.runtimeId,"x-agclio-opencode-generation" to conn.generation)
        val client=AgclioSessionClient(baseUrlProvider={conn.host.baseUrl},headersProvider={mapOf(conn.host.authHeaderName to "1")})
        val dispatch=TeamControlClient(baseUrlProvider={conn.host.baseUrl},headersProvider={mapOf(conn.host.authHeaderName to "1")},readTimeoutSeconds=150)
        val childId=OpenCodeSessionFacade.newId("ses",descending=true)
        val model=request.profile.modelId.ifBlank{client.providerControls(binding.profile,ProviderId.OPENCODE,runtimeId=conn.runtimeId,extraHeaders=headers,cwd=cwd).getOrThrow().catalog.configOptions.firstOrNull{it.id=="model"}?.value?.jsonPrimitive?.contentOrNull.orEmpty()}
        val created=client.createSession(binding.profile,ProviderId.OPENCODE,buildJsonObject{
            put("id",childId);if(request.title.isNotBlank())put("title",request.title);put("location",buildJsonObject{put("directory",cwd)})
            backend.modelRefJson(model,request.reasoningEffort)?.let{put("model",it)}
            if(request.readOnly)put("agent","plan")
            if(request.dotImMode)put("permissions",buildJsonArray{add(buildJsonObject{put("action","*");put("resource","*");put("effect","deny")})})
        },headers).getOrThrow()
        check(created.key==SessionKey(binding.profile,ProviderId.OPENCODE,childId)&&created.canonicalMeta.runtimeId==conn.runtimeId&&binding.isLive())
        if(request.isolatedDotBranch||request.dotImMode)DotIsolatedSessionRegistry.get(app).register(childId)
        val child=Child(backend,target,binding,created,client,dispatch,headers,cwd)
        try {
            if(!request.dotImMode)child.prepareScopedTeam(request.teamMcpEndpoint)
            return child
        } catch (failure: Throwable) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { child.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            }
            throw failure
        }
    }
    private inner class Child(private val backend:OpenCodeSessionFacade,private val target:OpenCodeBridgeClient.McpLocation,private val binding:TeamRuntimeBinding,created:SessionSnapshot,private val client:AgclioSessionClient,private val dispatch:TeamControlClient,private val headers:Map<String,String>,private val cwd:String):NativeTeamChild{
        private val key=created.key;override val id=key.conversationId;override val nativeOwner=TeamNativeOwner(key.profile,key.provider.wire,key.conversationId,target.runtimeId,generation=target.connection?.generation);private val cancelled=AtomicBoolean();private val closed=AtomicBoolean();private var lastObserved=created
        private var scopedActor=false
        override val nativeCapabilities get()=capabilities.copy(supportsMultiHop=scopedActor)
        suspend fun prepareScopedTeam(endpoint:ai.antigem.data.local.RustPublicServices.TeamMcpEndpoint?){
            val targetEndpoint=endpoint?:return
            val actor=targetEndpoint.headers.entries.firstOrNull{it.key.equals("X-Agclio-Team-Session",true)}?.value?:return
            val token=targetEndpoint.headers.entries.firstOrNull{it.key.equals("X-Agclio-Team-Token",true)}?.value?:return
            val runtime=checkNotNull(target.runtimeId);val generation=checkNotNull(target.connection?.generation)
            val probe=client.nativeAction(key,"team_scope_probe",extraHeaders=headers,runtimeId=runtime,prepareHostTransport=false).onFailure{if(it is CancellationException)throw it}.getOrNull() as? JsonObject ?: return
            if(probe.get("ready")?.jsonPrimitive?.booleanOrNull!=true||probe.str("runtimeId")!=runtime||probe.str("generation")!=generation)return
            val receipt=client.nativeAction(key,"team_scope_attach",buildJsonObject{put("actor",actor);put("actorToken",token)},headers,runtimeId=runtime,prepareHostTransport=false).getOrThrow() as? JsonObject ?: error("Missing Native Team receipt")
            check(receipt.get("attached")?.jsonPrimitive?.booleanOrNull==true&&receipt.str("sessionId")==id&&receipt.str("runtimeId")==runtime&&receipt.str("generation")==generation&&belongs(snapshot())){"OpenCode native Team receipt changed"}
            scopedActor=true
        }
        private fun belongs(s:SessionSnapshot)=binding.isLive()&&target.connection?.host?.isAlive==true&&s.key==key&&s.canonicalMeta.runtimeId==target.runtimeId
        private suspend fun snapshot()=client.snapshot(key,headers).getOrThrow().also{check(belongs(it));backend.client.verifyLocation(target)}
        private fun marker(s:SessionSnapshot)=(s.nativeExt as? JsonObject)?.get("openCodeTerminal") as? JsonObject
        private fun counter(s:SessionSnapshot)=marker(s)?.get("counter")?.jsonPrimitive?.longOrNull?:0L
        private suspend fun send(text:String,attachments:List<ChatAttachment>,mode:TeamDeliveryMode):Boolean{
            check(!cancelled.get()&&!closed.get());snapshot();val msgId=OpenCodeSessionFacade.newId("msg",descending=false)
            dispatch.dispatchSend(key,checkNotNull(target.runtimeId),JsonPrimitive(formatTeamPromptWithAttachments(text,attachments)),attachments.filter{it.isImage&&!it.base64.isNullOrBlank()}.map{it.toSessionAttachment()},buildJsonObject{put("id",msgId);put("directory",cwd)},extraHeaders=headers).getOrThrow()
            if(mode==TeamDeliveryMode.STEER)client.nativeAction(key,"inbox_update",buildJsonObject{put("itemId",msgId);put("delivery","steer")},headers).getOrThrow()
            return true
        }
        override suspend fun run(prompt:String,update:suspend(TeamSessionStatus)->Unit,onText:suspend(String)->Unit)=runWithAttachments(prompt,emptyList(),update,onText)
        override suspend fun runWithAttachments(prompt:String,attachments:List<ChatAttachment>,update:suspend(TeamSessionStatus)->Unit,onText:suspend(String)->Unit)=observe(update,onText){send(prompt,attachments,TeamDeliveryMode.QUEUE)}
        override suspend fun message(text:String,mode:TeamDeliveryMode)=messageWithAttachments(text,emptyList(),mode)
        override suspend fun messageWithAttachments(text:String,attachments:List<ChatAttachment>,mode:TeamDeliveryMode)=if(mode==TeamDeliveryMode.INTERRUPT)false else runCatching{send(text,attachments,mode)}.onFailure{if(it is CancellationException)throw it}.getOrDefault(false)
        override suspend fun awaitNextTurn(update:suspend(TeamSessionStatus)->Unit,onText:suspend(String)->Unit):NativeTeamOutcome?=if(cancelled.get()||closed.get()||!binding.isLive())null else observe(update,onText,null)
        override suspend fun queueAndObserveTurn(text:String,onText:suspend(String)->Unit)=queueAndObserveTurnWithAttachments(text,emptyList(),onText)
        override suspend fun queueAndObserveTurnWithAttachments(text:String,attachments:List<ChatAttachment>,onText:suspend(String)->Unit):NativeTeamOutcome?=if(cancelled.get()||closed.get()||!binding.isLive())null else observe({},onText){send(text,attachments,TeamDeliveryMode.QUEUE)}
        override suspend fun cancel():Boolean{if(closed.get()||!cancelled.compareAndSet(false,true))return false;return runCatching{snapshot();val r=dispatch.dispatchCancel(key,checkNotNull(target.runtimeId),headers).getOrThrow() as? JsonObject;r?.get("interrupted")?.jsonPrimitive?.booleanOrNull==true}.onFailure{if(it is CancellationException)throw it}.getOrDefault(false).also{if(!it)cancelled.set(false)}}
        override suspend fun close(){if(!closed.compareAndSet(false,true))return;scopedActor=false;client.nativeAction(key,"team_scope_release",extraHeaders=headers,runtimeId=target.runtimeId,prepareHostTransport=false).onFailure{if(it is CancellationException)throw it}}
        private suspend fun observe(update:suspend(TeamSessionStatus)->Unit,onText:suspend(String)->Unit,enqueue:(suspend()->Boolean)?):NativeTeamOutcome=coroutineScope{
            try{val now=snapshot();val initial=if(enqueue==null)lastObserved else now;check(now.bridgeEpoch==initial.bridgeEpoch);val baseline=counter(initial);val before=initial.messages.associate{it.id to it.text};var pending=enqueue;var outcome:NativeTeamOutcome?=null;var last=""
                repeat(2){if(outcome!=null)return@repeat;client.openStream(key).use{stream->val gap=MutableStateFlow(false);val watch=launch(start=CoroutineStart.UNDISPATCHED){stream.resyncRequests.collect{gap.value=true}}
                    try{if(pending!=null){val once=pending!!;pending=null;if(!once()){outcome=NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED);return@use}}
                        combine(stream.snapshot,stream.disconnect,gap){s,d,g->Triple(s,d,g)}.first{(s,d,g)->if(d!=null){outcome=NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED);true}else if(g)true else if(s==null)false else if(!belongs(s)||s.bridgeEpoch!=initial.bridgeEpoch){outcome=NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED);true}else{
                            val text=s.messages.filter{it.role=="assistant"&&before[it.id]!=it.text}.joinToString("\n"){it.text};if(text.isNotBlank()&&text!=last){last=text;onText(text)}
                            when(s.runState.phase){RunPhase.RUNNING,RunPhase.STARTING->update(TeamSessionStatus.RUNNING);RunPhase.WAITING_APPROVAL->update(if(s.pendingApprovals.any{it.kind.contains("form")||it.kind.contains("question")})TeamSessionStatus.WAITING_INPUT else TeamSessionStatus.WAITING_APPROVAL);RunPhase.CANCELLING->update(TeamSessionStatus.CANCEL_REQUESTED);else->Unit}
                            if(counter(s)>baseline){lastObserved=s;outcome=NativeTeamOutcome(when(marker(s)?.str("kind")){"completed"->TeamSessionStatus.COMPLETED;"cancelled"->TeamSessionStatus.CANCELLED;"failed"->TeamSessionStatus.FAILED;else->TeamSessionStatus.UNCONFIRMED},text);true}else false}}
                    }finally{watch.cancel()}}};outcome?:NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
            }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)}
        }
    }
}

private fun JsonObject.str(name:String):String?=(get(name) as? JsonPrimitive)?.contentOrNull
