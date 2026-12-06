package com.clipvault.android.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.clipvault.android.util.ByteSizeFormatter
import com.clipvault.android.util.ClipVaultEvents
import com.clipvault.android.util.ClipVaultEvents.State

/** Navigation transfer indicator and transfer page. The manager owns the transfer lifecycle. */
internal class TransfersOverlay(
    private val host: FrameLayout,
    private val arabic: Boolean,
    private val colors: Colors,
    private val paired: () -> Boolean,
    private val syncing: () -> Boolean,
    private val sync: () -> Unit,
    private val stop: (String?) -> Unit,
    private val navigate: () -> Unit,
    private val clearHistory: () -> Unit,
    private val confirmStopAll: () -> Unit,
    private val headerActions: () -> FrameLayout?,
    private val leadingHeaderActions: () -> FrameLayout?,
    private val historyChanged: (Boolean) -> Unit
) {
    data class Colors(val popup: Int, val card: Int, val control: Int, val text: Int, val muted: Int, val accent: Int, val progressEnd: Int, val buttonSurface: Int)

    private val context = host.context
    private val gravity = Gravity.BOTTOM or if (arabic) Gravity.LEFT else Gravity.RIGHT
    private val rtl = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
    private val scale = context.resources.displayMetrics.density
    private val button = FrameLayout(context).apply {
        background = shape(colors.buttonSurface, 26)
        contentDescription = tr("Transfers", "عمليات النقل")
        elevation = dp(8).toFloat()
        setOnClickListener { animateButton(.88f); navigate() }
    }
    private val icon = UiIcons(context, "sync", colors.text, glyphScale = .82f)
    private val arc = ProgressArc(context)
    private val percent = text("", 13, if (android.graphics.Color.luminance(colors.popup) > .5f)
        0xFF666666.toInt() else 0xFFB8B8B8.toInt()).apply { gravity = Gravity.CENTER; ltr(); alpha = 0f; typeface = Typeface.DEFAULT_BOLD; includeFontPadding = true; maxLines = 1 }
    private var bottom = dp(12)
    private var busy = false
    private var page: LinearLayout? = null
    private var emptyState: TextView? = null
    private var emptySurface: LinearLayout? = null
    private var emptyTitle: TextView? = null
    private var recentDock: LinearLayout? = null
    private var recentEmpty: TextView? = null
    private var viewAllButton: HistoryAction? = null
    private var historyOpen = false
    private var historyButton: HistoryAction? = null
    private var transferTitleRow: LinearLayout? = null
    private var clearHistoryButton: HistoryAction? = null
    private var tabsContainer: View? = null
    private var footerContainer: View? = null
    private var direction = "all"
    private var historyStatus = "all"
    private var historyQuery = ""
    private var historyVisibleLimit = 30
    private var historyRenderLimit = 4
    private var renderHistoryPosted = false
    private val renderHistoryBatch = Runnable {
        renderHistoryPosted = false
        if (attached && opening && historyOpen && page?.isShown == true) {
            historyRenderLimit += 4
            refresh()
        }
    }
    private var loadMoreHistory: HistoryAction? = null
    private val applyHistorySearch = Runnable {
        historyVisibleLimit = 30
        historyRenderLimit = 4
        refresh()
        if (ValueAnimator.areAnimatorsEnabled()) list?.apply {
            animate().cancel(); alpha = .65f; animate().alpha(1f).setDuration(160).start()
        }
    }
    private var allTab: TextView? = null
    private var statusSelector: TextView? = null
    private var externalPageHeader = false
    private var summaryLabel: TextView? = null
    private var sectionLabel: TextView? = null
    private var recentHeading: TextView? = null
    private var recentList: LinearLayout? = null
    private var statusFilters: LinearLayout? = null
    private var heading: TextView? = null
    private var list: LinearLayout? = null
    private var now: LinearLayout? = null
    private var nowLabel: TextView? = null
    private var nowIcon: View? = null
    private var stopAll: View? = null
    private var spin: ObjectAnimator? = null
    private var footerSpin: ObjectAnimator? = null
    private var opening = false
    private var attached = true
    private val rows = linkedMapOf<String, Row>()
    private val tick = object : Runnable {
        override fun run() {
            if (opening && attached) refresh()
        }
    }

    init {
        host.addView(button, position(dp(52), dp(52), bottom))
        button.addView(arc, FrameLayout.LayoutParams(-1, -1))
        button.addView(icon, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        button.addView(percent, FrameLayout.LayoutParams(-1, dp(22), Gravity.BOTTOM).apply { bottomMargin = dp(1) })
        icon.scaleX = 1.3f
        icon.scaleY = 1.3f
        refresh()
    }

    private var navigationMode = false
    private var navigationCaption: TextView? = null

    fun attachToNavigation(container: FrameLayout, caption: TextView, selected: Boolean) {
        navigationMode = true
        arc.visibility = View.VISIBLE
        navigationCaption = caption
        icon.animate().cancel()
        (button.parent as? android.view.ViewGroup)?.removeView(button)
        button.background = null
        button.elevation = 0f
        button.visibility = View.VISIBLE
        button.alpha = 1f
        button.translationY = 0f
        container.addView(button, FrameLayout.LayoutParams(-1, -1))
        icon.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(1) }
        arc.layoutParams = FrameLayout.LayoutParams(dp(50), dp(50), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(2) }
        percent.layoutParams = FrameLayout.LayoutParams(-1, dp(22), Gravity.BOTTOM)
        button.addView(caption, FrameLayout.LayoutParams(-1, dp(23), Gravity.BOTTOM))
        caption.alpha = if (busy) 0f else 1f
        icon.scaleX = 1f
        icon.scaleY = icon.scaleX
        icon.translationY = if (busy) dp(3).toFloat() else 0f
        setNavigationSelected(selected)
    }

    fun setNavigationSelected(selected: Boolean) {
        button.isSelected = selected
        icon.tint = if (selected) colors.accent else colors.muted
        icon.invalidate()
        navigationCaption?.setTextColor(if (selected) colors.text else colors.muted)
    }

    fun ownsTouch(x: Int, y: Int): Boolean {
        val bounds = Rect()
        return button.getGlobalVisibleRect(bounds) && bounds.contains(x, y)
    }

    private var scrollMotion: android.animation.AnimatorSet? = null
    private var scrollHidden = false

    fun setScrollHidden(hidden: Boolean) {
        if (navigationMode) return
        val hide = hidden && page == null
        if (scrollHidden == hide) return
        scrollHidden = hide
        scrollMotion?.cancel()
        button.isEnabled = !hide
        scrollMotion = android.animation.AnimatorSet().apply {
            playTogether(ObjectAnimator.ofFloat(button, "alpha", if (hide) 0f else 1f),
                ObjectAnimator.ofFloat(button, "translationY", if (hide) dp(18).toFloat() else 0f))
            duration = if (ValueAnimator.areAnimatorsEnabled()) 180 else 0
            interpolator = android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)
            start()
        }
    }

    fun updateBottom(px: Int) {
        if (navigationMode || bottom == px) return
        bottom = px
        (button.layoutParams as FrameLayout.LayoutParams).apply { bottomMargin = bottom }.also { button.layoutParams = it }

    }

    fun refresh() {
        if (!attached) return
        val allEvents = ClipVaultEvents.transfers()
        val completed = ClipVaultEvents.completedTransfers()
        val matchingHistory = if (historyOpen) completed.filter(::matches) else emptyList()
        val historyTarget = minOf(historyVisibleLimit, matchingHistory.size)
        val events = if (historyOpen) matchingHistory.take(minOf(historyTarget, historyRenderLimit)) else allEvents.filter { it.active } + completed.take(1)
        if (historyOpen && historyRenderLimit < historyTarget && !renderHistoryPosted) {
            renderHistoryPosted = true
            host.postOnAnimation(renderHistoryBatch)
        }
        loadMoreHistory?.visibility = if (historyOpen && matchingHistory.size > historyVisibleLimit) View.VISIBLE else View.GONE
        val active = allEvents.count { it.active }
        val working = syncing() || active > 0
        val progress = ClipVaultEvents.batchPercent()
        percent.text = progress?.let { "$it%" } ?: "…"
        arc.progress = progress
        arc.visibility = View.VISIBLE
        if (working != busy) {
            busy = working
            arc.animate().alpha(if (busy) 1f else 0f).setDuration(220).start()
            percent.animate().alpha(if (busy) 1f else 0f).setDuration(220).start()
            icon.animate().cancel()
            navigationCaption?.animate()?.alpha(if (busy) 0f else 1f)?.setDuration(220)?.start()
            if (busy) {
                icon.animate().scaleX(1f).scaleY(1f)
                    .translationY(if (navigationMode) dp(3).toFloat() else -dp(6).toFloat()).setDuration(240).start()
                spin = rotate(icon, 1350)
            } else {
                spin?.cancel()
                val angle = icon.rotation % 360f
                icon.rotation = angle
                icon.animate().rotation(if (angle == 0f) 0f else 360f).scaleX(if (navigationMode) 1f else 1.3f).scaleY(if (navigationMode) 1f else 1.3f)
                    .translationY(0f).setDuration(240).start()
            }
        }
        heading?.text = if (historyOpen) tr("Transfer history", "سجل النقل") else tr("Transfers", "عمليات النقل")
        historyButton?.update(tr("Transfers", "النقل"), "back")
        historyButton?.visibility = if (historyOpen) View.VISIBLE else View.GONE
        clearHistoryButton?.visibility = if (historyOpen) View.VISIBLE else View.GONE
        clearHistoryButton?.isEnabled = completed.isNotEmpty()
        clearHistoryButton?.alpha = if (completed.isNotEmpty()) 1f else .45f
        tabsContainer?.visibility = View.VISIBLE
        statusFilters?.visibility = if (historyOpen) View.VISIBLE else View.GONE
        footerContainer?.visibility = if (!historyOpen && active > 0) View.VISIBLE else View.GONE
        now?.visibility = if (historyOpen) View.GONE else View.VISIBLE
        val live = allEvents.filter { it.active }
        val rate = live.sumOf { it.bytesPerSecond }
        summaryLabel?.text = if (historyOpen) tr("${completed.size} saved transfers", "${completed.size} عملية محفوظة")
            else tr("$active active transfers", "$active عمليات نشطة") + " · " + size(live.sumOf { (it.total - it.bytes).coerceAtLeast(0) }) +
                tr(" remaining", " متبقية") + if (rate > 0) " · ${size(rate)}/s" else ""
        summaryLabel?.visibility = if (!historyOpen && active > 0) View.VISIBLE else View.GONE
        sectionLabel?.text = if (historyOpen) tr("Transfer history", "سجل النقل") else tr("Active transfers", "العمليات الجارية")
        sectionLabel?.visibility = if (historyOpen || active == 0) View.GONE else View.VISIBLE
        recentDock?.visibility = if (historyOpen) View.GONE else View.VISIBLE
        recentEmpty?.visibility = if (completed.isEmpty()) View.VISIBLE else View.GONE
        viewAllButton?.isEnabled = completed.isNotEmpty()
        viewAllButton?.alpha = if (completed.isEmpty()) .45f else 1f
        val container = list ?: return
        val wanted = events.mapTo(hashSetOf()) { it.transferId }
        for (id in rows.keys.filter { it !in wanted }) rows.remove(id)?.let { old ->
            old.bar.dispose()
            val parent = old.view.parent as? android.view.ViewGroup
            // A recent-item replacement must not briefly reserve two rows and
            // push the active area upwards. Its replacement still fades in.
            if (!historyOpen && parent === recentList) parent?.removeView(old.view)
            else if (ValueAnimator.areAnimatorsEnabled()) old.view.animate().alpha(0f).setDuration(160)
                .withEndAction { parent?.removeView(old.view) }.start()
            else parent?.removeView(old.view)
        }
        var mainOrder = 0
        var recentOrder = 0
        for (event in events) {
            val row = rows.getOrPut(event.transferId) { Row(event) }
            val parent = if (!historyOpen && !event.active) recentList ?: container else container
            if (row.view.parent !== parent) {
                (row.view.parent as? android.view.ViewGroup)?.removeView(row.view)
                parent.addView(row.view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                if (ValueAnimator.areAnimatorsEnabled()) {
                    row.view.alpha = 0f; row.view.translationY = dp(5).toFloat()
                    row.view.animate().alpha(1f).translationY(0f).setDuration(180).start()
                }
            }
            val order = if (parent === container) mainOrder++ else recentOrder++
            if (parent.indexOfChild(row.view) != order) {
                parent.removeView(row.view); parent.addView(row.view, order)
            }
            row.bind(event)
            row.view.visibility = if ((!historyOpen && !event.active) || matches(event)) View.VISIBLE else View.GONE
        }
        val filterEvents = if (historyOpen) completed else live
        val count = if (direction == "all") filterEvents.size else filterEvents.count { it.direction == direction }
        allTab?.text = when(direction) {
            "upload" -> tr(if (historyOpen) "Sent" else "Uploads", if (historyOpen) "المرسلة" else "الرفع")
            "download" -> tr(if (historyOpen) "Received" else "Downloads", if (historyOpen) "المستلمة" else "التنزيل")
            else -> tr("All", "الكل")
        } + " · $count"
        statusSelector?.text = when(historyStatus) {
            "completed" -> tr("Completed", "مكتمل")
            "failed" -> tr("Failed", "فشل")
            "cancelled" -> tr("Cancelled", "ملغى")
            else -> tr("All statuses", "كل الحالات")
        }
        styleFilter(allTab, true)
        styleFilter(statusSelector, historyStatus != "all")
        val nothing = if (historyOpen) completed.none(::matches) else live.none(::matches)
        emptyTitle?.text = if (historyOpen || live.isNotEmpty()) tr("No matching transfers", "لا توجد عمليات مطابقة")
            else tr("No current transfers", "لا توجد عمليات نقل حاليًا")
        emptyState?.text = if (historyOpen) tr("Saved transfers appear here when they match your filters", "تظهر العمليات المحفوظة هنا عندما تطابق الفلاتر")
            else if (live.isNotEmpty()) tr("Choose another direction to see current transfers", "اختر اتجاهًا آخر لعرض العمليات الحالية")
            else tr("New transfers will appear here when you exchange content with your devices", "ستظهر عمليات النقل الجديدة هنا أثناء تبادل المحتوى بين أجهزتك")
        val emptyVisibility = if (nothing) View.VISIBLE else View.GONE
        emptySurface?.let { empty ->
            if (empty.visibility != emptyVisibility) {
                empty.visibility = emptyVisibility
                if (nothing && ValueAnimator.areAnimatorsEnabled()) {
                    empty.alpha = 0f; empty.animate().alpha(1f).setDuration(180).start()
                }
            }
        }
        stopAll?.visibility = if (active > 0) View.VISIBLE else View.GONE
        stopAll?.isEnabled = live.any { it.state == State.ACTIVE }
        val hasPeer = paired()
        nowLabel?.text = when {
            working -> tr("Syncing…", "جارٍ المزامنة…")
            else -> tr("Sync now", "مزامنة الآن")
        }
        now?.isEnabled = hasPeer && !working
        now?.alpha = if (hasPeer && !working) 1f else .55f
        pairHint?.visibility = if (historyOpen || hasPeer || working) View.GONE else View.VISIBLE
        if (working && footerSpin == null) footerSpin = nowIcon?.let { rotate(it, 950) }
        if (!working) {
            footerSpin?.cancel()
            footerSpin = null
            nowIcon?.rotation = 0f
        }
        host.removeCallbacks(tick)
        if (opening && active > 0) host.postDelayed(tick, 500)
    }

    fun dispose() {
        scrollMotion?.cancel()
        attached = false
        spin?.cancel()
        icon.animate().cancel()
        clearPage()
    }

    private fun matches(event: ClipVaultEvents.Transfer): Boolean =
        (direction == "all" || event.direction == direction) && (!historyOpen || when(historyStatus) {
            "completed" -> event.state == State.COMPLETE
            "failed" -> event.state == State.FAILED
            "cancelled" -> event.state == State.CANCELLED
            else -> true
        }) && (!historyOpen || historyQuery.isBlank() ||
            (event.name + " " + event.peer + " " + event.state.name).contains(historyQuery.trim(), ignoreCase = true))

    private fun filterSurface(selected: Boolean): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR, intArrayOf(
            androidx.core.graphics.ColorUtils.blendARGB(colors.buttonSurface, colors.accent, if (selected) .13f else .04f), colors.card)).apply {
        cornerRadius = dp(13).toFloat()
        setStroke(dp(1), androidx.core.graphics.ColorUtils.blendARGB(this@TransfersOverlay.colors.control,
            this@TransfersOverlay.colors.accent, if (selected) .4f else .22f))
    }

    private fun filterControl(label: TextView, glyph: String, click: (View) -> Unit): LinearLayout = line().apply {
        tag = "transfer-filter"
        setPadding(dp(11), 0, dp(10), 0)
        background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(
            androidx.core.graphics.ColorUtils.setAlphaComponent(colors.accent, 35)), filterSurface(false), shape(-1, 13))
        addView(UiIcons(context, glyph, colors.accent, glyphScale = .85f), LinearLayout.LayoutParams(dp(17), dp(17)).apply { marginEnd = dp(8) })
        label.gravity = (if (arabic) Gravity.RIGHT else Gravity.LEFT) or Gravity.CENTER_VERTICAL
        label.maxLines = 1; label.ellipsize = android.text.TextUtils.TruncateAt.END
        addView(label, LinearLayout.LayoutParams(0, -1, 1f))
        addView(UiIcons(context, "chevron-down", colors.muted, glyphScale = .9f),
            LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(6) })
        isFocusable = true
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Spinner"
                info.isClickable = true
                info.setCanOpenPopup(true)
            }
        }
        setOnClickListener { pulse(this); click(this) }
    }

    private fun styleFilter(tab: TextView?, selected: Boolean) {
        tab ?: return
        tab.setTextColor(colors.text)
        val control = tab.parent as? LinearLayout ?: return
        control.contentDescription = (if (tab === allTab) tr("Transfer direction", "اتجاه النقل") else tr("Transfer status", "حالة النقل")) + ": " + tab.text
        if (control.isSelected == selected) return
        control.isSelected = selected
        control.background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(
            androidx.core.graphics.ColorUtils.setAlphaComponent(colors.accent, 35)), filterSurface(selected), shape(-1, 13))
    }

    fun setHistoryQuery(query: String) {
        if (historyQuery == query) return
        historyQuery = query
        host.removeCallbacks(applyHistorySearch)
        host.postDelayed(applyHistorySearch, 150)
    }
    fun isHistoryPage() = historyOpen
    fun closeHistory(): Boolean {
        if (!historyOpen) return false
        toggleHistory()
        return true
    }

    private fun chooseFilter(anchor: View, title: String, choices: List<Pair<String, String>>, current: String, selected: (String) -> Unit) {
        val body = column().apply {
            layoutDirection = rtl
            setPadding(dp(6), dp(8), dp(6), dp(6))
            background = filterSurface(false)
        }
        body.addView(text(title, 11, colors.muted, true).apply { setPadding(dp(10), dp(4), dp(10), dp(9)) })
        val width = minOf(dp(260), context.resources.displayMetrics.widthPixels - dp(32))
        val popup = android.widget.PopupWindow(body, width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(filterSurface(false)); elevation = dp(8).toFloat()
            isOutsideTouchable = true
            animationStyle = com.clipvault.android.R.style.ClipVaultPopupAnimation
        }
        for ((id, caption) in choices) {
            val chosen = id == current
            val option = line().apply {
                setPadding(dp(10), 0, dp(10), 0)
                background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(
                    androidx.core.graphics.ColorUtils.setAlphaComponent(colors.accent, 35)),
                    if (chosen) filterSurface(true) else shape(colors.popup, 10), shape(-1, 10))
                val glyph = when(id) { "upload" -> "up"; "download" -> "down"; "completed" -> "status-complete"; "failed" -> "status-failed"; "cancelled" -> "status-cancelled"; else -> "filter" }
                val outcomeColor = when(id) {
                    "completed" -> 0xFF287F58.toInt()
                    "failed" -> 0xFFBB4355.toInt()
                    else -> if (chosen) colors.accent else colors.muted
                }
                addView(UiIcons(context, glyph, outcomeColor, glyphScale = .95f),
                    LinearLayout.LayoutParams(dp(19), dp(19)).apply { marginEnd = dp(11) })
                addView(text(caption, 13, colors.text, chosen), LinearLayout.LayoutParams(0, -2, 1f))
                addView(UiIcons(context, "check", colors.accent, glyphScale = .8f).apply {
                    visibility = if (chosen) View.VISIBLE else View.INVISIBLE
                }, LinearLayout.LayoutParams(dp(17), dp(17)))
                isFocusable = true; contentDescription = caption; isSelected = chosen
                setOnClickListener { pulse(this); selected(id); popup.dismiss() }
            }
            body.addView(option, LinearLayout.LayoutParams(-1, dp(46)).apply { bottomMargin = dp(3) })
        }
        popup.showAsDropDown(anchor, 0, dp(6), Gravity.START)
    }

    private var pairHint: TextView? = null

    private fun animateButton(scale: Float) {
        button.animate().cancel()
        button.animate().scaleX(scale).scaleY(scale).setDuration(85).withEndAction {
            button.animate().scaleX(1f).scaleY(1f).setDuration(190)
                .setInterpolator(android.view.animation.OvershootInterpolator(.85f)).start()
        }.start()
    }

    fun createPage(): View {
        clearPage()
        opening = true
        val panel = column().apply {
            layoutDirection = rtl; background = shape(colors.popup, 18)
            setPadding(dp(12), dp(4), dp(12), dp(12))
        }
        val titleRow = line().also { transferTitleRow = it }
        val externalHeader = headerActions()
        externalPageHeader = externalHeader != null
        if (!externalPageHeader) {
            heading = text("", 20, colors.text, true)
            titleRow.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        }
        historyButton = HistoryAction(tr("Transfers", "النقل"), "back", false) { toggleHistory() }
        val leadingHeader = leadingHeaderActions()
        if (leadingHeader != null) {
            leadingHeader.removeAllViews()
            leadingHeader.addView(historyButton, FrameLayout.LayoutParams(-2, dp(34), Gravity.CENTER_VERTICAL))
        } else titleRow.addView(historyButton, LinearLayout.LayoutParams(-2, dp(34)))
        clearHistoryButton = HistoryAction(tr("Clear", "مسح"), "trash", true) { clearHistory() }
            .apply { contentDescription = tr("Clear History", "مسح السجل") }
        titleRow.addView(clearHistoryButton, LinearLayout.LayoutParams(-2, dp(34)).apply { marginStart = dp(8) })
        now = line().apply {
            setPadding(dp(12), 0, dp(12), 0)
            background = filterSurface(true)
            setOnClickListener { if (paired() && !syncing()) { pulse(this); sync() } }
        }
        nowIcon = UiIcons(context, "sync", colors.text, glyphScale = .85f)
        nowLabel = text("", 12, colors.text, true)
        now?.addView(nowIcon, LinearLayout.LayoutParams(dp(17), dp(17)).apply { marginEnd = dp(7) })
        now?.addView(nowLabel)
        titleRow.addView(now, LinearLayout.LayoutParams(-2, dp(36)))
        if (externalHeader != null) {
            externalHeader.removeAllViews()
            externalHeader.addView(titleRow, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL))
        } else panel.addView(titleRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        summaryLabel = text("", 12, colors.text, true).apply {
            background = filterSurface(false); setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        panel.addView(summaryLabel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        val tabs = line().also { tabsContainer = it }
        allTab = text("", 12, colors.text, true)
        val directionControl = filterControl(allTab!!, "filter") { anchor ->
            chooseFilter(anchor, tr("Transfer direction", "اتجاه النقل"), listOf("all" to tr("All transfers", "كل العمليات"),
                "upload" to tr(if (historyOpen) "Sent" else "Uploads", if (historyOpen) "المرسلة" else "الرفع"),
                "download" to tr(if (historyOpen) "Received" else "Downloads", if (historyOpen) "المستلمة" else "التنزيل")), direction) { next -> switchDirection(next, anchor) }
        }
        tabs.addView(directionControl, LinearLayout.LayoutParams(0, dp(40), 1f))
        statusFilters = line()
        statusSelector = text("", 12, colors.text, true)
        val statusControl = filterControl(statusSelector!!, "history") { anchor ->
            chooseFilter(anchor, tr("Transfer status", "حالة النقل"), listOf("all" to tr("All statuses", "كل الحالات"),
                "completed" to tr("Completed", "مكتمل"), "failed" to tr("Failed", "فشل"), "cancelled" to tr("Cancelled", "ملغى")), historyStatus) { next ->
                historyStatus = next; historyVisibleLimit = 30; refresh()
                if (ValueAnimator.areAnimatorsEnabled()) list?.apply { alpha = .6f; animate().alpha(1f).setDuration(180).start() }
            }
        }
        statusFilters?.addView(statusControl, LinearLayout.LayoutParams(-1, dp(40)))
        tabs.addView(statusFilters, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(8) })
        panel.addView(tabs)
        val content = FrameLayout(context)
        val scroll = ScrollView(context).apply { isFillViewport = true; ScrollIndicators.apply(this, arabic, colors.muted) }
        val scrollBody = column()
        val section = line().also { footerContainer = it }
        sectionLabel = text("", 14, colors.text, true)
        section.addView(sectionLabel, LinearLayout.LayoutParams(0, -2, 1f))
        stopAll = action(tr("■ Stop all", "■ إيقاف الكل")) { confirmStopAll() }
        section.addView(stopAll, LinearLayout.LayoutParams(-2, dp(34)))
        scrollBody.addView(section, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        list = column(); scrollBody.addView(list)
        loadMoreHistory = HistoryAction(tr("Show more", "عرض المزيد"), "down", false) {
            historyVisibleLimit += 30
            refresh()
        }
        scrollBody.addView(loadMoreHistory, LinearLayout.LayoutParams(-2, dp(34)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })
        scroll.addView(scrollBody)
        content.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        val emptyCard = EmptyContentCard(context, arabic, colors, "sync")
        emptySurface = emptyCard
        emptyTitle = emptyCard.titleView
        emptyState = emptyCard.subtitleView
        pairHint = text(tr("Pair a device first", "اربط جهازًا أولًا"), 12, colors.accent).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) }
        emptySurface?.addView(pairHint)
        content.addView(emptySurface, FrameLayout.LayoutParams(-1, -1))
        panel.addView(content, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) })
        recentDock = column().apply { layoutDirection = rtl }
        val recentTitleRow = line()
        recentHeading = text(tr("Recent history", "السجل الأخير"), 14, colors.text, true)
        recentTitleRow.addView(recentHeading, LinearLayout.LayoutParams(0, -2, 1f))
        viewAllButton = HistoryAction(tr("View all", "عرض الكل"), "history", false) { toggleHistory() }
        recentTitleRow.addView(viewAllButton, LinearLayout.LayoutParams(-2, dp(32)))
        recentDock?.addView(recentTitleRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12); bottomMargin = dp(8) })
        recentList = column(); recentDock?.addView(recentList)
        recentEmpty = text(tr("No saved transfers yet", "لا توجد عمليات محفوظة بعد"), 12, colors.muted).apply { setPadding(0, dp(6), 0, dp(6)) }
        recentDock?.addView(recentEmpty)
        panel.addView(recentDock, LinearLayout.LayoutParams(-1, -2))
        page = panel
        if (!navigationMode) button.visibility = View.GONE
        refresh(); historyChanged(historyOpen)
        if (ValueAnimator.areAnimatorsEnabled()) {
            panel.alpha = 0f; panel.translationY = dp(8).toFloat()
            panel.animate().alpha(1f).translationY(0f).setDuration(200)
                .setInterpolator(android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)).start()
        }
        return panel
    }

    private fun toggleHistory() {
        historyOpen = !historyOpen
        historyChanged(historyOpen)
        direction = "all"; historyStatus = "all"
        historyVisibleLimit = 30
        historyRenderLimit = 4
        historyButton?.let(::pulse)
        rows.values.forEach { it.bar.dispose() }
        rows.clear(); list?.removeAllViews(); recentList?.removeAllViews()
        refresh()
        page?.animate()?.cancel()
        if (ValueAnimator.areAnimatorsEnabled()) page?.apply {
            alpha = .65f; translationY = dp(5).toFloat()
            animate().alpha(1f).translationY(0f).setDuration(200)
                .setInterpolator(android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)).start()
        }
    }

    private fun pulse(view: View) {
        ObjectAnimator.ofPropertyValuesHolder(view,
            android.animation.PropertyValuesHolder.ofFloat("scaleX", 1f, .97f, 1f),
            android.animation.PropertyValuesHolder.ofFloat("scaleY", 1f, .97f, 1f)).apply {
            duration = if (ValueAnimator.areAnimatorsEnabled()) 180 else 0
            start()
        }
    }

    private fun switchDirection(next: String, tab: View?) {
        if (next == direction) return
        val forward = next == "download"
        direction = next
        historyVisibleLimit = 30
        historyRenderLimit = 4
        tab?.let(::pulse)
        refresh()
        if (ValueAnimator.areAnimatorsEnabled()) list?.apply {
            animate().cancel()
            alpha = .45f
            translationX = dp(if (forward != arabic) 8 else -8).toFloat()
            animate().alpha(1f).translationX(0f).setDuration(180)
                .setInterpolator(android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)).start()
        }
    }

    fun animatePageExit(finished: () -> Unit): Boolean {
        val surface = page ?: return false
        surface.animate().cancel()
        surface.animate().alpha(0f).translationY(dp(6).toFloat())
            .setDuration(if (ValueAnimator.areAnimatorsEnabled()) 160 else 0)
            .withEndAction(finished).start()
        return true
    }

    private fun clearPage() {
        host.removeCallbacks(applyHistorySearch)
        host.removeCallbacks(renderHistoryBatch); renderHistoryPosted = false
        historyRenderLimit = 4
        loadMoreHistory = null
        historyVisibleLimit = 30
        page?.animate()?.withEndAction(null)?.cancel()
        page = null
        opening = false
        clearHistoryButton = null
        transferTitleRow?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        transferTitleRow = null
        historyButton?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        historyButton = null; tabsContainer = null; footerContainer = null
        emptyState = null; emptySurface = null; emptyTitle = null
        recentDock = null; recentEmpty = null; viewAllButton = null
        list = null; recentList = null; recentHeading = null; sectionLabel = null
        summaryLabel = null; allTab = null; statusSelector = null; statusFilters = null
        heading = null
        now = null
        nowIcon = null
        nowLabel = null
        stopAll = null
        pairHint = null
        footerSpin?.cancel()
        footerSpin = null
        rows.values.forEach { it.bar.dispose() }
        rows.clear()
        host.removeCallbacks(tick)
    }

    private inner class Row(initial: ClipVaultEvents.Transfer) {
        private var event = initial
        private var previousState: State? = null
        private var detailsOpen = false
        private var routeText = ""
        private val outcomeIcon = FrameLayout(context)
        private val timestamp = text("", 11, colors.muted).apply { ltr(); gravity = Gravity.CENTER_VERTICAL }
        val view = column().apply {
            layoutDirection = rtl
            setPadding(dp(12), dp(12), dp(12), dp(12))
            val neutral = if (android.graphics.Color.luminance(colors.popup) > .5f) 0xFFF5F4FA.toInt() else 0xFF20222E.toInt()
            background = shape(androidx.core.graphics.ColorUtils.blendARGB(colors.popup, neutral, .65f), 15).apply {
                setStroke(dp(1), androidx.core.graphics.ColorUtils.blendARGB(this@TransfersOverlay.colors.control,
                    this@TransfersOverlay.colors.muted, .16f))
            }
        }
        val bar = FillBar(context)
        private val stateLabel = text("", 12, colors.text, true)
        private val details = text("", 12, colors.muted).apply { ltr() }
        private val speed = text("", 11, colors.muted).apply { ltr(); maxWidth = dp(130); maxLines = 2 }
        private val badge = text("", 13, colors.text, true).apply { gravity = Gravity.CENTER; ltr() }
        private val expanded = text("", 12, colors.muted).apply {
            visibility = View.GONE; setPadding(0, dp(10), 0, 0)
        }
        private val meter: View
        private val metrics: View
        private val stopRow = FrameLayout(context).apply {
            val ink = if (android.graphics.Color.luminance(colors.popup) > .5f) 0xFFB73244.toInt() else 0xFFFF8D98.toInt()
            val surface = shape(androidx.core.graphics.ColorUtils.blendARGB(colors.control, ink, .09f), 13).apply {
                setStroke(dp(1), androidx.core.graphics.ColorUtils.blendARGB(this@TransfersOverlay.colors.control, ink, .28f))
            }
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(
                androidx.core.graphics.ColorUtils.setAlphaComponent(ink, 45)), surface, shape(-1, 13))
            contentDescription = tr("Stop transfer", "إيقاف النقل") + ": " + initial.name
            isFocusable = true
            addView(View(context).apply { background = shape(ink, 2) }, FrameLayout.LayoutParams(dp(11), dp(11), Gravity.CENTER))
            setOnClickListener { pulse(this); stop(event.transferId) }
        }
        init {
            val header = line()
            val spec = FileTypeIcons.forName(initial.name, initial.kind == "Folder")
            header.addView(FrameLayout(context).apply {
                background = shape(spec.color, 11)
                addView(UiIcons(context, spec.icon, spec.ink, glyphScale = .86f), FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) })
            val names = column()
            names.addView(text(initial.name, 14, colors.text, true).apply {
                maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG_LTR
                gravity = if (arabic) Gravity.RIGHT else Gravity.LEFT
            })
            val remote = initial.peer.replace(Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d+)?\\b"), "")
                .replace(Regex("(?<![\\w])(?:[0-9a-fA-F]{0,4}:){2,}[0-9a-fA-F]{0,4}(?:%\\w+)?"), "")
                .trim(' ', '(', ')', '[', ']', '-', ':', '·').ifBlank { tr("Paired device", "جهاز مقترن") }
            val local = android.os.Build.MODEL
            val route = if (initial.direction == "upload") "$local → $remote" else "$remote → $local"
            routeText = route
            names.addView(text(route, 11, colors.muted).apply {
                maxLines = 2; textDirection = View.TEXT_DIRECTION_FIRST_STRONG_LTR
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            header.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
            val status = column().apply { gravity = Gravity.CENTER }
            status.addView(badge, LinearLayout.LayoutParams(dp(46), dp(23)))
            status.addView(stopRow, LinearLayout.LayoutParams(dp(44), dp(44)))
            header.addView(status, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
            view.addView(header)
            val metadata = line()
            metadata.addView(details, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })
            metadata.addView(timestamp, LinearLayout.LayoutParams(-2, -2))
            view.addView(metadata, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            meter = bar
            view.addView(bar, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(10) })
            val footer = line()
            val outcome = line()
            outcome.addView(outcomeIcon, LinearLayout.LayoutParams(dp(25), dp(25)).apply { marginEnd = dp(6) })
            outcome.addView(stateLabel)
            footer.addView(outcome, LinearLayout.LayoutParams(0, -2, 1f))
            footer.addView(speed)
            val detailsChevron = UiIcons(context, "chevron-down", colors.muted, glyphScale = .9f)
            val more = line().apply {
                gravity = Gravity.CENTER
                background = shape(androidx.core.graphics.ColorUtils.blendARGB(colors.control, colors.popup, .25f), 10)
                setPadding(dp(10), dp(6), dp(8), dp(6))
                contentDescription = tr("Transfer details", "تفاصيل النقل")
                isFocusable = true
                addView(text(tr("Details", "تفاصيل"), 12, colors.muted, true))
                addView(detailsChevron, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(5) })
                setOnClickListener {
                    detailsOpen = !detailsOpen
                    detailsChevron.animate().cancel()
                    if (ValueAnimator.areAnimatorsEnabled()) detailsChevron.animate().rotation(if (detailsOpen) 180f else 0f).setDuration(180).start()
                    else detailsChevron.rotation = if (detailsOpen) 180f else 0f
                    expanded.animate().withEndAction(null).cancel()
                    if (detailsOpen) { expanded.visibility = View.VISIBLE; expanded.alpha = 0f }
                    if (ValueAnimator.areAnimatorsEnabled()) expanded.animate().alpha(if (detailsOpen) 1f else 0f)
                        .setDuration(180).withEndAction { if (!detailsOpen) expanded.visibility = View.GONE }.start()
                    else { expanded.visibility = if (detailsOpen) View.VISIBLE else View.GONE; expanded.alpha = 1f }
                }
            }
            footer.addView(more)
            metrics = footer
            view.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
            view.addView(expanded)
        }
        fun bind(value: ClipVaultEvents.Transfer) {
            if (previousState != null && !value.active && event == value) return
            event = value
            val status = when(value.state) {
                State.COMPLETE -> tr("Completed", "مكتمل")
                State.CANCELLED -> tr("Cancelled", "ملغى")
                State.FAILED -> tr("Failed", "فشل")
                State.STOPPING -> tr("Stopping…", "جارٍ الإيقاف…")
                else -> if (value.direction == "upload") tr("Sending", "إرسال") else tr("Receiving", "استقبال")
            }
            val light = android.graphics.Color.luminance(colors.popup) > .5f
            val ink = when(value.state) {
                State.COMPLETE -> if (light) 0xFF15794F.toInt() else 0xFF44D3A2.toInt()
                State.FAILED -> if (light) 0xFFB73244.toInt() else 0xFFFF7B86.toInt()
                State.CANCELLED -> if (light) 0xFF8C5B12.toInt() else 0xFFF7BF68.toInt()
                else -> colors.muted
            }
            stateLabel.text = status; stateLabel.setTextColor(ink)
            badge.visibility = if (value.active) View.VISIBLE else View.GONE
            badge.text = "${value.fraction}%"
            badge.setTextColor(colors.text)
            outcomeIcon.visibility = if (value.active) View.GONE else View.VISIBLE
            if (previousState != value.state) {
                outcomeIcon.removeAllViews()
                val glyph = when(value.state) { State.COMPLETE -> "status-complete"; State.FAILED -> "status-failed"; else -> "status-cancelled" }
                val glyphInk = when(value.state) { State.COMPLETE -> 0xFF287F58.toInt(); State.FAILED -> 0xFFBB4355.toInt(); else -> ink }
                outcomeIcon.addView(UiIcons(context, glyph, glyphInk, glyphScale = 1f), FrameLayout.LayoutParams(-1, -1))
            }
            meter.visibility = if (value.active) View.VISIBLE else View.GONE
            stopRow.visibility = if (value.active) View.VISIBLE else View.GONE
            stopRow.isEnabled = value.state == State.ACTIVE
            stopRow.alpha = if (stopRow.isEnabled) 1f else .45f
            val rate = value.bytesPerSecond
            val eta = if (value.active && rate > 0 && value.total > value.bytes) {
                val seconds = ((value.total - value.bytes) / rate).coerceAtLeast(1)
                if (seconds >= 60) tr("${seconds / 60}m left", "${seconds / 60} د متبقية") else tr("${seconds}s left", "${seconds} ث متبقية")
            } else ""
            speed.text = if (value.active && rate > 0) "${size(rate)}/s" + if (eta.isEmpty()) "" else " · $eta" else ""
            val date = if (!value.active && value.completedAt > 0) java.text.SimpleDateFormat("dd/MM/yy h:mm a", java.util.Locale.US).format(java.util.Date(value.completedAt)) else ""
            details.text = if (value.active) "${size(value.bytes.coerceIn(0, value.total))} / ${size(value.total)}" else size(value.total)
            timestamp.text = date
            timestamp.visibility = if (value.active || date.isEmpty()) View.GONE else View.VISIBLE
            expanded.text = value.name + "\n" + routeText + "\n" + status + " · " + details.text +
                (if (date.isEmpty()) "" else "\n$date") + (if (speed.text.isEmpty()) "" else "\n" + speed.text)
            if (value.active) bar.update(value.fraction)
            if (previousState != null && previousState != value.state && ValueAnimator.areAnimatorsEnabled()) {
                stateLabel.alpha = .4f; stateLabel.animate().alpha(1f).setDuration(180).start()
            }
            previousState = value.state
        }
    }

    private inner class ProgressArc(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = Paint.Cap.ROUND
        }
        private val bounds = RectF()
        var progress: Int? = null
            set(value) { field = value; invalidate() }
        init { alpha = 0f }
        override fun onDraw(canvas: Canvas) {
            val value = (progress ?: 0).coerceIn(0, 100)
            val pad = dp(3).toFloat()
            bounds.set(pad, pad, width - pad, height - pad)
            val gray = if (android.graphics.Color.luminance(colors.popup) > .5f) 0xFF666666.toInt() else 0xFFB8B8B8.toInt()
            paint.color = androidx.core.graphics.ColorUtils.setAlphaComponent(gray, 45)
            canvas.drawArc(bounds, 180f, 180f, false, paint)
            paint.color = gray
            if (value > 0) canvas.drawArc(bounds, 180f, 180f * value / 100, false, paint)
        }
    }

    private inner class FillBar(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var fill = 0f
        private var target = -1
        override fun onDraw(canvas: Canvas) {
            val radius = height / 2f
            paint.shader = null
            paint.color = colors.control
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, paint)
            val length = width * fill
            if (length <= 0) return
            paint.shader = android.graphics.LinearGradient(0f, 0f, length, 0f,
                intArrayOf(colors.accent, colors.progressEnd), null,
                android.graphics.Shader.TileMode.CLAMP)
            canvas.drawRoundRect(0f, 0f, length, height.toFloat(), radius, radius, paint)
        }
        fun update(percent: Int) {
            if (target == percent) return
            target = percent
            // Data position must match the badge/byte snapshot, including fast transfers.
            fill = percent.coerceIn(0, 100) / 100f
            invalidate()
        }
        fun dispose() = Unit
    }

    private fun position(width: Int, height: Int, bottom: Int) = FrameLayout.LayoutParams(width, height, gravity).apply {
        setMargins(dp(15), 0, dp(15), bottom)
    }
    private fun rotate(view: View, millis: Long) = ObjectAnimator.ofFloat(view, View.ROTATION, view.rotation, view.rotation + 360f).apply {
        duration = millis
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        start()
    }
    fun setStandaloneVisible(visible: Boolean) {
        if (!navigationMode) button.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private inner class HistoryAction(title: String, glyph: String, destructive: Boolean, click: () -> Unit) : LinearLayout(context) {
        private val ink = if (destructive) androidx.core.graphics.ColorUtils.blendARGB(colors.text, 0xFFE47387.toInt(), .72f) else colors.text
        private val caption = text(title, 12, ink, true)
        private var symbol = UiIcons(context, glyph, ink, glyphScale = .85f)
        private var currentGlyph = glyph
        init {
            orientation = HORIZONTAL; gravity = Gravity.CENTER
            layoutDirection = rtl
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                androidx.core.graphics.ColorUtils.blendARGB(colors.control, if (destructive) 0xFFE47387.toInt() else colors.accent, .09f), colors.card)).apply {
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), androidx.core.graphics.ColorUtils.blendARGB(this@TransfersOverlay.colors.control, ink, .2f))
            }
            if (arabic && glyph == "back") symbol.scaleX = -1f
            addView(symbol, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) })
            addView(caption)
            setOnClickListener { pulse(this); click() }
        }
        fun update(title: String, glyph: String) {
            caption.text = title; contentDescription = title
            if (glyph != currentGlyph) {
                val params = symbol.layoutParams
                removeView(symbol)
                symbol = UiIcons(context, glyph, ink, glyphScale = .85f)
                if (arabic && glyph == "back") symbol.scaleX = -1f
                addView(symbol, 0, params); currentGlyph = glyph
            }
        }
    }

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun line() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun text(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun action(label: String, description: String = label, click: () -> Unit) = text(label, 13, colors.text).apply {
        gravity = Gravity.CENTER
        contentDescription = description
        setPadding(dp(9), 0, dp(9), 0)
        background = shape(colors.control, 10)
        setOnClickListener { click() }
    }
    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun TextView.ltr() { textDirection = View.TEXT_DIRECTION_LTR }
    private fun tr(english: String, arabicText: String) = if (arabic) arabicText else english
    private fun dp(value: Int) = (value * scale + .5f).toInt()
    private fun size(bytes: Long) = ByteSizeFormatter.format(bytes)
}
