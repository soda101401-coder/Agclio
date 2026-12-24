package ai.antigem.data.webpreview

import ai.antigem.data.session.SessionKey

/** The exact native conversation and workspace, not whichever chat happens to be visible later. */
data class DesignTarget(val key:SessionKey,val runtimeId:String,val cwd:String,val bridgeEpoch:Long)
data class DesignHandoff(val target:DesignTarget,val text:String,val imagePath:String?=null)
