/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.bar

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.util.Size
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestion
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputMethodSubtype
import android.widget.FrameLayout
import android.widget.ViewAnimator
import android.widget.inline.InlineContentView
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.FcitxEvent.CandidateListEvent
import org.fcitx.fcitx5.android.core.FcitxEvent.PagedCandidateEvent
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.voice.VoiceModelManager
import org.fcitx.fcitx5.android.input.StatusIconMapping
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.State.ClickToAttachWindow
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.State.ClickToDetachWindow
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.State.Hidden
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.BooleanKey.CandidateEmpty
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.BooleanKey.PreeditEmpty
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.State.Candidate
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.TransitionEvent.CandidatesUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.TransitionEvent.ExtendedWindowAttached
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.TransitionEvent.PreeditUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.TransitionEvent.WindowDetached
import org.fcitx.fcitx5.android.input.bar.ui.CandidateUi
import org.fcitx.fcitx5.android.input.bar.ui.IdleUi
import org.fcitx.fcitx5.android.input.bar.ui.TitleUi
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.candidates.expanded.ExpandedCandidateStyle
import org.fcitx.fcitx5.android.input.candidates.expanded.window.FlexboxExpandedCandidateWindow
import org.fcitx.fcitx5.android.input.candidates.expanded.window.GridExpandedCandidateWindow
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateComponent
import org.fcitx.fcitx5.android.input.clipboard.ClipboardWindow
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.editing.TextEditingWindow
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.CustomKeyboard
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.keyboard.TextKeyboard
import org.fcitx.fcitx5.android.input.PanelModule
import org.fcitx.fcitx5.android.input.popup.PopupComponent
import org.fcitx.fcitx5.android.input.voice.VoiceInputController
import org.fcitx.fcitx5.android.input.status.StatusAreaWindow
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.data.prefs.HardwareKeyProfiles
import org.fcitx.fcitx5.android.utils.InputMethodUtil
import org.fcitx.fcitx5.android.utils.toast

import org.mechdancer.dependency.DynamicScope
import org.mechdancer.dependency.manager.must
import splitties.bitflags.hasFlag
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import timber.log.Timber
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

class KawaiiBarComponent : UniqueViewComponent<KawaiiBarComponent, FrameLayout>(),
    InputBroadcastReceiver {

    private val context by manager.context()
    private val fcitx by manager.fcitx()
    private val theme by manager.theme()
    private val service by manager.inputMethodService()
    private val windowManager: InputWindowManager by manager.must()
    private val horizontalCandidate: HorizontalCandidateComponent by manager.must()
    private val commonKeyActionListener: CommonKeyActionListener by manager.must()
    private val popup: PopupComponent by manager.must()
    /** 键盘布局窗口（essential window，已由 InputView 注册，交互时必然存在） */
    private val keyboardWindow: KeyboardWindow
        get() = windowManager.getEssentialWindow(KeyboardWindow) as KeyboardWindow

    private val prefs = AppPrefs.getInstance()

    private val clipboardSuggestion = prefs.clipboard.clipboardSuggestion
    private val clipboardItemTimeout = prefs.clipboard.clipboardItemTimeout
    private val clipboardMaskSensitive by prefs.clipboard.clipboardMaskSensitive
    private val expandedCandidateStyle by prefs.keyboard.expandedCandidateStyle
    private val expandToolbarByDefault by prefs.keyboard.expandToolbarByDefault
    private val toolbarNumRowOnPassword by prefs.keyboard.toolbarNumRowOnPassword
    private val showVoiceInputButton by prefs.voice.showVoiceInputButton
    private val preferredVoiceInput by prefs.voice.preferredVoiceInput
    private val builtInVoiceInput by prefs.voice.builtInVoiceInput
    private val autoShowKeyboard by prefs.keyboard.autoShowKeyboardWeChat
    /** 「隐藏状态栏」：空闲时把整条 40dp 横条收起，只收这一行，键盘本体不动。 */
    private val hideStatusBar by prefs.candidateBar.hideStatusBar
    /** 顶栏「虚拟键盘」切换按钮（键盘图标）常驻显示开关，默认关。 */
    private val showVirtualKeyboardButton by prefs.candidateBar.showVirtualKeyboardButton

    private var clipboardTimeoutJob: Job? = null
    private var expandButtonEnabledByState = false
    private var hideKeyboardOnNextKeyboardAttach = false
    private var altLatched = false
    private var systemAltSticky = false

    /** 用户主动收起键盘的时刻（微信自动获取焦点的冷却依据：刚关掉不许再顶回来）。 */
    private var lastUserHideAt = 0L

    /** 上次微信自动获取焦点的时刻（防 onStartInput 重启风暴反复拉起）。 */
    private var lastAutoShowAt = 0L

    private fun noteUserHide() {
        lastUserHideAt = SystemClock.uptimeMillis()
    }

    /** 应用层 latch + 框架层 sticky 的合并显示态。 */
    private val isAltLockedOrSticky: Boolean
        get() = altLatched || systemAltSticky

    private var isClipboardFresh: Boolean = false
    private var isInlineSuggestionPresent: Boolean = false
    private var isCapabilityFlagsPassword: Boolean = false
    private var isKeyboardLayoutNumber: Boolean = false
    private var isToolbarManuallyToggled: Boolean = false

    private enum class NumberRowState { Auto, ForceShow, ForceHide }

    private var numberRowState = NumberRowState.Auto

    @Keep
    private val onClipboardUpdateListener =
        ClipboardManager.OnClipboardUpdateListener {
            if (!clipboardSuggestion.getValue()) return@OnClipboardUpdateListener
            service.lifecycleScope.launch {
                if (it.text.isEmpty()) {
                    isClipboardFresh = false
                } else {
                    idleUi.clipboardUi.text.text = if (it.sensitive && clipboardMaskSensitive) {
                        ClipboardEntry.BULLET.repeat(min(42, it.text.length))
                    } else {
                        it.text.take(42)
                    }
                    isClipboardFresh = true
                    launchClipboardTimeoutJob()
                }
                evalIdleUiState()
            }
        }

    @Keep
    private val onClipboardSuggestionUpdateListener =
        ManagedPreference.OnChangeListener<Boolean> { _, it ->
            if (!it) {
                isClipboardFresh = false
                evalIdleUiState()
                clipboardTimeoutJob?.cancel()
                clipboardTimeoutJob = null
            }
        }

    @Keep
    private val onClipboardTimeoutUpdateListener =
        ManagedPreference.OnChangeListener<Int> { _, _ ->
            when (idleUi.currentState) {
                IdleUi.State.Clipboard -> {
                    // renew timeout when clipboard suggestion is present
                    launchClipboardTimeoutJob()
                }
                else -> {}
            }
        }

    /** 「隐藏状态栏」开关：切换后立即重算顶栏可见性，无需重启输入法。 */
    @Keep
    private val onHideStatusBarChangeListener =
        ManagedPreference.OnChangeListener<Boolean> { _, _ -> refreshBarVisibility() }

    /** 「显示虚拟键盘按钮」开关：切换后立即刷新顶栏键盘切换按钮的可见性。 */
    @Keep
    private val onShowVirtualKeyboardButtonChangeListener =
        ManagedPreference.OnChangeListener<Boolean> { _, _ -> applyKeyboardToggleButtonVisibility() }

    /** 输入服务销毁时确保录音与识别器资源释放（[teardown] 会把它从 service 上摘下来）。 */
    @Keep
    private val voiceLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            voiceInputController.destroy()
        }
    }

    /**
     * 按 [showVirtualKeyboardButton] 决定顶栏「虚拟键盘」切换按钮（idleUi / candidateUi 两处）
     * 是否常驻显示。默认关 → GONE（物理键盘为主、不需要它的用户顶栏更干净）；打开 → VISIBLE。
     */
    private fun applyKeyboardToggleButtonVisibility() {
        val visibility = if (showVirtualKeyboardButton) View.VISIBLE else View.GONE
        idleUi.keyboardToggleButton.visibility = visibility
        candidateUi.keyboardToggleButton.visibility = visibility
    }

    private fun launchClipboardTimeoutJob() {
        clipboardTimeoutJob?.cancel()
        val timeout = clipboardItemTimeout.getValue() * 1000L
        // never transition to ClipboardTimedOut state when timeout < 0
        if (timeout < 0L) return
        clipboardTimeoutJob = service.lifecycleScope.launch {
            delay(timeout)
            isClipboardFresh = false
            clipboardTimeoutJob = null
        }
    }

    private fun evalIdleUiState(fromUser: Boolean = false) {
        val newState = when {
            numberRowState == NumberRowState.ForceShow -> IdleUi.State.NumberRow
            isClipboardFresh -> IdleUi.State.Clipboard
            isInlineSuggestionPresent -> IdleUi.State.InlineSuggestion
            isCapabilityFlagsPassword && !isKeyboardLayoutNumber && numberRowState != NumberRowState.ForceHide -> IdleUi.State.NumberRow
            /**
             * state matrix:
             *                               expandToolbarByDefault
             *                          |   \   |    true |   false
             * isToolbarManuallyToggled |  true |   Empty | Toolbar
             *                          | false | Toolbar |   Empty
             */
            expandToolbarByDefault == isToolbarManuallyToggled -> IdleUi.State.Empty
            else -> IdleUi.State.Toolbar
        }
        if (newState == idleUi.currentState) return
        idleUi.updateState(newState, fromUser)
    }

    private fun updateKeyboardToggleButton() {
        // 键盘开关按钮按面板显隐切换图标：隐藏时显示键盘图标（打开主键盘），显示时显示收起图标（关闭）
        val visible = windowManager.isKeyboardWindowVisible()
        val icon = if (visible) {
            R.drawable.ic_baseline_keyboard_arrow_down_24
        } else {
            R.drawable.ic_baseline_keyboard_24
        }
        val description = if (visible) {
            context.getString(R.string.hide_keyboard)
        } else {
            context.getString(R.string.back_to_keyboard)
        }
        candidateUi.keyboardToggleButton.apply {
            setIcon(icon)
            contentDescription = description
        }
        idleUi.keyboardToggleButton.apply {
            setIcon(icon)
            contentDescription = description
        }
        updateExpandButtonVisibility()
    }

    /** 顶栏面板循环按钮图标随当前面板变化：关闭→网格图标，符号/表情/自定义→各自图标。 */
    fun updatePanelCycleButton(module: PanelModule?) {
        val (icon, description) = when (module) {
            PanelModule.SYMBOL -> R.drawable.ic_baseline_emoji_symbols_24 to R.string.panel_module_symbol
            PanelModule.EMOJI -> R.drawable.ic_baseline_emoji_objects_24 to R.string.panel_module_emoji
            PanelModule.CUSTOM -> R.drawable.ic_baseline_keyboard_24 to R.string.panel_module_custom
            null -> R.drawable.ic_baseline_view_module_24 to R.string.panel_cycle
        }
        idleUi.panelCycleButton.apply {
            setIcon(icon)
            contentDescription = context.getString(description)
        }
    }

    fun onAltLatchChanged(latched: Boolean) {
        altLatched = latched
        idleUi.updateAltLockButton(isAltLockedOrSticky)
    }

    fun onCapsLatchChanged(latched: Boolean) {
        idleUi.updateCapsLockButton(latched)
    }

    fun onSystemAltStickyChanged(sticky: Boolean) {
        systemAltSticky = sticky
        idleUi.updateAltLockButton(isAltLockedOrSticky)
    }

    private val hideKeyboardCallback = View.OnClickListener {
        noteUserHide()
        service.requestHideSelf(0)
    }

    private val swipeDownExpandCallback = CustomGestureView.OnGestureListener { _, e ->
        if (e.type == CustomGestureView.GestureType.Up && e.totalY > 0) {
            noteUserHide()
            service.requestHideSelf(0)
            true
        } else false
    }

    // Combined gesture: determine primary direction by comparing totalX and totalY.
    // - If horizontal is dominant and left, show number row (when allowed).
    // - If vertical is dominant and down, hide keyboard.
    private val swipeHideKeyboardCallback = CustomGestureView.OnGestureListener { v, e ->
        val numberRowAvailable = isCapabilityFlagsPassword && !isKeyboardLayoutNumber
        if (numberRowAvailable) {
            val dir = if (context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_LTR) 1 else -1
            // We can't access the rawX and rawY of the MotionEvent, so we need to do some math.
            // `e.x` and `e.y` are relative to the view's top-left corner, we want to rotate
            // around the center of the view, so we translate them to be relative to the center
            val relX = e.x - v.width / 2f
            val relY = e.y - v.height / 2f

            // rotate the relative coordinates by current rotation to get absolute coordinates
            // the button is ↓, so apply -90 degrees offset
            val theta = Math.toRadians(v.rotation.toDouble()) - PI / 2
            val c = cos(theta)
            val s = sin(theta)
            val screenX = c * relX - s * relY
            val screenY = s * relX + c * relY
            val distance = hypot(screenX, screenY)
            var angle = Math.toDegrees(atan2(screenY, screenX)).toFloat()

            when (e.type) {
                CustomGestureView.GestureType.Move -> {
                    angle = if (angle in -45f..45f) {
                        angle.coerceIn(-10f, 10f)
                    } else abs(angle).coerceIn(90f - 10f, 90f + 10f) * dir
                    v.rotation = angle
                }
                CustomGestureView.GestureType.Up -> {
                    val thresholdX = (v as CustomGestureView).swipeThresholdX
                    val thresholdY = v.swipeThresholdY
                    val handled = when (angle) {
                        in -45f..45f if distance > thresholdY -> {
                            service.requestHideSelf(0)
                            true
                        }
                        !in -45f..45f if distance > thresholdX -> {
                            v.rotation = 90f * dir
                            numberRowState = NumberRowState.ForceShow
                            evalIdleUiState(fromUser = true)
                            true
                        }
                        else -> false
                    }
                    v.rotation = 0f
                    return@OnGestureListener handled
                }
                else -> {}
            }
        }

        if (e.type == CustomGestureView.GestureType.Up && abs(e.totalY) > abs(e.totalX) && e.totalY > 0) {
            service.requestHideSelf(0)
            true
        } else false
    }

    private var voiceInputSubtype: Pair<String, InputMethodSubtype>? = null

    private val switchToVoiceInputCallback = View.OnClickListener {
        val (id, subtype) = voiceInputSubtype ?: return@OnClickListener
        InputMethodUtil.switchInputMethod(service, id, subtype)
    }

    /** 本地语音输入（SenseVoice）：录音 → VAD 断句 → 识别 → composing 准流式预览 → 上屏。 */
    private val voiceInputController by lazy {
        VoiceInputController(
            context = context,
            onPartialText = { service.currentInputConnection?.setComposingText(it, 1) },
            onSessionEnd = { text ->
                // 空串 = 取消（密码框/销毁），清掉 composing；否则整段上屏（commitText 会收走 composing）
                if (text.isEmpty()) service.currentInputConnection?.setComposingText("", 0)
                else service.commitText(text)
            },
            onStateChanged = { updateVoiceInputButton(it) },
            onAudioLevel = { idleUi.voiceWaveView.level = it },
            onError = { context.toast(R.string.voice_input_unavailable) }
        )
    }

    /**
     * 语音输入统一入口：键盘栏麦克风按钮与「语音输入」快捷键都走这里。
     * 开始录音给一句 Toast 回执——热键触发时按钮可能被「隐藏状态栏」收起，没有回执用户不知道按中没按中。
     */
    fun toggleVoiceInput() {
        // 密码框一律不响应（按钮靠 GONE 隐藏，热键只能在这里拦）
        if (isCapabilityFlagsPassword) {
            context.toast(R.string.voice_input_unavailable)
            return
        }
        onVoiceInputButtonClick()
    }

    private fun onVoiceInputButtonClick() {
        when (voiceInputController.state) {
            VoiceInputController.State.Recording -> voiceInputController.stop()
            VoiceInputController.State.Recognizing -> Unit
            VoiceInputController.State.Idle -> {
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    context.toast(R.string.voice_input_permission_required)
                    AppUtil.launchMainToRecordAudioPermission(context)
                    return
                }
                when (VoiceModelManager.state.value) {
                    is VoiceModelManager.State.Downloading ->
                        context.toast(R.string.voice_input_model_downloading)

                    VoiceModelManager.State.Ready -> {
                        voiceInputController.start()
                        if (voiceInputController.state == VoiceInputController.State.Recording) {
                            context.toast(R.string.voice_input_listening)
                        }
                    }

                    VoiceModelManager.State.NotDownloaded,
                    is VoiceModelManager.State.Error -> {
                        context.toast(R.string.voice_input_model_download_start)
                        VoiceModelManager.ensureDownloaded(
                            onSuccess = {
                                context.toast(R.string.voice_input_model_download_done)
                            },
                            onFailure = {
                                context.toast(R.string.voice_input_model_download_error)
                            }
                        )
                    }
                }
            }
        }
    }

    private fun updateVoiceInputButton(state: VoiceInputController.State) {
        val slot = idleUi.voiceInputSlot
        when (state) {
            VoiceInputController.State.Idle -> {
                idleUi.voiceInputButton.visibility = View.VISIBLE
                idleUi.voiceWaveView.visibility = View.GONE
                slot.contentDescription = context.getString(R.string.voice_input)
            }

            VoiceInputController.State.Recording -> {
                idleUi.voiceInputButton.visibility = View.GONE
                idleUi.voiceWaveView.visibility = View.VISIBLE
                idleUi.voiceWaveView.indeterminate = false
                slot.contentDescription = context.getString(R.string.voice_input_listening)
            }

            VoiceInputController.State.Recognizing -> {
                idleUi.voiceInputButton.visibility = View.GONE
                idleUi.voiceWaveView.visibility = View.VISIBLE
                idleUi.voiceWaveView.indeterminate = true
                slot.contentDescription = context.getString(R.string.voice_input_recognizing)
            }
        }
    }

    private val idleUi: IdleUi by lazy {
        IdleUi(context, theme, popup, commonKeyActionListener).apply {
            menuButton.setOnClickListener {
                when (idleUi.currentState) {
                    IdleUi.State.Empty -> {
                        isToolbarManuallyToggled = !expandToolbarByDefault
                        evalIdleUiState(fromUser = true)
                    }
                    IdleUi.State.Toolbar -> {
                        isToolbarManuallyToggled = expandToolbarByDefault
                        evalIdleUiState(fromUser = true)
                    }
                    else -> {
                        isToolbarManuallyToggled = !expandToolbarByDefault
                        idleUi.updateState(IdleUi.State.Toolbar, fromUser = true)
                    }
                }
                // reset timeout timer (if present) when user switch layout
                if (clipboardTimeoutJob != null) {
                    launchClipboardTimeoutJob()
                }
            }
            hideKeyboardButton.apply {
                setOnClickListener(hideKeyboardCallback)
                swipeEnabled = true
                swipeThresholdY = dp(HEIGHT.toFloat())
                swipeThresholdX = swipeThresholdY
                onGestureListener = swipeHideKeyboardCallback
            }
            // 「开始」与「结束」必须挂在**两个**宿主上，因为录音时可见的子 View 会换人：
            //  - voiceInputButton 是 ToolButton(CustomGestureView)，其 onTouchEvent 无条件
            //    return true —— 它会把落在自己身上的一切触摸吃掉，监听只挂在 slot 上时点击
            //    永远到不了父容器，表现就是「麦克风按钮看得见、点了没反应」（进不去录音态，
            //    于是音浪动画与流式上屏也都无从发生）；
            //  - 录音中按钮 GONE、VoiceWaveView(普通 View，不可点) 显示，事件才穿透到 slot。
            // 两者按可见性天然互斥，不会双触发。
            voiceInputButton.setOnClickListener {
                toggleVoiceInput()
            }
            voiceInputSlot.setOnClickListener {
                toggleVoiceInput()
            }
            keyboardToggleButton.setOnClickListener {
                // 主键盘开关：显示中且是主键盘 → 关闭；否则 → 打开主键盘
                if (windowManager.isKeyboardWindowVisible() && keyboardWindow.currentLayoutName == TextKeyboard.Name) {
                    noteUserHide()
                    windowManager.setKeyboardWindowVisible(false)
                } else {
                    windowManager.setKeyboardWindowVisible(true)
                    keyboardWindow.switchLayoutSync(TextKeyboard.Name)
                }
                updateKeyboardToggleButton()
            }
            altLockButton.setOnClickListener {
                // 用 unlockAltLatch 而非 toggle：长按 Alt 后即使应用层 altLatched == false
                // 但系统 sticky meta 仍卡住时，按钮可以无条件清掉两者。
                service.unlockAltLatch()
            }
            inputMethodButton.setOnClickListener {
                fcitx.launchOnReady {
                    it.enumerateIme()
                }
            }
            panelCycleButton.setOnClickListener {
                // 复用 InputView 挂在同一回调上的 cyclePanels()，保证顶栏按钮与 !?# 键、SYM 键行为一致
                commonKeyActionListener.onPanelCycle?.invoke()
            }
            buttonsUi.apply {
                undoButton.setOnClickListener {
                    service.sendCombinationKeyEvents(KeyEvent.KEYCODE_Z, ctrl = true)
                }
                redoButton.setOnClickListener {
                    service.sendCombinationKeyEvents(KeyEvent.KEYCODE_Z, ctrl = true, shift = true)
                }
                cursorMoveButton.setOnClickListener {
                    windowManager.setKeyboardWindowVisible(true)                
                    windowManager.attachWindow(TextEditingWindow())
                }
                clipboardButton.setOnClickListener {
                    windowManager.setKeyboardWindowVisible(true) 
                    windowManager.attachWindow(ClipboardWindow())
                }
                moreButton.setOnClickListener {
                    windowManager.setKeyboardWindowVisible(true) 
                    windowManager.attachWindow(StatusAreaWindow())
                }
            }
            clipboardUi.suggestionView.apply {
                setOnClickListener {
                    ClipboardManager.lastEntry?.let {
                        service.commitText(it.text)
                    }
                    clipboardTimeoutJob?.cancel()
                    clipboardTimeoutJob = null
                    isClipboardFresh = false
                    evalIdleUiState()
                }
                setOnLongClickListener {
                    ClipboardManager.lastEntry?.let {
                        AppUtil.launchClipboardEdit(context, it.id, true)
                    }
                    true
                }
            }
            numberRow.apply {
                onCollapseListener = {
                    numberRowState = NumberRowState.ForceHide
                    evalIdleUiState(fromUser = true)
                }
            }
            // 空闲子态变化（含点菜单键手动切工具栏、剪贴板建议出现/超时）后重算顶栏可见性
            onStateChanged = { refreshBarVisibility() }
        }
    }

    private val candidateUi by lazy {
        CandidateUi(context, theme, horizontalCandidate.view).apply {
            prevPageButton.setOnClickListener {
                horizontalCandidate.page(-1)
            }
            nextPageButton.setOnClickListener {
                horizontalCandidate.page(1)
            }
            keyboardToggleButton.setOnClickListener {
                // 主键盘开关：显示中且是主键盘 → 关闭；否则 → 打开主键盘
                if (windowManager.isKeyboardWindowVisible() && keyboardWindow.currentLayoutName == TextKeyboard.Name) {
                    noteUserHide()
                    windowManager.setKeyboardWindowVisible(false)
                } else {
                    windowManager.setKeyboardWindowVisible(true)
                    keyboardWindow.switchLayoutSync(TextKeyboard.Name)
                }
                updateKeyboardToggleButton()
            }
            expandButton.apply {
                swipeEnabled = true
                swipeThresholdY = dp(HEIGHT.toFloat())
                onGestureListener = swipeDownExpandCallback
            }
        }.also { ui ->
            horizontalCandidate.setPagingStateListener { hasPrev, hasNext ->
                updateCandidatePageButtons(ui, hasPrev, hasNext)
            }
        }
    }

    private val titleUi by lazy {
        TitleUi(context, theme)
    }

    private val barStateMachine = KawaiiBarStateMachine.new {
        switchUiByState(it)
    }

    val expandButtonStateMachine = ExpandButtonStateMachine.new {
        when (it) {
            ClickToAttachWindow -> {
                setExpandButtonToAttach()
                setExpandButtonEnabled(true)
            }
            ClickToDetachWindow -> {
                setExpandButtonToDetach()
                setExpandButtonEnabled(true)
            }
            Hidden -> {
                setExpandButtonEnabled(false)
            }
        }
    }

    // set expand candidate button to create expand candidate
    private fun setExpandButtonToAttach() {
        candidateUi.expandButton.setOnClickListener {
            windowManager.attachWindow(
                when (expandedCandidateStyle) {
                    ExpandedCandidateStyle.Grid -> GridExpandedCandidateWindow()
                    ExpandedCandidateStyle.Flexbox -> FlexboxExpandedCandidateWindow()
                }
            )
        }
        candidateUi.expandButton.setIcon(R.drawable.ic_baseline_expand_more_24)
        candidateUi.expandButton.contentDescription = context.getString(R.string.expand_candidates_list)
    }

    // set expand candidate button to close expand candidate
    private fun setExpandButtonToDetach() {
        candidateUi.expandButton.setOnClickListener {
            windowManager.attachWindow(KeyboardWindow)
        }
        candidateUi.expandButton.setIcon(R.drawable.ic_baseline_expand_less_24)
        candidateUi.expandButton.contentDescription = context.getString(R.string.hide_candidates_list)
    }

    // should be used with setExpandButtonToAttach or setExpandButtonToDetach
    private fun setExpandButtonEnabled(enabled: Boolean) {
        expandButtonEnabledByState = enabled
        updateExpandButtonVisibility()
    }

    private fun updateExpandButtonVisibility() {
        val visible = expandButtonEnabledByState && windowManager.isKeyboardWindowVisible()
        candidateUi.expandButton.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun updateCandidatePageButtons(ui: CandidateUi, hasPrev: Boolean, hasNext: Boolean) {
        val multiPage = hasPrev || hasNext
        ui.prevPageButton.visibility = if (multiPage) View.VISIBLE else View.INVISIBLE
        ui.nextPageButton.visibility = if (multiPage) View.VISIBLE else View.INVISIBLE
        ui.prevPageButton.isEnabled = hasPrev
        ui.nextPageButton.isEnabled = hasNext
        ui.prevPageButton.alpha = if (hasPrev) 1f else 0.35f
        ui.nextPageButton.alpha = if (hasNext) 1f else 0.35f
    }

    fun isCandidateUiShowing(): Boolean = view.displayedChild == Candidate.ordinal

    /**
     * Force the bar back to its Idle state (hides the candidate surface, shows the toolbar).
     *
     * Used when [org.fcitx.fcitx5.android.input.InputView] was hidden and is briefly revealed
     * in physical-keyboard mode — e.g. to host the symbol picker. Such a reveal can skip the
     * normal event flow, so the bar could otherwise keep showing its pre-hide candidate list.
     * Pushing to Idle hides that stale surface; the live candidate list is repushed by the next
     * candidate event (InputView now collects events in both keyboard modes).
     */
    fun resetToIdleState() {
        barStateMachine.push(PreeditUpdated, PreeditEmpty to true)
        barStateMachine.push(CandidatesUpdated, CandidateEmpty to true)
    }

    /**
     * 「隐藏状态栏」是否应该收起当前这条横条。
     *
     * 收起只影响这一行的高度——`InputView` 里 `windowManager.view` 是用 `below(kawaiiBar.view)`
     * 约束的，横条 GONE 后键盘区自动拉满，而键盘自身高度（屏高 × keyboardHeightPercent）与底边
     * 位置完全不动。以下三类必须保持显示，别顺手一起收掉：
     *  - `Candidate`：水平候选栏，这是本开关的核心保证；
     *  - `Title`：扩展窗口（剪贴板 / 文本编辑 / 状态图标区）的标题栏带返回键，收起会把用户困在窗口里；
     *  - `Idle` 里承载实质内容的子态（剪贴板建议 / 密码数字行 / 内联建议）收起等于功能静默失效。
     */
    private fun shouldHideStatusBar(): Boolean =
        hideStatusBar &&
                barStateMachine.currentState == KawaiiBarStateMachine.State.Idle &&
                idleUi.isDecorativeState

    private fun refreshBarVisibility() {
        val target = if (shouldHideStatusBar()) View.GONE else View.VISIBLE
        if (view.visibility == target) return
        Timber.d(
            "Status bar -> ${if (target == View.GONE) "GONE" else "VISIBLE"} " +
                    "(bar=${barStateMachine.currentState}, idle=${idleUi.currentState})"
        )
        view.visibility = target
        // 本行高度变化会改变 keyboardView（进而 IME 窗口）高度，让框架重算可见区与触摸区
        service.requestInsetsUpdate()
    }

    private fun switchUiByState(state: KawaiiBarStateMachine.State) {
        val index = state.ordinal
        if (view.displayedChild == index) return
        val new = view.getChildAt(index)
        if (new != titleUi.root) {
            titleUi.setReturnButtonOnClickListener { }
            titleUi.setHideButtonOnClickListener { }
            titleUi.setTitle("")
            titleUi.removeExtension()
        }
        view.displayedChild = index
        refreshBarVisibility()
    }

    override val view by lazy {
        ViewAnimator(context).apply {
            backgroundColor =
                if (ThemeManager.prefs.keyBorder.getValue()) Color.TRANSPARENT
                else theme.barColor
            add(idleUi.root, lParams(matchParent, matchParent))
            add(candidateUi.root, lParams(matchParent, matchParent))
            add(titleUi.root, lParams(matchParent, matchParent))
            // 初始可见性：此处不能走 refreshBarVisibility()，那会重入本 `view` 的懒加载
            visibility = if (shouldHideStatusBar()) View.GONE else View.VISIBLE
        }
    }

    override fun onScopeSetupFinished(scope: DynamicScope) {
        ClipboardManager.lastEntry?.let {
            val now = System.currentTimeMillis()
            val clipboardTimeout = clipboardItemTimeout.getValue() * 1000L
            if (now - it.timestamp < clipboardTimeout) {
                onClipboardUpdateListener.onUpdate(it)
            }
        }
        ClipboardManager.addOnUpdateListener(onClipboardUpdateListener)
        clipboardSuggestion.registerOnChangeListener(onClipboardSuggestionUpdateListener)
        clipboardItemTimeout.registerOnChangeListener(onClipboardTimeoutUpdateListener)
        prefs.candidateBar.hideStatusBar.registerOnChangeListener(onHideStatusBarChangeListener)
        prefs.candidateBar.showVirtualKeyboardButton
            .registerOnChangeListener(onShowVirtualKeyboardButtonChangeListener)
        // 初始按设置决定顶栏键盘切换按钮是否显示（默认关 → 隐藏）。
        applyKeyboardToggleButtonVisibility()
        // 输入服务销毁时确保录音与识别器资源释放
        service.lifecycle.addObserver(voiceLifecycleObserver)
    }

    /**
     * Release every registration made in [onScopeSetupFinished]. Called from
     * [org.fcitx.fcitx5.android.input.InputView.onDetachedFromWindow] when this generation dies:
     * without it, AppPrefs listeners + the ClipboardManager listener + the service lifecycle
     * observer each pin this bar (and its whole ViewAnimator tree) across every InputView
     * recreation — the slow leak that eventually OOM'd InputView construction.
     */
    fun teardown() {
        ClipboardManager.removeOnUpdateListener(onClipboardUpdateListener)
        clipboardSuggestion.unregisterOnChangeListener(onClipboardSuggestionUpdateListener)
        clipboardItemTimeout.unregisterOnChangeListener(onClipboardTimeoutUpdateListener)
        prefs.candidateBar.hideStatusBar.unregisterOnChangeListener(onHideStatusBarChangeListener)
        prefs.candidateBar.showVirtualKeyboardButton
            .unregisterOnChangeListener(onShowVirtualKeyboardButtonChangeListener)
        service.lifecycle.removeObserver(voiceLifecycleObserver)
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            idleUi.privateMode(info.imeOptions.hasFlag(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        }
        isCapabilityFlagsPassword = toolbarNumRowOnPassword && capFlags.has(CapabilityFlag.Password)
        isInlineSuggestionPresent = false
        numberRowState = NumberRowState.Auto
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            idleUi.inlineSuggestionsBar.clear()
        }
        voiceInputSubtype = InputMethodUtil.findVoiceSubtype(preferredVoiceInput)
        val shouldShowVoiceInput =
            showVoiceInputButton && voiceInputSubtype != null && !capFlags.has(CapabilityFlag.Password)
        idleUi.setHideKeyboardIsVoiceInput(
            shouldShowVoiceInput,
            if (shouldShowVoiceInput) switchToVoiceInputCallback else hideKeyboardCallback
        )
        // 本地语音输入：密码框不显示；切换输入框时中止进行中的录音
        val showBuiltInVoice = builtInVoiceInput && !capFlags.has(CapabilityFlag.Password)
        idleUi.voiceInputSlot.visibility = if (showBuiltInVoice) View.VISIBLE else View.GONE
        if (voiceInputController.state != VoiceInputController.State.Idle) {
            // 切输入框一律丢弃进行中的会话：stop 的迟到识别结果会提交到【新】输入框（文字串字段），
            // 丢弃比错位上屏安全得多
            voiceInputController.destroy()
        }
        // 微信自动获取输入焦点（默认关）：目标是「能直接用物理键盘打字」，不是弹虚拟键盘。
        // requestShowSelf 把输入会话带起来后立刻收起虚拟键盘面板；两道冷却防止把用户刚关掉的
        // 键盘又顶回来（onStartInput 会因编辑器重启反复触发，"打开就关不了"就是它）。
        // Passport 固定行例外：常驻行（自定义键盘）挂在状态栏下，不跟着收。
        // 虚拟键盘正可见时（用户在虚拟键盘上打字、按回车发送后微信重启会话）不收键盘：
        // 本项的本意是让物理键盘用户进微信时别弹软键盘，只有软键盘本就隐藏（物理键盘态）才
        // 需要强制保持隐藏。若此刻键盘可见，这里的 setKeyboardWindowVisible(false) 会把用户
        // 正在用的虚拟键盘收掉——sent 后每次重启会话都会中招。
        // 用 isKeyboardWindowVisible 而非 isVirtualKeyboard：后者在本机型 Disabled 模式下恒 true。
        if (autoShowKeyboard && !capFlags.has(CapabilityFlag.Password) &&
            info.packageName == WECHAT_PACKAGE &&
            !windowManager.isKeyboardWindowVisible()
        ) {
            val now = SystemClock.uptimeMillis()
            if (now - lastUserHideAt > USER_HIDE_COOLDOWN_MS &&
                now - lastAutoShowAt > AUTO_SHOW_COOLDOWN_MS
            ) {
                lastAutoShowAt = now
                service.requestShowSelf(0)
                if (!HardwareKeyProfiles.customKeyboardPinned()) {
                    windowManager.setKeyboardWindowVisible(false)
                }
                updateKeyboardToggleButton()
            }
        }
        updateKeyboardToggleButton()
        // 同步应用层 latch + 框架层 sticky 的合并状态
        systemAltSticky = service.isSystemAltSticky()
        idleUi.updateAltLockButton(isAltLockedOrSticky)
        idleUi.updateCapsLockButton(service.isCapsLatched())
        fcitx.launchOnReady {
            updateInputMethodIcon(it.inputMethodEntryCached)
        }
        evalIdleUiState()
    }

    override fun onImeUpdate(ime: InputMethodEntry) {
        updateInputMethodIcon(ime)
    }

    private fun updateInputMethodIcon(ime: InputMethodEntry) {
        idleUi.inputMethodButton.setIcon(StatusIconMapping.fromEntry(ime))
        idleUi.inputMethodButton.contentDescription = ime.name
    }

    override fun onPreeditEmptyStateUpdate(empty: Boolean) {
        barStateMachine.push(PreeditUpdated, PreeditEmpty to empty)
    }

    override fun onCandidateUpdate(data: CandidateListEvent.Data) {
        barStateMachine.push(CandidatesUpdated, CandidateEmpty to data.candidates.isEmpty())
    }

    override fun onPagedCandidateUpdate(data: PagedCandidateEvent.Data) = Unit

    override fun onWindowAttached(window: InputWindow) {
        if (hideKeyboardOnNextKeyboardAttach && window is KeyboardWindow) {
            hideKeyboardOnNextKeyboardAttach = false
            // Passport 固定行：从工具窗（剪贴板/编辑/状态）回键盘时不收常驻行，只收普通主键盘。
            if (!HardwareKeyProfiles.customKeyboardPinned()) {
                windowManager.setKeyboardWindowVisible(false)
            }
        }
        when (window) {
            is InputWindow.ExtendedInputWindow<*> -> {
                titleUi.setTitle(window.title)
                window.onCreateBarExtension()?.let { titleUi.addExtension(it, window.showTitle) }
                titleUi.setReturnButtonOnClickListener {
                    windowManager.attachWindow(KeyboardWindow)
                }
                titleUi.setHideButtonOnClickListener {
                    commonKeyActionListener.onHideWindow?.invoke()
                }
                barStateMachine.push(ExtendedWindowAttached)
            }
            else -> {}
        }
    }

    override fun onWindowDetached(window: InputWindow) {
        if (window is ClipboardWindow || window is TextEditingWindow || window is StatusAreaWindow) {
            hideKeyboardOnNextKeyboardAttach = true
        }
        barStateMachine.push(WindowDetached)
    }

    private val suggestionSize by lazy {
        Size(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(HEIGHT))
    }

    private val directExecutor by lazy {
        Executor { it.run() }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun handleInlineSuggestions(response: InlineSuggestionsResponse): Boolean {
        val suggestions = response.inlineSuggestions
        if (suggestions.isEmpty()) {
            isInlineSuggestionPresent = false
            evalIdleUiState()
            idleUi.inlineSuggestionsBar.clear()
            return true
        }
        var pinned: InlineSuggestion? = null
        val scrollable = mutableListOf<InlineSuggestion>()
        var extraPinnedCount = 0
        suggestions.forEach {
            if (it.info.isPinned) {
                if (pinned == null) {
                    pinned = it
                } else {
                    scrollable.add(extraPinnedCount++, it)
                }
            } else {
                scrollable.add(it)
            }
        }
        service.lifecycleScope.launch {
            idleUi.inlineSuggestionsBar.setPinnedView(
                pinned?.let { inflateInlineContentView(it) }
            )
        }
        service.lifecycleScope.launch {
            val views = scrollable.map { s ->
                service.lifecycleScope.async {
                    inflateInlineContentView(s)
                }
            }.awaitAll()
            idleUi.inlineSuggestionsBar.setScrollableViews(views)
        }
        isInlineSuggestionPresent = true
        evalIdleUiState()
        return true
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun inflateInlineContentView(suggestion: InlineSuggestion): InlineContentView? {
        return suspendCancellableCoroutine { c ->
            // callback view might be null
            suggestion.inflate(context, suggestionSize, directExecutor) { v ->
                c.resume(v)
            }
        }
    }

    companion object {
        const val HEIGHT = 40

        /** 「微信自动获取输入焦点」的目标应用包名。 */
        private const val WECHAT_PACKAGE = "com.tencent.mm"

        /** 用户主动收起键盘后，多久内不再自动获取焦点（防"刚关掉又被顶回来"）。 */
        private const val USER_HIDE_COOLDOWN_MS = 10_000L

        /** 两次自动获取焦点的最小间隔（防编辑器重启风暴）。 */
        private const val AUTO_SHOW_COOLDOWN_MS = 5_000L
    }

    fun onKeyboardLayoutSwitched(isNumber: Boolean) {
        isKeyboardLayoutNumber = isNumber
        evalIdleUiState()
    }

}
