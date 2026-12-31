package com.daig0rian.mirakurun.tvinput

import android.content.Context
import android.media.tv.TvInputManager
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * マルチ編成の開始/終了に合わせてサブチャンネルの登録状態を更新する。
 *
 * EPG 全体同期 (6 時間間隔) では遅すぎるため、WorkManager の最小間隔である
 * 15 分で軽量チェックを行う。集合が変わらない限り再登録はしない。
 */
class SubchannelVisibilityWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        if (!MirakurunPreferences.isHideInactiveSubchannels(applicationContext)) {
            return Result.success()
        }
        val manager = applicationContext.getSystemService(TvInputManager::class.java)
        val inputId = manager?.tvInputList
            ?.firstOrNull { it.serviceInfo.packageName == applicationContext.packageName }
            ?.id ?: return Result.retry()

        return try {
            val apiClient = MirakurunApiClient(MirakurunPreferences.getUrl(applicationContext))
            EpgSyncManager(applicationContext).syncSubchannelVisibility(inputId, apiClient)
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "サブチャンネル表示同期失敗: $e")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "SubchannelVisibilityWorker"
        private const val WORK_NAME = "subchannel_visibility_sync"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<SubchannelVisibilityWorker>(15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
    }
}
