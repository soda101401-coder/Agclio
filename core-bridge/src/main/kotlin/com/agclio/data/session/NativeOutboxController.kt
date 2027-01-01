package com.agclio.data.session

import android.content.Context
import com.agclio.data.files.AttachedFiles
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerStatus
import com.agclio.domain.model.ChatAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.File

internal data class NativeOutboxBinding(
    val key: SessionKey,
    val runtimeId: String,
    val routeDigest: String,
    val isCurrent: () -> Boolean,
)

/** Only transport admission and durable local work; Rust remains the CLI owner. */
internal class NativeOutboxController(
    private val context: Context,
    private val client: AgclioSessionClient,
    private val scope: CoroutineScope,
    private val binding: () -> NativeOutboxBinding?,
    private val localBinding: () -> NativeOutboxBinding?,
    private val wake: (suspend () -> Unit)?,
) {
    private val gate = Mutex()
    private val _rows = MutableStateFlow<List<OfflineOutboxEntry>>(emptyList())
    val rows: StateFlow<List<OfflineOutboxEntry>> = _rows.asStateFlow()
    private val _storageError = MutableStateFlow<String?>(null)
    val storageError: StateFlow<String?> = _storageError.asStateFlow()
    private val retryAt=mutableMapOf<String,Pair<Int,Long>>() // gate-owned, only known-undispatched retry
    private var retryJob: Job? = null
    private fun scheduleRetry(intentId:String,owner:NativeOutboxBinding) {
        val failures=((retryAt[intentId]?.first ?: 0)+1).coerceAtMost(7)
        val wait=(500L shl failures).coerceAtMost(60_000L)
        retryAt[intentId]=failures to (System.currentTimeMillis()+wait)
        retryJob?.cancel()
        retryJob = scope.launch { delay(wait); if(owner.isCurrent()) runDrain(false) }
    }
    private val journal by lazy {
        TurnOutbox.open(File(context.noBackupFilesDir,"native-turn-outbox/v1"))
    }
    private var hostObserver:Job?=null
    @Synchronized private fun observeWhenNeeded(rows:List<OfflineOutboxEntry>) {
        if(rows.none{it.phase in setOf(OutboxPhase.PENDING,OutboxPhase.UNKNOWN)||
                it.phase==OutboxPhase.ACCEPTED && it.error!=null}) {
            hostObserver?.cancel();hostObserver=null;return
        }
        if(hostObserver?.isActive==true)return
        // A restored UI must reestablish the exact native session first.
        // No per-provider collector survives an empty or detached queue.
        hostObserver=scope.launch {
            LocalServerManager.rustHostStatus.collect { status ->
                if(status is LocalServerStatus.Running)refreshAndDrain()
            }
        }
    }
    private fun publish(rows:List<OfflineOutboxEntry>){_rows.value=rows;observeWhenNeeded(rows)}
    fun refreshAndDrain() { scope.launch { runDrain(false) } }
    private suspend fun runDrain(wake:Boolean) {
        val owner=localBinding()
        try { if(owner?.isCurrent()==true) _storageError.value=null; drain(wake) }
        catch(cancelled:CancellationException){throw cancelled}
        catch(_:Exception){if(owner?.isCurrent()==true)_storageError.value="Offline queue storage or delivery could not be confirmed"}
    }
    fun clearView() {
        retryJob?.cancel()
        retryJob = null
        retryAt.clear()
        publish(emptyList())
        _storageError.value = null
    }

    suspend fun enqueue(
        owner: NativeOutboxBinding, id: String, text: String, attachments: List<ChatAttachment>,
        params: JsonObject, deliveryMode: String?, displayText:String,
    ): QueuedNativeTurn = withContext(Dispatchers.IO) {
        gate.withLock {
            check(owner.isCurrent()) { "Original session changed" }
            val txn = "outbox-$id"
            val physical = AttachedFiles.stageOutboxCopies(context,
                AttachedFiles.ResourceOwner("outbox:${owner.routeDigest}",owner.key.profile,owner.key.provider.wire,owner.key.conversationId),
                txn,attachments)
            val withResources = if (physical.isEmpty()) params else
                JsonObject(params + ("hostResourceKeys" to JsonArray(physical.map(::JsonPrimitive))))
            val nativeAttachments = AttachedFiles.nativeMediaForSend(context, attachments).map { it.toSessionAttachment() }
            val body = client.freezeOutboxSend(owner.key,JsonPrimitive(text),nativeAttachments,
                withResources,id,owner.runtimeId,deliveryMode,owner.isCurrent)
            check(owner.isCurrent()) { "Original session changed before enqueue" }
            // Never release staged references on an ambiguous journal write.
            journal.insert(QueuedNativeTurn(id,owner.key,owner.routeDigest,owner.runtimeId,body,
                txn.takeIf { physical.isNotEmpty() },System.currentTimeMillis(),displayText.take(4096),
                resourceKeys=physical,attachmentCount=attachments.size,awaitingEditorTransfer=true)).also {
                if(owner.isCurrent()) publish(journal.list(owner.key,owner.routeDigest))
            }
        }
    }

    suspend fun acknowledgeTransfer(id:String):Boolean=withContext(Dispatchers.IO) {
        gate.withLock {
            val owner=localBinding() ?: return@withLock false
            if(!owner.isCurrent()) return@withLock false
            val ok=journal.acknowledgeEditorTransfer(id,owner.key,owner.routeDigest)
            if(ok && owner.isCurrent()) publish(journal.list(owner.key,owner.routeDigest))
            ok
        }.also { if(it) startDelivery(localBinding()) }
    }

    /** Explicit enqueue/Retry is permission to wake; reconnect is passive. */
    fun startDelivery(admission:NativeOutboxBinding?=null) {
        scope.launch {
            runDrain(wake = admission != null && admission.isCurrent())
        }
    }

    private suspend fun confirmAcceptedResources(owner:NativeOutboxBinding,row:QueuedNativeTurn) {
        if(!owner.isCurrent() || row.phase!=OutboxPhase.ACCEPTED)return
        if(row.resourceTxn==null){journal.remove(row);return}
        // Accepted native delivery is separate from a confirmed physical
        // resource owner. Only the existing Rust owner index can release hold.
        if(row.resourceKeys.isEmpty())return
        val result=client.confirmOutboxResources(row,owner.isCurrent)
        if(result.exceptionOrNull() is CancellationException)throw result.exceptionOrNull()!!
        if(result.getOrNull()!=true || !owner.isCurrent())return
        if(runCatching{AttachedFiles.releaseOutboxCopies(context,row.resourceTxn)}.isSuccess)journal.remove(row)
    }

    private suspend fun drain(allowWake:Boolean) = withContext(Dispatchers.IO) {
        if(!gate.tryLock()) return@withContext
        try {
            val local=localBinding() ?: return@withContext
            if(!local.isCurrent()) return@withContext
            publish(journal.list(local.key,local.routeDigest))
            val owner=binding() ?: return@withContext
            if(owner.key!=local.key || owner.routeDigest!=local.routeDigest) return@withContext
            fun current() = owner.isCurrent()
            fun refresh() { if(current()) publish(journal.list(owner.key,owner.routeDigest)) }
            refresh()
            if(LocalServerManager.rustHostStatus.value !is LocalServerStatus.Running) {
                if(!allowWake || wake==null || !current() || _rows.value.none { it.phase==OutboxPhase.PENDING }) return@withContext
                try {
                    wake.invoke()
                } catch(cancelled:CancellationException) {
                    throw cancelled
                } catch(failure:Exception) {
                    if(current()) {
                        _storageError.value = failure.message?.takeIf { it.isNotBlank() } ?: "无法唤醒本地宿主，稍后将重试。"
                        journal.next(owner.key, owner.routeDigest)?.let { scheduleRetry(it.intentId, owner) }
                    }
                    return@withContext
                }
            }
            if(!com.agclio.data.local.RustPublicServices.hasActiveCapability("turn-receipt-query-v1")) {
                if(current()) _storageError.value="Current Rust host does not support offline delivery receipts"
                return@withContext
            }
            // Previously accepted rows never dispatch again; reconcile their
            // file lease against the existing per-session Rust resource index.
            journal.list(owner.key,owner.routeDigest).filter{it.phase==OutboxPhase.ACCEPTED}.forEach { summary ->
                journal.find(summary.intentId,owner.key,owner.routeDigest)?.let{confirmAcceptedResources(owner,it)}
            }
            refresh()
            while(current() && LocalServerManager.rustHostStatus.value is LocalServerStatus.Running) {
                val row=journal.next(owner.key,owner.routeDigest) ?: break
                if(!allowWake && (retryAt[row.intentId]?.second ?: 0L)>System.currentTimeMillis())break
                when(row.phase) {
                    OutboxPhase.PENDING -> {
                        val claimed=journal.claim(row.intentId,owner.key,owner.routeDigest) ?: break
                        refresh()
                        var outcome=OutboxPhase.UNKNOWN
                        var error: String?="Native delivery could not be confirmed"
                        var resourcesPending=true
                        try {
                            if(!current()) { outcome=OutboxPhase.PENDING; error=null; break }
                            val result=client.deliverOutbox(claimed,::current)
                            result.onSuccess { receipt ->
                                val durable=(receipt["receiptDurable"] as? JsonPrimitive)?.booleanOrNull==true ||
                                    (receipt["receiptRecovered"] as? JsonPrimitive)?.booleanOrNull==true
                                if(durable) {
                                    outcome=OutboxPhase.ACCEPTED;error=null
                                    resourcesPending=(receipt["resourcesPending"] as? JsonPrimitive)?.booleanOrNull!=false
                                }
                            }.onFailure { failure ->
                                if(failure is CancellationException) throw failure
                                val commandFailure=failure as? SessionCommandFailure
                                if(commandFailure?.notAccepted == true) {
                                    // Only explicitly certified pre-dispatch transport
                                    // failure is retryable without further user input.
                                    outcome=if(commandFailure.cause is java.io.IOException || commandFailure.isRuntimeSleeping) OutboxPhase.PENDING else OutboxPhase.REJECTED
                                    error=if(outcome==OutboxPhase.PENDING) {
                                        commandFailure.message?.takeIf { it.isNotBlank() } ?: "Connection unavailable; delivery pending"
                                    } else {
                                        commandFailure.message?.takeIf { it.isNotBlank() } ?: "Native delivery was rejected"
                                    }
                                }
                            }
                        } finally {
                            withContext(NonCancellable) {
                                if(outcome==OutboxPhase.ACCEPTED && resourcesPending && claimed.resourceTxn!=null)
                                    error="Native delivery accepted; attachment ownership not yet confirmed"
                                val settled=journal.transition(claimed,outcome,error)
                                if(settled!=null && outcome==OutboxPhase.ACCEPTED && (!resourcesPending || settled.resourceTxn==null)) {
                                    // Retain physical copies when the durable resource
                                    // receipt was lost, instead of guessing ownership.
                                    if(runCatching { settled.resourceTxn?.let { AttachedFiles.releaseOutboxCopies(context,it) } }.isSuccess)
                                        journal.remove(settled)
                                }
                                refresh()
                            }
                        }
                        if(outcome==OutboxPhase.ACCEPTED && resourcesPending)
                            journal.find(claimed.intentId,owner.key,owner.routeDigest)?.let{confirmAcceptedResources(owner,it)}
                        refresh()
                        if(outcome==OutboxPhase.PENDING) scheduleRetry(row.intentId,owner)
                        else retryAt.remove(row.intentId)
                        if(outcome!=OutboxPhase.ACCEPTED) break
                    }
                    OutboxPhase.UNKNOWN -> {
                        val unknown=journal.find(row.intentId,owner.key,owner.routeDigest) ?: break
                        if(unknown.phase!=OutboxPhase.UNKNOWN) break
                        val read=client.readOutboxReceipt(unknown,::current)
                        val failure=read.exceptionOrNull()
                        if(failure is CancellationException)throw failure
                        val receipt=read.getOrNull()
                        if((receipt?.get("receiptStatus") as? JsonPrimitive)?.contentOrNull!="accepted") {
                            // Missing is NOT evidence of non-dispatch. Only
                            // poll this read-only route and never claim it.
                            scheduleRetry(row.intentId,owner);break
                        }
                        retryAt.remove(row.intentId)
                        val accepted=journal.transition(unknown,OutboxPhase.ACCEPTED,
                            if(unknown.resourceTxn==null)null else "Native delivery accepted; attachment ownership not yet confirmed")
                        if(accepted!=null)confirmAcceptedResources(owner,accepted)
                        refresh()
                    }
                    else -> break // rejected/dispatching blocks FIFO until user or owner resolves it.
                }
            }
        } finally { gate.unlock() }
    }

    suspend fun retry(id:String):Boolean = withContext(Dispatchers.IO) {
        gate.withLock {
            val owner=localBinding() ?: return@withLock false
            val row=journal.find(id,owner.key,owner.routeDigest) ?: return@withLock false
            if(!owner.isCurrent()) return@withLock false
            if(row.awaitingEditorTransfer || (row.phase!=OutboxPhase.REJECTED && row.phase!=OutboxPhase.PENDING))return@withLock false
            if(row.phase==OutboxPhase.REJECTED && journal.transition(row,OutboxPhase.PENDING)==null) return@withLock false
            retryAt.remove(row.intentId)
            true
        }.also { if(it) startDelivery(localBinding()) }
    }
    suspend fun cancel(id:String):Boolean=withContext(Dispatchers.IO) {
        val removed = gate.withLock {
            val owner=localBinding() ?: return@withLock false
            val row=journal.find(id,owner.key,owner.routeDigest) ?: return@withLock false
            if(!owner.isCurrent() || row.awaitingEditorTransfer || row.phase !in setOf(OutboxPhase.PENDING,OutboxPhase.REJECTED,OutboxPhase.UNKNOWN))return@withLock false
            if(!journal.remove(row)) return@withLock false
            retryAt.remove(row.intentId)
            // Delete the intent before releasing its file lease. Interruption
            // can retain a file, never leave a sendable intent with no file.
            row.resourceTxn?.let{runCatching{AttachedFiles.releaseOutboxCopies(context,it)}}
            publish(journal.list(owner.key,owner.routeDigest))
            true
        }
        if (removed && _rows.value.any { it.phase == OutboxPhase.PENDING }) refreshAndDrain()
        removed
    }
}
