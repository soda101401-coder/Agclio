package ai.antigem.data.preferences

/**
 * Application build-time metadata injected once by AntiGemApplication.onCreate(),
 * allowing extracted Gradle modules to read build constants without depending on :app's BuildConfig.
 */
object AppBuildConfig {
    @Volatile var applicationId: String = "ai.antigcn"
    @Volatile var targetAbi: String = "arm64"
    @Volatile var versionCode: Int = 1
    @Volatile var versionName: String = "2.0.2"
    @Volatile var bridgePort: Int = 1240
    @Volatile var hubPort: Int = 1241
    @Volatile var browserMcpPort: Int = 8769
    @Volatile var apkSuffix: String = ""
    @Volatile var hasChroot: Boolean = false
    @Volatile var isDebug: Boolean = false

    fun configure(
        applicationId: String,
        targetAbi: String,
        versionCode: Int,
        versionName: String,
        bridgePort: Int,
        hubPort: Int,
        browserMcpPort: Int = 8769,
        apkSuffix: String = "",
        hasChroot: Boolean,
        isDebug: Boolean
    ) {
        this.applicationId = applicationId
        this.targetAbi = targetAbi
        this.versionCode = versionCode
        this.versionName = versionName
        this.bridgePort = bridgePort
        this.hubPort = hubPort
        this.browserMcpPort = browserMcpPort
        this.apkSuffix = apkSuffix
        this.hasChroot = hasChroot
        this.isDebug = isDebug
    }
}
