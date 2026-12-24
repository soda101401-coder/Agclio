package ai.antigem.ui.run

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

// Adapter for the actual Android CLI JSON receipt and Flutter tool machine event.
internal fun walkJson(value:Any?,visit:(JSONObject)->Unit){
    val pending=java.util.ArrayDeque<Any>()
    if(value!=null)pending.add(value)
    var remaining=20000
    while(pending.isNotEmpty()&&remaining-->0){
        when(val item=pending.removeFirst()){
            is JSONObject->{visit(item);item.keys().forEach{key->item.opt(key)?.let(pending::addLast)}}
            is JSONArray->for(i in 0 until minOf(item.length(),20000))item.opt(i)?.let(pending::addLast)
        }
    }
}
internal fun previewFqns(value:Any?):List<String> = buildList{walkJson(value){o->o.optString("methodFqn").takeIf(String::isNotBlank)?.let(::add)}}
internal fun previewArtifact(value:Any?):JSONObject?{
    var result:JSONObject?=null
    walkJson(value){if(result==null&&it.has("imagePath")&&it.has("componentTreePath"))result=it}
    return result
}
internal fun flutterPreviewUrl(output:String):String?{
    return output.lineSequence().mapNotNull{line->runCatching{
        val event=JSONArray(line.trim())
        val item=(0 until event.length()).map{event.getJSONObject(it)}.first{it.optString("event")=="widget_preview.started"}
        val url=item.getJSONObject("params").getString("url");val uri=URI(url)
        require(uri.scheme=="http"&&uri.host in listOf("localhost","127.0.0.1","[::1]")&&uri.port in 1..65535&&uri.userInfo==null)
        url
    }.getOrNull()}.lastOrNull()
}

/**
 * Google CLI component trees carry a basename, line and Java package hash, not
 * an absolute source path. Treat that match as evidence, not a file identity.
 */
private fun previewPackageHash(methodFqn:String):Int? =
    methodFqn.substringBeforeLast('.', "").substringBeforeLast('.', "").takeIf{it.isNotBlank()}?.hashCode()

internal fun previewSourceKind(node:JSONObject,methodFqn:String):String {
    val source=node.optJSONObject("sourceLocation")?:return "unresolved"
    if(source.optString("fileName").isBlank()||source.optInt("lineNumber",0)<=0||!source.has("packageHash"))return "unresolved"
    return if(previewPackageHash(methodFqn)==source.optInt("packageHash"))"preview_package_hash_match" else "other_package"
}

/** Prefer a source-package node over framework internals for the exact same
 * rendered region. Never snap a smaller unrelated region to a large parent.
 */
internal fun hitComponent(value:Any?,x:Float,y:Float,methodFqn:String):JSONObject? {
    var selected:JSONObject?=null
    var area=Double.MAX_VALUE
    var preferred=false
    walkJson(value){node->
        val b=node.optJSONObject("bounds")?:return@walkJson
        val left=b.optDouble("left",b.optDouble("x"));val top=b.optDouble("top",b.optDouble("y"))
        val right=b.optDouble("right",left+b.optDouble("width"));val bottom=b.optDouble("bottom",top+b.optDouble("height"))
        val a=(right-left)*(bottom-top)
        if(!a.isFinite()||a<=0||x<left||x>right||y<top||y>bottom)return@walkJson
        val candidatePreferred=previewSourceKind(node,methodFqn)=="preview_package_hash_match"
        if(a<area||a==area&&(!preferred||candidatePreferred)){
            area=a;selected=node;preferred=candidatePreferred
        }
    }
    return selected
}
