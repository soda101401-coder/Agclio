package ai.antigem.data.local
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import ai.antigem.data.preferences.AuthPreferences

/** Ephemeral snapshot of only the document/tree the user chose. */
class LocalSkillImportStage private constructor(private val file:File,private val token:String,private val runtimeId:String,private val profile:String):AutoCloseable {
    private var claimed=false
    private var closed=false
    @Synchronized private fun claim(){check(!closed&&!claimed);claimed=true}
    @Synchronized private fun finish(){closed=true;file.delete()}
    @Synchronized override fun close(){if(!claimed&&!closed)finish()}
    private suspend fun call(operation:String,agent:String,paths:List<String> = emptyList(),replace:Boolean=false):String{
        synchronized(this){check(!closed)}
        val body=JSONObject().put("agent",agent).put("archive",token).put("paths",JSONArray(paths)).put("replace",replace)
        return checkNotNull(LocalSkillsService.request(operation,body.toString(),runtimeId,profile))
    }
    suspend fun inspect(agent:String):String=call("/inspect-local",agent)
    suspend fun install(agent:String,paths:List<String>,replace:Boolean):String{
        require(paths.isNotEmpty()&&paths.distinct().size==paths.size)
        val result=CompletableDeferred<String>()
        val accepted=ComponentTasks.start("skills:write:$runtimeId:$agent",onStart={claim()},onComplete={failure->
            finish();if(failure!=null)result.completeExceptionally(failure)
        }){ result.complete(call("/install-local",agent,paths,replace)) }
        check(accepted){"A skill download is already running."}
        return result.await()
    }
    companion object {
        fun captureProfile(context:Context):String=AgentPersistentStorage.configuredProfile(context)
        private const val TOTAL=128L*1024*1024
        private const val SINGLE=32L*1024*1024
        private data class Child(val id:String,val name:String,val mime:String)
        private fun safeName(value:String):Boolean=value.isNotEmpty()&&value.length<=255&&value !in setOf(".","..")&&value.none{it in "/\\:"||it.isISOControl()}
        suspend fun stage(context:Context,uri:Uri,tree:Boolean,expectedRuntime:String,expectedProfile:String):LocalSkillImportStage=withContext(Dispatchers.IO){
            val app=context.applicationContext
            fun current(){check(!AuthPreferences.isRemoteEndpoint()&&RuntimeEnvironments.current(app).id==expectedRuntime&&AgentPersistentStorage.configuredProfile(app)==expectedProfile){"Skills environment changed; reopen settings"}}
            current();val directory=File(app.filesDir.canonicalFile,".extension-staging")
            if(!directory.mkdir())check(Files.isDirectory(directory.toPath(),NOFOLLOW_LINKS))
            check(directory.canonicalFile==directory.absoluteFile)
            val token=UUID.randomUUID().toString().replace("-","");val file=File(directory,"$token.zip")
            try{
                val resolver=app.contentResolver;var total=0L;var count=0;val seen=hashSetOf<String>()
                Files.newOutputStream(file.toPath(),CREATE_NEW,WRITE,NOFOLLOW_LINKS).buffered().use{output->ZipOutputStream(output).use{zip->
                    suspend fun copy(document:Uri,path:String){
                        currentCoroutineContext().ensureActive();check(++count<=2000&&path.length<=4096)
                        zip.putNextEntry(ZipEntry("picked/$path"));var size=0L
                        checkNotNull(resolver.openInputStream(document)){"Unable to read selected skill document"}.use{input->
                            val bytes=ByteArray(64*1024)
                            while(true){currentCoroutineContext().ensureActive();val n=input.read(bytes);if(n<0)break;if(n==0)continue;size+=n;total+=n;check(size<=SINGLE&&total<=TOTAL){"Skill import exceeds size limit"};zip.write(bytes,0,n)}
                        };zip.closeEntry()
                    }
                    if(!tree){
                        val name=checkNotNull(resolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)).use{c->check(c.moveToFirst());checkNotNull(c.getString(0))}
                        check(name.endsWith(".md",ignoreCase=true)){"Choose a Markdown skill file"}
                        copy(uri,"SKILL.md")
                    }else{
                        val rootId=DocumentsContract.getTreeDocumentId(uri)
                        suspend fun visit(id:String,prefix:String,depth:Int){
                            currentCoroutineContext().ensureActive();check(depth<=24&&seen.add(id)&&seen.size<=4000){"Invalid or cyclic skill folder"}
                            val childrenUri=DocumentsContract.buildChildDocumentsUriUsingTree(uri,id)
                            val columns=arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_DISPLAY_NAME,DocumentsContract.Document.COLUMN_MIME_TYPE)
                            val children=checkNotNull(resolver.query(childrenUri,columns,null,null,null)).use{cursor->
                                val list=mutableListOf<Child>();while(cursor.moveToNext()){
                                    currentCoroutineContext().ensureActive();check(list.size<4000)
                                    list.add(Child(checkNotNull(cursor.getString(0)),checkNotNull(cursor.getString(1)),checkNotNull(cursor.getString(2))))
                                };list
                            }
                            check(children.map{it.name}.distinct().size==children.size){"Duplicate skill file name"}
                            for(child in children){
                                check(safeName(child.name));if(child.name in setOf(".git","node_modules",".antigem-source.json"))continue
                                val rel=if(prefix.isEmpty())child.name else "$prefix/${child.name}";check(rel.length<=4096)
                                if(child.mime==DocumentsContract.Document.MIME_TYPE_DIR)visit(child.id,rel,depth+1)
                                else{check(seen.add(child.id)&&seen.size<=4000);copy(DocumentsContract.buildDocumentUriUsingTree(uri,child.id),rel)}
                            }
                        };visit(rootId,"",0)
                    }
                    check(count>0){"Empty skill selection"}
                }}
                current();LocalSkillImportStage(file,token,expectedRuntime,expectedProfile)
            }catch(failure:Throwable){file.delete();throw failure}
        }
    }
}
