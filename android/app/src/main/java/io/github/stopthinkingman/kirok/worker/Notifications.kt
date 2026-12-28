package io.github.stopthinkingman.kirok.worker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.stopthinkingman.kirok.MainActivity
import io.github.stopthinkingman.kirok.R
import io.github.stopthinkingman.kirok.data.model.SummaryResult

object Notifications {
    const val CH_PROGRESS = "progress"
    const val CH_DONE = "done"
    const val CH_ACTION = "action"
    const val EXTRA_RECORDING_ID = "recording_id"
    const val PROGRESS_ID = 1001
    const val SEPARATE_ID = 1002

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CH_PROGRESS, "처리 진행", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "업로드·전사가 진행되는 동안만 표시되는 무음 알림"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
                NotificationChannel(CH_DONE, "정리 완료", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "전사·요약 완료 알림"
                },
                NotificationChannel(CH_ACTION, "조치 필요", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "API 키 오류, 예산 초과, PC 로그인 만료 등 사용자가 확인해야 하는 문제"
                },
            ),
        )
    }

    fun detailIntent(context: Context, recordingId: Long): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_RECORDING_ID, recordingId)
        }
        return PendingIntent.getActivity(
            context, recordingId.toInt(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** What a foreground service does: works on audio here ([media], from Android 15) or moves data. */
    fun serviceType(media: Boolean, data: Boolean): Int =
        if (!media || android.os.Build.VERSION.SDK_INT < 35) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        else android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING or
            (if (data) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)

    fun progress(context: Context, title: String, text: String): android.app.Notification =
        NotificationCompat.Builder(context, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(0, 0, true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    /** "제목 / 요약 첫 줄 / 할 일 N개" */
    fun summaryDone(context: Context, recordingId: Long, s: SummaryResult) {
        val todo = if (s.todoCount > 0) " · 할 일 ${s.todoCount}개" else ""
        post(
            context, recordingId.toInt() + 10_000,
            NotificationCompat.Builder(context, CH_DONE)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(s.title)
                .setContentText(s.firstLine + todo)
                .setStyle(NotificationCompat.BigTextStyle().bigText(s.firstLine + todo))
                .setAutoCancel(true)
                .setContentIntent(detailIntent(context, recordingId))
                .build(),
        )
    }

    fun transcribedWaitingSummary(context: Context, recordingId: Long, name: String, reason: String) = post(
        context, recordingId.toInt() + 10_000,
        NotificationCompat.Builder(context, CH_DONE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("전사 완료 · $name")
            .setContentText(reason)
            .setAutoCancel(true)
            .setContentIntent(detailIntent(context, recordingId))
            .build(),
    )

    fun speakersFound(context: Context, recordingId: Long, name: String, speakers: Int) = post(
        context, recordingId.toInt() + 40_000,
        NotificationCompat.Builder(context, CH_DONE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(speakersFoundText(name, speakers))
            .setAutoCancel(true)
            .setContentIntent(detailIntent(context, recordingId))
            .build(),
    )

    fun speakersFoundText(name: String, speakers: Int) = "$name 화자 ${speakers}명을 구분했습니다"

    /** [again]: with a button that sends it again without opening the app. */
    internal fun needsAction(context: Context, recordingId: Long, title: String, reason: String, again: UserRetry.Offer? = null) = post(
        context, recordingId.toInt() + 20_000,
        NotificationCompat.Builder(context, CH_ACTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOfNotNull(reason, again?.cost).joinToString("\n")))
            .setAutoCancel(true)
            .setContentIntent(detailIntent(context, recordingId))
            .apply { if (again != null) addAction(0, "다시 보내기", resendIntent(context, again.id)) }
            .build(),
    )

    private fun resendIntent(context: Context, recordingId: Long): PendingIntent = PendingIntent.getBroadcast(
        context, recordingId.toInt(),
        Intent(context, ResendReceiver::class.java).setAction(ResendReceiver.ACTION).putExtra(EXTRA_RECORDING_ID, recordingId),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** It is being tried again. */
    fun cancelAction(context: Context, recordingId: Long) = NotificationManagerCompat.from(context).cancel(recordingId.toInt() + 20_000)

    /** I5 banner counterpart: a bulk arrival was held for confirmation instead of being auto-billed. */
    fun bulkHeld(context: Context, count: Int, totalMs: Long) = post(
        context, 30_001,
        NotificationCompat.Builder(context, CH_ACTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("새 녹음 ${count}개가 한꺼번에 감지됐어요")
            .setContentText("총 ${totalMs / 60_000}분 · 앱에서 확인 후 처리합니다")
            .setAutoCancel(true)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    context, 30_001,
                    context.packageManager.getLaunchIntentForPackage(context.packageName),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build(),
    )

    /** §6.1: shown once when the PC backup has not succeeded for 7 days. */
    fun backupStale(context: Context, days: Long) = post(
        context, 30_002,
        NotificationCompat.Builder(context, CH_ACTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("PC 백업이 ${days}일째 되지 않았어요")
            .setContentText("PC 브리지 연결과 백업 설정을 확인해 주세요")
            .setAutoCancel(true)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    context, 30_002,
                    context.packageManager.getLaunchIntentForPackage(context.packageName),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build(),
    )

    /** Google Drive: the worker could not get a token without a screen (§3.1). */
    fun gdriveReconnect(context: Context) = post(
        context, 30_003,
        NotificationCompat.Builder(context, CH_ACTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Google Drive 연결이 필요합니다")
            .setContentText("설정 > 백업에서 Google Drive를 다시 연결해 주세요")
            .setAutoCancel(true)
            .setContentIntent(launchIntent(context, 30_003))
            .build(),
    )

    /** Google Drive storage is full (403 storageQuotaExceeded): shown at once, once per episode. */
    fun gdriveQuotaFull(context: Context) = post(
        context, 30_004,
        NotificationCompat.Builder(context, CH_ACTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Google Drive 저장 공간이 부족합니다")
            .setContentText("Drive 용량을 비우거나 원본 오디오 백업을 끄면 기록 백업을 계속합니다")
            .setAutoCancel(true)
            .setContentIntent(launchIntent(context, 30_004))
            .build(),
    )

    /** Google Drive backup has not succeeded for 7 days. */
    fun gdriveStale(context: Context, days: Long) = post(
        context, 30_005,
        NotificationCompat.Builder(context, CH_ACTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Google Drive 백업이 ${days}일째 되지 않았어요")
            .setContentText("Google Drive 연결과 백업 설정을 확인해 주세요")
            .setAutoCancel(true)
            .setContentIntent(launchIntent(context, 30_005))
            .build(),
    )

    private fun launchIntent(context: Context, id: Int): android.app.PendingIntent =
        android.app.PendingIntent.getActivity(
            context, id,
            context.packageManager.getLaunchIntentForPackage(context.packageName),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Removes every notification of a recording (it was deleted). */
    fun cancelFor(context: Context, recordingId: Long) {
        val nm = NotificationManagerCompat.from(context)
        nm.cancel(recordingId.toInt() + 10_000)
        nm.cancel(recordingId.toInt() + 20_000)
        nm.cancel(recordingId.toInt() + 40_000)
    }

    private fun post(context: Context, id: Int, n: android.app.Notification) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        NotificationManagerCompat.from(context).notify(id, n)
    }
}
