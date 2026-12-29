package com.agclio.data.agent.opencode

import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.ProviderId
import com.agclio.data.session.nativeAuthMessages
import com.agclio.data.local.RustOpenCodeRuntime
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.hasSharedBridgeCapability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Rust has already scoped the native inventory event to the session owner.
 * Visible settings pages read the existing inventory only when it changes.
 */
data class OpenCodeInventoryChange(
    val id:String, val runtimeId:String?, val generation:String?, val directory:String?,
    val eventType:String? = null, val defaultDirectory:String? = null
) {
    fun matches(location:OpenCodeBridgeClient.McpLocation):Boolean =
        runtimeId == location.runtimeId && generation == location.connection?.generation &&
            (directory == null || directory == (location.directory ?: defaultDirectory))
    fun matches(inventory:OpenCodeSessionFacade.NativePluginInventory):Boolean = matches(inventory.location)
}

@OptIn(ExperimentalCoroutinesApi::class)
fun OpenCodeSessionFacade.observeNativeInventoryChanges(field:String):Flow<OpenCodeInventoryChange> =
    rustBackend.currentConversation.map { it?.id?.takeUnless(rustBackend::isDraft) }.distinctUntilChanged()
        .flatMapLatest { id ->
            if (id == null) flowOf<OpenCodeInventoryChange>()
            else flow {
                var owner:Pair<com.agclio.data.session.SessionKey,Long>?=null
                var previous:OpenCodeInventoryChange?=null
                rustBackend.observeFocusedSnapshot(id).collect { snapshot ->
                    if (snapshot == null) return@collect
                    val nextOwner=snapshot.key to snapshot.bridgeEpoch
                    val next=snapshot.inventoryChange(field)
                    if (nextOwner==owner && next!=null && next!=previous) emit(next)
                    owner=nextOwner;previous=next
                }
            }
        }

private fun SessionSnapshot.inventoryChange(field:String):OpenCodeInventoryChange? {
    val row=(nativeExt as? JsonObject)?.get(field) as? JsonObject ?: return null
    fun text(key:String)=(row[key] as? JsonPrimitive)?.contentOrNull
    val id=text("id") ?: return null
    return OpenCodeInventoryChange(id,text("runtimeId"),text("generation"),text("directory"),text("eventType"))
}

/** A visible settings page consumes the same native SSE even before a first chat.
 * Old/remote Bridges retain their exact existing session-scoped observer. */
@OptIn(ExperimentalCoroutinesApi::class)
fun OpenCodeSessionFacade.observeNativeSettingsInventoryChanges(field:String):Flow<OpenCodeInventoryChange> = flow {
    if (!client.usesRustRuntime()) {
        emitAll(observeNativeInventoryChanges(field)); return@flow
    }
    emitAll(RustOpenCodeRuntime.bindingRevision.map {
        val runtime = RuntimeEnvironments.current(application)
        RustOpenCodeRuntime.activeChatConnections(application).firstOrNull { it.runtimeId == runtime.id } to runtime.homePath
    }.distinctUntilChanged().flatMapLatest { (binding, home) ->
        if (binding == null) flowOf<OpenCodeInventoryChange>()
        else if (!RustPublicServices.hasSharedBridgeCapability("opencode-native-inventory-stream-v1"))
            observeNativeInventoryChanges(field)
        else flow {
            val profile = binding.profile ?: return@flow
            fun current() = RuntimeEnvironments.current(application).id == binding.runtimeId &&
                RustOpenCodeRuntime.activeChatConnections(application).any { it == binding }
            try {
                nativeAuthMessages(ProviderId.OPENCODE,"inventory-watch",profile,binding.runtimeId,
                    extraHeaders=mapOf("x-agclio-opencode-generation" to binding.generation),
                    mayDispatch=::current,providerEvents=true).collect { frame ->
                    if (!current()) return@collect
                    parseInventoryFrame(frame,field,binding.runtimeId,binding.generation,home)?.let { emit(it) }
                }
            } catch (cancelled:CancellationException) { throw cancelled }
              catch (_:Exception) { /* Binding change or page re-entry supplies the next owner; no polling. */ }
        }
    })
}

internal fun parseInventoryFrame(frame:JsonObject,field:String,runtime:String,generation:String,home:String):OpenCodeInventoryChange? {
    fun text(key:String)=(frame[key] as? JsonPrimitive)?.contentOrNull
    if (text("runtimeId") != runtime || text("generation") != generation) return null
    if (text("type") == "resync") return OpenCodeInventoryChange("resync",runtime,generation,null,"resync",home)
    if (text("field") != field) return null
    val id = text("id") ?: return null
    return OpenCodeInventoryChange(id,runtime,generation,text("directory"),text("eventType"),home)
}
