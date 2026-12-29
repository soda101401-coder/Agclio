package com.agclio.data.agent.opencode

import com.agclio.data.session.SessionSnapshot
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
    val id:String, val runtimeId:String?, val generation:String?, val directory:String?
) {
    fun matches(location:OpenCodeBridgeClient.McpLocation):Boolean =
        runtimeId == location.runtimeId && generation == location.connection?.generation &&
            (directory == null || directory == location.directory)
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
    return OpenCodeInventoryChange(id,text("runtimeId"),text("generation"),text("directory"))
}
