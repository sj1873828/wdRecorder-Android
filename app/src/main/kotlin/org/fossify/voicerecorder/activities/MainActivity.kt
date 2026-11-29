package org.fossify.voicerecorder.activities

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import me.grantland.widget.AutofitHelper
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.getBottomNavigationBackgroundColor
import org.fossify.commons.extensions.getInternalStoragePath
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.hideKeyboard
import org.fossify.commons.extensions.onPageChangeListener
import org.fossify.commons.extensions.onTabSelectionChanged
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateBottomTabItemColors
import org.fossify.commons.extensions.updateSDCardPath
import org.fossify.commons.helpers.PERMISSION_RECORD_AUDIO
import org.fossify.commons.helpers.PERMISSION_WRITE_STORAGE
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.voicerecorder.BuildConfig
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.adapters.ViewPagerAdapter
import org.fossify.voicerecorder.databinding.ActivityMainBinding
import org.fossify.voicerecorder.dialogs.CreateFolderDialog
import org.fossify.voicerecorder.dialogs.StoragePermissionDialog
import org.fossify.voicerecorder.dialogs.WebDavConfigDialog
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.extensions.deleteExpiredTrashedRecordings
import org.fossify.voicerecorder.extensions.ensureStoragePermission
import org.fossify.voicerecorder.extensions.hasAllFilesAccess
import org.fossify.voicerecorder.fragments.CloudFragment
import org.fossify.voicerecorder.fragments.PlayerFragment
import org.fossify.voicerecorder.fragments.RecorderFragment
import org.fossify.voicerecorder.helpers.CONTINUE_RECORDING
import org.fossify.voicerecorder.helpers.EXTRA_CONTINUE_PATH
import org.fossify.voicerecorder.helpers.EXTRA_CONTINUE_TITLE
import org.fossify.voicerecorder.helpers.LocationLookupHelper
import org.fossify.voicerecorder.helpers.RecordingFolderHelper
import org.fossify.voicerecorder.helpers.STOP_AMPLITUDE_UPDATE
import org.fossify.voicerecorder.helpers.VIEW_MODE_LIST
import org.fossify.voicerecorder.helpers.VIEW_MODE_TIMELINE
import org.fossify.voicerecorder.helpers.WebDavClient
import org.fossify.voicerecorder.interfaces.MemoryHostActivity
import org.fossify.voicerecorder.models.Events
import org.fossify.voicerecorder.services.RecorderService
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import java.io.File

class MainActivity : SimpleActivity(), MemoryHostActivity {

    private var bus: EventBus? = null

    override var isSearchBarEnabled = false

    private var isSearchOverlayOpen = false
    private lateinit var binding: ActivityMainBinding

    private var pendingGpsCallback: ((LocationLookupHelper.GpsResult?) -> Unit)? = null
    private var pendingPhotoCallback: ((File?) -> Unit)? = null
    private var pendingCameraFile: File? = null
    private var pendingImagesCallback: ((List<Uri>) -> Unit)? = null
    private var pendingFilesCallback: ((List<Uri>) -> Unit)? = null
    private var pendingBtPermissionCallback: ((Boolean) -> Unit)? = null

    private val btConnectPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val cb = pendingBtPermissionCallback
        pendingBtPermissionCallback = null
        cb?.invoke(granted)
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            executeCaptureGps()
        } else {
            toast(R.string.memory_gps_permission_needed)
            pendingGpsCallback?.invoke(null)
            pendingGpsCallback = null
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchTakePhotoInternal()
        } else {
            toast(R.string.memory_camera_permission_needed)
            pendingPhotoCallback?.invoke(null)
            pendingPhotoCallback = null
        }
    }

    private val takePictureLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val file = pendingCameraFile
        pendingCameraFile = null
        val cb = pendingPhotoCallback
        pendingPhotoCallback = null
        if (success && file != null && file.exists() && file.length() > 0L) {
            cb?.invoke(file)
        } else {
            file?.delete()
            cb?.invoke(null)
        }
    }

    private val pickMultipleImagesLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        val cb = pendingImagesCallback
        pendingImagesCallback = null
        cb?.invoke(uris)
    }

    private val pickSingleImageLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val cb = pendingImagesCallback
        pendingImagesCallback = null
        cb?.invoke(if (uri != null) listOf(uri) else emptyList())
    }

    private val pickImagesSafLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        uris.forEach { uri ->
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
        }
        val cb = pendingImagesCallback
        pendingImagesCallback = null
        cb?.invoke(uris)
    }

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        uris.forEach { uri ->
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
        }
        val cb = pendingFilesCallback
        pendingFilesCallback = null
        cb?.invoke(uris)
    }

    private val allFilesAccessLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (hasAllFilesAccess()) {
            File(config.saveRecordingsFolder).mkdirs()
            setupViewPager()
        } else {
            ensureStoragePermission { granted ->
                if (granted) {
                    setupViewPager()
                } else {
                    toast(org.fossify.commons.R.string.no_storage_permissions)
                    finish()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        initAppStorageConfig()
        setupOptionsMenu()
        setupExpandableSearchOverlay()
        refreshMenuItems()

        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.mainTabsHolder))

        if (savedInstanceState == null) {
            deleteExpiredTrashedRecordings()
        }

        handlePermission(PERMISSION_RECORD_AUDIO) {
            if (it) {
                tryInitVoiceRecorder()
            } else {
                toast(org.fossify.commons.R.string.no_audio_permissions)
                finish()
            }
        }

        bus = EventBus.getDefault()
        bus!!.register(this)
        if (config.recordAfterLaunch && !RecorderService.isRunning) {
            Intent(this@MainActivity, RecorderService::class.java).apply {
                try {
                    startService(this)
                } catch (ignored: Exception) {
                }
            }
        }
    }

    private fun initAppStorageConfig() {
        config.internalStoragePath = getInternalStoragePath()
        updateSDCardPath()
        config.appId = BuildConfig.APPLICATION_ID
        config.appSideloadingStatus = 2
        config.appRunCount = 1
    }

    override fun onResume() {
        super.onResume()
        refreshMenuItems()
        updateMenuColors()
        updateSearchBarVisibility(binding.viewPager.currentItem)
        binding.mainMenu.requireToolbar().post { alignSearchOverlayTop() }
        setupTabColors()
        getPagerAdapter()?.onResume()
    }

    override fun onPause() {
        super.onPause()
        config.lastUsedViewPagerPage = binding.viewPager.currentItem
    }

    override fun onDestroy() {
        super.onDestroy()
        bus?.unregister(this)
        getPagerAdapter()?.onDestroy()

        Intent(this@MainActivity, RecorderService::class.java).apply {
            action = STOP_AMPLITUDE_UPDATE
            try {
                startService(this)
            } catch (ignored: Exception) {
            }
        }
    }

    override fun onBackPressedCompat(): Boolean {
        return if (isSearchOverlayOpen) {
            closeSearchOverlay()
            true
        } else if (getPagerAdapter()?.handleBackPressed(binding.viewPager.currentItem) == true) {
            true
        } else if (isThirdPartyIntent()) {
            setResult(Activity.RESULT_CANCELED, null)
            false
        } else {
            false
        }
    }

    private fun refreshMenuItems() {
        val page = binding.viewPager.currentItem
        val isLight = isLightThemeActive()
        val textColor = getProperTextColor()
        val isTimeline = config.isTimelineViewMode()
        binding.mainMenu.requireToolbar().menu.apply {
            findItem(R.id.toggle_list_mode)?.apply {
                isVisible = page >= 1
                setIcon(if (isTimeline) R.drawable.ic_view_list_vector else R.drawable.ic_timeline_vector)
                setTitle(if (isTimeline) R.string.switch_to_list_mode else R.string.switch_to_timeline_mode)
                icon?.applyColorFilter(textColor)
            }
            findItem(R.id.create_folder)?.apply {
                isVisible = page >= 1
                icon?.applyColorFilter(textColor)
            }
            findItem(R.id.menu_auto_pause_silence)?.apply {
                isVisible = page == 0
                isChecked = config.autoPauseOnSilence
            }
            findItem(R.id.menu_auto_normalize)?.apply {
                isVisible = page == 0
                isChecked = config.autoNormalizeAudio
            }
            findItem(R.id.recycle_bin)?.isVisible = true
            findItem(R.id.light_theme)?.setTitle(
                if (isLight) R.string.dark_theme_option else R.string.light_theme_option
            )
        }
    }

    private fun setupOptionsMenu() {
        binding.mainMenu.requireToolbar().inflateMenu(R.menu.menu)
        binding.mainMenu.toggleHideOnScroll(false)
        binding.mainMenu.setupMenu()
        binding.mainMenu.binding.topToolbarSearchIcon.beGone()
        binding.mainMenu.binding.topToolbarSearch.beGone()
        binding.mainMenu.binding.toolbarContainer.background = null

        binding.mainMenu.requireToolbar().setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.toggle_list_mode -> togglePlayerViewMode()
                R.id.create_folder -> launchCreateFolder()
                R.id.menu_auto_pause_silence -> {
                    val newVal = !config.autoPauseOnSilence
                    config.autoPauseOnSilence = newVal
                    menuItem.isChecked = newVal
                    (getPagerAdapter()?.getFragment(0) as? RecorderFragment)?.onAutoPauseSettingChanged()
                }
                R.id.menu_auto_normalize -> {
                    val newVal = !config.autoNormalizeAudio
                    config.autoNormalizeAudio = newVal
                    menuItem.isChecked = newVal
                }
                R.id.merge_audios -> launchMergeAudios()
                R.id.recycle_bin -> launchRecycleBin()
                R.id.light_theme -> toggleLightOrDarkTheme()
                R.id.settings -> launchSettings()
                R.id.webdav_server -> launchWebDavServer()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    private fun setupExpandableSearchOverlay() {
        binding.searchOverlayClear.setImageResource(org.fossify.commons.R.drawable.ic_cross_vector)

        binding.leftSearchButton.setOnClickListener {
            openSearchOverlay()
        }

        binding.searchOverlayBack.setOnClickListener {
            closeSearchOverlay()
        }

        binding.searchOverlayClear.setOnClickListener {
            binding.searchOverlayInput.setText("")
        }

        binding.searchOverlayInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty()
                binding.searchOverlayClear.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
                getPagerAdapter()?.searchTextChanged(query)
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.searchOverlayInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                true
            } else {
                false
            }
        }
    }

    private fun alignSearchOverlayTop() {
        val density = resources.displayMetrics.density
        val toolbar = binding.mainMenu.requireToolbar()
        val toolbarLoc = IntArray(2)
        val coordLoc = IntArray(2)
        toolbar.getLocationInWindow(toolbarLoc)
        binding.mainCoordinator.getLocationInWindow(coordLoc)
        val insetTop = ViewCompat.getRootWindowInsets(binding.mainCoordinator)
            ?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
        val computedTop = if (toolbar.height > 0 && toolbarLoc[1] >= coordLoc[1]) {
            toolbarLoc[1] - coordLoc[1] + ((toolbar.height - (52 * density).toInt()).coerceAtLeast(0) / 2)
        } else {
            insetTop + (4 * density).toInt()
        }
        val lp = binding.searchOverlayCard.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp != null && lp.topMargin != computedTop) {
            lp.topMargin = computedTop
            binding.searchOverlayCard.layoutParams = lp
        }

        val btnTop = if (toolbar.height > 0 && toolbarLoc[1] >= coordLoc[1]) {
            toolbarLoc[1] - coordLoc[1] + ((toolbar.height - (48 * density).toInt()).coerceAtLeast(0) / 2)
        } else {
            insetTop + (4 * density).toInt()
        }
        val btnLp = binding.leftSearchButton.layoutParams as? ViewGroup.MarginLayoutParams
        if (btnLp != null && btnLp.topMargin != btnTop) {
            btnLp.topMargin = btnTop
            binding.leftSearchButton.layoutParams = btnLp
        }
    }

    private fun openSearchOverlay() {
        if (binding.viewPager.currentItem == 0) {
            binding.viewPager.currentItem = 1
        }
        updateSearchOverlayColors()
        alignSearchOverlayTop()
        isSearchOverlayOpen = true
        binding.leftSearchButton.visibility = View.GONE
        binding.searchOverlayCard.visibility = View.VISIBLE
        binding.searchOverlayCard.bringToFront()
        binding.searchOverlayInput.requestFocus()
        binding.searchOverlayInput.post {
            alignSearchOverlayTop()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.searchOverlayInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeSearchOverlay() {
        if (!isSearchOverlayOpen && binding.searchOverlayCard.visibility != View.VISIBLE) return
        isSearchOverlayOpen = false
        if (!binding.searchOverlayInput.text.isNullOrEmpty()) {
            binding.searchOverlayInput.setText("")
        } else {
            getPagerAdapter()?.searchTextChanged("")
        }
        binding.searchOverlayCard.visibility = View.GONE
        hideKeyboard()
        updateSearchBarVisibility(binding.viewPager.currentItem)
    }

    private fun togglePlayerViewMode() {
        val next = if (config.isTimelineViewMode()) VIEW_MODE_LIST else VIEW_MODE_TIMELINE
        config.listViewMode = next
        refreshMenuItems()
        EventBus.getDefault().post(Events.PlayerViewModeChanged())
    }

    private fun updateSearchOverlayColors() {
        val bg = getProperBackgroundColor()
        val textColor = getProperTextColor()
        val primaryColor = getProperPrimaryColor()
        val isLight = isLightThemeActive()
        val cardSurface = if (isLight) {
            ColorUtils.blendARGB(bg, android.graphics.Color.WHITE, 0.72f)
        } else {
            ColorUtils.blendARGB(bg, android.graphics.Color.WHITE, 0.12f)
        }
        binding.searchOverlayCard.setCardBackgroundColor(cardSurface)
        binding.searchOverlayCard.strokeColor = ColorUtils.setAlphaComponent(primaryColor, 110)
        binding.searchOverlayInput.setTextColor(textColor)
        binding.searchOverlayInput.setHintTextColor(ColorUtils.setAlphaComponent(textColor, 140))
        binding.searchOverlayBack.applyColorFilter(textColor)
        binding.searchOverlayClear.applyColorFilter(textColor)
        binding.leftSearchButton.applyColorFilter(textColor)
    }

    private fun updateMenuColors() {
        binding.mainMenu.updateColors()
        val textColor = getProperTextColor()
        binding.mainMenu.binding.toolbarContainer.background = null
        binding.mainMenu.requireToolbar().overflowIcon?.applyColorFilter(textColor)
        binding.leftSearchButton.applyColorFilter(textColor)
        refreshMenuItems()
        updateSearchOverlayColors()
    }

    private fun updateSearchBarVisibility(page: Int) {
        val menuBinding = binding.mainMenu.binding
        isSearchBarEnabled = false
        menuBinding.topToolbarSearchIcon.beGone()
        menuBinding.topToolbarSearch.beGone()
        menuBinding.toolbarContainer.background = null
        if (page == 0 && isSearchOverlayOpen) {
            closeSearchOverlay()
        }
        val showLeftSearch = page >= 1 && !isSearchOverlayOpen
        binding.leftSearchButton.visibility = if (showLeftSearch) View.VISIBLE else View.GONE
        val toolbar = binding.mainMenu.requireToolbar()
        val density = resources.displayMetrics.density
        val startPad = if (page >= 1) (48 * density).toInt() else 0
        toolbar.setPaddingRelative(startPad, toolbar.paddingTop, toolbar.paddingEnd, toolbar.paddingBottom)
        toolbar.post { alignSearchOverlayTop() }
        binding.leftSearchButton.applyColorFilter(getProperTextColor())
        refreshMenuItems()
        toolbar.overflowIcon?.applyColorFilter(getProperTextColor())
    }

    private fun launchCreateFolder() {
        hideKeyboard()
        val page = binding.viewPager.currentItem
        if (page == 2) {
            if (!config.isWebDavConfigured()) {
                toast(R.string.webdav_not_configured)
                return
            }
            val cloudFragment = getPagerAdapter()?.getFragment(2) as? CloudFragment
            val currentCloudRel = cloudFragment?.getCurrentCloudRelativePath().orEmpty()
            CreateFolderDialog(
                activity = this,
                parentRelativePath = currentCloudRel,
                customActionHandler = { folderName, onDone ->
                    val targetRel = RecordingFolderHelper.combineRelative(currentCloudRel, folderName)
                    ensureBackgroundThread {
                        val res = WebDavClient.createDirectoryPath(
                            serverUrl = config.webDavUrl,
                            relativeDirPath = targetRel,
                            username = config.webDavUsername,
                            password = config.webDavPassword
                        )
                        if (res.isSuccess) {
                            runOnUiThread { toast(R.string.folder_created) }
                        }
                        onDone(res)
                    }
                }
            ) {
                cloudFragment?.onCloudFilesChanged()
            }
            return
        }

        ensureStoragePermission { granted ->
            if (!granted) {
                toast(org.fossify.commons.R.string.no_storage_permissions)
                return@ensureStoragePermission
            }
            val playerFragment = getPagerAdapter()?.getFragment(1) as? PlayerFragment
            val parentRel = playerFragment?.getCurrentFolderRelative().orEmpty()
            CreateFolderDialog(this, parentRelativePath = parentRel) {
                playerFragment?.refreshRecordings()
                if (binding.viewPager.currentItem != 1) {
                    binding.viewPager.currentItem = 1
                }
            }
        }
    }

    private fun launchMergeAudios() {
        hideKeyboard()
        startActivity(Intent(applicationContext, MergeAudiosActivity::class.java))
    }

    private fun launchRecycleBin() {
        hideKeyboard()
        startActivity(Intent(applicationContext, TrashActivity::class.java))
    }

    private fun isLightThemeActive(): Boolean {
        return ColorUtils.calculateLuminance(getProperBackgroundColor()) > 0.5
    }

    private fun toggleLightOrDarkTheme() {
        val switchToDark = isLightThemeActive()
        config.isSystemThemeEnabled = false
        config.isGlobalThemeEnabled = false
        if (switchToDark) {
            config.backgroundColor = ContextCompat.getColor(
                this,
                org.fossify.commons.R.color.theme_dark_background_color
            )
            config.textColor = ContextCompat.getColor(
                this,
                org.fossify.commons.R.color.theme_dark_text_color
            )
        } else {
            config.backgroundColor = ContextCompat.getColor(
                this,
                org.fossify.commons.R.color.theme_light_background_color
            )
            config.textColor = ContextCompat.getColor(
                this,
                org.fossify.commons.R.color.theme_light_text_color
            )
        }
        recreate()
    }

    private fun tryInitVoiceRecorder() {
        if (isRPlus()) {
            if (hasAllFilesAccess()) {
                File(config.saveRecordingsFolder).mkdirs()
                setupViewPager()
            } else {
                StoragePermissionDialog(this, isAllFilesPrompt = true) { shouldOpenSettings ->
                    if (shouldOpenSettings) {
                        launchAllFilesAccessSettings()
                    } else {
                        ensureStoragePermission { granted ->
                            if (granted) {
                                setupViewPager()
                            } else {
                                toast(org.fossify.commons.R.string.no_storage_permissions)
                                finish()
                            }
                        }
                    }
                }
            }
        } else {
            handlePermission(PERMISSION_WRITE_STORAGE) {
                if (it) {
                    File(config.saveRecordingsFolder).mkdirs()
                    setupViewPager()
                } else {
                    toast(org.fossify.commons.R.string.no_storage_permissions)
                    finish()
                }
            }
        }
    }

    private fun launchAllFilesAccessSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            "package:$packageName".toUri()
        )
        try {
            allFilesAccessLauncher.launch(intent)
        } catch (_: Exception) {
            try {
                allFilesAccessLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                )
            } catch (_: Exception) {
                ensureStoragePermission { granted ->
                    if (granted) {
                        setupViewPager()
                    } else {
                        toast(org.fossify.commons.R.string.no_storage_permissions)
                        finish()
                    }
                }
            }
        }
    }

    private fun setupViewPager() {
        binding.mainTabsHolder.removeAllTabs()
        val tabDrawables = arrayOf(
            org.fossify.commons.R.drawable.ic_microphone_vector,
            R.drawable.ic_playlist_play_vector,
            R.drawable.ic_cloud_vector
        )
        val tabLabels = arrayOf(R.string.recorder, R.string.player, R.string.cloud)

        tabDrawables.forEachIndexed { i, drawableId ->
            binding.mainTabsHolder.newTab()
                .setCustomView(org.fossify.commons.R.layout.bottom_tablayout_item).apply {
                    customView
                        ?.findViewById<ImageView>(org.fossify.commons.R.id.tab_item_icon)
                        ?.setImageDrawable(
                            AppCompatResources.getDrawable(
                                this@MainActivity,
                                drawableId
                            )
                        )

                    customView
                        ?.findViewById<TextView>(org.fossify.commons.R.id.tab_item_label)
                        ?.setText(tabLabels[i])

                    AutofitHelper.create(
                        customView?.findViewById(org.fossify.commons.R.id.tab_item_label)
                    )

                    binding.mainTabsHolder.addTab(this)
                }
        }

        binding.mainTabsHolder.onTabSelectionChanged(
            tabUnselectedAction = {
                updateBottomTabItemColors(it.customView, false)
                if (isSearchOverlayOpen) {
                    closeSearchOverlay()
                }
            },
            tabSelectedAction = {
                binding.viewPager.currentItem = it.position
                updateBottomTabItemColors(it.customView, true)
                updateSearchBarVisibility(it.position)
            }
        )

        val pagerAdapter = ViewPagerAdapter(this)
        binding.viewPager.adapter = pagerAdapter
        binding.viewPager.offscreenPageLimit = 3
        binding.viewPager.onPageChangeListener {
            binding.mainTabsHolder.getTabAt(it)?.select()
            (binding.viewPager.adapter as ViewPagerAdapter).finishActMode()
            updateSearchBarVisibility(it)
        }

        if (isThirdPartyIntent()) {
            binding.viewPager.currentItem = 0
            updateSearchBarVisibility(0)
        } else {
            val targetPage = config.lastUsedViewPagerPage.coerceIn(0, pagerAdapter.count - 1)
            binding.viewPager.currentItem = targetPage
            binding.mainTabsHolder.getTabAt(targetPage)?.select()
            updateSearchBarVisibility(targetPage)
        }
    }

    private fun setupTabColors() {
        val activeView = binding.mainTabsHolder.getTabAt(binding.viewPager.currentItem)?.customView
        updateBottomTabItemColors(activeView, true)
        for (i in 0 until binding.mainTabsHolder.tabCount) {
            if (i != binding.viewPager.currentItem) {
                val inactiveView = binding.mainTabsHolder.getTabAt(i)?.customView
                updateBottomTabItemColors(inactiveView, false)
            }
        }

        binding.mainTabsHolder.getTabAt(binding.viewPager.currentItem)?.select()
        val bottomBarColor = getBottomNavigationBackgroundColor()
        binding.mainTabsHolder.setBackgroundColor(bottomBarColor)
    }

    private fun getPagerAdapter() = (binding.viewPager.adapter as? ViewPagerAdapter)

    private fun launchSettings() {
        hideKeyboard()
        startActivity(Intent(applicationContext, SettingsActivity::class.java))
    }

    private fun launchWebDavServer() {
        hideKeyboard()
        WebDavConfigDialog(this)
    }

    private fun isThirdPartyIntent() = intent?.action == MediaStore.Audio.Media.RECORD_SOUND_ACTION

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun recordingSaved(event: Events.RecordingSaved) {
        if (isThirdPartyIntent()) {
            Intent().apply {
                data = event.uri!!
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                setResult(Activity.RESULT_OK, this)
            }
            finish()
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun continueRecordingRequested(event: Events.ContinueRecordingRequested) {
        binding.viewPager.setCurrentItem(0, true)
        binding.mainTabsHolder.getTabAt(0)?.select()
        handlePermission(PERMISSION_RECORD_AUDIO) { audioGranted ->
            if (!audioGranted) {
                toast(org.fossify.commons.R.string.no_audio_permissions)
                return@handlePermission
            }
            ensureStoragePermission { storageGranted ->
                if (!storageGranted) {
                    toast(org.fossify.commons.R.string.no_storage_permissions)
                    return@ensureStoragePermission
                }
                Intent(this, RecorderService::class.java).apply {
                    action = CONTINUE_RECORDING
                    putExtra(EXTRA_CONTINUE_PATH, event.recording.path)
                    putExtra(EXTRA_CONTINUE_TITLE, event.recording.title)
                    startService(this)
                }
            }
        }
    }

    @Suppress("unused")
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun playerViewModeChanged(@Suppress("UNUSED_PARAMETER") event: Events.PlayerViewModeChanged) {
        refreshMenuItems()
    }

    // --- MemoryHostActivity ---

    override fun requestCaptureGps(onResult: (LocationLookupHelper.GpsResult?) -> Unit) {
        pendingGpsCallback = onResult
        val fineGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (fineGranted || coarseGranted) {
            executeCaptureGps()
        } else {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    private fun executeCaptureGps() {
        toast(R.string.memory_capturing_gps)
        LocationLookupHelper.fetchCurrentLocationAsync(this) { res ->
            val cb = pendingGpsCallback
            pendingGpsCallback = null
            res.onSuccess { gps ->
                cb?.invoke(gps)
            }.onFailure {
                toast(R.string.memory_gps_failed)
                cb?.invoke(null)
            }
        }
    }

    override fun requestTakePhoto(onResult: (File?) -> Unit) {
        pendingPhotoCallback = onResult
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            launchTakePhotoInternal()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchTakePhotoInternal() {
        try {
            val dir = File(cacheDir, "camera_captures").apply { mkdirs() }
            val photoFile = File(dir, "foto_${System.currentTimeMillis()}.jpg")
            pendingCameraFile = photoFile
            val uri = FileProvider.getUriForFile(
                this,
                "${BuildConfig.APPLICATION_ID}.provider",
                photoFile
            )
            takePictureLauncher.launch(uri)
        } catch (e: Exception) {
            pendingCameraFile = null
            val cb = pendingPhotoCallback
            pendingPhotoCallback = null
            toast(e.localizedMessage ?: "Error")
            cb?.invoke(null)
        }
    }

    override fun requestPickImages(allowMultiple: Boolean, onResult: (List<Uri>) -> Unit) {
        pendingImagesCallback = onResult
        if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)) {
            try {
                val req = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                if (allowMultiple) {
                    pickMultipleImagesLauncher.launch(req)
                } else {
                    pickSingleImageLauncher.launch(req)
                }
                return
            } catch (_: Exception) {
            }
        }
        try {
            pickImagesSafLauncher.launch(arrayOf("image/*"))
        } catch (e: Exception) {
            pendingImagesCallback = null
            toast(e.localizedMessage ?: "Error")
            onResult(emptyList())
        }
    }

    override fun requestPickFiles(onResult: (List<Uri>) -> Unit) {
        pendingFilesCallback = onResult
        try {
            pickFilesLauncher.launch(arrayOf("*/*"))
        } catch (e: Exception) {
            pendingFilesCallback = null
            toast(e.localizedMessage ?: "Error")
            onResult(emptyList())
        }
    }

    override fun requestBluetoothConnectPermission(onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            onResult(true)
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            onResult(true)
            return
        }
        pendingBtPermissionCallback = onResult
        try {
            btConnectPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } catch (_: Exception) {
            pendingBtPermissionCallback = null
            onResult(false)
        }
    }
}
