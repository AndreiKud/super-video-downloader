package com.myAllVideoBrowser.ui.main.home

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Window
import androidx.activity.OnBackPressedCallback
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import com.google.android.material.appbar.MaterialToolbar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.databinding.DataBindingUtil
import androidx.databinding.Observable
import androidx.lifecycle.ViewModelProvider
import androidx.viewpager2.widget.ViewPager2
import com.myAllVideoBrowser.DLApplication
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.databinding.ActivityMainBinding
import com.myAllVideoBrowser.ui.component.adapter.MainAdapter
import com.myAllVideoBrowser.ui.main.base.BaseActivity
import com.myAllVideoBrowser.ui.main.history.HistoryViewModel
import com.myAllVideoBrowser.ui.main.progress.ProgressViewModel
import com.myAllVideoBrowser.ui.main.proxies.ProxiesViewModel
import com.myAllVideoBrowser.ui.main.settings.SettingsViewModel
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.SharedPrefHelper
import com.myAllVideoBrowser.util.get
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.youtubedl_downloader.YoutubeDlDownloaderWorker
import com.myAllVideoBrowser.util.fragment.FragmentFactory
import javax.inject.Inject
import androidx.core.view.isNotEmpty

//@OpenForTesting
class MainActivity : BaseActivity() {

    @Inject
    lateinit var fragmentFactory: FragmentFactory

    @Inject
    lateinit var viewModelFactory: ViewModelProvider.Factory

    @Inject
    lateinit var sharedPrefHelper: SharedPrefHelper

    lateinit var mainViewModel: MainViewModel

    lateinit var progressViewModel: ProgressViewModel

    lateinit var proxiesViewModel: ProxiesViewModel

    lateinit var settingsViewModel: SettingsViewModel

    lateinit var historyViewModel: HistoryViewModel

    private lateinit var dataBinding: ActivityMainBinding

    val tabsList get() = dataBinding.tabsList
    val isMenuVisible get() = dataBinding.mainDrawer.isDrawerVisible(GravityCompat.START)

    fun bindMenu(toolbar: MaterialToolbar) {
        toolbar.setNavigationIcon(R.drawable.ic_sections)
        toolbar.setNavigationContentDescription(R.string.menu)
        toolbar.setNavigationOnClickListener { openMenu() }
    }

    fun openMenu() = dataBinding.mainDrawer.openDrawer(GravityCompat.START)

    fun closeMenu() = dataBinding.mainDrawer.closeDrawers()

    private lateinit var mainAdapter: MainAdapter

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            AppLogger.d("Notification permission granted")
        } else {
            AppLogger.d("Notification permission denied")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()

        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)

        dataBinding = DataBindingUtil.setContentView(this, R.layout.activity_main)
        dataBinding.lifecycleOwner = this

        ViewCompat.setOnApplyWindowInsetsListener(dataBinding.root) { v, insets ->
            // Both the pager and overlays end above the same navigation bar.
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets.inset(safe.left, safe.top, safe.right, safe.bottom)
        }

        mainViewModel = ViewModelProvider(this, viewModelFactory)[MainViewModel::class.java]
        progressViewModel = ViewModelProvider(this, viewModelFactory)[ProgressViewModel::class.java]
        proxiesViewModel = ViewModelProvider(this, viewModelFactory)[ProxiesViewModel::class.java]
        settingsViewModel = ViewModelProvider(this, viewModelFactory)[SettingsViewModel::class.java]
        historyViewModel = ViewModelProvider(this, viewModelFactory)[HistoryViewModel::class.java]

        val isWebViewAvailable = (application as DLApplication).isWebViewAvailable
        mainViewModel.setIsWebViewAvailable(isWebViewAvailable)
        if (!isWebViewAvailable) {
            Toast.makeText(
                this,
                "Browser feature is disabled: WebView provider not found",
                Toast.LENGTH_LONG
            ).show()
        }

        mainAdapter = MainAdapter(supportFragmentManager, lifecycle, fragmentFactory)

        dataBinding.viewPager.isUserInputEnabled = false
        dataBinding.viewPager.adapter = mainAdapter
        dataBinding.viewPager.registerOnPageChangeCallback(onPageChangeListener)
        val closeOnBack = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = closeMenu()
        }
        dataBinding.mainDrawer.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                closeOnBack.remove()
                onBackPressedDispatcher.addCallback(this@MainActivity, closeOnBack)
                mainViewModel.openNavDrawerEvent.call()
            }

            override fun onDrawerClosed(drawerView: View) {
                closeOnBack.remove()
            }
        })
        dataBinding.sectionMenu.setNavigationItemSelectedListener { item ->
            val target = when (item.itemId) {
                R.id.tab_browser -> 0
                R.id.tab_progress -> 1
                R.id.tab_video -> 2
                else -> return@setNavigationItemSelectedListener false
            }
            closeMenu()
            if (dataBinding.viewPager.currentItem != target) {
                dataBinding.viewPager.currentItem = target
            } else if (supportFragmentManager.backStackEntryCount > 0) {
                supportFragmentManager.popBackStack()
            }
            true
        }
        dataBinding.sectionMenu.menu.findItem(R.id.tab_browser).isEnabled = isWebViewAvailable
        dataBinding.sectionMenu.setCheckedItem(R.id.tab_browser)
        dataBinding.viewModel = mainViewModel

        grantPermissions()
        proxiesViewModel.start()
        settingsViewModel.start()
        mainViewModel.start()
        progressViewModel.start()

        progressViewModel.downloadSuccessEvent.observe(this) {
            showSupportDialog()
        }

        if (intent.action == Intent.ACTION_VIEW) {
            val videoUrl = intent.dataString
            if (videoUrl != null) {
                mainViewModel.setOpenedUrl(videoUrl)
            }
        }

        if (intent.action == Intent.ACTION_SEND) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (sharedText != null) {
                mainViewModel.setOpenedText(sharedText)
            }
        }

        handleScreenOrientationSettingChange()
        handleScreenOrientationSettingsInit()

        onNewIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(
                YoutubeDlDownloaderWorker.IS_FINISHED_DOWNLOAD_ACTION_KEY,
                false
            )
        ) {
            if (intent.getBooleanExtra(
                    YoutubeDlDownloaderWorker.IS_FINISHED_DOWNLOAD_ACTION_ERROR_KEY,
                    false
                )
            ) {
                dataBinding.viewPager.currentItem = 1
            } else {
                dataBinding.viewPager.currentItem = 2
            }

            if (intent.hasExtra(YoutubeDlDownloaderWorker.DOWNLOAD_FILENAME_KEY)) {
                val downloadFileName =
                    intent.getStringExtra(YoutubeDlDownloaderWorker.DOWNLOAD_FILENAME_KEY)
                        .toString()

                Handler(Looper.getMainLooper()).postDelayed({
                    mainViewModel.openDownloadedVideoEvent.value = downloadFileName
                }, 1000)
            }
        } else {
            if (intent.hasExtra(YoutubeDlDownloaderWorker.IS_FINISHED_DOWNLOAD_ACTION_KEY)) {
                dataBinding.viewPager.currentItem = 1
            } else {
                if (mainViewModel.isWebViewAvailable.get()) {
                    dataBinding.viewPager.currentItem = 0
                } else {
                    dataBinding.viewPager.currentItem = 1
                }
            }
        }
    }

    private fun grantPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            Handler(Looper.getMainLooper()).post {
                if (isFinishing || isDestroyed) {
                    return@post
                }
                if (ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    try {
                        requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } catch (e: Exception) {
                        AppLogger.e("Failed to launch notification permission request ${e.message}")
                    }
                }
            }
        }
    }

    private val onPageChangeListener = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageScrollStateChanged(p0: Int) {
        }

        override fun onPageScrolled(p0: Int, p1: Float, p2: Int) {
        }

        override fun onPageSelected(postion: Int) {
            if (postion == 0) {
                mainViewModel.setIsBrowserCurrent(true)
            } else {
                mainViewModel.setIsBrowserCurrent(false)
            }

            val targetItemId = when (postion) {
                0 -> R.id.tab_browser
                1 -> R.id.tab_progress
                2 -> R.id.tab_video
                else -> R.id.tab_browser
            }
            dataBinding.sectionMenu.setCheckedItem(targetItemId)

            val childrenCount = dataBinding.fragmentContainerView.childCount
            if (childrenCount > 0 && !supportFragmentManager.isStateSaved) {
                dataBinding.fragmentContainerView.post {
                    if (!isFinishing && !isDestroyed && !supportFragmentManager.isStateSaved && dataBinding.fragmentContainerView.isNotEmpty()) {
                        supportFragmentManager.popBackStack()
                    }
                }
            }
            if (postion > 0) {
                dataBinding.viewPager.isUserInputEnabled = true
            } else {
                dataBinding.viewPager.isUserInputEnabled = false
            }

            mainViewModel.setCurrentItem(postion)
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            mainViewModel.stop()
            val isNoActiveDownloadsNow = progressViewModel.progressInfos.value
                .find { it.downloadStatus == VideoTaskState.DOWNLOADING || it.downloadStatus == VideoTaskState.PREPARE || it.downloadStatus == VideoTaskState.PENDING } == null
            if (isNoActiveDownloadsNow) {
                AppLogger.d("No active downloads, shutdown local proxy worker...")
                proxiesViewModel.shutdownProxyWorker()
            }
            progressViewModel.stop()
        }
        super.onDestroy()
    }

    private fun handleScreenOrientationSettingsInit() {
        // INIT
        requestedOrientation = if (settingsViewModel.isLockPortrait.get()) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun handleScreenOrientationSettingChange() {
        // CHANGES HANDLING
        settingsViewModel.isLockPortrait.observe(this) { isLock ->
            requestedOrientation = if (isLock == true) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    private fun showSupportDialog() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.supportString)
            .setMessage(R.string.supporting_project)
            .setPositiveButton(R.string.ok) { dialog, _ ->
                dialog.dismiss()
            }
            .show()
    }
}
