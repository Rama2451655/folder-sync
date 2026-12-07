package com.triovision.foldersync.worker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.triovision.foldersync.R
import com.triovision.foldersync.auth.OneDriveOAuthManager
import com.triovision.foldersync.data.SyncStore
import com.triovision.foldersync.media.AlbumScanner
import com.triovision.foldersync.network.DirectOneDriveUploader
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DirectSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val store = SyncStore(applicationContext)
        val forceManual = inputData.getStringArray(KEY_MANUAL_TREE_URIS)
            ?.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
            .orEmpty()
        val isManual = forceManual.isNotEmpty()
        val forceAlbumSync = inputData.getBoolean(KEY_FORCE_ALBUM_SYNC, false)

        if (!isManual && !forceAlbumSync && !store.autoSyncEnabled) {
            return Result.success()
        }

        val oauth = OneDriveOAuthManager(applicationContext)
        val token = oauth.getValidAccessToken()
        if (token.isNullOrBlank()) {
            store.lastStatusSummary = "Sign in to Microsoft OneDrive first to upload directly."
            return Result.failure()
        }

        val scanner = AlbumScanner(applicationContext)
        val uploader = DirectOneDriveUploader(applicationContext)
        val destinationRoot = store.getNormalizedOneDrivePath()

        val itemsToUpload = if (isManual) {
            scanner.scanMultiplePickedFolders(forceManual)
        } else {
            scanner.scanAlbumFolders(store.includeVideos)
                .filterNot { store.isSynced(it.uniqueKey) }
        }

        if (itemsToUpload.isEmpty()) {
            val time = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            store.lastStatusSummary = "Up to date ($time) → /$destinationRoot"
            return Result.success()
        }

        val uploadedCounter = AtomicInteger(0)
        val syncedKeys = Collections.synchronizedList(mutableListOf<String>())
        val errors = Collections.synchronizedList(mutableListOf<String>())
        val concurrencyLimit = Semaphore(4)

        showProgressNotification(
            "Triovision folder sync",
            "Uploading ${itemsToUpload.size} file(s) directly to /$destinationRoot..."
        )

        coroutineScope {
            itemsToUpload.map { item ->
                async {
                    concurrencyLimit.withPermit {
                        val res = uploader.uploadFile(
                            accessToken = token,
                            targetRootPath = destinationRoot,
                            exactFolderName = item.albumFolderName,
                            fileName = item.fileName,
                            fileUri = item.uri,
                            mimeType = item.mimeType,
                            sizeBytes = item.sizeBytes
                        )
                        if (res.isSuccess) {
                            uploadedCounter.incrementAndGet()
                            syncedKeys.add(item.uniqueKey)
                        } else {
                            res.exceptionOrNull()?.message?.let { errors.add(it) }
                        }
                    }
                }
            }.awaitAll()
        }

        if (syncedKeys.isNotEmpty()) {
            store.markAllSynced(syncedKeys.toList())
        }

        val uploaded = uploadedCounter.get()
        val time = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date())
        val summary = when {
            uploaded == 0 && errors.isNotEmpty() -> "Upload failed: ${errors.first()}"
            isManual -> "Uploaded $uploaded/${itemsToUpload.size} file(s) from ${forceManual.size} folder(s) → /$destinationRoot • $time"
            else -> "Synced $uploaded new file(s) → /$destinationRoot • $time"
        }

        store.lastStatusSummary = summary
        showProgressNotification("Triovision folder sync", summary)
        return Result.success()
    }

    private fun showProgressNotification(title: String, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Triovision Folder Sync",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .build()

        manager.notify(2002, notification)
    }

    companion object {
        private const val CHANNEL_ID = "triovision_folder_sync_channel"
        private const val PERIODIC_WORK_NAME = "triovision_periodic_sync"
        private const val ALBUM_NOW_WORK_NAME = "triovision_album_now_sync"
        private const val MANUAL_WORK_NAME = "triovision_manual_upload"

        const val KEY_MANUAL_TREE_URIS = "manual_tree_uris"
        const val KEY_FORCE_ALBUM_SYNC = "force_album_sync"

        fun schedulePeriodic(context: Context) {
            val store = SyncStore(context)
            if (!store.autoSyncEnabled) {
                cancelPeriodic(context)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<DirectSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }

        fun cancelPeriodic(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(ALBUM_NOW_WORK_NAME)
        }

        fun syncAlbumsNow(context: Context, force: Boolean = true) {
            val req = OneTimeWorkRequestBuilder<DirectSyncWorker>()
                .setInputData(workDataOf(KEY_FORCE_ALBUM_SYNC to force))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                ALBUM_NOW_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }

        fun uploadSelectedFoldersNow(context: Context, treeUris: List<Uri>) {
            if (treeUris.isEmpty()) return
            val arr = treeUris.map { it.toString() }.toTypedArray()
            val req = OneTimeWorkRequestBuilder<DirectSyncWorker>()
                .setInputData(workDataOf(KEY_MANUAL_TREE_URIS to arr))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                MANUAL_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}
