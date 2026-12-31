/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates.horizontal

import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.annotation.Keep
import androidx.core.view.doOnNextLayout
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.RecyclerView
import com.google.android.flexbox.FlexboxLayoutManager
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.JustifyContent
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FcitxEvent.PagedCandidateEvent
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.input.effects.EffectMode
import org.fcitx.fcitx5.android.input.effects.EffectTrigger
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.BooleanKey.ExpandedCandidatesEmpty
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.TransitionEvent.ExpandedCandidatesUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.candidates.CandidateViewHolder
import org.fcitx.fcitx5.android.input.candidates.expanded.decoration.FlexboxVerticalDecoration
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AlwaysFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AutoFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.NeverFillWidth
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.inputView
import org.fcitx.fcitx5.android.input.dependency.theme
import org.mechdancer.dependency.DynamicScope
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import timber.log.Timber

class HorizontalCandidateComponent :
        UniqueViewComponent<HorizontalCandidateComponent, RecyclerView>(), InputBroadcastReceiver {

    private val context by manager.context()
    private val fcitx by manager.fcitx()
    private val theme by manager.theme()
    private val inputView by manager.inputView()
    private val bar: KawaiiBarComponent by manager.must()
    private val service: FcitxInputMethodService by manager.inputMethodService()

    private var pendingFlyText: String? = null
    private var pendingFlyX = 0f
    private var pendingFlyY = 0f

    fun prepareFlyAnimation(text: String, sourceView: View) {
        pendingFlyText = text
        val loc = intArrayOf(0, 0)
        sourceView.getLocationOnScreen(loc)
        pendingFlyX = loc[0].toFloat() + sourceView.width / 2f
        pendingFlyY = loc[1].toFloat() + sourceView.height / 2f
        // Aim the commit-particle burst at the picked candidate, not the whole bar.
        service.effectsOverlay?.setBurstAtScreen(pendingFlyX, pendingFlyY)
        // A source view that is not laid out yet reports (0,0) and the word would sail in from the
        // screen corner instead of the candidate — indistinguishable from "no effect" when it ends
        // up off-screen. Log enough to tell a coordinate problem from a gate problem.
        Timber.d(
            "effects: fly armed text=%s at=(%.0f,%.0f) src=%dx%d attached=%b",
            text, pendingFlyX, pendingFlyY,
            sourceView.width, sourceView.height, sourceView.isAttachedToWindow
        )
    }

    fun prepareFlyAnimationForLocalNumber(number: Int) {
        val candidate = candidateForLocalNumber(number) ?: return
        val position = adapter.selectionIndexForDisplayNumber(number) ?: return
        val viewHolder =
                view.findViewHolderForAdapterPosition(position) as? CandidateViewHolder ?: return
        prepareFlyAnimation(candidate.text, viewHolder.ui.text)
    }

    private val fillStyle by AppPrefs.getInstance().candidateBar.horizontalCandidateStyle
    private val maxSpanCountPref by lazy {
        AppPrefs.getInstance().keyboard.run {
            if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
                    expandedCandidateGridSpanCount
            else expandedCandidateGridSpanCountLandscape
        }
    }

    // Hold the ManagedPreference<String> directly (no `by` delegate) so we can call
    // registerOnChangeListener on it. With `by`, the property would be the unwrapped String
    // and the listener-registration method would not resolve.
    private val candidateArrangementModePref = AppPrefs.getInstance().candidateBar.arrangementMode

    @Keep
    private val onCandidateArrangementModeChangeListener =
        ManagedPreference.OnChangeListener<CandidateArrangementMode> { _, newValue ->
            val mode = newValue.toDisplayMode()
            if (adapter.displayMode != mode) {
                adapter.displayMode = mode
                // Re-render the current page so the new ordering (居中展开 vs 线性) takes effect
                // immediately. The adapter reuses the same `candidates` data, so no Fcitx event
                // is needed; we just rebuild the display order and notify.
                if (pageCandidates.isNotEmpty()) {
                    renderCurrentPage()
                }
            }
        }

    private var layoutMinWidth = 0
    private var layoutFlexGrow = 1f
    private var pageCandidates: Array<org.fcitx.fcitx5.android.core.CandidateWord> = emptyArray()
    private var sourceTotal = -1
    private var candidatePagingMode = 0
    private var remoteHasPrev = false
    private var remoteHasNext = false
    private var localPageStart = 0
    private var localPageSize = Int.MAX_VALUE
    /**
     * Direction of the page turn the user just asked for (+1 next, -1 previous, 0 none). Set by
     * [page] and consumed by the next render that actually moves the page, so a turn which has to
     * prefetch a backend slice first still animates when that slice lands.
     */
    private var pendingPageTurn = 0
    /** [localPageStart] of the last rendered page; a render is only a turn if it moved this. */
    private var lastRenderedPageStart = -1
    /**
     * When the user advances into a tail page that would be too small (e.g. only 1 candidate
     * left locally) while the backend still has more data, we fetch the next slice first and
     * continue from this position once it lands. If the backend genuinely has no more,
     * [onSliceFetched] falls back to rendering the small tail page (single-candidate pages are
     * only acceptable when fcitx truly has no next page of data).
     */
    private var pendingOrphanTailStart: Int = -1
    private var pendingLocalPageSize = -1
    private var pagingStateListener: ((Boolean, Boolean) -> Unit)? = null

    /** Guards against concurrent slice fetches and double-appends. */
    private var prefetchInFlight = false

    /**
     * Bumped on every new query ([onCandidateUpdate]). Slice fetch responses are tagged with
     * the generation they were issued under; a mismatched response is stale (from the previous
     * query) and must be dropped without touching state.
     */
    private var queryGeneration = 0

    /**
     * Signature of the candidate list currently being applied. Staged by [onCandidateUpdate],
     * committed to [dataSignature] only after [renderCurrentPage] actually hands the slice to
     * the adapter. Keeping these separate is what lets the watchdog distinguish "event arrived
     * but render failed" (pending advances, committed stays stale) from a healthy refresh.
     */
    private var pendingDataSignature: String? = null

    /** Signature of the last list whose render actually completed (watchdog reads this). */
    private var dataSignature: String? = null

    fun candidateDataSignature(): String? = dataSignature

    /**
     * Watchdog self-heal entry: force the bar to re-render its current candidate pool and become
     * visible again. Used by [FcitxInputMethodService.watchCandidateBarLiveness] when the
     * committed signature stays stale for several events — the normal event path is apparently
     * not reaching the screen, so bypass it and drive the render directly. Idempotent and safe
     * to call while a fresh query is in flight: renderCurrentPage reads the latest pageCandidates.
     */
    fun forceRefresh() {
        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
        renderCurrentPage()
    }

    /** Whether the bar is drawable. The watchdog also treats an invisible bar as frozen —
     * the overflow-fallback trap left the view INVISIBLE with fresh data and stale pixels. */
    fun isBarVisible(): Boolean = view.visibility == View.VISIBLE

    /**
     * Slice size for backend fetches. Matches the bulk batch granularity used by the C++
     * frontend (`updateCandidatesBulk` caps the initial batch at 16), so a full slice back
     * implies "probably more data behind" when the backend total is unknown.
     */
    private val prefetchSliceLimit = 16

    /**
     * (for [HorizontalCandidateMode.AutoFillWidth] only) Second layout pass is needed when: [^1]
     * total candidates count < maxSpanCount && [^2] RecyclerView cannot display all of them In that
     * case, displayed candidates should be stretched evenly (by setting flexGrow to 1.0f).
     */
    private var secondLayoutPassNeeded = false
    private var secondLayoutPassDone = false

    // Since expanded candidate window is created once the expand button was clicked,
    // we need to replay the last offset
    private val _expandedCandidateOffset =
            MutableSharedFlow<Int>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val expandedCandidateOffset = _expandedCandidateOffset.asSharedFlow()

    fun setPagingStateListener(listener: (Boolean, Boolean) -> Unit) {
        pagingStateListener = listener
        listener(hasPrevPage(), hasNextPage())
    }

    fun page(delta: Int) {
        // Record the intent here: [renderCurrentPage] animates a turn only when this is set AND the
        // page really moved. A turn that must fetch a slice first renders later (onSliceFetched) —
        // this flag is what keeps its animation alive across that wait.
        pendingPageTurn = if (delta > 0) 1 else if (delta < 0) -1 else 0
        if (delta < 0) {
            if (hasLocalPrev()) {
                localPageStart = max(0, localPageStart - effectiveLocalPageSize())
                localPageSize = preferredLocalPageSize(localPageStart)
                renderCurrentPage()
            } else {
                // Already at the first page: nothing will render, so drop the intent here. Leaving
                // it set would let the next unrelated re-render animate as a phantom flip.
                pendingPageTurn = 0
            }
            // No remote-prev: bulk mode keeps every fetched slice in [pageCandidates], so
            // navigating backwards is always local.
        } else if (delta > 0) {
            if (hasLocalNext()) {
                val nextStart =
                        min(localPageStart + effectiveLocalPageSize(), lastLocalPageStart())
                if (isOrphanPage(nextStart) && remoteHasNext) {
                    // The tail page would be too small (e.g. a single leftover candidate) but
                    // the backend has more data: fetch the next slice first and continue from
                    // [nextStart] when it lands, so the user sees a full page. Only if the
                    // backend is truly exhausted do we fall back to the small tail.
                    fetchNextSlice(continueFromStart = nextStart)
                    updatePagingState()
                    return
                }
                localPageStart = nextStart
                localPageSize = preferredLocalPageSize(localPageStart)
                renderCurrentPage()
            } else if (remoteHasNext) {
                // Local history exhausted but the backend has more: pull the next slice and
                // continue from where the user wanted to go.
                fetchNextSlice(continueFromStart = localPageStart + effectiveLocalPageSize())
                updatePagingState()
            } else {
                // Already at the last page: no slice to fetch, nothing will render — same
                // phantom-flip guard as the backward case above.
                pendingPageTurn = 0
            }
        }
    }

    /**
     * Fetch the next slice of candidates from the backend's bulk list via
     * [org.fcitx.fcitx5.android.core.FcitxAPI.getCandidates] and APPEND it to [pageCandidates].
     * Unlike the old paged-mode path (`setCandidatePagingMode(1)` + `offsetCandidatePage`), this:
     *  - never discards local leftovers (the {5,3,2,1} snap can leave trailing candidates;
     *    appending keeps them so the next page shows a full count instead of a lonely tail);
     *  - keeps selection indices GLOBAL: [FcitxAPI.select] in bulk mode resolves through
     *    `candidateFromAll(idx)`, which matches our absolute indices into the appended array.
     */
    private fun fetchNextSlice(continueFromStart: Int = -1) {
        if (continueFromStart >= 0) pendingOrphanTailStart = continueFromStart
        if (prefetchInFlight) return
        prefetchInFlight = true
        val offset = pageCandidates.size
        val generation = queryGeneration
        fcitx.launchOnReady {
            val more = it.getCandidates(offset, prefetchSliceLimit)
            view.post { onSliceFetched(more, generation) }
        }
    }

    private fun onSliceFetched(
            more: Array<org.fcitx.fcitx5.android.core.CandidateWord>,
            generation: Int
    ) {
        // Stale slice from a previous query: drop it entirely (state was already reset by
        // onCandidateUpdate, and a new fetch may be in flight).
        if (generation != queryGeneration) return
        prefetchInFlight = false
        if (more.isEmpty()) {
            // Backend genuinely exhausted: a small tail page is acceptable here.
            remoteHasNext = false
            if (pendingOrphanTailStart >= 0) {
                val fallbackStart = pendingOrphanTailStart
                pendingOrphanTailStart = -1
                localPageStart = fallbackStart
                localPageSize = preferredLocalPageSize(fallbackStart)
                renderCurrentPage()
            } else {
                updatePagingState()
            }
            return
        }
        pageCandidates = pageCandidates + more
        // sourceTotal is authoritative when positive (bulk totalSize); otherwise infer from
        // whether the backend returned a full slice.
        remoteHasNext =
                if (sourceTotal > 0) pageCandidates.size < sourceTotal
                else more.size >= prefetchSliceLimit
        val continueFromStart = pendingOrphanTailStart
        pendingOrphanTailStart = -1
        if (continueFromStart >= 0) {
            localPageStart = min(continueFromStart, lastLocalPageStart())
            localPageSize = preferredLocalPageSize(localPageStart)
            renderCurrentPage()
        } else {
            updatePagingState()
            // Data arrived while the user was browsing: if they're already near the end of the
            // freshly-extended array, keep the pipeline warm for the next page.
            maybePrefetchNextSlice()
        }
    }

    /**
     * Preload the next slice while the user is still on the current page, so pressing "next"
     * shows a full page instantly instead of a partially-filled (or 1-item) page. Fires when
     * the number of not-yet-displayed local candidates drops to one page's worth or less.
     */
    private fun maybePrefetchNextSlice() {
        if (prefetchInFlight || !remoteHasNext) return
        val remaining = pageCandidates.size - (localPageStart + effectiveLocalPageSize())
        if (remaining > maxSpanCountPref.getValue().coerceAtLeast(1)) return
        fetchNextSlice()
    }

    fun selectionIndexForLocalNumber(number: Int): Int? {
        val normalized = if (number == 0) 10 else number
        if (normalized <= 0) return null
        return adapter.selectionIndexForDisplayNumber(normalized)
    }

    fun selectionIndexAtVisiblePosition(position: Int): Int? {
        if (position < 0) return null
        return adapter.selectionIndexAtDisplayPosition(position)
    }

    /**
     * On-screen rectangles of the currently visible candidate items, each paired with the engine
     * selection index to pass to `Fcitx.select` (the display→selection mapping honours the active
     * arrangement, e.g. Macrohard centered reordering, exactly like the bar's own click path
     * `select(holder.idx)`). Sorted left-to-right by on-screen X. Used by keyboard fly-text to
     * map a swipe's X position onto a candidate. Empty when the bar is hidden or not laid out.
     */
    fun flyCandidateRects(): List<Pair<Int, Rect>> {
        val rv = view
        if (rv.visibility != View.VISIBLE || !rv.isAttachedToWindow) return emptyList()
        val out = mutableListOf<Triple<Int, Int, Rect>>() // selectionIndex, screenLeft, rect
        val loc = IntArray(2)
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            if (child.visibility != View.VISIBLE) continue
            val displayPos = rv.getChildAdapterPosition(child)
            if (displayPos < 0) continue
            val selIdx = adapter.selectionIndexAtDisplayPosition(displayPos) ?: continue
            child.getLocationOnScreen(loc)
            out.add(Triple(selIdx, loc[0], Rect(loc[0], loc[1], loc[0] + child.width, loc[1] + child.height)))
        }
        out.sortBy { it.second }
        return out.map { it.first to it.third }
    }

    fun currentCandidatePagingMode(): Int = candidatePagingMode

    fun visibleCandidateCount(): Int = adapter.itemCount

    fun candidateForLocalNumber(number: Int): org.fcitx.fcitx5.android.core.CandidateWord? {
        val index = selectionIndexForLocalNumber(number) ?: return null
        return pageCandidates.getOrNull(index)
    }

    fun candidateAtVisiblePosition(position: Int): org.fcitx.fcitx5.android.core.CandidateWord? {
        val index = selectionIndexAtVisiblePosition(position) ?: return null
        return pageCandidates.getOrNull(index)
    }

    fun isOnLocalSubPage(): Boolean = localPageStart > 0

    private fun effectiveLocalPageSize(): Int {
        return localPageSize.coerceAtLeast(1).coerceAtMost(pageCandidates.size.coerceAtLeast(1))
    }

    private fun preferredLocalPageSize(start: Int): Int {
        val remaining = pageCandidates.size - start
        if (remaining <= 0) return 0
        val raw = min(maxSpanCountPref.getValue().coerceAtLeast(1), remaining)
        // Snap to {5, 3, 2, 1}: the local page only ever shows one of these four tiers. 4 is
        // skipped (it breaks the centered layout's rhythm), but 2 is a real tier — a two-word
        // query now shows both words instead of parking the second on a phantom page. The tiers
        // also drive the width-based overflow fallback in onLayoutCompleted (5→3→2→1).
        //
        // Snap uses `raw` (= min(maxSpan, remaining)), not `remaining`: a 4-word query shows 3,
        // never 5, because renderCurrentPage caps the slice at pageCandidates.size anyway.
        //
        // Pagination still walks every candidate: 4 words → 3+1; 7 words with maxSpan=5 → 5+2.
        return when {
            raw <= 1 -> 1
            raw <= 2 -> 2
            raw <= 4 -> 3
            else -> 5
        }
    }

    /**
     * Apply a new [localPageSize] and keep [layoutMinWidth] in lockstep with it, so the Flexbox
     * layout manager distributes the bar width evenly across the visible candidates at every tier
     * (5/3/2/1). Without this, shrinking the page size to a smaller tier would still leave each
     * candidate at the 5-slice minimum, so the overflow check in [layoutManager]'s
     * `onLayoutCompleted` would never see a clean layout at that tier and would collapse straight
     * to 1.
     */
    private fun applyLocalPageSize(size: Int) {
        localPageSize = size
        // AutoFillWidth no longer forces a 1/size layoutMinWidth — candidates stay at their
        // natural text width regardless of the page-size tier (see onCandidateUpdate).
        if (fillStyle == AlwaysFillWidth) {
            layoutMinWidth = 0
        }
    }

    private fun lastLocalPageStart(): Int {
        val pageSize = effectiveLocalPageSize()
        val count = pageCandidates.size
        if (count <= pageSize) return 0
        return ((count - 1) / pageSize) * pageSize
    }

    /**
     * Whether a page starting at [start] would display fewer than half of the per-page capacity
     * (an "orphan" tail, e.g. the lonely 1-item last page when words are wide).
     */
    private fun isOrphanPage(start: Int): Boolean {
        val remaining = pageCandidates.size - start
        if (remaining <= 0) return false
        val capacity = effectiveLocalPageSize().coerceAtLeast(1)
        val size = min(maxSpanCountPref.getValue().coerceAtLeast(1), remaining)
        return size < (capacity + 1) / 2
    }

    private fun hasLocalPrev(): Boolean = localPageStart > 0

    private fun hasLocalNext(): Boolean {
        return pageCandidates.isNotEmpty() &&
                localPageStart + effectiveLocalPageSize() < pageCandidates.size
    }

    private fun hasPrevPage(): Boolean = hasLocalPrev() || remoteHasPrev

    private fun hasNextPage(): Boolean = hasLocalNext() || remoteHasNext

    private fun updatePagingState() {
        pagingStateListener?.invoke(hasPrevPage(), hasNextPage())
    }

    private fun renderCurrentPage() {
        // 翻页（上一页/下一页/首屏重渲染都会走到这里）必须重新评估「按需填充」意图：
        // AutoFillWidth 重新打开二次 layout pass；Never/Always 关闭它
        // （Always 已靠 layoutFlexGrow=1f 直接铺满，无需二次 pass）。
        // 否则上一页填充后 secondLayoutPassDone 置 true、或「已满」时
        // secondLayoutPassNeeded 置 false，会让后续页永远不再触发填充。
        secondLayoutPassDone = false
        secondLayoutPassNeeded = fillStyle == AutoFillWidth
        val pageSize = effectiveLocalPageSize()
        localPageStart = localPageStart.coerceIn(0, lastLocalPageStart())
        val end = min(localPageStart + pageSize, pageCandidates.size)
        val slice =
                if (pageCandidates.isEmpty()) emptyArray()
                else pageCandidates.copyOfRange(localPageStart, end)
        Timber.d(
            "CandSync: renderPage start=%d pageSize=%d slice=%d pool=%d",
            localPageStart, pageSize, slice.size, pageCandidates.size
        )
        adapter.updateCandidates(slice, sourceTotal, localPageStart)
        // Commit the liveness signature only AFTER the adapter accepted the new data. If any
        // step above/below throws (and InputBroadcaster swallows it), the committed signature
        // stays on the last successfully rendered list, so the service watchdog sees the stale
        // value and re-arms instead of being fooled by an event that never reached the screen.
        dataSignature = pendingDataSignature
        // Page turn? Only when the user asked for one AND the page actually moved: fresh queries,
        // width changes and the 5→3→2→1 overflow fallback all re-render through here and must not
        // animate — they would read as a phantom flip.
        val turnDir = pendingPageTurn
        val turned = lastRenderedPageStart >= 0 && localPageStart != lastRenderedPageStart
        lastRenderedPageStart = localPageStart
        pendingPageTurn = 0
        if (turnDir != 0 && turned) playPageTurn(turnDir)
        updatePagingState()
        if (slice.isEmpty()) {
            refreshExpanded(0)
        }
        // Preload the next backend slice in the background while the user reads this page,
        // so pressing "next" lands on a full page instead of a sparse tail.
        maybePrefetchNextSlice()
    }

    private fun refreshExpanded(childCount: Int) {
        _expandedCandidateOffset.tryEmit(childCount)
        bar.expandButtonStateMachine.push(
                ExpandedCandidatesUpdated,
                ExpandedCandidatesEmpty to (adapter.total == childCount)
        )
        if (childCount in 2 until pageCandidates.size && childCount != localPageSize) {
            scheduleLocalPageResize(childCount)
            return
        }
        updatePagingState()
    }

    private fun scheduleLocalPageResize(childCount: Int) {
        if (pendingLocalPageSize == childCount) return
        pendingLocalPageSize = childCount
        view.post {
            if (pendingLocalPageSize != childCount) return@post
            pendingLocalPageSize = -1
            if (localPageSize == childCount) return@post
            applyLocalPageSize(childCount)
            renderCurrentPage()
        }
    }

    val adapter: HorizontalCandidateViewAdapter by lazy {
        object : HorizontalCandidateViewAdapter(theme) {
            override fun onBindViewHolder(holder: CandidateViewHolder, position: Int) {
                super.onBindViewHolder(holder, position)
                holder.itemView.updateLayoutParams<FlexboxLayoutManager.LayoutParams> {
                    minWidth = layoutMinWidth
                    flexGrow = layoutFlexGrow
                    // flexShrink must be 0 so wide candidates keep their natural text width and
                    // actually overflow the bar — otherwise the Flexbox layout manager silently
                    // shrinks each item down to minWidth and clips the text, which prevents the
                    // 5→3→2→1 overflow fallback in onLayoutCompleted from ever triggering.
                    flexShrink = 0f
                }
                holder.itemView.setOnClickListener {
                    prepareFlyAnimation(holder.candidate.text, holder.ui.text)
                    fcitx.launchOnReady { it.select(holder.idx) }
                }
                holder.itemView.setOnLongClickListener {
                    inputView.showCandidateActionMenu(
                            holder.idx,
                            holder.candidate.text,
                            holder.ui.root
                    )
                    true
                }
            }

            override fun onViewRecycled(holder: CandidateViewHolder) {
                holder.itemView.setOnClickListener(null)
                holder.itemView.setOnLongClickListener(null)
                super.onViewRecycled(holder)
            }
        }
    }

    val layoutManager: FlexboxLayoutManager by lazy {
        object : FlexboxLayoutManager(context) {
                    override fun canScrollVertically() = false
                    override fun canScrollHorizontally() = false
                    override fun onLayoutCompleted(state: RecyclerView.State) {
                        super.onLayoutCompleted(state)
                        val cnt = this.childCount
                        // Render-layer heartbeat: with "bar onCandidateUpdate" and "renderPage"
                        // both firing but this line absent, the traversal itself is dead
                        // (requestLayout swallowed / window stopped drawing) — that is a
                        // different failure class than the event channel dying.
                        Timber.d("CandSync: layoutCompleted n=%d", cnt)
                        // Aggregate every laid-out candidate's width once — consumed by both the
                        // 5→3→2→1 overflow fallback below and the AutoFillWidth fill-on-demand pass.
                        var totalWidth = 0
                        for (i in 0 until cnt) totalWidth += getChildAt(i)!!.width
                        // Responsive 5→3→2→1 fallback: if the laid-out children overflow the
                        // candidate bar's width, the candidate words are too wide to fit at the
                        // current tier — snap down to the next smaller one (5→3, 3→2 or 2→1) and
                        // re-render. Without this gate, layoutMinWidth would force every
                        // candidate to claim its 5-slice minimum and wide candidates would be
                        // silently clipped at the right edge instead of the bar showing fewer,
                        // properly-sized words.
                        if (cnt > 0 && view.width > 0 && localPageSize > 1) {
                            if (totalWidth > view.width) {
                                val nextSize = when {
                                    localPageSize > 3 -> 3
                                    localPageSize > 2 -> 2
                                    else -> 1
                                }
                                if (nextSize < localPageSize) {
                                    // 5→3→2→1 overflow fallback. NEVER hide the view to avoid a
                                    // one-frame flash: visibility was restored only from
                                    // onLayoutCompleted, and if the re-render produced no layout
                                    // (same adapter size/content) that callback never fired and
                                    // the bar stayed INVISIBLE forever — the screen kept showing
                                    // the LAST drawn candidates (a "frozen bar") while the data,
                                    // the liveness signature and typing were all fine, so the
                                    // watchdog saw nothing wrong. Render the smaller tier in
                                    // place; a brief reflow of already-laid-out words is far
                                    // cheaper than a permanently stuck bar.
                                    Timber.d(
                                        "CandSync: overflow fallback pageSize %d->%d",
                                        localPageSize, nextSize
                                    )
                                    applyLocalPageSize(nextSize)
                                    view.post {
                                        renderCurrentPage()
                                        // Belt-and-braces: never rely on another layout pass to
                                        // undo a visibility change. The bar must stay drawable.
                                        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
                                    }
                                    return
                                }
                            }
                        }
                        // 稳定帧（无溢出回退）：确保候选栏可见。上一帧若被上面藏住，
                        // 这一帧已渲染到正确档位，在此恢复，避免出现空白闪烁。
                        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
                        // Fill-on-demand (AutoFillWidth only): after the first natural-width
                        // pass, if the candidates don't already span the full bar, stretch them
                        // evenly to consume the leftover space. Replaces the old `cnt <
                        // adapter.candidates.size` check, which never fired under the single-row
                        // NOWRAP Flexbox (every child stays attached, so cnt == size). The
                        // secondLayoutPassDone guard prevents onLayoutCompleted re-entry loops.
                        if (secondLayoutPassNeeded && localPageSize > 1) {
                            if (totalWidth < view.width) {
                                if (secondLayoutPassDone) return
                                secondLayoutPassDone = true
                                for (i in 0 until cnt) {
                                    getChildAt(i)!!.updateLayoutParams<LayoutParams> {
                                        flexGrow = 1f
                                    }
                                }
                            } else {
                                secondLayoutPassNeeded = false
                            }
                        }
                        refreshExpanded(cnt)
                    }
                    // no need to override `generate{,Default}LayoutParams`, because
                    // HorizontalCandidateViewAdapter
                    // guarantees ViewHolder's layoutParams to be
                    // `FlexboxLayoutManager.LayoutParams`
                }
                .apply {
                    justifyContent = JustifyContent.CENTER
                    // Force a single row: without NOWRAP (the default is WRAP), wide candidates
                    // would silently wrap into two stacked rows instead of triggering the
                    // 5→3→2→1 overflow fallback in onLayoutCompleted.
                    flexWrap = FlexWrap.NOWRAP
                }
    }

    private val dividerDrawable by lazy {
        ShapeDrawable(RectShape()).apply {
            val intrinsicSize = max(1, context.dp(1))
            intrinsicWidth = intrinsicSize
            intrinsicHeight = intrinsicSize
            paint.color = theme.dividerColor
        }
    }

    override val view by lazy {
        object : RecyclerView(context) {
                    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                        super.onSizeChanged(w, h, oldw, oldh)
                        // Resize the page first so layoutMinWidth reflects the actual tier (5/3/2/1)
                        // we are about to render, not the pref's max span count.
                        if (w != oldw && oldw > 0) {
                            pendingLocalPageSize = -1
                            localPageSize = preferredLocalPageSize(localPageStart)
                        }
                        if (fillStyle == AutoFillWidth) {
                            // AutoFillWidth no longer sets a 1/size layoutMinWidth (see
                            // onCandidateUpdate) — keep minWidth at 0 so candidates stay at their
                            // natural text width after a width change.
                            layoutMinWidth = 0
                        }
                        if (w != oldw && oldw > 0) {
                            renderCurrentPage()
                        }
                    }
                }
                .apply {
                    id = R.id.candidate_view
                    itemAnimator = null
                    adapter = this@HorizontalCandidateComponent.adapter
                    layoutManager = this@HorizontalCandidateComponent.layoutManager
                    addItemDecoration(FlexboxVerticalDecoration(dividerDrawable))
                }
    }

    override fun onScopeSetupFinished(scope: DynamicScope) {
        // Align the adapter's display mode with the persisted preference at startup, so a mode
        // change made in a previous session (or in the settings screen while the IME is alive)
        // is honoured on the very next candidate update — no flicker of the old layout first.
        adapter.displayMode = candidateArrangementModePref.getValue().toDisplayMode()
        candidateArrangementModePref.registerOnChangeListener(onCandidateArrangementModeChangeListener)
    }

    /**
     * Release the AppPrefs listener registered in [onScopeSetupFinished]. Called from
     * [org.fcitx.fcitx5.android.input.InputView.onDetachedFromWindow] when this generation dies —
     * DynamicScope.clear() fires no DependencyLeftEvent, so without this the pref singleton keeps
     * this component (and its whole view tree) alive across every InputView recreation.
     */
    fun teardown() {
        candidateArrangementModePref.unregisterOnChangeListener(onCandidateArrangementModeChangeListener)
    }

    override fun onCandidateUpdate(data: FcitxEvent.CandidateListEvent.Data) {
        val candidates = data.candidates
        val total = data.total
        // Liveness probe for the "candidate bar frozen" report: if this line keeps coming while the
        // bar visibly does not change, the fault is downstream (rendering); if it stops while
        // preedit keeps updating, the event channel died (see InputDeviceManager.reapplyMode).
        Timber.d(
            "CandSync: bar onCandidateUpdate n=%d total=%d first=%s",
            candidates.size, total, candidates.firstOrNull()?.text ?: "-"
        )
        // Liveness signature = the last list that was RENDERED, not the last one received.
        // It is committed only after adapter.updateCandidates succeeds (see renderCurrentPage).
        // Committing here (before rendering) made the watchdog blind to render-layer freezes:
        // if the render threw and was swallowed by InputBroadcaster's runCatching, the signature
        // already looked fresh while the pixels stayed on the old candidates — the watchdog
        // compared "event arrived" as if it meant "screen updated" and never healed.
        // Full list (not just the first word): consecutive queries can share a first candidate
        // while every other word changes, which used to read as "healthy" to the watchdog.
        pendingDataSignature = "$total:${candidates.joinToString(",") { it.text }}"
        pageCandidates = candidates
        sourceTotal = total
        candidatePagingMode = 0
        remoteHasPrev = false
        // total == -1 means the engine doesn't report a total; if the initial batch filled the
        // backend's bulk slice granularity, assume there's more behind it.
        remoteHasNext =
                if (total >= 0) total > candidates.size
                else candidates.size >= prefetchSliceLimit
        localPageStart = 0
        pendingLocalPageSize = -1
        pendingOrphanTailStart = -1
        // A new query swaps the whole word list; that is not a page turn and must never animate.
        pendingPageTurn = 0
        prefetchInFlight = false
        queryGeneration++
        localPageSize = preferredLocalPageSize(0)
        val maxSpanCount = maxSpanCountPref.getValue()
        when (fillStyle) {
            NeverFillWidth -> {
                layoutMinWidth = 0
                layoutFlexGrow = 0f
                secondLayoutPassNeeded = false
            }
            AutoFillWidth -> {
                // Keep each candidate at its natural text width on the first pass (minWidth=0,
                // flexGrow=0), but re-enable the "fill on demand" second layout pass: if the
                // laid-out candidates don't already span the full bar width, [onLayoutCompleted]
                // stretches them evenly to consume the leftover space. This is distinct from
                // [AlwaysFillWidth] (forces flexGrow=1f unconditionally) and [NeverFillWidth]
                // (never fills). Restored after 03c5d8b disabled it and collapsed AutoFillWidth
                // into NeverFillWidth.
                layoutMinWidth = 0
                layoutFlexGrow = 0f
                secondLayoutPassNeeded = true
                secondLayoutPassDone = false
            }
            AlwaysFillWidth -> {
                layoutMinWidth = 0
                layoutFlexGrow = 1f
                secondLayoutPassNeeded = false
            }
        }
        renderCurrentPage()
        // not sure why empty candidates won't trigger `FlexboxLayoutManager#onLayoutCompleted()`
        if (candidates.isEmpty()) {
            refreshExpanded(0)
        }
    }

    override fun onPagedCandidateUpdate(data: PagedCandidateEvent.Data) {
        // No-op: this component pages through the backend's bulk candidate list via
        // getCandidates(offset, limit) slices (see fetchNextSlice), never via paged mode.
        // PagedCandidateEvents arrive here only when another component (e.g. the floating
        // CandidatesView) drives paged mode — letting them replace [pageCandidates] would
        // corrupt the appended local history and its global selection indices.
    }

    override fun onCommitText(text: String) {
        // "选字上屏" detection: a candidate was armed by [prepareFlyAnimation] (bar tap, hardware
        // number key, keyboard-surface swipe) and this commit carries that very text. This is the
        // only place that knows a *candidate* landed rather than an ordinary typed character.
        //
        // Consume the arm immediately, whatever the effect gates decide next: leaving it armed when
        // a gate bails out below would let a much later commit of the same text fire a phantom
        // effect.
        //
        // NB the pick SOUND is not here on purpose — it belongs to the keyboard-surface gestures
        // (see `FcitxInputMethodService.playHardwareSound`), because a key-based pick already
        // clicks via the physical key itself.
        val picked = pendingFlyText
        pendingFlyText = null

        val effects = AppPrefs.getInstance().effects
        val disableAnimation = AppPrefs.getInstance().advanced.disableAnimation.getValue()
        // Single source of the effect decision, shared with CommitEffectsOverlay.onCommit.
        // Returns null when the master switch is off, animation is disabled, or the armed
        // candidate text doesn't match this commit; Particles is never returned here because
        // its burst is driven by the master commit path, not the bar-pick handshake.
        val armMatched = picked != null && picked == text
        val effect = EffectTrigger.decide(
            effects.mode.getValue(),
            effects.enabled.getValue(),
            disableAnimation,
            armMatched
        )
        if (effect == null) {
            if (!effects.enabled.getValue()) Timber.d("effects: fly SKIPPED master-switch off (text=%s)", text)
            else if (disableAnimation) Timber.d("effects: fly SKIPPED disableAnimation (text=%s)", text)
            else if (picked == null) Timber.d("effects: fly SKIPPED nothing armed (text=%s)", text)
            else if (picked != text) Timber.d("effects: fly SKIPPED armed='%s' != committed='%s'", picked, text)
            return
        }
        Timber.d(
            "effects: fly mode=%s text=%s at=(%.0f,%.0f)",
            effect, text, pendingFlyX, pendingFlyY
        )
        when (effect) {
            EffectMode.Fly ->
                service.effectsOverlay?.flyTextAtScreen(pendingFlyX, pendingFlyY, text)
            EffectMode.Bubble ->
                service.effectsOverlay?.burstBubbleAtScreen(pendingFlyX, pendingFlyY, text)
            else -> {} // Particles drives its own burst via CommitEffectsOverlay.onCommit
        }
        // Logged above, but the overlay is the other half of the handshake: a null overlay means
        // nothing is attached to draw on, which looks exactly like "the effect did nothing".
        if (service.effectsOverlay == null) Timber.w("effects: overlay is NULL, nothing to draw on")
    }

    /**
     * Play the page-turn animation: the freshly rendered page eases in from the side it was turned
     * toward — next page enters from the right, previous page from the left — with a short uniform
     * slide plus a fade, staggered along the direction of travel so the row reads as one strip
     * flowing in rather than five candidates popping at once.
     *
     * The slide is deliberately small (a few dp): the swap itself is instantaneous (the adapter is
     * rebuilt in place, there is no outgoing frame to animate), so a large offset would only expose
     * a hole where the previous page used to be. Runs on the next layout pass, i.e. once the
     * RecyclerView has actually bound the new page's children.
     */
    private fun playPageTurn(direction: Int) {
        if (AppPrefs.getInstance().advanced.disableAnimation.getValue()) return
        val rv = view
        rv.doOnNextLayout {
            val n = rv.childCount
            if (n == 0) return@doOnNextLayout
            val travel = context.dp(PAGE_TURN_NUDGE_DP).toFloat() * direction
            for (i in 0 until n) {
                val child = rv.getChildAt(i) ?: continue
                // Leading edge settles first: leftmost on a forward turn, rightmost on a back turn.
                val order = if (direction > 0) i else n - 1 - i
                child.animate().cancel()
                child.alpha = PAGE_TURN_MIN_ALPHA
                child.translationX = travel
                child.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setStartDelay(order * PAGE_TURN_STAGGER_MS)
                    .setDuration(PAGE_TURN_MS)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
    }

    private companion object {
        /** One page turn: long enough to read as motion, short enough to still feel instant. */
        const val PAGE_TURN_MS = 170L
        /** Per-candidate start delay, walking in the direction of travel. */
        const val PAGE_TURN_STAGGER_MS = 14L
        /** How far (dp) the incoming page starts from its resting place. */
        const val PAGE_TURN_NUDGE_DP = 8
        /** Alpha the incoming page starts at — faded, never invisible (no hole, no flash). */
        const val PAGE_TURN_MIN_ALPHA = 0.3f
    }
}
