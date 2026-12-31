package com.agclio.data.agent.extensions

import android.content.Context
import com.agclio.data.local.SharedMcpCatalogStore
import com.agclio.data.agent.agy.AgyMcpManager
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.claude.ClaudeConfigManager
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.data.agent.dsh.DshChatBackend
import com.agclio.data.agent.opencode.OpenCodeSessionFacade
import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable
data class SharedMcpTargetScope(val profile:String,val runtimeId:String,val provider:String,val workspace:String?=null,val enabled:Boolean=true)
data class SharedMcpTarget(val provider:String,val workspace:String?=null)
data class SharedMcpScope(val profile:String,val runtimeId:String,val runtimeLabel:String,val targets:List<SharedMcpTarget>,val defaultTargets:List<SharedMcpTarget>)
data class SharedMcpTargetReceipt(val provider:String,val workspace:String?,val state:String,val enabled:Boolean?,val error:String?)
data class SharedMcpBatchResult(val results:List<SharedMcpTargetReceipt>)
data class SharedMcpImportResult(val completed:List<Pair<String,SharedMcpBatchResult>>,val uncertain:String?=null,val notAttempted:List<String> = emptyList(),val conflict:Boolean=false)

internal const val WEB_PREVIEW_BUILTIN_ID = "f418162530144069bc0b5933a3247ea2"
internal const val VIDEO_BUILTIN_ID = "faa251600787472fa5d342fbbf9c9643"
internal const val NOVEL_BUILTIN_ID = "00158c259e5743aeb1b6a8dccce0509f"
internal fun workflowBuiltinName(id:String,name:String):String? = when {
    id == VIDEO_BUILTIN_ID && name == "agclio-video" -> name
    id == NOVEL_BUILTIN_ID && name == "agclio-novel-memory" -> name
    else -> null
}

enum class BuiltinMcpCapability { WEB_PREVIEW, NOVEL_MEMORY, VIDEO_STUDIO }

/** Resolves the user-facing app built-in capability behind an internal managed MCP definition, if any. */
fun builtinMcpCapabilityFor(name: String, url: String = "", id: String = ""): BuiltinMcpCapability? {
    val loopback = url.startsWith("http://127.0.0.1:") || url.startsWith("http://localhost:")
    return when {
        id == WEB_PREVIEW_BUILTIN_ID ||
            name == WEB_PREVIEW_MCP_NAME ||
            name == "agclio_${WEB_PREVIEW_MCP_NAME.take(12)}_${WEB_PREVIEW_BUILTIN_ID.take(12)}" ||
            (loopback && url.endsWith("/web-preview")) -> BuiltinMcpCapability.WEB_PREVIEW
        id == NOVEL_BUILTIN_ID ||
            name == AGCLIO_NOVEL_MEMORY_MCP_NAME ||
            (loopback && url.endsWith("/api/mcp/novel-memory")) -> BuiltinMcpCapability.NOVEL_MEMORY
        id == VIDEO_BUILTIN_ID ||
            name == AGCLIO_VIDEO_MCP_NAME ||
            (loopback && url.endsWith("/api/mcp/video")) -> BuiltinMcpCapability.VIDEO_STUDIO
        else -> null
    }
}

/** True for app-managed internal MCP endpoints that are auto-reconciled in the background. */
fun isAppManagedBuiltinMcp(name: String, url: String = "", id: String = ""): Boolean {
    if (workflowBuiltinName(id, name) != null) return true
    if (id == WEB_PREVIEW_BUILTIN_ID && name == WEB_PREVIEW_MCP_NAME) return true
    val loopback = url.startsWith("http://127.0.0.1:") || url.startsWith("http://localhost:")
    if (loopback) {
        if (name == WEB_PREVIEW_MCP_NAME && url.endsWith("/web-preview")) return true
        if (name == AGCLIO_VIDEO_MCP_NAME && url.endsWith("/api/mcp/video")) return true
        if (name == AGCLIO_NOVEL_MEMORY_MCP_NAME && url.endsWith("/api/mcp/novel-memory")) return true
    }
    return name in setOf(WEB_PREVIEW_MCP_NAME, AGCLIO_VIDEO_MCP_NAME, AGCLIO_NOVEL_MEMORY_MCP_NAME) ||
        name == "agclio_${WEB_PREVIEW_MCP_NAME.take(12)}_${WEB_PREVIEW_BUILTIN_ID.take(12)}"
}

@Serializable
data class SharedMcpDefinition(
    val name: String,
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val command: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val id: String = UUID.randomUUID().toString().replace("-", ""),
    val assignments: Set<String> = emptySet(),
    val targetScopes: List<SharedMcpTargetScope> = emptyList()
) {
    val remote: Boolean get() = url.isNotBlank()
    val isAppManagedBuiltin: Boolean get() = isAppManagedBuiltinMcp(name, url, id)
    val builtinCapability: BuiltinMcpCapability? get() = builtinMcpCapabilityFor(name, url, id)
    /** Native MCP name shared by every provider; DSH accepts at most 32 characters. */
    val nativeName: String get() = workflowBuiltinName(id,name) ?: ("agclio_" + name.take(12) + "_" + id.take(12))
    /** Older long native names stay readable so existing native assignments remain attached. */
    internal val legacyNativeName: String get() = workflowBuiltinName(id,name) ?: ("agclio_" + name.take(32) + "_" + id.take(12))

    internal fun validate() {
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")))
        require(id.matches(Regex("[a-f0-9]{32}")))
        require(if (remote) {
            val uri = URI(url)
            uri.scheme in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null && command.isEmpty() && env.isEmpty()
        } else command.isNotEmpty() && command.first().isNotBlank() && headers.isEmpty())
    }
}

enum class SharedMcpState { OFF, ASSIGNED, PENDING_SESSION, MISSING, CONFLICT, UNAVAILABLE }

data class SharedMcpReadOwner(val scope: String, val runtimeId: String?, val profile: String, val enabledAgents: Set<AgentKind>, val agyAcp: String?, val workspace: String?)

data class SharedMcpSnapshot(
    val definitions: List<SharedMcpDefinition>,
    val states: Map<String, Map<AgentKind, SharedMcpState>>,
    val nativeAgyEnabled: Map<String, Boolean?> = emptyMap(),
    val editable: Set<String> = emptySet(),
    val nativeAgyScope: Boolean = false,
    val acpAssigned: Set<String> = emptySet(),
    val acpAvailable: Boolean = false,
)

/** Shared MCP interface client. Registry mutation, assignment policy and verification are Rust-owned. */
class SharedMcpManager(context:Context,private val agy:AgyMcpManager,private val claude:ClaudeConfigManager?,private val codex:CodexSessionFacade?,private val openCode:OpenCodeSessionFacade?,private val enabledAgents:Set<AgentKind>,private val dsh:DshChatBackend?=null){
    private val app=context.applicationContext
    private val json=Json{ignoreUnknownKeys=false;encodeDefaults=true}
    fun readOwner(workspace: String? = null): SharedMcpReadOwner {
        val runtime = if (AuthPreferences.isRemoteEndpoint()) null else RuntimeEnvironments.current(app)
        val scope = RustPublicServices.sharedBridgeScope() +
            (runtime?.let { "\u0000" + RustPublicServices.memoryScope(it.id) + "\u0000" + LinuxEnvironmentManager.executorChanges.value } ?: "")
        return SharedMcpReadOwner(scope, runtime?.id, runCatching { SharedMcpCatalogStore.currentProfile(app) }.getOrDefault("unavailable") + "\u0000" + AgentPersistentStorage.activeProfile(app),
            enabledAgents.toSet(), AcpPreferences.get(app).provider(AgentKind.AGY)?.id, workspace)
    }

    private fun scopeId():String{check(!AuthPreferences.isRemoteEndpoint()){"Shared MCP assignment requires local runtime"};return RuntimeEnvironments.current(app).id}
    private fun checkScope(scope:String){check(scopeId()==scope){"Agent runtime changed; reopen shared MCP settings"}}
    private fun agyAcpSelected()=AcpPreferences.get(app).provider(AgentKind.AGY)?.id=="agy"
    private fun agyOtherAcpSelected()=AcpPreferences.get(app).provider(AgentKind.AGY)?.let{it.id!="agy"}==true
    private fun profileScope(scope:String)=com.agclio.data.local.AgentPersistentStorage.activeProfile(app).let{if(it=="default")scope else "profile:$it@$scope"}
    private fun nativeOnlyInScope(def:SharedMcpDefinition,scope:String)=def.assignments.isNotEmpty()&&def.assignments.all{it.startsWith("${profileScope(scope)}|AGY|native|")}
    internal fun assignedAgents(def:SharedMcpDefinition):Set<AgentKind> = AgentKind.entries.filter{agent->def.assignments.any{it.split('|').getOrNull(1)==agent.name}}.toSet()
    /** Existing phone-only preset never writes shared registry/native config here; detect a true native provision. */
    internal suspend fun hasOtherPhoneBinding(agent:AgentKind,def:SharedMcpDefinition):Boolean=withContext(Dispatchers.IO){mutex.withLock{
        try{
            val scope=scopeId()
            val entries:Map<String,JsonObject?> = when(agent){
                AgentKind.AGY->{val raw=checkNotNull(IdeApiClient.getMcpConfig());(Json.parseToJsonElement(raw.ifBlank{"{}"}).jsonObject["mcpServers"] as? JsonObject).orEmpty().mapValues{it.value as? JsonObject}}
                AgentKind.CLAUDE->checkNotNull(claude).nativeMcpServers(scope).associate{it.name to it.config}
                AgentKind.CODEX->checkNotNull(codex).configuredMcpServers().getOrThrow().mapValues{it.value as? JsonObject}
                AgentKind.OPENCODE->checkNotNull(openCode).client.mcpList().getOrThrow().associate{it.name to it.config}
                AgentKind.DSH->checkNotNull(dsh).configuredMcpServers().getOrThrow()
            };checkScope(scope);entries.any{(name,config)->name!=def.nativeName&&name!=def.legacyNativeName&&config?.let{hasPhoneMcpBinding(it,def)||agent==AgentKind.AGY&&canRotateCanonicalPhone(name,it,def)}==true}
        }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){false}
    }}
    suspend fun snapshot(agyWorkspace:String?=null,definitionName:String?=null):SharedMcpSnapshot=withContext(Dispatchers.IO){mutex.withLock{
        val snap=SharedMcpCatalogStore.read(app);val defs=decodeCatalog(snap.content).filter{definitionName==null||it.name==definitionName};if(defs.isEmpty())return@withLock SharedMcpSnapshot(defs,emptyMap())
        val scope=if(!AuthPreferences.isRemoteEndpoint())scopeId()else null
        val byAgent=if(scope==null)emptyMap()else coroutineScope{
            AgentKind.entries.associateWith{agent->async{
                if(agent !in enabledAgents||(agent==AgentKind.AGY&&agyOtherAcpSelected()))emptyMap()
                else try{
                    val provider=agent.name.lowercase(java.util.Locale.ROOT)
                    val workspace=agyWorkspace.takeIf{agent==AgentKind.AGY&&agyAcpSelected()}
                    SharedMcpCatalogStore.nativeInspectBatch(app,snap,defs.map{it.id},provider,scope,workspace)
                        ?: defs.associate{def->def.id to try{
                            SharedMcpCatalogStore.native(app,snap,"inspect",def.id,provider,scope,workspace=workspace)
                        }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){null}}
                }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){emptyMap()}
            }}.mapValues{it.value.await()}
        }
        if(scope!=null)checkScope(scope);val agyRows=defs.associate{it.id to byAgent[AgentKind.AGY]?.get(it.id)}
        SharedMcpSnapshot(defs,defs.associate{def->def.id to AgentKind.entries.associateWith{agent->byAgent[agent]?.get(def.id)?.optString("state")?.let{runCatching{SharedMcpState.valueOf(it)}.getOrNull()}?:SharedMcpState.UNAVAILABLE}},
            nativeAgyEnabled=agyRows.mapValues{(_,v)->v?.takeUnless{it.isNull("enabled")}?.optBoolean("enabled")},editable=defs.filter{it.assignments.isEmpty()||(scope!=null&&agyAcpSelected()&&nativeOnlyInScope(it,scope))}.map{it.id}.toSet(),nativeAgyScope=agyRows.values.any{it?.optBoolean("nativeScope")==true},acpAssigned=if(scope==null)emptySet()else defs.filter{genericAcpAssigned(it,scope,com.agclio.data.local.AgentPersistentStorage.activeProfile(app))}.map{it.id}.toSet(),acpAvailable=scope!=null)
    }}
    /** The visible selection is pinned, and native preparation is always revalidated by Rust. */
    fun activationScope(agyWorkspace:String?=null,remote:Boolean=true):SharedMcpScope {
        val runtime=RuntimeEnvironments.current(app)
        val profile=SharedMcpCatalogStore.currentProfile(app)
        val label=RuntimeEnvironments.independentDistro(runtime)?.title ?: runtime.id.substringAfterLast(':')
        val native=if(!AuthPreferences.isRemoteEndpoint()&&runtime.isInstalled&&(remote||runtime.supportsStdio)) {
            AgentKind.entries.filter{it in enabledAgents}.filter{agent->when(agent){
                AgentKind.AGY -> !agyOtherAcpSelected()
                AgentKind.CLAUDE -> claude!=null
                AgentKind.CODEX -> codex!=null
                AgentKind.OPENCODE -> openCode!=null
                AgentKind.DSH -> dsh!=null
            }}.map{agent->SharedMcpTarget(agent.name.lowercase(java.util.Locale.ROOT),agyWorkspace.takeIf{agent==AgentKind.AGY&&agyAcpSelected()})}
        } else emptyList()
        // A generic ACP grant is not a connection or a native provider assignment. Its actual
        // capabilities are negotiated at session start, so do not preselect it on the user's behalf.
        val acp=if(!AuthPreferences.isRemoteEndpoint()&&runtime.isInstalled&&runtime.supportsStdio)listOf(SharedMcpTarget("acp"))else emptyList()
        return SharedMcpScope(profile,runtime.id,label,native+acp,native)
    }
    private fun remembered(definition:SharedMcpDefinition,scope:SharedMcpScope,activeOnly:Boolean):List<SharedMcpTarget> =
        definition.targetScopes.filter{it.profile==scope.profile&&it.runtimeId==scope.runtimeId&&(!activeOnly||it.enabled)}.map{SharedMcpTarget(it.provider,it.workspace)}
    private fun actualTargets(definition:SharedMcpDefinition,scope:SharedMcpScope):List<SharedMcpTarget> {
        val prefix=if(scope.profile=="default")scope.runtimeId else "profile:${scope.profile}@${scope.runtimeId}"
        return buildList {
            for(agent in AgentKind.entries){
                val provider=agent.name.lowercase(java.util.Locale.ROOT)
                val key="$prefix|${agent.name}"
                if(key in definition.assignments)add(SharedMcpTarget(provider))
                if(agent==AgentKind.AGY){
                    val nativePrefix="$key|native|"
                    definition.assignments.filter{it.startsWith(nativePrefix)}.forEach{assignment->
                        val path=assignment.removePrefix(nativePrefix)
                        val workspace=if(path.startsWith('/')&&path.endsWith("/.agents/mcp_config.json"))path.removeSuffix("/.agents/mcp_config.json") else null
                        if(workspace!=null||path.startsWith('/')&&path.endsWith("/.gemini/config/mcp_config.json"))add(SharedMcpTarget(provider,workspace))
                    }
                    // Legacy generic AGY ACP grant remains visible but never widened. Native
                    // attach/detach still requires the actual original owner/readback in Rust.
                    if(scope.profile=="default"&&"${scope.runtimeId}|AGY|acp" in definition.assignments)add(SharedMcpTarget(provider))
                }
            }
            if(genericAcpAssigned(definition,scope.runtimeId,scope.profile))add(SharedMcpTarget("acp"))
        }.distinct()
    }
    fun ownedTargets(definition:SharedMcpDefinition,scope:SharedMcpScope):List<SharedMcpTarget> =
        (remembered(definition,scope,false)+actualTargets(definition,scope)).distinct()
    fun activeTargets(definition:SharedMcpDefinition,scope:SharedMcpScope):List<SharedMcpTarget> =
        (remembered(definition,scope,true)+actualTargets(definition,scope)).distinct()
    private fun requireActivationScope(scope:SharedMcpScope){
        check(!AuthPreferences.isRemoteEndpoint()&&RuntimeEnvironments.current(app).id==scope.runtimeId&&SharedMcpCatalogStore.currentProfile(app)==scope.profile){"MCP scope changed; reopen settings"}
    }
    private fun decodeBatch(result:org.json.JSONObject):SharedMcpBatchResult {
        val rows=result.getJSONArray("results")
        return SharedMcpBatchResult((0 until rows.length()).map{index->
            val row=rows.getJSONObject(index)
            SharedMcpTargetReceipt(row.getString("provider"),row.optString("workspace").takeUnless{row.isNull("workspace")||it.isBlank()},row.getString("state"),
                row.optBoolean("enabled").takeUnless{row.isNull("enabled")},row.optString("error").takeUnless{row.isNull("error")||it.isBlank()})
        })
    }
    private fun targetsJson(targets:List<SharedMcpTarget>):org.json.JSONArray=org.json.JSONArray().also{array->
        targets.forEach{target->array.put(org.json.JSONObject().put("provider",target.provider).put("workspace",target.workspace?:org.json.JSONObject.NULL))}
    }

    /** Bridge credentials are sealed on Android; registration, diff and receipts stay in Rust. */
    internal suspend fun reconcileBuiltin(
        name: String,
        builtinId: String,
        url: String,
        headers: Map<String, String>,
        readyAgents: Set<AgentKind>,
    ): Boolean = withContext(Dispatchers.IO) { mutex.withLock {
        val owner = readOwner()
        val runtimeId = owner.runtimeId ?: return@withLock true
        val profile = SharedMcpCatalogStore.currentProfile(app)
        val snapshot = SharedMcpCatalogStore.read(app)
        check(readOwner() == owner) { "Built-in MCP scope changed" }
        val current = decodeCatalog(snapshot.content).firstOrNull { it.name.equals(name, ignoreCase = true) }
        val definition = when {
            current != null && current.url == url && current.headers == headers -> null
            else -> SharedMcpDefinition(name = name, url = url, headers = headers,
                id = current?.id ?: builtinId)
        }
        val id = definition?.id ?: checkNotNull(current).id
        val targets = buildList {
            // The caller supplies ready native targets. Session-scoped tools use their own transport.
            // AGY native workspace projection is not an app-global Hub registration.
            readyAgents.intersect(enabledAgents).forEach { agent ->
                if (agent != AgentKind.AGY || owner.agyAcp == null) {
                    add(SharedMcpTarget(agent.name.lowercase(java.util.Locale.ROOT)))
                }
            }
            add(SharedMcpTarget("acp"))
        }
        val agyEpoch = if (AgentKind.AGY in readyAgents && owner.agyAcp == null) {
            LocalServerManager.agyHubPreviewStatus.value.let { Triple(it.hostGeneration,it.generation,it.accountRevision) }
        } else null
        val ownerEpoch = java.security.MessageDigest.getInstance("SHA-256")
            .digest((owner.scope + '\u0000' + owner.agyAcp.orEmpty() + '\u0000' + agyEpoch).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 0xff) }
        val result = SharedMcpCatalogStore.manage(app, snapshot, profile, runtimeId,
            "reconcileBuiltin", id, targetsJson(targets),
            definition?.let { org.json.JSONObject(json.encodeToString(it)) }, ownerEpoch = ownerEpoch)
        check(readOwner() == owner && (agyEpoch == null || LocalServerManager.agyHubPreviewStatus.value.let {
            Triple(it.hostGeneration,it.generation,it.accountRevision) == agyEpoch
        })) { "Built-in MCP scope changed" }
        decodeBatch(result).results.all { it.enabled != false && it.state in setOf("ASSIGNED","NEXT_SESSION","NATIVE_PRESENT") }
    }}

    suspend fun addAndEnable(definition:SharedMcpDefinition,scope:SharedMcpScope,targets:List<SharedMcpTarget>):SharedMcpBatchResult=withContext(Dispatchers.IO){mutex.withLock{
        requireActivationScope(scope);definition.validate();check(definition.assignments.isEmpty()&&definition.targetScopes.isEmpty())
        check(targets.distinct().size==targets.size&&targets.all{it in scope.targets}){"MCP targets changed; reopen settings"}
        val snapshot=SharedMcpCatalogStore.read(app);requireActivationScope(scope)
        decodeBatch(SharedMcpCatalogStore.manage(app,snapshot,scope.profile,scope.runtimeId,"add",definition.id,targetsJson(targets),org.json.JSONObject(json.encodeToString(definition))))
    }}
    suspend fun importDefinitions(definitions:List<SharedMcpDefinition>,scope:SharedMcpScope,targets:List<SharedMcpTarget>):SharedMcpImportResult=com.agclio.data.local.ComponentTasks.awaitOwned("shared-mcp-import","MCP import already running"){withContext(Dispatchers.IO){mutex.withLock{
        requireActivationScope(scope);check(definitions.size in 1..32&&targets.isNotEmpty()&&targets.distinct().size==targets.size&&targets.all{it in scope.targets})
        definitions.forEach{it.validate();check(it.assignments.isEmpty()&&it.targetScopes.isEmpty())}
        val names=definitions.map{it.name.lowercase(java.util.Locale.ROOT)};check(names.distinct().size==names.size)
        val before=SharedMcpCatalogStore.read(app);requireActivationScope(scope)
        if(decodeCatalog(before.content).any{it.name.lowercase(java.util.Locale.ROOT) in names})return@withLock SharedMcpImportResult(emptyList(),notAttempted=definitions.map{it.name},conflict=true)
        val completed=mutableListOf<Pair<String,SharedMcpBatchResult>>()
        for((index,definition) in definitions.withIndex()){
            try{
                requireActivationScope(scope)
                val snapshot=if(index==0)before else SharedMcpCatalogStore.read(app);requireActivationScope(scope)
                if(decodeCatalog(snapshot.content).any{it.name.equals(definition.name,true)})return@withLock SharedMcpImportResult(completed.toList(),notAttempted=definitions.drop(index).map{it.name},conflict=true)
                val result=decodeBatch(SharedMcpCatalogStore.manage(app,snapshot,scope.profile,scope.runtimeId,"add",definition.id,targetsJson(targets),org.json.JSONObject(json.encodeToString(definition))))
                completed.add(definition.name to result)
            }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){
                return@withLock SharedMcpImportResult(completed.toList(),uncertain=definition.name,notAttempted=definitions.drop(index+1).map{it.name})
            }
        }
        SharedMcpImportResult(completed.toList())
    }}}
    suspend fun setEnabledForScope(id:String,scope:SharedMcpScope,enabled:Boolean,targets:List<SharedMcpTarget>):SharedMcpBatchResult=withContext(Dispatchers.IO){mutex.withLock{
        requireActivationScope(scope);val snapshot=SharedMcpCatalogStore.read(app);requireActivationScope(scope)
        val definition=decodeCatalog(snapshot.content).single{it.id==id}
        val known=ownedTargets(definition,scope)
        check(targets.isNotEmpty()&&targets.distinct().size==targets.size&&targets.all{it in known||(enabled&&it in scope.targets)}){"MCP targets changed; reopen settings"}
        decodeBatch(SharedMcpCatalogStore.manage(app,snapshot,scope.profile,scope.runtimeId,if(enabled)"enable"else"disable",id,targetsJson(targets)))
    }}
    suspend fun add(definition:SharedMcpDefinition)=withContext(Dispatchers.IO){mutex.withLock{val snap=SharedMcpCatalogStore.read(app);SharedMcpCatalogStore.change(app,snap,"register",definition.id,org.json.JSONObject(json.encodeToString(definition)));Unit}}
    suspend fun replace(definition:SharedMcpDefinition)=withContext(Dispatchers.IO){mutex.withLock{val snap=SharedMcpCatalogStore.read(app);val old=decodeCatalog(snap.content).single{it.id==definition.id};val payload=org.json.JSONObject(json.encodeToString(definition));if(old.assignments.isEmpty())SharedMcpCatalogStore.change(app,snap,"replaceUnassigned",definition.id,payload)else{val scope=scopeId();checkScope(scope);SharedMcpCatalogStore.native(app,snap,"replace",definition.id,"agy",scope,replacement=payload)};Unit}}
    suspend fun assignGenericAcp(id:String,enabled:Boolean)=withContext(Dispatchers.IO){mutex.withLock{val scope=scopeId();val snap=SharedMcpCatalogStore.read(app);checkScope(scope);SharedMcpCatalogStore.change(app,snap,"assignAcp",id,runtimeId=scope,enabled=enabled);Unit}}
    suspend fun remove(id:String)=withContext(Dispatchers.IO){mutex.withLock{val snap=SharedMcpCatalogStore.read(app);SharedMcpCatalogStore.change(app,snap,"remove",id);com.agclio.data.local.SharedMcpOAuthStore.remove(app,id);Unit}}
    suspend fun updateAuthorizationHeader(id:String,authorizationValue:String?)=withContext(Dispatchers.IO){mutex.withLock{
        val snap=SharedMcpCatalogStore.read(app)
        val old=decodeCatalog(snap.content).single{it.id==id}
        require(old.remote){"OAuth authorization is only supported for remote HTTP MCP servers"}
        val updated=old.copy(headers=com.agclio.data.local.SharedMcpOAuthStore.withAuthorizationHeader(old.headers,authorizationValue))
        val payload=org.json.JSONObject(json.encodeToString(updated))
        if(old.assignments.isEmpty())SharedMcpCatalogStore.change(app,snap,"replaceUnassigned",updated.id,payload)
        else{val scope=scopeId();checkScope(scope);SharedMcpCatalogStore.native(app,snap,"replace",updated.id,"agy",scope,replacement=payload)}
        Unit
    }}
    suspend fun assign(id:String,agent:AgentKind,enable:Boolean,agyWorkspace:String?=null)=withContext(Dispatchers.IO){mutex.withLock{val scope=scopeId();val snap=SharedMcpCatalogStore.read(app);checkScope(scope);SharedMcpCatalogStore.native(app,snap,"assign",id,agent.name.lowercase(java.util.Locale.ROOT),scope,enable,agyWorkspace.takeIf{agent==AgentKind.AGY&&agyAcpSelected()});Unit}}
    suspend fun setNativeAgyEnabled(id:String,enabled:Boolean,workspace:String?=null)=withContext(Dispatchers.IO){mutex.withLock{val scope=scopeId();val snap=SharedMcpCatalogStore.read(app);checkScope(scope);SharedMcpCatalogStore.native(app,snap,"toggle",id,"agy",scope,enabled,workspace);Unit}}
    companion object{
        private val mutex=Mutex()
        private fun decodeCatalog(content:String):List<SharedMcpDefinition> = Json{ignoreUnknownKeys=false;encodeDefaults=true}.decodeFromString<List<SharedMcpDefinition>>(content).also{list->list.forEach{it.validate()};require(list.map{it.id}.distinct().size==list.size);require(list.map{it.nativeName}.distinct().size==list.size)}
    }
}

/** Produce the native configuration contract without inventing a new MCP transport. */
internal fun nativeMcpConfig(def: SharedMcpDefinition, agent: AgentKind, defaults: Map<String, String> = emptyMap()): JsonObject =
    buildJsonObject {
        fun strings(values: Map<String, String>) = JsonObject(values.mapValues { JsonPrimitive(it.value) })
        if (def.remote) {
            if (agent == AgentKind.OPENCODE) put("type", "remote")
            if (agent == AgentKind.CLAUDE) put("type", "http")
            if (agent == AgentKind.DSH) {
                put("transport", "streamable-http")
                put("enabled", true)
            }
            put(if (agent == AgentKind.AGY) "serverUrl" else "url", def.url)
            put(if (agent == AgentKind.CODEX) "http_headers" else "headers", strings(def.headers))
        } else {
            if (agent == AgentKind.OPENCODE) {
                put("type", "local")
                put("command", JsonArray(def.command.map { JsonPrimitive(it) }))
            } else {
                if (agent == AgentKind.CLAUDE) put("type", "stdio")
                if (agent == AgentKind.DSH) {
                    put("transport", "stdio")
                    put("enabled", true)
                }
                put("command", def.command.first())
                put("args", JsonArray(def.command.drop(1).map { JsonPrimitive(it) }))
            }
            put(if (agent == AgentKind.OPENCODE) "environment" else "env", strings(defaults + def.env))
        }
    }

internal fun matchesMcpConfig(expected: JsonObject, actual: JsonObject): Boolean {
    // Optional empty arrays/maps are commonly omitted by native clients.
    fun empty(value: JsonElement): Boolean = value == JsonObject(emptyMap()) || value == JsonArray(emptyList())
    if (!expected.all { (key, value) ->
        val found = actual[key]
        found == value || ((found == null || found == JsonNull) && empty(value)) ||
            (key == "type" && found == null && value == JsonPrimitive("stdio"))
    }) return false
    val remote = "url" in expected || "serverUrl" in expected
    return if (remote) actual["command"].let { it == null || it == JsonNull }
    else listOf("url", "serverUrl").all { actual[it] == null || actual[it] == JsonNull }
}

/** Exact unowned native coverage; unknown fields or a different role/credential
 * are not evidence that this system workflow capability is available. */
internal fun matchesWorkflowBuiltinCoverage(def:SharedMcpDefinition,expected:JsonObject,actual:JsonObject?):Boolean =
    workflowBuiltinName(def.id,def.name)!=null&&actual!=null&&matchesMcpConfig(expected,actual)&&
        actual.all{(key,value)->expected[key]==value||(key=="enabled"&&value==JsonPrimitive(true))||(key=="disabled"&&value==JsonPrimitive(false))}

internal fun genericAcpAssignment(runtimeId:String,profile:String):String="$runtimeId|ACP|profile:$profile"
private fun genericAcpAssigned(def:SharedMcpDefinition,runtimeId:String,profile:String):Boolean=genericAcpAssignment(runtimeId,profile) in def.assignments||(profile=="default"&&"$runtimeId|ACP" in def.assignments)
