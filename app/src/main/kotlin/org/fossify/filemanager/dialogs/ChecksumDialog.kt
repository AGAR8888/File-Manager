package org.fossify.filemanager.dialogs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.getDocumentFile
import org.fossify.commons.extensions.getFileInputStreamSync
import org.fossify.commons.extensions.isPathOnOTG
import org.fossify.commons.extensions.isRestrictedSAFOnlyRoot
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.filemanager.R
import java.io.File
import java.io.BufferedInputStream
import java.security.MessageDigest

class ChecksumDialog(private val activity: BaseSimpleActivity, private val path: String) {
    fun show() {
        AlertDialog.Builder(activity)
            .setTitle(R.string.calculate_checksum)
            .setItems(arrayOf("MD5", "SHA-256")) { _, which ->
                calculate(if (which == 0) "MD5" else "SHA-256")
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun calculate(algorithm: String) {
        ensureBackgroundThread {
            try {
                val digest = MessageDigest.getInstance(algorithm)
                if (!exists(path)) error(activity.getString(R.string.file_not_found))
                if (isDirectory(path)) {
                    collectFiles(path).sortedBy { it.removePrefix(path).trimStart('/') }.forEach { child ->
                        digest.update(child.removePrefix(path).trimStart('/').toByteArray(Charsets.UTF_8))
                        digest.update(0.toByte())
                        updateDigest(digest, child)
                    }
                } else {
                    updateDigest(digest, path)
                }
                val result = digest.digest().joinToString("") { "%02x".format(it) }
                activity.runOnUiThread { showResult(algorithm, result) }
            } catch (exception: Exception) {
                activity.runOnUiThread { activity.showErrorToast(exception) }
            }
        }
    }

    private fun updateDigest(digest: MessageDigest, path: String) {
        val source = activity.getFileInputStreamSync(path)
            ?: error(activity.getString(R.string.file_not_found))
        BufferedInputStream(source, 131072).use { input ->
            val buffer = ByteArray(131072)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) return
                digest.update(buffer, 0, count)
            }
        }
    }

    private fun collectFiles(root: String): List<String> {
        val files = mutableListOf<String>()
        val visitedDirectories = HashSet<String>()
        fun collect(directory: String) {
            val canonicalPath = if (usesDocumentFile(directory)) directory else File(directory).canonicalPath
            if (!visitedDirectories.add(canonicalPath)) return
            children(directory).forEach { child ->
                if (isDirectory(child)) collect(child) else if (isFile(child)) files.add(child)
            }
        }
        collect(root)
        return files
    }

    private fun children(path: String): List<String> {
        if (usesDocumentFile(path)) {
            val directory = activity.getDocumentFile(path)
                ?: error(activity.getString(R.string.storage_scan_failed, path))
            return directory.listFiles().mapNotNull { child -> child.name?.let { "$path/$it" } }
        }
        return File(path).listFiles()
            ?.map { it.absolutePath }
            ?: error(activity.getString(R.string.storage_scan_failed, path))
    }

    private fun usesDocumentFile(path: String) =
        activity.isPathOnOTG(path) || activity.isRestrictedSAFOnlyRoot(path)

    private fun exists(path: String) = if (usesDocumentFile(path)) {
        activity.getDocumentFile(path)?.exists() == true
    } else {
        File(path).exists()
    }

    private fun isDirectory(path: String) = if (usesDocumentFile(path)) {
        activity.getDocumentFile(path)?.isDirectory == true
    } else {
        File(path).isDirectory
    }

    private fun isFile(path: String) = if (usesDocumentFile(path)) {
        activity.getDocumentFile(path)?.isFile == true
    } else {
        File(path).isFile
    }

    private fun showResult(algorithm: String, checksum: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.checksum_result, algorithm))
            .setMessage(checksum)
            .setNegativeButton(R.string.close, null)
            .setNeutralButton(R.string.compare) { _, _ -> showCompareDialog(checksum) }
            .setPositiveButton(R.string.copy) { _, _ ->
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("checksum", checksum))
                activity.toast(R.string.checksum_copied)
            }
            .show()
    }

    private fun showCompareDialog(checksum: String) {
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.paste_checksum)
            setSingleLine(true)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.compare_checksum)
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.compare) { _, _ ->
                val matches = input.text.toString().trim().equals(checksum, ignoreCase = true)
                activity.toast(if (matches) R.string.checksum_matches else R.string.checksum_mismatch)
            }
            .show()
    }
}
