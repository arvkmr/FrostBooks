package com.krossreg.frostbooksplayer.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.krossreg.frostbooksplayer.R

/**
 * Home-screen player widget.
 *
 * Left side: cover art + title + author. Right side: transport controls pinned
 * to the trailing edge — a 30s rewind button (full height, narrow) and a
 * play/pause button at double the rewind width, both on rounded-rectangle
 * backgrounds. Audiobooks show rewind + play/pause; TTS ebook readings show
 * play/pause only (TtsPlayer can't seek).
 *
 * Default size is 4x1; freely resizable, with control + cover sizes scaling to
 * the available height ([SizeMode.Exact] + [LocalSize]).
 *
 * Live content (book, cover, mode) is resolved from [WidgetStateResolver] on
 * each render; the play/pause state is read from the widget's DataStore
 * ([WidgetKeys.IS_PLAYING]) when present so a tap flips the icon immediately.
 */
class PlayerGlanceWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val live = WidgetStateResolver.resolve(context)
        provideContent {
            val prefs = currentState<Preferences>()
            // Prefer the stored (optimistic) play state only while the player is
            // warm; when cold, trust the live read so a stale stored value can't
            // show "playing" on a fresh launch. An empty widget must always be
            // paused, even if its DataStore still contains an earlier tap state.
            val isPlaying = live.hasContent && if (live.isWarm) {
                prefs[WidgetKeys.IS_PLAYING] ?: live.isPlaying
            } else {
                live.isPlaying
            }
            WidgetContent(live.copy(isPlaying = isPlaying))
        }
    }

    @Composable
    private fun WidgetContent(s: WidgetSnapshot) {
        val context = LocalContext.current

        // Play button fills most of the height (slack under the 16dp vertical
        // padding). Rewind shares the play height; its width is two-thirds of it.
        val h = LocalSize.current.height
        val playSize = (h - 18.dp).coerceIn(48.dp, 72.dp)
        val rewindWidth = playSize * 2f / 3f
        val coverSize = (h - 18.dp).coerceIn(40.dp, 76.dp)
        val showAuthor = s.hasContent && s.author.isNotBlank() && h >= 56.dp

        // Warm: drive the player in-process via callbacks. Cold: bind straight to
        // Glance's sanctioned activity-start (avoids background-start limits).
        val openApp = WidgetLauncher.openAppAction(context, isEbook = !s.isAudiobook)
        val playAction = actionRunCallback<PlayPauseAction>()
        val seekBackAction = if (s.isWarm) actionRunCallback<SeekBackAction>() else openApp

        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(WidgetColors.background)
                .cornerRadius(16.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .clickable(openApp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CoverImage(s, coverSize)
            Spacer(GlanceModifier.width(12.dp))

            // Title + author take the remaining width, pushing controls right.
            Column(
                modifier = GlanceModifier.defaultWeight(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (s.hasContent) s.title else context.getString(R.string.widget_nothing_playing),
                    maxLines = 1,
                    style = TextStyle(color = WidgetColors.onSurface, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                )
                if (showAuthor) {
                    Text(
                        text = s.author,
                        maxLines = 1,
                        style = TextStyle(color = WidgetColors.onSurfaceVariant, fontSize = 12.sp)
                    )
                }
            }

            Spacer(GlanceModifier.width(10.dp))

            if (s.hasContent && s.isAudiobook) {
                RoundControl(
                    resId = R.drawable.ic_rotation_left,
                    descRes = R.string.widget_rewind_30,
                    onClick = seekBackAction,
                    boxWidth = rewindWidth,
                    boxHeight = playSize,
                    background = WidgetColors.controlBg,
                    tint = WidgetColors.onSurface,
                    iconRatio = 0.55f
                )
                Spacer(GlanceModifier.width(8.dp))
            }
            RoundControl(
                resId = if (s.hasContent && s.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
                descRes = if (s.hasContent && s.isPlaying) R.string.widget_pause else R.string.widget_play,
                onClick = playAction,
                boxWidth = playSize,
                boxHeight = playSize,
                background = WidgetColors.accent,
                tint = WidgetColors.onAccent,
                iconRatio = 0.5f
            )
        }
    }

    @Composable
    private fun CoverImage(s: WidgetSnapshot, sizeDp: Dp) {
        // book_cover is sample Pride and Prejudice artwork. It must never be
        // used for an empty widget, where book_default is the intended
        // placeholder image.
        val provider = when {
            !s.hasContent -> ImageProvider(R.drawable.book_default)
            s.cover != null -> ImageProvider(s.cover)
            else -> ImageProvider(R.drawable.book_default)
        }
        Image(
            provider = provider,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = GlanceModifier.size(sizeDp).cornerRadius(8.dp)
        )
    }

    /** A control on a rounded-rectangle colored background. */
    @Composable
    private fun RoundControl(
        @DrawableRes resId: Int,
        @StringRes descRes: Int,
        onClick: Action,
        boxWidth: Dp,
        boxHeight: Dp,
        background: ColorProvider,
        tint: ColorProvider,
        iconRatio: Float
    ) {
        val context = LocalContext.current
        val minDim = if (boxWidth < boxHeight) boxWidth else boxHeight
        Box(
            modifier = GlanceModifier
                .width(boxWidth)
                .height(boxHeight)
                .cornerRadius(minDim * 0.32f)
                .background(background)
                .clickable(onClick),
            contentAlignment = Alignment.Center
        ) {
            Image(
                provider = ImageProvider(resId),
                contentDescription = context.getString(descRes),
                colorFilter = ColorFilter.tint(tint),
                modifier = GlanceModifier.size(minDim * iconRatio)
            )
        }
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "com.krossreg.frostbooksplayer.widget.OPEN_PLAYER"
        const val EXTRA_OPEN_PLAYER_EBOOK = "com.krossreg.frostbooksplayer.widget.OPEN_PLAYER_EBOOK"
    }
}

/** Single-theme widget palette — dark blue (colorPrimary10) surface. */
private object WidgetColors {
    val background = fixedColor(0xff1c1b22)       // dark blue (colorPrimary10)
    val onSurface = fixedColor(0xFFFFFFFF)        // title / control icons
    val onSurfaceVariant = fixedColor(0xFFAEBBDA) // author
    val controlBg = fixedColor(0xFF273565)        // rewind button surface
    val accent = fixedColor(0xFF0030DC)           // play button (brand blue)
    val onAccent = fixedColor(0xFFFFFFFF)         // play icon
}

/**
 * Wraps the public `ColorProvider(Color)` factory — the only ColorProvider that
 * both renders (Glance recognizes FixedColorProvider) and isn't `@RestrictTo`.
 * RestrictedApi is suppressed here because Kotlin value-class name mangling makes
 * the lint resolve to the `@ColorRes` sibling; the Color overload itself carries
 * no `@RestrictTo` (verified in the bytecode).
 */
@SuppressLint("RestrictedApi")
private fun fixedColor(argb: Long): ColorProvider = ColorProvider(Color(argb))
