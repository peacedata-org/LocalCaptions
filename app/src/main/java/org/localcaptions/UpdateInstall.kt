package org.localcaptions

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class UpdateProvider : FileProvider()

private fun PackageInfo.releaseSigner(): android.content.pm.Signature {
    val forbidden = ApplicationInfo.FLAG_DEBUGGABLE or ApplicationInfo.FLAG_TEST_ONLY
    check(checkNotNull(applicationInfo).flags and forbidden == 0)
    return checkNotNull(signingInfo?.apkContentsSigners?.singleOrNull())
}

internal suspend fun installUpdate(activity: Activity, apk: File, plan: UpdatePlan, idle: () -> Boolean) {
    check(idle())
    val uri = withContext(Dispatchers.IO) {
        val manager = activity.packageManager
        check(manager.canRequestPackageInstalls())
        val file = apk.canonicalFile
        check(file.parentFile == File(activity.cacheDir.canonicalFile, "updates"))
        check(file.isFile && file.extension == "apk" && file.length() == plan.size)
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val installed = manager.getPackageInfo(activity.packageName, flags)
        val candidate = checkNotNull(manager.getPackageArchiveInfo(file.path, flags))
        check(candidate.packageName == installed.packageName && candidate.versionName == plan.version)
        check(candidate.longVersionCode == plan.versionCode.toLong() && candidate.longVersionCode > installed.longVersionCode)
        check(candidate.releaseSigner() == installed.releaseSigner())

        FileProvider.getUriForFile(activity, activity.packageName + ".updates", file)
    }
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    check(idle())
    activity.startActivity(intent)
}
