package com.agclio.ui.settings
import java.net.URI
import kotlinx.serialization.json.*
internal const val MCP_IMPORT_LIMIT = 64 * 1024
internal class McpImportEntry(val name:String,val url:String="",val command:List<String> = emptyList(),val headers:Map<String,String> = emptyMap(),val env:Map<String,String> = emptyMap()) {
    val remote:Boolean get()=url.isNotEmpty()
}
private val importName=Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
private val jsonNumber=Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")
private val headerName=Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
private fun validImportUrl(raw:String):URI?=runCatching {
    val uri=URI(raw)
    require(raw.length<=2048&&raw.none{it.isWhitespace()||it.isISOControl()||it=='\\'}&&uri.scheme in setOf("http","https")&&!uri.host.isNullOrBlank()&&uri.userInfo==null&&uri.fragment==null&&uri.rawAuthority?.endsWith(':')!=true&&(uri.port==-1||uri.port in 1..65535))
    uri
}.getOrNull()
private class ImportJson(private val input:String) {
    private var pos=0
    private fun ws(){while(pos<input.length&&input[pos] in " \t\r\n")pos++}
    private fun take(c:Char):Boolean{ws();return if(pos<input.length&&input[pos]==c){pos++;true}else false}
    private fun expect(c:Char){require(take(c))}
    private fun string():JsonPrimitive{
        ws();val start=pos;require(pos<input.length&&input[pos++]=='"')
        while(pos<input.length){when(val c=input[pos++]){
            '\\'->{require(pos<input.length);pos++}
            '"'->return (Json.parseToJsonElement(input.substring(start,pos)) as JsonPrimitive).also{require(it.isString)}
            else->require(c.code>=32)
        }};error("Invalid JSON string")
    }
    private fun value(depth:Int):JsonElement{
        require(depth<=7);ws();require(pos<input.length)
        return when(input[pos]){
            '{'->{expect('{');val fields=linkedMapOf<String,JsonElement>();if(!take('}')){do{
                val key=string().content;require(key !in fields);expect(':');fields[key]=value(depth+1)
            }while(take(','));expect('}')};JsonObject(fields)}
            '['->{expect('[');val values=mutableListOf<JsonElement>();if(!take(']')){do{values.add(value(depth+1))}while(take(','));expect(']')};JsonArray(values)}
            '"'->string()
            't'->{require(input.startsWith("true",pos));pos+=4;JsonPrimitive(true)}
            'f'->{require(input.startsWith("false",pos));pos+=5;JsonPrimitive(false)}
            'n'->{require(input.startsWith("null",pos));pos+=4;JsonNull}
            '-', in '0'..'9'->{
                val first=pos
                while(pos<input.length&&(input[pos] in '0'..'9'||input[pos] in ".eE+-"))pos++
                val token=input.substring(first,pos)
                require(jsonNumber.matches(token))
                Json.parseToJsonElement(token)
            }
            else->error("Invalid JSON value")
        }
    }
    fun root():JsonObject{val obj=value(0) as JsonObject;ws();require(pos==input.length);return obj}
}
private fun JsonElement.text():String=(this as JsonPrimitive).let{require(it.isString);it.content.also{v->require('\u0000' !in v)}}
private fun JsonObject.stringMap(key:String,header:Boolean):Map<String,String>{
    val source=this[key]?:return emptyMap();val obj=source as JsonObject
    require(obj.size<=128)
    if(header)require(obj.keys.map{it.lowercase(java.util.Locale.ROOT)}.distinct().size==obj.size)
    return obj.mapValues{(name,value)->val v=value.text();require(if(header)headerName.matches(name)&&'\r' !in v&&'\n' !in v else name.isNotEmpty()&&'=' !in name&&name.none{it.isISOControl()});v}
}
private fun JsonObject.flag(key:String):Boolean?=this[key]?.let{
    when(it){
        JsonPrimitive(true)->true
        JsonPrimitive(false)->false
        else->error("Invalid enabled/disabled value")
    }
}
internal fun parseSharedMcpImport(raw:String):List<McpImportEntry>?=runCatching{
    require(raw.length<=MCP_IMPORT_LIMIT);val text=raw.trim();require(text.isNotEmpty())
    if(text.startsWith("http://")||text.startsWith("https://")){
        val uri=checkNotNull(validImportUrl(text));val name=uri.host.replace(Regex("[^A-Za-z0-9_-]+"),"-").trim('-','_').take(64).ifEmpty{"mcp-server"}
        require(importName.matches(name));return@runCatching listOf(McpImportEntry(name,url=text))
    }
    val root=ImportJson(text).root()
    val envelope=listOf("mcpServers","context_servers","mcp","mcp_servers").filter{it in root}
    val servers=if(envelope.isEmpty())root else {require(envelope.size==1&&root.size==1);root.getValue(envelope.single()) as JsonObject}
    require(servers.size in 1..32&&servers.keys.map{it.lowercase(java.util.Locale.ROOT)}.distinct().size==servers.size)
    servers.mapNotNull{(name,element)->
        require(importName.matches(name));val obj=element as JsonObject
        val enabled=obj.flag("enabled");val disabled=obj.flag("disabled")
        require(enabled==null||disabled==null||enabled!=disabled)
        if(enabled==false||disabled==true)return@mapNotNull null

        // This import projects only connection settings into SharedMcpDefinition.
        // Extra metadata never sets targets or brings over original tool approvals.
        // Reject unrepresented execution settings such as a nonempty cwd.
        require(obj.keys.all{it in setOf("url","serverUrl","command","args","headers","http_headers","env","environment",
            "type","transport","enabled","disabled","description","timeout","alwaysAllow","metadata","_meta","cwd")})
        require(obj["cwd"]?.let{it==JsonNull||it.text().isEmpty()}!=false)
        val type=obj["type"]?.text();val transport=obj["transport"]?.text();require(type==null||transport==null||type==transport)
        require(!("url" in obj&&"serverUrl" in obj)&&!("headers" in obj&&"http_headers" in obj)&&!("env" in obj&&"environment" in obj))
        val kind=type?:transport;val url=(obj["url"]?:obj["serverUrl"])?.text()
        if(url!=null){
            require(kind==null||kind in setOf("http","streamable-http","streamableHttp","remote"));require("command" !in obj&&"args" !in obj&&"env" !in obj&&"environment" !in obj&&validImportUrl(url)!=null)
            McpImportEntry(name,url=url,headers=obj.stringMap(if("http_headers" in obj)"http_headers" else "headers",true))
        }else{
            require(kind==null||kind in setOf("stdio","local"));require("headers" !in obj&&"http_headers" !in obj)
            val argv=when(val cmd=checkNotNull(obj["command"])){
                is JsonArray -> {require("args" !in obj);cmd.map{it.text()}}
                else -> listOf(cmd.text())+(obj["args"]?.let{it as JsonArray}?:JsonArray(emptyList())).map{it.text()}
            }
            require(argv.size in 1..257&&argv.first().isNotBlank()&&argv.first().none{it.isISOControl()})
            McpImportEntry(name,command=argv,env=obj.stringMap(if("environment" in obj)"environment" else "env",false))
        }
    }
}.getOrNull()
