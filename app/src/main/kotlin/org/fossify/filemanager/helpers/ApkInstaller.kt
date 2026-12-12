package org.fossify.filemanager.helpers

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.documentfile.provider.DocumentFile
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.FileHeader
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.filemanager.R
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale

object ApkInstaller {
    private const val BUFFER_SIZE = 131072
    const val OBB_FOLDER_REQUEST_CODE = 7612

    private data class PendingObbInstall(
        val archivePath: String,
        val packageName: String,
        val stagedBundle: File?
    )

    private var pendingObbInstall: PendingObbInstall? = null

    private data class BundleInfo(
        val apkHeaders: List<FileHeader>,
        val packageName: String,
        val appName: String,
        val versionName: String,
        val versionCode: Long,
        val totalSize: Long
    )

    fun showPackageInfo(activity: Activity, path: String) {
        inspectAndConfirm(activity, path, null)
    }

    fun showPackageInfo(activity: Activity, uri: Uri) {
        inspectAndConfirm(activity, null, uri)
    }

    private fun inspectAndConfirm(activity: Activity, originalPath: String?, sourceUri: Uri?) {
        ensureBackgroundThread {
            var stagedBundle: File? = null
            var extractedApk: File? = null
            try {
                val path = originalPath ?: run {
                    val name = sourceUri?.lastPathSegment?.substringAfterLast('/') ?: "bundle.apk"
                    val extension = name.substringAfterLast('.', "zip")
                    stagedBundle = File.createTempFile("install-", ".$extension", activity.cacheDir)
                    activity.contentResolver.openInputStream(sourceUri!!)?.use { input ->
                        FileOutputStream(stagedBundle!!).use { output -> input.copyTo(output, BUFFER_SIZE) }
                    } ?: error(activity.getString(R.string.apk_info_unavailable))
                    stagedBundle!!.absolutePath
                }

                val singleApkInfo = activity.packageManager.getPackageArchiveInfo(path, 0)
                val info = if (singleApkInfo != null) {
                    val packageInfo = singleApkInfo
                    val appName = packageInfo.applicationInfo?.loadLabel(activity.packageManager)?.toString()
                        ?: packageInfo.packageName
                    BundleInfo(
                        emptyList(),
                        packageInfo.packageName,
                        appName,
                        packageInfo.versionName ?: activity.getString(R.string.unknown),
                        packageInfoVersionCode(packageInfo),
                        File(path).length()
                    )
                } else {
                    val archive = ZipFile(path)
                    val apkHeaders = archive.fileHeaders.filter { it.fileName.endsWith(".apk", true) }
                    if (apkHeaders.isEmpty()) error(activity.getString(R.string.no_apk_files_in_bundle))
                    val baseHeader = apkHeaders.minByOrNull {
                        if (it.fileName.substringAfterLast('/').equals("base.apk", true)) 0 else 1
                    } ?: error(activity.getString(R.string.no_apk_files_in_bundle))
                    extractedApk = File.createTempFile("install-info-", ".apk", activity.cacheDir)
                    archive.getInputStream(baseHeader).use { input ->
                        FileOutputStream(extractedApk!!).use { output -> input.copyTo(output, BUFFER_SIZE) }
                    }
                    val packageInfo = activity.packageManager.getPackageArchiveInfo(extractedApk!!.path, 0)
                        ?: error(activity.getString(R.string.apk_info_unavailable))
                    val manifestName = readXapkName(archive)
                    BundleInfo(
                        apkHeaders,
                        packageInfo.packageName,
                        manifestName ?: packageInfo.applicationInfo?.loadLabel(activity.packageManager)?.toString()
                            ?: packageInfo.packageName,
                        packageInfo.versionName ?: activity.getString(R.string.unknown),
                        packageInfoVersionCode(packageInfo),
                        archive.fileHeaders
                            .filterNot { it.isDirectory }
                            .sumOf { it.uncompressedSize.coerceAtLeast(0L) }
                    )
                }

                val confirmDetails = activity.getString(
                    R.string.apk_install_confirmation,
                    info.appName,
                    info.packageName,
                    info.versionName,
                    info.versionCode,
                    if (info.apkHeaders.isEmpty()) 1 else info.apkHeaders.size,
                    formatBytes(info.totalSize)
                )
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) {
                        stagedBundle?.delete()
                        return@runOnUiThread
                    }
                    AlertDialog.Builder(activity)
                        .setTitle(R.string.apk_information)
                        .setMessage(confirmDetails)
                        .setNegativeButton(R.string.cancel) { _, _ -> stagedBundle?.delete() }
                        .setPositiveButton(R.string.install) { _, _ ->
                            install(
                                activity,
                                path,
                                info.packageName,
                                info.apkHeaders.isEmpty(),
                                stagedBundle
                            )
                        }
                        .setOnCancelListener { stagedBundle?.delete() }
                        .show()
                }
            } catch (exception: Exception) {
                stagedBundle?.delete()
                activity.runOnUiThread { activity.showErrorToast(exception) }
            } finally {
                extractedApk?.delete()
            }
        }
    }

    private fun packageInfoVersionCode(packageInfo: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode.toLong()
        }

    private fun readXapkName(archive: ZipFile): String? {
        val manifest = archive.fileHeaders.firstOrNull {
            it.fileName.equals("manifest.json", true) || it.fileName.endsWith("/manifest.json", true)
        } ?: return null
        val json = archive.getInputStream(manifest).bufferedReader().use { it.readText() }
        val objectValue = org.json.JSONObject(json)
        return objectValue.optString("name").takeIf { it.isNotBlank() }
    }

    private fun install(
        activity: Activity,
        path: String,
        packageName: String,
        isSingleApk: Boolean,
        stagedBundle: File?
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            activity.startActivity(intent)
            stagedBundle?.delete()
            return
        }

        ensureBackgroundThread {
            try {
                val obbHeaders = if (isSingleApk) {
                    emptyList()
                } else {
                    ZipFile(path).fileHeaders.filter {
                        it.fileName.startsWith("Android/obb/$packageName/") && !it.isDirectory
                    }
                }
                if (obbHeaders.isNotEmpty()) {
                    try {
                        copyObbFilesDirect(activity, ZipFile(path), obbHeaders, packageName)
                    } catch (_: Exception) {
                        pendingObbInstall = PendingObbInstall(path, packageName, stagedBundle)
                        activity.runOnUiThread { requestObbFolder(activity) }
                        return@ensureBackgroundThread
                    }
                }
                createAndCommitSession(activity, path, packageName, isSingleApk)
            } catch (exception: Exception) {
                activity.runOnUiThread { activity.showErrorToast(exception) }
            } finally {
                if (pendingObbInstall?.stagedBundle !== stagedBundle) stagedBundle?.delete()
            }
        }
    }

    private fun copyObbFilesDirect(
        activity: Activity,
        archive: ZipFile,
        obbHeaders: List<FileHeader>,
        packageName: String
    ) {
        val root = File(Environment.getExternalStorageDirectory(), "Android/obb/$packageName")
        obbHeaders.forEach { header ->
            val relativePath = header.fileName.removePrefix("Android/obb/$packageName/")
            val output = File(root, relativePath)
            if (!output.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
                error(activity.getString(R.string.invalid_obb_path))
            }
            val parent = output.parentFile ?: error(activity.getString(R.string.invalid_obb_path))
            if (!parent.isDirectory && !parent.mkdirs()) {
                error(activity.getString(R.string.obb_copy_failed))
            }
            archive.getInputStream(header).use { input ->
                FileOutputStream(output).use { target -> input.copyTo(target, BUFFER_SIZE) }
            }
        }
    }

    private fun requestObbFolder(activity: Activity) {
        AlertDialog.Builder(activity)
            .setMessage(R.string.select_obb_folder)
            .setNegativeButton(R.string.cancel) { _, _ ->
                pendingObbInstall?.stagedBundle?.delete()
                pendingObbInstall = null
            }
            .setPositiveButton(R.string.ok) { _, _ ->
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
                activity.startActivityForResult(intent, OBB_FOLDER_REQUEST_CODE)
            }
            .show()
    }

    fun onObbFolderPicked(activity: Activity, resultCode: Int, resultData: Intent?) {
        val pending = pendingObbInstall ?: return
        pendingObbInstall = null
        val treeUri = resultData?.data
        if (resultCode != Activity.RESULT_OK || treeUri == null) {
            pending.stagedBundle?.delete()
            return
        }
        try {
            activity.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // Some document providers do not offer persistable permissions.
        }
        ensureBackgroundThread {
            try {
                val archive = ZipFile(pending.archivePath)
                val obbHeaders = archive.fileHeaders.filter {
                    it.fileName.startsWith("Android/obb/${pending.packageName}/") && !it.isDirectory
                }
                copyObbFilesToTree(activity, archive, obbHeaders, pending.packageName, treeUri)
                createAndCommitSession(activity, pending.archivePath, pending.packageName, isSingleApk = false)
            } catch (exception: Exception) {
                activity.runOnUiThread { activity.showErrorToast(exception) }
            } finally {
                pending.stagedBundle?.delete()
            }
        }
    }

    private fun copyObbFilesToTree(
        activity: Activity,
        archive: ZipFile,
        obbHeaders: List<FileHeader>,
        packageName: String,
        treeUri: Uri
    ) {
        val root = DocumentFile.fromTreeUri(activity, treeUri)
            ?: error(activity.getString(R.string.obb_copy_failed))
        if (!root.name.equals("obb", true)) error(activity.getString(R.string.select_obb_folder))
        val packageDirectory = root.findFile(packageName) ?: root.createDirectory(packageName)
            ?: error(activity.getString(R.string.obb_copy_failed))

        obbHeaders.forEach { header ->
            val relativePath = header.fileName.removePrefix("Android/obb/$packageName/")
            if (relativePath.startsWith("/") || relativePath.split('/').any { it == ".." }) {
                error(activity.getString(R.string.invalid_obb_path))
            }
            val segments = relativePath.split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty()) error(activity.getString(R.string.invalid_obb_path))
            var parent = packageDirectory
            segments.dropLast(1).forEach { segment ->
                parent = parent.findFile(segment) ?: parent.createDirectory(segment)
                    ?: error(activity.getString(R.string.obb_copy_failed))
            }
            val output = parent.createFile("application/octet-stream", segments.last())
                ?: error(activity.getString(R.string.obb_copy_failed))
            val outputStream = activity.contentResolver.openOutputStream(output.uri)
                ?: error(activity.getString(R.string.obb_copy_failed))
            archive.getInputStream(header).use { input ->
                outputStream.use { target -> input.copyTo(target, BUFFER_SIZE) }
            }
        }
    }

    private fun createAndCommitSession(
        activity: Activity,
        path: String,
        packageName: String,
        isSingleApk: Boolean
    ) {
        val installer = activity.packageManager.packageInstaller
        var sessionId = -1
        try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                .apply { setAppPackageName(packageName) }
            sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                if (isSingleApk) {
                    FileInputStream(path).use { input ->
                        session.openWrite(File(path).name, 0, File(path).length()).use { output ->
                            input.copyTo(output, BUFFER_SIZE)
                            session.fsync(output)
                        }
                    }
                } else {
                    val archive = ZipFile(path)
                    val apkHeaders = archive.fileHeaders.filter { it.fileName.endsWith(".apk", true) }
                    if (apkHeaders.isEmpty()) error(activity.getString(R.string.no_apk_files_in_bundle))
                    val names = HashSet<String>()
                    apkHeaders.forEachIndexed { index, header ->
                        val name = header.fileName.substringAfterLast('/').ifEmpty { "split-$index.apk" }
                        if (!names.add(name)) error(activity.getString(R.string.duplicate_apk_entry, name))
                        archive.getInputStream(header).use { input ->
                            session.openWrite(name, 0, header.uncompressedSize).use { output ->
                                input.copyTo(output, BUFFER_SIZE)
                                session.fsync(output)
                            }
                        }
                    }
                }

                val intent = Intent(activity, PackageInstallReceiver::class.java)
                    .setAction("${activity.packageName}.PACKAGE_INSTALL_STATUS")
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE
                    else 0
                val pendingIntent = PendingIntent.getBroadcast(activity, sessionId, intent, flags)
                session.commit(pendingIntent.intentSender)
            }
        } catch (exception: Exception) {
            if (sessionId != -1) installer.abandonSession(sessionId)
            activity.runOnUiThread { activity.showErrorToast(exception) }
        }
    }

    private fun formatBytes(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var amount = bytes.toDouble()
        var index = 0
        while (amount >= 1024 && index < units.lastIndex) {
            amount /= 1024
            index++
        }
        return String.format(Locale.ROOT, "%.1f %s", amount, units[index])
    }
}
