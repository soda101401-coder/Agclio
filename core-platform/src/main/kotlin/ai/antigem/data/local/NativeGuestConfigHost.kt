package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Scoped filesystem capability for actual guest-private or pinned native files.
 * Rust chooses the relative action and validates revision/content. No caller
 * supplies shell code or a host-root path. Same runtime lease as workspace Git. */
object NativeGuestConfigHost {
    suspend fun execute(context: Context, runtime: RuntimeEnvironment, profile: String,
        hostGeneration: String, intent: JSONObject, stillCurrent: () -> Boolean): JSONObject =
        RuntimeEnvironments.withUse(runtime) { withContext(Dispatchers.IO) {
            val app=context.applicationContext
            val linux=runtime as? RuntimeEnvironment.IndependentLinux
            val revision=LinuxEnvironmentManager.executorChanges.value
            fun installation()=if(linux!=null) checkNotNull(LinuxMaintenanceTransaction.environmentIdentity(app,linux.distro))
                else runtime.identity.toString()
            val installed=installation()
            val binding=listOf(profile,runtime.identity.toString(),hostGeneration,revision.toString(),installed).joinToString("|")
            fun current()=stillCurrent() && runtime.isInstalled && runtime.supportsStdio &&
                AgentPersistentStorage.activeProfile(app)==profile &&
                LinuxEnvironmentManager.executorChanges.value==revision && installation()==installed &&
                (!intent.optBoolean("selected") || RuntimeEnvironments.current(app).identity==runtime.identity)
            check(current() && (intent.isNull("expectedBinding") || intent.optString("expectedBinding")==binding))
            val pinned=profile.takeIf { linux!=null }
            val environment=pinned?.let { mapOf("XDG_CONFIG_HOME" to AgentPersistentStorage.guestXdgConfigDir(app,runtime,it)) }.orEmpty()
            check(!intent.optBoolean("strictMounts") || pinned!=null)
            fun field(name:String)=intent.optString(name).takeUnless { intent.isNull(name) }
            fun absolute(value:String)=value.also {
                require(it.startsWith('/') && it!="/" && it.length<=4096 &&
                    it.none(Char::isISOControl) && it.split('/').none { part->part==".." || part=="." })
            }
            suspend fun execute(args:List<String>, cwd:String=runtime.homePath)=runtime.executeArgv(
                args,timeoutSeconds=20,workingDir=cwd,environment=environment,storageProfile=pinned,maxOutputBytes=512*1024)
            val sh=runtime.resolveExecutable("sh",runtime.homePath,environment)
            val project=field("workspace")?.let { workspace ->
                val mapped=absolute(RuntimeEnvironments.projectPathForRuntime(app,runtime,workspace))
                val result=execute(listOf(sh,"-c","test -d \"\$1\" && cd -P -- \"\$1\" && pwd -P","agy-project",mapped))
                check(result.exitCode==0 && !result.output.contains('\n'))
                absolute(result.output)
            }
            check(current())
            val operation=intent.getString("operation")
            val response=JSONObject().put("profile",profile).put("binding",binding)
            if(operation=="listAgentDefinitions"){
                val cwd=project ?: runtime.homePath
                val binary=runtime.resolveExecutable("agy",cwd,environment)
                val result=execute(listOf(binary,"agents"),cwd)
                check(result.exitCode==0 && current())
                return@withContext response.put("output",result.output)
            }
            val baseName=intent.getString("base")
            val home=runtime.homePath.trimEnd('/')
            val (anchor,base)=when(baseName){
                "workspace"->checkNotNull(project).let { it to it }
                "home"->home to home
                "gemini"->home to "$home/.gemini"
                "agentSkills"->home to "$home/.agents/skills"
                "dsh","codex","claude"->{
                    if(linux!=null) AgentPersistentStorage.GUEST_AGENT_DATA to
                        AgentPersistentStorage.guestAgentDir(app,runtime,when(baseName){
                            "dsh"->AgentPersistentStorage.AgentScope.DSH
                            "codex"->AgentPersistentStorage.AgentScope.CODEX
                            else->AgentPersistentStorage.AgentScope.CLAUDE
                        },profile)
                    else home to "$home/.$baseName"
                }
                "xdgConfig"->if(linux!=null) AgentPersistentStorage.GUEST_AGENT_DATA to
                    AgentPersistentStorage.guestXdgConfigDir(app,runtime,profile) else home to "$home/.config"
                else->error("Unknown native guest storage volume")
            }
            check((project!=null)==(baseName=="workspace"))
            val relative=intent.getString("relative")
            require(relative.length<=4096 && !relative.startsWith('/') && relative.none(Char::isISOControl) &&
                (relative.isEmpty() || relative.split('/').all { it.isNotEmpty() && it!="." && it!=".." }))
            val path=absolute(base.trimEnd('/')+if(relative.isEmpty())"" else "/$relative")
            check(intent.isNull("expectedPath") || intent.optString("expectedPath")==path)
            val mode=intent.getString("mode")
            val args=listOf(sh,"-c",GUARD+when(operation){
                "inspect"->{check(mode=="file" && relative.isNotEmpty());READ}
                "save"->{check(mode=="file" && relative.isNotEmpty());WRITE}
                "listNames"->{check(mode in setOf("skill","agent-dir","rule"));LIST}
                else->error("Unsupported native guest file action")
            },"native-config",anchor,path,(project!=null || anchor==AgentPersistentStorage.GUEST_AGENT_DATA).toString())
            if(operation=="save"){
                val fingerprint=intent.getString("fingerprint")
                check(fingerprint=="MISSING" || fingerprint.matches(Regex("[a-fA-F0-9]{64}")))
                val bytes=intent.getString("text").toByteArray(Charsets.UTF_8);check(bytes.size<=128*1024)
                val execution=runtime.start(RuntimeLaunchRequest(args+fingerprint,runtime.homePath,environment,
                    redirectErrorStream=true,storageProfile=pinned))
                val process=execution.process
                try {
                    val code=runInterruptible {
                        process.outputStream.use{it.write(bytes)}
                        check(process.waitFor(15,TimeUnit.SECONDS)){"Native guest config save timed out"}
                        process.exitValue()
                    }
                    check(code==0){"Native guest config revision changed or save failed ($code)"}
                } finally {
                    if(process.isAlive) execution.terminateTree()
                    runCatching { process.inputStream.close() }
                    runCatching { process.errorStream.close() }
                    runCatching { process.outputStream.close() }
                }
                check(current())
            }
            val output=if(operation=="save")execute(listOf(sh,"-c",GUARD+READ,"native-config",anchor,path,(project!=null || anchor==AgentPersistentStorage.GUEST_AGENT_DATA).toString()))
                else execute(args+if(operation=="listNames")listOf(mode)else emptyList())
            check(output.exitCode==0 && current()){"Native guest config unavailable or changed"}
            response.put("path",path).put("output",output.output)
        } }

    // Walk only the explicitly selected root's ancestors, in the guest's
    // actual path semantics. Refuse redirects before reads and CAS writes.
    private const val GUARD = "set -eu\nanchor=\"\$1\"\noriginal=\"\$2\"\nstrict=\"\$3\"\nshift 3\ncase \"\$original\" in \"\$anchor\"/*) ;; *) exit 41;; esac\nrelative=\${original#\"\$anchor\"/}\ncd -P -- \"\$anchor\" || exit 41\nif [ \"\$strict\" = true ]; then [ \"\$(pwd -P)\" = \"\$anchor\" ] || exit 41; fi\ntarget=\"./\$relative\"\nset -- \"\$target\" \"\$@\"\nguard_path() {\n  d=\${target%/*}\n  while [ \"\$d\" != \".\" ]; do\n    [ ! -L \"\$d\" ] || exit 41\n    if [ -e \"\$d\" ]; then [ -d \"\$d\" ] || exit 41; fi\n    parent=\${d%/*}\n    [ -n \"\$parent\" ] && [ \"\$parent\" != \"\$d\" ] || exit 41\n    d=\"\$parent\"\n  done\n}\nguard_path\n"
    private const val READ = "set -eu\np=\"\$1\"\nif [ -L \"\$p\" ]; then exit 41; fi\nif [ ! -e \"\$p\" ]; then printf 'MISSING\\n'; exit 0; fi\n[ -f \"\$p\" ] || exit 41\n[ \"\$(wc -c < \"\$p\")\" -le 131072 ] || exit 42\nprintf 'FILE:'\nencoded=\$(base64 < \"\$p\") || exit 41\nprintf '%s' \"\$encoded\" | tr -d '\\n'\nprintf '\\n'"
    private const val WRITE = "set -eu\numask 077\np=\"\$1\"\nexpected=\"\$2\"\ncheck_original() {\n  guard_path\n  [ ! -L \"\$p\" ] || return 1\n  if [ \"\$expected\" = MISSING ]; then [ ! -e \"\$p\" ]; else\n    [ -f \"\$p\" ] || return 1\n    actual=\$(sha256sum < \"\$p\") || return 1\n    [ \"\${actual%% *}\" = \"\$expected\" ]\n  fi\n}\ncheck_original || exit 43\nmkdir -p \"\$(dirname \"\$p\")\"\nguard_path\ntmp=\$(mktemp \"\$p.agclio.XXXXXX\")\ntrap 'rm -f \"\$tmp\"' 0\ncat > \"\$tmp\"\n[ \"\$(wc -c < \"\$tmp\")\" -le 131072 ] || exit 42\ncheck_original || exit 43\nif [ \"\$expected\" != MISSING ]; then\n  replacement=\$(sha256sum < \"\$tmp\") || exit 41\n  [ \"\${replacement%% *}\" != \"\$expected\" ] || exit 0\nfi\nmv -f \"\$tmp\" \"\$p\""
    private const val LIST = "set -eu\nbase=\"\$1\"\nmode=\"\$2\"\nn=0\n[ ! -L \"\$base\" ] || exit 41\nif [ ! -e \"\$base\" ]; then exit 0; fi\n[ -d \"\$base\" ] || exit 41\nif [ \"\$mode\" = skill ]; then\n  set -- \"\$base\"/*/SKILL.md\nelif [ \"\$mode\" = agent-dir ]; then\n  set -- \"\$base\"/*/agent.md\nelse\n  set -- \"\$base\"/*.md\nfi\nfor f do\n  [ ! -L \"\$f\" ] && [ ! -L \"\$(dirname \"\$f\")\" ] || continue\n  [ -f \"\$f\" ] || continue\n  n=\$((n+1))\n  [ \"\$n\" -le 512 ] || exit 42\n  if [ \"\$mode\" = skill ]; then\n    dir=\${f%/SKILL.md}\n    name=\${dir##*/}\n  elif [ \"\$mode\" = agent-dir ]; then\n    dir=\${f%/agent.md}\n    name=\${dir##*/}\n  else\n    name=\${f##*/}\n    name=\${name%.md}\n  fi\n  encoded=\$(printf '%s' \"\$name\" | base64) || exit 41\n  printf 'NAME:'\n  printf '%s' \"\$encoded\" | tr -d '\\n'\n  printf '\\n'\ndone"
}
