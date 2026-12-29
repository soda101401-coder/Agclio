package com.agclio.data.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import org.json.JSONObject

/** Actual platform Git capability requested by the Rust worktree authority. No branch or lease state. */
object WorkspaceGitHost {
    suspend fun execute(runtime:RuntimeEnvironment,profile:String,hostGeneration:String,intent:JSONObject,stillCurrent:()->Boolean):JSONObject=RuntimeEnvironments.withUse(runtime){withContext(Dispatchers.IO){
        val revision=LinuxEnvironmentManager.executorChanges.value
        fun installIdentity():String=if(runtime is RuntimeEnvironment.IndependentLinux)
            checkNotNull(LinuxMaintenanceTransaction.environmentIdentity(runtime.context,runtime.distro)) { "Linux environment is missing" }
            else runtime.identity.toString()
        val installation=installIdentity()
        val binding=listOf(profile,runtime.identity.toString(),hostGeneration,revision.toString(),installation).joinToString("|")
        check(intent.isNull("binding")||intent.optString("binding")==binding){"Workspace execution binding changed"}
        fun current()=stillCurrent()&&LinuxEnvironmentManager.executorChanges.value==revision
        fun path(value:String)=value.also{require(it.startsWith('/')&&it.none(Char::isISOControl)){"Invalid workspace path"}}
        val project=path(intent.getString("project"));val args=intent.getJSONObject("args")
        fun branch()=args.getString("branch").also{require(it.isNotBlank()&&!it.startsWith('-')&&it.none(Char::isISOControl)){"Invalid branch"}}
        fun unsetEnvCommand(vars: List<String>, cmd: List<String>): List<String> {
            val safe = vars.distinct().filter { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) }
            return if (safe.isEmpty()) cmd else listOf("sh", "-c", "unset ${safe.joinToString(" ")}; exec \"\$@\"", "sh") + cmd
        }
        fun file()=args.getString("file").also{ require(it.isNotEmpty()&&!it.startsWith('/')&&'\u0000' !in it&&it.split('/').all{part->part.isNotEmpty()&&part!="."&&part!=".."}) }
        val operation=intent.getString("operation")
        if(operation=="comparison_verify"){
            val values=args.getJSONArray("argv")
            require(values.length() in 1..64)
            val argv=(0 until values.length()).map { values.getString(it).also { value ->
                require(value.length<=2048 && value.none(Char::isISOControl))
            }}
            require(argv.first().isNotBlank() && argv.sumOf { it.toByteArray(Charsets.UTF_8).size }<=8192)
            val timeout=args.getLong("timeoutSeconds")
            require(timeout in 1L..90L)
            val expectedCommon=path(args.getString("common"))
            val expectedHead=args.getString("head")
            require(expectedHead.length in setOf(40,64) && expectedHead.all { it in "0123456789abcdef" })
            // Verify the same exact workspace through the native Git registry before running user argv.
            val clean=listOf("GIT_DIR","GIT_WORK_TREE","GIT_INDEX_FILE","GIT_COMMON_DIR","GIT_OBJECT_DIRECTORY","GIT_ALTERNATE_OBJECT_DIRECTORIES","GIT_CONFIG","GIT_CONFIG_COUNT","GIT_CONFIG_PARAMETERS")
            val git=unsetEnvCommand(clean,listOf("git","--no-optional-locks","--literal-pathspecs","-c","core.fsmonitor=false","-c","core.hooksPath=/dev/null"))
            suspend fun confirm() {
                check(current()&&installIdentity()==installation)
                val identity=runtime.executeArgv(git+listOf("rev-parse","--path-format=absolute","--show-toplevel","--git-common-dir","HEAD"),
                    timeoutSeconds=8,workingDir=project,environment=mapOf("GIT_TERMINAL_PROMPT" to "0","LC_ALL" to "C"),maxOutputBytes=8192)
                check(identity.exitCode==0&&identity.output.lines()==listOf(project,expectedCommon,expectedHead)){"Comparison workspace changed"}
            }
            confirm()
            val sensitive=(System.getenv().keys+runtime.processEnvironmentDefaults().keys).filter { name ->
                val key=name.uppercase(java.util.Locale.ROOT)
                key.startsWith("AGCLIO_")||key.startsWith("ANTIGEM_")||
                    listOf("TOKEN","SECRET","API_KEY","PASSWORD","CREDENTIAL","PRIVATE_KEY").any { it in key }
            }.toSet()+setOf("AGCLIO_HOST_CONTROL","AGCLIO_AUTH_TOKEN","AGCLIO_BRIDGE_TOKEN","AGCLIO_SESSION_TOKEN")
            val command=unsetEnvCommand(clean+sensitive,argv)
            val started=System.nanoTime()
            val execution=runtime.start(RuntimeLaunchRequest(command,project,emptyMap(),redirectErrorStream=true))
            val process=execution.process
            val output=ByteArrayOutputStream()
            val bytes=ByteArray(8192)
            var truncated=false
            try {
                process.outputStream.close()
                withTimeout(timeout*1000L) {
                    while(true) {
                        check(current())
                        val available=process.inputStream.available()
                        if(available>0) {
                            val n=process.inputStream.read(bytes,0,minOf(available,bytes.size))
                            if(n>0){
                                val kept=minOf(n,65536-output.size())
                                if(kept>0)output.write(bytes,0,kept)
                                if(kept<n)truncated=true
                            }
                        }else if(!process.isAlive) break else delay(20)
                    }
                }
                // Unlike collection's synthetic timeout result, exitValue is actual native exit.
                val exit=process.exitValue()
                val duration=(System.nanoTime()-started)/1_000_000L
                check(current()&&installIdentity()==installation)
                return@withContext JSONObject().put("binding",binding).put("exitCode",exit)
                    .put("elapsedMs",duration).put("output",output.toString(Charsets.UTF_8.name()))
                    .put("outputTruncated",truncated)
            }finally{
                try{if(process.isAlive)execution.terminateTree()}finally{
                    runCatching{process.inputStream.close()};runCatching{process.outputStream.close()};runCatching{process.errorStream.close()}
                }
            }
        }
        val command=when(operation){
            "identity"->listOf("rev-parse","--path-format=absolute","--show-toplevel","--git-common-dir")
            "list"->listOf("worktree","list","--porcelain","-z")
            "check_branch"->listOf("check-ref-format","--branch",branch())
            "branch_exists"->listOf("show-ref","--verify","--quiet","refs/heads/${branch()}")
            "status"->listOf("status","--porcelain=v1","-z","--untracked-files=all","--ignored=matching","--ignore-submodules=none")
            "contains_head"->listOf("for-each-ref","--contains=HEAD","--format=%(refname)")
            "workbench_status"->listOf("status","--porcelain=v1","-z","-b","--untracked-files=all")
            "numstat_staged"->listOf("diff","--no-ext-diff","--no-textconv","--numstat","-z","--cached")
            "numstat_unstaged"->listOf("diff","--no-ext-diff","--no-textconv","--numstat","-z")
            "head"->listOf("rev-parse","--verify","--quiet","HEAD")
            "branch_head"->listOf("rev-parse","--verify","refs/heads/"+branch())
            "comparison_tracked"->listOf("diff","--no-ext-diff","--no-textconv","--binary","HEAD","--")
            "comparison_index"->listOf("diff","--cached","--no-ext-diff","--no-textconv","--binary","HEAD","--")
            "comparison_untracked"->listOf("ls-files","--others","--exclude-standard","-z")
            "ancestor"->{ val base=args.getString("base");require(base.length in setOf(40,64)&&base.all{it in "0123456789abcdef"});listOf("merge-base","--is-ancestor",base,"HEAD") }
            "empty_tree"->listOf("hash-object","-t","tree","--no-filters","/dev/null")
            "diff_base"->{val base=args.getString("base");require(base.length in setOf(40,64)&&base.all{it in "0123456789abcdefABCDEF"});listOf("diff","--no-ext-diff","--no-textconv",base,"--",file())}
            "untracked_exact"->listOf("ls-files","--others","--exclude-standard","-z","--",file())
            "diff_untracked"->listOf("diff","--no-index","--no-ext-diff","--no-textconv","--","/dev/null","./"+file().substringAfterLast('/'))
            "discard_untracked"->listOf("unlink","./"+file().substringAfterLast('/'))
            "entries_exact"->listOf("ls-files","--cached","--others","-z","--",file())
            "restore_worktree"->listOf("restore","--worktree","--",file())
            "restore_staged"->{
                val base=args.getString("base");require(base.length in setOf(40,64)&&base.all{it in "0123456789abcdefABCDEF"})
                val old=args.optString("oldFile").takeUnless{args.isNull("oldFile")}
                if(old!=null)require(old.isNotEmpty()&&!old.startsWith('/')&&'\u0000' !in old&&old.split('/').all{it.isNotEmpty()&&it!="."&&it!=".."})
                listOf("restore","--source",base,"--staged","--worktree","--",file())+listOfNotNull(old)
            }
            "hunk_working"->listOf("diff","--no-ext-diff","--no-textconv","--no-renames","--full-index","--",file())
            "hunk_staged"->listOf("diff","--cached","--no-ext-diff","--no-textconv","--no-renames","--full-index","--",file())
            "conflict_entries"->listOf("ls-files","--unmerged","-z","--",file())
            "conflict_diff"->listOf("diff","--cc","--no-ext-diff","--no-textconv","--",file())
            "apply_hunk"->buildList {
                addAll(listOf("apply","--whitespace=nowarn"))
                if(args.getBoolean("cached")) add("--cached")
                if(args.getBoolean("reverse")) add("--reverse")
            }
            "checkout_conflict"->listOf("checkout",when(args.getString("strategy")){
                "ours"->"--ours"; "theirs"->"--theirs"; else->error("Unknown conflict strategy")
            },"--",file())
            "stage_file"->listOf("add","--",file())
            "stage_all"->listOf("add","-A")
            "commit_workbench"->listOf("commit","-m",args.getString("message").also{require(it.isNotBlank()&&it.toByteArray(Charsets.UTF_8).size<=32*1024&&'\u0000' !in it)})
            "push_workbench"->listOf("push")
            "current_branch"->listOf("rev-parse","--abbrev-ref","HEAD")
            "push_upstream"->listOf("push","-u","--","origin",branch())
            "remove"->listOf("worktree","remove","--",path(args.getString("target")))
            "add"->{val target=path(args.getString("target"));val name=branch();if(args.getBoolean("existing"))listOf("worktree","add","--",target,name)else{
                val base=args.getString("base");require(base.length in setOf(40,64)&&base.all{it in "0123456789abcdefABCDEF"});listOf("worktree","add","-b",name,"--",target,base)
            }}
            else->error("Unsupported workspace Git capability")
        }
        check(current()&&installIdentity()==installation){"Workspace execution binding changed"}
        // Discard inherited Git directory/index overrides: actual process working directory is the selected checkout.
        val cleanEnv=listOf("GIT_DIR","GIT_WORK_TREE","GIT_INDEX_FILE","GIT_COMMON_DIR","GIT_OBJECT_DIRECTORY","GIT_ALTERNATE_OBJECT_DIRECTORIES","GIT_CONFIG","GIT_CONFIG_COUNT","GIT_CONFIG_PARAMETERS")
        // Explicit workbench writes retain normal Git hooks and credential helpers.
        val write=operation in setOf("discard_untracked","restore_worktree","restore_staged","stage_all","commit_workbench","push_workbench","push_upstream","apply_hunk","checkout_conflict","stage_file")
        val readOnlyOptions=if(write)emptyList() else listOf("-c","core.fsmonitor=false","-c","core.hooksPath=/dev/null")
        val nativeCommand=if(operation=="discard_untracked")command else
            unsetEnvCommand(cleanEnv,listOf("git","--no-optional-locks","--literal-pathspecs")+readOnlyOptions+command)
        // Pin the real parent before previewing or unlinking one verified leaf. A pathname
        // replacement cannot switch cwd; unlink never recursively removes a substituted directory.
        // Git reads a final link itself. No caller-supplied shell code.
        val argv=if(operation=="diff_untracked"||operation=="discard_untracked"){
            val relative=file().substringBeforeLast('/',"")
            val parent=if(relative.isEmpty())project else project.trimEnd('/')+"/"+relative
            val script="cd -P -- \""+'$'+"1\" || exit 125; test \""+'$'+"PWD\" = \""+'$'+"1\" || exit 125; shift; exec \""+'$'+"@\""
            listOf("/bin/sh","-c",script,"agclio-untracked",parent)+nativeCommand
        }else nativeCommand
        val environment=if(write) mapOf("LC_ALL" to "C")
            else mapOf("GIT_TERMINAL_PROMPT" to "0","LC_ALL" to "C")
        val input=if(operation=="apply_hunk")args.getString("patch").toByteArray(Charsets.UTF_8).also{
            require(it.isNotEmpty()&&it.size<=2*1024*1024){"Invalid native Git patch"}
        }else null
        val execution=runtime.start(RuntimeLaunchRequest(argv,project,environment,redirectErrorStream=false))
        val process=execution.process
        val stdout=ByteArrayOutputStream();val stderr=ByteArrayOutputStream();val buffer=ByteArray(8192)
        fun drain(stream:java.io.InputStream,out:ByteArrayOutputStream):Int{
            val available=stream.available();if(available<=0)return 0
            val n=stream.read(buffer,0,minOf(available,buffer.size));if(n<=0)return 0
            check(stdout.size()+stderr.size()+n<=2*1024*1024){"Native Git output exceeds capture limit"};out.write(buffer,0,n);return n
        }
        fun decode(bytes:ByteArray)=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        try{
            process.outputStream.use { stream -> if(input!=null)stream.write(input) }
            withTimeout(90_000L){while(true){check(current()){"Workspace execution binding changed"};val n=drain(process.inputStream,stdout)+drain(process.errorStream,stderr);if(n==0){if(!process.isAlive)break;delay(20)}}}
            check(current()&&installIdentity()==installation){"Workspace execution binding changed"}
            val exit=process.exitValue();val out=decode(stdout.toByteArray());val err=decode(stderr.toByteArray())
            val expectedDifference=operation=="diff_untracked"&&exit==1&&err.isEmpty()&&out.isNotEmpty()
            val output=if(exit==0||expectedDifference)out else if(write&&err.isBlank())out else err
            JSONObject().put("binding",binding).put("exitCode",exit).put("output",output).put("expectedDifference",expectedDifference)
        }finally{try{if(process.isAlive)execution.terminateTree()}finally{runCatching{process.inputStream.close()};runCatching{process.errorStream.close()};runCatching{process.outputStream.close()}}}
    }}
}
