package com.agclio.ui.ide

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.data.daemon.*
import com.agclio.data.local.*
import com.agclio.data.preferences.AuthPreferences
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class LspCapture(val path:String,val text:String,val position:LspPosition)
private sealed interface LspDetails {
    data class Hover(val text:String):LspDetails
    data class Completion(val capture:LspCapture,val items:List<LspCompletion>):LspDetails
    data class Locations(val items:List<LspLocation>):LspDetails
    data class Problems(val items:List<LspDiagnostic>):LspDetails
}

@Composable
internal fun IdeLspOverlay(tab:OpenTab,project:ProjectItem?,view:CodeEditorView?,visible:Boolean,modifier:Modifier=Modifier){
    val recipe=remember(tab.path){LspServerRecipe.forFile(tab.path)}?:return
    val root=project?.path?:return
    val editorScope=tab.editorScope?:return
    if(tab.isExternal || tab.isReadOnly || tab.isDiff || tab.homeMarker!=null || !visible || AuthPreferences.isRemoteEndpoint())return
    val context=LocalContext.current
    val profile by AgentPersistentStorage.observeActiveProfile(context).collectAsStateWithLifecycle(initialValue=null)
    val environment by AuthPreferences.getInstance(context).observeEnvironmentType().collectAsStateWithLifecycle(initialValue="")
    val executor by LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val auth by AuthPreferences.getInstance(context).observeRemoteRequestHeaders().collectAsStateWithLifecycle(initialValue=AuthPreferences.currentFramedHeader to AuthPreferences.edgeHeader())
    val pressure by LocalAgentLifecycleSignal.window.collectAsStateWithLifecycle()
    key(tab.path,root,editorScope,profile,environment,executor,auth,pressure.pressure){
        if(!pressure.pressure) ScopedLspOverlay(tab,root,recipe,editorScope,view,modifier)
    }
}

@Composable
private fun ScopedLspOverlay(tab:OpenTab,root:String,recipe:LspServerRecipe,editorScope:String,view:CodeEditorView?,modifier:Modifier){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val latestTab by rememberUpdatedState(tab)
    val latestView by rememberUpdatedState(view)
    var document by remember{mutableStateOf<LspApiClient.Document?>(null)}
    var diagnostics by remember{mutableStateOf<List<LspDiagnostic>>(emptyList())}
    var diagnosticFrame by remember{mutableStateOf<LspDiagnosticFrame?>(null)}
    var failure by remember{mutableStateOf<String?>(null)}
    var details by remember{mutableStateOf<LspDetails?>(null)}
    var retry by remember{mutableIntStateOf(0)}
    var busy by remember{mutableStateOf(false)}
    var syncedText by remember{mutableStateOf<String?>(null)}
    val unavailable=stringResource(R.string.ide_lsp_unavailable)
    val noResult=stringResource(R.string.ide_lsp_no_result)

    fun report(error:Throwable){ if(error is CancellationException)throw error;failure=error.message?.takeIf(String::isNotBlank)?:unavailable }
    fun current(d:LspApiClient.Document)=document===d && d.connection.isCurrent() &&
        latestTab.path==tab.path && IdeDaemonManager.activeTabPath.value==tab.path

    LaunchedEffect(retry){
        var bound:LocalLspHost.Connection?=null
        try{
            failure=null;diagnostics=emptyList();diagnosticFrame=null;details=null;syncedText=null
            val connection=LocalLspHost.prepare(context,editorScope,root,tab.path,recipe)
            bound=connection
            val native=LspApiClient.Document(connection)
            val initial=latestView?.takeIf{it.currentFilePath()==tab.path}?.getText()?:latestTab.content
            native.syncText(initial)
            syncedText=initial
            document=native
            native.observeDiagnostics().collect { frame->
                if(current(native))diagnosticFrame=frame
            }
            if(current(native))failure=unavailable
        }catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){report(error)}
        finally{
            document=null;details=null;diagnostics=emptyList()
            latestView?.clearLspDiagnostics(tab.path)
            withContext(NonCancellable){bound?.let { it.close(pressure=LocalAgentLifecycleSignal.window.value.pressure || !it.isCurrent() || IdeDaemonManager.activeProject.value?.path!=root) }}
        }
    }

    LaunchedEffect(document){
        val native=document?:return@LaunchedEffect
        // Serial collection, not collectLatest: a user edit never cancels an in-flight version acknowledgement.
        snapshotFlow{latestTab.content}.collect{value->
            val next=latestView?.takeIf{it.currentFilePath()==tab.path}?.getText()?:value
            if(next!=syncedText){
                diagnostics=emptyList();diagnosticFrame=null;details=null
                try{
                    native.syncText(next)
                    if(current(native))syncedText=next
                }catch(cancelled:CancellationException){throw cancelled}
                catch(error:Exception){if(current(native))report(error)}
            }
        }
    }
    LaunchedEffect(diagnosticFrame,syncedText,document){
        val native=document ?: return@LaunchedEffect
        val frame=diagnosticFrame ?: return@LaunchedEffect
        if(current(native) && (frame.version==null || frame.version==native.version))diagnostics=frame.diagnostics
    }
    LaunchedEffect(view,diagnostics,syncedText){
        val native=document
        val text=syncedText
        if(native!=null && text!=null && current(native))view?.applyLspDiagnostics(tab.path,text,diagnostics)
        else view?.clearLspDiagnostics(tab.path)
    }
    DisposableEffect(view,tab.path){onDispose{view?.clearLspDiagnostics(tab.path)}}

    fun capture():LspCapture? {
        val editor=latestView?.takeIf{it.currentFilePath()==tab.path}?:return null
        val cursor=editor.editor.cursor
        return LspCapture(tab.path,editor.getText(),LspPosition(cursor.leftLine,cursor.leftColumn))
    }
    fun matches(origin:LspCapture):Boolean = capture()==origin
    fun request(kind:String){
        val native=document?:return
        val origin=capture()?:return
        if(busy||!current(native))return
        scope.launch{
            busy=true;failure=null;details=null
            try{
                val result=native.query(kind,origin.text,origin.position)
                if(!current(native)||!matches(origin))return@launch
                syncedText=origin.text
                details=when(kind){
                    "hover"->LspApiClient.hover(result)?.let{LspDetails.Hover(it)}
                    "completion"->LspApiClient.completion(result).takeIf{it.isNotEmpty()}?.let{LspDetails.Completion(origin,it)}
                    "definition"->native.locations(result).takeIf{it.isNotEmpty()}?.let{LspDetails.Locations(it)}
                    else->null
                }
                if(details==null)failure=noResult
            }catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){if(current(native))report(error)}
            finally{busy=false}
        }
    }
    fun navigate(path:String,position:LspPosition) {
        val native=document?:return
        scope.launch{
            if(!current(native))return@launch
            val known=IdeDaemonManager.openTabs.value.firstOrNull{it.path==path && it.editorScope==editorScope}
            if(known!=null)IdeDaemonManager.setActiveTabPath(path)
            else{
                val file=IdeApiClient.readFileDetailed(path)?:run{failure=unavailable;return@launch}
                if(!current(native)||file.editorScope!=editorScope||file.category!="text")return@launch
                IdeDaemonManager.openOrSelectTab(path,java.io.File(path).name,file.content,file.hash,editorScope=editorScope)
                IdeDaemonManager.setActiveTabPath(path)
            }
            IdeDaemonManager.requestSourceLocation(path,position.line+1,position.character+1)
            details=null
        }
    }

    Column(modifier=modifier.widthIn(max=340.dp).padding(AgclioDesign.spacing.sm)){
        DsGroupedCard(contentPadding=PaddingValues(AgclioDesign.spacing.xs)){
            val native=document
            if(native==null){
                DsSettingsRow(title=stringResource(R.string.ide_lsp_title),subtitle=failure?:stringResource(R.string.ide_lsp_connecting),
                    showChevron=failure!=null,onClick=if(failure!=null)({retry++})else null)
            }else{
                Row(horizontalArrangement=Arrangement.spacedBy(AgclioDesign.spacing.xxs)){
                    DsButton(stringResource(R.string.ide_lsp_completion),onClick={request("completion")},kind=DsButtonKind.TEXT,
                        enabled=!busy&&view!=null&&native.supports("completionProvider"))
                    DsButton(stringResource(R.string.ide_lsp_hover),onClick={request("hover")},kind=DsButtonKind.TEXT,
                        enabled=!busy&&view!=null&&native.supports("hoverProvider"))
                    DsButton(stringResource(R.string.ide_lsp_definition),onClick={request("definition")},kind=DsButtonKind.TEXT,
                        enabled=!busy&&view!=null&&native.supports("definitionProvider"))
                    DsButton(stringResource(R.string.ide_lsp_problems,diagnostics.size),onClick={details=LspDetails.Problems(diagnostics)},kind=DsButtonKind.TEXT)
                }
                failure?.let{DsHintBanner(text=it,tone=DsStatusTone.WARNING)}
            }
        }
    }
    details?.let { content->
        DsBottomSheet(onDismiss={details=null}){
            DsSheetHeader(title=when(content){
                is LspDetails.Completion->stringResource(R.string.ide_lsp_completion)
                is LspDetails.Hover->stringResource(R.string.ide_lsp_hover)
                is LspDetails.Locations->stringResource(R.string.ide_lsp_definition)
                is LspDetails.Problems->stringResource(R.string.ide_lsp_problems,content.items.size)
            })
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=300.dp),contentPadding=PaddingValues(AgclioDesign.spacing.md)){
                when(content){
                    is LspDetails.Hover->item{SelectionContainer{Text(content.text,style=MaterialTheme.typography.bodyMedium)}}
                    is LspDetails.Problems->itemsIndexed(content.items){_,item->
                        DsSettingsRow(title=item.message,subtitle="${item.range.start.line+1}:${item.range.start.character+1}",
                            onClick={navigate(tab.path,item.range.start)},showChevron=true)
                    }
                    is LspDetails.Locations->itemsIndexed(content.items){_,item->
                        DsSettingsRow(title=java.io.File(item.path).name,subtitle="${item.position.line+1}:${item.position.character+1}",
                            onClick={navigate(item.path,item.position)},showChevron=true)
                    }
                    is LspDetails.Completion->itemsIndexed(content.items){_,item->
                        DsSettingsRow(title=item.label,subtitle=item.detail.takeIf(String::isNotBlank),onClick={
                            val d=document
                            val c=content.capture
                            if(d!=null&&current(d)&&matches(c)){
                                if(latestView?.applyLspCompletion(c.path,c.text,c.position,item)==true)details=null
                                else failure=unavailable
                            }else{details=null;failure=unavailable}
                        })
                    }
                }
            }
        }
    }
}
