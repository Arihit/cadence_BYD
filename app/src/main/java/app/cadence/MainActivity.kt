package app.cadence

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cadence.core.design.ArtworkRenderer
import app.cadence.core.theme.CadenceTheme
import app.cadence.feature.AppShell
import app.cadence.feature.auth.AuthFlow
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith

class MainActivity : ComponentActivity() {
    private val openPlayer = mutableIntStateOf(0)
    private var linkText by mutableStateOf<String?>(null)
    private val linkRequest = mutableIntStateOf(0)
    private var activityResumed by mutableStateOf(true)
    private var windowFocused by mutableStateOf(true)

    override fun onResume() {
        super.onResume()
        app.cadence.core.theme.AppForeground.resumed = true
        activityResumed = true
    }

    override fun onPause() {
        app.cadence.core.theme.AppForeground.resumed = false
        activityResumed = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Fires before onPause() when pressing Home on Android 10 / DiLink, so GPU-heavy
        // layers and frame loops freeze before the launcher transition snapshot starts.
        windowFocused = hasFocus
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 35) requestHighestRefreshRate()
        handle(intent)
        val container = container
        val audioPerm = if (android.os.Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val missingPerms = buildList {
            if (androidx.core.content.ContextCompat.checkSelfPermission(this@MainActivity, audioPerm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                add(audioPerm)
            }
            if (app.cadence.core.theme.ApiCompat.needsNotificationPermission() &&
                androidx.core.content.ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missingPerms.isNotEmpty()) {
            registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
                if (granted[audioPerm] == true) {
                    app.cadence.playback.LocalDownloadedMedia.refreshAsync(applicationContext, container.scope)
                }
            }.launch(missingPerms.toTypedArray())
        }
        setContent {
            val settings by container.settings.state.collectAsStateWithLifecycle()
            val albumArtFlow = remember {
                container.player.state.map { it.current?.album?.let { a -> a.cover to a.colors } }.distinctUntilChanged()
            }
            val albumArt by albumArtFlow.collectAsStateWithLifecycle(null)
            val coverPalette = app.cadence.core.design.rememberCoverPalette(albumArt?.first)
            val seed = remember(albumArt, coverPalette) {
                if (coverPalette != null && coverPalette != app.cadence.core.design.CoverPalette.NEUTRAL) {
                    androidx.compose.ui.graphics.Color(0xFF000000.toInt() or coverPalette.accent)
                } else {
                    albumArt?.second?.let(ArtworkRenderer::seed)
                }
            }
            CompositionLocalProvider(
                LocalContainer provides container,
                app.cadence.core.theme.LocalWindowResumed provides (activityResumed && windowFocused),
            ) {
                CadenceTheme(settings, seed) {
                    // Signed out (first launch or after Sign Out) -> sign-in flow; signed in -> the app.
                    val session by container.backend.auth.session.collectAsStateWithLifecycle()
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                        AnimatedContent(session != null, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "gate") { signedIn ->
                            if (signedIn) AppShell(openPlayer.intValue, linkText, linkRequest.intValue) else AuthFlow()
                        }
                        app.cadence.feature.settings.UpdateDialog()
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /**
     * Android 15+ defaults apps to the "normal" frame-rate category (60 Hz on many panels).
     * Pin the window to the panel's fastest mode at native resolution so scrolling and springs run at 120 Hz.
     */
    private fun requestHighestRefreshRate() {
        // Context.getDisplay() is public from Android 11; on Android 10 it is a hidden API, so use the window manager there.
        @Suppress("DEPRECATION")
        val display = (if (app.cadence.core.theme.ApiCompat.hasPublicContextDisplay()) display else windowManager.defaultDisplay) ?: return
        val current = display.mode
        val best = display.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        window.attributes = window.attributes.apply {
            preferredDisplayModeId = best.modeId
            preferredRefreshRate = best.refreshRate
        }
    }

    private fun handle(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) == true) openPlayer.intValue++
        // Shared text or an opened Apple Music link. The intent is untrusted: the text is only parsed, never fetched as-is.
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }
        if (text != null && app.cadence.backend.links.AppleLinks.parse(text) != null) {
            linkText = text
            linkRequest.intValue++
            // Consume it so a recreation does not replay the link.
            setIntent(Intent(this, MainActivity::class.java))
        }
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "open_player"
    }
}
