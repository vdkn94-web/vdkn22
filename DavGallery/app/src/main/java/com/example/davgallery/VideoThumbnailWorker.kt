package com.example.davgallery

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.davgallery.data.DavServer

class VideoThumbnailWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        // Фоновая генерация превью отключена: обложки загружаются по требованию из папки _thumbs на сервере
        return Result.success()
    }

    companion object {
        @Suppress("UNUSED_PARAMETER")
        fun enqueue(context: Context, server: DavServer) {
            // Заглушка: фоновая очередь отключена
        }
    }
}