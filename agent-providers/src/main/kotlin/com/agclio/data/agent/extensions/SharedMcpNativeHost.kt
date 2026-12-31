package com.agclio.data.agent.extensions

import android.content.Context
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.agy.*
import com.agclio.data.agent.claude.*
import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.local.*
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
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
    val targetPath=string(intent,"targetPath");val workspace=string(intent,"workspace");val operation=intent.getString("operation");val enabling=intent.optBoolean("enabled");val reconcileBuiltin=intent.optBoolean("reconcileBuiltin")
    val names=listOf(original.nativeName,original.legacyNativeName).distinct()
    fun obj(value:JsonElement?)=value as? JsonObject
    fun observation(present:Boolean,matching:Boolean,removable:Boolean,name:String?,path:String?=null,enabled:Boolean?=null,coveredNative:Boolean=false)=JSONObject().put("present",present).put("matching",matching).put("removable",removable).put("name",name?:JSONObject.NULL).put("path",path?:JSONObject.NULL).put("enabled",enabled?:JSONObject.NULL).put("coveredNative",coveredNative)
    data class Projection(val observation:JSONObject,val attach:suspend()->Unit,val detach:suspend()->Unit,val toggle:suspend()->Unit={error("Native MCP toggle unavailable")},val replace:suspend(SharedMcpDefinition)->Unit={error("Native MCP replacement unavailable")})
    suspend fun project(def:SharedMcpDefinition, afterWrite:Boolean=false):Projection{
        requireScope()
        val selection=AcpPreferences.get(context).provider(AgentKind.AGY)
        val expected=nativeMcpConfig(def,agent,if(agent==AgentKind.AGY&&!def.remote&&selection==null)runtime.processEnvironmentDefaults()else emptyMap())
        fun named(entries:JsonObject?)=names.firstOrNull{entries?.containsKey(it)==true}
        fun matched(actual:JsonObject?)=actual!=null&&matchesMcpConfig(expected,actual)
        val workflow=workflowBuiltinName(def.id,def.name)!=null
        fun covered(actual:JsonObject?)=matchesWorkflowBuiltinCoverage(def,expected,actual)
        fun sameEndpoint(actual:JsonObject?)=workflow&&actual!=null&&actual[if(agent==AgentKind.AGY)"serverUrl" else "url"]==expected[if(agent==AgentKind.AGY)"serverUrl" else "url"]
        fun removable(actual:JsonObject?,matching:Boolean)=matching&&(!workflow||covered(actual))
        return when(agent){
            AgentKind.CODEX->error("Codex shared MCP uses the native Rust transaction")
            AgentKind.CLAUDE->{
                val response=ClaudeJson.decodeFromString<ClaudeMcpResponse>(checkNotNull(RustClaudeRuntime.read("mcp",targetRuntimeId=runtime.id,expectedProfile=profile)));check(response.success)
                val server=names.firstNotNullOfOrNull{name->response.servers.firstOrNull{it.name==name}}
                val external=if(server==null)response.servers.firstOrNull{it.scope.equals("user",ignoreCase=true)&&sameEndpoint(it.config)}else null
                val match=server?.scope.equals("user",ignoreCase=true)&&matched(server?.config)
                suspend fun manage(op:String,args:JSONObject){requireScope();check(JSONObject(checkNotNull(RustClaudeRuntime.manage(op,args=args,targetRuntimeId=runtime.id,expectedProfile=profile))).optBoolean("success")){"Native Claude MCP operation failed"}}
                Projection(observation(server!=null||external!=null,match,removable(server?.config,match),server?.name?:external?.name,coveredNative=covered(external?.config)||match&&covered(server?.config)),{manage("mcp-add",JSONObject(ClaudeJson.encodeToString(ClaudeMcpAddRequest.serializer(),ClaudeMcpAddRequest(name=def.nativeName,transport=if(def.remote)"http"else"stdio",url=def.url,headers=def.headers,command=def.command.firstOrNull().orEmpty(),args=def.command.drop(1),env=def.env))))},{manage("mcp-remove",JSONObject().put("name",checkNotNull(server).name).put("scope","user"))})
            }
            AgentKind.OPENCODE->error("OpenCode shared MCP uses the native Rust transaction")
            AgentKind.DSH->error("DSH shared MCP uses the native Rust transaction")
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
                    val hub=com.agclio.data.remote.services.AgyHubPinnedOperation.capture(runtime.id)
                    val scopeCurrent={
                        stillCurrent()&&!AuthPreferences.isRemoteEndpoint()&&
                            AgentPersistentStorage.activeProfile(context)==profile&&
                            RuntimeEnvironments.current(context).id==runtime.id&&
                            AcpPreferences.get(context).provider(AgentKind.AGY)==null&&
                            runCatching { hub.verifyWorkspaceScope() }.isSuccess
                    }
                    var encoded=checkNotNull(IdeApiClient.getMcpConfig(scopeCurrent))
                    var entries=obj(Json.parseToJsonElement(encoded).jsonObject["mcpServers"])
                    val browser=def.id==WEB_PREVIEW_BUILTIN_ID&&def.name==WEB_PREVIEW_MCP_NAME
                    val service=com.agclio.data.remote.services.AgyMcpService.instance
                    // The canonical cold-launch row is not a catalog grant. Rotate only its exact
                    // device-owned listener address, instead of attaching a second server.
                    val rotateColdBrowser = reconcileBuiltin && !afterWrite && browser && named(entries)==null &&
                        canRotateCanonicalBrowser(obj(entries?.get(WEB_PREVIEW_MCP_NAME)), expected)
                    if (rotateColdBrowser) {
                        service.editConfig("set", WEB_PREVIEW_MCP_NAME, JSONObject(expected.toString()),
                            expectedContent=encoded,stillCurrent=scopeCurrent,requireLiveOwner=true).getOrThrow()
                        encoded=checkNotNull(IdeApiClient.getMcpConfig(scopeCurrent))
                        entries=obj(Json.parseToJsonElement(encoded).jsonObject["mcpServers"])
                    }
                    val name=named(entries);val actual=name?.let{obj(entries?.get(it))}
                    fun coldBrowserCovered(actual:JsonObject?)=browser&&actual==expected
                    val external=if(name==null)entries?.entries?.firstOrNull{(key,value)->
                        sameEndpoint(obj(value))||key==WEB_PREVIEW_MCP_NAME&&coldBrowserCovered(obj(value))} else null
                    val match=matched(actual)
                    val observedName=name?:external?.key
                    // A matching disk entry does not establish that the current Hub has loaded its tools.
                    val live = if(reconcileBuiltin && observedName!=null && (match||covered(obj(external?.value))||coldBrowserCovered(obj(external?.value)))) {
                        confirmAgyBuiltinMcpTools(setOf(observedName), def.url, scopeCurrent,
                            read={service.getMcpServerStates(stillCurrent=scopeCurrent).getOrThrow()},
                            refresh=if(afterWrite || rotateColdBrowser) null else { serverName ->
                                service.refreshMcpServers(serverName=serverName,stillCurrent=scopeCurrent).getOrThrow()
                            }).also { check(scopeCurrent()) }
                    }else null
                    suspend fun update(enable:Boolean){
                        requireScope()
                        com.agclio.data.remote.services.AgyMcpService.instance.editConfig(
                            if(enable)"set" else "remove",if(enable)def.nativeName else checkNotNull(name),
                            value=if(enable)JSONObject(expected.toString())else null,
                            expectedContent=encoded,stillCurrent=scopeCurrent,requireLiveOwner=reconcileBuiltin).getOrThrow()
                    }
                    Projection(observation(name!=null||external!=null,match,removable(actual,match),observedName,enabled=live,coveredNative=covered(obj(external?.value))||covered(actual)||coldBrowserCovered(obj(external?.value))),{update(true)},{update(false)})
                }
            }
        }
    }
    val before=project(original);if(operation=="observe")return before.observation
    check(string(before.observation,"path")==string(intent,"expectedPath")&&string(before.observation,"name")==string(intent,"expectedName")){"Native MCP scope changed"}
    when(operation){"attach"->{check(!before.observation.optBoolean("present"));before.attach()};"detach"->{check(before.observation.optBoolean("present")&&before.observation.optBoolean("matching")&&before.observation.optBoolean("removable"));before.detach()};"toggle"->{check(before.observation.optBoolean("matching"));before.toggle()};"replace"->{check(before.observation.optBoolean("matching"));before.replace(checkNotNull(replacement))};else->error("Unknown native MCP intent")}
    requireScope();return project(if(operation=="replace")checkNotNull(replacement)else original,afterWrite=true).observation
}
