package ai.antigem.data.session

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ProviderNativeAuthWireTest {
 @Test fun exactNativeActionAndOwner()=runBlocking {
   var calls=0;val http=OkHttpClient.Builder().addInterceptor{chain->
      calls++;val req=chain.request();assertEquals("/api/v2/auth/action",req.url.encodedPath);assertEquals("work",req.url.queryParameter("profile"));assertEquals("rt1",req.url.queryParameter("runtimeId"));assertEquals("work",req.header(AgclioV2ServicesClient.PROFILE_HEADER));val bytes=Buffer();req.body!!.writeTo(bytes);val body=SessionRuntimeJson.parseToJsonElement(bytes.readUtf8()) as JsonObject;assertEquals(JsonPrimitive("dsh"),body["provider"]);assertEquals(JsonPrimitive("account_start_sign_in"),body["action"])
      Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("""{"success":true,"profile":"work","result":{"attemptId":"native"}}""".toResponseBody()).build()
   }.build()
   val client=AgclioV2ServicesClient({"http://localhost"},httpClient=http)
   val result=client.providerAuthAction(ProviderId.DSH,"account_start_sign_in",profile="work",runtimeId="rt1").getOrThrow() as JsonObject
   assertEquals(JsonPrimitive("native"),result["attemptId"]);assertEquals(1,calls)
   assertTrue(client.providerAuthAction(ProviderId.DSH,"sign_out",profile="work",runtimeId="rt1",mayDispatch={false}).isFailure);assertEquals(1,calls)
 }
 @Test fun mutationNeverWakeReplays()=runBlocking{
   var calls=0;var wakes=0;val http=OkHttpClient.Builder().addInterceptor{chain->
     calls++;Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503).message("Unavailable").body("""{"success":false,"code":"RUNTIME_SLEEPING","wakeRequired":true,"error":"sleeping"}""".toResponseBody()).build()
   }.build();val client=AgclioV2ServicesClient({"http://localhost"},httpClient=http);client.onWakeRequired={wakes++;true}
   assertTrue(client.providerAuthAction(ProviderId.DSH,"set_api_key",profile="work",runtimeId="rt1").isFailure);assertEquals(1,calls);assertEquals(0,wakes)
 }

 @Test
 fun passiveAccountSnapshotDisablesHostWake() = runBlocking {
   val http = OkHttpClient.Builder().addInterceptor { chain ->
     val request = chain.request()
     assertEquals("false", request.url.queryParameter("wake"))
     Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
       .body("""{"success":true,"profile":"work","result":{"generation":"active"}}""".toResponseBody())
       .build()
   }.build()
   val client = AgclioV2ServicesClient({ "http://localhost" }, httpClient = http)
   val result = client.providerAuthAction(
     ProviderId.DSH, "account_snapshot", profile = "work", runtimeId = "rt1", allowHostWake = false,
   ).getOrThrow() as JsonObject
   assertEquals(JsonPrimitive("active"), result["generation"])
 }
}
