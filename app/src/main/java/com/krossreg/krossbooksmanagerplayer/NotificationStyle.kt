package com.krossreg.krossbooksmanagerplayer

import android.graphics.Color
import android.widget.RemoteViews

/**
 * When music is playing, the [com.adaptr.android.playersdk.Adaptr] class
 * creates a persistent notification with playback control buttons in it
 * so that the user can always control music playback, even when a
 * different app is in the foreground. By creating an instance of this
 * class and passing it to [com.adaptr.android.playersdk.AudioBookPlayer]
 * the imagery and layout of those notifications can be customized.
 *
 *
 * When using the default music notification layouts, the background
 * color, play button image, pause button image, and skip button image
 * can be customized through this object
 *
 *
 * To customize the music notification layout, you need to create two
 * layouts: a small content view and a big content view. These must
 * be identified with the [setContentView] and
 * [setBigContentView] methods. Then you must provide
 * the view IDs of any buttons or text fields in those views that you want
 * wired up to the library: track name, artist name, release name,
 * play/pause button, skip button, thumbs up (like) button, thumbs
 * down (dislike) button, progress bar, and media image.
 *
 *
 * Note that the media artwork that appears in music notifications is
 * defined via a call to [com.adaptr.android.playersdk.AudioBookPlayer.artWork]
 * and not via this class.
 */

class NotificationStyle {

    private var smallIcon = android.R.drawable.ic_media_play
    private var pauseIcon = android.R.drawable.ic_media_pause
    private var playIcon = android.R.drawable.ic_media_play
    private var skipIcon = android.R.drawable.ic_media_next
    private var cancelIcon = android.R.drawable.ic_menu_close_clear_cancel

    /**
     * Return the resource id of the icon that represents the
     * thumbs up button in custom music notifications.
     *
     * Note that this icon doesn't appear in the default
     * notification layout - you must make use of
     * [setBigContentView] or
     * [setContentView] to create a
     * custom layout with a thumbs up button.
     *
     * @return resource id of thumbs up icon or -1 if none specified
     */

    var thumbsUpIcon = -1
        private set

    /**
     * Return the resource id of the icon that represents the
     * selected thumbs up button in custom music notifications.
     *
     * Note that this icon doesn't appear in the default
     * notification layout - you must make use of
     * [setBigContentView] or
     * [setContentView] to create a
     * custom layout with a thumbs up button.
     *
     * @return resource id of selected thumbs up icon or -1 if none specified
     */

    var thumbsUpSelectedIcon = -1
        private set
    /**
     * Return the resource id of the icon that represents the
     * thumbs down button in custom music notifications
     *
     * Note that this icon doesn't appear in the default
     * notification layout - you must make use of
     * [setBigContentView] or
     * [setContentView] to create a
     * custom layout with a thumbs down button.
     *
     * @return resource id of thumbs down icon or -1 if none specified
     */

    var thumbsDownIcon = -1
        private set
    /**
     * Return the resource id of the icon that represents the
     * selected thumbs down button in custom music notifications.
     *
     * Note that this icon doesn't appear in the default
     * notification layout - you must make use of
     * [setBigContentView] or
     * [setContentView] to create a
     * custom layout with a thumbs down button.
     *
     * @return resource id of selected thumbs down icon or -1 if none specified
     */

    var thumbsDownSelectedIcon = -1
        private set
    private var color = Color.BLACK

    private var bigContentViewPackageName: String? = null
    private var bigContentViewId = -1

    private var contentViewPackageName: String? = null
    private var contentViewId = -1

    private var dislikeButtonId = -1
    private var likeButtonId = -1
    private var playPauseButtonId = -1
    private var skipButtonId = -1
    private var mediaImageId = -1
    private var progressId = -1
    private var cancelButtonId = -1

    private var trackTextId = -1
    private var artistTextId = -1
    private var releaseTextId = -1


    /**
     * Retrieve a new [android.widget.RemoteViews] instance
     * constructed from the package name and resource ID provided
     * to [setBigContentView]
     *
     * @return new RemoteViews instance
     */

    val bigContentView: RemoteViews
        get() = RemoteViews(bigContentViewPackageName, bigContentViewId)

    /**
     * Retrieve a new [android.widget.RemoteViews] instance
     * constructed from the package name and resource is provided
     * to [setContentView]
     *
     * @return new RemoteViews instance
     */

    val contentView: RemoteViews
        get() = RemoteViews(contentViewPackageName, contentViewId)

    /**
     * Return the resource id of the small icon that has been
     * chosen for display in the notification area.
     *
     * @return resource id of small icon or -1 for none specified
     */

    fun getSmallIcon(): Int {
        return smallIcon
    }

    /**
     * This is used to specify the image that should be used to
     * represent music notifications for this app in the notification
     * area.
     *
     * @param smallIcon resource id of small icon
     * @return NotificationStyle so methods can be chained
     */

    fun setSmallIcon(smallIcon: Int): NotificationStyle {
        this.smallIcon = smallIcon
        return this
    }

    /**
     * Return the resource id of the icon that represents the
     * pause button in music notifications.
     *
     * @return resource id of pause icon or -1 for none specified
     */

    fun getPauseIcon(): Int {
        return pauseIcon
    }

    /**
     * Provide the resource id of the icon that represents the
     * pause button in music notifications.
     *
     * @param pauseIcon resource id of pause icon
     * @return NotificationStyle so methods can be chained
     */

    fun setPauseIcon(pauseIcon: Int): NotificationStyle {
        this.pauseIcon = pauseIcon
        return this
    }

    /**
     * Return the resource id of the icon that represents the
     * play button in music notifications
     *
     * @return resource id of play icon or -1 if none specified
     */

    fun getPlayIcon(): Int {
        return playIcon
    }

    /**
     * Provide the resource id of the icon that represents the
     * play button in music notifications.
     *
     * @param playIcon resource id of play icon
     * @return NotificationStyle so methods can be chained
     */

    fun setPlayIcon(playIcon: Int): NotificationStyle {
        this.playIcon = playIcon
        return this
    }

    /**
     * Return the resource id of the icon that represents the
     * skip button in music notifications
     *
     * @return resource id of skip icon or -1 if none specified
     */

    fun getSkipIcon(): Int {
        return skipIcon
    }

    /**
     * Provide the resource id of the icon that represents the
     * skip button in music notifications.
     *
     * @param skipIcon resource id of skip icon
     * @return NotificationStyle so methods can be chained
     */

    fun setSkipIcon(skipIcon: Int): NotificationStyle {
        this.skipIcon = skipIcon
        return this
    }

    /**
     * Return the resource id of the icon that represents the
     * cancel button in music notifications
     *
     * @return resource id of cancel icon or -1 if none specified
     */

    fun getCancelIcon(): Int {
        return cancelIcon
    }

    /**
     * Provide the resource id of the icon that represents the
     * cancel button in music notifications.
     *
     * @param cancelIcon resource id of cancel icon
     * @return NotificationStyle so methods can be chained
     */

    fun setCancelIcon(cancelIcon: Int): NotificationStyle {
        this.cancelIcon = cancelIcon

        return this
    }

    /**
     * Return the background color for the default music
     * notification layout.
     *
     * @return existing background color (defaults to [android.graphics.Color.BLACK])
     */

    fun getColor(): Int {
        return color
    }

    /**
     * Set the background color for the default music
     * notification layout (note this is ignored if you
     * use [setContentView] or
     * [setBigContentView]).
     *
     * @param color a color value (see [android.graphics.Color])
     * @return  NotificationStyle so methods can be chained
     */

    fun setColor(color: Int): NotificationStyle {
        this.color = color
        return this
    }

    /**
     * Specify the resource ids of the icons that represent
     * the thumbs up and selected thumbs up icons in
     * custom music notifications.
     *
     * Note that these icons don't appear in the default
     * notification layout - you must make use of
     * [setBigContentView] or
     * [setContentView] to create a
     * custom layout with thumbs ups buttons.
     *
     * @param thumbsUpIcon resource id of thumbs up icon
     * @param thumbsUpSelectedIcon resource id of selected thumbs up icon
     * @return NotificationStyle so methods can be chained
     */

    fun setThumbsUpIcons(thumbsUpIcon: Int, thumbsUpSelectedIcon: Int): NotificationStyle {
        this.thumbsUpIcon = thumbsUpIcon
        this.thumbsUpSelectedIcon = thumbsUpSelectedIcon
        return this
    }

    /**
     * Specify the resource ids of the icons that represent
     * the thumbs down and selected thumbs down icons in
     * custom music notifications.
     *
     * Note that these icons don't appear in the default
     * notification layout - you must make use of
     * [setBigContentView] or
     * [setContentView] to create a
     * custom layout with a thumbs down button.
     *
     * @param thumbsDownIcon resource id of thumbs down icon
     * @param thumbsDownSelectedIcon resource id of selected thumbs down icon
     * @return NotificationStyle so methods can be chained
     */

    fun setThumbsDownIcons(thumbsDownIcon: Int, thumbsDownSelectedIcon: Int): NotificationStyle {
        this.thumbsDownIcon = thumbsDownIcon
        this.thumbsDownSelectedIcon = thumbsDownSelectedIcon
        return this
    }

    /**
     * Specify the resource id of a view that will be rendered as
     * a custom big notification to represent the currently playing song.
     * Note that the view must only contain views within it that
     * are permissible in [android.widget.RemoteViews].
     *
     * @param packageName name of package with view
     * @param bigContentViewId resource id of view
     * @return NotificationStyle so methods can be chained
     */

    fun setBigContentView(packageName: String, bigContentViewId: Int): NotificationStyle {
        this.bigContentViewPackageName = packageName
        this.bigContentViewId = bigContentViewId
        return this
    }

    /**
     * @return true if [setBigContentView] has been called
     */

    fun hasBigContentView(): Boolean {
        return bigContentViewPackageName != null && bigContentViewId != -1
    }

    /**
     * Specify the resource id of a view that will be rendered as
     * a custom small notification to represent the currently playing song.
     * Note that the view must only contain views within it that
     * are permissible in a [android.widget.RemoteViews].
     *
     * @param packageName name of package with view
     * @param contentViewId resource id of view
     * @return NotificationStyle so methods can be chained
     */

    fun setContentView(packageName: String, contentViewId: Int): NotificationStyle {
        this.contentViewPackageName = packageName
        this.contentViewId = contentViewId
        return this
    }

    /**
     * @return true if [setBigContentView] has been called
     */

    fun hasContentView(): Boolean {
        return contentViewPackageName != null && contentViewId != -1
    }

    /**
     * Return the view id of the dislike button that appears in the
     * custom [setBigContentView] or
     * [setContentView]}.
     *
     * @return view id of dislike button
     */

    fun getDislikeButtonId(): Int {
        return dislikeButtonId
    }

    /**
     * Specify the view id of the dislike button that appears in
     * the custom [setBigContentView]  or
     * [setContentView] .
     *
     * @param dislikeButtonId view id of dislike button image
     * @return NotificationStyle so methods can be chained
     */

    fun setDislikeButtonId(dislikeButtonId: Int): NotificationStyle {
        this.dislikeButtonId = dislikeButtonId
        return this
    }

    /**
     * Return the view id of the like button that appears in the
     * custom [setBigContentView] or
     * [setContentView]}.
     *
     * @return view id of like button
     */

    fun getLikeButtonId(): Int {
        return likeButtonId
    }

    /**
     * Specify the view id of the like button that appears in
     * the custom [setBigContentView]  or
     * [setContentView] .
     *
     * @param likeButtonId view id of like button
     * @return NotificationStyle so methods can be chained
     */

    fun setLikeButtonId(likeButtonId: Int): NotificationStyle {
        this.likeButtonId = likeButtonId
        return this
    }

    /**
     * Return the view id of the play/pause button that appears in the
     * custom [setBigContentView] or
     * [setContentView]}.
     *
     * @return view id of play/pause button
     */

    fun getPlayPauseButtonId(): Int {
        return playPauseButtonId
    }

    /**
     * Specify the id of the play/pause button that appears in
     * the custom [setBigContentView]  or
     * [setContentView] .
     *
     * @param playPauseButtonId view id of play/pause button
     * @return NotificationStyle so methods can be chained
     */

    fun setPlayPauseButtonId(playPauseButtonId: Int): NotificationStyle {
        this.playPauseButtonId = playPauseButtonId
        return this
    }

    /**
     * Return the view id of the skip button that appears in the
     * custom [setBigContentView] or
     * [setContentView]}.
     *
     * @return view id of skip button
     */

    fun getSkipButtonId(): Int {
        return skipButtonId
    }

    /**
     * Specify the view id of the skip button that appears in
     * the custom [setBigContentView]  or
     * [setContentView] .
     *
     * @param skipButtonId view id of skip button
     * @return NotificationStyle so methods can be chained
     */

    fun setSkipButtonId(skipButtonId: Int): NotificationStyle {
        this.skipButtonId = skipButtonId
        return this
    }

    /**
     * Return the view id of the text view that renders
     * the current track and appears in the
     * custom [setBigContentView] or
     * [setContentView]}.
     *
     * @return view id of track text view
     */

    fun getTrackTextId(): Int {
        return trackTextId
    }

    /**
     * Specify the view id of the view that renders the current
     * track that appears in
     * the custom [setBigContentView]  or
     * [setContentView] .
     *
     * @param trackTextId view id of track text field
     * @return NotificationStyle so methods can be chained
     */

    fun setTrackTextId(trackTextId: Int): NotificationStyle {
        this.trackTextId = trackTextId
        return this
    }

    /**
     * Return the view id of the text view that renders
     * the current artist and appears in the
     * custom [setBigContentView] or
     * [setContentView]}.
     *
     * @return view id of artist text view
     */

    fun getArtistTextId(): Int {
        return artistTextId
    }

    /**
     * Specify the view id of the view that renders the current
     * artist that appears in
     * the custom [setBigContentView]  or
     * [setContentView] .
     *
     * @param artistTextId view id of artist text view
     * @return NotificationStyle so methods can be chained
     */

    fun setArtistTextId(artistTextId: Int): NotificationStyle {
        this.artistTextId = artistTextId
        return this
    }

    /**
     * Return the view id of the text view that renders
     * the current release and appears in the
     * custom [setBigContentView] or
     * [setContentView]}.
     *
     * @return view id of release text view
     */

    fun getReleaseTextId(): Int {
        return releaseTextId
    }

    /**
     * Specify the view id of the view that renders the current
     * release that appears in
     * the custom [setBigContentView]  or
     * [setContentView] .
     *
     * @param releaseTextId view id of release text view
     * @return NotificationStyle so methods can be chained
     */

    fun setReleaseTextId(releaseTextId: Int): NotificationStyle {
        this.releaseTextId = releaseTextId
        return this
    }

    /**
     * Return the view id of the image that renders
     * the current media artwork and appears in the
     * custom [setBigContentView] or
     * [setContentView]}.
     *
     * @return view id of release text view
     */

    fun getMediaImageId(): Int {
        return mediaImageId
    }

    /**
     * Specify the view id of the image view that renders the current
     * media artwork that appears in
     * the custom [setBigContentView]  or
     * [setContentView] .
     *
     * @param mediaImageId view id of media image
     * @return NotificationStyle so methods can be chained
     */

    fun setMediaImageId(mediaImageId: Int): NotificationStyle {
        this.mediaImageId = mediaImageId
        return this
    }

    /**
     * Return the view id of the progress bar that renders
     * the current track's elapsed playback and appears in the
     * custom [setBigContentView] or
     * [setContentView]}.
     *
     * @return view id of release text view
     */

    fun getProgressId(): Int {
        return progressId
    }

    /**
     * Specify the view id of the progress bar that renders the current
     * track's elapsed playback that appears in
     * the custom [setBigContentView]  or
     * [setContentView] .
     *
     * @param progressId view id of progress bar
     * @return NotificationStyle so methods can be chained
     */

    fun setProgressId(progressId: Int): NotificationStyle {
        this.progressId = progressId
        return this
    }

    /**
     * Return the view id of the cancel button that renders
     * in the custom [setBigContentView]
     * on pre-Lollipop devices when music is not playing.
     *
     * @return view id of the cancel button
     */

    fun getCancelButtonId(): Int {
        return cancelButtonId
    }

    /**
     * Specify the view id of the cancel button that appears
     * in the [setBigContentView]
     * on pre-Lollipop devices to work around a bug with
     * android persistent notifications not going away.
     *
     * This cancel button is made visible only on pre-Lollipop
     * devices and only when the player is not playing music.
     *
     * @param cancelButtonId view id of the cancel button.
     * @return NotificationStyle so methods can be chained
     */

    fun setCancelButtonId(cancelButtonId: Int): NotificationStyle {
        this.cancelButtonId = cancelButtonId
        return this
    }
}
