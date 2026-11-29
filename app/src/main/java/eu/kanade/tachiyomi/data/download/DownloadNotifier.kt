package eu.kanade.tachiyomi.data.download

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.library.LibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.util.chapter.ChapterUtil.Companion.preferredChapterName
import eu.kanade.tachiyomi.util.lang.chop
import eu.kanade.tachiyomi.util.system.localeContext
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notificationManager
import uy.kohesive.injekt.injectLazy
import yokai.i18n.MR
import yokai.util.lang.getString
import java.util.regex.*
import android.R as AR

/**
 * DownloadNotifier is used to show notifications when downloading one or multiple chapters.
 *
 * @param context context of application
 */
internal class DownloadNotifier(private val context: Context) {

    private val preferences: PreferencesHelper by injectLazy()

    /**
     * Notification builder.
     */
    private val notification by lazy {
        NotificationCompat.Builder(context, Notifications.CHANNEL_DOWNLOADER)
            .setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
    }

    /**
     * Status of download. Used for correct notification icon.
     */
    private var isDownloading = false

    private var lastProgressUpdate = 0L

    /**
     * Updated when error is thrown
     */
    var errorThrown = false

    /**
     * Shows a notification from this builder.
     *
     * @param id the id of the notification.
     */
    private fun NotificationCompat.Builder.show(id: Int = Notifications.ID_DOWNLOAD_CHAPTER) {
        if (!context.hasNotificationPermission()) return
        context.notificationManager.notify(id, build())
    }

    /**
     * Dismiss the downloader's notification. Downloader error notifications use a different id, so
     * those can only be dismissed by the user.
     */
    fun dismiss() {
        lastProgressUpdate = 0L
        context.notificationManager.cancel(Notifications.ID_DOWNLOAD_CHAPTER)
        context.notificationManager.cancel(Notifications.ID_DOWNLOAD_PAUSED)
        context.notificationManager.cancel(Notifications.ID_DOWNLOAD_SUMMARY)
    }

    /**
     * Dismiss only the paused notification.
     */
    fun dismissPaused() {
        context.notificationManager.cancel(Notifications.ID_DOWNLOAD_PAUSED)
    }

    @Synchronized
    fun setPlaceholder(download: Download?): NotificationCompat.Builder {
        val context = context.localeContext
        with(notification) {
            // Check if first call.
            if (!isDownloading) {
                // Android's own animated download icon (a bouncing arrow), same as Mihon/Yokai
                // use here specifically - unlike the branded icon used everywhere else, this one
                // only exists as the system drawable; a custom vector can't reproduce it.
                setSmallIcon(AR.drawable.stat_sys_download)
                setAutoCancel(false)
                clearActions()
                setOngoing(true)
                // Open download manager when clicked
                setContentIntent(NotificationHandler.openDownloadManagerPendingActivity(context))
                color = ContextCompat.getColor(context, R.color.secondaryTachiyomi)
                isDownloading = true
                // Pause action
                addAction(
                    R.drawable.ic_pause_24dp,
                    context.getString(MR.strings.pause),
                    NotificationReceiver.pauseDownloadsPendingBroadcast(context),
                )
            }

            if (download != null && !preferences.hideNotificationContent().get()) {
                val title = download.manga.title.chop(15)
                val quotedTitle = Pattern.quote(title)
                val name = download.chapter.preferredChapterName(context, download.manga, preferences)
                val chapter = name.replaceFirst(
                    "$quotedTitle[\\s]*[-]*[\\s]*"
                        .toRegex(RegexOption.IGNORE_CASE),
                    "",
                )
                setContentTitle("$title - $chapter".chop(30))
                setContentText(context.getString(MR.strings.downloading))
            } else {
                setContentTitle(context.getString(MR.strings.downloading))
                setContentText(null)
            }
            setProgress(0, 0, true)
            setStyle(null)
            setCategory(null)
            setGroup(Notifications.GROUP_DOWNLOADS)
        }
        return notification
    }

    /**
     * Called when download progress changes.
     *
     * @param download download object containing download information.
     */
    @Synchronized
    fun onProgressChange(download: Download) {
        val totalPages = download.pages?.size ?: return
        val downloadedImages = download.downloadedImages
        val now = SystemClock.elapsedRealtime()
        val isFirstCall = !isDownloading
        if (!isFirstCall && downloadedImages < totalPages && now - lastProgressUpdate < PROGRESS_UPDATE_INTERVAL_MS) {
            return
        }
        lastProgressUpdate = now

        // Create notification
        with(notification) {
            // Check if first call.
            if (isFirstCall) {
                setSmallIcon(AR.drawable.stat_sys_download)
                setAutoCancel(false)
                clearActions()
                setOngoing(true)
                // Open download manager when clicked
                color = ContextCompat.getColor(context, R.color.secondaryTachiyomi)
                setContentIntent(NotificationHandler.openDownloadManagerPendingActivity(context))
                isDownloading = true
                // Pause action
                addAction(
                    R.drawable.ic_pause_24dp,
                    context.getString(MR.strings.pause),
                    NotificationReceiver.pauseDownloadsPendingBroadcast(context),
                )
            }

            val downloadingProgressText =
                context.localeContext.getString(MR.strings.downloading_progress)
                    .format(downloadedImages, totalPages)

            if (preferences.hideNotificationContent().get()) {
                setContentTitle(downloadingProgressText)
            } else {
                val title = download.manga.title.chop(15)
                val quotedTitle = Pattern.quote(title)
                val name = download.chapter.preferredChapterName(context, download.manga, preferences)
                val chapter = name.replaceFirst(
                    "$quotedTitle[\\s]*[-]*[\\s]*".toRegex(RegexOption.IGNORE_CASE),
                    "",
                )
                setContentTitle("$title - $chapter".chop(30))
                setContentText(downloadingProgressText)
            }
            setStyle(null)
            setCategory(null)
            setProgress(totalPages, downloadedImages, false)
            setGroup(Notifications.GROUP_DOWNLOADS)

            // Displays the progress bar on notification
            show()
        }
        if (isFirstCall) {
            showGroupSummary()
        }
    }

    /**
     * Show notification when download is paused.
     */
    @Synchronized
    fun onDownloadPaused() {
        val context = context.localeContext
        with(notification) {
            setContentTitle(context.getString(MR.strings.paused))
            setContentText(context.getString(MR.strings.download_paused))
            setSmallIcon(R.drawable.ic_pause_24dp)
            setStyle(null)
            setCategory(null)
            setAutoCancel(false)
            setOngoing(false)
            setProgress(0, 0, false)
            color = ContextCompat.getColor(context, R.color.secondaryTachiyomi)
            clearActions()
            // Open download manager when clicked
            setContentIntent(NotificationHandler.openDownloadManagerPendingActivity(context))
            // Resume action
            addAction(
                R.drawable.ic_play_arrow_24dp,
                context.getString(MR.strings.resume),
                NotificationReceiver.resumeDownloadsPendingBroadcast(context),
            )
            // Clear action
            addAction(
                R.drawable.ic_close_24dp,
                context.getString(MR.strings.cancel_all),
                NotificationReceiver.clearDownloadsPendingBroadcast(context),
            )
            setGroup(Notifications.GROUP_DOWNLOADS)
            show(Notifications.ID_DOWNLOAD_PAUSED)
        }
        showGroupSummary()

        // Reset initial values
        isDownloading = false
        lastProgressUpdate = 0L
    }

    /**
     * Called when the downloader receives a warning.
     *
     * @param reason the text to show.
     */
    @Synchronized
    fun onWarning(reason: String) {
        val context = context.localeContext
        with(notification) {
            setContentTitle(context.getString(MR.strings.downloads))
            setContentText(reason)
            color = ContextCompat.getColor(context, R.color.secondaryTachiyomi)
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            setStyle(null)
            setCategory(null)
            setOngoing(false)
            setAutoCancel(true)
            clearActions()
            setContentIntent(NotificationHandler.openDownloadManagerPendingActivity(context))
            setProgress(0, 0, false)
            setGroup(Notifications.GROUP_DOWNLOADS)

            show(Notifications.ID_DOWNLOAD_CHAPTER_ERROR)
        }
        showGroupSummary()

        // Reset download information
        isDownloading = false
        lastProgressUpdate = 0L
    }

    /**
     * Called when the downloader has too many downloads from one source.
     */
    fun massDownloadWarning() {
        val context = context.localeContext
        val notification = context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER) {
            setContentTitle(context.getString(MR.strings.warning))
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(context.getString(MR.strings.download_queue_size_warning)),
            )
            setContentIntent(
                NotificationHandler.openUrl(
                    context,
                    LibraryUpdateNotifier.HELP_WARNING_URL,
                ),
            )
            setTimeoutAfter(30000)
            setGroup(Notifications.GROUP_DOWNLOADS)
        }
            .build()

        if (!context.hasNotificationPermission()) return
        context.notificationManager.notify(
            Notifications.ID_DOWNLOAD_SIZE_WARNING,
            notification,
        )
        showGroupSummary()
    }

    private fun Context.hasNotificationPermission(): Boolean {
        return ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun showGroupSummary() {
        if (!context.hasNotificationPermission()) return
        val summary = context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER) {
            setSmallIcon(R.drawable.ic_rokku)
            setGroup(Notifications.GROUP_DOWNLOADS)
            setGroupSummary(true)
            setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
        }.build()
        context.notificationManager.notify(Notifications.ID_DOWNLOAD_SUMMARY, summary)
    }

    /**
     * Called when the downloader receives an error. It's shown as a separate notification to avoid
     * being overwritten.
     *
     * @param error string containing error information.
     * @param chapter string containing chapter title.
     */
    @Synchronized
    fun onError(
        error: String? = null,
        chapter: String? = null,
        mangaTitle: String? = null,
        customIntent: Intent? = null,
    ) {
        // Create notification
        val context = context.localeContext
        with(notification) {
            setContentTitle(
                mangaTitle?.plus(": $chapter") ?: context.getString(MR.strings.download_error),
            )
            setContentText(error ?: context.getString(MR.strings.could_not_download_unexpected_error))
            setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    error ?: context.getString(MR.strings.could_not_download_unexpected_error),
                ),
            )
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            setCategory(NotificationCompat.CATEGORY_ERROR)
            setOngoing(false)
            clearActions()
            setAutoCancel(true)
            if (customIntent != null) {
                setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        0,
                        customIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            } else {
                setContentIntent(NotificationHandler.openDownloadManagerPendingActivity(context))
            }
            color = ContextCompat.getColor(context, R.color.secondaryTachiyomi)
            setProgress(0, 0, false)

            show(Notifications.ID_DOWNLOAD_CHAPTER_ERROR)
        }

        // Reset download information
        errorThrown = true
        isDownloading = false
        lastProgressUpdate = 0L
    }

    companion object {
        private const val PROGRESS_UPDATE_INTERVAL_MS = 250L
    }
}
