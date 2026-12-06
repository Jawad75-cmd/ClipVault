package com.clipvault.android.ui

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.app.AlertDialog
import android.content.ClipData
import android.content.ComponentName
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.ProgressBar
import com.clipvault.android.util.ClipVaultEvents
import android.provider.DocumentsContract
import com.clipvault.android.capture.QuickSaveTileService
import android.view.MotionEvent
import android.graphics.Rect
import android.animation.ValueAnimator
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.content.res.ColorStateList
import android.view.animation.DecelerateInterpolator
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.google.zxing.integration.android.IntentIntegrator
import com.clipvault.android.peer.PeerSyncManager
import com.clipvault.android.peer.PeerSyncForegroundService
import androidx.core.content.ContextCompat
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.clipvault.android.data.Clip
import com.clipvault.android.data.ClipStore
import com.clipvault.android.util.Preferences
import com.clipvault.android.util.ByteSizeFormatter
import java.io.File
import kotlin.concurrent.thread

/** Native Android home: history, pictures, files, trash, and direct device synchronization. */
class MainActivity : Activity() {
    private val themeName get() = Preferences.theme(this)
    private val bg get() = when (themeName) { "light" -> 0xFFF6F4FA.toInt(); "dark" -> 0xFF101218.toInt(); else -> 0xFF0D0B15.toInt() }
    private val panel get() = when(themeName) { "light" -> Color.WHITE; "dark" -> 0xFF1B202A.toInt(); else -> 0xFF1B1729.toInt() }
    private val panelRaised get() = when(themeName) { "light" -> 0xFFEAE6F5.toInt(); "dark" -> 0xFF292F3C.toInt(); else -> 0xFF302747.toInt() }
    private val accent get() = when(themeName) { "light" -> 0xFF7055D9.toInt(); "dark" -> 0xFF7D9AFF.toInt(); else -> 0xFF9479F8.toInt() }
    private val fg get() = if (themeName == "light") 0xFF1F1930.toInt() else Color.WHITE
    private val muted get() = if (themeName == "light") 0xFF746D87.toInt() else 0xFFACA4C3.toInt()
    private val teal = 0xFF38BD8D.toInt()
    private val warning = 0xFFE57387.toInt()
    private fun t(en: String, ar: String) = if (Preferences.language(this) == "ar") ar else en
    private val mainTabs = listOf("Text", "Pictures", "Files")
    private val navigationTabs = mainTabs + "Transfers"
    private val navigationHistory = java.util.ArrayDeque<String>()
    // Keep API-33-only callback types isolated from the Activity's fields (minSdk 26).
    private var systemBackToken: Any? = null
    private var touchCardId: String? = null
    private var touchStartedOnAction = false
    private var gestureHandled = false
    private var dragSelecting = false
    private val dragSelectedIds = mutableSetOf<String>()
    private var reorderIndex = -1

    private var selectionSlot: LinearLayout? = null
    private var selectionBarHost: LinearLayout? = null
    private var selectionBarAnimation: ValueAnimator? = null
    private fun pinnedBackground(isPinned: Boolean, isSelected: Boolean): GradientDrawable {
        if (isSelected) return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            androidx.core.graphics.ColorUtils.blendARGB(panelRaised, accent, if (isPinned) .31f else .21f), panel
        )).apply {
            cornerRadius = dp(15).toFloat()
            setStroke(dp(2), accent)
        }
        val pinned = when (themeName) {
            "light" -> 0xFFE7DBFF.toInt()
            "dark" -> 0xFF35304B.toInt()
            else -> 0xFF34244E.toInt()
        }
        return rounded(if (isPinned) pinned else panel, 15).apply {
            if (isPinned) setStroke(dp(1), accent and 0x00FFFFFF or 0x70000000)
        }
    }
    private var lastMainScreen = "Text"
    private var searchOpen = false
    private lateinit var listHost: LinearLayout
    private lateinit var scrollHost: ScrollView
    private lateinit var pageViewport: FrameLayout
    private data class PageSlide(val viewport: FrameLayout, val outgoing: ScrollView,
                                 val incoming: ScrollView, val direction: Int) {
        var started = false
        var origin: String? = null
        var progress = 0f
        var release: Boolean? = null
        var animator: ValueAnimator? = null
        var restoring = false
        var previousBody: LinearLayout? = null
        var previousList: LinearLayout? = null
        var previousCards: Map<String, LinearLayout> = emptyMap()
        var previousPins: Set<String> = emptySet()
    }
    private var pageSlide: PageSlide? = null
    private var queuedTab: Pair<String, Boolean>? = null
    private var pageHeading: TextView? = null
    private lateinit var searchSlot: FrameLayout
    private var searchButton: View? = null
    private var searchField: EditText? = null
    private var searchShape: FrameLayout? = null
    private var searchAnimation: ValueAnimator? = null
    private var searchProgress = 0f
    private var searchLayer: FrameLayout? = null
    private var searchMorph: GradientDrawable? = null
    private val pageScroll = mutableMapOf<String, Int>()
    private val pageQueries = mutableMapOf<String, String>()
    private var restorePageScroll = 0
    private var navigationAnimation = false
    private var floatingNavigation: View? = null
    private var floatingSelectionNavigation: LinearLayout? = null
    private var selectedCountHeading: TextView? = null
    private var transferHeaderActions: FrameLayout? = null
    private var transferHeaderLeading: FrameLayout? = null
    private var floatingSelectionShown = false
    private var floatingSelectionMotionVersion = 0
    private var committedTab = "Text"
    private val navigationBindings = linkedMapOf<String, (Boolean) -> Unit>()
    private var navigationScrollHidden = false
    private val revealNavigation = Runnable { setNavigationScrollHidden(false) }

    private var scrollToTopButton: FrameLayout? = null
    private var scrollToTopShown = false
    private var scrollToTopAnimator: ValueAnimator? = null

    private fun installScrollToTop(host: FrameLayout) {
        val button = FrameLayout(this).apply {
            contentDescription = t("Back to top", "الرجوع للأعلى")
            background = choiceSurface(true).apply { cornerRadius = dp(20).toFloat() }
            foreground = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(accent and 0x00FFFFFF or 0x33000000),
                null, rounded(Color.WHITE, 20))
            elevation = dp(5).toFloat()
            isClickable = true
            isFocusable = true
            visibility = View.INVISIBLE
            alpha = 0f
            translationY = dp(8).toFloat()
        }
        button.addView(UiIcons(this, "up", accent, glyphScale = .76f),
            FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER))
        button.setOnClickListener { scrollCurrentListToTop() }
        scrollToTopButton = button
        host.addView(button, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM or
            if (Preferences.language(this) == "ar") Gravity.RIGHT else Gravity.LEFT).apply {
            leftMargin = dp(6); rightMargin = dp(6); bottomMargin = dp(8)
        })
        host.post { refreshScrollToTop() }
    }

    private fun positionScrollToTop(bottom: Int) {
        scrollToTopButton?.let { button ->
            val params = button.layoutParams as FrameLayout.LayoutParams
            val nav = floatingNavigation
            val sideRoom = nav?.takeIf { it.width > 0 }?.let { (resources.displayMetrics.widthPixels - it.width) / 2 }
            val safeBottom = if (sideRoom != null && sideRoom < dp(46)) bottom + nav.height + dp(8) else bottom
            if (params.bottomMargin != safeBottom) {
                params.bottomMargin = safeBottom
                button.layoutParams = params
            }
        }
    }

    private fun refreshScrollToTop() {
        val button = scrollToTopButton ?: return
        val show = ::scrollHost.isInitialized && (screen in mainTabs || screen == "Trash") &&
            pageSlide == null && !draggingOrder && !dragSelecting && !settlingReorder &&
            scrollHost.scrollY > maxOf(dp(240), scrollHost.height / 2)
        if (show == scrollToTopShown) return
        scrollToTopShown = show
        button.animate().withEndAction(null).cancel()
        button.isEnabled = show
        if (show) button.visibility = View.VISIBLE
        button.animate().alpha(if (show) 1f else 0f).translationY(if (show) 0f else dp(8).toFloat())
            .setDuration(if (ValueAnimator.areAnimatorsEnabled()) (if (show) 180L else 160L) else 0L)
            .setInterpolator(android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f))
            .withEndAction { if (!scrollToTopShown) button.visibility = View.INVISIBLE }.start()
    }

    private fun scrollCurrentListToTop() {
        if (!::scrollHost.isInitialized || pageSlide != null || draggingOrder || dragSelecting || settlingReorder) return
        val scroll = scrollHost
        scrollToTopAnimator?.cancel()
        scroll.fling(0)
        setNavigationScrollHidden(false)
        if (!ValueAnimator.areAnimatorsEnabled()) {
            scroll.scrollTo(0, 0)
            refreshScrollToTop()
            return
        }
        scrollToTopAnimator = ValueAnimator.ofInt(scroll.scrollY, 0).apply {
            duration = (320L + scroll.scrollY / dp(12).coerceAtLeast(1)).coerceAtMost(650L)
            interpolator = android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)
            addUpdateListener { if (scroll === scrollHost) scroll.scrollTo(0, it.animatedValue as Int) else cancel() }
            start()
        }
    }

    private fun setNavigationScrollHidden(requestedHidden: Boolean) {
        val hidden = requestedHidden && selected.isEmpty()
        if (navigationScrollHidden == hidden) return
        navigationScrollHidden = hidden
        floatingNavigation?.takeIf { !floatingSelectionShown }?.apply {
            isEnabled = !hidden
            animate().translationY(if (hidden) (height + dp(24)).toFloat() else 0f)
                .alpha(if (hidden) 0f else 1f)
                .setDuration(if (ValueAnimator.areAnimatorsEnabled()) 180 else 0)
                .setInterpolator(android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)).start()
        }
        transfersOverlay?.setScrollHidden(hidden)
    }

    private fun commitNavigationTab() {
        committedTab = screen
        navigationBindings.forEach { (id, bind) -> bind(id == committedTab) }
        (floatingNavigation as? FloatingTabBar)?.selectTab(committedTab)
    }
    private val visibleCards = mutableMapOf<String, LinearLayout>()
    private val pinnedVisibleIds = mutableSetOf<String>()
    private var longPressTask: Runnable? = null
    private var longPressItem: String? = null
    private var selectArmed = false
    private var draggingOrder = false
    private var dragSourceId: String? = null
    private var dragSourceView: LinearLayout? = null
    private var dragOriginY = 0f
    private var dragTargetId: String? = null
    private var reorderHoldTask: Runnable? = null
    private var reorderScrollPointer = -1
    private var reorderScrollY = 0f
    private var consumeReorderTail = false
    private var reorderMarker: GradientDrawable? = null
    private var settlingReorder = false
    private var pullDistance = 0f
    private var pullGesture = false
    private lateinit var pullIndicator: LinearLayout
    private lateinit var pullTitle: TextView
    private lateinit var pullDial: RefreshDial
    private var refreshPulse: ValueAnimator? = null
    private var pullHeightAnimator: ValueAnimator? = null
    private var refreshing = false
    private var refreshingPending = 0
    private var refreshStartedAt = 0L
    private var refreshCompletionScheduled = false
    private val refreshOperation = OperationState()
    private val refreshSession get() = refreshOperation.generation
    private val historyWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val mediaWorker = java.util.concurrent.Executors.newFixedThreadPool(2)
    private val thumbnails = object : android.util.LruCache<String, android.graphics.Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.allocationByteCount
    }
    @Volatile private var listGeneration = 0
    @Volatile private var historyReadVersion = 0
    private var localRemovalCommits = 0
    private var pendingRemovalRefresh: (() -> Unit)? = null
    private var pendingHistory: java.util.concurrent.Future<*>? = null
    private data class TextPage(val scroll: ScrollView, val body: LinearLayout,
        val list: LinearLayout, val cards: Map<String, LinearLayout>, val pins: Set<String>, val revision: Long)
    private var cachedTextPage: TextPage? = null
    private var historyRevision = 0L
    private var loadedHistoryGeneration = -1
    /** Models and Views stay bounded; the remainder is pixel metadata only. */
    private class HistoryPage(val host: LinearLayout, val kind: String, val deleted: Boolean,
                              val query: String, val total: Int, val heights: HeightIndex) {
        var range = IntRange.EMPTY
        var loading = false
        var binding = 0
        var bindingScroll = 0
        var bindingAnchor: HeightIndex.Anchor? = null
        val cards = linkedMapOf<String, LinearLayout>()
        val recycled = java.util.ArrayDeque<LinearLayout>()
        var top: View? = null
        var bottom: View? = null
    }
    private val historyMediaRequests = java.util.WeakHashMap<LinearLayout,Clip>()
    private var historyMediaInFlight = 0

    /** A rapid fling cannot retain thousands of offscreen thumbnail/size callbacks. */
    private fun updateHistoryMedia(scroll: ScrollView) {
        if (!uiAlive() || scroll !== scrollHost || !::listHost.isInitialized || scroll.height <= 0) return
        val top = scroll.scrollY-listHost.top-scroll.height/2
        val bottom = scroll.scrollY-listHost.top+scroll.height*3/2
        for (card in visibleCards.values) {
            if (historyMediaInFlight >= 24) break
            val clip = card.tag as? Clip ?: continue
            if (clip.kind == "Text" || card.height == 0 || card.bottom < top || card.top > bottom || historyMediaRequests[card] === clip) continue
            val size = card.findViewWithTag<TextView>("history-size")
            val image = card.findViewWithTag<ImageView>("history-thumbnail")
            if (size == null && image == null) continue
            historyMediaRequests[card] = clip
            historyMediaInFlight++
            mediaWorker.execute {
                val result = runCatching {
                    val file = clip.path?.let(::File)
                    val bytes = when {
                        file == null -> 0L
                        file.isDirectory -> file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                        else -> file.length()
                    }
                    val cachedBitmap = clip.path?.let { thumbnails.get(it) }
                    val bitmap = if(image == null || clip.path == null) null else cachedBitmap ?: run {
                        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(clip.path,options)
                        options.inSampleSize = 1
                        while(maxOf(options.outWidth,options.outHeight)/options.inSampleSize > 192) options.inSampleSize *= 2
                        options.inJustDecodeBounds = false
                        BitmapFactory.decodeFile(clip.path,options)?.also { thumbnails.put(clip.path,it) }
                    }
                    Triple(bytes, bitmap, cachedBitmap != null)
                }
                main.post {
                    historyMediaInFlight--
                    if (!uiAlive()) return@post
                    if (card.tag === clip) result.getOrNull()?.let { (bytes,bitmap,fromCache) ->
                        size?.text = human(bytes)
                        size?.visibility = View.VISIBLE
                        if (bitmap != null && fromCache) image?.setImageBitmap(bitmap)
                        else if (bitmap != null) {
                            val transition = android.graphics.drawable.TransitionDrawable(arrayOf(
                                android.graphics.drawable.ColorDrawable(Color.TRANSPARENT),
                                android.graphics.drawable.BitmapDrawable(resources,bitmap)))
                            image?.setImageDrawable(transition)
                            transition.startTransition(180)
                        }
                    }
                    // Fill newly exposed rows as slots become available; no job owns offscreen history models.
                    scrollHost.postOnAnimation { updateHistoryMedia(scrollHost) }
                }
            }
        }
    }

    private var historyGestureClamping = false
    private var historyGestureWaiting = false
    private val historyGestureReleased = object : Runnable {
        override fun run() {
            if (!uiAlive() || !::scrollHost.isInitialized) { historyGestureWaiting=false;return }
            if (draggingOrder || dragSelecting || settlingReorder) {
                main.postDelayed(this,32)
                return
            }
            historyGestureWaiting=false
            requestHistoryWindow(scrollHost)
            drainDeferredItems()
        }
    }

    /** The active row window stays intact until the touch/settling transaction finishes. */
    private fun historyLoadedScrollBounds(scroll: ScrollView): IntRange? {
        val page=scroll.tag as? HistoryPage ?: return null
        if(scroll!==scrollHost || page.host!==listHost || page.cards.isEmpty()) return null
        val first=page.cards.values.minOf { it.top }
        val last=page.cards.values.maxOf { card ->
            card.bottom+(card.layoutParams as LinearLayout.LayoutParams).bottomMargin
        }
        val low=if(page.range.first<=0) 0 else page.host.top+first
        val high=(page.host.top+last-scroll.height).coerceAtLeast(low)
        return low..high
    }

    private fun clampHistoryGestureScroll(scroll: ScrollView): Boolean {
        if(historyGestureClamping || !(draggingOrder || dragSelecting || settlingReorder)) return false
        if(!historyGestureWaiting) {
            historyGestureWaiting=true
            main.postDelayed(historyGestureReleased,32)
        }
        val bounds=historyLoadedScrollBounds(scroll) ?: return false
        val y=scroll.scrollY.coerceIn(bounds)
        if(y==scroll.scrollY) return false
        historyGestureClamping=true
        try { scroll.scrollTo(scroll.scrollX,y) } finally { historyGestureClamping=false }
        return true
    }

    private val selectedPinState = mutableMapOf<String,Boolean>()
    private var requestedSelectedPins: Set<String> = emptySet()
    private var requestedSelectedRevision = -1L
    @Volatile private var selectionPinVersion = 0
    private var pendingSelectedPins: java.util.concurrent.Future<*>? = null

    private fun rememberSelectedPins() {
        selectedPinState.keys.retainAll(selected)
        for(id in selected) if(id !in selectedPinState) {
            (visibleCards[id]?.tag as? Clip)?.let { selectedPinState[id]=it.pinned }
        }
    }

    /** Labels keep their pin knowledge when selected rows leave the recycled window. */
    private fun refreshSelectedPinState() {
        rememberSelectedPins()
        val ids=selected.toSet()
        val revision=historyRevision
        if(ids==requestedSelectedPins && revision==requestedSelectedRevision) return
        requestedSelectedPins=ids;requestedSelectedRevision=revision
        val version=++selectionPinVersion
        pendingSelectedPins?.cancel(false)
        if(ids.isEmpty()) return
        pendingSelectedPins=historyWorker.submit {
            val states=runCatching {
                buildMap<String,Boolean> {
                    ids.chunked(256).forEach { chunk ->
                        if(version!=selectionPinVersion || Thread.currentThread().isInterrupted) return@submit
                        store.readableDatabase.rawQuery("SELECT id,is_pinned FROM clips WHERE id IN (${chunk.joinToString(",") { "?" }})",
                            chunk.toTypedArray()).use { rows ->
                            while(rows.moveToNext()) put(rows.getString(0),rows.getInt(1)==1)
                        }
                    }
                }
            }.getOrNull() ?: return@submit
            main.post {
                if(!uiAlive() || version!=selectionPinVersion || revision!=historyRevision || ids!=selected.toSet()) return@post
                val changed=ids.any { selectedPinState[it] != states[it] }
                selectedPinState.keys.retainAll(ids)
                for(id in ids) selectedPinState[id]=states[id] ?: false
                if(changed) refreshSelectionBar()
            }
        }
    }

    private fun historyPagingBlocked(): Boolean = draggingOrder || dragSelecting || settlingReorder ||
        localRemovalCommits > 0 || removalReflowUntil > android.os.SystemClock.uptimeMillis()

    private fun updateHistoryDates() {
        if (!uiAlive()) return
        val arabic = Preferences.language(this) == "ar"
        val now = System.currentTimeMillis()
        for (card in visibleCards.values) {
            val clip = card.tag as? Clip ?: continue
            val date = card.findViewWithTag<TextView>("history-date") ?: continue
            val text = HistoryDates.format(clip.createdAt, arabic, now)
            if (date.text.toString() != text) date.text = text
        }
    }
    private val historyDateRefresh = object : Runnable {
        override fun run() {
            if (!uiAlive()) return
            updateHistoryDates()
            main.postDelayed(this, HistoryDates.nextDayDelay())
        }
    }
    private val tabCounts = mutableMapOf<String, TextView>()
    private var trashCountBadge: TextView? = null
    private var trashToolbarButton: View? = null
    private var emptyTrashAction: View? = null
    private var transfersOverlay: TransfersOverlay? = null
    private var manualTransferSync = false
    private var dragY = 0f
    private var dragX = 0f
    private val dragScrollLoop = object:Runnable {
        override fun run() {
            if (!draggingOrder) return
            val bounds = IntArray(2)
            scrollHost.getLocationOnScreen(bounds)
            val upper = bounds[1]+dp(65)
            val lower = bounds[1]+scrollHost.height-dp(65)
            if (reorderScrollPointer == -1) {
                if (dragY < upper) scrollHost.scrollBy(0, -dp(13))
                if (dragY > lower) scrollHost.scrollBy(0, dp(13))
            }
            dragSourceView?.translationY = dragY-dragOriginY + scrollHost.scrollY-dragScrollStartY - dp(6)
            showReorderTarget(dragX.toInt(),dragY.toInt())
            main.postDelayed(this, 36)
        }
    }
    private val selectScrollLoop=object:Runnable {
        override fun run() {
            if(!dragSelecting || !::scrollHost.isInitialized)return
            val bounds=IntArray(2);scrollHost.getLocationOnScreen(bounds)
            val upper=bounds[1]+dp(45);val lower=bounds[1]+scrollHost.height-dp(45)
            when {
                dragY<upper -> scrollHost.scrollBy(0,-dp(11))
                dragY>lower -> scrollHost.scrollBy(0,dp(11))
            }
            cardAtScreen(dragX.toInt(),dragY.toInt())?.let {id->
                if(dragSelectedIds.add(id)) {selected.add(id);highlightSelection();refreshSelectionBar()}
            }
            main.postDelayed(this,42L)
        }
    }
    private var dragScrollStartY = 0
    private lateinit var root: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var store: ClipStore
    private var screen = "Text"
    private val searchablePage get() = screen in mainTabs || screen == "Trash" ||
        (screen == "Transfers" && transfersOverlay?.isHistoryPage() == true)
    private var leavingTransfers = false
    private var pendingTransferNavigation: Pair<String, Boolean>? = null
    private val selectionStates = java.util.WeakHashMap<LinearLayout, Boolean>()
    private var search = ""
    private val selected = linkedSetOf<String>()
    private val main = Handler(Looper.getMainLooper())
    private var toastView: View? = null
    private var toastDismiss: Runnable? = null
    private var pointerDownX = 0f
    private var pointerDownY = 0f
    private var gestureFromInput = false
    private val peer by lazy { PeerSyncManager.get(this) }
    private var qrDialog: AlertDialog? = null
    private var pairingInProgress = false
    private var peerRefresh: (() -> Unit)? = null
    private var deviceSyncSummary: TextView? = null

    private fun refreshDeviceSummary() {
        val count = peer.pairedCount()
        deviceSyncSummary?.apply {
            text = if (count > 0) t("$count paired devices", "$count أجهزة مقترنة") else ""
            visibility = if (count > 0) View.VISIBLE else View.GONE
        }
    }
    private val cachedCounts = mutableMapOf<String, Int>()
    private var deferredItemRefresh = false
    private var removalReflowUntil = 0L
    private var removalReflowAnimator: ValueAnimator? = null
    private var removalReflowVersion = 0
    private val refreshAfterItems = Runnable {
        if (uiAlive() && (screen in mainTabs || screen == "Trash") && pageSlide == null &&
            !draggingOrder && !dragSelecting && !settlingReorder && localRemovalCommits == 0) {
            deferredItemRefresh = false
            updateList(when (screen) { "Pictures" -> "Image"; "Files" -> "Files"; "Trash" -> "All"; else -> "Text" },
                screen == "Trash", preserveScroll = true)
        }
    }
    private fun drainDeferredItems() {
        if (!deferredItemRefresh || !uiAlive() || pageSlide != null || draggingOrder ||
            dragSelecting || settlingReorder || localRemovalCommits > 0) return
        main.removeCallbacks(refreshAfterItems)
        main.postDelayed(refreshAfterItems, (removalReflowUntil - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L))
    }
    private val onClipChange: (String) -> Unit = { type ->
        if (uiAlive() && ::root.isInitialized) {
            if (type == "share_import") consumeImportResult()
            if (type == "paired" || type == "peer_result" || type == "device_connection") {
                peerRefresh?.invoke()
                refreshDeviceSummary()
            }
            if (type == "device_paired" && !pairingInProgress) {
                qrDialog?.dismiss()
                showPairingSuccess()
            }
            if (type == "items") {
                historyRevision++
                cachedTextPage = null
                loadedHistoryGeneration = -1
            }
            if (type == "items") {
                deferredItemRefresh = true
                if (!draggingOrder && !dragSelecting && !settlingReorder) {
                if (screen in mainTabs && ::listHost.isInitialized) {
                    deferredItemRefresh = true
                    main.removeCallbacks(refreshAfterItems)
                    if (pageSlide == null) main.postDelayed(refreshAfterItems, 180)
                } else if (screen == "Trash") {
                    updateList("All", true, preserveScroll = true)
                } else {
                    refreshTrashBadge()
                }
                }
            }
            if (type == "transfer_history" || type == "transfer_finished" || type == "sync_activity" || type == "paired") refreshTransfers()
            if (type == "mesh_removed") banner(t("This device was unpaired", "تم إلغاء اقتران هذا الجهاز"))
        }
    }
    private val onTransfer: (ClipVaultEvents.Transfer) -> Unit = { refreshTransfers() }

    private fun installTransfers(host: FrameLayout) {
        transfersOverlay?.dispose()
        val colors = TransfersOverlay.Colors(panel, bg, panelRaised, fg, muted, accent, teal,
            androidx.core.graphics.ColorUtils.blendARGB(panelRaised, accent, .31f))
        transfersOverlay = TransfersOverlay(host, Preferences.language(this) == "ar", colors,
            paired = { peer.pairedCount() > 0 },
            syncing = { manualTransferSync || peer.isSyncing() },
            sync = ::syncFromTransfers,
            stop = peer::stopTransfers,
            navigate = { changeScreen("Transfers") },
            clearHistory = {
                showDevicePrompt("trash", t("Clear transfer history?", "مسح سجل التحويلات؟"),
                    t("This will remove saved transfer records. Your transferred files will not be deleted, and active transfers will continue.",
                        "ستُحذف سجلات النقل المحفوظة فقط. لن تُحذف ملفاتك المنقولة، وستستمر العمليات الجارية."),
                    listOf(t("Clear History", "مسح السجل") to { ClipVaultEvents.clearCompletedHistory() },
                        t("Cancel", "إلغاء") to {}), destructive = true)
            },
            confirmStopAll = {
                showDevicePrompt("stop", t("Stop all transfers?", "إيقاف جميع عمليات النقل؟"),
                    t("Current transfers will be stopped. Saved transfer records and completed files will stay.",
                        "ستتوقف عمليات النقل الجارية. سيبقى السجل والملفات المكتملة محفوظة."),
                    listOf(t("Stop all", "إيقاف الكل") to { peer.stopTransfers(null) }, t("Cancel", "إلغاء") to {}), destructive = true)
            },
            headerActions = { transferHeaderActions },
            leadingHeaderActions = { transferHeaderLeading },
            historyChanged = { history ->
                if (screen == "Transfers") {
                    pageHeading?.text = if (history) t("Transfer history", "سجل النقل") else t("Transfers", "عمليات النقل")
                    transferHeaderLeading?.visibility = if (history) View.VISIBLE else View.GONE
                    searchButton?.visibility = if (history) View.VISIBLE else View.GONE
                    if (history) transfersOverlay?.setHistoryQuery(if (searchOpen) search else "")
                    if (!history && searchOpen) toggleSearchForHistoryExit()
                }
            })
        transfersOverlay?.setStandaloneVisible(screen in mainTabs || screen == "Transfers")
    }

    private fun refreshTransfers() = transfersOverlay?.refresh()

    private fun syncFromTransfers() {
        if (manualTransferSync || peer.isSyncing()) {
            banner(t("Sync is already running", "المزامنة جارية بالفعل"))
            return
        }
        if (peer.pairedCount() == 0) {
            banner(t("Pair a device first", "اربط جهازًا أولًا"))
            return
        }
        if (runCatching { startPeerService() }.isFailure) {
            banner(t("Could not start sync", "تعذّر بدء المزامنة"))
            return
        }
        manualTransferSync = true
        refreshTransfers()
        thread(name = "ClipVaultTransferSync") {
            try {
                val result = peer.retryTransfers()
                main.post {
                    val counts = t("Sent ${result.sent} · Received ${result.received}", "تم إرسال ${result.sent} · تم استقبال ${result.received}")
                    val message = when {
                        result.deferred -> t("Sync is already running; your request is queued", "المزامنة جارية؛ طلبك بانتظار التنفيذ")
                        !result.success -> t("Sync could not finish with every device", "تعذّر إكمال المزامنة مع جميع الأجهزة") +
                            (if (result.sent + result.received > 0) "\n$counts" else "") +
                            "\n" + result.failures.joinToString("\n") { "${it.device}: ${it.reason}" }.ifBlank {
                                result.error ?: t("No response from the paired device", "لا توجد استجابة من الجهاز المقترن")
                            }
                        result.sent + result.received > 0 -> t("Sync finished", "اكتملت المزامنة") + "\n$counts"
                        else -> t("Everything is up to date", "كل شيء محدّث؛ لا توجد تغييرات جديدة")
                    }
                    banner(message, detailed = !result.success)
                }
            } catch (error: Exception) {
                main.post { banner(t("Sync failed. Please try again.", "تعذّرت المزامنة؛ يرجى إعادة المحاولة")) }
            } finally {
                main.post { manualTransferSync = false; refreshTransfers() }
            }
        }
    }

    private var twoFingerSelection = false
    private var selectionScrollPointer = -1
    private var selectionPointer = -1
    private var selectionPointerX = 0f
    private var selectionPointerY = 0f
    private var selectionScrollY = 0f

    private fun handleSelectionScroll(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                twoFingerSelection = false
                selectionScrollPointer = -1
                selectionPointer = event.getPointerId(0)
                selectionPointerX = event.rawX
                selectionPointerY = event.rawY
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val id = longPressItem
                if (!twoFingerSelection) {
                    if (id == null || draggingOrder || pullGesture) return false
                    cancelChildTouch(event)
                    cancelPressTimers()
                    main.removeCallbacks(selectScrollLoop)
                    dragSelecting = false
                    selectArmed = false
                    twoFingerSelection = true
                    if (selected.add(id)) {
                        highlightSelection()
                        refreshSelectionBar()
                    }
                }
                if (selectionScrollPointer == -1 && event.getPointerId(event.actionIndex) != selectionPointer) {
                    selectionScrollPointer = event.getPointerId(event.actionIndex)
                    selectionScrollY = event.getY(event.actionIndex)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!twoFingerSelection) return false
                val index = event.findPointerIndex(selectionScrollPointer)
                if (index >= 0) {
                    val delta = (selectionScrollY - event.getY(index)).toInt()
                    if (delta != 0) {
                        scrollHost.scrollBy(0, delta)
                        selectionScrollY -= delta
                    }
                }
                val primary = event.findPointerIndex(selectionPointer)
                if (primary >= 0) {
                    val x = event.getX(primary) + (event.rawX - event.x)
                    val y = event.getY(primary) + (event.rawY - event.y)
                    val dx = x - selectionPointerX
                    val dy = y - selectionPointerY
                    val distance = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    if (distance >= dp(2)) {
                        val steps = kotlin.math.ceil(distance / dp(8)).toInt()
                        var changed = false
                        for (step in 1..steps) {
                            val fraction = step.toFloat() / steps
                            val id = cardAtScreen((selectionPointerX + dx * fraction).toInt(),
                                (selectionPointerY + dy * fraction).toInt())
                            if (id != null && selected.add(id)) changed = true
                        }
                        selectionPointerX = x
                        selectionPointerY = y
                        if (changed) {
                            highlightSelection()
                            refreshSelectionBar()
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (twoFingerSelection) {
                    val lifted = event.getPointerId(event.actionIndex)
                    if (lifted == selectionScrollPointer) selectionScrollPointer = -1
                    if (lifted == selectionPointer) selectionPointer = -1
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!twoFingerSelection) return false
                twoFingerSelection = false
                selectionScrollPointer = -1
                touchCardId = null
                longPressItem = null
                return true
            }
        }
        return twoFingerSelection
    }

    private fun handleReorderTouch(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) consumeReorderTail = false
        if (consumeReorderTail) return true
        if (!draggingOrder) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> if (reorderScrollPointer == -1) {
                reorderScrollPointer = event.getPointerId(event.actionIndex)
                reorderScrollY = event.getY(event.actionIndex)
            }
            MotionEvent.ACTION_MOVE -> {
                val scroll = event.findPointerIndex(reorderScrollPointer)
                if (scroll >= 0) {
                    val delta = (reorderScrollY - event.getY(scroll)).toInt()
                    scrollHost.scrollBy(0, delta)
                    reorderScrollY -= delta
                }
                val primary = event.findPointerIndex(selectionPointer)
                if (primary >= 0) {
                    dragX = event.getX(primary) + event.rawX - event.x
                    dragY = event.getY(primary) + event.rawY - event.y
                }
                dragSourceView?.translationY = dragY - dragOriginY + scrollHost.scrollY - dragScrollStartY - dp(6)
                showReorderTarget(dragX.toInt(), dragY.toInt())
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val lifted = event.getPointerId(event.actionIndex)
                if (lifted == reorderScrollPointer) reorderScrollPointer = -1
                if (lifted == selectionPointer) {
                    finishReorder()
                    consumeReorderTail = true
                }
            }
            MotionEvent.ACTION_UP -> finishReorder()
            MotionEvent.ACTION_CANCEL -> finishReorder(commit = false)
        }
        return true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        try {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            scrollToTopAnimator?.cancel()
            scrollToTopAnimator = null
        }
        if (settlingReorder) return true
        if (pageSlide == null && !draggingOrder && !dragSelecting &&
            ScrollIndicators.dispatchTouch(event, window.decorView)) {
            cancelPressTimers()
            main.removeCallbacks(selectScrollLoop)
            touchCardId = null; longPressItem = null; selectArmed = false
            return true
        }
        val swipe = pageSlide
        if (swipe?.origin != null && swipe.release == null) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> updatePageSwipe(swipe, event.x)
                MotionEvent.ACTION_UP -> {
                    updatePageSwipe(swipe, event.x)
                    releasePageSwipe(swipe, swipe.progress >= .24f ||
                        (swipe.progress >= .09f && event.eventTime - event.downTime <= 240))
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> releasePageSwipe(swipe, false)
            }
            return true
        }
        if (handleReorderTouch(event) || handleSelectionScroll(event)) return true
        val x = event.rawX.toInt()
        val y = event.rawY.toInt()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerDownX = event.x
                pointerDownY = event.y
                dragX = event.rawX; dragY = event.rawY
                gestureHandled = false; dragSelecting = false; dragSelectedIds.clear()
                val bounds = Rect()
                val focused = currentFocus as? EditText
                gestureFromInput = transfersOverlay?.ownsTouch(x, y) == true ||
                    (floatingNavigation?.visibility == View.VISIBLE && floatingNavigation?.getGlobalVisibleRect(bounds) == true && bounds.contains(x, y)) ||
                    (floatingSelectionNavigation?.visibility == View.VISIBLE && floatingSelectionNavigation?.getGlobalVisibleRect(bounds) == true && bounds.contains(x, y)) ||
                    (focused?.getGlobalVisibleRect(bounds) == true && bounds.contains(x, y))
                cancelPressTimers()
                selectArmed = false; pullGesture = false; pullDistance = 0f
                touchCardId = cardAtScreen(x,y)
                touchStartedOnAction = touchCardId?.let { isActionHit(visibleCards[it],x,y) } ?: false
                longPressItem = if (!touchStartedOnAction) touchCardId else null
                longPressItem?.let { id ->
                    longPressTask = Runnable {
                        if (!isFinishing && !draggingOrder && longPressItem == id) selectArmed = true
                    }.also { main.postDelayed(it,450L) }
                    if (selected.isEmpty() && screen in mainTabs) {
                        reorderHoldTask = Runnable {
                            if (!isFinishing && longPressItem == id && selected.isEmpty() && !dragSelecting) {
                                val now = android.os.SystemClock.uptimeMillis()
                                val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, pointerDownX, pointerDownY, 0)
                                super.dispatchTouchEvent(cancel)
                                cancel.recycle()
                                beginReorder(id, y.toFloat())
                            }
                        }.also { main.postDelayed(it, 1050L) }
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                dragY=event.rawY; dragX=event.rawX
                if (draggingOrder) {
                    dragSourceView?.translationY = dragY-dragOriginY + scrollHost.scrollY-dragScrollStartY - dp(6)
                    showReorderTarget(x,y)
                    return true
                }
                val dx=event.x-pointerDownX
                val dy=event.y-pointerDownY
                if(SelectionGesturePolicy.beginDragSelection(
                    selectArmed,longPressItem!=null,dragSelecting,
                    kotlin.math.max(kotlin.math.abs(dx),kotlin.math.abs(dy)),dp(12).toFloat())) {
                    cancelChildTouch(event)
                    selected.add(longPressItem!!)
                    dragSelectedIds.add(longPressItem!!)
                    dragSelecting=true;gestureHandled=true
                    cancelPressTimers()
                    main.post(selectScrollLoop)
                    highlightSelection();refreshSelectionBar()
                }
                // Normal swipe must remain owned by ScrollView, even while items are selected.
                // Drag-select is entered ONLY after the stationary 450ms long press is armed.
                if (SelectionGesturePolicy.consumeMoveForDragSelection(dragSelecting)) {
                    cardAtScreen(x,y)?.let { id ->
                        if(dragSelectedIds.add(id)) {
                            selected.add(id)
                            highlightSelection();refreshSelectionBar()
                        }
                    }
                    scrollHost.parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                if (!gestureFromInput && !searchOpen && !pullGesture && !refreshing && !selectArmed &&
                    selected.isEmpty() && pageSlide == null && screen in navigationTabs &&
                    kotlin.math.abs(dx) > dp(14) && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.6f &&
                    ValueAnimator.areAnimatorsEnabled() &&
                    Rect().let { bounds ->
                        pageViewport.getGlobalVisibleRect(bounds) &&
                            bounds.contains((event.rawX - dx).toInt(), (event.rawY - dy).toInt())
                    }) {
                    val i = navigationTabs.indexOf(screen)
                    val forward = if (Preferences.language(this) == "ar") dx > 0 else dx < 0
                    val target = navigationTabs.getOrNull(i + if (forward) 1 else -1)
                    if (target != null) {
                        cancelChildTouch(event)
                        touchCardId = null
                        longPressItem = null
                        changeScreen(target, interactive = true)
                        pageSlide?.let { updatePageSwipe(it, event.x) }
                        return true
                    }
                }
                if (kotlin.math.abs(dx)>dp(14) || kotlin.math.abs(dy)>dp(14)) {
                    cancelPressTimers();selectArmed=false;longPressItem=null
                }
                if (screen in mainTabs && !gestureFromInput && !searchOpen && !refreshing && scrollHost.scrollY==0 &&
                    dy>dp(16) && dy>kotlin.math.abs(dx)*1.5f && selected.isEmpty()) pullGesture=true
                if (pullGesture) {
                    pullDistance=dy.coerceAtLeast(0f)
                    updatePullIndicator(pullDistance)
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                cancelPressTimers()
                if (draggingOrder) {finishReorder();return true}
                if (dragSelecting) {
                    main.removeCallbacks(selectScrollLoop)
                    dragSelecting=false;touchCardId=null;gestureHandled=false;return true
                }
                if (pullGesture) {
                    val trigger=pullDistance>=dp(105)
                    if (trigger) refreshAndSync() else resetPullIndicator()
                    touchCardId=null;longPressItem=null;return true
                }
                if (selectArmed && longPressItem!=null) {
                    toggleSelected(longPressItem!!)
                    touchCardId=null;longPressItem=null;selectArmed=false
                    return true
                }
                // In selection mode ALL rows, including pinned and their child views, are selectable.
                if (selected.isNotEmpty() && touchCardId!=null && (screen in mainTabs || screen=="Trash") &&
                    kotlin.math.abs(event.x-pointerDownX)<dp(16) && kotlin.math.abs(event.y-pointerDownY)<dp(16)) {
                    toggleSelected(touchCardId!!)
                    touchCardId=null;return true
                }
                touchCardId=null;longPressItem=null
                val dx=event.x-pointerDownX
                val dy=event.y-pointerDownY
                if (!gestureFromInput && screen in navigationTabs && selected.isEmpty() && kotlin.math.abs(dx)>dp(85) &&
                    kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.6f) {
                    val i=navigationTabs.indexOf(screen)
                    val forward = if (Preferences.language(this) == "ar") dx > 0 else dx < 0
                    val next = (i + if (forward) 1 else -1).coerceIn(navigationTabs.indices)
                    if(i!=next) {changeScreen(navigationTabs[next]);return true}
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelPressTimers()
                if(draggingOrder)finishReorder(commit=false)
                if(pullGesture)resetPullIndicator()
                main.removeCallbacks(selectScrollLoop)
                touchCardId=null;longPressItem=null;selectArmed=false;dragSelecting=false
            }
        }
        return super.dispatchTouchEvent(event)
        } finally {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
                main.post { drainDeferredItems() }
        }
    }

    private fun cancelChildTouch(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    private fun cardAtScreen(x:Int,y:Int):String? {
        if ((screen !in mainTabs && screen!="Trash") || gestureFromInput) return null
        val bounds=Rect()
        return visibleCards.entries.firstOrNull { (_,card) ->
            card.getGlobalVisibleRect(bounds) && bounds.contains(x,y)
        }?.key
    }

    private fun toggleSelected(id:String) {
        if(!selected.add(id)) selected.remove(id)
        highlightSelection();refreshSelectionBar()
    }

    private fun cancelPressTimers() {
        longPressTask?.let { main.removeCallbacks(it) }
        longPressTask = null
        reorderHoldTask?.let(main::removeCallbacks)
        reorderHoldTask = null
    }

    private fun isActionHit(card: View?, x: Int, y: Int): Boolean {
        if (card !is ViewGroup) return false
        val bounds = Rect()
        fun check(v: View): Boolean {
            if (v.isClickable && v !== card && v.getGlobalVisibleRect(bounds) && bounds.contains(x,y)) return true
            return (v as? ViewGroup)?.let { group -> (0 until group.childCount).any { check(group.getChildAt(it)) } } ?: false
        }
        return (0 until card.childCount).any { check(card.getChildAt(it)) }
    }

    private fun beginReorder(id: String, initialY: Float) {
        val card=visibleCards[id] ?: return
        selectArmed=false;draggingOrder=true;dragSourceId=id;dragSourceView=card
        updateTextDrawingWindow()
        dragOriginY=dragY.takeIf{it!=0f} ?: initialY
        dragScrollStartY=scrollHost.scrollY
        dragTargetId=null
        reorderIndex=visibleCards.keys.filter { (it in pinnedVisibleIds)==(id in pinnedVisibleIds) }.indexOf(id)
        card.elevation=dp(20).toFloat();card.translationZ=dp(18).toFloat()
        card.background = rounded(panelRaised, 15).apply { setStroke(dp(2), accent) }
        card.animate().scaleX(1.035f).scaleY(1.035f).translationY(-dp(6).toFloat()).setDuration(120).start()
        reorderMarker = rounded(accent, 3).also { listHost.overlay.add(it) }
        markReorderSlot(card, card.top)
        val vibrator = getSystemService(android.os.Vibrator::class.java)
        if (vibrator?.hasVibrator() == true) vibrator.vibrate(android.os.VibrationEffect.createOneShot(85, 235))
        body.clipChildren=false;listHost.clipChildren=false
        scrollHost.parent?.requestDisallowInterceptTouchEvent(true)
        main.post(dragScrollLoop)
    }

    /** Move every displaced row by the FULL dragged row height, opening a real drop slot. */
    private fun showReorderTarget(x:Int,y:Int) {
        val source=dragSourceId ?: return
        val sourceView=dragSourceView ?: return
        val siblings=visibleCards.entries.filter { (it.key in pinnedVisibleIds)==(source in pinnedVisibleIds) }
        val from=siblings.indexOfFirst {it.key==source}
        if(from<0 || siblings.size<2)return
        val loc=IntArray(2);listHost.getLocationOnScreen(loc)
        val pointerInList=y-loc[1]
        // Non-translated positions keep the preview stable while rows are animated.
        val centers=siblings.map {it.value.top+it.value.height/2f}
        val destination=ReorderPreviewPolicy.destination(from,pointerInList.toFloat(),centers)
        val destinationView = siblings[destination].value
        val markerY = if (destination > from) destinationView.bottom - sourceView.height else destinationView.top
        markReorderSlot(sourceView, markerY)
        if(destination==reorderIndex)return
        reorderIndex=destination
        dragTargetId=if(destination==from)null else siblings[destination].key
        val margins=(sourceView.layoutParams as? LinearLayout.LayoutParams)
        val fullHeight=sourceView.height+(margins?.topMargin ?: 0)+(margins?.bottomMargin ?: 0)
        siblings.forEachIndexed {index,entry->
            if(entry.key!=source) {
                val offset=ReorderPreviewPolicy.offset(index,from,destination,fullHeight)
                entry.value.animate().cancel()
                entry.value.animate().translationY(offset).setDuration(165L)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
        }
    }

    private fun markReorderSlot(card: View, y: Int) {
        reorderMarker?.setBounds(card.left, y.coerceAtLeast(0), card.right, y.coerceAtLeast(0) + dp(4))
    }

    private fun finishReorder(commit: Boolean = true) {
        reorderScrollPointer = -1
        cancelPressTimers()
        main.removeCallbacks(dragScrollLoop)
        val host = listHost
        val source = dragSourceId
        val target = dragTargetId
        val moving = dragSourceView
        val original = visibleCards.entries.map { it.key to it.value }
        val from = original.indexOfFirst { it.first == source }
        val to = original.indexOfFirst { it.first == target }
        draggingOrder = false
        dragSourceId = null
        dragSourceView = null
        dragTargetId = null
        reorderIndex = -1
        longPressItem = null
        selectArmed = false
        if (moving == null) { drainDeferredItems(); return }

        settlingReorder = true
        val requested = commit && source != null && target != null && source != target && from >= 0 && to >= 0 && from != to
        val destinationChild = original.getOrNull(to)?.second?.let { host.indexOfChild(it) } ?: -1
        var commitFinished = !requested
        var animationFinished = false
        var saved = !requested
        fun finishSettlement() {
            if (!commitFinished || !animationFinished) return
            settlingReorder = false
            if (!uiAlive()) return
            if (!saved || host !== listHost) deferredItemRefresh = true
            drainDeferredItems()
        }
        if (requested) historyWorker.execute {
            val result = runCatching { store.reorderItem(source!!, target!!) }.getOrDefault(false)
            main.post {
                saved = result
                commitFinished = true
                if (!result && uiAlive()) banner(t("Could not reorder item", "تعذر إعادة ترتيب العنصر"))
                finishSettlement()
            }
        }
        val ordered = original.toMutableList()
        if (requested) ordered.add(to, ordered.removeAt(from))

        var top = original.first().second.top
        for ((_, card) in ordered) {
            val margins = card.layoutParams as LinearLayout.LayoutParams
            card.animate().cancel()
            val animation = card.animate().translationY((top - card.top).toFloat()).scaleX(1f).scaleY(1f)
                .setDuration(240).setInterpolator(DecelerateInterpolator())
            if (card !== moving) animation.start()
            top += card.height + margins.topMargin + margins.bottomMargin
        }
        moving.animate().withEndAction {
            reorderMarker?.let { host.overlay.remove(it) }
            reorderMarker = null
            if (host !== listHost || !host.isAttachedToWindow) {
                animationFinished = true
                finishSettlement()
                return@withEndAction
            }
            if (requested && destinationChild >= 0) {
                host.removeView(moving)
                host.addView(moving, destinationChild.coerceAtMost(host.childCount))
                visibleCards.clear()
                ordered.forEach { (id, card) -> visibleCards[id] = card }
                restoreHistorySpacers(scrollHost)
            }
            original.forEach { (_, card) ->
                card.translationY = 0f
                card.elevation = 0f
                card.translationZ = 0f
            }
            body.clipChildren = true
            host.clipChildren = true
            highlightSelection()
            animationFinished = true
            finishSettlement()
            androidx.core.view.OneShotPreDrawListener.add(scrollHost) { updateTextDrawingWindow() }
        }.start()
    }

    private fun animatePullHeight(to:Int,durationMs:Long=225L,onFinished:(()->Unit)?=null) {
        if(!::pullIndicator.isInitialized)return
        pullHeightAnimator?.cancel()
        val from=pullIndicator.layoutParams.height
        pullIndicator.visibility=View.VISIBLE
        pullHeightAnimator=ValueAnimator.ofInt(from,to).apply {
            this.duration=durationMs
            interpolator=DecelerateInterpolator()
            addUpdateListener { animation ->
                if(!::pullIndicator.isInitialized)return@addUpdateListener
                pullIndicator.layoutParams=pullIndicator.layoutParams.apply {this.height=animation.animatedValue as Int}
                pullIndicator.alpha=if(to==0) (1f-animation.animatedFraction).coerceIn(0f,1f) else 1f
            }
            addListener(object:AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation:Animator) {
                    if(pullHeightAnimator===animation) {
                        if(to==0)pullIndicator.visibility=View.GONE
                        onFinished?.invoke()
                    }
                }
            })
            start()
        }
    }

    private fun updatePullIndicator(distance:Float) {
        if(!::pullIndicator.isInitialized || refreshing)return
        pullHeightAnimator?.cancel()
        val height=(distance*.44f).toInt().coerceIn(0,dp(66))
        pullIndicator.visibility=View.VISIBLE;pullIndicator.alpha=1f
        pullIndicator.layoutParams=pullIndicator.layoutParams.apply {this.height=height}
        pullTitle.text=if(distance>=dp(105))t("Release to refresh & sync","اترك للتحديث والمزامنة")
            else t("Pull to refresh","اسحب للتحديث")
        pullDial.show((distance / dp(105)).coerceIn(0f, 1f))
    }

    private fun stopPullAnimations() {
        refreshPulse?.cancel()
        refreshPulse = null
        if (::pullDial.isInitialized) pullDial.show(0f)
    }

    private fun resetPullIndicator() {
        pullGesture = false
        pullDistance = 0f
        stopPullAnimations()
        if (::pullIndicator.isInitialized) animatePullHeight(0)
    }

    private fun startPullAnimations() {
        stopPullAnimations()
        refreshPulse = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1150
            repeatCount = ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { pullDial.show(0f, it.animatedValue as Float) }
            start()
        }
    }

    private fun cancelRefreshState() {
        refreshOperation.cancel()
        refreshing = false; refreshingPending = 0; refreshCompletionScheduled = false
        pullGesture = false; pullDistance = 0f
        pullHeightAnimator?.cancel(); pullHeightAnimator = null
        stopPullAnimations()
        if (::pullIndicator.isInitialized) {
            pullIndicator.visibility = View.GONE
            pullIndicator.layoutParams = pullIndicator.layoutParams.apply { height = 0 }
        }
    }

    private fun refreshAndSync() {
        if(refreshing || screen !in mainTabs)return
        refreshing=true;pullGesture=false;pullDistance=0f
        refreshStartedAt=android.os.SystemClock.uptimeMillis()
        refreshCompletionScheduled=false
        val session=refreshOperation.begin()
        pullTitle.text=t("Refreshing & syncing…","جارٍ التحديث والمزامنة…")
        animatePullHeight(dp(62));startPullAnimations()
        updateList(if(screen=="Text")"Text" else if(screen=="Pictures")"Image" else "Files",false)
        val peerReady=Preferences.peerEnabled(this) || peer.pairedCount()>0
        refreshingPending=(if(peerReady)1 else 0)
        if(peerReady)thread(name="ClipVaultPullSync") {
            val result=peer.syncAll()
            main.post {if(session==refreshSession){
                if(!result.success)banner(t("Device sync failed","فشلت مزامنة الأجهزة"))
                completeRefresh()
            }}
        }
        if(refreshingPending==0)main.postDelayed({if(session==refreshSession)completeRefresh()},200L)
    }

    private fun completeRefresh() {
        if(!refreshing)return
        if(refreshingPending>0)refreshingPending--
        if(refreshingPending==0 && !refreshCompletionScheduled) {
            // Very fast refreshes must not cut off the progress sweep halfway through.
            refreshCompletionScheduled=true
            val session=refreshSession
            val elapsed=android.os.SystemClock.uptimeMillis()-refreshStartedAt
            val delay=(1050L-elapsed).coerceAtLeast(0L)
            main.postDelayed({
                if(session!=refreshSession || !refreshing)return@postDelayed
                if (!refreshOperation.finish(session)) return@postDelayed
                refreshing=false
                pullTitle.text=t("Updated","تم التحديث")
                stopPullAnimations()
                pullDial.show(1f)
                if(screen in mainTabs && ::listHost.isInitialized)
                    updateList(if(screen=="Text")"Text" else if(screen=="Pictures")"Image" else "Files",false)
                main.postDelayed({if(session==refreshSession && !refreshing)resetPullIndicator()},400L)
            },delay)
        }
    }

    private fun highlightSelection() { visibleCards.forEach { (id,card) ->
        val checked = id in selected
        val previous = selectionStates.put(card, checked) ?: false
        val background = pinnedBackground(id in pinnedVisibleIds, checked)
        if (previous != checked && ValueAnimator.areAnimatorsEnabled()) {
            card.background = android.graphics.drawable.TransitionDrawable(arrayOf(
                card.background ?: android.graphics.drawable.ColorDrawable(panel), background
            )).apply { isCrossFadeEnabled = true; startTransition(180) }
            android.animation.ObjectAnimator.ofFloat(card, View.TRANSLATION_X,
                dp(if (checked) 2 else -2).toFloat(), 0f).apply {
                duration = 180
                interpolator = android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)
                start()
            }
        } else card.background = background
    } }
    private fun changeScreen(target:String,recordHistory:Boolean=true, interactive: Boolean = false, transferExitComplete: Boolean = false) {
        if (screen == "Transfers" && target !in navigationTabs && target != screen && !transferExitComplete) {
            pendingTransferNavigation = target to recordHistory
            if (!leavingTransfers) {
                leavingTransfers = true
                val leave = {
                    leavingTransfers = false
                    val next = pendingTransferNavigation
                    pendingTransferNavigation = null
                    if (!isFinishing && !isDestroyed && next != null)
                        changeScreen(next.first, next.second, transferExitComplete = true)
                }
                if (transfersOverlay?.animatePageExit(leave) != true) leave()
            }
            return
        }
        if (pageSlide != null && target in navigationTabs) {
            queuedTab = if (screen == target) null else target to recordHistory
            return
        }
        if(screen==target)return
        val previousIndex = navigationTabs.indexOf(screen)
        val targetIndex = navigationTabs.indexOf(target)
        val mainTabChange = previousIndex >= 0 && targetIndex >= 0
        val outgoing = if (mainTabChange && android.animation.ValueAnimator.areAnimatorsEnabled())
            scrollHost else null
        stopRemovalReflow()
        val origin = screen
        val previousBody = body
        val previousList = if (::listHost.isInitialized) listHost else null
        val previousCards = visibleCards.toMap()
        val previousPins = pinnedVisibleIds.toSet()
        // Every reusable navigation shell must own both controls, even if it
        // was first built on Transfers, where they start hidden.
        val reuseMainShell = mainTabChange && !searchOpen && searchAnimation == null &&
            searchButton != null && floatingSelectionNavigation != null
        if (!mainTabChange || outgoing == null) committedTab = target
        if (recordHistory && !interactive) recordPageHistory(origin)
        pageScroll[screen] = scrollHost.scrollY
        if(screen in mainTabs) {
            lastMainScreen=screen
            pageQueries[screen] = search
        }
        if (origin == "Text" && !searchOpen && loadedHistoryGeneration == listGeneration && visibleCards.size <= 500) {
            // Keep the measured Text surface until an actual content/style change.
            for (id in selected) visibleCards[id]?.let { card ->
                card.background = pinnedBackground(id in pinnedVisibleIds, false)
                selectionStates[card] = false
            }
            cachedTextPage = TextPage(scrollHost, body, listHost, previousCards, previousPins, historyRevision)
        }
        if (searchOpen) hideSearchKeyboard()
        screen=target;selected.clear();search=pageQueries[target].orEmpty();searchOpen=false
        restorePageScroll = pageScroll[target] ?: 0
        navigationAnimation = true
        cancelPressTimers();pullGesture=false;draggingOrder=false
        refreshing=false;refreshingPending=0
        stopPullAnimations()
        if (reuseMainShell) renderMainPage() else render()
        if (outgoing != null) {
            val rtl = Preferences.language(this) == "ar"
            val direction = if ((targetIndex > previousIndex) != rtl) 1 else -1
            (outgoing.parent as? ViewGroup)?.removeView(outgoing)
            outgoing.background = android.graphics.drawable.ColorDrawable(bg)
            scrollHost.visibility = View.INVISIBLE
            outgoing.layout(0, 0, outgoing.measuredWidth, outgoing.measuredHeight)
            pageViewport.overlay.add(outgoing)
            pageSlide = PageSlide(pageViewport, outgoing, scrollHost, direction).apply {
                if (interactive) this.origin = origin
                this.previousBody = previousBody
                this.previousList = previousList
                this.previousCards = previousCards
                this.previousPins = previousPins
            }
            refreshScrollToTop()
        } else if (!mainTabChange) {
            body.translationY = dp(5).toFloat()
            body.alpha = .15f
            body.animate().translationY(0f).alpha(1f).setDuration(245)
                .setInterpolator(android.view.animation.PathInterpolator(.2f, .65f, .25f, 1f)).start()
        }
        navigationAnimation = false
    }

    private fun mainPageHeading() = when (screen) {
        "Transfers" -> if (transfersOverlay?.isHistoryPage() == true) t("Transfer history", "سجل النقل") else t("Transfers", "عمليات النقل")
        "Pictures" -> t("Pictures", "الصور")
        "Files" -> t("Saved files", "الملفات المحفوظة")
        else -> t("Clipboard history", "سجل النصوص")
    }

    private fun updateTextDrawingWindow() {
        if (screen != "Text" || !::listHost.isInitialized || !::scrollHost.isInitialized || scrollHost.height <= 0) return
        val allVisible = draggingOrder || settlingReorder || dragSelecting
        val top = scrollHost.scrollY - listHost.top
        val overscan = scrollHost.height / 2
        val bottom = top + scrollHost.height + overscan
        for (card in visibleCards.values) {
            if (card.height <= 0) continue
            // INVISIBLE preserves the exact measured slot and scroll extent. Only
            // offscreen drawing is skipped; every item remains in the real list.
            val shift = if (removalReflowAnimator?.isRunning == true) card.translationY else 0f
            val visible = allVisible || card.bottom + shift >= top - overscan && card.top + shift <= bottom
            val target = if (visible) View.VISIBLE else View.INVISIBLE
            if (card.visibility != target) card.visibility = target
        }
    }

    private fun createPageScroll(): ScrollView {
        val scroll = ScrollView(this).apply {
            setFillViewport(true)
            ScrollIndicators.apply(this, Preferences.language(this@MainActivity) == "ar", muted)
        }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17), dp(3), dp(17), dp(if (screen in mainTabs) 68 else 76))
        }
        scroll.addView(body)
        scroll.setOnScrollChangeListener { _, _, y, _, oldY ->
            if (scroll === scrollHost) {
                if (clampHistoryGestureScroll(scroll)) return@setOnScrollChangeListener
                updateTextDrawingWindow()
                refreshScrollToTop()
                requestHistoryWindow(scroll)
                updateHistoryMedia(scroll)
            }
            if (scroll === scrollHost && screen in mainTabs && pageSlide == null &&
                !draggingOrder && !dragSelecting && selected.isEmpty() && kotlin.math.abs(y - oldY) >= dp(2)) {
                setNavigationScrollHidden(y > oldY && y > dp(12))
                main.removeCallbacks(revealNavigation)
                main.postDelayed(revealNavigation, 750)
            }
        }
        scroll.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
            view.clipBounds = Rect(0, 0, right - left, bottom - top)
        }
        return scroll
    }

    private fun renderMainPage() {
        transferHeaderActions?.visibility = if (screen == "Transfers") View.VISIBLE else View.GONE
        transferHeaderLeading?.visibility = if (screen == "Transfers" && transfersOverlay?.isHistoryPage() == true) View.VISIBLE else View.GONE
        searchButton?.visibility = if (searchablePage) View.VISIBLE else View.GONE
        listGeneration++
        pendingHistory?.cancel(false)
        stopSelectionBarAnimation()
        selectionBarHost?.removeAllViews()
        selectionBarHost?.visibility = View.GONE
        selectionBarHost?.apply { layoutParams = layoutParams.apply { height = 0 } }
        visibleCards.clear()
        pinnedVisibleIds.clear()
        pullIndicator.visibility = View.GONE
        pullIndicator.layoutParams = pullIndicator.layoutParams.apply { height = 0 }
        pageViewport.removeView(scrollHost)
        val cached = if (screen == "Text") cachedTextPage?.takeIf { it.revision == historyRevision } else null
        if (cached != null) {
            cachedTextPage = null
            scrollHost = cached.scroll
            body = cached.body
            listHost = cached.list
            visibleCards.putAll(cached.cards)
            pinnedVisibleIds.addAll(cached.pins)
            loadedHistoryGeneration = listGeneration
            restorePageScroll = 0
            selectionSlot = selectionBarHost
            refreshSelectionBar()
            android.util.Log.d("CVHistory", "Text cached surface restored: ${cached.cards.size} cards")
        } else scrollHost = createPageScroll()
        pageViewport.addView(scrollHost, FrameLayout.LayoutParams(-1, -1))
        pageHeading?.text = mainPageHeading()
        main.removeCallbacks(revealNavigation)
        setNavigationScrollHidden(false)
        if (cached == null) showScreenBody()
        else scrollHost.post {
            updateTextDrawingWindow()
            startPageSlideWhenReady(cached.scroll)
        }
    }

    private fun recordPageHistory(previous: String) {
        if (navigationHistory.peekLast() != previous) navigationHistory.addLast(previous)
        if (navigationHistory.size > 40) navigationHistory.removeFirst()
    }

    private fun updatePageSwipe(slide: PageSlide, x: Float) {
        val width = maxOf(slide.viewport.width, slide.outgoing.width, 1)
        slide.progress = (-(x - pointerDownX) * slide.direction / width).coerceIn(0f, 1f)
        positionPageSlide(slide)
    }

    private fun positionPageSlide(slide: PageSlide) {
        val distance = maxOf(slide.viewport.width, slide.outgoing.width).toFloat() * slide.direction
        slide.outgoing.translationX = -distance * slide.progress
        slide.incoming.translationX = distance * (1f - slide.progress)
    }

    private fun releasePageSwipe(slide: PageSlide, commit: Boolean) {
        slide.release = commit
        if (commit) slide.origin?.let(::recordPageHistory)
        if (slide.incoming.visibility == View.VISIBLE) settlePageSlide(slide, commit)
    }

    private fun settlePageSlide(slide: PageSlide, commit: Boolean) {
        val end = if (commit) 1f else 0f
        slide.animator = ValueAnimator.ofFloat(slide.progress, end).apply {
            duration = (220 * kotlin.math.abs(end - slide.progress)).toLong().coerceAtLeast(80)
            interpolator = android.view.animation.PathInterpolator(.22f, .75f, .25f, 1f)
            addUpdateListener {
                slide.progress = it.animatedValue as Float
                positionPageSlide(slide)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (pageSlide !== slide) return
                    if (commit) finishPageSlide(slide) else restoreCancelledPageSwipe(slide)
                }
            })
            start()
        }
    }

    private fun restoreCancelledPageSwipe(slide: PageSlide) {
        val previous = slide.origin ?: return
        listGeneration++
        pendingHistory?.cancel(false)
        finishPageSlide(slide, continueNavigation = false)
        screen = previous
        transferHeaderActions?.visibility = if (screen == "Transfers") View.VISIBLE else View.GONE
        transferHeaderLeading?.visibility = if (screen == "Transfers" && transfersOverlay?.isHistoryPage() == true) View.VISIBLE else View.GONE
        searchButton?.visibility = if (searchablePage) View.VISIBLE else View.GONE
        search = pageQueries[previous].orEmpty()
        pageViewport.removeView(scrollHost)
        scrollHost = slide.outgoing
        body = slide.previousBody ?: return
        listHost = slide.previousList ?: return
        pageViewport.addView(scrollHost, FrameLayout.LayoutParams(-1, -1))
        visibleCards.clear()
        visibleCards.putAll(slide.previousCards)
        pinnedVisibleIds.clear()
        pinnedVisibleIds.addAll(slide.previousPins)
        pageHeading?.text = mainPageHeading()
        commitNavigationTab()
        deferredItemRefresh = true
        main.removeCallbacks(refreshAfterItems)
        main.postDelayed(refreshAfterItems, 180)
    }

    private fun startPageSlideWhenReady(scroll: ScrollView) {
        updateHistoryDates()
        val slide = pageSlide ?: return
        if (slide.incoming !== scroll || slide.started) return
        slide.started = true
        androidx.core.view.OneShotPreDrawListener.add(slide.viewport) {
            if (pageSlide !== slide) return@add
            val width = slide.viewport.width
            if (width == 0) {
                finishPageSlide(slide)
                return@add
            }
            if (slide.restoring) {
                finishPageSlide(slide)
                return@add
            }
            slide.outgoing.layout(0, 0, width, slide.viewport.height)
            positionPageSlide(slide)
            slide.incoming.visibility = View.VISIBLE
            if (slide.origin == null) settlePageSlide(slide, true)
            else slide.release?.let { settlePageSlide(slide, it) }
        }
    }

    private fun finishPageSlide(slide: PageSlide, continueNavigation: Boolean = true) {
        if (pageSlide !== slide) return
        pageSlide = null
        if (continueNavigation && !slide.restoring) commitNavigationTab()
        slide.animator?.removeAllListeners()
        slide.animator?.cancel()
        slide.outgoing.translationX = 0f
        slide.viewport.overlay.remove(slide.outgoing)
        slide.incoming.translationX = 0f
        slide.incoming.visibility = View.VISIBLE
        refreshScrollToTop()
        val next = queuedTab
        queuedTab = null
        if (continueNavigation && next != null) changeScreen(next.first, next.second)
        else if (continueNavigation && deferredItemRefresh) {
            main.removeCallbacks(refreshAfterItems)
            main.postDelayed(refreshAfterItems, 180)
        }
    }

    private fun navigateBack() {
        if(selected.isNotEmpty()) {
            selected.clear();highlightSelection();refreshSelectionBar();return
        }
        if(searchOpen && searchablePage) {toggleSearch();return}
        if(screen == "Transfers" && transfersOverlay?.closeHistory() == true) return
        if(navigationHistory.isNotEmpty()) {
            val previous=navigationHistory.removeLast()
            changeScreen(previous,recordHistory=false)
        } else if(screen !in mainTabs) {
            changeScreen(lastMainScreen,recordHistory=false)
        } else {
            finish()
        }
    }

    @Deprecated("Legacy Back key on Android 12 and below")
    override fun onBackPressed() { navigateBack() }

    override fun onSaveInstanceState(outState:Bundle) {
        outState.putString("cv_screen",screen)
        outState.putString("cv_share_job", activeShareJobId)
        outState.putBoolean("cv_share_consumed", true)
        pendingExport.snapshot()?.let { pending ->
            outState.putLong("cv_export_operation", pending.operationId)
            outState.putStringArrayList("cv_export_ids", ArrayList(pending.ids))
        }
        outState.putStringArrayList("cv_back_stack",ArrayList(navigationHistory))
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ClipStore.open(this)
        activeShareJobId = savedInstanceState?.getString("cv_share_job")
        savedInstanceState?.getStringArrayList("cv_export_ids")?.let { pendingExport.restore(savedInstanceState.getLong("cv_export_operation"), it) }
        com.clipvault.android.data.TrashCleanupJob.schedule(applicationContext)
        historyWorker.execute { runCatching { store.purgeExpiredTrash() } }
        // Retire old keyboard and periodic-capture preferences on upgrade.
        getSharedPreferences("clipvault_preferences", Context.MODE_PRIVATE).edit()
            .remove("experimental_capture").remove("balanced_capture_consent_v206")
            .remove("capture_enabled").apply()
        window.statusBarColor = bg
        window.navigationBarColor = bg
        screen = savedInstanceState?.getString("cv_screen")
            ?: intent.getStringExtra("screen")?.takeIf { it in listOf("Text", "Pictures", "Files", "Trash", "Settings", "Transfers") } ?: "Text"
        committedTab = screen.takeIf { it in navigationTabs } ?: "Text"
        savedInstanceState?.getStringArrayList("cv_back_stack")?.let { navigationHistory.addAll(it) }
        if(Build.VERSION.SDK_INT>=33) systemBackToken=BackGestureCompat.register(this) {navigateBack()}
        render()
        if (savedInstanceState?.getBoolean("cv_share_consumed") != true) receiveShare(intent)
        receivePairLink(intent)
        if (Preferences.peerEnabled(this)) try { startPeerService() } catch (_: Exception) { }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveShare(intent)
        receivePairLink(intent)
    }
    override fun onResume() {
        super.onResume()
        main.removeCallbacks(historyDateRefresh)
        main.post(historyDateRefresh)
        ClipVaultEvents.listenChange(onClipChange)
        ClipVaultEvents.listenTransfer(onTransfer)
        refreshTransfers()
        if (::root.isInitialized) render()
        consumeImportResult()
    }
    override fun onPause() {
        ScrollIndicators.cancelDrag()
        main.removeCallbacks(historyDateRefresh)
        cancelRefreshState()
        ClipVaultEvents.stopChange(onClipChange)
        ClipVaultEvents.stopTransfer(onTransfer)
        super.onPause()
    }
    override fun onDestroy() {
        cancelRefreshState()
        main.removeCallbacks(refreshAfterItems)
        scrollToTopAnimator?.cancel()
        scrollToTopButton?.animate()?.withEndAction(null)?.cancel()
        stopSelectionBarAnimation()
        cancelPressTimers();main.removeCallbacks(dragScrollLoop);main.removeCallbacks(selectScrollLoop)
        toastDismiss?.let{main.removeCallbacks(it)}
        listGeneration++
        searchAnimation?.removeAllListeners()
        searchAnimation?.cancel()
        clearSearchMorph()
        transfersOverlay?.dispose()
        historyWorker.shutdownNow()
        mediaWorker.shutdownNow()
        thumbnails.evictAll()
        qrDialog=null;peerRefresh=null
        stopPullAnimations()
        if(Build.VERSION.SDK_INT>=33) systemBackToken?.let {BackGestureCompat.unregister(this,it)}
        super.onDestroy()
    }

    private var activeShareJobId: String? = null
    private fun uiAlive() = !isDestroyed && !isFinishing && !historyWorker.isShutdown && !mediaWorker.isShutdown
    private fun consumeImportResult() {
        if (!uiAlive()) return
        val result = com.clipvault.android.util.ApplicationImports.consume(applicationContext, activeShareJobId) ?: return
        activeShareJobId = null
        screen = result.screen
        render()
        banner(t("Saved ${result.saved}/${result.total} items", "تم حفظ ${result.saved}/${result.total} عناصر") + (result.error?.let { " · $it" } ?: ""))
    }
    private fun receiveShare(intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        setIntent(Intent(this, MainActivity::class.java))
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        val uris = if (action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION") val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            listOfNotNull(uri)
        } else {
            @Suppress("DEPRECATION") val many = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            many.orEmpty()
        }
        val sources = mutableListOf<com.clipvault.android.util.ApplicationImports.Source>()
        val errors = mutableListOf<String>()
        // Open descriptors while the incoming URI grant belongs to this Activity;
        // the application job owns their lifetime, including after finish/recreate.
        for (uri in uris) try {
            val name = runCatching { contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } }.getOrNull() ?: "Shared item"
            val mime = contentResolver.getType(uri) ?: intent.type
            val input = contentResolver.openInputStream(uri) ?: error("Cannot open shared item")
            sources.add(com.clipvault.android.util.ApplicationImports.Source(input, name, mime))
        } catch (error: Exception) { errors.add(error.message ?: "Import failed") }
        if (sources.isEmpty() && errors.isEmpty() && text.isNullOrBlank()) return
        activeShareJobId = com.clipvault.android.util.ApplicationImports.submit(applicationContext, sources,
            text.takeIf { uris.isEmpty() }, errors)
        banner(t("Importing…", "جارٍ الاستيراد…"))
    }

    private var clearLanguageTransition: (() -> Unit)? = null
    private var clearThemeTransition: (() -> Unit)? = null

    private fun render(previousLanguageSurface: View? = null, previousThemeSurface: View? = null) {
        if (!uiAlive()) return
        scrollToTopAnimator?.cancel()
        scrollToTopAnimator = null
        scrollToTopButton?.animate()?.withEndAction(null)?.cancel()
        scrollToTopButton = null
        scrollToTopShown = false
        stopRemovalReflow()
        cachedTextPage = null
        loadedHistoryGeneration = -1
        clearThemeTransition?.invoke()
        clearThemeTransition = null
        clearLanguageTransition?.invoke()
        clearLanguageTransition = null
        pageSlide?.let { finishPageSlide(it, continueNavigation = false) }
        settlingReorder = false
        stopSelectionBarAnimation()
        searchAnimation?.removeAllListeners()
        searchAnimation?.cancel()
        clearSearchMorph()
        searchAnimation = null
        searchField = null
        searchShape = null
        searchButton = null
        searchProgress = if (searchOpen) 1f else 0f
        listGeneration++
        pendingHistory?.cancel(false)
        cancelRefreshState()
        refreshCompletionScheduled=false
        pullHeightAnimator?.cancel();pullHeightAnimator=null
        stopPullAnimations()
        visibleCards.clear();pinnedVisibleIds.clear()
        deviceSyncSummary = null
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); layoutDirection = View.LAYOUT_DIRECTION_LTR }
        val overlay = FrameLayout(this)
        main.removeCallbacks(revealNavigation)
        navigationScrollHidden = false
        ScrollIndicators.cancelDrag()
        navigationBindings.clear()
        floatingNavigation = null
        floatingSelectionNavigation = null
        selectedCountHeading = null
        transferHeaderActions = null
        transferHeaderLeading = null
        floatingSelectionShown = false
        floatingSelectionMotionVersion++
        searchLayer = overlay
        overlay.setBackgroundColor(bg)
        overlay.addView(root, FrameLayout.LayoutParams(-1, -1))
        if (previousThemeSurface != null) {
            (previousThemeSurface.parent as? ViewGroup)?.removeView(previousThemeSurface)
            overlay.overlay.add(previousThemeSurface)
            val incoming = root
            val clear = {
                previousThemeSurface.animate().withEndAction(null).cancel()
                overlay.overlay.remove(previousThemeSurface)
                Unit
            }
            clearThemeTransition = clear
            androidx.core.view.OneShotPreDrawListener.add(incoming) {
                if (root === incoming && clearThemeTransition === clear) {
                    previousThemeSurface.animate().alpha(0f).setDuration(220)
                        .setInterpolator(android.view.animation.PathInterpolator(.4f, 0f, .2f, 1f))
                        .withEndAction {
                            if (clearThemeTransition === clear) {
                                clearThemeTransition = null
                                clear()
                            }
                        }.start()
                }
            }
        }
        if (previousLanguageSurface != null) {
            (previousLanguageSurface.parent as? ViewGroup)?.removeView(previousLanguageSurface)
            overlay.overlay.add(previousLanguageSurface)
            val incoming = root
            incoming.translationX = dp(if (Preferences.language(this) == "ar") -8 else 8).toFloat()
            val clear = {
                previousLanguageSurface.animate().withEndAction(null).cancel()
                incoming.animate().cancel()
                incoming.translationX = 0f
                overlay.overlay.remove(previousLanguageSurface)
                Unit
            }
            clearLanguageTransition = clear
            androidx.core.view.OneShotPreDrawListener.add(incoming) {
                if (root === incoming && clearLanguageTransition === clear) {
                    val easing = android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)
                    incoming.animate().translationX(0f).setDuration(180).setInterpolator(easing).start()
                    previousLanguageSurface.animate().alpha(0f).setDuration(180).setInterpolator(easing)
                        .withEndAction {
                            if (clearLanguageTransition === clear) {
                                clearLanguageTransition = null
                                clear()
                            }
                        }.start()
                }
            }
        }
        setContentView(overlay)
        installTransfers(overlay)
        installScrollToTop(overlay)
        window.statusBarColor=bg; window.navigationBarColor=bg
        window.decorView.systemUiVisibility = if (themeName == "light") View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0
        ViewCompat.setOnApplyWindowInsetsListener(root) { view,insets ->
            val bars=insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0,bars.top,0,bars.bottom)
            overlay.setPadding(bars.left, 0, bars.right, 0)
            positionScrollToTop(bars.bottom + dp(8))
            val nav = floatingNavigation
            if (nav == null) {
                if (screen !in mainTabs) {
                    transfersOverlay?.updateBottom(bars.bottom + dp(12))
                    positionScrollToTop(bars.bottom + dp(12))
                }
            } else {
                val params = nav.layoutParams as FrameLayout.LayoutParams
                val bottom = bars.bottom + dp(8)
                if (params.bottomMargin != bottom) {
                    params.bottomMargin = bottom
                    nav.layoutParams = params
                }
            }
            floatingSelectionNavigation?.let { selectionNav ->
                val params = selectionNav.layoutParams as FrameLayout.LayoutParams
                val bottom = bars.bottom + dp(8)
                if (params.bottomMargin != bottom) { params.bottomMargin = bottom; selectionNav.layoutParams = params }
            }
            insets
        }
        ViewCompat.requestApplyInsets(root)
        val header=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(15),dp(10),dp(15),dp(5)) }
        val toolbar=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL }
        val branding=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
        branding.addView(ImageView(this).apply { setImageResource(com.clipvault.android.R.drawable.clipvault_logo); scaleType=ImageView.ScaleType.FIT_CENTER },LinearLayout.LayoutParams(dp(38),dp(38)))
        branding.addView(label("ClipVault",22,fg,true))
        toolbar.addView(branding,LinearLayout.LayoutParams(0,dp(55),1f))
        if (searchablePage || screen in navigationTabs) {
            val button = toolbarIcon("search", t("Search", "بحث")) {}
            button.visibility = if (searchablePage) View.VISIBLE else View.GONE
            button.setOnClickListener { toggleSearch() }
            searchButton = button
            toolbar.addView(button)
        }
        val trash = toolbarIcon("trash", t("Trash", "المحذوفات"), screen == "Trash") {
            changeScreen("Trash")
        }
        trashToolbarButton = trash
        trashCountBadge = addCountBadge(trash, Gravity.RIGHT, dp(1)).also { badge ->
            cachedCounts["Trash"]?.let { bindCountBadge(badge, it) }
        }
        emptyTrashAction = null
        toolbar.addView(trash)
        toolbar.addView(toolbarIcon("settings", t("Settings", "الإعدادات"), screen == "Settings"){changeScreen("Settings")})
        header.addView(toolbar)
        val subTitle=mapOf("Text" to t("Clipboard history","سجل النصوص"), "Pictures" to t("Pictures","الصور"), "Files" to t("Saved files","الملفات المحفوظة"),"Trash" to t("Trash","المحذوفات"),"Settings" to t("Settings","الإعدادات"), "Transfers" to t("Transfers", "عمليات النقل"))[screen] ?: "ClipVault"
        pageHeading = label(subTitle, 19, fg, true)
        val headingRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        transferHeaderLeading = FrameLayout(this).apply { visibility = View.GONE }
        headingRow.addView(transferHeaderLeading, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })
        headingRow.addView(pageHeading, LinearLayout.LayoutParams(0, -2, 1f))
        selectedCountHeading = label("", 12, muted, true).apply {
            visibility = View.GONE
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = rounded(panelRaised, 10)
            setOnClickListener { clearSelectionAfterDelete() }
            contentDescription = t("Clear selection", "إلغاء التحديد")
        }
        headingRow.addView(selectedCountHeading, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(16) })
        transferHeaderActions = FrameLayout(this).apply {
            visibility = if (screen == "Transfers") View.VISIBLE else View.GONE
        }
        headingRow.addView(transferHeaderActions, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        header.addView(headingRow)
        tabCounts.clear()
        searchSlot=FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        header.addView(searchSlot,LinearLayout.LayoutParams(-1, if(searchOpen && searchablePage) dp(54) else 0))
        if (searchOpen && searchablePage) insertSearch()
        root.addView(header)
        pullIndicator = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            visibility = View.GONE
            alpha = 0f
        }
        val refreshCapsule = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), 0, dp(15), 0)
            background = choiceSurface(true).apply { cornerRadius = dp(23).toFloat() }
        }
        pullDial = RefreshDial(this, accent, panelRaised)
        refreshCapsule.addView(pullDial, LinearLayout.LayoutParams(dp(33), dp(33)))
        pullTitle = label(t("Pull to refresh", "اسحب للتحديث"), 12, fg, true)
        refreshCapsule.addView(pullTitle, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
        pullIndicator.addView(refreshCapsule, LinearLayout.LayoutParams(-2, dp(42)))
        root.addView(pullIndicator,LinearLayout.LayoutParams(-1,0).apply {setMargins(dp(16),0,dp(16),0)})
        scrollHost = createPageScroll()
        // Selection actions live outside the ScrollView, so Pin / Trash remain visible.
        selectionBarHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            clipChildren = true
            clipToPadding = true
            setPadding(dp(16), 0, dp(16), 0)
            visibility = View.GONE
        }
        root.addView(selectionBarHost,LinearLayout.LayoutParams(-1,0))
        pageViewport = FrameLayout(this).apply {
            clipChildren = true
            setPadding(0, 0, 0, 0)
            addView(scrollHost, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(pageViewport, LinearLayout.LayoutParams(-1, 0, 1f))
        showScreenBody()
        if (screen in mainTabs || screen == "Transfers") {
            val nav = FloatingTabBar(this, navigationSelectionSurface()).apply {
                background = barSurface(30)
                clipChildren = false
                clipToPadding = false
                elevation = dp(6).toFloat()
                setPadding(dp(5), dp(3), dp(5), dp(3))
                isClickable = true
                layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            }
            for ((id, icon) in listOf("Text" to "text", "Pictures" to "picture", "Files" to "file")) {
                val active = committedTab == id
                val title = when (id) {
                    "Text" -> t("Text", "النصوص")
                    "Pictures" -> t("Pictures", "الصور")
                    else -> t("Files", "الملفات")
                }
                val cell = FrameLayout(this).apply {
                    isSelected = active
                    isFocusable = true
                    contentDescription = title
                    setOnClickListener {
                        if (screen != id) { pressed(this); postDelayed({ if (isAttachedToWindow) changeScreen(id) }, 85) }
                    }
                }
                val stack = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                }
                lateinit var navigationIcon: UiIcons
                lateinit var badge: TextView
                val pictogram = object : FrameLayout(this) {
                    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                        // The counter only uses the space outside the centered icon.
                        val counterSpace = ((measuredWidth - dp(24)) / 2 - dp(1)).coerceAtLeast(0)
                        badge.measure(MeasureSpec.makeMeasureSpec(minOf(counterSpace, dp(32)), MeasureSpec.AT_MOST),
                            MeasureSpec.makeMeasureSpec(dp(14), MeasureSpec.EXACTLY))
                    }
                    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                        super.onLayout(changed, left, top, right, bottom)
                        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
                        val iconSize = dp(24)
                        val x = ((width - iconSize) / 2).coerceAtLeast(0)
                        navigationIcon.layout(x, dp(3), x + iconSize, dp(3) + iconSize)
                        val counterX = if (rtl) x - dp(1) - badge.measuredWidth else x + iconSize + dp(1)
                        badge.layout(counterX, 0, counterX + badge.measuredWidth, badge.measuredHeight)
                    }
                }
                navigationIcon = UiIcons(this, icon, if (active) accent else muted, glyphScale = .78f)
                stack.addView(pictogram, LinearLayout.LayoutParams(-1, dp(27)))
                val caption = label(title, 12, if (active) fg else muted, true).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    includeFontPadding = true
                    setPadding(0, 0, 0, dp(2))
                    setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                }
                badge = label("", 10, if (themeName == "light") Color.WHITE else bg, true).apply {
                    maxWidth = dp(32)
                    gravity = Gravity.CENTER
                    minWidth = dp(18)
                    maxLines = 1
                    includeFontPadding = false
                    textDirection = View.TEXT_DIRECTION_LTR
                    setPadding(0, 0, 0, 0)
                    background = rounded(accent, 9)
                    visibility = View.INVISIBLE
                }
                tabCounts[id] = badge
                cachedCounts[id]?.let { bindCountBadge(badge, it) }
                // Reserve a separate upper-end counter area, mirrored in Arabic.
                pictogram.addView(navigationIcon, FrameLayout.LayoutParams(dp(24), dp(24)))
                pictogram.addView(badge, FrameLayout.LayoutParams(-2, dp(14)))
                stack.addView(caption, LinearLayout.LayoutParams(-1, dp(23)))
                cell.addView(stack, FrameLayout.LayoutParams(-1, -1))
                navigationBindings[id] = { selected ->
                    val changed = cell.isSelected != selected
                    cell.isSelected = selected
                    navigationIcon.tint = if (selected) accent else muted
                    navigationIcon.invalidate()
                    caption.setTextColor(if (selected) fg else muted)
                    if (changed && selected && ValueAnimator.areAnimatorsEnabled()) animateSelectedTab(cell)
                }
                if (active && navigationAnimation && screen == committedTab) animateSelectedTab(cell)
                nav.registerTab(id, cell)
                nav.addView(cell, LinearLayout.LayoutParams(0, dp(50), 1f))
            }
            val transferCell = FrameLayout(this).apply {
                isSelected = committedTab == "Transfers"
            }
            val transferCaption = label(t("Transfers", "النقل"), 12, muted, true).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                includeFontPadding = true
                setPadding(0, 0, 0, dp(2))
                setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }
            transfersOverlay?.attachToNavigation(transferCell, transferCaption, transferCell.isSelected)
            navigationBindings["Transfers"] = { selected ->
                val changed = transferCell.isSelected != selected
                transferCell.isSelected = selected
                transfersOverlay?.setNavigationSelected(selected)
                if (changed && selected && ValueAnimator.areAnimatorsEnabled()) animateSelectedTab(transferCell)
            }
            nav.registerTab("Transfers", transferCell)
            nav.addView(transferCell, LinearLayout.LayoutParams(0, dp(50), 1f))
            nav.selectTab(committedTab, animate = false)
            val cornerInset = if (Build.VERSION.SDK_INT >= 31) window.decorView.rootWindowInsets?.let {
                maxOf(it.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0,
                    it.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0) / 4
            } ?: 0 else 0
            val navMargin = maxOf(dp(16), cornerInset)
            val inset = ViewCompat.getRootWindowInsets(overlay)?.getInsets(WindowInsetsCompat.Type.systemBars())?.bottom ?: 0
            floatingNavigation = nav
            overlay.addView(nav, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                leftMargin = navMargin
                rightMargin = navMargin
                bottomMargin = inset + dp(8)
            })
            nav.addOnLayoutChangeListener { _, _, top, _, _, _, _, _, _ ->
                transfersOverlay?.updateBottom(overlay.height - top + dp(12))
                val barsBottom = ViewCompat.getRootWindowInsets(overlay)?.getInsets(WindowInsetsCompat.Type.systemBars())?.bottom ?: 0
                positionScrollToTop(barsBottom + dp(8))
            }
        }
        if (screen in navigationTabs || screen == "Trash") {
            val selectionNav = object : LinearLayout(this) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val referenceWidth = (resources.displayMetrics.widthPixels * .76f).toInt().coerceAtLeast(dp(304))
                    val width = minOf(MeasureSpec.getSize(widthMeasureSpec), if (screen == "Trash") dp(176) else minOf(dp(360), referenceWidth))
                    super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
                }
            }.apply {
                background = barSurface(30); elevation = dp(6).toFloat()
                setPadding(dp(5), dp(3), dp(5), dp(3))
                isClickable = true; visibility = View.GONE; alpha = 0f
                layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            }
            val inset = ViewCompat.getRootWindowInsets(overlay)?.getInsets(WindowInsetsCompat.Type.systemBars())?.bottom ?: 0
            val params = (floatingNavigation?.layoutParams as? FrameLayout.LayoutParams)?.let { FrameLayout.LayoutParams(it) }
                ?: FrameLayout.LayoutParams(-1, dp(56), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                    leftMargin = dp(16); rightMargin = dp(16); bottomMargin = inset + dp(8)
                }
            floatingSelectionNavigation = selectionNav
            overlay.addView(selectionNav, params)
        }
        refreshSelectionBar()
    }

    private fun animateSelectedTab(view: View) {
        fun scale(property: String) = android.animation.PropertyValuesHolder.ofKeyframe(property,
            android.animation.Keyframe.ofFloat(0f, 1f),
            android.animation.Keyframe.ofFloat(.3f, .920f),
            android.animation.Keyframe.ofFloat(190f / 300f, 1.035f),
            android.animation.Keyframe.ofFloat(1f, 1f))
        android.animation.ObjectAnimator.ofPropertyValuesHolder(view, scale("scaleX"), scale("scaleY")).apply {
            duration = 300L
            interpolator = android.view.animation.LinearInterpolator()
            start()
        }
    }

    private fun insertSearch() {
        val shape = FrameLayout(this).apply { background = choiceSurface(true) }
        val edit = EditText(this).apply {
            hint = if (screen == "Transfers") t("Search transfer history", "ابحث في سجل التحويلات") else t("Search $screen", "بحث")
            setSingleLine()
            setTextColor(fg)
            setHintTextColor(muted)
            textSize = 14f
            background = null
            setPadding(dp(16), 0, dp(16), 0)
            layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            setText(search)
            setSelection(text.length)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    search = s?.toString().orEmpty()
                    if (searchOpen) refreshSearchResults()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        shape.addView(edit, FrameLayout.LayoutParams(-1, -1))
        searchSlot.addView(shape, FrameLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(3) })
        searchShape = shape
        searchField = edit
        applySearchProgress(searchProgress)
    }

    private fun clearSearchMorph() {
        searchMorph?.let { searchLayer?.overlay?.remove(it) }
        searchMorph = null
        searchShape?.background?.alpha = 255
    }

    private fun applySearchProgress(progress: Float) {
        searchProgress = progress
        val shape = searchShape ?: return
        val fieldOpacity = ((progress - .79f) / .21f).coerceIn(0f, 1f)
        searchField?.alpha = fieldOpacity
        val height = (dp(54) * progress).toInt()
        if (searchSlot.layoutParams.height != height) searchSlot.layoutParams = searchSlot.layoutParams.apply { this.height = height }
        val morph = searchMorph ?: return
        val icon = searchButton ?: return
        val layer = searchLayer ?: return
        val position = IntArray(2)
        layer.getLocationInWindow(position)
        val originX = position[0]
        val originY = position[1]
        icon.getLocationInWindow(position)
        val x = position[0] - originX + icon.width / 2f
        val y = position[1] - originY + icon.height / 2f
        searchSlot.getLocationInWindow(position)
        val left = position[0] - originX
        val top = position[1] - originY + dp(3)
        val radius = dp(12)
        fun between(from: Float, to: Int) = (from + (to - from) * progress).toInt()
        morph.setBounds(
            between(x - radius, left), between(y - radius, top),
            between(x + radius, left + searchSlot.width), between(y + radius, top + dp(48))
        )
        morph.cornerRadius = dp(12) + dp(1) * progress
        morph.alpha = (255 * (.55f + .45f * progress) * (1f - fieldOpacity)).toInt()
        // The morph is drawn above the toolbar, outside the zero-height search slot.
        shape.background.alpha = (255 * fieldOpacity).toInt()
    }

    private fun refreshSearchResults() {
        if (screen == "Transfers" && transfersOverlay?.isHistoryPage() == true) {
            transfersOverlay?.setHistoryQuery(if (searchOpen) search else "")
            return
        }
        if (!::listHost.isInitialized || !searchablePage) return
        updateList(when (screen) { "Pictures" -> "Image"; "Files" -> "Files"; "Trash" -> "All"; else -> "Text" }, screen == "Trash")
    }

    private fun hideSearchKeyboard() {
        searchField?.let {
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }
    }

    private fun toggleSearchForHistoryExit() {
        hideSearchKeyboard()
        searchAnimation?.removeAllListeners(); searchAnimation?.cancel(); searchAnimation = null
        searchOpen = false; searchProgress = 0f
        if (::searchSlot.isInitialized) { searchSlot.removeAllViews(); searchSlot.layoutParams.height = 0; searchSlot.requestLayout() }
        searchShape = null; searchField = null; clearSearchMorph()
        transfersOverlay?.setHistoryQuery("")
    }
    private fun toggleSearch() {
        if (!searchablePage) return
        val opening = !searchOpen
        searchOpen = opening
        searchAnimation?.removeAllListeners()
        searchAnimation?.cancel()
        if (opening && searchShape == null) insertSearch()
        if (!opening) hideSearchKeyboard()
        if (searchMorph == null) {
            searchMorph = choiceSurface(true).also { searchLayer?.overlay?.add(it) }
        }
        applySearchProgress(searchProgress)
        val target = if (opening) 1f else 0f
        searchAnimation = ValueAnimator.ofFloat(searchProgress, target).apply {
            duration = (330 * kotlin.math.abs(target - searchProgress)).toLong().coerceAtLeast(80)
            interpolator = android.view.animation.PathInterpolator(.4f, 0f, .2f, 1f)
            addUpdateListener { applySearchProgress(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    searchAnimation = null
                    clearSearchMorph()
                    if (opening) searchField?.let {
                        it.requestFocus()
                        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                            ?.showSoftInput(it, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                    } else {
                        searchSlot.removeAllViews()
                        searchShape = null
                        searchField = null
                    }
                    if (search.isNotBlank()) refreshSearchResults()
                }
            })
            start()
        }
    }
    private fun showScreenBody() {
        body.removeAllViews()
        if (screen == "Transfers") {
            transfersOverlay?.createPage()?.let {
                body.addView(it, LinearLayout.LayoutParams(-1, 0, 1f))
            }
            scrollHost.post { startPageSlideWhenReady(scrollHost) }
            refreshTrashBadge()
            return
        }
        if(screen=="Settings") {
            renderSettings()
            refreshTrashBadge()
            val offset = restorePageScroll
            restorePageScroll = 0
            scrollHost.post { scrollHost.scrollTo(0, offset) }
            return
        }
        if(screen=="Trash") { renderTrash();return }
        val kind=if(screen=="Pictures")"Image" else if(screen=="Files")"Files" else "Text"
        selectionSlot=selectionBarHost
        refreshSelectionBar()
        listHost=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        body.addView(listHost)
        updateList(kind,false)
    }
    /** Reinstall spacers after an existing local row animation changes child order. */
    private fun restoreHistorySpacers(scroll: ScrollView = scrollHost) {
        val page = scroll.tag as? HistoryPage ?: return
        if (page.range.isEmpty()) return
        val top = page.top ?: return
        val bottom = page.bottom ?: return
        if (page.host === listHost && !page.loading) {
            page.cards.clear()
            page.cards.putAll(visibleCards)
        }
        (top.parent as? ViewGroup)?.removeView(top)
        (bottom.parent as? ViewGroup)?.removeView(bottom)
        top.layoutParams = LinearLayout.LayoutParams(-1,page.heights.offsetOf(page.range.first))
        bottom.layoutParams = LinearLayout.LayoutParams(-1,
            (page.heights.totalHeight-page.heights.offsetOf(page.range.last+1)).coerceAtLeast(0))
        page.host.addView(top,0)
        page.host.addView(bottom)
    }

    private fun requestHistoryWindow(scroll: ScrollView) {
        if (!uiAlive() || scroll !== scrollHost || !::listHost.isInitialized) return
        val page = scroll.tag as? HistoryPage ?: return
        if (page.host !== listHost || page.loading || page.total == 0 || pageSlide != null || historyPagingBlocked()) return
        val range = HistoryWindow(page.heights).range((scroll.scrollY-page.host.top).coerceAtLeast(0),scroll.height)
        if (range == page.range) return
        page.loading = true
        val version = ++historyReadVersion
        val generation = listGeneration
        pendingHistory?.cancel(false)
        pendingHistory = historyWorker.submit {
            val result = runCatching { store.listPage(page.kind,page.deleted,page.query,range.first,range.count()) }
            main.post {
                if (!uiAlive() || scroll !== scrollHost || scroll.tag !== page || version != historyReadVersion || generation != listGeneration) {
                    page.loading = false
                    return@post
                }
                if (historyPagingBlocked() || pageSlide != null) {
                    page.loading = false
                    scroll.postDelayed({ requestHistoryWindow(scroll) },80)
                    return@post
                }
                val visible = page.heights.indexAt((scroll.scrollY-page.host.top).coerceAtLeast(0))
                if (visible !in range) {
                    page.loading = false
                    requestHistoryWindow(scroll)
                    return@post
                }
                val clips = result.getOrNull()
                if (clips == null) {
                    page.loading = false
                    banner(t("Couldn't load history", "تعذر تحميل السجل"))
                } else bindHistoryWindow(scroll,page,range,clips,scroll.scrollY)
            }
        }
    }

    /** Metadata-only lookup keeps the same visible ID anchored when rows arrive above it. */
    private fun historyAnchorPosition(kind: String, deleted: Boolean, query: String, id: String): Int? {
        fun filter(alias: String): Pair<String,Array<String>> {
            val conditions = mutableListOf("$alias.is_deleted=?")
            val args = mutableListOf(if (deleted) "1" else "0")
            when (kind) {
                "All" -> Unit
                "Files" -> conditions.add("$alias.kind IN ('File','Folder')")
                else -> { conditions.add("$alias.kind=?");args.add(kind) }
            }
            if (query.isNotBlank()) {
                conditions.add("$alias.content LIKE ? ESCAPE '\\'")
                args.add("%"+query.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%")
            }
            return conditions.joinToString(" AND ") to args.toTypedArray()
        }
        val (rows,rowArgs) = filter("c")
        val (anchor,anchorArgs) = filter("a")
        return store.readableDatabase.rawQuery("""SELECT (SELECT COUNT(*) FROM clips c WHERE $rows AND
            (c.is_pinned>a.is_pinned OR (c.is_pinned=a.is_pinned AND
            (c.sort_order>a.sort_order OR (c.sort_order=a.sort_order AND
            (c.created_at>a.created_at OR (c.created_at=a.created_at AND c.id<a.id)))))))
            FROM clips a WHERE a.id=? AND $anchor""",rowArgs+arrayOf(id)+anchorArgs)
            .use { if(it.moveToFirst()) it.getInt(0) else null }
    }

    private fun measureHistoryWindow(scroll: ScrollView, page: HistoryPage) {
        if (!uiAlive() || scroll !== scrollHost || scroll.tag !== page || page.host !== listHost || page.range.isEmpty()) return
        val relative = (scroll.scrollY-page.host.top).coerceAtLeast(0)
        val visible = page.cards.values.withIndex().firstOrNull { it.value.bottom > relative }
        val actualAnchor = visible?.let {
            HeightIndex.Anchor(page.range.first+it.index,(relative-it.value.top).coerceAtLeast(0))
        } ?: page.heights.anchorAt(relative)
        val anchor = page.bindingAnchor?.takeIf { kotlin.math.abs(scroll.scrollY-page.bindingScroll) <= dp(4) } ?: actualAnchor
        page.bindingAnchor = null
        var changed = false
        page.cards.values.forEachIndexed { index,card ->
            val position = page.range.first+index
            if (position >= page.total || card.height <= 0) return@forEachIndexed
            val margins = card.layoutParams as LinearLayout.LayoutParams
            if (page.heights.updateHeight(position,card.height+margins.topMargin+margins.bottomMargin) != 0) changed = true
        }
        if (changed) {
            restoreHistorySpacers(scroll)
            val y = page.host.top+page.heights.offsetFor(anchor)
            if (y != scroll.scrollY) scroll.scrollTo(0,y)
        }
        updateTextDrawingWindow()
        refreshScrollToTop()
    }

    private fun bindHistoryWindow(scroll: ScrollView, page: HistoryPage, range: IntRange, clips: List<Clip>, offset: Int,
                                  requestedAnchor: HeightIndex.Anchor? = null) {
        if (scroll !== scrollHost || page.host !== listHost) { page.loading = false; return }
        val host = page.host
        rememberSelectedPins()
        loadedHistoryGeneration = -1
        val token = ++page.binding
        val relative = (offset-host.top).coerceAtLeast(0)
        val previousVisible = page.cards.values.withIndex().firstOrNull { it.value.bottom > relative }
        page.bindingAnchor = requestedAnchor ?: previousVisible?.takeIf { !page.range.isEmpty() }?.let {
            HeightIndex.Anchor(page.range.first+it.index,(relative-it.value.top).coerceAtLeast(0))
        } ?: page.heights.anchorAt(relative)
        page.bindingScroll = offset
        page.range = range
        page.loading = true
        val old = page.cards.toMap()
        val ids = clips.mapTo(hashSetOf()) { it.id }
        host.removeAllViews()
        for ((id,card) in old) if (id !in ids) {
            card.animate().withEndAction(null).cancel()
            card.removeAllViews();card.tag = null
            selectionStates.remove(card)
            page.recycled.addLast(card)
        }
        page.cards.clear()
        visibleCards.clear()
        pinnedVisibleIds.clear()
        val top = View(this)
        val remaining = View(this)
        val bottom = View(this)
        page.top = top;page.bottom = bottom
        host.addView(top,LinearLayout.LayoutParams(-1,if(range.isEmpty())0 else page.heights.offsetOf(range.first)))
        host.addView(remaining,LinearLayout.LayoutParams(-1,if(range.isEmpty())0 else
            page.heights.offsetOf(range.last+1)-page.heights.offsetOf(range.first)))
        host.addView(bottom,LinearLayout.LayoutParams(-1,if(range.isEmpty())0 else
            (page.heights.totalHeight-page.heights.offsetOf(range.last+1)).coerceAtLeast(0)))
        if (clips.isEmpty()) {
            host.removeAllViews()
            if (page.deleted) host.addView(emptyCard(t("Trash is empty","سلة المحذوفات فارغة"),t("Deleted clips appear here.","تظهر العناصر المحذوفة هنا.")))
            else {
                val searching = page.query.isNotBlank()
                val glyph = when (page.kind) { "Image" -> "picture"; "Files", "File", "Folder" -> "file"; else -> "text" }
                val title = if (searching) t("No matching items", "لا توجد نتائج مطابقة") else when (glyph) {
                    "picture" -> t("No pictures yet", "لا توجد صور محفوظة بعد")
                    "file" -> t("No files yet", "لا توجد ملفات محفوظة بعد")
                    else -> t("No text yet", "لا توجد نصوص محفوظة بعد")
                }
                val hint = if (searching) t("Try another search", "جرّب البحث بكلمات أخرى") else when (glyph) {
                    "picture" -> t("Saved and synced pictures will appear here", "ستظهر الصور المحفوظة والمتزامنة هنا")
                    "file" -> t("Saved and synced files will appear here", "ستظهر الملفات المحفوظة والمتزامنة هنا")
                    else -> t("Saved and synced text will appear here", "ستظهر النصوص المحفوظة والمتزامنة هنا")
                }
                val colors = TransfersOverlay.Colors(panel, bg, panelRaised, fg, muted, accent, teal,
                    androidx.core.graphics.ColorUtils.blendARGB(panelRaised, accent, .31f))
                val empty = EmptyContentCard(this, Preferences.language(this) == "ar", colors, glyph, title, hint)
                fun fitEmptySurface() {
                    if (scroll.tag !== page || empty.parent !== host || scroll.height <= 0) return
                    val available = (scroll.height - scroll.paddingTop - scroll.paddingBottom - host.top -
                        ((host.parent as? ViewGroup)?.paddingBottom ?: 0)).coerceAtLeast(dp(160))
                    if (empty.layoutParams.height != available) {
                        empty.layoutParams = (empty.layoutParams as LinearLayout.LayoutParams).apply { height = available }
                    }
                }
                val resize = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitEmptySurface() }
                empty.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(view: View) {
                        scroll.addOnLayoutChangeListener(resize); empty.post { fitEmptySurface() }
                    }
                    override fun onViewDetachedFromWindow(view: View) { scroll.removeOnLayoutChangeListener(resize) }
                })
                host.addView(empty, LinearLayout.LayoutParams(-1, dp(160)))
                empty.post { fitEmptySurface() }
                if (ValueAnimator.areAnimatorsEnabled()) {
                    empty.alpha = 0f; empty.animate().alpha(1f).setDuration(180).start()
                }
            }
            while(page.recycled.size > 16) page.recycled.removeLast()
            page.loading = false
            loadedHistoryGeneration = listGeneration
            startPageSlideWhenReady(scroll)
            return
        }
        var index = 0
        var viewportReady = false
        val firstVisible = page.heights.indexAt((offset-host.top).coerceAtLeast(0))
        val revealAt = (firstVisible-range.first+12).coerceIn(1,clips.size)
        fun reveal() {
            if (viewportReady || index < revealAt) return
            viewportReady = true
            scroll.scrollTo(0,offset)
            startPageSlideWhenReady(scroll)
        }
        fun addBatch() {
            if (!uiAlive() || scroll !== scrollHost || scroll.tag !== page || token != page.binding) return
            if (historyPagingBlocked()) { host.postDelayed({ addBatch() },32);return }
            val started = System.nanoTime()
            var added = 0
            do {
                val clip = clips[index]
                val existing = old[clip.id]?.takeIf { it.tag == clip }
                val recycled = if(existing != null) null else old[clip.id] ?: page.recycled.pollFirst()
                val card = existing ?: (clipCard(clip,page.deleted,recycled) as LinearLayout)
                if(existing != null) {
                    visibleCards[clip.id] = card
                    if(clip.pinned) pinnedVisibleIds.add(clip.id)
                    card.background = pinnedBackground(clip.pinned,clip.id in selected)
                    selectionStates[card] = clip.id in selected
                }
                if(clip.id in selected) selectedPinState[clip.id]=clip.pinned
                card.visibility = View.VISIBLE
                page.cards[clip.id] = card
                host.addView(card,host.indexOfChild(remaining))
                index++;added++
            } while(index < clips.size && added < 8 && System.nanoTime()-started < 3_000_000L)
            val left = if(index == clips.size) 0 else
                page.heights.offsetOf(range.last+1)-page.heights.offsetOf(range.first+index)
            remaining.layoutParams = LinearLayout.LayoutParams(-1,left.coerceAtLeast(0))
            androidx.core.view.OneShotPreDrawListener.add(scroll) {
                if(scroll.tag === page && token == page.binding) { reveal();updateTextDrawingWindow();updateHistoryMedia(scroll) }
            }
            if(index < clips.size) host.postOnAnimation { addBatch() }
            else {
                host.removeView(remaining)
                while(page.recycled.size > 16) page.recycled.removeLast()
                page.loading = false
                loadedHistoryGeneration = listGeneration
                androidx.core.view.OneShotPreDrawListener.add(scroll) {
                    if(scroll.tag === page && token == page.binding) {
                        reveal();measureHistoryWindow(scroll,page)
                        refreshSelectionBar()
                        scroll.post { requestHistoryWindow(scroll) }
                    }
                }
            }
        }
        addBatch()
    }

    private fun updateList(kind: String, deleted: Boolean, preserveScroll: Boolean = false) {
        if (!uiAlive() || !::listHost.isInitialized) return
        if (localRemovalCommits > 0) {
            val expectedHost=listHost;val expectedScreen=screen
            pendingRemovalRefresh={ if(screen==expectedScreen && listHost===expectedHost) updateList(kind,deleted,preserveScroll) }
            return
        }
        val wait=removalReflowUntil-android.os.SystemClock.uptimeMillis()
        if(wait>0) {
            val expectedHost=listHost;val expectedScreen=screen
            main.postDelayed({ if(screen==expectedScreen && listHost===expectedHost) updateList(kind,deleted,preserveScroll) },wait)
            return
        }
        val host=listHost;val scroll=scrollHost
        val previous=scroll.tag as? HistoryPage
        previous?.loading=true
        previous?.let { it.binding++ }
        val offset=if(preserveScroll)scroll.scrollY else restorePageScroll
        restorePageScroll=0
        val query=if(searchOpen)search else ""
        val anchorCard=if(preserveScroll) visibleCards.values.firstOrNull { it.bottom+host.top>offset } else null
        val anchorId=(anchorCard?.tag as? Clip)?.id
        val within=if(anchorCard!=null) offset-host.top-anchorCard.top else 0
        val version=++historyReadVersion
        val generation=listGeneration
        val hostTop=host.top;val viewport=scroll.height
        pendingHistory?.cancel(false)
        pendingHistory=historyWorker.submit {
            val result=runCatching {
                val total=store.countFiltered(kind,deleted,query)
                val same=previous?.takeIf { it.kind==kind && it.deleted==deleted && it.query==query && it.total==total }
                val heights=same?.heights ?: HeightIndex(total,dp(if(kind=="Image")134 else 154))
                val anchorPosition=anchorId?.let { historyAnchorPosition(kind,deleted,query,it) }
                val anchor = anchorPosition?.takeIf { total > 0 }?.let { HeightIndex.Anchor(it.coerceIn(0,total-1),within.coerceAtLeast(0)) }
                val y=if(anchor!=null) hostTop+heights.offsetFor(anchor) else offset
                val range=HistoryWindow(heights).range((y-hostTop).coerceAtLeast(0),viewport)
                val clips=if(range.isEmpty()) emptyList() else store.listPage(kind,deleted,query,range.first,range.count())
                val counts=if(deleted) emptyMap() else mapOf("Text" to store.count("Text"),"Pictures" to store.count("Image"),"Files" to store.count("Files"))
                val trash=store.count("All",deleted=true)
                Triple(HistoryPage(host,kind,deleted,query,total,heights),Triple(range,clips,y to anchor),counts to trash)
            }
            if(version!=historyReadVersion || generation!=listGeneration || Thread.currentThread().isInterrupted) return@submit
            main.post {
                if(!uiAlive() || version!=historyReadVersion || generation!=listGeneration || host!==listHost || scroll!==scrollHost) return@post
                if(historyPagingBlocked()) {
                    previous?.loading=false
                    deferredItemRefresh=true
                    main.postDelayed({ if(host===listHost) updateList(kind,deleted,preserveScroll) },80)
                    return@post
                }
                val loaded=result.getOrNull()
                if(loaded==null) {
                    previous?.loading=false
                    banner(t("Couldn't load history","تعذر تحميل السجل"))
                    return@post
                }
                val(page,rows,countsAndTrash)=loaded
                val(counts,trash)=countsAndTrash
                cachedCounts["Trash"]=trash;cachedCounts.putAll(counts)
                trashCountBadge?.let { bindCountBadge(it,trash) }
                for((tab,count) in counts) tabCounts[tab]?.let { bindCountBadge(it,count) }
                if(previous?.host===host) {
                    page.cards.putAll(visibleCards)
                    page.recycled.addAll(previous.recycled)
                    previous.cards.clear();previous.recycled.clear()
                }
                scroll.tag=page
                bindHistoryWindow(scroll,page,rows.first,rows.second,rows.third.first,rows.third.second)
            }
        }
    }
    private fun addCountBadge(host: FrameLayout, side: Int, inset: Int): TextView =
        label("", 10, if (themeName == "light") Color.WHITE else bg, true).apply {
            gravity = Gravity.CENTER
            minWidth = dp(19)
            maxLines = 1
            includeFontPadding = false
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(dp(4), 0, dp(4), 0)
            background = rounded(accent, 10).apply { setStroke(dp(1), panel) }
            visibility = View.INVISIBLE
            host.addView(this, FrameLayout.LayoutParams(-2, dp(18), Gravity.TOP or side).apply {
                topMargin = dp(3)
                rightMargin = inset
            })
        }

    private fun bindCountBadge(badge: TextView, count: Int) {
        val next = if (count > 999) "999+" else count.toString()
        if (badge.text.toString() != next && badge.isLaidOut && ValueAnimator.areAnimatorsEnabled()) {
            badge.animate().cancel()
            badge.alpha = .55f
            badge.animate().alpha(1f).setDuration(140).start()
        }
        badge.text = next
        badge.contentDescription = t("$count items", "$count عنصر")
        badge.tooltipText = badge.contentDescription
        badge.visibility = View.VISIBLE
    }

    private fun refreshTrashBadge() {
        if (!uiAlive()) return
        val badge = trashCountBadge ?: return
        historyWorker.execute {
            val count = store.count("All", deleted = true)
            main.post {
                cachedCounts["Trash"] = count
                if (badge === trashCountBadge && !isDestroyed) bindCountBadge(badge, count)
            }
        }
    }

    private fun renderTrash() {
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        toolbar.addView(label(t("Items are permanently deleted after 30 days in Trash.",
            "تُحذف العناصر نهائيًا بعد 30 يومًا في السلة."), 13, muted),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
        val empty = LinearLayout(this).apply {
            val title = t("Empty Trash", "إفراغ السلة")
            gravity = Gravity.CENTER_VERTICAL
            background = dangerSurface()
            setPadding(dp(3), 0, dp(12), 0)
            addView(UiIcons(this@MainActivity, "trash", warning), LinearLayout.LayoutParams(dp(32), dp(40)))
            addView(label(title, 12, warning, true))
            contentDescription = title
            setOnClickListener { pressed(this); postDelayed({ if (isAttachedToWindow) confirmDeleteAll(true) }, 95) }
        }
        emptyTrashAction = empty
        toolbar.addView(empty)
        body.addView(toolbar, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(10)
        })
        selectionSlot=selectionBarHost
        refreshSelectionBar()
        listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listHost)
        updateList("All", true)
    }
    /** Repaint selection controls in place. Never recreate the whole Activity on selection. */
    private fun stopSelectionBarAnimation() {
        selectionBarAnimation?.removeAllListeners()
        selectionBarAnimation?.cancel()
        selectionBarAnimation = null
    }

    private fun refreshSelectionBar() {
        refreshSelectedPinState()
        // The legacy top slot stays empty; selection never changes list geometry.
        stopSelectionBarAnimation()
        selectionBarHost?.apply { removeAllViews(); visibility = View.GONE; layoutParams = layoutParams.apply { height = 0 } }
        val active = selected.isNotEmpty() && (screen in mainTabs || screen == "Trash")
        emptyTrashAction?.visibility = View.VISIBLE
        selectedCountHeading?.apply {
            text = t("${selected.size} selected", "${selected.size} محدد")
            val show = active
            animate().withEndAction(null).cancel()
            if (show && (visibility != View.VISIBLE || alpha < 1f)) {
                visibility = View.VISIBLE; alpha = 0f
                animate().alpha(1f).setDuration(if (ValueAnimator.areAnimatorsEnabled()) 180 else 0).start()
            } else if (!show && visibility == View.VISIBLE) {
                animate().alpha(0f).setDuration(if (ValueAnimator.areAnimatorsEnabled()) 160 else 0)
                    .withEndAction { if (selected.isEmpty()) visibility = View.GONE }.start()
            }
        }
        val bar = floatingSelectionNavigation ?: return
        if (active) {
            bar.removeAllViews()
            fun action(title: String, glyph: String, run: () -> Unit) {
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                    contentDescription = title
                    addView(UiIcons(this@MainActivity, glyph, muted, glyphScale = .78f), LinearLayout.LayoutParams(dp(24), dp(27)))
                    addView(label(title, 12, muted, true).apply {
                        gravity = Gravity.CENTER; maxLines = 1
                        setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                        includeFontPadding = true
                        setPadding(0, 0, 0, dp(2))
                    }, LinearLayout.LayoutParams(-1, dp(23)))
                    setOnClickListener { pressed(this); run() }
                }
                bar.addView(cell, LinearLayout.LayoutParams(0, dp(50), 1f))
            }
            if (screen == "Trash") {
                action(t("Restore", "استعادة"), "restore") {
                    val ids = selected.toList()
                    restoreWithAnimation(ids) { ids.forEach { store.setDeleted(it, false) } }
                    clearSelectionAfterDelete()
                }
            } else {
                val allPinned = selected.all { selectedPinState[it] == true }
                action(if (allPinned) t("Unpin", "إلغاء التثبيت") else t("Pin", "تثبيت"), if (allPinned) "pin-off" else "pin") {
                    movePinnedCards(selected.toList())
                }
            }
            action(t("Delete", "حذف"), "trash") { confirmSelectedDelete(screen == "Trash") }
            if (screen != "Trash") {
                action(t("Copy", "نسخ"), "copy") { actOnSelectedClips("copy") }
                if (screen == "Pictures" || screen == "Files") action(t("Download", "تنزيل"), "download") { actOnSelectedClips("download") }
                action(t("Share", "مشاركة"), "share") { actOnSelectedClips("share") }
            }
        }
        if (active == floatingSelectionShown) return
        floatingSelectionShown = active
        val version = ++floatingSelectionMotionVersion
        navigationScrollHidden = false
        val nav = floatingNavigation
        fun animateBar(view: View?, show: Boolean) {
            view ?: return
            view.animate().withEndAction(null).cancel()
            view.isEnabled = show
            view.importantForAccessibility = if (show) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (show) {
                if (view.visibility != View.VISIBLE) { view.alpha = 0f; view.translationY = dp(8).toFloat() }
                view.visibility = View.VISIBLE
            }
            view.animate().alpha(if (show) 1f else 0f).translationY(if (show) 0f else dp(8).toFloat())
                .setDuration(if (ValueAnimator.areAnimatorsEnabled()) 200 else 0)
                .setInterpolator(android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f))
                .withEndAction { if (version == floatingSelectionMotionVersion && !show) view.visibility = View.GONE }.start()
        }
        animateBar(nav, !active)
        animateBar(bar, active)
    }

    private fun movePinnedCards(ids: List<String>) {
        val host = listHost
        val scroll = scrollHost
        val generation = listGeneration
        val kind = when (screen) { "Pictures" -> "Image"; "Files" -> "Files"; else -> "Text" }
        val query = if (searchOpen) search else ""
        clearSelectionAfterDelete()
        settlingReorder = true
        updateTextDrawingWindow()
        historyWorker.execute {
            val result = runCatching {
                val pinned = ids.all { store.get(it)?.pinned == true }
                ids.forEach { id -> if (store.get(id)?.pinned == pinned) store.togglePin(id) }
                // Preserve the established small-list animation; large histories reload one bounded window.
                if (store.countFiltered(kind,query=query) <= 192) store.listPage(kind,query=query,limit=192) else null
            }
            main.post {
                if (isDestroyed || host !== listHost || generation != listGeneration) {
                    settlingReorder = false
                    drainDeferredItems()
                    return@post
                }
                val clips = result.getOrNull()
                if (clips == null || clips.size != visibleCards.size || clips.any { it.id !in visibleCards }) {
                    settlingReorder = false
                    updateList(kind, false, preserveScroll = true)
                    drainDeferredItems()
                    return@post
                }
                val ordered = clips.map { it to visibleCards.getValue(it.id) }
                var top = visibleCards.values.firstOrNull()?.top ?: 0
                val motion = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 420L
                    interpolator = android.view.animation.PathInterpolator(.22f, .72f, .22f, 1f)
                }
                val viewport = Rect()
                val focusId = visibleCards.entries.firstOrNull { (id, card) ->
                    id in ids && card.getGlobalVisibleRect(viewport)
                }?.key ?: ids.firstOrNull()
                val originalScroll = scroll.scrollY
                var targetScroll = originalScroll
                pinnedVisibleIds.clear()
                for ((clip, card) in ordered) {
                    val margins = card.layoutParams as LinearLayout.LayoutParams
                    val destinationTop = top + margins.topMargin
                    val distance = destinationTop - card.top
                    if (clip.id == focusId && (distance != 0 || !clip.pinned)) {
                        val maxScroll = (body.height - scroll.height).coerceAtLeast(0)
                        targetScroll = (if (clip.pinned) host.top + destinationTop - dp(16)
                            else host.top + destinationTop + card.height / 2 - scroll.height / 2).coerceIn(0, maxScroll)
                    }
                    top += card.height + margins.topMargin + margins.bottomMargin
                    if (clip.pinned) pinnedVisibleIds.add(clip.id)
                    card.background = pinnedBackground(clip.pinned, false)
                    bindPinnedBadge(card, clip.pinned)
                    if (clip.id in ids) card.translationZ = dp(6).toFloat()
                    motion.addUpdateListener { card.translationY = distance * (it.animatedValue as Float) }
                }
                if (targetScroll != originalScroll) motion.addUpdateListener {
                    val fraction = it.animatedValue as Float
                    scroll.scrollTo(0, (originalScroll + (targetScroll - originalScroll) * fraction).toInt())
                }
                motion.addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (host === listHost && generation == listGeneration && !isDestroyed) {
                            host.removeAllViews()
                            visibleCards.clear()
                            for ((clip, card) in ordered) {
                                card.translationY = 0f
                                card.translationZ = 0f
                                card.tag = clip
                                host.addView(card)
                                visibleCards[clip.id] = card
                            }
                            (scroll.tag as? HistoryPage)?.let { page ->
                                page.cards.clear()
                                for ((clip,card) in ordered) page.cards[clip.id] = card
                            }
                            restoreHistorySpacers(scroll)
                            settlingReorder = false
                            drainDeferredItems()
                            androidx.core.view.OneShotPreDrawListener.add(scroll) {
                                (scroll.tag as? HistoryPage)?.let { measureHistoryWindow(scroll,it) }
                                updateTextDrawingWindow()
                            }
                        }
                    }
                })
                motion.start()
            }
        }
    }

    private fun confirmDeleteAll(deleted: Boolean) {
        val kind = when (screen) {
            "Pictures" -> "Image"
            "Files" -> "Files"
            else -> "Text"
        }
        showDeleteConfirmation(
            title = if (deleted) t("Empty Trash?", "إفراغ السلة؟")
                else t("Move all items to Trash?", "نقل كل العناصر إلى السلة؟"),
            message = if (deleted) t("Every item in Trash will be permanently deleted.",
                "سيتم حذف كل عناصر السلة نهائيًا.")
            else t("This moves every item on this tab to Trash, including items outside the current search.",
                "سيتم نقل كل عناصر هذا التبويب إلى السلة، بما فيها العناصر خارج نتائج البحث."),
            confirm = if (deleted) t("Empty Trash", "إفراغ السلة") else t("Move All", "نقل الكل")
        ) {
            clearSelectionAfterDelete()
            thread(name = "ClipVaultDeleteAll") {
                if (deleted) store.clearTrash() else store.trashAll(kind)
            }
        }
    }

    private fun confirmSelectedDelete(permanent: Boolean) {
        val ids = selected.toList()
        showDeleteConfirmation(
            title = if (permanent) t("Delete selected items?", "حذف العناصر المحددة؟")
                else t("Move selected items to Trash?", "نقل العناصر المحددة إلى السلة؟"),
            message = if (permanent) t("This permanently deletes the selected items.", "سيتم حذف العناصر المحددة نهائيًا.")
            else t("You can restore the selected items from Trash.", "يمكنك استعادة العناصر المحددة من السلة."),
            confirm = if (permanent) t("Delete Selected", "حذف المحدد") else t("Move to Trash", "نقل إلى السلة")
        ) {
            localRemovalCommits++
            val duration = animateSelectedRemoval(ids, permanent, restoring = false)
            animateRemovalReflow(ids, duration)
            clearSelectionAfterDelete()
            main.postDelayed({
                thread(name = "ClipVaultDeleteSelected") {
                    try { ids.forEach { if (permanent) store.purge(it) else store.setDeleted(it, true) } }
                    finally { main.post { finishLocalRemovalCommit() } }
                }
            }, duration)
        }
    }

    private fun restoreWithAnimation(ids: List<String>, restore: () -> Unit) {
        localRemovalCommits++
        val duration = animateSelectedRemoval(ids, permanent = false, restoring = true)
        animateRemovalReflow(ids, duration)
        main.postDelayed({ thread(name = "ClipVaultRestore") {
            try { restore() } finally { main.post { finishLocalRemovalCommit() } }
        } }, duration)
    }

    private fun finishLocalRemovalCommit() {
        localRemovalCommits = (localRemovalCommits - 1).coerceAtLeast(0)
        if (localRemovalCommits == 0) {
            val refresh = pendingRemovalRefresh
            pendingRemovalRefresh = null
            refresh?.invoke()
            drainDeferredItems()
        }
    }

    private fun stopRemovalReflow() {
        removalReflowVersion++
        removalReflowAnimator?.removeAllListeners()
        removalReflowAnimator?.cancel()
        removalReflowAnimator = null
        visibleCards.values.forEach { it.translationY = 0f }
        removalReflowUntil = 0L
    }

    private fun animateRemovalReflow(ids: List<String>, duration: Long) {
        if (!::listHost.isInitialized || draggingOrder || settlingReorder || pageSlide != null) return
        val host = listHost
        val before = linkedMapOf<String, Int>()
        val viewport = Rect()
        if (!scrollHost.getGlobalVisibleRect(viewport)) return
        val removed = ids.toHashSet()
        val point = IntArray(2)
        // Include offscreen survivors: some will enter the viewport after a large removal.
        for ((id, card) in visibleCards) {
            if (id in removed) continue
            card.getLocationOnScreen(point)
            before[id] = point[1]
        }
        stopRemovalReflow()
        val motionVersion = removalReflowVersion
        for (id in removed) visibleCards.remove(id)?.let { host.removeView(it); pinnedVisibleIds.remove(id) }
        if (!ValueAnimator.areAnimatorsEnabled()) { updateTextDrawingWindow(); return }
        val motionDuration = duration.coerceAtLeast(300L)
        removalReflowUntil = android.os.SystemClock.uptimeMillis() + motionDuration + 100L
        androidx.core.view.OneShotPreDrawListener.add(host) {
            if (listHost !== host || motionVersion != removalReflowVersion) return@add
            val motion = mutableListOf<Pair<LinearLayout, Float>>()
            val overscan = scrollHost.height / 2
            for ((id, oldTop) in before) {
                val card = visibleCards[id] ?: continue
                card.getLocationOnScreen(point)
                val newTop = point[1]
                val displacement = oldTop - newTop
                // Transform only rows whose movement can cross the visible drawing window.
                if (displacement != 0 && minOf(oldTop, newTop) <= viewport.bottom + overscan &&
                    maxOf(oldTop, newTop) + card.height >= viewport.top - overscan) {
                    card.animate().cancel()
                    card.translationY = displacement.toFloat()
                    card.visibility = View.VISIBLE
                    motion.add(card to displacement.toFloat())
                }
            }
            removalReflowAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
                this.duration = motionDuration
                interpolator = android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)
                addUpdateListener { frame ->
                    val remaining = frame.animatedValue as Float
                    for ((card, displacement) in motion) card.translationY = displacement * remaining
                    updateTextDrawingWindow()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (removalReflowAnimator !== animation) return
                        motion.forEach { it.first.translationY = 0f }
                        removalReflowAnimator = null
                        updateTextDrawingWindow()
                    }
                })
            }
            removalReflowAnimator?.start()
        }
    }

    private fun animateSelectedRemoval(ids: List<String>, permanent: Boolean, restoring: Boolean): Long {
        val layer = searchLayer ?: return 0
        val trash = trashToolbarButton
        if (!permanent && !restoring && trash?.isShown != true) return 0
        val origin = IntArray(2)
        layer.getLocationOnScreen(origin)
        val target = IntArray(2)
        trash?.getLocationOnScreen(target)
        val destinationX = (target[0] - origin[0]) + (trash?.width ?: 0) / 2f
        val destinationY = (target[1] - origin[1]) + (trash?.height ?: 0) / 2f
        val location = IntArray(2)
        var animated = 0
        val animationDuration = if (restoring) 490L else 610L
        val stagger = 55L
        for (id in ids) {
            if (animated >= 5) break
            val card = visibleCards[id] ?: continue
            val visible = Rect()
            if (!card.getGlobalVisibleRect(visible) || visible.width() <= 0 || visible.height() <= 0) continue
            card.getLocationOnScreen(location)
            val ratio = minOf(1f, dp(240).toFloat() / maxOf(visible.width(), visible.height()))
            val bitmap = runCatching {
                android.graphics.Bitmap.createBitmap((visible.width() * ratio).toInt().coerceAtLeast(1),
                    (visible.height() * ratio).toInt().coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888).also {
                    android.graphics.Canvas(it).apply {
                        scale(ratio, ratio)
                        translate((location[0] - visible.left).toFloat(), (location[1] - visible.top).toFloat())
                        card.draw(this)
                    }
                }
            }.getOrNull() ?: continue
            val ghost = ImageView(this).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.FIT_XY
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                elevation = dp(18).toFloat()
            }
            layer.addView(ghost, FrameLayout.LayoutParams(visible.width(), visible.height(), Gravity.TOP or Gravity.LEFT))
            ghost.x = (visible.left - origin[0] - layer.paddingLeft).toFloat()
            ghost.y = (visible.top - origin[1] - layer.paddingTop).toFloat()
            val dx = if (permanent || restoring) 0f else destinationX - (visible.exactCenterX() - origin[0])
            val dy = if (restoring) -dp(36).toFloat() else if (permanent) 0f else destinationY - (visible.exactCenterY() - origin[1])
            card.alpha = 0f
            val initialX = ghost.translationX
            val initialY = ghost.translationY
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = animationDuration
                startDelay = animated * stagger
                interpolator = android.view.animation.PathInterpolator(.32f, .06f, .19f, 1f)
                addUpdateListener { frame ->
                    val progress = frame.animatedValue as Float
                    val travel = ((progress - .13f) / .87f).coerceIn(0f, 1f)
                    ghost.scaleX = 1f - (if (restoring) .23f else .94f) * progress
                    ghost.scaleY = ghost.scaleX
                    ghost.translationX = initialX + dx * travel + if (permanent || restoring) 0f else dp(18) * kotlin.math.sin(Math.PI * travel).toFloat()
                    ghost.translationY = initialY + dy * travel
                    ghost.alpha = if (restoring) 1f - progress else (1f - (progress - .74f) / .26f).coerceIn(0f, 1f)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        layer.removeView(ghost)
                        if (!permanent && !restoring && trash?.isAttachedToWindow == true) pressed(trash)
                    }
                })
                start()
            }
            animated++
        }
        return if (animated == 0) 0 else animationDuration + (animated - 1) * stagger
    }

    private fun dangerSurface() = choiceSurface(false).apply {
        colors = intArrayOf(androidx.core.graphics.ColorUtils.blendARGB(panelRaised, warning, .16f), panel)
        setStroke(dp(1), warning and 0x00FFFFFF or 0x76000000)
    }

    private fun trashAction(title: String, click: () -> Unit): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER
        background = dangerSurface()
        addView(UiIcons(this@MainActivity, "trash", warning), LinearLayout.LayoutParams(dp(34), dp(36)))
        addView(label(title, 13, warning, true))
        contentDescription = title
        setOnClickListener { pressed(this); click() }
    }

    private fun clearSelectionAfterDelete() {
        selected.clear()
        highlightSelection()
        refreshSelectionBar()
    }

    private fun showDeleteConfirmation(title: String, message: String, confirm: String, onConfirm: () -> Unit) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            setPadding(dp(20), dp(20), dp(20), dp(16))
        }
        val dialog = AlertDialog.Builder(this, dialogTheme()).setView(content).create()
        content.addView(UiIcons(this, "trash", warning, glyphScale = .72f).apply {
            background = dangerSurface().apply { cornerRadius = dp(19).toFloat() }
        }, LinearLayout.LayoutParams(dp(56), dp(56)))
        content.addView(label(title, 20, fg, true).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        content.addView(label(message, 13, muted).apply {
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        val actions = LinearLayout(this)
        fun button(text: String, destructive: Boolean, click: () -> Unit) = label(text, 13,
            if (destructive) warning else fg, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            minimumHeight = dp(48)
            val surface = if (destructive) dangerSurface() else choiceSurface(false)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x22808080), surface, rounded(Color.WHITE, 12))
            isFocusable = true
            setOnClickListener {
                isEnabled = false
                pressed(this)
                postDelayed({ if (dialog.isShowing) { dialog.dismiss(); click() } }, 95)
            }
        }
        actions.addView(button(t("Cancel", "إلغاء"), false) {}, LinearLayout.LayoutParams(0, -2, 1f)
            .apply { marginEnd = dp(8) })
        actions.addView(button(confirm, true, onConfirm), LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(17) })
        dialog.show()
        styleDialog(dialog)
        dialog.window?.setBackgroundDrawable(choiceSurface(true).apply { cornerRadius = dp(23).toFloat() })
        dialog.window?.setLayout(minOf((resources.displayMetrics.widthPixels * .9f).toInt(), dp(410)), -2)
        revealDesignSurface(content)
    }

    private fun bindPinnedBadge(card: LinearLayout, pinned: Boolean) {
        val badge = card.findViewWithTag<FrameLayout>("pin-badge") ?: return
        badge.getChildAt(0).visibility = View.GONE
        badge.getChildAt(1).visibility = if (pinned) View.VISIBLE else View.GONE
    }

    private fun clipCard(clip:Clip,trashed:Boolean,recycled:LinearLayout?=null):View {
        val card=(recycled ?: LinearLayout(this)).apply{
            animate().withEndAction(null).cancel()
            removeAllViews()
            translationX=0f;translationY=0f;translationZ=0f;elevation=0f;alpha=1f;scaleX=1f;scaleY=1f
            visibility=View.VISIBLE
            orientation=LinearLayout.VERTICAL;setPadding(dp(15),dp(10),dp(15),dp(10))
            background=pinnedBackground(clip.pinned,clip.id in selected)
        }
        card.tag = clip
        visibleCards[clip.id]=card
        selectionStates[card] = clip.id in selected
        if (clip.pinned) pinnedVisibleIds.add(clip.id)
        val arabicCard = Preferences.language(this) == "ar"
        val head=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;layoutDirection=if(arabicCard)View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR}
        val kindBadge = FrameLayout(this).apply { tag = "pin-badge" }
        kindBadge.addView(View(this).apply { visibility = View.GONE }, FrameLayout.LayoutParams(0, 0))
        kindBadge.addView(UiIcons(this, "pin", if (trashed) warning else accent, glyphScale = .85f).apply {
            visibility = if (clip.pinned) View.VISIBLE else View.GONE
            contentDescription = t("Pinned", "مثبت")
        }, FrameLayout.LayoutParams(dp(17), dp(17), Gravity.START or Gravity.CENTER_VERTICAL))
        head.addView(label(HistoryDates.format(clip.createdAt, Preferences.language(this) == "ar"),11,muted).apply {
            tag = "history-date"
            textDirection = View.TEXT_DIRECTION_LTR
            textAlignment = View.TEXT_ALIGNMENT_GRAVITY
            gravity = (if (arabicCard) Gravity.RIGHT else Gravity.LEFT) or Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, dp(27), 1f))
        head.addView(kindBadge, LinearLayout.LayoutParams(dp(20), dp(27)))
        var sizeBadge: TextView? = null
        if(clip.kind!="Text") {
            val size = label("", 11, fg, true).apply {
                gravity = Gravity.CENTER
                textDirection = View.TEXT_DIRECTION_LTR
                maxLines = 1
                includeFontPadding = false
                setPadding(dp(8), 0, dp(8), 0)
                background = choiceSurface(true).apply { cornerRadius = dp(8).toFloat() }
                visibility = View.GONE
            }
            sizeBadge = size
            size.tag = "history-size"
        }
        card.addView(head)
        val contentRow=LinearLayout(this).apply {orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;layoutDirection=if(arabicCard)View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR}
        if (clip.kind == "File" || clip.kind == "Folder") {
            contentRow.layoutDirection = if (Preferences.language(this) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            val fileIcon = FileTypeIcons.forName(clip.content, clip.kind == "Folder")
            contentRow.addView(FrameLayout(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                    fileIcon.color, androidx.core.graphics.ColorUtils.blendARGB(fileIcon.color, Color.BLACK, .16f))).apply {
                    cornerRadius = dp(10).toFloat()
                }
                addView(UiIcons(this@MainActivity, fileIcon.icon, fileIcon.ink, glyphScale = 1f).apply {
                    contentDescription = if (clip.kind == "Folder") t("Folder", "مجلد") else t("File", "ملف")
                }, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(38), dp(42)).apply { marginEnd = dp(10) })
        }
        if(clip.kind=="Image" && clip.path!=null && File(clip.path).exists()) {
            val image=ImageView(this).apply {
                scaleType=ImageView.ScaleType.CENTER_CROP
                background=rounded(panelRaised,10)
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    foreground = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(accent and 0x00FFFFFF or 0x42000000),
                        null, rounded(Color.WHITE, 10))
                }
                setOnClickListener {showImagePreview(clip)}
            }
            image.tag = "history-thumbnail"
            contentRow.addView(image,LinearLayout.LayoutParams(dp(76),dp(76)).apply {marginEnd=dp(12)})
        }
        val contentColumn=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;layoutDirection=if(Preferences.language(this@MainActivity)=="ar")View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR}
        if(clip.kind=="Text") {
            val longText = clip.content.length > 350 || clip.content.count { it == '\n' } >= 4
            val excerpt = label(if (longText) clip.content.take(350) + "…" else clip.content, 15, fg).apply {
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG_LTR
                textAlignment = View.TEXT_ALIGNMENT_GRAVITY
                gravity = if (Preferences.language(this@MainActivity) == "ar") Gravity.RIGHT else Gravity.LEFT
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
                breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
                hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            }
            contentColumn.addView(excerpt, LinearLayout.LayoutParams(-1, -2))
            if(longText) {
                val expand = label(t("Show More  ↓", "عرض المزيد  ↓"), 12, accent, true).apply {
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    background = choiceSurface(true)
                    isFocusable = true
                }
                expand.setOnClickListener {
                    pressed(expand)
                    val currentRoot = root
                    historyWorker.execute {
                        val fullClip = store.get(clip.id)
                        main.post {
                            if (fullClip != null && !isDestroyed && root === currentRoot) showFullTextPopup(fullClip)
                        }
                    }
                }
                contentColumn.addView(expand, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
            }
        } else contentColumn.addView(label(clip.content,15,fg).apply {
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_LTR
            textAlignment = View.TEXT_ALIGNMENT_GRAVITY
            gravity = if (Preferences.language(this@MainActivity) == "ar") Gravity.RIGHT else Gravity.LEFT
            setSingleLine(false)
            breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
        }, LinearLayout.LayoutParams(-1, -2))
        val picture = clip.kind == "Image"
        contentRow.addView(contentColumn,LinearLayout.LayoutParams(0,-2,1f).apply {
            if (picture) { gravity = Gravity.TOP; topMargin = dp(3) }
        })
        if (picture) sizeBadge?.let { contentRow.addView(it,
            LinearLayout.LayoutParams(-2, dp(23)).apply {
                marginStart = dp(8)
                gravity = Gravity.CENTER_VERTICAL
            }) }
        card.addView(contentRow, LinearLayout.LayoutParams(-1, -2))
        if (!picture) sizeBadge?.let { badge ->
            card.addView(FrameLayout(this).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                addView(badge, FrameLayout.LayoutParams(-2, dp(23), (if (arabicCard) Gravity.LEFT else Gravity.RIGHT) or Gravity.CENTER_VERTICAL))
            }, LinearLayout.LayoutParams(-1, dp(29)).apply { topMargin = dp(2) })
        }
        card.setOnClickListener {
            if(selected.isNotEmpty()){
                if(!selected.add(clip.id))selected.remove(clip.id)
                    highlightSelection();refreshSelectionBar()
            }
        }
        return card.apply{layoutParams=LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(10)}}
    }
    private fun availablePopupHeight(): Int {
        val visible = Rect()
        window.decorView.getWindowVisibleDisplayFrame(visible)
        return (visible.height().takeIf { it > 0 } ?: resources.displayMetrics.heightPixels)
    }

    private fun showContentPopup(title: String, actionIcon: String, actionName: String, content: View,
                                 detail: String? = null, picturePreview: Boolean = false, action: () -> Unit): AlertDialog {
        val holder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            setPadding(dp(13), dp(8), dp(13), dp(12))
        }
        val dialog = AlertDialog.Builder(this, dialogTheme()).setView(holder).create()
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 18, fg, true))
            if (detail != null) addView(label(detail, if (picturePreview) 17 else 11,
                if (picturePreview) fg else muted, picturePreview).apply {
                maxLines = if (picturePreview) 2 else 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                if (picturePreview) {
                    textDirection = View.TEXT_DIRECTION_FIRST_STRONG_LTR
                    gravity = if (Preferences.language(this@MainActivity) == "ar") Gravity.RIGHT else Gravity.LEFT
                    setPadding(0, dp(4), 0, 0)
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(toolbarIcon(actionIcon, actionName, active = true) { action() })
        header.addView(toolbarIcon("close", t("Close", "إغلاق")) { dialog.dismiss() })
        holder.addView(header)
        holder.addView(content, LinearLayout.LayoutParams(-1, if (picturePreview) content.minimumHeight else -2).apply { topMargin = dp(11) })
        // WindowManager reads entrance animation attributes when the window is
        // attached. Configure them before show(), not after the first frame.
        dialog.window?.apply {
            setGravity(Gravity.CENTER)
            setWindowAnimations(com.clipvault.android.R.style.ClipVaultPopupAnimation)
            setBackgroundDrawable(choiceSurface(true).apply { cornerRadius = dp(23).toFloat() })
            setLayout((resources.displayMetrics.widthPixels * .94f).toInt(), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        styleDialog(dialog)
        dialog.window?.setBackgroundDrawable(choiceSurface(true).apply { cornerRadius = dp(23).toFloat() })
        // Use only the centered window fade/scale, for text and picture viewers.
        // Do not stack an upward content animation over the window animation.
        return dialog
    }

    private fun showFullTextPopup(clip: Clip) {
        val maxHeight = (availablePopupHeight() * .83f).toInt() - dp(85)
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = minOf(maxHeight.coerceAtLeast(dp(65)), MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: maxHeight)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit.coerceAtLeast(0), MeasureSpec.AT_MOST))
            }
        }.apply {
            background = choiceSurface(false)
            addView(TextView(this@MainActivity).apply {
                text = clip.content
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG_LTR
                textAlignment = View.TEXT_ALIGNMENT_GRAVITY
                gravity = if (Preferences.language(this@MainActivity) == "ar") Gravity.RIGHT else Gravity.LEFT
                setLineSpacing(dp(4).toFloat(), 1f)
                textSize = 15f
                setTextColor(fg)
                setTextIsSelectable(true)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }, FrameLayout.LayoutParams(-1, -2))
        }
        showContentPopup(t("Full text", "النص الكامل"), "copy", t("Copy", "نسخ"), scroll, t("Saved text", "نص محفوظ")) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("ClipVault", clip.content))
            modalFeedback(t("Copied", "تم النسخ"))
        }
    }

    private fun showImagePreview(clip: Clip) {
        val path = clip.path ?: return
        val maxHeight = ((availablePopupHeight() * .83f).toInt() - dp(85)).coerceAtLeast(dp(100))
        val image = ZoomPictureView(this).apply {
            // Keep the centered window stationary while decoding completes.
            minimumHeight = maxHeight
            background = choiceSurface(false)
            clipToOutline = true
        }
        showContentPopup(t("Picture preview", "معاينة الصورة"), "share", t("Share", "مشاركة"),
            image, clip.content, picturePreview = true) { shareClip(clip) }
        loadPicture(image, path, 2048, loaded = { bitmap ->
            if (bitmap == null) modalFeedback(t("Image not found", "الصورة غير موجودة"))
        })
    }
    private fun loadPicture(image: ImageView, path: String, maxSide: Int, generation: Int? = null, loaded: ((android.graphics.Bitmap?) -> Unit)? = null) {
        if (!uiAlive()) return
        if (generation != null) {
            thumbnails.get(path)?.let {
                image.setImageBitmap(it)
                return
            }
        }
        mediaWorker.execute {
            if (generation != null && generation != listGeneration) return@execute
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
            BitmapFactory.decodeFile(path, opts)
            while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > maxSide) opts.inSampleSize *= 2
            opts.inJustDecodeBounds = false
            val bitmap = BitmapFactory.decodeFile(path, opts)
            main.post {
                if (!isDestroyed && (generation == null || generation == listGeneration)) {
                    if (bitmap != null && generation != null) {
                        thumbnails.put(path, bitmap)
                        val transition = android.graphics.drawable.TransitionDrawable(arrayOf(
                            android.graphics.drawable.ColorDrawable(Color.TRANSPARENT),
                            android.graphics.drawable.BitmapDrawable(resources, bitmap)))
                        image.setImageDrawable(transition)
                        transition.startTransition(180)
                    } else image.setImageBitmap(bitmap)
                    loaded?.invoke(bitmap)
                    if (image is ZoomPictureView) image.requestLayout()
                } else bitmap?.recycle()
            }
        }
    }

    private data class SelectedAttachment(val file: File, val mime: String)
    private val pendingExport = PendingExportState()
    private var selectedActionBusy = false

    private fun actOnSelectedClips(action: String) {
        if (selectedActionBusy || selected.isEmpty()) return
        if (action == "download") {
            pendingExport.begin(selected.toList())
            runCatching {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }, 818)
            }.onFailure {
                pendingExport.cancel()
                if (uiAlive()) banner(t("Could not open save location", "تعذر فتح موقع الحفظ"))
            }
            return
        }
        selectedActionBusy = true
        val ids = selected.toList()
        thread(name = "ClipVaultSelectedAction") {
            runCatching {
                val clips = ids.map { store.get(it) ?: error("Item unavailable") }
                if (action == "download") {
                    val exports = clips.filter { it.kind != "Text" }
                    require(exports.isNotEmpty())
                    main.post {
                        selectedActionBusy = false
                        pendingExport.begin(exports.map { it.id })
                        if (!isDestroyed) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        }, 818)
                    }
                } else {
                    val texts = clips.filter { it.kind == "Text" }.map { it.content }
                    val attachments = clips.filter { it.kind != "Text" }.map { clip ->
                        val file = File(clip.path ?: error("File unavailable"))
                        require(file.exists())
                        if (file.isDirectory) {
                            val dir = File(cacheDir, "exports/" + java.util.UUID.randomUUID()).apply { mkdirs() }
                            val archive = File(dir, file.name + ".zip")
                            java.util.zip.ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                                zip.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
                                file.walkTopDown().forEach { entry ->
                                    if (entry == file) return@forEach
                                    val relative = entry.relativeTo(file).invariantSeparatorsPath + if (entry.isDirectory) "/" else ""
                                    zip.putNextEntry(java.util.zip.ZipEntry(relative))
                                    if (entry.isFile) entry.inputStream().use { it.copyTo(zip, 64 * 1024) }
                                    zip.closeEntry()
                                }
                            }
                            SelectedAttachment(archive, "application/zip")
                        } else SelectedAttachment(file, clip.mime ?: "application/octet-stream")
                    }
                    val uris = attachments.map { FileProvider.getUriForFile(this, "$packageName.files", it.file) }
                    val joinedText = texts.joinToString("\n\n")
                    val mimeTypes = (attachments.map { it.mime } + if (texts.isNotEmpty()) listOf("text/plain") else emptyList()).distinct()
                    main.post {
                        selectedActionBusy = false
                        if (isDestroyed) return@post
                        runCatching {
                            val payload = if (texts.isNotEmpty()) {
                                ClipData(android.content.ClipDescription("ClipVault", mimeTypes.toTypedArray()), ClipData.Item(joinedText)).apply {
                                    uris.forEach { addItem(ClipData.Item(it)) }
                                }
                            } else {
                                ClipData(android.content.ClipDescription("ClipVault", mimeTypes.toTypedArray()), ClipData.Item(uris.first())).apply {
                                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                                }
                            }
                            if (action == "copy") {
                                getSystemService(ClipboardManager::class.java).setPrimaryClip(payload)
                                banner(t("Copied ${clips.size} items", "تم نسخ ${clips.size} عناصر"))
                            } else {
                                val mime = when {
                                    attachments.isEmpty() -> "text/plain"
                                    texts.isNotEmpty() -> "*/*"
                                    attachments.all { it.mime.startsWith("image/") } -> "image/*"
                                    mimeTypes.size == 1 -> mimeTypes.first()
                                    else -> "*/*"
                                }
                                val share = Intent(if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).apply {
                                    type = mime
                                    clipData = payload
                                    if (texts.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, joinedText)
                                    if (uris.size > 1) putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                                    else if (uris.isNotEmpty()) putExtra(Intent.EXTRA_STREAM, uris.first())
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(share, t("Share selected items", "مشاركة العناصر المحددة")))
                            }
                        }.onFailure { banner(t("Could not open selected items", "تعذر فتح العناصر المحددة")) }
                    }
                }
            }.onFailure {
                main.post { selectedActionBusy = false; if (uiAlive()) banner(t("Some selected items are unavailable", "بعض العناصر المحددة غير متوفرة")) }
            }
        }
    }

    private fun saveBulkExportResult(tree: Uri) {
        val pending = pendingExport.consume()
        if (pending == null || pending.ids.isEmpty()) { banner(t("No pending files to save", "لا توجد ملفات معلّقة للحفظ")); return }
        val ids = pending.ids
        val exportStore = ClipStore.open(applicationContext)
        val resolver = applicationContext.contentResolver
        val ui = java.lang.ref.WeakReference(this)
        thread(name = "ClipVaultBulkExport") {
            val clips = runCatching { ids.mapNotNull { exportStore.get(it) } }.getOrDefault(emptyList())
            fun existingNames(directory: Uri): MutableSet<String> {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(directory, DocumentsContract.getDocumentId(directory))
                return mutableSetOf<String>().apply {
                    resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
                        while (cursor.moveToNext()) add(cursor.getString(0))
                    }
                }
            }
            fun copyEntry(source: File, directory: Uri, requestedName: String, mime: String, names: MutableSet<String>) {
                require(source.exists())
                val base = requestedName.replace('\\', '/').substringAfterLast('/').replace(Regex("[\\p{Cntrl}]"), "_").take(160).ifBlank { source.name }
                val stem = if (source.isDirectory || '.' !in base) base else base.substringBeforeLast('.')
                val suffix = if (source.isDirectory || '.' !in base) "" else "." + base.substringAfterLast('.')
                var name = base; var number = 2
                while (name in names) { name = "$stem ($number)$suffix"; number++ }
                val target = DocumentsContract.createDocument(resolver, directory,
                    if (source.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else mime, name) ?: error("Cannot create document")
                names.add(name)
                if (source.isDirectory) {
                    val childNames = existingNames(target)
                    for (child in source.listFiles() ?: error("Cannot read folder")) {
                        val childMime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(child.extension.lowercase()) ?: "application/octet-stream"
                        copyEntry(child, target, child.name, childMime, childNames)
                    }
                } else source.inputStream().use { input ->
                    (resolver.openOutputStream(target) ?: error("Cannot write document")).use { input.copyTo(it, 64 * 1024) }
                }
            }
            var saved = 0
            runCatching {
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val names = existingNames(parent)
                for (clip in clips) runCatching {
                    val file = File(clip.path ?: error("File unavailable"))
                    copyEntry(file, parent, clip.content, clip.mime ?: "application/octet-stream", names)
                }.onSuccess { saved++ }.onFailure { android.util.Log.w("ClipVaultExport", "Could not export selected item", it) }
            }.onFailure { android.util.Log.w("ClipVaultExport", "Could not access selected export directory", it) }
            ui.get()?.takeIf { it.uiAlive() }?.let { activity -> activity.runOnUiThread {
                if (activity.uiAlive()) activity.banner(if (saved == ids.size) activity.t("Saved $saved items", "تم حفظ $saved عناصر")
                    else if (saved == 0) activity.t("Could not save the selected files", "تعذر حفظ الملفات المحددة")
                    else activity.t("Saved $saved of ${ids.size} items", "تم حفظ $saved من ${ids.size} عناصر"))
            } }
        }
    }

    private fun shareClip(clip: Clip) {
        if (clip.kind == "Text") {
            val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("ClipVault", store.get(clip.id)?.content ?: return))
            banner(t("Copied to clipboard","تم النسخ للحافظة"))
        } else {
            val file = clip.path?.let { File(it) }
            if (file == null || !file.exists()) { banner(t("Saved file no longer exists","الملف المحفوظ لم يعد موجودًا")); return }
            if (file.isDirectory) { banner("Folder stored and available for P2P sync; direct folder sharing isn't available yet."); return }
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = clip.mime ?: "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "Share saved item"))
        }
    }
    private fun emptyCard(title: String, subtitle: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        background = rounded(panel, 16); setPadding(dp(24), dp(55), dp(24), dp(55))
        addView(label("▤", 42, accent).apply { gravity = Gravity.CENTER })
        addView(label(title, 17, fg, true).apply { gravity = Gravity.CENTER })
        addView(label(subtitle, 13, muted).apply { gravity = Gravity.CENTER })
    }
    private fun changeLanguageWithTransition(language: String) {
        if (Preferences.language(this) == language) return
        val surface = root
        val offset = scrollHost.scrollY
        Preferences.setLanguage(this, language)
        restorePageScroll = offset
        render(if (ValueAnimator.areAnimatorsEnabled()) surface else null)
    }

    private fun renderSettings() {
        val rtl = if (Preferences.language(this) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        body.layoutDirection = rtl
        val hero = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(panelRaised, panel)).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), accent and 0x00FFFFFF or 0x36000000)
            }
            addView(ImageView(this@MainActivity).apply {
                setImageResource(com.clipvault.android.R.drawable.clipvault_logo)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(49), dp(49)).apply { marginEnd = dp(12) })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(label("ClipVault", 20, fg, true))
                addView(label(t("Your clipboard, on your devices", "حافظتك على أجهزتك"), 12, muted))
            })
        }
        body.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        fun card(title: String, icon: String, subtitle: String? = null, actionTitle: String? = null, help: (() -> Unit)? = null,
                 titleSize: Int = 15, action: (() -> Unit)? = null): LinearLayout {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(12), dp(13), dp(12))
                background = rounded(panel, 18).apply { setStroke(dp(1), panelRaised) }
            }
            val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            header.addView(UiIcons(this, icon, accent, glyphScale = .65f).apply {
                background = rounded(panelRaised, 12)
            }, LinearLayout.LayoutParams(dp(39), dp(39)).apply { marginEnd = dp(10) })
            header.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                if (help == null) addView(label(title, titleSize, fg, true))
                else addView(label(title, titleSize, fg, true).apply {
                    val heading = android.text.SpannableString("$title !")
                    val marker = heading.length - 1
                    heading.setSpan(object : android.text.style.ReplacementSpan() {
                        override fun getSize(paint: android.graphics.Paint, text: CharSequence?,
                                             start: Int, end: Int, fm: android.graphics.Paint.FontMetricsInt?) = dp(17)

                        override fun draw(canvas: android.graphics.Canvas, text: CharSequence?, start: Int,
                                          end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: android.graphics.Paint) {
                            val ring = android.graphics.Paint(paint).apply {
                                color = accent
                                strokeWidth = dp(1).toFloat()
                                strokeCap = android.graphics.Paint.Cap.ROUND
                                style = android.graphics.Paint.Style.STROKE
                            }
                            val cx = x + dp(8)
                            val cy = y - dp(9).toFloat()
                            canvas.drawCircle(cx, cy, dp(6).toFloat(), ring)
                            canvas.drawLine(cx, cy - dp(2), cx, cy, ring)
                            canvas.drawPoint(cx, cy + dp(2), ring)
                        }
                    }, marker, heading.length, 0)
                    heading.setSpan(object : android.text.style.ClickableSpan() {
                        override fun onClick(widget: View) { help() }
                        override fun updateDrawState(ds: android.text.TextPaint) {
                            ds.color = accent
                            ds.isUnderlineText = false
                        }
                    }, marker, heading.length, 0)
                    text = heading
                    movementMethod = android.text.method.LinkMovementMethod.getInstance()
                })
                if (subtitle != null) {
                    val summary = label(subtitle, 12, muted)
                    addView(summary)
                    if (icon == "devices") {
                        deviceSyncSummary = summary
                        refreshDeviceSummary()
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (actionTitle != null && action != null) header.addView(designButton(actionTitle, true, action),
                LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(8) })
            container.addView(header)
            body.addView(container, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(11) })
            return container
        }
        fun control(card: LinearLayout, view: View) {
            card.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })
        }

        val appearance = card(t("Appearance", "المظهر"), "settings", t("Theme and language", "الثيم واللغة"))
        control(appearance, label(t("App language", "لغة التطبيق"), 12, muted, true))
        control(appearance, animatedChoiceRow(listOf("en" to "English", "ar" to "العربية"),
            Preferences.language(this), ::changeLanguageWithTransition))
        control(appearance, label(t("Color theme", "الثيم"), 12, muted, true))
        control(appearance, animatedChoiceRow(listOf("purple" to t("Purple", "بنفسجي"),
            "dark" to t("Dark", "داكن"), "light" to t("Light", "فاتح")), themeName) { key ->
            val surface = root
            val offset = scrollHost.scrollY
            Preferences.setTheme(this, key)
            restorePageScroll = offset
            render(previousThemeSurface = if (ValueAnimator.areAnimatorsEnabled()) surface else null)
        })

        card(t("Device sync", "مزامنة الأجهزة"), "devices",
            t("Trusted devices", "الأجهزة الموثوقة"), t("Manage Devices", "إدارة الأجهزة")) { showPeerDialog() }
        card(t("Quick Settings Save", "الحفظ السريع"), "copy",
            t("Save with one tap", "احفظ بضغطة واحدة"), t("Add ClipVault", "إضافة ClipVault"), help = {
                showDevicePrompt("info", t("Quick Settings Save", "الحفظ السريع"),
                    t("Copy text, then tap ClipVault Save in Quick Settings.", "انسخ النص، ثم اضغط حفظ ClipVault في الإعدادات السريعة."),
                    listOf(t("Got it", "تم") to {}))
            }) { requestQuickSaveTile() }

        val storage = card(t("Storage", "التخزين"), "database", titleSize = 17)
        val storageRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = if (themeName == "light") rounded(Color.WHITE, 14).apply {
                setStroke(dp(1), 0xFFD8D0EA.toInt())
            } else choiceSurface(false)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            minimumHeight = dp(112)
        }
        val storageSummary = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        storageRow.addView(storageSummary, LinearLayout.LayoutParams(0, -2, 1f))
        val chart = FrameLayout(this)
        storageRow.addView(chart, LinearLayout.LayoutParams(dp(132), dp(132)))
        control(storage, storageRow)
        val settingsRoot = root
        historyWorker.execute {
            val stats = runCatching { store.stats() }.getOrNull() ?: return@execute
            main.post {
                if (isDestroyed || root !== settingsRoot) return@post
                val palette = if (themeName == "light") intArrayOf(
                    0xFF6533CB.toInt(), 0xFF007B9B.toInt(), 0xFFC32C64.toInt(), 0xFFA45A00.toInt()
                ) else intArrayOf(0xFFB78CFF.toInt(), 0xFF52E3F0.toInt(), 0xFFFF81AD.toInt(), 0xFFFFCB5B.toInt())
                val amounts = listOf("Text" to stats.textBytes, "Pictures" to stats.pictureBytes,
                    "Files" to stats.fileBytes, "Database" to stats.databaseBytes)
                amounts.forEachIndexed { index, (name, bytes) ->
                    val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                    line.addView(View(this).apply { background = rounded(palette[index], 4) },
                        LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) })
                    line.addView(label("${localized(name)} · ${human(bytes)}", 13,
                        if (themeName == "light") fg else palette[index], themeName == "light"))
                    storageSummary.addView(line)
                }
                chart.addView(StorageDonutView(this, stats, palette), FrameLayout.LayoutParams(-1, -1))
            }
        }
        control(storage, trashAction(t("Erase All Stored Content", "مسح كل المحتوى المخزّن")) {
            showDeleteConfirmation(
                t("Erase all stored content?", "مسح كل المحتوى المخزّن؟"),
                t("This permanently deletes all saved text, pictures, files, and Trash. Deletions may sync to paired devices.",
                    "يحذف هذا نهائيًا كل النصوص والصور والملفات ومحتوى السلة. قد تنتقل عمليات الحذف إلى الأجهزة المقترنة."),
                t("Erase All Content", "مسح كل المحتوى")
            ) {
                thumbnails.evictAll()
                historyWorker.execute {
                    val result = runCatching { store.eraseAllContent() }
                    main.post {
                        if (isDestroyed) return@post
                        if (result.isSuccess && screen == "Settings") render()
                        modalFeedback(if (result.isSuccess) t("Stored content erased", "تم مسح المحتوى المخزّن")
                            else t("Could not erase stored content", "تعذّر مسح المحتوى المخزّن"))
                    }
                }
            }
        }.apply { minimumHeight = dp(48) })

        body.addView(label("ClipVault Android v${packageManager.getPackageInfo(packageName, 0).versionName}  ·  Developed by Jawad", 11, muted).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(11))
        })
    }

    private fun startPeerService() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 731)
        ContextCompat.startForegroundService(this, Intent(this, PeerSyncForegroundService::class.java).setAction(PeerSyncForegroundService.START))
        Preferences.setPeerEnabled(this, true)
    }
    private fun quickTileHelp() {
        AlertDialog.Builder(this, dialogTheme())
            .setTitle(t("ClipVault Save shortcut", "اختصار حفظ ClipVault"))
            .setMessage(t(
                "Open Quick Settings, tap Edit, and add the ClipVault Save tile. Copy text in any app, then tap ClipVault Save to store it.",
                "افتح الإعدادات السريعة واضغط تعديل، ثم أضف اختصار حفظ ClipVault. انسخ نصًا من أي تطبيق، وبعدها اضغط الاختصار لحفظه."
            ))
            .setPositiveButton(t("Got it", "فهمت"), null).showStyled()
    }

    private fun requestQuickSaveTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            quickTileHelp()
            return
        }
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            quickTileHelp()
            return
        }
        try {
            manager.requestAddTileService(
                QuickSaveTileService.componentName(this),
                getString(com.clipvault.android.R.string.quick_save_tile_label),
                Icon.createWithResource(this, com.clipvault.android.R.drawable.ic_quick_save_tile),
                mainExecutor
            ) { result ->
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                        banner(t("ClipVault Save shortcut ready", "اختصار حفظ ClipVault جاهز"))
                    else -> quickTileHelp()
                }
            }
        } catch (_: Exception) {
            quickTileHelp()
        }
    }

    private fun revealDesignSurface(view: View) {
        view.alpha = .35f
        view.translationY = dp(12).toFloat()
        view.scaleX = .97f
        view.scaleY = .97f
        view.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(260)
            .setInterpolator(android.view.animation.PathInterpolator(.22f, .75f, .25f, 1f)).start()
    }

    private fun showDevicePrompt(icon: String, title: String, description: String,
                                 actions: List<Pair<String, () -> Unit>>, destructive: Boolean = false): AlertDialog {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            setPadding(dp(17), dp(18), dp(17), dp(15))
        }
        val dialog = AlertDialog.Builder(this, dialogTheme()).setView(content).create()
        content.addView(UiIcons(this, icon, if (destructive) warning else accent, glyphScale = .73f).apply {
            background = if (destructive) dangerSurface() else choiceSurface(true)
        },
            LinearLayout.LayoutParams(dp(54), dp(54)))
        content.addView(label(title, 20, fg, true).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        content.addView(label(description, 13, muted).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5); bottomMargin = dp(9) })
        for ((index, option) in actions.withIndex()) {
            val (caption, action) = option
            val button = designButton(caption, index == 0 && !destructive) {
                if (dialog.isShowing) {
                    dialog.dismiss()
                    action()
                }
            }
            if (destructive && index == 0) {
                button.background = dangerSurface()
                button.setTextColor(warning)
            }
            content.addView(button, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(7) })
        }
        dialog.show()
        styleDialog(dialog)
        revealDesignSurface(content)
        return dialog
    }

    private fun showPeerDialog() {
        val arabic = Preferences.language(this) == "ar"
        val holder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            setPadding(dp(18), dp(9), dp(18), dp(16))
        }
        val maxHeight = (availablePopupHeight() * .86f).toInt()
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val supplied = MeasureSpec.getSize(heightMeasureSpec)
                val height = if (supplied > 0) minOf(supplied, maxHeight) else maxHeight
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }.apply {
            addView(holder, FrameLayout.LayoutParams(-1, -2))
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
        }
        val dialog = AlertDialog.Builder(this, dialogTheme()).setView(scroll).create()
        fun section() = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            holder.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(17) })
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(t("Manage Devices", "إدارة الأجهزة"), 21, fg, true))
            addView(label(t("Pair devices and choose what to share",
                "اربط أجهزتك واختر المحتوى الذي تشاركه"), 12, muted))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(toolbarIcon("close", t("Close", "إغلاق"), active = true) { dialog.dismiss() })
        holder.addView(header)

        val saved = section().apply {
            minimumHeight = dp(126)
            setPadding(dp(12), dp(11), dp(12), dp(12))
            background = choiceSurface(false)
        }
        val savedHeading = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        savedHeading.addView(label(t("Paired devices", "الأجهزة المقترنة"), 16, fg, true),
            LinearLayout.LayoutParams(0, -2, 1f))
        val count = label("", 14, fg, true).apply {
            gravity = Gravity.CENTER
            background = choiceSurface(true)
            setPadding(dp(10), 0, dp(10), 0)
            minWidth = dp(36)
        }
        savedHeading.addView(count, LinearLayout.LayoutParams(-2, dp(31)))
        saved.addView(savedHeading)
        val deviceRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        saved.addView(deviceRows)

        val scope = section()
        scope.addView(label(t("Sync content", "مزامنة المحتوى"), 14, fg, true))
        val scopeDescription = label("", 11, muted)
        scope.addView(scopeDescription)
        val choices = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        scope.addView(choices, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        var displayed: List<PeerSyncManager.TrustedDevice>? = null
        val scopeOptions = listOf(Triple("Text", t("Text", "النصوص"), "text"),
            Triple("Image", t("Pictures", "الصور"), "picture"), Triple("File", t("Files", "الملفات"), "file"))
        val scopeViews = mutableListOf<Triple<CheckBox, UiIcons, GradientDrawable>>()
        var updatingScope = false
        fun changeScope(kind: String, enabled: Boolean) {
            if (peer.pairedCount() == 0) { peerRefresh?.invoke(); return }
            thread(name = "ClipVaultSyncScope") {
                val result = runCatching { peer.setKindEnabled(kind, enabled) }
                if (result.isFailure) main.post {
                    peerRefresh?.invoke()
                    modalFeedback(t("Could not save sync option", "تعذّر حفظ خيار المزامنة"))
                }
            }
        }
        fun refreshDevices() {
            val devices = peer.pairedDevices()
            scopeDescription.text = if (devices.isEmpty()) t("Pair a device first", "اربط جهازًا أولًا")
                else t("Choose what syncs between devices.", "اختر ما تتم مزامنته بين الأجهزة.")
            if (displayed != devices) {
                displayed = devices
                count.text = devices.size.toString()
                deviceRows.removeAllViews()
                if (devices.isEmpty()) deviceRows.addView(LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    background = choiceSurface(false)
                    setPadding(dp(9), dp(8), dp(9), dp(8))
                    addView(UiIcons(this@MainActivity, "devices", accent), LinearLayout.LayoutParams(dp(38), dp(38)))
                    addView(label(t("No paired devices yet", "لا توجد أجهزة مقترنة حاليًا"), 13, muted))
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
                for (device in devices) {
                    val row = LinearLayout(this).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                        setPaddingRelative(dp(9), dp(9), dp(6), dp(9))
                        minimumHeight = dp(74)
                        background = choiceSurface(false)
                    }
                    val (icon, type) = when (device.type) {
                        "phone" -> "phone" to t("Phone", "هاتف")
                        "tablet" -> "phone" to t("Tablet", "جهاز لوحي")
                        "laptop" -> "laptop" to t("Laptop", "حاسوب محمول")
                        "desktop" -> "desktop" to t("Desktop", "حاسوب مكتبي")
                        else -> "devices" to t("Trusted device", "جهاز موثوق")
                    }
                    row.addView(UiIcons(this, icon, accent).apply { background = rounded(panel, 8) },
                        LinearLayout.LayoutParams(dp(42), dp(44)).apply { marginEnd = dp(7) })
                    val details = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.START
                        layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                        addView(label(device.label, 13, fg, true).apply {
                            gravity = Gravity.START
                            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                            maxLines = 2
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                        addView(label(type, 11, muted).apply {
                            gravity = Gravity.START
                            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                        })
                    }
                    row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(iconButton("close", t("Remove ${device.label}", "إزالة ${device.label}"), warning) {
                        showDevicePrompt("close", t("Unpair device?", "إلغاء اقتران الجهاز؟"),
                            t("Stop syncing directly with ${device.label}. Other devices stay paired.",
                                "تتوقف المزامنة المباشرة مع ${device.label}. تبقى الأجهزة الأخرى مقترنة."),
                            listOf(t("Remove device", "إزالة الجهاز") to {
                                thread(name = "ClipVaultUnpair") {
                                    val removed = runCatching { peer.removePairedDevice(device.id) }.getOrDefault(false)
                                    main.post {
                                        if (!removed) banner(t("Could not remove device", "تعذّرت إزالة الجهاز"))
                                        if (dialog.isShowing) refreshDevices()
                                    }
                                }
                            }, t("Cancel", "إلغاء") to {}), destructive = true)
                    }.apply { background = dangerSurface() })
                    deviceRows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
                }
                if (dialog.isShowing) {
                    deviceRows.alpha = .76f
                    deviceRows.animate().alpha(1f).setDuration(150).start()
                }
            }
            if (scopeViews.isEmpty()) {
                for ((kind, title, iconName) in scopeOptions) {
                    val check = switchRow("", peer.allowsKind(kind), centerIndicator = true) { enabled ->
                        if (!updatingScope && peer.pairedCount() > 0) {
                            if (kind == "Text" && enabled) {
                                showDevicePrompt("text", t("Share clipboard text?", "مشاركة نصوص الحافظة؟"),
                                    t("Trusted devices can exchange your saved text.", "تستطيع الأجهزة الموثوقة تبادل النصوص المحفوظة."),
                                    listOf(t("Allow sharing", "السماح بالمشاركة") to { changeScope(kind, true) },
                                        t("Cancel", "إلغاء") to {}))
                                    .setOnDismissListener { refreshDevices() }
                            } else changeScope(kind, enabled)
                        }
                    }.apply {
                        contentDescription = title
                        minimumWidth = 0
                        minWidth = 0
                        setPadding(0, 0, 0, 0)
                        layoutDirection = View.LAYOUT_DIRECTION_LTR
                    }
                    val icon = UiIcons(this, iconName, accent)
                    val outline = choiceSurface(peer.allowsKind(kind))
                    check.buttonTintList = null
                    check.buttonDrawable = SyncCircleDrawable()
                    val tile = FrameLayout(this).apply {
                        background = outline
                        addView(icon, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
                        addView(check, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply {
                            topMargin = dp(5)
                            marginEnd = dp(5)
                        })
                        addView(label(title, 12, fg, true).apply {
                            gravity = Gravity.CENTER
                            includeFontPadding = true
                        }, FrameLayout.LayoutParams(-1, dp(26), Gravity.BOTTOM).apply { bottomMargin = dp(3) })
                        setOnClickListener { if (peer.pairedCount() > 0) check.performClick() }
                    }
                    scopeViews.add(Triple(check, icon, outline))
                    choices.addView(tile, LinearLayout.LayoutParams(0, dp(86), 1f).apply { marginEnd = dp(5) })
                }
            }
            updatingScope = true
            try {
                for ((index, views) in scopeViews.withIndex()) {
                    val (check, icon, outline) = views
                    val paired = peer.pairedCount() > 0
                    check.isEnabled = paired
                    (check.parent as? View)?.apply {
                        isEnabled = paired
                        alpha = if (paired) 1f else .45f
                    }
                    val enabled = peer.allowsKind(scopeOptions[index].first)
                    if (check.isChecked != enabled) check.isChecked = enabled
                    val tint = if (enabled) accent else muted
                    if (icon.tint != tint) {
                        icon.tint = tint
                        icon.invalidate()
                        if (dialog.isShowing) animateSelectedTab(icon)
                    }
                    outline.colors = if (enabled) intArrayOf(panelRaised, panel) else intArrayOf(panel, bg)
                    outline.setStroke(dp(1), if (enabled) accent else panelRaised)
                }
            } finally {
                updatingScope = false
            }
        }
        refreshDevices()
        peerRefresh = ::refreshDevices
        val controls = LinearLayout(this).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        fun action(title: String, icon: String, primary: Boolean, click: () -> Unit) {
            val tint = if (primary) accent else fg
            val action = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = choiceSurface(primary)
                addView(UiIcons(this@MainActivity, icon, tint), LinearLayout.LayoutParams(dp(38), dp(35)))
                addView(label(title, 12, tint, true).apply { gravity = Gravity.CENTER })
                contentDescription = title
                setOnClickListener { pressed(this); postDelayed({ if (isAttachedToWindow) click() }, 95) }
            }
            controls.addView(action, LinearLayout.LayoutParams(0, dp(73), 1f).apply { marginEnd = dp(5) })
        }
        action(t("Pair a device", "اقتران جهاز"), "qr", true) {
            showDevicePrompt("qr", t("Pair a device", "اقتران جهاز"),
                t("Choose how to connect your devices.", "اختر طريقة ربط أجهزتك."),
                listOf(t("Scan QR", "مسح QR") to { launchQrScanner() },
                    t("Show my QR", "عرض QR الخاص بي") to {
                        runCatching { startPeerService(); showMyPairingLink() }
                            .onFailure { banner(it.message ?: t("Unable to start", "تعذّر البدء")) }
                        Unit
                    }))
        }
        action(t("Paste link", "لصق رابط"), "copy", false) {
            val clipboard = getSystemService(ClipboardManager::class.java)
            val link = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            pairDirectly(link, t("Copy a valid pairing link first", "انسخ رابط اقتران صالحًا أولًا"))
        }
        holder.addView(controls, 2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        holder.removeView(saved)
        holder.addView(saved)
        holder.addView(label(t("Unpair all devices", "إلغاء اقتران كل الأجهزة"), 13, warning, true).apply {
            gravity = Gravity.CENTER
            background = dangerSurface()
            setOnClickListener {
                pressed(this)
                showDevicePrompt("close", t("Unpair all devices?", "إلغاء اقتران كل الأجهزة؟"),
                    t("This device stops syncing with all paired devices. Saved clipboard items stay on each device.",
                        "يتوقف هذا الجهاز عن المزامنة مع كل الأجهزة المقترنة. تبقى عناصر الحافظة المحفوظة على كل جهاز."),
                    listOf(t("Unpair all", "إلغاء الكل") to {
                        thread(name = "ClipVaultUnpairAll") {
                            val result = runCatching { peer.revokeAll() }
                            main.post {
                                if (result.isSuccess && !peer.isRunning()) runCatching { startPeerService() }
                                if (dialog.isShowing) refreshDevices()
                                if (result.isFailure) modalFeedback(
                                    t("Could not unpair devices", "تعذّر إلغاء اقتران الأجهزة"))
                            }
                        }
                    }, t("Cancel", "إلغاء") to {}), destructive = true)
            }
        }, LinearLayout.LayoutParams(-1, dp(43)).apply { topMargin = dp(6) })
        dialog.setOnDismissListener { peerRefresh = null }
        dialog.window?.apply {
            setGravity(Gravity.CENTER)
            attributes = attributes.apply { windowAnimations = com.clipvault.android.R.style.ClipVaultPopupAnimation }
        }
        dialog.show()
        dialog.window?.apply {
            setGravity(Gravity.CENTER)
            attributes = attributes.apply { y = 0 }
            setBackgroundDrawable(GradientDrawable().apply {
                setColor(panel)
                val radius = dp(25).toFloat()
                cornerRadius = radius
            })
            setLayout(minOf((resources.displayMetrics.widthPixels * .94f).toInt(), dp(560)), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        styleDialog(dialog)
    }
    private fun showMyPairingLink() {
        val link = peer.currentLink()
        val holder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        val dialog = AlertDialog.Builder(this, dialogTheme()).setView(holder).create()
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label(t("Pair a new device", "اقتران جهاز جديد"), 20, fg, true),
            LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(toolbarIcon("close", t("Close", "إغلاق")) { dialog.dismiss() })
        holder.addView(header)
        holder.addView(label(t("Scan from ClipVault on your other device.", "امسح الرمز من ClipVault على جهازك الآخر."), 12, muted))
        try {
            val matrix = MultiFormatWriter().encode(link, BarcodeFormat.QR_CODE, 480, 480)
            val pixels = IntArray(matrix.width * matrix.height) { index ->
                if (matrix[index % matrix.width, index / matrix.width]) Color.BLACK else Color.WHITE
            }
            val bitmap = android.graphics.Bitmap.createBitmap(matrix.width, matrix.height, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height)
            val qrSize = minOf(dp(320), (resources.displayMetrics.widthPixels * .78f).toInt(),
                (availablePopupHeight() * .48f).toInt())
            holder.addView(ImageView(this).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = rounded(Color.WHITE, 12)
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }, LinearLayout.LayoutParams(qrSize, qrSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(12)
                bottomMargin = dp(16)
            })
        } catch (error: Exception) { banner(t("QR generation unavailable", "تعذّر إنشاء رمز QR")); return }
        holder.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = choiceSurface(true)
            setPadding(dp(15), 0, dp(15), 0)
            contentDescription = t("Copy pairing link", "نسخ رابط الاقتران")
            addView(UiIcons(this@MainActivity, "copy", accent, glyphScale = .8f), LinearLayout.LayoutParams(dp(23), dp(23)))
            addView(label(t("Copy pairing link", "نسخ رابط الاقتران"), 13, fg, true),
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            setOnClickListener {
                pressed(this)
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("ClipVault device pairing", link))
                banner(t("Pairing link copied", "تم نسخ رابط الاقتران"))
            }
        }, LinearLayout.LayoutParams(-2, dp(46)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        qrDialog = dialog
        dialog.setOnDismissListener { if (qrDialog === dialog) qrDialog = null }
        dialog.window?.attributes = dialog.window?.attributes?.apply {
            windowAnimations = com.clipvault.android.R.style.ClipVaultPopupAnimation
        }
        dialog.show()
        styleDialog(dialog)
        dialog.window?.setLayout(minOf(dp(420), (resources.displayMetrics.widthPixels * .94f).toInt()), ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    private fun launchQrScanner() {
        IntentIntegrator(this).setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt(t("Scan pairing QR","امسح رمز QR للاقتران"))
            .setBeepEnabled(false).setOrientationLocked(false).initiateScan()
    }
    @Deprecated("Android Activity result callback for embedded QR scanner")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 818) {
            if (resultCode == Activity.RESULT_OK && data?.data != null) saveBulkExportResult(data.data!!)
            else pendingExport.cancel()
            return
        }
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) {
            if (result.contents != null) pairDirectly(result.contents, t("Invalid pairing QR", "رمز QR غير صالح")) else banner(t("QR scanning cancelled","تم إلغاء المسح"))
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }
    private fun showPairingSuccess() {
        showDevicePrompt("devices", t("Device paired successfully", "تم الاقتران بنجاح"),
            t("Your devices are ready to sync", "أجهزتك جاهزة للمزامنة"),
            listOf(t("Done", "تم") to {}))
    }

    private fun pairDirectly(raw: String, invalidMessage: String) {
        if (pairingInProgress) return
        val link = raw.trim()
        if (PeerSyncManager.parseLink(link) == null) {
            showDevicePrompt("qr", t("Could not pair device", "تعذّر اقتران الجهاز"), invalidMessage,
                listOf(t("Close", "إغلاق") to {}))
            return
        }
        pairingInProgress = true
        thread(name = "ClipVaultPair") {
            val result = runCatching { peer.pair(link) }
            main.post {
                pairingInProgress = false
                if (isDestroyed || isFinishing) return@post
                if (result.getOrNull()?.success == true) {
                    runCatching { startPeerService() }
                    showPairingSuccess()
                } else {
                    showDevicePrompt("devices", t("Could not pair device", "تعذّر اقتران الجهاز"),
                        result.exceptionOrNull()?.message ?: result.getOrNull()?.error ?: t("Check that the other device is reachable, then try again",
                            "تأكد من إمكانية الاتصال بالجهاز الآخر ثم حاول مجددًا"),
                        listOf(t("Close", "إغلاق") to {}))
                }
                peerRefresh?.invoke()
            }
        }
    }

    private fun receivePairLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "clipvault" && uri.host == "pair") {
            intent.data = null
            showDevicePrompt("qr", t("Pair a new device", "اقتران جهاز جديد"),
                t("Only pair a device you trust. Your selected content will sync between devices.",
                    "اربط جهازًا تثق به فقط؛ ستتم مزامنة المحتوى الذي اخترته بين الجهازين"),
                listOf(t("Pair device", "اقتران الجهاز") to {
                    pairDirectly(uri.toString(), t("Invalid pairing link", "رابط الاقتران غير صالح"))
                }, t("Cancel", "إلغاء") to {}))
        }
    }

    private fun dialogTheme():Int = if(themeName=="light") android.R.style.Theme_Material_Light_Dialog_Alert else android.R.style.Theme_Material_Dialog_Alert
    private fun AlertDialog.Builder.showStyled():AlertDialog = create().apply{show();styleDialog(this)}
    private fun styleDialog(dialog:AlertDialog) {
        dialog.window?.setBackgroundDrawable(rounded(panel,23).apply{setStroke(dp(1),panelRaised)})
        dialog.window?.attributes = dialog.window?.attributes?.apply {windowAnimations=com.clipvault.android.R.style.ClipVaultPopupAnimation}
        dialog.window?.setLayout((resources.displayMetrics.widthPixels*.94).toInt(),android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        for(which in listOf(AlertDialog.BUTTON_POSITIVE,AlertDialog.BUTTON_NEGATIVE,AlertDialog.BUTTON_NEUTRAL))
            dialog.getButton(which)?.apply{
                setTextColor(if(which==AlertDialog.BUTTON_NEGATIVE)muted else accent)
                isAllCaps=false
                if(which==AlertDialog.BUTTON_POSITIVE)background=rounded(panelRaised,10)
            }
    }
    private fun pressed(view:View) {
        view.animate().scaleX(.94f).scaleY(.94f).setDuration(75).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(140).setInterpolator(DecelerateInterpolator()).start()
        }.start()
    }
    private fun iconButton(icon:String,description:String,tint:Int,onClick:()->Unit):View = FrameLayout(this).apply{
        contentDescription=description
        isClickable=true;isFocusable=true
        background=rounded(panelRaised,12)
        val picture=UiIcons(this@MainActivity,icon,tint)
        addView(picture,FrameLayout.LayoutParams(dp(43),dp(43),Gravity.CENTER))
        layoutParams=LinearLayout.LayoutParams(dp(47),dp(47)).apply {setMargins(dp(3),dp(2),dp(3),dp(2))}
        setOnClickListener{pressed(this);postDelayed({onClick()},100L)}
    }
    /** Segmented choice indicator glides and compresses before committing a new theme/language. */
    private fun navigationSelectionSurface() = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        intArrayOf(androidx.core.graphics.ColorUtils.blendARGB(panel, accent, .10f),
            androidx.core.graphics.ColorUtils.blendARGB(panel, bg, .22f))).apply {
        cornerRadius = dp(26).toFloat()
        setStroke(dp(1), androidx.core.graphics.ColorUtils.blendARGB(panel, accent, .24f))
    }

    private fun barSurface(radius: Int) = rounded(panel, radius).apply { setStroke(dp(1), panelRaised) }

    private fun segmentFill() = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        intArrayOf(panelRaised, panel)).apply {
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), accent and 0x00FFFFFF or 0x72000000)
    }

    private fun toolbarIcon(icon: String, description: String, active: Boolean = false, click: () -> Unit): FrameLayout =
        (iconButton(icon, description, if (active) accent else fg, click) as FrameLayout).apply {
            background = if (active) segmentFill() else barSurface(14)
        }

    private fun choiceSurface(active: Boolean) = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        if (active) intArrayOf(panelRaised, panel) else intArrayOf(panel, bg)).apply {
        cornerRadius = dp(13).toFloat()
        setStroke(dp(1), if (active) accent else panelRaised)
    }

    private fun designButton(title: String, active: Boolean, action: () -> Unit): TextView =
        label(title, 12, if (active) fg else muted, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = choiceSurface(active)
            isFocusable = true
            setOnClickListener {
                pressed(this)
                postDelayed({ if (isAttachedToWindow) action() }, 95)
            }
        }

    private fun animatedChoiceRow(options: List<Pair<String, String>>, active: String, onChange: (String) -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(panel, bg)).apply {
                cornerRadius = dp(17).toFloat()
                setStroke(dp(1), panelRaised)
            }
            var changing = false
            val highlights = mutableMapOf<String, View>()
            val captions = mutableMapOf<String, TextView>()
            for ((key, caption) in options) {
                val current = key == active
                val tile = FrameLayout(this@MainActivity).apply {
                    isSelected = current
                    isFocusable = true
                    minimumHeight = dp(49)
                }
                val highlight = View(this@MainActivity).apply {
                    background = choiceSurface(true)
                    alpha = if (current) 1f else 0f
                }
                val text = label(if (current) "✓  $caption" else caption, 13, if (current) fg else muted, true).apply {
                    gravity = Gravity.CENTER
                    maxLines = 2
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                }
                highlights[key] = highlight
                captions[key] = text
                tile.addView(highlight, FrameLayout.LayoutParams(-1, -1))
                tile.addView(text, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
                tile.setOnClickListener {
                    if (current || changing) return@setOnClickListener
                    changing = true
                    highlights[active]?.animate()?.alpha(0f)?.setDuration(210)?.start()
                    captions[active]?.apply {
                        this.text = options.firstOrNull { it.first == active }?.second.orEmpty()
                        setTextColor(muted)
                    }
                    highlight.alpha = 0f
                    highlight.scaleX = .87f
                    highlight.scaleY = .87f
                    text.text = "✓  $caption"
                    text.setTextColor(fg)
                    highlight.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260)
                        .setInterpolator(android.view.animation.PathInterpolator(.22f, .75f, .25f, 1f))
                        .withEndAction { if (tile.isAttachedToWindow) onChange(key) }.start()
                    animateSelectedTab(text)
                }
                addView(tile, LinearLayout.LayoutParams(0, -1, 1f))
            }
        }

    private fun localized(text:String):String {
        if(Preferences.language(this)!="ar")return text
        val map=mapOf(
            "Device sync" to "مزامنة الأجهزة",
            "Storage" to "التخزين",
            "Text" to "النصوص", "Pictures" to "الصور", "Files" to "الملفات", "Database" to "قاعدة البيانات",
        )
        return map[text] ?: text
    }
    private fun section(title: String): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(15), dp(13), dp(15), dp(14))
            background = rounded(panel, 15)
        }
        section.addView(label(localized(title), 17, fg, true))
        body.addView(section, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        return section
    }
    private inner class SyncCircleDrawable : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        override fun isStateful() = true
        override fun onStateChange(stateSet: IntArray): Boolean { invalidateSelf(); return true }
        override fun getIntrinsicWidth() = dp(18)
        override fun getIntrinsicHeight() = dp(18)
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
        @Suppress("DEPRECATION")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        override fun draw(canvas: android.graphics.Canvas) {
            val checked = state.contains(android.R.attr.state_checked)
            val box = android.graphics.RectF(bounds)
            val radius = minOf(box.width(), box.height()) / 2 - dp(1)
            paint.color = if (checked) accent else muted
            paint.style = if (checked) android.graphics.Paint.Style.FILL else android.graphics.Paint.Style.STROKE
            paint.strokeWidth = dp(1).toFloat()
            canvas.drawCircle(box.centerX(), box.centerY(), radius, paint)
            if (checked) {
                paint.color = bg
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = dp(2).toFloat()
                paint.strokeCap = android.graphics.Paint.Cap.ROUND
                paint.strokeJoin = android.graphics.Paint.Join.ROUND
                val tick = android.graphics.Path().apply {
                    moveTo(box.left + box.width() * .26f, box.centerY())
                    lineTo(box.left + box.width() * .43f, box.top + box.height() * .67f)
                    lineTo(box.left + box.width() * .75f, box.top + box.height() * .32f)
                }
                canvas.drawPath(tick, paint)
            }
        }
    }

    private fun switchRow(text: String, checked: Boolean, centerIndicator: Boolean = false, onClick: (Boolean) -> Unit): CheckBox = object : CheckBox(this@MainActivity) {
        override fun onDraw(canvas: android.graphics.Canvas) {
            if (!centerIndicator) { super.onDraw(canvas); return }
            val indicator = buttonDrawable ?: return
            val size = minOf(dp(18), width, height)
            val left = (width - size) / 2
            val top = (height - size) / 2
            indicator.setBounds(left, top, left + size, top + size)
            indicator.draw(canvas)
        }
    }.apply {
        this.text = localized(text)
        textSize = 14f
        setTextColor(fg)
        buttonDrawable?.mutate()?.let { indicator ->
            buttonDrawable = android.graphics.drawable.LayerDrawable(arrayOf(indicator)).apply {
                setLayerSize(0, dp(30), dp(30))
                setLayerGravity(0, Gravity.FILL)
            }
        }
        buttonTintList = android.content.res.ColorStateList.valueOf(accent)
        isChecked = checked
        setOnCheckedChangeListener { _, value -> onClick(value) }
    }
    private fun label(text: String, size: Int, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        this.text = localized(text); textSize = size.toFloat(); setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(4), dp(5), dp(4), dp(5))
    }
    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    /** In-app notification surface with the currently selected theme. */
    private fun feedbackCard(text: String, detailed: Boolean = false, compact: Boolean = false): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        layoutDirection = if (Preferences.language(this@MainActivity) == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        setPadding(dp(9), dp(if (compact) 7 else 8), dp(12), dp(if (compact) 7 else 8))
        background = choiceSurface(true)
        addView(ImageView(this@MainActivity).apply {
            setImageResource(com.clipvault.android.R.drawable.clipvault_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(if (compact) 20 else 30), dp(if (compact) 20 else 30)).apply { marginEnd = dp(if (compact) 7 else 10) })
        addView(label(if (detailed) text else text.take(180), if (compact) 12 else 13, fg, true).apply {
            maxLines = if (compact) 2 else if (detailed) Int.MAX_VALUE else 4
            if (compact) {
                maxWidth = minOf(dp(280), (resources.displayMetrics.widthPixels - dp(80)).coerceAtLeast(dp(80)))
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
        },
            LinearLayout.LayoutParams(-2, -2))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    @Suppress("DEPRECATION")
    private fun modalFeedback(text: String) {
        Toast(this).apply {
            view = feedbackCard(text)
            duration = Toast.LENGTH_SHORT
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, dp(75))
        }.show()
    }

    private fun banner(text: String, detailed: Boolean = false) {
        val content = findViewById<FrameLayout>(android.R.id.content)
        if (content == null || isFinishing) {
            Toast.makeText(this, text.take(180), Toast.LENGTH_SHORT).show()
            return
        }
        toastDismiss?.let(main::removeCallbacks)
        toastView?.let { it.animate().cancel(); (it.parent as? ViewGroup)?.removeView(it) }
        val message = feedbackCard(text, detailed, compact = true).apply {
            elevation = dp(8).toFloat()
            contentDescription = text
            if (detailed || text.length > 90) setOnClickListener {
                showDevicePrompt("info", t("Details", "تفاصيل"), text, listOf(t("Close", "إغلاق") to {}))
            }
        }
        val inset = ViewCompat.getRootWindowInsets(content)?.getInsets(WindowInsetsCompat.Type.systemBars())?.bottom ?: 0
        content.addView(message, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(dp(16), 0, dp(16), inset + dp(12))
        })
        // Track the actual normal/selection bar, including its show/hide animation.
        // This overlay never reserves list space and never sits on top of the bar.
        val anchorNotification = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (message.parent !== content) {
                    if (content.viewTreeObserver.isAlive) content.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
                val contentPosition = IntArray(2); content.getLocationOnScreen(contentPosition)
                val systemBottom = ViewCompat.getRootWindowInsets(content)?.getInsets(WindowInsetsCompat.Type.systemBars())?.bottom ?: 0
                var margin = systemBottom + dp(12)
                for (bar in listOfNotNull(floatingSelectionNavigation, floatingNavigation)) {
                    if (!bar.isShown || bar.alpha < .1f || bar.height == 0) continue
                    val position = IntArray(2); bar.getLocationOnScreen(position)
                    val top = position[1] - contentPosition[1]
                    if (top in 0 until content.height) margin = maxOf(margin, content.height - top + dp(18))
                }
                val params = message.layoutParams as FrameLayout.LayoutParams
                if (params.bottomMargin != margin) { params.bottomMargin = margin; message.layoutParams = params }
                return true
            }
        }
        content.viewTreeObserver.addOnPreDrawListener(anchorNotification)
        message.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (content.viewTreeObserver.isAlive) content.viewTreeObserver.removeOnPreDrawListener(anchorNotification)
            }
        })
        toastView = message
        revealDesignSurface(message)
        toastDismiss = Runnable {
            message.animate().alpha(0f).translationY(dp(14).toFloat()).scaleX(.98f).scaleY(.98f)
                .setDuration(190).withEndAction {
                    (message.parent as? ViewGroup)?.removeView(message)
                    if (toastView === message) toastView = null
                }.start()
        }.also { main.postDelayed(it, if (detailed) 6500 else 3100) }
    }
    private fun human(bytes: Long): String = ByteSizeFormatter.format(bytes)

}
