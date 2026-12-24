package ai.antigem.data.session
import kotlinx.serialization.Serializable
/** Native SessionRuntime voice transaction receipt, not a second transcript store. */
@Serializable data class VoiceTurnStatus(val success:Boolean,val phase:String,val conversationId:String?=null,val turnId:String?=null,
    val text:String="",val revision:Long=0,val terminal:Boolean=false,val error:String?=null)
