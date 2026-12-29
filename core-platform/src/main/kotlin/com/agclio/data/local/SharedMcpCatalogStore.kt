package com.agclio.data.local

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Private OS credential projection and one Rust catalog CAS revision. No alternate writer. */
object SharedMcpCatalogStore {
    private val gate=Mutex()
    class Snapshot internal constructor(val content:String,internal val binding:PublicServiceBinding,internal val profile:String,internal val revision:String,internal val encrypted:Boolean)
    private fun legacy(context:Context)=AtomicFile(File(context.noBackupFilesDir,"shared-mcp.json"))
    private fun recover(file:AtomicFile):String=try{file.readFully().toString(Charsets.UTF_8)}catch(failure:FileNotFoundException){if(file.baseFile.exists()||File(file.baseFile.path+".bak").exists())throw failure;"[]"}
    /** Only the authenticated private host receiver uses this, with Rust-chosen records. */
    fun revealGrantedRecords(records:JSONArray):JSONArray=SharedMcpCredentials.reveal(records)
    private fun verify(context:Context,snapshot:Snapshot){snapshot.binding.requireCurrent();check(AgentPersistentStorage.configuredProfile(context)==snapshot.profile){"Shared MCP profile changed"}}
    suspend fun read(context:Context):Snapshot=withContext(Dispatchers.IO){gate.withLock{
        val app=context.applicationContext;val file=legacy(app)
        if(File(file.baseFile.path+".bak").exists()){check(LocalServerManager.activeRustHost()==null){"Restart before recovering legacy MCP catalog"};recover(file)}
        val profile=AgentPersistentStorage.configuredProfile(app);val binding=PublicServiceBinding.acquire(app,"shared-mcp-credentials-v1")
        val result=binding.call("/api/local/shared-mcp/catalog");check(AgentPersistentStorage.configuredProfile(app)==profile){"Shared MCP profile changed"}
        val raw=result.getJSONArray("catalog");val revision=result.getString("revision");val encrypted=SharedMcpCredentials.encrypted(raw);val revealed=SharedMcpCredentials.reveal(raw)
        if(!SharedMcpCredentials.plaintext(raw)&&!SharedMcpCredentials.needsUpgrade(raw))return@withLock Snapshot(revealed.toString(),binding,profile,revision,encrypted)
        val protected=SharedMcpCredentials.protect(revealed,encrypted)
        check(AgentPersistentStorage.configuredProfile(app)==profile){"Shared MCP profile changed"}
        val next=binding.call("/api/local/shared-mcp/catalog",JSONObject().put("revision",revision).put("catalog",protected)).getString("revision")
        Snapshot(revealed.toString(),binding,profile,next,SharedMcpCredentials.encrypted(protected))
    }}
    suspend fun change(context:Context,snapshot:Snapshot,operation:String,id:String,definition:JSONObject?=null,runtimeId:String?=null,enabled:Boolean=false):Snapshot=withContext(Dispatchers.IO){gate.withLock{
        val app=context.applicationContext;verify(app,snapshot)
        val payload=JSONObject().put("revision",snapshot.revision).put("operation",operation).put("id",id).put("profile",snapshot.profile).put("runtimeId",runtimeId.orEmpty()).put("enabled",enabled)
        if(definition!=null)payload.put("definition",SharedMcpCredentials.protect(JSONArray().put(definition),snapshot.encrypted).getJSONObject(0))
        val result=snapshot.binding.session.call("/api/local/shared-mcp/change",payload,headers=mapOf("x-agclio-persistence-environment" to snapshot.profile));verify(app,snapshot)
        val raw=result.getJSONArray("catalog");Snapshot(SharedMcpCredentials.reveal(raw).toString(),snapshot.binding,snapshot.profile,result.getString("revision"),SharedMcpCredentials.encrypted(raw))
    }}
    /** Capture exact profile before the UI asks the user to confirm the scope. */
    fun currentProfile(context:Context):String=AgentPersistentStorage.configuredProfile(context.applicationContext)
    suspend fun manage(context:Context,snapshot:Snapshot,expectedProfile:String,expectedRuntimeId:String,
        operation:String,id:String,targets:JSONArray,definition:JSONObject?=null,ownerEpoch:String?=null):JSONObject=withContext(Dispatchers.IO){gate.withLock{
        val app=context.applicationContext
        fun verifyScope(){verify(app,snapshot);check(snapshot.profile==expectedProfile&&RuntimeEnvironments.current(app).id==expectedRuntimeId&&!com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()){ "MCP scope changed; reopen settings" }}
        verifyScope()
        val payload=JSONObject().put("revision",snapshot.revision).put("profile",expectedProfile)
            .put("runtimeId",expectedRuntimeId).put("operation",operation).put("id",id).put("targets",targets)
        if(ownerEpoch!=null)payload.put("ownerEpoch",ownerEpoch)
        if(definition!=null)payload.put("definition",SharedMcpCredentials.protect(JSONArray().put(definition),snapshot.encrypted).getJSONObject(0))
        // One Rust transaction can contact several separate native providers. The UI coroutine
        // remains cancellable, but it never blindly retries an uncertain native operation.
        snapshot.binding.session.call("/api/local/shared-mcp/manage",payload,1800L,
            headers=mapOf("x-agclio-persistence-environment" to expectedProfile)).also{verifyScope()}
    }}
    /** One revision-bound snapshot per actual native owner. Null only for an older bridge. */
    suspend fun nativeInspectBatch(context:Context,snapshot:Snapshot,ids:List<String>,provider:String,runtimeId:String,workspace:String?):Map<String,JSONObject>?=withContext(Dispatchers.IO){
        val app=context.applicationContext;verify(app,snapshot)
        if("shared-mcp-native-batch-v1" !in snapshot.binding.session.capabilities)return@withContext null
        val payload=JSONObject().put("profile",snapshot.profile).put("revision",snapshot.revision)
            .put("ids",JSONArray(ids)).put("provider",provider).put("runtimeId",runtimeId).put("workspace",workspace?:JSONObject.NULL)
        val result=snapshot.binding.session.call("/api/local/shared-mcp/native/batch",payload,1800L,
            headers=mapOf("x-agclio-persistence-environment" to snapshot.profile));verify(app,snapshot)
        check(result.getString("revision")==snapshot.revision){"Shared MCP catalog changed"}
        val rows=result.getJSONArray("rows")
        val decoded=(0 until rows.length()).map{rows.getJSONObject(it)}
        check(decoded.map{it.getString("id")}==ids){"Invalid shared MCP batch receipt"}
        decoded.associateBy{it.getString("id")}
    }
    suspend fun native(context:Context,snapshot:Snapshot,operation:String,id:String,provider:String,runtimeId:String,enabled:Boolean=false,workspace:String?=null,replacement:JSONObject?=null):JSONObject=withContext(Dispatchers.IO){
        val app=context.applicationContext;verify(app,snapshot)
        val payload=JSONObject().put("profile",snapshot.profile).put("revision",snapshot.revision).put("operation",operation).put("id",id).put("provider",provider).put("runtimeId",runtimeId).put("enabled",enabled).put("workspace",workspace?:JSONObject.NULL)
        if(replacement!=null)payload.put("replacement",SharedMcpCredentials.protect(JSONArray().put(replacement),snapshot.encrypted).getJSONObject(0))
        snapshot.binding.session.call("/api/local/shared-mcp/native",payload,320L,headers=mapOf("x-agclio-persistence-environment" to snapshot.profile)).also{verify(app,snapshot)}
    }
}
