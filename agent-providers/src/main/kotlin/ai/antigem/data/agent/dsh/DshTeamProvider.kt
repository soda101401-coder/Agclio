package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.team.*
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.RustLocalBridge
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.*
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
    private fun dispatch(host:RustLocalBridge.Session)=TeamControlClient(baseUrlProvider={host.baseUrl},headersProvider={mapOf(host.authHeaderName to "1")},readTimeoutSeconds=150)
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
        val created=client.createSession(binding.profile,ProviderId.DSH,buildJsonObject{put("runtimeId",binding.runtime.id);put("cwd",cwd);if(model.isNotBlank())put("model",model);put("dshDraft",buildJsonObject{put("permissionPreset",if(request.readOnly||request.dotImMode)"read-only" else "workspace-write");preset?.let{put("agentPreset",it)};if(model.isNotBlank()){put("reasoningModel",model);request.reasoningEffort?.let{put("reasoningEffort",it)}}})}).getOrThrow()
        val owner=(created.nativeExt as? JsonObject)?.get("dshOwner") as? JsonObject?:error("DSH returned no native owner");val generation=owner.str("generation")?.takeIf(String::isNotBlank)?:error("DSH returned no native generation")
        val child=Child(client,dispatch(host),created,binding.runtime.id,generation,{current(binding)===host},capabilities,request.teamMcpEndpoint)
        check(child.belongs(created)&&created.key.profile==binding.profile&&created.key.provider==ProviderId.DSH&&created.key.conversationId.isNotBlank())
        try{if(request.isolatedDotBranch||request.dotImMode)DotIsolatedSessionRegistry.get(app).register(child.id);child.prepareScopedTeam();return child}catch(failure:Exception){withContext(NonCancellable){runCatching{child.close()}.exceptionOrNull()?.let(failure::addSuppressed)};throw failure}
    }
    private class Child(private val client:AgclioSessionClient,private val dispatch:TeamControlClient,created:SessionSnapshot,private val runtimeId:String,private val generation:String,private val live:()->Boolean,private val baseCapabilities:TeamProviderCapabilities,private val endpoint:RustPublicServices.TeamMcpEndpoint?):NativeTeamChild{
        private val key=created.key;override val id=key.conversationId;override val nativeOwner=TeamNativeOwner(key.profile,key.provider.wire,key.conversationId,runtimeId,generation=generation);private val closed=AtomicBoolean();private val cancelled=AtomicBoolean();private var lastObserved=created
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
            val receipt=dispatch.dispatchSend(key,generation,JsonPrimitive(formatTeamPromptWithAttachments(text,attachments)),attachments.filter{it.isImage&&!it.base64.isNullOrBlank()}.map{it.toSessionAttachment()},buildJsonObject{put("mode",if(mode==TeamDeliveryMode.STEER)"steer" else "queue");put("generation",generation)}).getOrThrow() as? JsonObject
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
        private suspend fun observe(update:suspend(TeamSessionStatus)->Unit,onText:suspend(String)->Unit,enqueue:(suspend()->Boolean)?):NativeTeamOutcome=coroutineScope{
            try{if(!live()||closed.get()||cancelled.get())return@coroutineScope NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED);val now=snapshot();val initial=if(enqueue==null)lastObserved else now;check(initial.bridgeEpoch==now.bridgeEpoch);val before=initial.messages.associate{it.id to it.text};val baseline=counter(initial)
                fun reply(s:SessionSnapshot):String{val changed=s.messages.filter{it.role=="assistant"&&before[it.id]!=it.text};val durable=changed.filter{(it.meta as? JsonObject)?.str("type") in setOf("message/assistant","assistant/message")};return (durable.ifEmpty{changed}).joinToString("\n"){it.text}}
                var pending=enqueue;var result:NativeTeamOutcome?=null;var lastText=""
                repeat(2){if(result!=null)return@repeat;client.openStream(key).use{stream->val resync=MutableStateFlow(false);val watch=launch(start=CoroutineStart.UNDISPATCHED){stream.resyncRequests.collect{resync.value=true}}
                    try{if(pending!=null){val once=pending!!;pending=null;if(!once()){result=NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED);return@use}}
                        combine(stream.snapshot,stream.disconnect,resync){s,d,r->Triple(s,d,r)}.first{(s,d,r)->if(d!=null){result=NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED);true}else if(r)true else if(s==null)false else if(!belongs(s)||s.bridgeEpoch!=initial.bridgeEpoch){result=NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED);true}else{
                            val text=reply(s);if(text.isNotBlank()&&text!=lastText){lastText=text;onText(text)}
                            when(s.runState.phase){RunPhase.RUNNING,RunPhase.STARTING->update(TeamSessionStatus.RUNNING);RunPhase.WAITING_APPROVAL->update(if(s.pendingApprovals.any{it.kind=="dsh_question"})TeamSessionStatus.WAITING_INPUT else TeamSessionStatus.WAITING_APPROVAL);RunPhase.CANCELLING->update(TeamSessionStatus.CANCEL_REQUESTED);else->Unit}
                            if(counter(s)>baseline){lastObserved=s;result=NativeTeamOutcome(when(marker(s)?.str("kind")){"completed"->TeamSessionStatus.COMPLETED;"cancelled"->TeamSessionStatus.CANCELLED;"failed"->TeamSessionStatus.FAILED;else->TeamSessionStatus.UNCONFIRMED},text);true}else false}}
                    }finally{watch.cancel()}}};result?:NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
            }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)}
        }
    }
}
