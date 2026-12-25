package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.*
import kotlinx.coroutines.flow.Flow

internal interface DshAccountAccess {
    val identity:String? get()=null
    fun current():Boolean=true
    suspend fun getAccountState():DshAccountView
    fun watchAccount():Flow<DshAccountView>
    suspend fun startSignIn(callbackOrigin:String,loginSource:String):DshAccountView
    suspend fun cancelSignIn(id:String):DshAccountView
    suspend fun signOut():DshAccountView
    suspend fun getAccountProfile():DshAccountProfile?
    suspend fun getAccountBalance():DshAccountBalance?
    suspend fun setProviderKey(apiKey:String,ref:String)
    suspend fun clearProviderKey(ref:String)
    suspend fun initializeDefaultModel()
}
