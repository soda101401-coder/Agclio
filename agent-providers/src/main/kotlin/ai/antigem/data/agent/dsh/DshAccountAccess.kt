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
internal class LegacyDshAccountAccess(private val rpc:DshRpcClient):DshAccountAccess {
    override suspend fun getAccountState()=rpc.getAccountState()
    override fun watchAccount()=rpc.watchAccount()
    override suspend fun startSignIn(callbackOrigin:String,loginSource:String)=rpc.startSignIn(callbackOrigin,loginSource)
    override suspend fun cancelSignIn(id:String)=rpc.cancelSignIn(id)
    override suspend fun signOut()=rpc.signOut()
    override suspend fun getAccountProfile()=rpc.getAccountProfile()
    override suspend fun getAccountBalance()=rpc.getAccountBalance()
    override suspend fun setProviderKey(apiKey:String,ref:String){rpc.setProviderKey(apiKey,ref)}
    override suspend fun clearProviderKey(ref:String){rpc.clearProviderKey(ref)}
    override suspend fun initializeDefaultModel(){rpc.initializeDefaultModel()}
}
