
package com.example.davgallery

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

@UnstableApi
class PlaybackService : MediaSessionService() {

    companion object {
        const val EXTRA_AUTHORIZATION = "extra_authorization"
    }

    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        val authorization = intent?.getStringExtra(EXTRA_AUTHORIZATION)

        if (mediaSession == null) {

            val httpDataSourceFactory = DefaultHttpDataSource.Factory()

            if (!authorization.isNullOrBlank()) {
                httpDataSourceFactory.setDefaultRequestProperties(
                    mapOf("Authorization" to authorization)
                )
            }

            val mediaSourceFactory =
                DefaultMediaSourceFactory(httpDataSourceFactory)

            val player = ExoPlayer.Builder(this)
                .setMediaSourceFactory(mediaSourceFactory)
                .build()

            val previousButton = CommandButton.Builder(
                CommandButton.ICON_PREVIOUS
            )
                .setPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS)
                .setDisplayName("Предыдущий трек")
                .build()

            val playPauseButton = CommandButton.Builder(
                CommandButton.ICON_PLAY
            )
                .setPlayerCommand(Player.COMMAND_PLAY_PAUSE)
                .setDisplayName("Воспроизведение")
                .build()

            val nextButton = CommandButton.Builder(
                CommandButton.ICON_NEXT
            )
                .setPlayerCommand(Player.COMMAND_SEEK_TO_NEXT)
                .setDisplayName("Следующий трек")
                .build()

            // Открываем DavGallery при нажатии на уведомление плеера
            val activityIntent = Intent(
                this,
                MainActivity::class.java
            )

            activityIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            activityIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)

            val sessionActivity = PendingIntent.getActivity(
                this,
                0,
                activityIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
            )

            mediaSession = MediaSession.Builder(this, player)
                .setSessionActivity(sessionActivity)
                .setMediaButtonPreferences(
                    listOf(
                        previousButton,
                        playPauseButton,
                        nextButton
                    )
                )
                .build()
        }

        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(
        controllerInfo: MediaSession.ControllerInfo
    ): MediaSession? {
        return mediaSession
    }

    override fun onDestroy() {
        mediaSession?.run {
            player.release()
            release()
        }

        mediaSession = null

        super.onDestroy()
    }
}
