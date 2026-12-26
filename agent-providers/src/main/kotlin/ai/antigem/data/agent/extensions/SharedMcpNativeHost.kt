package ai.antigem.data.agent.extensions

import android.content.Context
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.agy.*
import ai.antigem.data.agent.claude.*
import ai.antigem.data.agent.codex.*
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.local.*
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.session.*
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshExtensionsProtocol
import ai.antigem.protocol.dsh.DshSettingsOp
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject

/** Platform execution of an exact Rust-owned native projection. No grant or session ownership. */
suspend fun executeSharedMcpNative(context:Context,runtime:RuntimeEnvironment,profile:String,provider:String,intent:JSONObject,stillCurrent:()->Boolean):JSONObject {
    fun requireScope()=check(stillCurrent()&&!AuthPreferences.isRemoteEndpoint()&&AgentPersistentStorage.activeProfile(context)==profile){"Native MCP host scope changed"}
    val agent=AgentKind.valueOf(provider.uppercase(java.util.Locale.ROOT))
    fun reveal(record:JSONObject)=Json.decodeFromString<SharedMcpDefinition>(SharedMcpCatalogStore.revealGrantedRecords(JSONArray().put(record)).getJSONObject(0).toString()).also{it.validate()}
    val original=reveal(intent.getJSONObject("definition"));val replacement=intent.optJSONObject("replacement")?.let(::reveal)
    fun string(o:JSONObject,k:String)=o.optString(k).takeUnless{o.isNull(k)||it.isBlank()}
    val targetPath=string(intent,"targetPath");val workspace=string(intent,"workspace");val operation=intent.getString("operation");val enabling=intent.optBoolean("enabled")
    val names=listOf(original.nativeName,original.legacyNativeName).distinct()
    fun obj(value:JsonElement?)=value as? JsonObject
    fun observation(present:Boolean,matching:Boolean,removable:Boolean,name:String?,path:String?=null,enabled:Boolean?=null)=JSONObject().put("present",present).put("matching",matching).put("removable",removable).put("name",name?:JSONObject.NULL).put("path",path?:JSONObject.NULL).put("enabled",enabled?:JSONObject.NULL)
    data class Projection(val observation:JSONObject,val attach:suspend()->Unit,val detach:suspend()->Unit,val toggle:suspend()->Unit={error("Native MCP toggle unavailable")},val replace:suspend(SharedMcpDefinition)->Unit={error("Native MCP replacement unavailable")})
    suspend fun project(def:SharedMcpDefinition):Projection{
        requireScope()
        val selection=AcpPreferences.get(context).provider(AgentKind.AGY)
        val expected=nativeMcpConfig(def,agent,if(agent==AgentKind.AGY&&!def.remote&&selection==null)runtime.processEnvironmentDefaults()else emptyMap())
        fun named(entries:JsonObject?)=names.firstOrNull{entries?.containsKey(it)==true}
        fun matched(actual:JsonObject?)=actual!=null&&matchesMcpConfig(expected,actual)
        return when(agent){
            AgentKind.CODEX->{
                val binding=checkNotNull(RustCodexRuntime.existingBinding(context,runtime.id)?:RustCodexRuntime.bindForRuntime(context,runtime.id));check(binding.profile==profile&&binding.runtime.id==runtime.id)
                val client=CodexBridgeClient(context=context);val cfg=client.rpc("config/read",buildJsonObject{put("includeLayers",true)},binding=binding).getOrThrow().jsonObject
                val effective=obj(obj(cfg["config"])?.get("mcp_servers"));val user=(cfg["layers"] as? JsonArray).orEmpty().mapNotNull(::obj).singleOrNull{layer->val source=obj(layer["name"])?:return@singleOrNull false;source["type"]==JsonPrimitive("user")&&(source["profile"]==null||source["profile"]==JsonNull)&&(layer["disabledReason"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()}
                val saved=obj(obj(user?.get("config"))?.get("mcp_servers"));val name=named(effective);val candidate=name?.let{obj(effective?.get(it))};val savedCandidate=name?.let{obj(saved?.get(it))};val match=matched(savedCandidate)&&matched(candidate)
                val verify={requireScope();check(RustCodexRuntime.isActiveBinding(context,binding))}
                Projection(observation(name!=null,match,match,name),{writeMcpAtBinding(client,binding,def.nativeName,expected,requireAbsent=true,verify=verify).getOrThrow()},{writeMcpAtBinding(client,binding,checkNotNull(name),JsonNull,expectedExisting=checkNotNull(savedCandidate),verify=verify).getOrThrow()})
            }
            AgentKind.CLAUDE->{
                val response=ClaudeJson.decodeFromString<ClaudeMcpResponse>(checkNotNull(RustClaudeRuntime.read("mcp",targetRuntimeId=runtime.id,expectedProfile=profile)));check(response.success)
                val server=names.firstNotNullOfOrNull{name->response.servers.firstOrNull{it.name==name}};val match=server?.scope.equals("user",ignoreCase=true)&&matched(server?.config)
                suspend fun manage(op:String,args:JSONObject){requireScope();check(JSONObject(checkNotNull(RustClaudeRuntime.manage(op,args=args,targetRuntimeId=runtime.id,expectedProfile=profile))).optBoolean("success")){"Native Claude MCP operation failed"}}
                Projection(observation(server!=null,match,match,server?.name),{manage("mcp-add",JSONObject(ClaudeJson.encodeToString(ClaudeMcpAddRequest.serializer(),ClaudeMcpAddRequest(name=def.nativeName,transport=if(def.remote)"http"else"stdio",url=def.url,headers=def.headers,command=def.command.firstOrNull().orEmpty(),args=def.command.drop(1),env=def.env))))},{manage("mcp-remove",JSONObject().put("name",checkNotNull(server).name).put("scope","user"))})
            }
            AgentKind.OPENCODE->{
                val expectedJson=JSONObject(expected.toString());suspend fun inspect(name:String)=RustOpenCodeRuntime.config(context,"mcp.inspect",name,expectedJson,runtime.id)
                var found:String?=null;var matching=false
                for(name in names){val value=inspect(name);if(value.optBoolean("present")){found=name;matching=value.optBoolean("matching");break}}
                if(found==null&&operation!="detach"){
                    check(RuntimeEnvironments.current(context).id==runtime.id);val client=OpenCodeBridgeClient(context=context);val location=client.mcpLocation(null);check(location.runtimeId==runtime.id);val live=client.mcpList(location).getOrThrow();found=names.firstOrNull{name->live.any{it.name==name}}
                }
                suspend fun apply(name:String,enable:Boolean){requireScope();check(RustOpenCodeRuntime.config(context,"mcp.apply",name,JSONObject().put("enabled",enable).put("expected",expectedJson),runtime.id).optBoolean("success"))}
                Projection(observation(found!=null,matching,matching,found),{apply(def.nativeName,true)},{apply(checkNotNull(found),false)})
            }
            AgentKind.DSH->{
                check(DshLocalRuntime.ensureStarted(context,autoInstallIfMissing=false,userInitiated=true,runtimeId=runtime.id,stillRequested=stillCurrent).runtimeId==runtime.id)
                val client=AgclioSessionClient(baseUrlProvider={AuthPreferences.currentBridgeHttpUrl},requestAuthorizer={request->RustPublicServices.routeSharedBridge(request,RustPublicServices.sharedBridgeScope(),AgclioSessionClient.CAPABILITY)})
                val key=SessionKey(profile,ProviderId.DSH,"shared-mcp-settings")
                suspend fun call(action:String,params:JsonObject=JsonObject(emptyMap()))=client.nativeAction(key,action,params,runtimeId=runtime.id,mayDispatch=stillCurrent,prepareHostTransport=false).getOrThrow()
                val ns=DshExtensionsProtocol.decodeSettingsNamespaces(call("settings_describe")).single{it.ns=="mcp-manager"};val entries=obj(ns.value["servers"]);val name=named(entries);val candidate=name?.let{obj(obj(ns.user?.get("servers"))?.get(it))?:obj(entries?.get(it))};val match=ns.writable&&matched(candidate);val removable=match&&name!=null&&ns.base?.let{obj(it["servers"])?.containsKey(name)!=true}==true
                suspend fun mutate(op:DshSettingsOp){requireScope();check(ns.writable);val receipt=call("settings_mutate",buildJsonObject{put("ns",ns.ns);put("expectedRevision",checkNotNull(ns.revision));put("ops",JsonArray(listOf(op.toJson())))});check(DshExtensionsProtocol.decodeSettingsNamespace(receipt)?.revision!=null)}
                Projection(observation(name!=null,match,removable,name),{mutate(DshSettingsOp.Set(listOf("servers",def.nativeName),expected))},{mutate(DshSettingsOp.Unset(listOf("servers",checkNotNull(name))))})
            }
            AgentKind.AGY->{
                check(selection==null||selection.id=="agy"){"Custom ACP is not native AGY"}
                if(selection!=null){
                    val manager=AgyNativeConfigManager(context);val actualWorkspace=if(targetPath==null)workspace else{val global=manager.inspectHost(AgyNativeConfigKind.MCP,runtime.id);if(targetPath==global.path)null else{check(targetPath.endsWith("/.agents/mcp_config.json"));targetPath.removeSuffix("/.agents/mcp_config.json")}}
                    val before=manager.inspectHost(AgyNativeConfigTarget(AgyNativeConfigKind.MCP,workspace=actualWorkspace),runtime.id);check(targetPath==null||targetPath==before.path)
                    val entries=obj(validateNativeAgyConfig(before.kind,before.text)["mcpServers"]);val name=named(entries);val actual=name?.let{obj(entries?.get(it))};val match=matched(actual)&&(if(def.remote)actual?.get("url")==null else actual?.get("serverUrl")==null&&actual?.get("url")==null);val removable=match&&actual!=null&&JsonObject(actual-"disabled")==expected&&(actual["disabled"]==null||actual["disabled"] in listOf(JsonPrimitive(true),JsonPrimitive(false)))
                    val enabled=actual?.get("disabled")?.let{(it as? JsonPrimitive)?.booleanOrNull?.not()}?:true.takeIf{actual!=null&&actual["disabled"]==null}
                    suspend fun patch(path:List<String>,value:JsonElement?){requireScope();check(AcpPreferences.get(context).provider(AgentKind.AGY)?.id=="agy");manager.patchHost(before,path,value,runtime.id)}
                    Projection(observation(name!=null,match,removable,name,before.path,enabled),{patch(listOf("mcpServers",def.nativeName),expected)},{patch(listOf("mcpServers",checkNotNull(name)),null)},{patch(listOf("mcpServers",checkNotNull(name),"disabled"),JsonPrimitive(!enabling))},replace={next->requireScope();check(AcpPreferences.get(context).provider(AgentKind.AGY)?.id=="agy"&&next.id==def.id&&next.name==def.name&&next.remote==def.remote);val key=checkNotNull(name);var text=before.text;for((field,value) in nativeMcpConfig(next,agent))if(expected[field]!=value)text=AgyConfigPatch.change(before.kind,text,listOf("mcpServers",key,field),value);manager.saveHost(before,text,runtime.id)})
                }else{
                    check(RuntimeEnvironments.current(context).id==runtime.id&&workspace==null&&targetPath==null);check(LocalServerManager.prepareAgyChat(context,runtime.id)==runtime.id)
                    val hub=ai.antigem.data.remote.services.AgyHubPinnedOperation.capture(runtime.id)
                    val scopeCurrent={
                        stillCurrent()&&!AuthPreferences.isRemoteEndpoint()&&
                            AgentPersistentStorage.activeProfile(context)==profile&&
                            RuntimeEnvironments.current(context).id==runtime.id&&
                            AcpPreferences.get(context).provider(AgentKind.AGY)==null&&
                            runCatching { hub.verifyWorkspaceScope() }.isSuccess
                    }
                    val encoded=checkNotNull(IdeApiClient.getMcpConfig(scopeCurrent))
                    val before=Json.parseToJsonElement(encoded).jsonObject
                    val entries=obj(before["mcpServers"]);val name=named(entries);val match=matched(name?.let{obj(entries?.get(it))})
                    suspend fun update(enable:Boolean){
                        requireScope()
                        val next=entries.orEmpty().toMutableMap()
                        if(enable)next[def.nativeName]=expected else next.remove(checkNotNull(name))
                        check(IdeApiClient.saveMcpConfig(JsonObject(before+("mcpServers" to JsonObject(next))).toString(),
                            expectedContent=encoded,stillCurrent=scopeCurrent))
                        AgyHubClient().refreshMcpServers(stillCurrent=scopeCurrent).getOrElse { failure ->
                            if(failure is kotlinx.coroutines.CancellationException) throw failure
                            throw IllegalStateException("Native AGY MCP config was saved, but Hub refresh was not confirmed; reread before retrying",failure)
                        }
                    }
                    Projection(observation(name!=null,match,match,name),{update(true)},{update(false)})
                }
            }
        }
    }
    val before=project(original);if(operation=="observe")return before.observation
    check(string(before.observation,"path")==string(intent,"expectedPath")&&string(before.observation,"name")==string(intent,"expectedName")){"Native MCP scope changed"}
    when(operation){"attach"->{check(!before.observation.optBoolean("present"));before.attach()};"detach"->{check(before.observation.optBoolean("present")&&before.observation.optBoolean("matching")&&before.observation.optBoolean("removable"));before.detach()};"toggle"->{check(before.observation.optBoolean("matching"));before.toggle()};"replace"->{check(before.observation.optBoolean("matching"));before.replace(checkNotNull(replacement))};else->error("Unknown native MCP intent")}
    requireScope();return project(if(operation=="replace")checkNotNull(replacement)else original).observation
}
