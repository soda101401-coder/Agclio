package com.agclio.data.session

import android.content.Context
import com.agclio.data.local.*
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/** One scoped worktree contract for local Android, remote Rust and any future shell. */
object WorkspaceWorktreesClient {
    private val http by lazy { noProxyHttpClientBuilder(connectTimeoutSeconds = 10, readTimeoutSeconds = 240).build() }
    suspend fun request(context:Context,runtime:RuntimeEnvironment,operation:String,project:String,branch:String?=null,path:String?=null,repositoryId:String?=null,expectedHead:String?=null,expectedBinding:String?=null,expectedStaged:Boolean?=null,expectedUntracked:Boolean?=null,message:String?=null,push:Boolean?=null,editMode:String?=null,editAction:String?=null,hunkIndex:Int?=null,expectedDiff:String?=null,stagedOnly:Boolean?=null):JsonObject=withContext(Dispatchers.IO){
        val remote=AuthPreferences.isRemoteEndpoint();val scope=RustPublicServices.sharedBridgeScope();val base=AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        val profile=if(remote)"default" else AgentPersistentStorage.activeProfile(context);val revision=LinuxEnvironmentManager.executorChanges.value
        fun selected()=scope==RustPublicServices.sharedBridgeScope()&&remote==AuthPreferences.isRemoteEndpoint()&&(if(remote)base==AuthPreferences.currentBridgeHttpUrl.trimEnd('/')else profile==AgentPersistentStorage.activeProfile(context)&&revision==LinuxEnvironmentManager.executorChanges.value&&RuntimeEnvironments.byId(context,runtime.id)?.identity==runtime.identity)
        check(selected()){"Workspace connection changed"}
        // This is a public Git operation, not a model or chat startup.
        val host=if(remote)null else LocalServerManager.ensureRustHost(context,userInitiated=true)
        fun current()=selected()&&(remote||host?.let { it.isAlive && LocalServerManager.rustHostConnection().generation==it.generation }==true)
        val data=buildJsonObject{put("operation",operation);put("project",project);put("profile",profile);if(!remote)put("runtimeId",runtime.id);branch?.let{put("branch",it)};path?.let{put("path",it)};repositoryId?.let{put("repositoryId",it)};expectedHead?.let{put("expectedHead",it)};expectedBinding?.let{put("expectedBinding",it)};expectedStaged?.let{put("expectedStaged",it)};expectedUntracked?.let{put("expectedUntracked",it)};message?.let{put("message",it)};push?.let{put("push",it)};editMode?.let{put("editMode",it)};editAction?.let{put("editAction",it)};hunkIndex?.let{put("hunkIndex",it)};expectedDiff?.let{put("expectedDiff",it)};stagedOnly?.let{put("stagedOnly",it)}}
        val req=Request.Builder().url("$base/api/v2/workspaces/worktrees").header(AgclioV2ServicesClient.PROFILE_HEADER,profile)
            .apply { host?.let { tag(RustPublicServices.ExistingSessionHost::class.java,RustPublicServices.ExistingSessionHost(it.generation)) } }
            .post(data.toString().toRequestBody("application/json".toMediaType())).build()
        check(current()){"Workspace connection changed"};val exact=RustPublicServices.routeSharedBridge(req,scope,"workspace-worktrees-v1");check(current()){"Workspace connection changed"}
        http.newCall(exact).execute().use{response->
            val raw=SessionRuntimeJson.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
            if(!response.isSuccessful||raw["success"]?.jsonPrimitive?.booleanOrNull!=true)error((raw["error"] as? JsonPrimitive)?.contentOrNull?:"Native worktree operation failed")
            check(current()){"Workspace connection changed"};raw
        }
    }
}
