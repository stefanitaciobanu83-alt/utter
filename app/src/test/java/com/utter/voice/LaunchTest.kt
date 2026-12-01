package com.utter.voice

import android.view.View
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Opens every screen of the app in a simulated phone, so crashes show up in the build. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LaunchTest {

    private fun clickTab(activity: MainActivity, label: String) {
        val root = activity.window.decorView
        fun find(v: View): View? {
            if (v.contentDescription == label && v.isClickable) return v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        find(root)!!.performClick()
    }

    @Test fun opensAllTabs() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.onWindowFocusChanged(true)
        for (tab in listOf("Languages", "Settings", "History", "Home")) clickTab(activity, tab)
        // Settings again with Whisper chosen, so the model list is drawn too.
        Prefs(activity).engine = "whisper"
        clickTab(activity, "Settings")
    }

    private fun findByDesc(root: View, desc: String): View? {
        if (root.contentDescription == desc) return root
        if (root is android.view.ViewGroup) for (i in 0 until root.childCount) findByDesc(root.getChildAt(i), desc)?.let { return it }
        return null
    }

    @Test fun createsKeyboardAndSwitchesLayouts() {
        val service = Robolectric.buildService(UtterKeyboard::class.java).create().get()
        val view = service.onCreateInputView()
        val root = android.widget.FrameLayout(service).apply { addView(view) }
        findByDesc(root, "Letter keyboard")!!.performClick()
        findByDesc(root, "a")!!.performLongClick()       // accent strip
        findByDesc(root, "Shift")!!.performClick()
        findByDesc(root, "q")!!.performClick()
        findByDesc(root, "Numbers and symbols")!!.performClick()
        findByDesc(root, "Letters")!!.performClick()
        findByDesc(root, "Back to voice")!!.performClick()
        checkNotNull(findByDesc(root, "Dictate"))
    }
}
