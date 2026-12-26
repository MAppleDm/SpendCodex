package dev.spendcodex

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.IntentCompat
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.spendcodex.coreui.AppTheme
import dev.spendcodex.coreui.CoreTexts
import dev.spendcodex.coreui.Palette
import dev.spendcodex.data.log.AppLog
import dev.spendcodex.ui.TrackScreen
import dev.spendcodex.ui.Usage
import dev.spendcodex.data.settings.Language
import dev.spendcodex.data.settings.Settings
import dev.spendcodex.ui.AppRoot
import dev.spendcodex.ui.NavViewModel
import dev.spendcodex.ui.Screens
import dev.spendcodex.ui.data.DataViewModel
import dev.spendcodex.ui.journal.JournalViewModel
import dev.spendcodex.ui.journal.ReadingService
import dev.spendcodex.ui.lock.AppLock
import dev.spendcodex.ui.lock.Biometrics
import dev.spendcodex.ui.lock.LockScreen
import dev.spendcodex.ui.lock.LockSupport
import dev.spendcodex.ui.lock.LockViewModel
import dev.spendcodex.ui.lock.PromptResult
import dev.spendcodex.ui.operation.OperationViewModel
import dev.spendcodex.ui.search.SearchViewModel
import dev.spendcodex.ui.settings.SettingsViewModel
import dev.spendcodex.ui.update.UpdateViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    private val nav: NavViewModel by viewModels()
    private val journal: JournalViewModel by viewModels()
    private val operation: OperationViewModel by viewModels()
    private val search: SearchViewModel by viewModels()
    private val data: DataViewModel by viewModels()
    private val settingsModel: SettingsViewModel by viewModels()
    private val lockModel: LockViewModel by viewModels()
    private val updates: UpdateViewModel by viewModels()

    @Inject lateinit var settings: Settings
    @Inject lateinit var lock: AppLock

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private fun askForNotificationsOnFirstRead() {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("notifications", MODE_PRIVATE)
        if (prefs.getBoolean("asked", false)) return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                journal.state.first { it.composer.busy }
                if (!prefs.getBoolean("asked", false)) {
                    prefs.edit().putBoolean("asked", true).apply()
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val screens = Screens(nav, journal, operation, search, data, settingsModel, lockModel, updates)
        // Follows the system light/dark setting in the chosen palette; there is no dynamic (wallpaper) colour. A new
        // language rebuilds the screens (the view models and their state stay).
        setContent {
            val choices by settings.choices.collectAsState()
            val theme by settings.theme.collectAsState()
            CoreTexts.english = choices.language == Language.En
            val locked by lock.locked.collectAsState()
            LaunchedEffect(locked) { if (locked) askToUnlock() }
            key(choices.language) {
                AppTheme(palette = Palette.of(theme)) {
                    // the window behind the pages takes the palette too, so nothing of the other one shows at the edges
                    val background = AppTheme.colors.background.toArgb()
                    SideEffect { window.decorView.setBackgroundColor(background) }
                    if (locked) {
                        TrackScreen("lock")
                        LockScreen(onOpen = ::askToUnlock)
                    } else AppRoot(screens)
                }
            }
        }
        // with the lock on the app's picture is not kept in the list of recent apps
        lifecycleScope.launch { lock.enabled.collect { hideInRecents(it) } }
        askForNotificationsOnFirstRead()
        if (savedInstanceState == null) takeShared(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ReadingService.OPEN_JOURNAL) nav.home()
        takeShared(intent)
    }

    /**
     * Shared from another app ("Поделиться" → SpendCodex): text lands in the quick line, ready to check and record; photos
     * of receipts go to DeepSeek to read, as if taken here.
     */
    private fun takeShared(intent: Intent?) {
        val type = intent?.type ?: return
        AppLog.i("App", "shared to the app: ${intent.action} $type")
        when {
            intent.action == Intent.ACTION_SEND && type.startsWith("text/") -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let {
                nav.home()
                journal.onSharedText(it.take(2_000))
            }
            intent.action == Intent.ACTION_SEND && type.startsWith("image/") ->
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let {
                    nav.home()
                    journal.onPhotos(listOf(it), source = "share")
                }
            intent.action == Intent.ACTION_SEND_MULTIPLE && type.startsWith("image/") ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let {
                    nav.home()
                    journal.onPhotos(it, source = "share")
                }
        }
    }

    /**
     * The system's prompt; it opens the app when passed. A phone that cannot check anyone any more (its screen lock was
     * removed after the lock was turned on) opens it at once: a lock that cannot be opened would keep the person out of
     * their own journal, and whoever could remove the phone's lock could see everything on it anyway.
     */
    private fun askToUnlock() {
        if (Biometrics.support(this) != LockSupport.Ready) {
            lock.unlock()
            return
        }
        Biometrics.prompt(this, Texts.LOCK_TITLE_OPEN) { result -> if (result != PromptResult.Closed) lock.unlock() }
    }

    /** Android 13 can hide just the picture in the list of recent apps; before that only a secure window does. */
    private fun hideInRecents(hide: Boolean) {
        if (Build.VERSION.SDK_INT >= 33) {
            setRecentsScreenshotEnabled(!hide)
        } else if (hide) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    override fun onStop() {
        super.onStop()
        Usage.background()
        AppLog.d("App", "background")
        lock.onBackground()
    }

    override fun onStart() {
        super.onStart()
        AppLog.d("App", "foreground")
        Usage.foreground()
        ReadingService.clearResult(this)
        lock.onForeground()
        journal.onForeground()
    }
}
