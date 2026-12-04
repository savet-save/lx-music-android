package cn.toside.music.nativeapp.ui

import android.animation.Animator
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import cn.toside.music.nativeapp.R

/** Navigation destination for the shared local, search, chart and playlist song table. */
open class MusicPageFragment : PageFragment() {
    protected open val playlistDetail = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        FrameLayout(requireContext()).apply {
            tag = "music-page"
            if (playlistDetail) setBackgroundColor((requireActivity() as MainActivity).musicPageSurface())
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        showContent(view as FrameLayout, allowMove = false)
    }

    override fun onResume() {
        super.onResume()
        refreshContent()
    }

    internal fun refreshContent() {
        if (isResumed) (view as? FrameLayout)?.let { showContent(it, allowMove = true) }
    }
    private fun showContent(root: FrameLayout, allowMove: Boolean) {
        val host = requireActivity() as MainActivity
        // Restored stacks from older releases can still hold MusicPageFragment for the detail.
        val detail = playlistDetail || allowMove && host.isCurrentPlaylistPage(this)
        if (detail) root.setBackgroundColor(host.musicPageSurface())
        val content = host.musicPageContent(detail) ?: return
        if (content.parent === root) return
        // A predictive preview may use the parked home renderer, but cannot steal a live view.
        if (content.parent != null && !allowMove) return
        (content.parent as? ViewGroup)?.removeView(content)
        root.removeAllViews(); root.addView(content, FrameLayout.LayoutParams(-1, -1))
    }
    override fun onDestroyView() {
        // The Activity's existing music renderer receives service/search updates across destinations.
        // Detach its views so the next destination can display the latest data without a new request.
        (view as? FrameLayout)?.removeAllViews()
        super.onDestroyView()
    }
}

class PlaylistSongsFragment : MusicPageFragment() {
    override val playlistDetail = true

    override fun onCreateAnimator(transit: Int, enter: Boolean, nextAnim: Int): Animator? {
        if (nextAnim != (if (enter) R.animator.grid_page_enter else R.animator.grid_page_exit)) return null
        val root = view ?: return null
        val host = requireActivity() as MainActivity
        val viewport = host.gridMotionViewport() ?: return null
        val anchor = GridAnchor.from(arguments) ?: return null
        return anchor.animator(root, viewport, host.gridMotionSource(anchor), enter)
    }
}
