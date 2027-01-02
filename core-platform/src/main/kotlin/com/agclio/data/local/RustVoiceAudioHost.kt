package com.agclio.data.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** OS-side transport only. In remote Agent mode the exact same Rust audio service runs as a local supervised worker. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
object RustVoiceAudioHost {
    sealed interface Event {
        data class Header(val value:JSONObject):Event
        data class Pcm(val bytes:ByteArray):Event
    }
    suspend fun publishDeviceObservation(context:Context,body:JSONObject) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val profile=AgentPersistentStorage.configuredProfile(context)
        val owner=LocalServerManager.activeRustHost()?.takeIf { "voice-service-v1" in it.capabilities } ?: return@withContext
        if(!LocalServerManager.isActiveRustHost(owner))return@withContext
        val report=JSONObject(body.toString()).put("deviceHostId",owner.generation)
        if(AgentPersistentStorage.configuredProfile(context)==profile)owner.publishVoiceDevice(profile,report)
    }
    private const val LIMIT=24*1024*1024
    private val jsonType="application/json".toMediaType()
    private val http=SharedHttpClient.root.newBuilder().connectionPool(SharedHttpClient.loopbackConnectionPool).proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(10,TimeUnit.SECONDS).readTimeout(180,TimeUnit.SECONDS).build()
    private val slots=mapOf("dictation" to Mutex(),"callStt" to Mutex(),"speech" to Mutex())
    private fun header(input:InputStream):JSONObject {
        val b=ByteArrayOutputStream()
        while(b.size()<512*1024){val next=input.read();if(next<0)throw IOException("Rust voice worker ended before its receipt");if(next==10)return JSONObject(b.toString(Charsets.UTF_8.name()));b.write(next)}
        throw IOException("Rust voice receipt exceeds limit")
    }
    private fun callbackPcm(input:InputStream,emit:(Event)->Unit){
        val buffer=ByteArray(8192);var leftover:Byte?=null;var total=0L
        while(true){val n=input.read(buffer);if(n<0)break;if(n==0)continue;val bytes=if(leftover!=null) byteArrayOf(leftover!!)+buffer.copyOf(n) else buffer.copyOf(n);leftover=if(bytes.size%2!=0)bytes.last()else null;val size=bytes.size and 1.inv();if(size>0){total+=size;if(total>64*1024*1024L)throw IOException("PCM exceeds voice limit");emit(Event.Pcm(if(size==bytes.size)bytes else bytes.copyOf(size)))}}
        if(leftover!=null||total==0L)throw IOException("Incomplete or empty PCM speech stream")
    }
    private fun verify(value:JSONObject):JSONObject {
        if(!value.optBoolean("success"))throw IOException(value.optString("error","Voice operation failed"));return value
    }
    fun execute(context:Context,slot:String,request:JSONObject):Flow<Event> = flow {
        val app=context.applicationContext
        val profile=AgentPersistentStorage.configuredProfile(app)
        val lock=slots[slot]?:error("Invalid voice transport slot")
        val op=request.getString("operation")
        val local=LocalServerManager.activeRustHost()?.takeIf { "voice-service-v1" in it.capabilities }
        lock.withLock {
            val transport=if(local!=null) loopback(app,profile,slot,op,request,local) else worker(app,profile,op,request)
            transport.collect { event ->
                check(AgentPersistentStorage.configuredProfile(app)==profile){"Voice profile changed"}
                emit(event)
            }
        }
    }.flowOn(Dispatchers.IO)
    private fun loopback(app:Context,profile:String,slot:String,op:String,request:JSONObject,owner:RustLocalBridge.Session):Flow<Event> = callbackFlow {
        val active=AtomicReference<Call?>()
        val leaseId=java.util.UUID.randomUUID().toString()
        fun current()=LocalServerManager.isActiveRustHost(owner)&&AgentPersistentStorage.configuredProfile(app)==profile
        val job=launch(Dispatchers.IO){
            try {
                check(current()){ "Original Rust voice host changed" }
                owner.bindVoiceEndpoint(profile,slot,leaseId,request.getJSONObject("endpoint"))
                check(current()){ "Original Rust voice host changed" }
                val body=JSONObject().put("leaseId",leaseId).put("input",request.getJSONObject("input")).apply{if(op=="transcribe")put("slot",slot)}
                val path=if(op=="transcribe")"transcribe" else "synthesize"
                val call=http.newCall(Request.Builder().url(owner.baseUrl+"/api/v2/voice/"+path)
                    .header(owner.authHeaderName,"1").header("X-Agclio-Persistence-Environment",profile)
                    .post(body.toString().toRequestBody(jsonType)).build());active.set(call)
                if(channel.isClosedForSend)throw CancellationException("Voice stopped")
                call.execute().use { response ->
                    check(current()){ "Original Rust voice host changed" }
                    if(!response.isSuccessful)throw IOException("Rust voice request failed (HTTP ${response.code})")
                    if(op=="transcribe")trySendBlocking(Event.Header(verify(JSONObject(response.body?.string().orEmpty())))).getOrThrow()
                    else {
                        check(response.header("Content-Type")?.startsWith("audio/pcm")==true){ "Rust voice response is not PCM" }
                        trySendBlocking(Event.Header(JSONObject().put("success",true).put("format","pcm16le").put("sampleRate",24000).put("channels",1))).getOrThrow()
                        callbackPcm(checkNotNull(response.body).byteStream()){event->check(current()){ "Original Rust voice host changed" };trySendBlocking(event).getOrThrow()}
                    }
                }
                close()
            } catch(t:Throwable){close(t)} finally {active.set(null);runCatching { if(current())owner.bindVoiceEndpoint(profile,slot,leaseId,null) }}
        }
        awaitClose { active.getAndSet(null)?.cancel();job.cancel() }
    }.flowOn(Dispatchers.IO)
    private fun worker(app:Context,profile:String,op:String,request:JSONObject):Flow<Event> = callbackFlow {
        val handle=AtomicReference<RuntimeExecutionHandle?>()
        val job=launch(Dispatchers.IO){
            try {
                val payload=request.toString().toByteArray(Charsets.UTF_8)
                require(payload.size<=LIMIT){"Voice request exceeds limit"}
                val argv=listOf(RustLocalBridge.componentExecutable(app).absolutePath,"voice-audio-v1")
                val launch=RuntimeLaunchRequest(argv,redirectErrorStream=false)
                val execution=RuntimeEnvironments.native(app).startOwned(app,launch,launchPlan=AndroidHostRuntime.plan(app,launch),executor="android")
                handle.set(execution)
                if(channel.isClosedForSend)throw CancellationException("Voice stopped")
                Thread({runCatching{execution.process.errorStream.use{it.copyTo(OutputStream.nullOutputStream())}}},"voice-worker-stderr-drain").apply{isDaemon=true;start()}
                execution.process.outputStream.use{it.write(payload);it.flush()};payload.fill(0)
                execution.process.inputStream.buffered().use{input ->
                    val receipt=verify(header(input))
                    check(AgentPersistentStorage.configuredProfile(app)==profile){"Voice profile changed"}
                    if(op=="synthesize")check(receipt.optString("format")=="pcm16le"&&receipt.optInt("sampleRate")==24000&&receipt.optInt("channels")==1){"Unexpected voice PCM format"}
                    trySendBlocking(Event.Header(receipt)).getOrThrow()
                    if(op=="synthesize")callbackPcm(input){event->check(AgentPersistentStorage.configuredProfile(app)==profile){"Voice profile changed"};trySendBlocking(event).getOrThrow()}
                }
                check(execution.process.waitFor(15,TimeUnit.SECONDS)&&execution.process.exitValue()==0){"Rust voice worker did not complete"}
                close()
            } catch(t:Throwable){close(t)} finally {handle.getAndSet(null)?.let{if(it.process.isAlive)runCatching{it.terminateTree()}}}
        }
        awaitClose { handle.getAndSet(null)?.let{if(it.process.isAlive)runCatching{it.terminateTree()}};job.cancel() }
    }.flowOn(Dispatchers.IO)
}
