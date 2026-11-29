package org.fossify.voicerecorder.adapters

import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import androidx.viewpager.widget.PagerAdapter
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.activities.SimpleActivity
import org.fossify.voicerecorder.fragments.CloudFragment
import org.fossify.voicerecorder.fragments.MyViewPagerFragment
import org.fossify.voicerecorder.fragments.PlayerFragment

class ViewPagerAdapter(
    private val activity: SimpleActivity
) : PagerAdapter() {

    private val fragments = SparseArray<MyViewPagerFragment>()

    override fun instantiateItem(container: ViewGroup, position: Int): Any {
        val layout = when (position) {
            0 -> R.layout.fragment_recorder
            1 -> R.layout.fragment_player
            2 -> R.layout.fragment_cloud
            else -> throw IllegalArgumentException("Invalid position. Count = $count, requested position = $position")
        }

        val view = activity.layoutInflater.inflate(layout, container, false)
        container.addView(view)

        fragments.put(position, view as MyViewPagerFragment)
        return view
    }

    override fun destroyItem(container: ViewGroup, position: Int, item: Any) {
        fragments.remove(position)
        container.removeView(item as View)
    }

    override fun getCount() = 3

    override fun isViewFromObject(view: View, item: Any) = view == item

    fun getFragment(position: Int): MyViewPagerFragment? = fragments[position]

    fun onResume() {
        for (i in 0 until fragments.size()) {
            fragments.valueAt(i).onResume()
        }
    }

    fun onDestroy() {
        for (i in 0 until fragments.size()) {
            fragments.valueAt(i).onDestroy()
        }
    }

    fun finishActMode() {
        (fragments[1] as? PlayerFragment)?.finishActMode()
        (fragments[2] as? CloudFragment)?.finishActMode()
    }

    fun searchTextChanged(text: String) {
        (fragments[1] as? PlayerFragment)?.onSearchTextChanged(text)
        (fragments[2] as? CloudFragment)?.onSearchTextChanged(text)
    }

    fun handleBackPressed(currentPage: Int): Boolean {
        return when (currentPage) {
            1 -> (fragments[1] as? PlayerFragment)?.navigateUpFolder() == true
            2 -> (fragments[2] as? CloudFragment)?.navigateUpFolder() == true
            else -> false
        }
    }
}
