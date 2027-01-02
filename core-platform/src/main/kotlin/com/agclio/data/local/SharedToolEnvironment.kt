package com.agclio.data.local

import android.content.Context
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray

internal data class SharedEnvironmentView(val runtimeId:String,val tools:List<SharedTools.EnvToolStatus>,val binding:SharedTools.Binding) {
    /** Same selection and managed generation as the executable resolved from this fresh view. */
    fun exactManagedVersion(expectedRuntimeId: String, toolId: String, executable: String): String? {
        if (runtimeId != expectedRuntimeId) return null
        val row = tools.firstOrNull { it.toolId == toolId } ?: return null
        if (row.environmentId != runtimeId || row.path != executable ||
            !row.installed || !row.compatible || !row.managedImport || row.hostPath.isNullOrBlank()) return null
        return row.version?.takeIf(String::isNotBlank)
    }

    /** Exact guest executable already resolved through mounted store links by Rust. */
    fun executableHostFile(path: String): File? = tools.firstOrNull {
        it.path == path && it.installed && it.compatible && it.environmentId == runtimeId
    }?.hostPath?.let(::File)?.takeIf { it.isFile && it.canExecute() }
}

/** A cold Hub plan can reuse only the installed path receipt already read under its lease. */
internal fun agyHubComponentVersion(
    freshView: SharedEnvironmentView?, runtimeId: String, installedSource: String?,
    guestSource: String, resolvedSource: File, verifyVersion: () -> String?,
): String? {
    val pinned = freshView?.takeIf { installedSource == guestSource }
        ?.exactManagedVersion(runtimeId, "agy", guestSource)
    if (pinned != null && freshView?.executableHostFile(guestSource) == resolvedSource) return pinned
    return verifyVersion()
}

/**
 * Null means the selected environment could not be inspected. An empty map means
 * successful inspection found none of the requested executables.
 */
internal suspend fun SharedTools.inspectSelectedExecutablesImpl(
    context: Context,
    runtime: RuntimeEnvironment,
    commands: Collection<String>,
): Map<String, String>? = inspectSelectedEnvironment(context, runtime) { env ->
    val request = environmentRequest(context, env).put("commands", JSONArray(commands.distinct()))
    // Reuse Android's actual agent-data bind. The rootfs does not contain the
    // app-private ACP package store, and creating it is not a read operation.
    val agentData = File(context.filesDir.canonicalFile, AgentPersistentStorage.HOST_DIR_NAME)
    if (java.nio.file.Files.exists(agentData.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        check(agentData.isDirectory && agentData.canonicalFile == agentData.absoluteFile)
        request.put("agentDataRoot", agentData.absolutePath)
    }
    val found = environmentCommand(context, env, request).getJSONObject("executables")
    commands.mapNotNull { command -> found.optString(command).takeIf { it.isNotBlank() }?.let { command to it } }
        .toMap()
}

/** Installed/path/compatibility/known version from the native worker; no guest subprocess. */
internal suspend fun SharedTools.inspectSelectedCliImpl(
    context: Context,
    runtime: RuntimeEnvironment,
    toolId: String,
): SharedTools.EnvToolStatus? = inspectSelectedEnvironment(context, runtime) { env ->
    readEnvironment(context, env).tools.firstOrNull { it.toolId == toolId }
}

private suspend fun <T> SharedTools.inspectSelectedEnvironment(
    context: Context,
    runtime: RuntimeEnvironment,
    read: suspend (SharedTools.EnvironmentTarget) -> T,
): T? = withContext(Dispatchers.IO) {
    if (!runtime.supportsStdio || !runtime.isInstalled || RuntimeEnvironments.current(context).identity != runtime.identity) {
        return@withContext null
    }
    try {
        val target = installedEnvironment(context, runtime.id) ?: return@withContext null
        val distro = checkNotNull(target.distro)
        val identity = LinuxMaintenanceTransaction.environmentIdentity(context, distro) ?: return@withContext null
        val executorRevision = LinuxEnvironmentManager.executorChanges.value
        val receipt = read(target)
        receipt.takeIf {
            RuntimeEnvironments.current(context).identity == runtime.identity &&
                LinuxEnvironmentManager.executorChanges.value == executorRevision &&
                LinuxMaintenanceTransaction.environmentIdentity(context, distro) == identity
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}

internal fun SharedTools.environmentRequest(context:Context, env:SharedTools.EnvironmentTarget):JSONObject {
    val distro=checkNotNull(env.distro){"Shared tool inventory requires an independent Linux runtime"}
    val root=LinuxEnvironmentManager.rootfs(context,distro).canonicalFile
    val request=JSONObject().put("runtimeId",env.id).put("root",root.absolutePath).put("abi",env.abi)
        .put("libc",env.libc.name.lowercase()).put("crestBacking",LinuxSystemBindings.executorOwner(root)==LinuxExecutor.CREST.name)
    if (env.libc == RuntimeLibc.GLIBC) {
        val store=root(context)
        if (java.nio.file.Files.exists(store.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            store.isDirectory && store.canonicalFile == store.absoluteFile) {
            request.put("componentsRoot", store.canonicalFile.absolutePath)
        }
    }
    return request
}

internal suspend fun SharedTools.environmentCommand(context:Context,env:SharedTools.EnvironmentTarget,request:JSONObject=environmentRequest(context,env)):JSONObject {
    val runtime=checkNotNull(RuntimeEnvironments.byId(context,env.id)){"Target environment disappeared"}
    check(runtime.isInstalled&&runtime.id==env.id){"Target environment disappeared"}
    val result=ComponentTasks.execute(context,listOf("--environment-json=$request"),15,trimOutput=true,targetRuntime=runtime)
    check(result.exitCode==0){result.output.takeLast(2048).ifBlank{"Native environment inspection failed"}}
    return JSONObject(result.output).also{check(it.getString("runtimeId")==env.id){"Native environment receipt changed"}}
}

/** UI management uses one native batch per environment; launch captures a single immutable view on its already-pinned runtime. */
internal suspend fun SharedTools.readEnvironment(context:Context,env:SharedTools.EnvironmentTarget):SharedEnvironmentView {
    val data=environmentCommand(context,env)
    fun text(obj:JSONObject,key:String)=obj.optString(key).takeUnless{obj.isNull(key)||it.isBlank()}
    fun paths(key:String):Map<SharedTool,String>{val obj=data.getJSONObject(key);return SharedTool.entries.mapNotNull{tool->text(obj,tool.id)?.let{tool to it}}.toMap()}
    val items=data.getJSONArray("tools")
    val tools=(0 until items.length()).map{i->val item=items.getJSONObject(i);SharedTools.EnvToolStatus(env.id,item.getString("toolId"),item.getBoolean("installed"),text(item,"path"),text(item,"version"),item.getBoolean("compatible"),item.getBoolean("managedImport"),text(item,"hostPath"))}
    val storeDir=root(context)
    val storeMounts=if (env.libc == RuntimeLibc.GLIBC &&
        java.nio.file.Files.exists(storeDir.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
        storeDir.isDirectory && storeDir.canonicalFile == storeDir.absoluteFile) {
        listOf(SharedTools.Mount(storeDir.canonicalFile.absolutePath, STORE_GUEST_ROOT, pathEntry = ""))
    } else emptyList()
    val sdk=data.optJSONObject("sdk")?.let{obj->SharedAndroidSdk.Layout(File(obj.getString("hostRoot")),obj.getString("guestRoot"),emptyList(),text(obj,"guestNdkCompiler"),text(obj,"guestNdkBuild"))}
    val binding=SharedTools.Binding(storeMounts,sdk,paths("portablePaths"),paths("nativePaths"),data.getString("path"))
    return SharedEnvironmentView(env.id,tools,binding)
}

internal fun SharedTools.readEnvironmentBlocking(context:Context,env:SharedTools.EnvironmentTarget):SharedEnvironmentView=runBlocking(Dispatchers.IO){readEnvironment(context,env)}

internal fun SharedTools.environmentView(context:Context,distro:LinuxTerminalRuntime):SharedEnvironmentView = readEnvironmentBlocking(context,checkNotNull(installedEnvironment(context,"app:linux:${distro.container}")))

internal suspend fun SharedTools.activateEnvironmentTool(context:Context,distro:LinuxTerminalRuntime,tool:SharedTool,version:String){
    val env=checkNotNull(installedEnvironment(context,"app:linux:${distro.container}"))
    environmentCommand(context,env,environmentRequest(context,env).put("activation",JSONObject().put("tool",tool.id).put("version",version)))
}

internal fun SharedTools.exactEnvironmentCliVersion(runtime:RuntimeEnvironment.IndependentLinux,tool:String,executable:String):String?=runBlocking(Dispatchers.IO){
    val env=checkNotNull(installedEnvironment(runtime.context,runtime.id))
    val data=environmentCommand(runtime.context,env,environmentRequest(runtime.context,env).put("exact",JSONObject().put("tool",tool).put("path",executable)))
    data.optString("version").takeUnless{data.isNull("version")||it.isBlank()}
}
