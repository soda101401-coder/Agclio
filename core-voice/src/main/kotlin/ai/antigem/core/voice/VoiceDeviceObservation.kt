package ai.antigem.core.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalVoiceServerManager
import ai.antigem.data.local.RustVoiceAudioHost
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject

/** Observation only. Platform managers retain real OS operations and their lifecycle. No capture/download/probe is triggered here. */
internal object VoiceDeviceObservation {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val tts=MutableStateFlow<Boolean?>(null)
    private var started=false
    fun systemTtsOfflineAvailable(value:Boolean?) {tts.value=value}
    @Synchronized fun start(context:Context){
        if(started)return;started=true
        val app=context.applicationContext
        scope.launch {
            val heartbeat=flow<Unit>{while(currentCoroutineContext().isActive){delay(30_000);emit(Unit)}}
            merge(heartbeat,LocalSpeechModelManager.status.map{Unit},LocalVoiceServerManager.state.map{Unit},tts.map{Unit},
                LocalServerManager.rustHostStatus.map{Unit},AgentPersistentStorage.observeActiveProfile(app).map{Unit})
                .conflate().collect {
                    if(!LocalServerManager.hasActiveLocalRuntime())return@collect
                    try {
                        val system=LocalSpeechModelManager.status.value
                        val models=LocalVoiceServerManager.observedVoiceCapability()
                        val report=JSONObject().put("microphoneGranted",ContextCompat.checkSelfPermission(app,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
                            .put("onDeviceAsrSupported",SpeechRecognizer.isOnDeviceRecognitionAvailable(app))
                            .put("systemTtsOfflineAvailable",tts.value?:JSONObject.NULL)
                            .put("systemAsr",JSONObject().put("language",system.language).put("phase",if(system.language.isBlank())"UNKNOWN" else system.phase.name)
                                .put("progress",system.progress?:JSONObject.NULL).put("errorCode",system.errorCode?:JSONObject.NULL))
                            .put("localModels",JSONObject().put("runtimeId",models.runtimeId?:JSONObject.NULL).put("phase",models.phase.name)
                                .put("modelId",models.modelId).put("ttsModelId",models.ttsModelId).put("hasEngine",models.hasEngine)
                                .put("hasModel",models.hasModel).put("hasTtsModel",models.hasTtsModel).put("activeTarget",models.activeTarget?.name?:JSONObject.NULL)
                                .put("progress",models.progress?:JSONObject.NULL).put("downloadedBytes",models.downloadedBytes?:JSONObject.NULL).put("totalBytes",models.totalBytes?:JSONObject.NULL))
                        RustVoiceAudioHost.publishDeviceObservation(app,report)
                    } catch(ce:CancellationException){throw ce}catch(_:Exception){/* No host receipt means no new published readiness. */}
                }
        }
    }
}
