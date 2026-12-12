package org.fossify.filemanager.dialogs

import android.os.Environment
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.extensions.getDocumentFile
import org.fossify.commons.extensions.getFileInputStreamSync
import org.fossify.commons.extensions.isPathOnOTG
import org.fossify.commons.extensions.isRestrictedSAFOnlyRoot
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.filemanager.R
import org.fossify.filemanager.activities.SimpleActivity
import org.fossify.filemanager.extensions.config
import java.io.File
import java.security.MessageDigest

class StorageCleanupDialog(private val activity: SimpleActivity) {
    private data class FileEntry(val path: String, val size: Long)

    private data class ScanResult(
        val duplicateGroups: List<List<FileEntry>>,
        val emptyDirectories: List<String>,
        val duplicateBytes: Long
    )

    fun show() {
        FilePickerDialog(
            activity = activity,
            currPath = Environment.getExternalStorageDirectory().absolutePath,
            pickFile = false,
            showHidden = activity.config.shouldShowHidden(),
            showFAB = true,
            canAddShowHiddenButton = true,
            showFavoritesButton = true
        ) { root ->
            showScanDialog(root)
        }
    }

    private fun showScanDialog(root: String) {
        var result: ScanResult? = null
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.storage_cleanup)
            .setMessage(R.string.cleanup_scan_prompt)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.scan, null)
            .create()

        dialog.setOnShowListener {
            val actionButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            actionButton.setOnClickListener {
                val scan = result
                if (scan == null) {
                    actionButton.isEnabled = false
                    dialog.setMessage(activity.getString(R.string.cleanup_scanning))
                    ensureBackgroundThread {
                        try {
                            result = scanStorage(root)
                            activity.runOnUiThread {
                                val findings = result!!
                                dialog.setMessage(
                                    activity.getString(
                                        R.string.cleanup_findings,
                                        findings.duplicateGroups.sumOf { it.size - 1 },
                                        findings.duplicateBytes,
                                        findings.emptyDirectories.size
                                    )
                                )
                                actionButton.text = activity.getString(R.string.clean_now)
                                actionButton.isEnabled = true
                            }
                        } catch (exception: Exception) {
                            activity.runOnUiThread {
                                dialog.setMessage(exception.localizedMessage ?: activity.getString(R.string.unknown_error_occurred))
                                actionButton.text = activity.getString(R.string.scan)
                                actionButton.isEnabled = true
                                result = null
                            }
                        }
                    }
                } else {
                    actionButton.isEnabled = false
                    ensureBackgroundThread {
                        var failedDeletions = 0
                        val deletedDuplicates = scan.duplicateGroups.sumOf { group ->
                            group.drop(1).count { duplicate ->
                                try {
                                    if (
                                        isFile(duplicate.path) &&
                                        size(duplicate.path) == duplicate.size &&
                                        sha256(duplicate.path) == sha256(group.first().path)
                                    ) {
                                        val deleted = delete(duplicate.path)
                                        if (!deleted) failedDeletions++
                                        deleted
                                    } else {
                                        false
                                    }
                                } catch (_: Exception) {
                                    failedDeletions++
                                    false
                                }
                            }
                        }
                        val deletedDirectories = scan.emptyDirectories.count { path ->
                            if (isDirectory(path) && children(path).isEmpty()) {
                                val deleted = delete(path)
                                if (!deleted) failedDeletions++
                                deleted
                            } else {
                                false
                            }
                        }
                        activity.runOnUiThread {
                            Toast.makeText(
                                activity,
                                activity.getString(
                                    R.string.cleanup_complete,
                                    deletedDuplicates,
                                    deletedDirectories,
                                    failedDeletions
                                ),
                                Toast.LENGTH_LONG
                            ).show()
                            dialog.dismiss()
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun scanStorage(root: String): ScanResult {
        if (!isDirectory(root)) error(activity.getString(R.string.storage_unavailable))
        val files = mutableListOf<FileEntry>()
        val directories = mutableListOf<String>()
        val visited = HashSet<String>()

        fun collect(directory: String) {
            val canonicalPath = canonicalPath(directory)
            if (!visited.add(canonicalPath)) return
            directories.add(directory)
            children(directory).forEach { child ->
                when {
                    isDirectory(child) -> collect(child)
                    isFile(child) -> files.add(FileEntry(child, size(child)))
                }
            }
        }
        collect(root)

        val duplicateGroups = files.groupBy { it.size }
            .values.filter { it.size > 1 }
            .flatMap { sameSize ->
                sameSize.groupBy { sha256(it.path) }.values.filter { it.size > 1 }
            }
        val duplicateBytes = duplicateGroups.sumOf { group -> group.drop(1).sumOf { it.size } }
        val emptyDirectories = mutableSetOf<String>()
        directories.asReversed().forEach { directory ->
            if (children(directory).all { it in emptyDirectories }) emptyDirectories.add(directory)
        }
        emptyDirectories.remove(root)
        return ScanResult(duplicateGroups, emptyDirectories.toList(), duplicateBytes)
    }

    private fun children(path: String): List<String> {
        val useDocumentFile = activity.isPathOnOTG(path) || activity.isRestrictedSAFOnlyRoot(path)
        if (useDocumentFile) {
            val directory = activity.getDocumentFile(path)
                ?: error(activity.getString(R.string.storage_scan_failed, path))
            return directory.listFiles().mapNotNull { document ->
                document.name?.let { "$path/${it}" }
            }
        }
        val directory = File(path)
        return directory.listFiles()
            ?.map { it.absolutePath }
            ?: error(activity.getString(R.string.storage_scan_failed, path))
    }

    private fun isDirectory(path: String): Boolean =
        if (activity.isPathOnOTG(path) || activity.isRestrictedSAFOnlyRoot(path)) {
            activity.getDocumentFile(path)?.isDirectory == true
        } else {
            File(path).isDirectory
        }

    private fun isFile(path: String): Boolean =
        if (activity.isPathOnOTG(path) || activity.isRestrictedSAFOnlyRoot(path)) {
            activity.getDocumentFile(path)?.isFile == true
        } else {
            File(path).isFile
        }

    private fun size(path: String): Long =
        if (activity.isPathOnOTG(path) || activity.isRestrictedSAFOnlyRoot(path)) {
            activity.getDocumentFile(path)?.length()
                ?: error(activity.getString(R.string.file_not_found))
        } else {
            File(path).length()
        }

    private fun sha256(path: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val input = activity.getFileInputStreamSync(path)
            ?: error(activity.getString(R.string.file_not_found))
        input.use {
            val buffer = ByteArray(131072)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun delete(path: String): Boolean =
        if (activity.isPathOnOTG(path) || activity.isRestrictedSAFOnlyRoot(path)) {
            activity.getDocumentFile(path)?.delete() == true
        } else {
            File(path).delete()
        }

    private fun canonicalPath(path: String): String =
        if (activity.isPathOnOTG(path) || activity.isRestrictedSAFOnlyRoot(path)) path else File(path).canonicalPath
}
