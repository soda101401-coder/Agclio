package com.agclio.data.daemon

import com.agclio.data.local.LocalLspHost
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.SharedHttpClient
import com.agclio.data.remote.BridgeHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class LspPosition(val line:Int,val character:Int)
data class LspRange(val start:LspPosition,val end:LspPosition)
data class LspDiagnostic(val range:LspRange,val severity:Int,val message:String,val source:String?)
data class LspDiagnosticFrame(val version:Long?,val diagnostics:List<LspDiagnostic>)
data class LspLocation(val path:String,val position:LspPosition)
data class LspCompletion(val label:String,val detail:String,val insertText:String,val range:LspRange?)

object LspPositionCodec {
    /** The editor and negotiated LSP both use UTF-16; do not split a surrogate pair. */
    fun column(line:String,character:Int):Int {
        val clean=line.removeSuffix("\r")
        val col=character.coerceIn(0,clean.length)
        return if(col in 1 until clean.length && clean[col].isLowSurrogate() && clean[col-1].isHighSurrogate()) col-1 else col
    }
    fun validRange(text:String,range:LspRange):Boolean{
        val lines=text.split('\n')
        fun valid(p:LspPosition)=p.line in lines.indices && p.character in 0..lines[p.line].removeSuffix("\r").length &&
            column(lines[p.line],p.character)==p.character
        return valid(range.start)&&valid(range.end)&&(range.start.line<range.end.line ||
            range.start.line==range.end.line && range.start.character<=range.end.character)
    }
}

object LspApiClient {
    private val jsonMedia="application/json; charset=utf-8".toMediaType()
    private val http by lazy { BridgeHttpClient.client.newBuilder().retryOnConnectionFailure(false).build() }

    class Document(val connection:LocalLspHost.Connection) {
        private val sync=Mutex()
        @Volatile var version=0L
            private set
        private var text:String?=null
        val capabilities get()=connection.capabilities
        fun supports(name:String):Boolean = capabilities.has(name) && !capabilities.isNull(name) && capabilities.opt(name)!=false

        private fun request(path:String):Request.Builder = Request.Builder()
            .url(connection.configuredEndpoint.trimEnd('/')+path)
            .tag(RustPublicServices.IdeRequest::class.java,RustPublicServices.IdeRequest)
            .tag(RustPublicServices.EditorRequest::class.java,RustPublicServices.EditorRequest(connection.editorScope))
            .tag(LocalLspHost.Connection::class.java,connection)

        private suspend fun call(path:String,body:JSONObject):JSONObject=runInterruptible(Dispatchers.IO){
            check(connection.isCurrent()){"LSP document owner changed"}
            val req=request(path).post(body.toString().toRequestBody(jsonMedia)).build()
            http.newCall(req).execute().use { response ->
                val value=JSONObject(response.body?.string().orEmpty())
                if(!response.isSuccessful || !value.optBoolean("success"))throw IOException(value.optString("error").ifBlank{"LSP HTTP ${response.code}"})
                check(connection.isCurrent()){"LSP document owner changed"}
                value
            }
        }

        suspend fun syncText(next:String):Long=sync.withLock{
            if(text==next && version>0)return@withLock version
            val desired=version+1
            val result=call(if(version==0L)"/api/lsp/open" else "/api/lsp/change",connection.owner().put("text",next).put("version",desired))
            check(result.getLong("version")==desired){"LSP document acknowledgement revision changed"}
            text=next;version=desired;version
        }

        suspend fun query(operation:String,expectedText:String,position:LspPosition):Any?{
            val revision=syncText(expectedText)
            val result=call("/api/lsp/$operation",connection.owner().put("version",revision)
                .put("line",position.line).put("character",position.character))
            check(result.getLong("version")==revision && version==revision){"LSP document changed during request"}
            return result.opt("result").takeUnless { it==JSONObject.NULL }
        }

        fun observeDiagnostics()=callbackFlow<LspDiagnosticFrame>{
            val url=(connection.configuredEndpoint.trimEnd('/')+"/api/lsp/diagnostics/ws").toHttpUrl().newBuilder()
                .addQueryParameter("serverId",connection.serverId).addQueryParameter("documentId",connection.documentId).build()
            val raw=request("/api/lsp/diagnostics/ws").url(url).build()
            val routed=RustPublicServices.route(raw) ?: throw IOException("LSP diagnostics owner unavailable")
            val socket=SharedHttpClient.root.newWebSocket(routed,object:WebSocketListener(){
                override fun onMessage(webSocket:WebSocket,text:String){
                    if(!connection.isCurrent()){close(IOException("LSP document owner changed"));return}
                    val frame=runCatching{JSONObject(text)}.getOrNull()?:return
                    if(frame.optBoolean("closed")){close();return}
                    if(frame.optString("uri")!=connection.uri)return
                    val incoming=frame.optLong("version",-1).takeIf{it>=0}
                    val items=frame.optJSONArray("diagnostics")?:return
                    trySend(LspDiagnosticFrame(incoming,items.objects().mapNotNull { item ->
                        val range=item.optJSONObject("range")?.range() ?: return@mapNotNull null
                        LspDiagnostic(range,item.optInt("severity",1),item.optString("message"),item.optString("source").takeIf(String::isNotBlank))
                    }))
                }
                override fun onClosing(webSocket:WebSocket,code:Int,reason:String){webSocket.close(code,null)}
                override fun onClosed(webSocket:WebSocket,code:Int,reason:String){close()}
                override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?){close(t)}
            })
            awaitClose{socket.cancel()}
        }.conflate()

        fun locations(raw:Any?):List<LspLocation>{
            val items=when(raw){is JSONArray->raw.objects();is JSONObject->listOf(raw);else->emptyList()}
            return items.mapNotNull {
                val uri=it.optString("targetUri").ifBlank{it.optString("uri")}
                val path=connection.hostLocation(uri)?:return@mapNotNull null
                val range=(it.optJSONObject("targetSelectionRange")?:it.optJSONObject("range"))?.range()?:return@mapNotNull null
                LspLocation(path,range.start)
            }
        }
    }

    fun completion(raw:Any?):List<LspCompletion>{
        val items=when(raw){is JSONArray->raw;is JSONObject->raw.optJSONArray("items");else->null}?:return emptyList()
        return items.objects().mapNotNull { item->
            // Snippets, commands and multi-file/additional edits are not silently translated into ordinary edits.
            if(item.optInt("insertTextFormat",1)!=1 || item.optJSONArray("additionalTextEdits")?.length()?.let{it>0}==true ||
                item.optJSONObject("command")!=null)return@mapNotNull null
            val label=item.optString("label").takeIf(String::isNotBlank)?:return@mapNotNull null
            val edit=item.optJSONObject("textEdit")
            val range=edit?.optJSONObject("range")?.range()
            if(edit!=null && range==null)return@mapNotNull null
            LspCompletion(label,item.optString("detail"),edit?.optString("newText")?:item.optString("insertText",label),range)
        }.take(40)
    }

    fun hover(raw:Any?):String?{
        fun content(value:Any?):String=when(value){
            is String->value
            is JSONObject->value.optString("value")
            is JSONArray->(0 until value.length()).joinToString("\n"){content(value.opt(it))}
            else->""
        }
        return content((raw as? JSONObject)?.opt("contents")).takeIf(String::isNotBlank)
    }

    private fun JSONArray.objects():List<JSONObject> = (0 until length()).mapNotNull(::optJSONObject)
    private fun JSONObject.position():LspPosition?{
        val line=optInt("line",-1);val column=optInt("character",-1)
        return if(line>=0 && column>=0)LspPosition(line,column)else null
    }
    private fun JSONObject.range():LspRange?{
        val start=optJSONObject("start")?.position()?:return null
        val end=optJSONObject("end")?.position()?:return null
        return LspRange(start,end)
    }
}
