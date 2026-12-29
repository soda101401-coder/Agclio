package com.agclio.data.session

import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.routeSharedBridge
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyBridgeService
import com.agclio.data.remote.hubSocketMessages
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONObject

/** Pinned authenticated native auth stream. Driver validates provider-specific owner and frames. */
fun nativeAuthMessages(provider:ProviderId,action:String,profile:String,runtimeId:String?,generation:String?=null,
    extraHeaders:Map<String,String> = emptyMap(),mayDispatch:()->Boolean={true},providerEvents:Boolean=false,includeTransportOpened:Boolean=false):Flow<JsonObject> {
    val route=RustPublicServices.sharedBridgeScope()
    val base=AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    fun current()=mayDispatch()&&route==RustPublicServices.sharedBridgeScope()&&base==AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    return flow {
        check(current()){ "Native authentication scope changed" }
        val url=(base+if(providerEvents)"/api/v2/providers/stream" else "/api/v2/auth/stream").toHttpUrl().newBuilder().addQueryParameter("provider",provider.wire)
            .addQueryParameter("profile",profile).addQueryParameter("action",action).apply{
                runtimeId?.let{addQueryParameter("runtimeId",it)};generation?.let{addQueryParameter("generation",it)}
            }.build()
        val builder=Request.Builder().url(url).apply{extraHeaders.forEach{(k,v)->header(k,v)}}.header(AgclioV2ServicesClient.PROFILE_HEADER,profile)
        val request=RustPublicServices.routeSharedBridge(builder.build(),route,AgclioSessionClient.CAPABILITY)
        check(current()){ "Native authentication scope changed" }
        AgyBridgeService.instance.hubSocketMessages(request,::current,includeTransportOpened).collect{message->
            check(current()){ "Native authentication scope changed" }
            emit(SessionRuntimeJson.parseToJsonElement(message.toString()) as JsonObject)
        }
    }
}

class AgyNativeAuthReceipt(val runtimeId:String,val generation:Long,val native:JSONObject)

suspend fun AgclioV2ServicesClient.runAgyNativeAuthStream(action:String,profile:String,runtimeId:String?,
    mayDispatch:()->Boolean,expectedGeneration:Long?=null,onUrl:(String)->Unit={}):AgyNativeAuthReceipt {
    require(action=="login"||action=="logout")
    val scope=RustPublicServices.sharedBridgeScope();val base=AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    fun current()=mayDispatch()&&scope==RustPublicServices.sharedBridgeScope()&&base==AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    check(current()){ "AGY authentication scope changed" }
    val descriptor=providerAuthAction(ProviderId.AGY,action,profile=profile,runtimeId=runtimeId,mayDispatch=::current).getOrThrow() as JsonObject
    fun str(key:String)=(descriptor[key] as? JsonPrimitive)?.takeIf{it.isString}?.contentOrNull
    val boundRuntime=checkNotNull(str("runtimeId")?.takeIf{it.isNotBlank()});val generation=checkNotNull((descriptor["generation"] as? JsonPrimitive)?.longOrNull)
    check(current()&&str("provider")=="agy"&&str("profile")==profile&&str("action")==action&&str("executionMode")=="nativeInteractiveStream"&&str("streamPath")=="/api/v2/auth/stream"&&(runtimeId==null||runtimeId==boundRuntime)&&(expectedGeneration==null||expectedGeneration==generation)){"AGY authentication owner changed"}
    val frame=withTimeout(if(action=="login")130_000L else 35_000L){
        nativeAuthMessages(ProviderId.AGY,action,profile,boundRuntime,generation.toString(),mayDispatch=::current).first{item->
            val message=JSONObject(item.toString())
            check(current()&&message.getLong("generation")==generation){"AGY authentication generation changed"}
            when(message.optString("type")){
                "url"->{if(action=="login"){val link=message.getString("url");val uri=java.net.URI(link);check(uri.scheme=="https"&&!uri.host.isNullOrBlank()&&uri.rawUserInfo==null){"Invalid AGY sign-in URL"};onUrl(link)};false}
                "result"->true
                else->false
            }
        }
    }
    val result=JSONObject(frame.toString());check(current()){ "AGY authentication scope changed" }
    check(result.optBoolean("success")){result.optString("error","AGY native authentication did not complete")}
    return AgyNativeAuthReceipt(boundRuntime,generation,checkNotNull(result.optJSONObject("response")){"Missing AGY native authentication receipt"})
}
