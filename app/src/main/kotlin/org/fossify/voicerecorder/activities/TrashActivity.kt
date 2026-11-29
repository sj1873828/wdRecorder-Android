package org.fossify.voicerecorder.activities

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import androidx.appcompat.widget.SearchView
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.databinding.ActivityTrashBinding
import org.fossify.voicerecorder.extensions.deleteTrashedRecordings
import org.fossify.voicerecorder.extensions.getAllRecordings
import org.fossify.voicerecorder.models.Events
import org.greenrobot.eventbus.EventBus

class TrashActivity : SimpleActivity() {
    private lateinit var binding: ActivityTrashBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTrashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupEdgeToEdge(padBottomSystem = listOf(binding.trashFragmentContainer))
        setupMaterialScrollListener(
            scrollingView = binding.trashContent.trashList,
            topAppBar = binding.trashAppbar
        )
        setupToolbarMenu()
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.trashAppbar, NavigationIcon.Arrow)
        binding.trashContent.trashHolder.onResume()
    }

    override fun onDestroy() {
        binding.trashContent.trashHolder.onDestroy()
        super.onDestroy()
    }

    private fun setupToolbarMenu() {
        val toolbar = binding.trashToolbar
        toolbar.inflateMenu(R.menu.menu_trash)
        setupSearchMenuItem(toolbar.menu)
        toolbar.setOnMenuItemClickListener { item ->
            handleMenuItemClick(item)
        }
    }

    private fun setupSearchMenuItem(menu: Menu) {
        val searchItem = menu.findItem(R.id.trash_search) ?: return
        val searchView = searchItem.actionView as? SearchView ?: return
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                binding.trashContent.trashHolder.onSearchTextChanged(query.orEmpty())
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                binding.trashContent.trashHolder.onSearchTextChanged(newText.orEmpty())
                return true
            }
        })
        searchItem.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean = true

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                binding.trashContent.trashHolder.onSearchTextChanged("")
                return true
            }
        })
    }

    private fun handleMenuItemClick(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.trash_empty -> {
                confirmEmptyTrash()
                true
            }
            else -> false
        }
    }

    private fun confirmEmptyTrash() {
        ensureBackgroundThread {
            val trashed = getAllRecordings(trashed = true)
            runOnUiThread {
                if (trashed.isEmpty()) {
                    toast(org.fossify.commons.R.string.recycle_bin_empty)
                } else {
                    ConfirmationDialog(
                        activity = this,
                        message = "",
                        messageId = org.fossify.commons.R.string.empty_recycle_bin_confirmation,
                        positive = org.fossify.commons.R.string.yes,
                        negative = org.fossify.commons.R.string.no
                    ) {
                        ensureBackgroundThread {
                            deleteTrashedRecordings()
                            runOnUiThread {
                                EventBus.getDefault().post(Events.RecordingTrashUpdated())
                            }
                        }
                    }
                }
            }
        }
    }
}
