package com.agclio.ui.run

import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R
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
import com.agclio.data.local.AndroidDesignPreviewHost
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.run.*
import com.agclio.data.webpreview.*
import com.agclio.ui.designsystem.*
import kotlinx.coroutines.*
import org.json.*
import java.io.File

/** Rendering is performed by the project's actual framework tool; never generate substitute HTML. */
@Composable
internal fun DesignPreviewPanel(runs:List<RunEntry>,visible:Boolean,target:()->DesignTarget?,stillSelected:(DesignTarget)->Boolean,navigate:()->Unit){
    val app=LocalContext.current
    val owner=remember(visible){target()}
    val bridge=remember(owner){com.agclio.data.session.AgclioV2ServicesClient.forPinnedSharedBridge()}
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
    suspend fun enqueue(text:String,imagePath:String?=null,stillRendered:()->Boolean={true}):Boolean{
        if(owner==null||!stillSelected(owner)) {error="Select or reopen the current CLI conversation first";return false}
        return try{
            check(stillRendered()){"Preview changed; reopen it before sending to chat"}
            bridge.verifyDesignTarget(owner)
            check(stillRendered()){"Preview changed; reopen it before sending to chat"}
            check(stillSelected(owner)){"Conversation changed; reopen preview"}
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
            val output=run.session?.terminalSession?.emulator?.screen?.getTranscriptText().orEmpty()
            val url=flutterPreviewUrl(output)
            if(url!=null){flutterUrl=url;WebPreviewBridge.requestOpen(url,run.previewSource(url));break}
            if(run.status!=RunStatus.RUNNING){error="Flutter preview did not emit widget_preview.started";break}
            delay(500)
        }
    }
    Column(Modifier.fillMaxSize()){
        DsTopBarSelector(options=listOf("Web","Compose","Flutter").map{DsSegmentOption(it,it)},selected=mode,onSelect={mode=it;error=""})
        if(error.isNotBlank()) Text(error)
        when(mode){
            "Web"->Box(Modifier.weight(1f)){WebPreviewPanel(runs,visible,owner,stillSelected){text,path,stillRendered->enqueue(text,path,stillRendered)}}
            "Flutter"->{
                Text(stringResource(R.string.design_preview_flutter_subtitle))
                DsButton(text=stringResource(if(flutterRun==null) R.string.design_preview_start else R.string.design_preview_stop),onClick={
                    if(flutterRun!=null){flutterRun?.let(RunManager::stop);flutterRun=null;flutterUrl=null}
                    else perform{val o=requireOwner();flutterRun=RunManager.start(app,"Flutter Widget Preview","flutter widget-preview start --web-server --machine",o.cwd,"design-preview",designTarget=o).id}
                })
                if(flutterUrl!=null) Box(Modifier.weight(1f)){WebPreviewPanel(runs,visible,owner,stillSelected,requireRunSource=true){text,path,stillRendered->enqueue("Flutter rendered Web surface (DOM only; not a native widget source location)\n"+text,path,stillRendered)}}
            }
            else -> Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text(stringResource(R.string.design_preview_compose_subtitle))
                DsTextField(module,{module=it},label=stringResource(R.string.design_preview_gradle_module))
                DsButton(stringResource(R.string.design_preview_find),kind=DsButtonKind.SECONDARY,onClick={perform{
                    val o=requireOwner()
                    val receipt=AndroidDesignPreviewHost.discover(app,o.runtimeId,o.cwd,module)
                    requireOwner()
                    previews=previewFqns(receipt).distinct().take(200)
                    check(previews.isNotEmpty()){"No actual @Preview functions were reported"}
                }},enabled=!busy)
                previews.forEach{item->DsButton(item,{fqn=item},kind=DsButtonKind.TEXT)}
                DsTextField(fqn,{fqn=it},label=stringResource(R.string.design_preview_fqn_label))
                DsButton(stringResource(R.string.design_preview_render),kind=DsButtonKind.SECONDARY,onClick={perform{
                    val o=requireOwner()
                    require(fqn in previews){"Discover an actual preview first"}
                    image=null;tree=null;selected=null
                    val frame=AndroidDesignPreviewHost.render(app,o.runtimeId,o.cwd,module,fqn)
                    val bytes=frame.image
                    val options=BitmapFactory.Options().apply{inJustDecodeBounds=true}
                    BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
                    require(options.outWidth in 1..2400&&options.outHeight in 1..2400)
                    val bitmap=checkNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
                    requireOwner();image=bitmap;tree=JSONObject().put("nodes",frame.componentTree)
                }},enabled=!busy&&fqn in previews)
                if(busy)DsButton(stringResource(R.string.accounts_ui_cancel),{job?.cancel()},kind=DsButtonKind.SECONDARY)
                image?.let{bitmap->
                    Image(bitmap.asImageBitmap(),contentDescription=fqn,modifier=Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat()/bitmap.height).pointerInput(bitmap,tree){
                        detectTapGestures{p->selected=hitComponent(tree,p.x/size.width*bitmap.width,p.y/size.height*bitmap.height,fqn)}
                    })
                }
                selected?.let{node->
                    Text(node.optString("name","Selected component"))
                    Text(node.opt("sourceLocation")?.toString().orEmpty())
                    if(previewSourceKind(node,fqn)!="preview_package_hash_match")Text(stringResource(R.string.design_preview_source_unavailable))
                }
                DsTextField(note,{note=it},label=stringResource(R.string.design_preview_change_note),singleLine=false)
                DsSettingsRow(title=stringResource(R.string.design_preview_include_screenshot),trailing={DsSwitch(checked=includeImage,onCheckedChange={includeImage=it})})
                DsButton(stringResource(R.string.design_preview_send_to_chat),onClick={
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
