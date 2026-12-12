package org.fossify.filemanager.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import android.widget.Toast
import androidx.core.app.NotificationCompat
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.fossify.filemanager.R
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.math.max

class FileOperationService : Service() {
    companion object {
        private const val ACTION_COPY = "org.fossify.filemanager.action.COPY"
        private const val ACTION_MOVE = "org.fossify.filemanager.action.MOVE"
        private const val ACTION_COMPRESS = "org.fossify.filemanager.action.COMPRESS"
        private const val ACTION_EXTRACT = "org.fossify.filemanager.action.EXTRACT"
        private const val ACTION_CANCEL = "org.fossify.filemanager.action.CANCEL"
        const val ACTION_OPERATION_FINISHED = "org.fossify.filemanager.action.OPERATION_FINISHED"
        private const val EXTRA_SOURCES = "sources"
        private const val EXTRA_DESTINATION = "destination"
        private const val EXTRA_PASSWORD = "password"
        private const val EXTRA_ENTRY_NAME = "entry_name"
        private const val NOTIFICATION_ID = 4210
        private const val CHANNEL_ID = "file_operations"
        private const val BUFFER_SIZE = 131072
        private const val UPDATE_INTERVAL_MS = 500L

        fun startCopy(context: Context, sources: ArrayList<String>, destination: String, move: Boolean) {
            val intent = Intent(context, FileOperationService::class.java).apply {
                action = if (move) ACTION_MOVE else ACTION_COPY
                putStringArrayListExtra(EXTRA_SOURCES, sources)
                putExtra(EXTRA_DESTINATION, destination)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startCompress(context: Context, sources: ArrayList<String>, destination: String, password: String?) {
            val intent = Intent(context, FileOperationService::class.java).apply {
                action = ACTION_COMPRESS
                putStringArrayListExtra(EXTRA_SOURCES, sources)
                putExtra(EXTRA_DESTINATION, destination)
                putExtra(EXTRA_PASSWORD, password)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun startExtract(
            context: Context,
            archive: String,
            destination: String,
            password: String? = null,
            entryName: String? = null
        ) {
            val intent = Intent(context, FileOperationService::class.java).apply {
                action = ACTION_EXTRACT
                putStringArrayListExtra(EXTRA_SOURCES, arrayListOf(archive))
                putExtra(EXTRA_DESTINATION, destination)
                putExtra(EXTRA_PASSWORD, password)
                putExtra(EXTRA_ENTRY_NAME, entryName)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }

    @Volatile
    private var cancelled = false
    @Volatile
    private var latestStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var worker: Thread? = null
    private var bytesDone = 0L
    private var totalBytes = 0L
    private var startedAt = 0L
    private var lastUpdateAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val command = intent ?: run {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (command.action == ACTION_CANCEL) {
            cancelled = true
            worker?.interrupt()
            if (worker?.isAlive != true) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (worker?.isAlive == true) {
            Toast.makeText(this, getString(R.string.file_operation_already_running), Toast.LENGTH_LONG).show()
            return START_NOT_STICKY
        }

        val sources = command.getStringArrayListExtra(EXTRA_SOURCES)
        val destination = command.getStringExtra(EXTRA_DESTINATION)
        val password = command.getStringExtra(EXTRA_PASSWORD)
        val entryName = command.getStringExtra(EXTRA_ENTRY_NAME)
        if (sources.isNullOrEmpty() || destination.isNullOrBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        cancelled = false
        ensureNotificationChannel()
        val operationTitle = when (command.action) {
            ACTION_COMPRESS -> getString(R.string.compressing)
            ACTION_EXTRACT -> getString(R.string.decompressing)
            else -> getString(R.string.copying)
        }
        startForeground(NOTIFICATION_ID, buildNotification(operationTitle, 0, ""))
        worker = Thread {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            try {
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "$packageName:file-operation"
                ).apply { acquire() }
                val sourceFiles = sources.map(::File)
                startedAt = System.currentTimeMillis()
                lastUpdateAt = 0L
                when (command.action) {
                    ACTION_COPY, ACTION_MOVE -> {
                        val destinationDir = ensureDirectory(destination)
                        totalBytes = sourceFiles.sumOf(::treeSize)
                        if (command.action == ACTION_COPY) checkFreeSpace(destinationDir, totalBytes)
                        sourceFiles.forEach { source ->
                            checkCancelled()
                            val target = File(destinationDir, source.name)
                            if (
                                source.isDirectory &&
                                destinationDir.canonicalPath.startsWith(source.canonicalPath + File.separator)
                            ) {
                                error("Cannot copy a directory into itself")
                            }
                            if (target.exists()) {
                                error("Destination already exists: ${target.name}")
                            }
                            if (
                                command.action == ACTION_MOVE &&
                                !target.canonicalPath.startsWith(source.canonicalPath + File.separator) &&
                                source.renameTo(target)
                            ) {
                                bytesDone += treeSize(target)
                                updateProgress(source.name)
                            } else {
                                if (command.action == ACTION_MOVE) checkFreeSpace(destinationDir, treeSize(source))
                                try {
                                    copyRecursively(source, target)
                                } catch (exception: Exception) {
                                    removePartial(target, exception)
                                    throw exception
                                }
                                if (command.action == ACTION_MOVE) deleteRecursively(source)
                            }
                        }
                    }

                    ACTION_COMPRESS -> compress(sourceFiles, File(destination), password)
                    ACTION_EXTRACT -> extract(sourceFiles.single(), File(destination), password, entryName)
                    else -> error("Unsupported operation")
                }
                showFinishedNotification(getString(R.string.file_operation_complete))
            } catch (exception: ZipException) {
                if (exception.type == ZipException.Type.WRONG_PASSWORD) {
                    showFinishedNotification(getString(R.string.invalid_password))
                } else {
                    showFinishedNotification(getString(
                        R.string.file_operation_failed,
                        failureMessage(exception)
                    ))
                }
            } catch (_: InterruptedException) {
                showFinishedNotification(getString(R.string.file_operation_cancelled))
            } catch (exception: Exception) {
                showFinishedNotification(getString(R.string.file_operation_failed, failureMessage(exception)))
            } finally {
                wakeLock?.let { if (it.isHeld) it.release() }
                wakeLock = null
                sendBroadcast(Intent(ACTION_OPERATION_FINISHED).setPackage(packageName))
                stopSelf(latestStartId)
            }
        }.apply { name = "FileOperationWorker"; start() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelled = true
        worker?.interrupt()
        super.onDestroy()
    }

    private fun compress(sources: List<File>, destination: File, password: String?) {
        val targetParent = destination.parentFile ?: error("Invalid archive destination")
        if (!targetParent.isDirectory && !targetParent.mkdirs()) error("Unable to create destination directory")
        if (destination.exists()) error("Destination already exists: ${destination.name}")
        val partialFile = File(destination.parentFile, "${destination.name}.part")
        if (partialFile.exists()) error("Temporary destination already exists: ${partialFile.name}")
        totalBytes = sources.sumOf(::treeSize)
        checkFreeSpace(targetParent, totalBytes)
        try {
            val output = FileOutputStream(partialFile)
            val zipOutputStream = if (password.isNullOrEmpty()) {
                ZipOutputStream(BufferedOutputStream(output, BUFFER_SIZE))
            } else {
                ZipOutputStream(BufferedOutputStream(output, BUFFER_SIZE), password.toCharArray())
            }
            zipOutputStream.use { zip ->
                sources.forEach { source -> addToArchive(source, source.parentFile ?: source, zip, password) }
            }
            checkCancelled()
            if (!partialFile.renameTo(destination)) error("Unable to finalize archive")
        } catch (exception: Exception) {
            removePartial(partialFile, exception)
            throw exception
        }
    }

    private fun addToArchive(source: File, base: File, zip: ZipOutputStream, password: String?) {
        checkCancelled()
        val entryName = source.relativeTo(base).invariantSeparatorsPath
        if (source.isDirectory) {
            val directoryParams = zipParameters("$entryName/", source.lastModified(), password)
            zip.putNextEntry(directoryParams)
            zip.closeEntry()
            val children = source.listFiles() ?: error("Unable to read directory: ${source.path}")
            children.forEach { addToArchive(it, base, zip, password) }
            return
        }

        zip.putNextEntry(zipParameters(entryName, source.lastModified(), password))
        BufferedInputStream(FileInputStream(source), BUFFER_SIZE).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                checkCancelled()
                val count = input.read(buffer)
                if (count < 0) break
                zip.write(buffer, 0, count)
                bytesDone += count
                updateProgress(source.name)
            }
        }
        zip.closeEntry()
    }

    private fun zipParameters(name: String, modified: Long, password: String?) = ZipParameters().apply {
        fileNameInZip = name
        lastModifiedFileTime = modified
        if (!password.isNullOrEmpty()) {
            isEncryptFiles = true
            encryptionMethod = EncryptionMethod.AES
        }
    }

    private fun extract(archive: File, destination: File, password: String?, entryName: String?) {
        val zipFile = if (password.isNullOrEmpty()) ZipFile(archive) else ZipFile(archive, password.toCharArray())
        val root = File(destination, archive.name.substringBeforeLast('.', archive.name))
        if (root.exists()) error("Destination already exists: ${root.name}")
        val rootPath = root.canonicalPath + File.separator
        val entries = zipFile.fileHeaders.filter { entryName == null || it.fileName == entryName }
        if (entries.isEmpty()) error("Archive entry was not found")
        val outputs = entries.map { header ->
            val output = File(root, header.fileName)
            if (!output.canonicalPath.startsWith(rootPath)) error("Archive contains an invalid entry path")
            output to header
        }
        outputs.filterNot { it.second.isDirectory }.forEach { (output, _) ->
            if (output.exists()) error("Destination already exists: ${output.name}")
        }
        totalBytes = outputs.filterNot { it.second.isDirectory }.sumOf { it.second.uncompressedSize.coerceAtLeast(0L) }
        ensureDirectory(destination.absolutePath)
        checkFreeSpace(destination, totalBytes)
        if (root.exists()) error("Destination already exists: ${root.name}")
        try {
            outputs.forEach { (output, header) ->
                checkCancelled()
                if (header.isDirectory) {
                    if (!output.isDirectory && !output.mkdirs()) error("Unable to create extraction directory")
                } else {
                    val parent = output.parentFile ?: error("Invalid archive entry")
                    if (!parent.isDirectory && !parent.mkdirs()) error("Unable to create extraction directory")
                    val partial = File(output.parentFile, "${output.name}.part")
                    if (partial.exists()) error("Temporary destination already exists: ${partial.name}")
                    try {
                        zipFile.getInputStream(header).use { input ->
                            BufferedOutputStream(FileOutputStream(partial), BUFFER_SIZE).use { stream ->
                                val buffer = ByteArray(BUFFER_SIZE)
                                while (true) {
                                    checkCancelled()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    stream.write(buffer, 0, count)
                                    bytesDone += count
                                    updateProgress(output.name)
                                }
                            }
                        }
                        if (!partial.renameTo(output)) error("Unable to finalize extracted file")
                    } catch (exception: Exception) {
                        removePartial(partial, exception)
                        throw exception
                    }
                }
            }
        } catch (exception: Exception) {
            removePartial(root, exception)
            throw exception
        }
    }

    private fun copyRecursively(source: File, target: File) {
        checkCancelled()
        if (source.isDirectory) {
            if (!target.mkdirs()) {
                error("Destination already exists or could not be created: ${target.name}")
            }
            val children = source.listFiles() ?: error("Unable to read directory: ${source.path}")
            children.forEach { child -> copyRecursively(child, File(target, child.name)) }
            target.setLastModified(source.lastModified())
        } else {
            if (target.exists()) error("Destination already exists: ${target.name}")
            val parent = target.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                error("Unable to create destination directory")
            }
            try {
                BufferedInputStream(FileInputStream(source), BUFFER_SIZE).use { input ->
                    BufferedOutputStream(FileOutputStream(target), BUFFER_SIZE).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            checkCancelled()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            bytesDone += count
                            updateProgress(source.name)
                        }
                    }
                }
                target.setLastModified(source.lastModified())
            } catch (exception: Exception) {
                removePartial(target, exception)
                throw exception
            }
        }
    }

    private fun updateProgress(name: String) {
        val now = System.currentTimeMillis()
        if (now - lastUpdateAt < UPDATE_INTERVAL_MS) return
        lastUpdateAt = now
        val percent = if (totalBytes == 0L) 100 else ((bytesDone * 100) / totalBytes).toInt().coerceIn(0, 100)
        val elapsedSeconds = max(1L, (now - startedAt) / 1000)
        val speed = bytesDone / elapsedSeconds
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildNotification(name, percent, "${formatBytes(speed)}/s")
        )
    }

    private fun buildNotification(title: String, percent: Int, details: String): Notification {
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FileOperationService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(if (details.isEmpty()) "$percent%" else "$percent% · $details")
            .setProgress(100, percent, false)
            .setOngoing(percent < 100)
            .apply {
                if (percent < 100) {
                    addAction(0, getString(R.string.cancel), cancelIntent)
                }
            }
            .build()
    }

    private fun showFinishedNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildNotification(message, 100, "")
        )
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, getString(R.string.file_operations), NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun treeSize(file: File): Long {
        if (!file.exists()) error("Source no longer exists: ${file.path}")
        return if (file.isDirectory) {
            val children = file.listFiles() ?: error("Unable to read directory: ${file.path}")
            children.sumOf(::treeSize)
        } else {
            file.length()
        }
    }

    private fun ensureDirectory(path: String): File {
        val directory = File(path)
        if (!directory.isDirectory && !directory.mkdirs()) error("Unable to create destination directory")
        return directory
    }

    private fun checkFreeSpace(directory: File, requiredBytes: Long) {
        if (StatFs(directory.absolutePath).availableBytes < requiredBytes) {
            error(getString(R.string.insufficient_storage))
        }
    }

    private fun deleteRecursively(file: File) {
        if (file.isDirectory) file.listFiles()?.forEach(::deleteRecursively)
        if (!file.delete()) error("Unable to remove source: ${file.name}")
    }

    private fun removePartial(file: File, originalException: Exception) {
        try {
            if (file.exists() && !file.deleteRecursively()) {
                throw IOException("Unable to remove partial output: ${file.path}")
            }
        } catch (cleanupException: Exception) {
            originalException.addSuppressed(cleanupException)
        }
    }

    private fun failureMessage(exception: Exception): String {
        val mainMessage = exception.localizedMessage ?: exception.javaClass.simpleName
        val cleanupMessage = exception.suppressed.firstOrNull()?.localizedMessage
        return if (cleanupMessage.isNullOrBlank()) mainMessage else "$mainMessage ($cleanupMessage)"
    }

    private fun checkCancelled() {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun formatBytes(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var amount = bytes.toDouble()
        var unit = 0
        while (amount >= 1024 && unit < units.lastIndex) {
            amount /= 1024
            unit++
        }
        return String.format(Locale.ROOT, "%.1f %s", amount, units[unit])
    }
}
