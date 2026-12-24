package ai.antigem.ui.run

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.run.*
import ai.antigem.data.webpreview.*
import ai.antigem.ui.designsystem.*
import kotlinx.coroutines.*
import org.json.*
import java.io.File
import java.net.URI
import java.util.UUID

/** Rendering is performed by the project's actual framework tool; never generate substitute HTML. */
@Composable
internal fun DesignPreviewPanel(runs:List<RunEntry>,visible:Boolean,target:()->DesignTarget?,stillSelected:(DesignTarget)->Boolean,navigate:()->Unit){
    val app=LocalContext.current
    val owner=remember(visible){target()}
    val bridge=remember(owner){ai.antigem.data.session.AgclioV2ServicesClient.forPinnedSharedBridge()}
    val jobScope=rememberCoroutineScope()
    var mode by remember{mutableStateOf("Web")}
    var error by remember(owner){mutableStateOf("")}
    var module by remember(owner){mutableStateOf(":app")}
    var fqn by remember(owner){mutableStateOf("")}
    var previews by remember(owner){mutableStateOf(emptyList<String>())}
    var image by remember(owner){mutableStateOf<android.graphics.Bitmap?>(null)}
    var tree by remember(owner){mutableStateOf<JSONObject?>(null)}
    var selected by remember(owner){mutableStateOf<JSONObject?>(null)}
    var note by remember(owner){mutableStateOf("")}
    var includeImage by remember(owner){mutableStateOf(false)}
    var busy by remember{mutableStateOf(false)}
    var job by remember{mutableStateOf<Job?>(null)}
    var flutterRun by remember(owner){mutableStateOf<String?>(null)}
    var flutterUrl by remember(owner){mutableStateOf<String?>(null)}
    suspend fun requireOwner():DesignTarget=checkNotNull(owner).also {
        check(stillSelected(it)){"Conversation or workspace changed; reopen preview"}
        check(!AuthPreferences.isRemoteEndpoint()){"This renderer requires its local project host"}
        check(RuntimeEnvironments.current(app).id==it.runtimeId){"Selected runtime does not own the conversation"}
        bridge.verifyDesignTarget(it)
    }
    suspend fun enqueue(text:String,imagePath:String?=null):Boolean{
        if(owner==null||!stillSelected(owner)) {error="Select or reopen the current CLI conversation first";return false}
        return try{
            bridge.verifyDesignTarget(owner)
            check(owner!=null&&stillSelected(owner)){"Conversation changed; reopen preview"}
            check(RunPanel.designHandoff.compareAndSet(null,DesignHandoff(owner,text.take(12000),imagePath))){"A previous selection is still waiting for its conversation"}
            navigate();true
        }catch(c:CancellationException){throw c}catch(e:Exception){error=e.message.orEmpty().take(500);false}
    }
    fun perform(block:suspend()->Unit){
        if(busy)return
        busy=true;error=""
        job=jobScope.launch{
            try{block()}catch(c:CancellationException){throw c}catch(e:Exception){error=e.message.orEmpty().take(500)}
            finally{busy=false}
        }
    }
    LaunchedEffect(visible,owner,mode){if(!visible||mode!="Flutter"){flutterRun?.let(RunManager::stop);flutterRun=null;flutterUrl=null}}
    DisposableEffect(owner){onDispose{job?.cancel();flutterRun?.let(RunManager::stop)}}
    LaunchedEffect(flutterRun,runs,visible){
        val id=flutterRun?:return@LaunchedEffect
        while(visible&&owner!=null&&stillSelected(owner)&&flutterUrl==null){
            val run=runs.firstOrNull{it.id==id}?:break
            val output=run.session.terminalSession.emulator?.screen?.getTranscriptText().orEmpty()
            val url=flutterPreviewUrl(output)
            if(url!=null){flutterUrl=url;WebPreviewBridge.requestOpen(url);break}
            if(run.status!=RunStatus.RUNNING){error="Flutter preview did not emit widget_preview.started";break}
            delay(500)
        }
    }
    Column(Modifier.fillMaxSize()){
        DsTopBarSelector(options=listOf("Web","Compose","Flutter").map{DsSegmentOption(it,it)},selected=mode,onSelect={mode=it;error=""})
        if(error.isNotBlank()) Text(error)
        when(mode){
            "Web"->Box(Modifier.weight(1f)){WebPreviewPanel(runs,visible,::enqueue)}
            "Flutter"->{
                Text("Flutter Widget Previewer · actual Dart source, Web renderer (not Android device)")
                DsButton(text=if(flutterRun==null)"Start widget preview" else "Stop widget preview",onClick={
                    if(flutterRun!=null){flutterRun?.let(RunManager::stop);flutterRun=null;flutterUrl=null}
                    else perform{val o=requireOwner();flutterRun=RunManager.start(app,"Flutter Widget Preview","flutter widget-preview start --web-server --machine",o.cwd,"design-preview").id}
                })
                if(flutterUrl!=null) Box(Modifier.weight(1f)){WebPreviewPanel(runs,visible){text,path->enqueue("Flutter rendered Web surface (DOM only; not a native widget source location)\n"+text,path)}}
            }
            else -> Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text("Compose · actual project @Preview via Android CLI")
                DsTextField(module,{module=it},label="Gradle module")
                DsButton("Discover previews",onClick={perform{
                    val o=requireOwner();val rt=RuntimeEnvironments.current(app)
                    require(module.startsWith(":")&&!module.any(Char::isWhitespace))
                    val cwd=RuntimeEnvironments.projectPathForRuntime(app,rt,o.cwd)
                    val result=rt.executeArgv(listOf("android","preview","list",module,"--format=json"),120,cwd)
                    check(result.exitCode==0){result.output.takeLast(500)}
                    previews=previewFqns(JSONTokener(result.output).nextValue()).distinct().take(200)
                    check(previews.isNotEmpty()){"No actual @Preview functions were reported"}
                }},enabled=!busy)
                previews.forEach{item->DsButton(item,{fqn=item},kind=DsButtonKind.TEXT)}
                DsTextField(fqn,{fqn=it},label="Preview FQN")
                DsButton("Render source",onClick={perform{
                    val o=requireOwner();val rt=RuntimeEnvironments.current(app)
                    require(fqn in previews){"Discover an actual preview first"}
                    image=null;tree=null;selected=null
                    val cwd=RuntimeEnvironments.projectPathForRuntime(app,rt,o.cwd)
                    val dir=rt.temporaryPath.trimEnd('/')+"/agclio-design-"+UUID.randomUUID()
                    val mk=rt.executeArgv(listOf("mkdir","-m","700",dir),10,cwd);check(mk.exitCode==0)
                    try{
                        val result=rt.executeArgv(listOf("android","preview","render",module,"--fqn="+fqn,"--component-tree","--format=json","--output="+dir),120,cwd)
                        check(result.exitCode==0){result.output.takeLast(500)}
                        val artifact=previewArtifact(JSONTokener(result.output).nextValue())?:error("Renderer did not report preview artifacts")
                        fun file(key:String):File{
                            val path=artifact.getString(key)
                            val guest=if(path.startsWith("/"))path else "$dir/$path"
                            require(guest.startsWith("$dir/"))
                            val base=checkNotNull(RuntimeEnvironments.guestHostFile(app,rt,dir)).canonicalFile
                            val resultFile=checkNotNull(RuntimeEnvironments.guestHostFile(app,rt,guest)).canonicalFile
                            require(resultFile.path.startsWith(base.path+File.separator)&&resultFile.isFile&&resultFile.length()<=4*1024*1024)
                            return resultFile
                        }
                        val png=file("imagePath")
                        val options=BitmapFactory.Options().apply{inJustDecodeBounds=true}
                        BitmapFactory.decodeFile(png.path,options)
                        require(options.outWidth in 1..2400&&options.outHeight in 1..2400)
                        val bitmap=checkNotNull(BitmapFactory.decodeFile(png.path))
                        val nodes=JSONTokener(file("componentTreePath").readText()).nextValue()
                        require(nodes is JSONObject||nodes is JSONArray)
                        requireOwner();image=bitmap;tree=JSONObject().put("nodes",nodes)
                    }finally{withContext(NonCancellable){rt.executeArgv(listOf("rm","-rf","--",dir),15,cwd)}}
                }},enabled=!busy&&fqn in previews)
                if(busy)DsButton("Cancel",{job?.cancel()})
                image?.let{bitmap->
                    Image(bitmap.asImageBitmap(),contentDescription=fqn,modifier=Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat()/bitmap.height).pointerInput(bitmap,tree){
                        detectTapGestures{p->selected=hitComponent(tree,p.x/size.width*bitmap.width,p.y/size.height*bitmap.height,fqn)}
                    })
                }
                selected?.let{node->
                    Text(node.optString("name","Selected component"))
                    Text(node.opt("sourceLocation")?.toString().orEmpty())
                    if(previewSourceKind(node,fqn)!="preview_package_hash_match")Text("Source is outside the preview package or unavailable")
                }
                DsTextField(note,{note=it},label="Requested change",singleLine=false)
                DsSettingsRow(title="Attach selected region image",trailing={DsSwitch(checked=includeImage,onCheckedChange={includeImage=it})})
                DsButton("Send selection to chat",onClick={
                    val node=selected?:return@DsButton
                    val details=JSONObject()
                    for(k in listOf("name","bounds","sourceLocation","semantics","modifiers")) if(node.has(k))details.put(k,node.opt(k))
                    details.put("sourceKind",previewSourceKind(node,fqn))
                    perform{
                        val path=if(includeImage)cropDesignImage(app,checkNotNull(image),checkNotNull(componentBounds(node))) else null
                        if(!enqueue("Compose source preview: $fqn\nSelected component: "+details.toString().take(4000)+"\nRequested change: "+note.take(1000),path))path?.let{File(it).delete()}
                    }
                },enabled=selected!=null&&!busy)
            }
        }
    }
}

internal fun componentBounds(node:JSONObject):android.graphics.RectF?{
    val b=node.optJSONObject("bounds")?:return null
    val l=b.optDouble("left",b.optDouble("x"));val t=b.optDouble("top",b.optDouble("y"))
    val r=b.optDouble("right",l+b.optDouble("width"));val d=b.optDouble("bottom",t+b.optDouble("height"))
    return if(listOf(l,t,r,d).all{it.isFinite()}&&r>l&&d>t)android.graphics.RectF(l.toFloat(),t.toFloat(),r.toFloat(),d.toFloat())else null
}
internal fun cropDesignImage(context:android.content.Context,bitmap:android.graphics.Bitmap,bounds:android.graphics.RectF):String{
    val l=bounds.left.toInt().coerceIn(0,bitmap.width);val t=bounds.top.toInt().coerceIn(0,bitmap.height)
    val r=kotlin.math.ceil(bounds.right).toInt().coerceIn(0,bitmap.width);val b=kotlin.math.ceil(bounds.bottom).toInt().coerceIn(0,bitmap.height)
    require(r>l&&b>t){"Selection is outside the visible image"}
    val crop=android.graphics.Bitmap.createBitmap(bitmap,l,t,r-l,b-t)
    val destination=File.createTempFile("design-selection-",".png",context.cacheDir)
    try{destination.outputStream().use{check(crop.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))};return destination.path}
    catch(e:Exception){destination.delete();throw e}
    finally{if(crop!==bitmap)crop.recycle()}
}
