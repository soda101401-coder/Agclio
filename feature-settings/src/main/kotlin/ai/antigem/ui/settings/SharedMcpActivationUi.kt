package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.extensions.SharedMcpBatchResult
import ai.antigem.data.agent.extensions.SharedMcpDefinition
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.SharedMcpScope
import ai.antigem.data.agent.extensions.SharedMcpTarget
import ai.antigem.data.agent.extensions.SharedMcpTargetReceipt
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.net.URI

internal fun sharedMcpProviderLabel(provider:String):String = when(provider){
    "agy" -> "Antigravity"
    "claude" -> "Claude Code"
    "codex" -> "Codex"
    "opencode" -> "OpenCode"
    "dsh" -> "DeepSeek DSH"
    "acp" -> "ACP"
    else -> provider
}

/** A loopback tool may expose powerful local device functions. Never preselect its recipients. */
internal fun requiresExplicitDeviceTargets(url:String):Boolean = runCatching {
    val host=URI(url.trim()).host?.trim('[',']')?.lowercase().orEmpty()
    host=="localhost"||host=="::1"||host.startsWith("127.")||host=="0.0.0.0"
}.getOrDefault(false)

/** Captured once for the confirmation surface. A profile/runtime change is rejected by the manager. */
internal class SharedMcpActivation(val scope:SharedMcpScope?,initial:List<SharedMcpTarget>){
    var selected by mutableStateOf(initial.distinct())
    var custom by mutableStateOf(initial.isEmpty())
    val ready:Boolean get()=scope!=null&&selected.isNotEmpty()
}

@Composable
internal fun rememberSharedMcpActivation(
    manager:SharedMcpManager, remote:Boolean, workspace:String?=null, reset:Any?=null,
    explicitDevice:Boolean=false, preferredProvider:String?=null,
    existing:SharedMcpDefinition?=null,
):SharedMcpActivation=remember(manager,remote,workspace,reset,explicitDevice,preferredProvider,existing?.id){
    val scope=runCatching{manager.activationScope(workspace,remote)}.getOrNull()
    val remembered=if(scope!=null&&existing!=null)manager.ownedTargets(existing,scope) else emptyList()
    val initial=when {
        scope==null -> emptyList()
        remembered.isNotEmpty() -> remembered.filter { it in scope.targets }
        explicitDevice -> emptyList()
        preferredProvider!=null -> scope.targets.filter{it.provider==preferredProvider}
        else -> scope.defaultTargets
    }
    SharedMcpActivation(scope,initial)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SharedMcpScopePicker(activation:SharedMcpActivation,enabled:Boolean=true){
    val scope=activation.scope
    if(scope==null){DsHintBanner(stringResource(R.string.shared_mcp_failure),tone=DsStatusTone.WARNING);return}
    val names=activation.selected.map { sharedMcpProviderLabel(it.provider) }.distinct().joinToString(", ")
    DsSettingsGroup(1){
        DsSettingsRow(title=stringResource(R.string.shared_mcp_apply_scope),
            subtitle=stringResource(R.string.shared_mcp_apply_context,scope.runtimeLabel,scope.profile),
            trailingText=stringResource(R.string.shared_mcp_target_count,activation.selected.size),
            expanded=activation.custom,enabled=enabled,onClick={activation.custom=!activation.custom})
    }
    if(names.isNotEmpty())SettingsSectionFooter(names)
    DsExpandableContent(expanded=activation.custom){
        FlowRow(modifier=Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(AgclioDesign.spacing.sm),verticalArrangement=Arrangement.spacedBy(AgclioDesign.spacing.sm)){
            scope.targets.forEach{target->
                val checked=target in activation.selected
                val label=sharedMcpProviderLabel(target.provider)+if(target.workspace!=null)" · "+stringResource(R.string.shared_mcp_workspace_scope)else ""
                DsPresetChip(label,checked,{activation.selected=if(checked)activation.selected-target else activation.selected+target},enabled=enabled)
            }
        }
    }
    if(!activation.ready)SettingsSectionFooter(stringResource(R.string.shared_mcp_select_targets))
    else SettingsSectionFooter(stringResource(R.string.shared_mcp_activation_note))
}

internal fun SharedMcpTargetReceipt.displayStatus(context:Context):String=context.getString(when(state){
    "ASSIGNED" -> if(enabled==false)R.string.shared_mcp_disabled else R.string.shared_mcp_configured
    "NEXT_SESSION","PENDING_SESSION" -> R.string.shared_mcp_wait_session
    "PENDING_AUTHORIZATION" -> R.string.shared_mcp_wait_auth
    "MISSING" -> R.string.shared_mcp_pending
    "OFF" -> R.string.shared_mcp_disabled
    "CONFLICT" -> R.string.shared_mcp_conflict
    else -> R.string.shared_mcp_unavailable
})
internal fun SharedMcpBatchResult.receiptSummary(context:Context):String =
    results.joinToString(" · "){sharedMcpProviderLabel(it.provider)+": "+it.displayStatus(context)}
internal fun SharedMcpBatchResult.hasUnconfirmedTargets():Boolean =
    results.any{it.state in setOf("MISSING","CONFLICT","UNAVAILABLE","PENDING_AUTHORIZATION")}

/** Same scoped confirmation when an item was selected from the discovery list or re-enabled. */
@Composable
internal fun SharedMcpActivationSheet(
    manager:SharedMcpManager,definition:SharedMcpDefinition,workspace:String?=null,
    existing:Boolean=false,preferredProvider:String?=null,
    onDismiss:()->Unit,onComplete:(SharedMcpBatchResult)->Unit,
){
    val activation=rememberSharedMcpActivation(manager,definition.remote,workspace,definition.id,
        explicitDevice=requiresExplicitDeviceTargets(definition.url),preferredProvider=preferredProvider,
        existing=definition.takeIf{existing})
    val context=LocalContext.current;val jobScope=rememberCoroutineScope()
    var busy by remember(definition.id){mutableStateOf(false)}
    var failed by remember(definition.id){mutableStateOf(false)}
    DsBottomSheet(onDismiss={if(!busy)onDismiss()},skipPartiallyExpanded=true,dismissible=!busy){
        DsSheetScrollColumn(contentPadding=PaddingValues(AgclioDesign.spacing.lg),verticalArrangement=Arrangement.spacedBy(AgclioDesign.spacing.md)){
            Text(definition.name,style=MaterialTheme.typography.titleLarge)
            SharedMcpScopePicker(activation,!busy)
            if(failed)DsHintBanner(stringResource(R.string.shared_mcp_failure),tone=DsStatusTone.DANGER)
            DsActionPair(secondaryLabel=stringResource(R.string.accounts_ui_cancel),
                primaryLabel=stringResource(if(existing)R.string.shared_mcp_enable else R.string.shared_mcp_add_enable),
                secondaryEnabled=!busy,primaryEnabled=activation.ready&&!busy,primaryLoading=busy,
                onSecondary=onDismiss,onPrimary={
                    val captured=activation.scope?:return@DsActionPair
                    val targets=activation.selected.toList();if(targets.isEmpty()||busy)return@DsActionPair
                    busy=true;failed=false
                    jobScope.launch{
                        try{
                            val receipt=if(existing)manager.setEnabledForScope(definition.id,captured,true,targets)
                            else manager.addAndEnable(definition,captured,targets)
                            onComplete(receipt)
                        }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){failed=true}
                        finally{busy=false}
                    }
                })
        }
    }
}
