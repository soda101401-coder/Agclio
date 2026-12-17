package ai.antigem.data.local

import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.Context
import ai.antigem.data.preferences.AuthPreferences
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Process

/** Non-privileged admission contract. Discovery never starts a service or grants Root. */
object RootChrootCompanion {
    private const val PACKAGE = "ai.antigcn.rootchroot"
    private const val SERVICE = "$PACKAGE.RootLifecycleService"
    private const val SETUP_ACTIVITY = "$PACKAGE.RootSetupActivity"
    private const val PERMISSION = "$PACKAGE.permission.LIFECYCLE"

    enum class Admission {
        DISABLED, REMOTE_RUNTIME, MISSING, UNTRUSTED, USER_AUTHORIZATION_REQUIRED
    }

    internal data class ServiceEvidence(
        val ownerUid: Int,
        val companionUid: Int,
        val applicationUid: Boolean,
        val sameSigner: Boolean,
        val enabledAndExported: Boolean,
        val signaturePermissionOwnedByCompanion: Boolean,
    )

    internal fun evaluate(optedIn: Boolean, local: Boolean, evidence: ServiceEvidence?): Admission {
        if (!optedIn) return Admission.DISABLED
        if (!local) return Admission.REMOTE_RUNTIME
        evidence ?: return Admission.MISSING
        if (!evidence.applicationUid || evidence.companionUid == evidence.ownerUid ||
            !evidence.sameSigner || !evidence.enabledAndExported || !evidence.signaturePermissionOwnedByCompanion
        ) return Admission.UNTRUSTED

        // Package identity is not proof that the user granted anything, nor that a
        // running broker is ready. No code path in discovery returns a launch capability.
        return Admission.USER_AUTHORIZATION_REQUIRED
    }

    internal fun inspect(context: Context, optedIn: Boolean, local: Boolean): Admission {
        if (!optedIn || !local) return evaluate(optedIn, local, null)
        val pm = context.packageManager
        return try {
            val service = pm.getServiceInfo(ComponentName(PACKAGE, SERVICE), 0)
            val app = service.applicationInfo
            val owner = context.applicationInfo.uid
            val permission = pm.getPermissionInfo(PERMISSION, 0)
            evaluate(optedIn, local, ServiceEvidence(
                ownerUid = owner,
                companionUid = app.uid,
                applicationUid = Process.isApplicationUid(app.uid),
                sameSigner = pm.checkSignatures(context.packageName, PACKAGE) == PackageManager.SIGNATURE_MATCH,
                enabledAndExported = app.enabled && service.enabled && service.exported,
                signaturePermissionOwnedByCompanion = service.permission == PERMISSION &&
                    permission.packageName == PACKAGE && permission.protection == PermissionInfo.PROTECTION_SIGNATURE &&
                    permission.protectionFlags == 0,
            ))
        } catch (_: PackageManager.NameNotFoundException) {
            Admission.MISSING
        } catch (_: SecurityException) {
            Admission.UNTRUSTED
        }
    }

    internal fun setupRequestAllowed(
        local: Boolean,
        packageAdmission: Admission,
        activityAttested: Boolean,
        callerHasSignaturePermission: Boolean,
    ): Boolean = local && packageAdmission == Admission.USER_AUTHORIZATION_REQUIRED &&
        activityAttested && callerHasSignaturePermission

    private fun setupComponent(context: Context): ComponentName? {
        if (context.packageName != "ai.antigcn" || AuthPreferences.currentRemoteMode) return null
        val admission = inspect(context, optedIn = true, local = true)
        val permissionGranted = context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
        if (admission != Admission.USER_AUTHORIZATION_REQUIRED || !permissionGranted) return null
        return try {
            val target = ComponentName(PACKAGE, SETUP_ACTIVITY)
            val pm = context.packageManager
            val service = pm.getServiceInfo(ComponentName(PACKAGE, SERVICE), 0)
            val activity = pm.getActivityInfo(target, 0)
            val attested = activity.permission == PERMISSION && activity.enabled && activity.exported &&
                activity.applicationInfo.enabled && activity.applicationInfo.uid == service.applicationInfo.uid &&
                activity.applicationInfo.uid != context.applicationInfo.uid &&
                Process.isApplicationUid(activity.applicationInfo.uid) &&
                pm.checkSignatures(context.packageName, PACKAGE) == PackageManager.SIGNATURE_MATCH
            target.takeIf { setupRequestAllowed(true, admission, attested, permissionGranted) }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** Discovery is read-only; the explicit setup click opens the companion's consent UI, not a Root session. */
    fun setupAvailable(context: Context): Boolean = setupComponent(context) != null

    fun openSetupFromSettings(context: Context): Boolean {
        val component = setupComponent(context) ?: return false
        return try {
            context.startActivity(
                Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
            )
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
