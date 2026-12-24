package ai.antigem.data.agent.extensions

import android.content.Context
import ai.antigem.data.local.SharedMcpCatalogStore
import ai.antigem.data.agent.agy.AgyMcpManager
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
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
data class SharedMcpDefinition(
    val name: String,
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val command: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val id: String = UUID.randomUUID().toString().replace("-", ""),
    val assignments: Set<String> = emptySet()
) {
    val remote: Boolean get() = url.isNotBlank()
    /** Native MCP name shared by every provider; DSH accepts at most 32 characters. */
    val nativeName: String get() = "agclio_" + name.take(12) + "_" + id.take(12)
    /** Older long native names stay readable so existing native assignments remain attached. */
    internal val legacyNativeName: String get() = "agclio_" + name.take(32) + "_" + id.take(12)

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
    private fun scopeId():String{check(!AuthPreferences.isRemoteEndpoint()){"Shared MCP assignment requires local runtime"};return RuntimeEnvironments.current(app).id}
    private fun checkScope(scope:String){check(scopeId()==scope){"Agent runtime changed; reopen shared MCP settings"}}
    private fun agyAcpSelected()=AcpPreferences.get(app).provider(AgentKind.AGY)?.id=="agy"
    private fun agyOtherAcpSelected()=AcpPreferences.get(app).provider(AgentKind.AGY)?.let{it.id!="agy"}==true
    private fun profileScope(scope:String)=ai.antigem.data.local.AgentPersistentStorage.activeProfile(app).let{if(it=="default")scope else "profile:$it@$scope"}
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
            };checkScope(scope);entries.any{(name,config)->name!=def.nativeName&&name!=def.legacyNativeName&&config?.let{hasPhoneMcpBinding(it,name)}==true}
        }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){false}
    }}
    suspend fun snapshot(agyWorkspace:String?=null):SharedMcpSnapshot=withContext(Dispatchers.IO){mutex.withLock{
        val snap=SharedMcpCatalogStore.read(app);val defs=decodeCatalog(snap.content);if(defs.isEmpty())return@withLock SharedMcpSnapshot(defs,emptyMap())
        val scope=if(!AuthPreferences.isRemoteEndpoint())scopeId()else null
        val byAgent=if(scope==null)emptyMap()else coroutineScope{
            AgentKind.entries.associateWith{agent->async{defs.associate{def->def.id to if(agent !in enabledAgents||(agent==AgentKind.AGY&&agyOtherAcpSelected()))null else try{SharedMcpCatalogStore.native(app,snap,"inspect",def.id,agent.name.lowercase(java.util.Locale.ROOT),scope,workspace=agyWorkspace.takeIf{agent==AgentKind.AGY&&agyAcpSelected()})}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){null}}}}.mapValues{it.value.await()}
        }
        if(scope!=null)checkScope(scope);val agyRows=defs.associate{it.id to byAgent[AgentKind.AGY]?.get(it.id)}
        SharedMcpSnapshot(defs,defs.associate{def->def.id to AgentKind.entries.associateWith{agent->byAgent[agent]?.get(def.id)?.optString("state")?.let{runCatching{SharedMcpState.valueOf(it)}.getOrNull()}?:SharedMcpState.UNAVAILABLE}},
            nativeAgyEnabled=agyRows.mapValues{(_,v)->v?.takeUnless{it.isNull("enabled")}?.optBoolean("enabled")},editable=defs.filter{it.assignments.isEmpty()||(scope!=null&&agyAcpSelected()&&nativeOnlyInScope(it,scope))}.map{it.id}.toSet(),nativeAgyScope=agyRows.values.any{it?.optBoolean("nativeScope")==true},acpAssigned=if(scope==null)emptySet()else defs.filter{genericAcpAssigned(it,scope,ai.antigem.data.local.AgentPersistentStorage.activeProfile(app))}.map{it.id}.toSet(),acpAvailable=scope!=null)
    }}
    suspend fun add(definition:SharedMcpDefinition)=withContext(Dispatchers.IO){mutex.withLock{val snap=SharedMcpCatalogStore.read(app);SharedMcpCatalogStore.change(app,snap,"register",definition.id,org.json.JSONObject(json.encodeToString(definition)));Unit}}
    suspend fun replace(definition:SharedMcpDefinition)=withContext(Dispatchers.IO){mutex.withLock{val snap=SharedMcpCatalogStore.read(app);val old=decodeCatalog(snap.content).single{it.id==definition.id};val payload=org.json.JSONObject(json.encodeToString(definition));if(old.assignments.isEmpty())SharedMcpCatalogStore.change(app,snap,"replaceUnassigned",definition.id,payload)else{val scope=scopeId();checkScope(scope);SharedMcpCatalogStore.native(app,snap,"replace",definition.id,"agy",scope,replacement=payload)};Unit}}
    suspend fun assignGenericAcp(id:String,enabled:Boolean)=withContext(Dispatchers.IO){mutex.withLock{val scope=scopeId();val snap=SharedMcpCatalogStore.read(app);checkScope(scope);SharedMcpCatalogStore.change(app,snap,"assignAcp",id,runtimeId=scope,enabled=enabled);Unit}}
    suspend fun remove(id:String)=withContext(Dispatchers.IO){mutex.withLock{val snap=SharedMcpCatalogStore.read(app);SharedMcpCatalogStore.change(app,snap,"remove",id);Unit}}
    suspend fun assign(id:String,agent:AgentKind,enable:Boolean,agyWorkspace:String?=null)=withContext(Dispatchers.IO){mutex.withLock{val scope=scopeId();val snap=SharedMcpCatalogStore.read(app);checkScope(scope);SharedMcpCatalogStore.native(app,snap,"assign",id,agent.name.lowercase(java.util.Locale.ROOT),scope,enable,agyWorkspace.takeIf{agent==AgentKind.AGY&&agyAcpSelected()});Unit}}
    suspend fun setNativeAgyEnabled(id:String,enabled:Boolean,workspace:String?=null)=withContext(Dispatchers.IO){mutex.withLock{val scope=scopeId();val snap=SharedMcpCatalogStore.read(app);checkScope(scope);SharedMcpCatalogStore.native(app,snap,"toggle",id,"agy",scope,enabled,workspace);Unit}}
    companion object{
        private val mutex=Mutex()
        internal suspend fun directCatalog(context:Context):List<SharedMcpDefinition> = withContext(Dispatchers.IO){mutex.withLock{decodeCatalog(SharedMcpCatalogStore.read(context.applicationContext).content)}}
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

internal fun genericAcpAssignment(runtimeId:String,profile:String):String="$runtimeId|ACP|profile:$profile"
private fun genericAcpAssigned(def:SharedMcpDefinition,runtimeId:String,profile:String):Boolean=genericAcpAssignment(runtimeId,profile) in def.assignments||(profile=="default"&&"$runtimeId|ACP" in def.assignments)
