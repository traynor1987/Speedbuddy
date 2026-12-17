package uk.co.traynor.speedbuddy

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import java.security.MessageDigest

/** Read-only snapshot for the original-key NovaOS app on this device. */
class LiveLimitProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val manager = requireNotNull(context).packageManager
        val allowed = callingPackage == NOVA_PACKAGE && runCatching {
            val info = manager.getPackageInfo(NOVA_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
            val signer = info.signingInfo?.apkContentsSigners?.singleOrNull() ?: return@runCatching false
            info.applicationInfo?.uid == Binder.getCallingUid() &&
                MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())
                    .joinToString("") { "%02x".format(it) } == NOVA_CERTIFICATE
        }.getOrDefault(false)
        if (!allowed) throw SecurityException("Live limits require the original NovaOS signing certificate")
        if (method != "current_limit" || arg != null || extras != null ||
            requireNotNull(context).checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) return null
        val state = DriveBus.state.value
        val decision = state.limitDecision ?: return null
        val fix = state.fix ?: return null
        val mph = decision.mph?.takeIf { it in 5..100 } ?: return null
        if (!state.active || state.mockFix || decision.assumed || state.road == null ||
            state.roadDecisionElapsedMs != fix.elapsedMs || state.pendingConfirmedLimit ||
            state.limitPresentation?.changing == true || state.limitMph != mph ||
            fix.accuracyM !in 0.0..18.0 || SystemClock.elapsedRealtime() - fix.elapsedMs !in 0L..5_000L
        ) return null
        return Bundle().apply {
            putInt("version", 1)
            putInt("mph", mph)
            putLong("measuredAtElapsed", fix.elapsedMs)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        throw UnsupportedOperationException()
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    private companion object {
        const val NOVA_PACKAGE = "uk.co.traynor.privategallery"
        const val NOVA_CERTIFICATE = "94f2bfc6567f26d067d29077111cfd0ce86d38263c642ad115e43365f05b0d17"
    }
}
