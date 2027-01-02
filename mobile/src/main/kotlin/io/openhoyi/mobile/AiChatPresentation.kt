package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputConnection
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView

/** Routes system bars, display cutouts, and IME insets so the chat backdrop and bars extend edge-to-edge. */
internal data class AiChatInsetLayout(
    val header: SystemBarInsets,
    val transcript: SystemBarInsets,
    val composerDock: SystemBarInsets,
    val safeWindow: SystemBarInsets,
    val imeVisible: Boolean,
)

internal object AiChatInsetPolicy {
    fun resolve(
        bars: SystemBarInsets,
        imeBottom: Int,
        imeVisible: Boolean,
    ): AiChatInsetLayout {
        val safeLeft = bars.left.coerceAtLeast(0)
        val safeTop = bars.top.coerceAtLeast(0)
        val safeRight = bars.right.coerceAtLeast(0)
        val safeBottom = maxOf(bars.bottom.coerceAtLeast(0), imeBottom.coerceAtLeast(0))
        return AiChatInsetLayout(
            header = SystemBarInsets(left = safeLeft, top = safeTop, right = safeRight, bottom = 0),
            transcript = SystemBarInsets(left = safeLeft, top = 0, right = safeRight, bottom = 0),
            composerDock = SystemBarInsets(left = safeLeft, top = 0, right = safeRight, bottom = safeBottom),
            safeWindow = SystemBarInsets(left = safeLeft, top = safeTop, right = safeRight, bottom = safeBottom),
            imeVisible = imeVisible,
        )
    }
}

/** Shared, display-only chat shell. The host owns all storage, service and request behavior. */
internal class AiChatPresentation(
    private val context: Context,
    private val visual: SettingsVisualStyle,
    initialDraft: String,
    selectionStart: Int,
    selectionEnd: Int,
    private val onBack: () -> Unit,
    private val onNewChat: () -> Unit,
    private val onKey: () -> Unit,
    private val onSendOrStop: () -> Unit,
    private val onOpenLink: ((String) -> Unit)? = null,
    private val keyEnabled: Boolean = true,
    private val onUsage: (() -> Unit)? = null,
    private val onAttachment: (() -> Unit)? = null,
    private val onRemoveAttachment: ((AiAttachment) -> Unit)? = null,
    private val onModel: (() -> Unit)? = null,
    private val onReasoning: (() -> Unit)? = null,
    private val onOpenCurve: ((AiCurveCard) -> Unit)? = null,
    private val curveAvailable: (AiCurveCard) -> Boolean = { false },
    private val onReviewCurve: ((AiCurveCard) -> Unit)? = null,
    private val curveReviewable: (AiCurveCard) -> Boolean = { false },
    private val onViewCurve: ((AiCurveCard) -> Unit)? = null,
    private val curveLibraryAvailable: (AiCurveCard) -> Boolean = { false },
    private val onReviewAction: ((AiActionCard, Set<String>?) -> Unit)? = null,
    private val onUndoAction: ((AiActionCard) -> Unit)? = null,
    private val actionReviewable: (AiActionCard) -> Boolean = { false },
    private val actionCommitted: (AiActionCard) -> Boolean = { false },
    private val actionUndone: (AiActionCard) -> Boolean = { false },
    private val actionCanUndo: (AiActionCard) -> Boolean = { false },
    private val resolveActionCurveName: (String) -> String = { it },
    private val onChooseAttachment: ((AiAttachmentChoice) -> Unit)? = null,
    private val onSwapDraft: (() -> Unit)? = null,
    private val onSelectTemplate: ((AiPromptTemplate) -> Unit)? = null,
    private val pageBackgrounds: AppBackgroundStore? = null,
) {
    private val style = visual.palette
    private val assistantTextInset = style.dp(14)
    val root: LinearLayout
    val transcript: LinearLayout
    val input: EditText
    val send: Button
    private var attachmentButton: Button? = null
    private lateinit var draftFiles: LinearLayout
    private var swapDraftButton: Button? = null
    private lateinit var draftImages: LinearLayout
    private lateinit var draftImageScroll: HorizontalScrollView
    private var promptTemplateHost: FrameLayout? = null
    private var promptTemplateButtons: List<Button> = emptyList()
    private var imeVisible = false
    private var appliedSafeInsets = SystemBarInsets.ZERO
    private var headerWallpaperActive = false
    private lateinit var headerOverlay: LinearLayout
    private lateinit var composerDock: LinearLayout
    private var imagePreviews: AiImagePreviews? = null
    val status: TextView
    val scroll: ScrollView
    var options: PopupWindow? = null
        private set
    private var messageCopyAnchor: View? = null
    private var currentModelId = AiModelPolicy.FLASH
    private var busy = false
    private var lastEnterDownTime = Long.MIN_VALUE
    private fun composing(): Boolean = BaseInputConnection.getComposingSpanStart(input.text) >= 0
    private fun hardwareEnter(event: KeyEvent): Boolean {
        val decision = AiChatKeyboardPolicy.hardware(event.keyCode == KeyEvent.KEYCODE_ENTER,
            event.action == KeyEvent.ACTION_DOWN, event.action == KeyEvent.ACTION_UP,
            event.isShiftPressed, event.repeatCount > 0, input.text.isNotBlank(), busy, composing())
        if (decision == AiChatKeyboardPolicy.Decision.SEND && event.downTime != lastEnterDownTime) {
            lastEnterDownTime = event.downTime
            onSendOrStop()
        }
        return decision != AiChatKeyboardPolicy.Decision.PASS
    }
    init {
        (context as? android.app.Activity)?.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        root = style.column("ai/chat/root").apply {
            setBackgroundColor(style.page)
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = EdgeToEdgeWindow.extractSystemBarInsets(insets)
                val imeBottom = EdgeToEdgeWindow.extractImeBottom(insets)
                val imeOpen = if (Build.VERSION.SDK_INT >= 30) {
                    insets.isVisible(WindowInsets.Type.ime())
                } else {
                    bars.bottom > style.dp(100)
                }
                applyInsetLayout(AiChatInsetPolicy.resolve(bars, imeBottom, imeOpen))
                insets
            }
        }
        val toolbar = style.row("ai/chat/toolbar").apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(12), style.dp(4), style.dp(12), style.dp(4))
        }
        toolbar.addView(ImageView(context).apply {
            setImageDrawable(HomeVisualIcon.drawable(context, "back", style.accent))
            contentDescription = context.getString(R.string.ui_back)
            setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
            background = style.shape((style.page and 0x00FFFFFF) or (128 shl 24), radius = 24)
            isFocusable = true; setOnClickListener { onBack() }
        }, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        // Measure the previous stacked brand as the height budget; keep the chat viewport
        // unchanged in supported windows without fixing a height that could crop scaled text.
        val previousBrandTitle = style.text(context.getString(R.string.ai_title), TaskProductVisualStyle.section)
        val brandTitle = style.text(context.getString(R.string.ai_title), TaskProductVisualStyle.Type(18, 700, 23)).apply {
            gravity = Gravity.CENTER
            tag = "ai/chat/brand-title"
            setShadowLayer(style.dp(2).toFloat(), 0f, 0f, style.page)
        }
        val brand = object : LinearLayout(context) {
            init { orientation = HORIZONTAL; gravity = Gravity.CENTER; isBaselineAligned = false }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = View.MeasureSpec.getSize(widthMeasureSpec)
                val freeHeight = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                previousBrandTitle.measure(View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.AT_MOST), freeHeight)
                minimumHeight = style.dp(32) + previousBrandTitle.measuredHeight
                brandTitle.maxWidth = (available - style.dp(60)).coerceAtLeast(1)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            addView(ImageView(context).apply {
                tag = "ai/chat/machine-brand"
                setImageResource(R.drawable.hoyi_machine)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(style.dp(2), style.dp(2), style.dp(2), style.dp(2))
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(style.surface)
                }
                clipToOutline = true
                elevation = style.dp(2).toFloat()
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(style.dp(52), style.dp(52)).apply { marginEnd = style.dp(8) })
            addView(brandTitle, LinearLayout.LayoutParams(-2, -2))
        }
        toolbar.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        val menuButton = style.button(object : Button(context) {
            private val icon = HomeVisualIcon.drawable(context, "more", style.accent)
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val left = (width - icon.intrinsicWidth) / 2
                val top = (height - icon.intrinsicHeight) / 2
                icon.setBounds(left, top, left + icon.intrinsicWidth, top + icon.intrinsicHeight)
                icon.draw(canvas)
            }
        }).apply {
            text = ""; contentDescription = context.getString(R.string.ai_options)
            background = RippleDrawable(ColorStateList.valueOf(style.selected),
                style.shape((style.page and 0x00FFFFFF) or (128 shl 24), radius = 24), null)
            setOnClickListener { showOptions(this) }
        }
        toolbar.addView(menuButton, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        val header = style.column("ai/chat/header-overlay").apply {
            // The gradient already provides contrast for the toolbar. A solid page backing here
            // would mask the wallpaper throughout the lower toolbar, not just behind the labels.
            keepOwnBackdropTreatment()
            val fade = style.dp(12)
            // Preserve the former 1dp separator plus 12dp transcript gap in the
            // scrollable leading space, without a hard divider below the overlay.
            setPadding(0, 0, 0, fade + style.dp(1))
            // The lower action-bar body is translucent, not just its trailing gap.
            // Behind the status bar, photo mode uses a soft translucent scrim so wallpaper
            // flows seamlessly to the top edge while keeping status bar icons legible.
            background = object : Drawable() {
                private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                private var lastTop = Int.MIN_VALUE
                private var lastBottom = Int.MIN_VALUE
                private var lastPaddingTop = Int.MIN_VALUE
                private var lastPhoto = false

                private fun ensureShader(bounds: Rect) {
                    val padTop = this@apply.paddingTop
                    if (lastTop == bounds.top && lastBottom == bounds.bottom &&
                        lastPaddingTop == padTop && lastPhoto == headerWallpaperActive &&
                        paint.shader != null
                    ) return
                    lastTop = bounds.top
                    lastBottom = bounds.bottom
                    lastPaddingTop = padTop
                    lastPhoto = headerWallpaperActive
                    val rgb = style.page and 0x00FFFFFF
                    val height = bounds.height().toFloat().coerceAtLeast(1f)
                    val toolbarStart = (padTop / height).coerceIn(0f, 0.9f)
                    val fadeSpan = (1f - toolbarStart).coerceAtLeast(0.01f)
                    val colors = if (headerWallpaperActive) {
                        intArrayOf(
                            rgb or (180 shl 24),
                            rgb or (180 shl 24),
                            rgb or (168 shl 24),
                            rgb or (112 shl 24),
                            rgb,
                        )
                    } else {
                        intArrayOf(
                            style.page,
                            style.page,
                            rgb or (242 shl 24),
                            rgb or (128 shl 24),
                            rgb,
                        )
                    }
                    val stops = floatArrayOf(
                        0f,
                        toolbarStart,
                        toolbarStart + 0.45f * fadeSpan,
                        toolbarStart + 0.72f * fadeSpan,
                        1f,
                    )
                    paint.shader = android.graphics.LinearGradient(
                        0f, bounds.top.toFloat(), 0f, bounds.bottom.toFloat(),
                        colors, stops, android.graphics.Shader.TileMode.CLAMP,
                    )
                }

                override fun onBoundsChange(bounds: Rect) {
                    ensureShader(bounds)
                }

                override fun draw(canvas: Canvas) {
                    ensureShader(bounds)
                    canvas.drawRect(bounds, paint)
                }

                override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
                override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
                @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
            }
            // Blank header pixels consume taps instead of activating links beneath it.
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        headerOverlay = header
        header.addView(toolbar, LinearLayout.LayoutParams(-1, -2))
        transcript = style.column("ai/chat/transcript").apply {
            setPadding(style.dp(16), 0, style.dp(16), style.dp(16))
        }
        val transcriptFrame = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = View.MeasureSpec.getSize(widthMeasureSpec)
                (transcript.layoutParams as FrameLayout.LayoutParams).width = minOf(width, style.dp(760))
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply { addView(transcript, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL)) }
        scroll = ScrollView(context).apply {
            isFillViewport = true
            clipToPadding = false
            clipChildren = false
            addView(transcriptFrame)
        }
        val conversation = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                // This spacer belongs to scroll content, not the viewport. It scrolls away
                // under the header while preserving the old initial/restored text positions.
                header.measure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                if (transcriptFrame.paddingTop != header.measuredHeight)
                    transcriptFrame.setPadding(0, header.measuredHeight, 0, 0)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            tag = "ai/chat/conversation-overlay"
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
            addView(header, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        }
        root.addView(conversation, LinearLayout.LayoutParams(-1, 0, 1f))
        // Transcript alone scrolls. The composer never follows the growing message history.
        val composer = style.row("ai/chat/composer").apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
        }
        val inputFrame = style.row("ai/chat/input-frame").apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(2), 0, style.dp(2), 0)
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_activated), style.shape(style.surface, radius = 24).apply {
                    setStroke(style.dp(1).coerceAtLeast(1), style.accent)
                })
                addState(intArrayOf(), style.shape(style.surface, outline = true, radius = 24))
            }
        }
        composer.addView(inputFrame, LinearLayout.LayoutParams(-1, -2))
        status = style.text("", TaskProductVisualStyle.auxiliary, "ai/chat/status", true).apply {
            setPadding(assistantTextInset, 0, assistantTextInset, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        input = object : EditText(context) {
            override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
                val connection = super.onCreateInputConnection(outAttrs)
                // AOSP TextView adds NO_ENTER_ACTION to every multiline editor. Keep multiline
                // editing while letting the IME present Send; Shift+Enter remains a newline.
                outAttrs.imeOptions = (outAttrs.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION.inv()
                    and EditorInfo.IME_MASK_ACTION.inv()) or EditorInfo.IME_ACTION_SEND
                return connection
            }
        }.apply {
            hint = context.getString(R.string.ai_input); contentDescription = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            filters = arrayOf(InputFilter.LengthFilter(AiChatPolicy.INPUT_CHARS))
            minLines = 1; maxLines = if (context.resources.configuration.screenHeightDp < 480) 2 else 3
            isSaveEnabled = false; isSaveFromParentEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            visual.input(this)
            background = null
            minHeight = style.dp(48); minimumHeight = style.dp(48)
            setOnFocusChangeListener { _, focused -> inputFrame.isActivated = focused }
            setText(initialDraft)
            setSelection(selectionStart.coerceIn(0, length()), selectionEnd.coerceIn(0, length()))
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_ENTER) hardwareEnter(event) else false
            }
            setOnEditorActionListener { _, actionId, event ->
                if (event?.keyCode == KeyEvent.KEYCODE_ENTER) hardwareEnter(event)
                else when (AiChatKeyboardPolicy.ime(actionId == EditorInfo.IME_ACTION_SEND,
                    text.isNotBlank(), busy, composing())) {
                    AiChatKeyboardPolicy.Decision.SEND -> { onSendOrStop(); true }
                    AiChatKeyboardPolicy.Decision.CONSUME -> true
                    AiChatKeyboardPolicy.Decision.PASS -> false
                }
            }
        }
        if (onAttachment != null || onChooseAttachment != null) {
            attachmentButton = style.button(Button(context)).apply {
                text = ""; compoundDrawablePadding = 0
                setPadding(0, 0, 0, 0)
                setCompoundDrawablesWithIntrinsicBounds(null, null, null, null)
                // Keep the full 48dp hit area; only feedback paints inside the frame stroke.
                background = android.graphics.drawable.InsetDrawable(
                    RippleDrawable(ColorStateList.valueOf(style.selected), null, style.shape(Color.WHITE, radius = 20)), style.dp(4))
                foreground = ChatPlusIcon(style.accent, style.dp(28))
                contentDescription = context.getString(R.string.ai_attachment_add)
                setOnClickListener { showAttachmentMenu(this) }
            }.also { inputFrame.addView(it, LinearLayout.LayoutParams(style.dp(48), style.dp(48))) }
        }
        inputFrame.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        send = object : Button(context) {
            private val iconInk = if (style.studio) style.onPrimary else Color.WHITE
            private val sendIcon = ChatActionIcon(false, style.dp(20), iconInk)
            private val stopIcon = ChatActionIcon(true, style.dp(20), iconInk)
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val icon = if (busy) stopIcon else sendIcon
                val left = (width - icon.intrinsicWidth) / 2
                val top = (height - icon.intrinsicHeight) / 2
                icon.setBounds(left, top, left + icon.intrinsicWidth, top + icon.intrinsicHeight)
                icon.draw(canvas)
            }
        }.apply {
            text = ""; contentDescription = context.getString(R.string.ai_send)
            backgroundTintList = null; stateListAnimator = null; elevation = 0f
            // A 40dp visual circle inside the unchanged 48dp touch target leaves the
            // shared input outline visible above and below, without widening the composer.
            background = android.graphics.drawable.InsetDrawable(
                RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), style.shape(style.primary, radius = 20), null), style.dp(4))
            setPadding(0, 0, 0, 0)
            minWidth = style.dp(48); minHeight = style.dp(48)
            isAllCaps = false
            gravity = Gravity.CENTER
            setOnClickListener { onSendOrStop() }
        }
        inputFrame.addView(send, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        root.addView(View(context).apply {
            tag = "ai/chat/composer-divider"
            setBackgroundColor(style.border)
        }, LinearLayout.LayoutParams(-1, style.dp(1)))
        composerDock = style.column("ai/chat/composer-dock").apply {
            protectBackdropContent()
        }
        val composerFrame = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = View.MeasureSpec.getSize(widthMeasureSpec)
                (composer.layoutParams as FrameLayout.LayoutParams).width = minOf(width, style.dp(760))
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply { addView(composer, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL)) }
        draftFiles = style.column("ai/chat/attachments").apply {
            setPadding(style.dp(16), style.dp(4), style.dp(16), style.dp(4))
        }
        draftImages = style.row("ai/chat/draft-images").apply {
            setPadding(style.dp(16), style.dp(4), style.dp(16), style.dp(4))
        }
        draftImageScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(draftImages, FrameLayout.LayoutParams(-2, -2))
        }
        composerDock.addView(draftImageScroll, LinearLayout.LayoutParams(-1, -2))
        composerDock.addView(draftFiles, LinearLayout.LayoutParams(-1, -2))
        onSwapDraft?.let { swap ->
            swapDraftButton = style.button(Button(context)).apply {
                text = context.getString(R.string.ai_swap_draft)
                visibility = View.GONE
                setOnClickListener { swap() }
                composerDock.addView(this, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(16) })
            }
        }
        onSelectTemplate?.let { selectTemplate ->
            val row = style.row("ai/chat/prompt-templates").apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(style.dp(12), 0, style.dp(12), 0)
            }
            promptTemplateButtons = AiPromptTemplates.all.mapIndexed { index, template ->
                Button(context).apply {
                    tag = "ai/chat/prompt-template/${template.id}"
                    text = context.getString(template.labelRes)
                    style.apply(this, TaskProductVisualStyle.auxiliary)
                    setTextColor(style.ink)
                    isAllCaps = false
                    stateListAnimator = null
                    elevation = 0f
                    backgroundTintList = null
                    gravity = Gravity.CENTER
                    minWidth = style.dp(48)
                    minHeight = style.dp(48)
                    minimumWidth = style.dp(48)
                    minimumHeight = style.dp(48)
                    setSingleLine(false)
                    maxLines = 1
                    ellipsize = null
                    background = android.graphics.drawable.InsetDrawable(
                        RippleDrawable(
                            ColorStateList.valueOf(style.selected),
                            style.shape(style.surface, outline = true, radius = 999),
                            style.shape(Color.WHITE, radius = 999),
                        ),
                        0, style.dp(7), 0, style.dp(5),
                    )
                    // Set padding after background so InsetDrawable's zero horizontal padding does not wipe it.
                    setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
                    keepOwnBackdropTreatment()
                    setOnClickListener { selectTemplate(template) }
                }.also { chip ->
                    row.addView(chip, LinearLayout.LayoutParams(-2, -2).apply {
                        if (index > 0) marginStart = style.dp(8)
                    })
                }
            }
            val stripScroll = HorizontalScrollView(context).apply {
                tag = "ai/chat/prompt-templates-scroll"
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
                addView(row, FrameLayout.LayoutParams(-2, -2))
            }
            promptTemplateHost = object : FrameLayout(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val width = View.MeasureSpec.getSize(widthMeasureSpec)
                    (stripScroll.layoutParams as FrameLayout.LayoutParams).width = minOf(width, style.dp(760))
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }.apply {
                tag = "ai/chat/prompt-templates-host"
                addView(stripScroll, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
            }
            composerDock.addView(promptTemplateHost, LinearLayout.LayoutParams(-1, -2))
        }
        composerDock.addView(composerFrame, LinearLayout.LayoutParams(-1, -2))
        root.addView(composerDock, LinearLayout.LayoutParams(-1, -2))
        pageBackgrounds?.let { store ->
            root.observeActiveWallpaper(store) { photo ->
                if (headerWallpaperActive != photo) {
                    headerWallpaperActive = photo
                    headerOverlay.background?.invalidateSelf()
                }
            }
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { view.requestApplyInsets() }
            override fun onViewDetachedFromWindow(view: View) { dismissOptions() }
        })
    }

    private fun applyInsetLayout(layout: AiChatInsetLayout) {
        appliedSafeInsets = layout.safeWindow
        EdgeToEdgeWindow.applyPaddingPreservingBase(headerOverlay, layout.header)
        headerOverlay.background?.invalidateSelf()
        EdgeToEdgeWindow.applyPaddingPreservingBase(scroll, layout.transcript)
        EdgeToEdgeWindow.applyPaddingPreservingBase(composerDock, layout.composerDock)
        if (imeVisible != layout.imeVisible) {
            imeVisible = layout.imeVisible
            updatePromptTemplatesVisibility()
        }
    }
    fun dismissOptions() {
        val popup = options
        options = null
        messageCopyAnchor = null
        popup?.dismiss()
    }
    private fun dismissMessageCopy() {
        if (messageCopyAnchor != null) dismissOptions()
    }
    private fun trackOptions(popup: PopupWindow, copyAnchor: View? = null) {
        options = popup
        messageCopyAnchor = copyAnchor
        popup.setOnDismissListener {
            if (options === popup) {
                options = null
                messageCopyAnchor = null
            }
        }
    }
    private var waitingDotsFrame = 0
    private var waitingStatus: String? = null
    private val waitingDots = object : Runnable {
        override fun run() {
            val text = waitingStatus ?: return
            if (!thinkingToggle.isAttachedToWindow || thinkingToggle.windowVisibility != View.VISIBLE) {
                stopWaitingDots()
                return
            }
            waitingDotsFrame = (waitingDotsFrame + 1) % 3
            thinkingToggle.text = AiWaitingDots.frame(text, waitingDotsFrame)
            thinkingToggle.postDelayed(this, 500L)
        }
    }
    private fun stopWaitingDots() {
        if (waitingStatus == null) return
        waitingStatus = null
        thinkingToggle.removeCallbacks(waitingDots)
    }
    fun closeImagePreviews() {
        dismissMessageCopy()
        stopWaitingDots()
        imagePreviews?.close()
        imagePreviews = null
        renderedContent = null
    }
    private fun updatePromptTemplatesVisibility() {
        promptTemplateHost?.visibility = if (!busy && !imeVisible) View.VISIBLE else View.GONE
    }
    private fun showAttachmentMenu(anchor: View) {
        if (!anchor.isEnabled || !anchor.isAttachedToWindow) return
        dismissOptions()
        val list = style.column("ai/chat/attachment-menu").apply {
            setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
            background = style.shape(style.surface, outline = true, radius = 16)
        }
        fun choice(label: Int, action: () -> Unit) {
            list.addView(style.button(Button(context)).apply {
                text = context.getString(label)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
                setOnClickListener {
                    dismissOptions()
                    if (anchor.isEnabled) action()
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        choice(R.string.ai_attachment_camera) { onChooseAttachment?.invoke(AiAttachmentChoice.CAMERA) ?: onAttachment?.invoke() }
        choice(R.string.ai_attachment_image) { onChooseAttachment?.invoke(AiAttachmentChoice.IMAGE) ?: onAttachment?.invoke() }
        choice(R.string.ai_attachment_document) { onChooseAttachment?.invoke(AiAttachmentChoice.DOCUMENT) ?: onAttachment?.invoke() }
        val width = minOf(
            style.dp(208),
            (root.width - appliedSafeInsets.left - appliedSafeInsets.right - style.dp(24)).coerceAtLeast(style.dp(48)),
        )
        list.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        PopupWindow(list, width, -2, true).apply {
            isOutsideTouchable = true
            isClippingEnabled = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
            elevation = style.dp(8).toFloat()
            setBackgroundDrawable(style.shape(Color.TRANSPARENT))
            trackOptions(this)
            // Anchor above +, including while the IME is present; never a screen-centred dialog.
            showAsDropDown(anchor, 0, -anchor.height - list.measuredHeight - style.dp(4), Gravity.START)
        }
    }
    private fun showOptions(anchor: View) {
        dismissOptions()
        val list = style.column("ai/chat/options").apply {
            setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
            background = style.shape(style.surface, outline = true, radius = 16)
        }
        fun option(label: Int, enabled: Boolean = true, textOverride: String? = null, action: () -> Unit) {
            list.addView(style.button(Button(context), outline = false).apply {
                text = textOverride ?: context.getString(label)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
                isEnabled = enabled
                setOnClickListener { dismissOptions(); action() }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        option(R.string.ai_new) { onNewChat() }
        onModel?.let { action -> option(R.string.ai_model_title, textOverride = context.getString(R.string.ai_model_title, AiModelPolicy.known(currentModelId).label)) { action() } }
        onReasoning?.let { action -> option(R.string.ai_reasoning_title, !busy, context.getString(R.string.ai_reasoning_current, context.getString(AiReasoningPreference.read(context).label))) { action() } }
        onUsage?.let { show -> option(R.string.ai_usage_title) { show() } }
        option(R.string.ai_key_title, keyEnabled) { onKey() }
        val available = (anchor.parent as View).width - style.dp(24)
        PopupWindow(list, minOf(style.dp(208), available.coerceAtLeast(style.dp(48))), -2, true).apply {
            isOutsideTouchable = true
            elevation = style.dp(8).toFloat()
            setBackgroundDrawable(style.shape(Color.TRANSPARENT))
            trackOptions(this)
            showAsDropDown(anchor, 0, style.dp(4), Gravity.END)
        }
    }
    private class MessageLinkMovement : LinkMovementMethod() {
        private var suppressRelease = false
        fun suppressRelease(widget: TextView) {
            suppressRelease = true
            (widget.text as? Spannable)?.let(Selection::removeSelection)
        }
        override fun onTouchEvent(widget: TextView, buffer: Spannable, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> suppressRelease = false
                MotionEvent.ACTION_CANCEL -> {
                    suppressRelease = false
                    Selection.removeSelection(buffer)
                }
                MotionEvent.ACTION_UP -> if (suppressRelease) {
                    suppressRelease = false
                    return true // Neither a drag nor a long press is a link tap.
                }
            }
            return super.onTouchEvent(widget, buffer, event)
        }
    }
    private fun bindMessageCopy(view: View, body: () -> String) {
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop
        var touchLocation: Pair<Float, Float>? = null
        var dragged = false
        fun suppressLinkRelease() {
            if (view is TextView) (view.movementMethod as? MessageLinkMovement)?.suppressRelease(view)
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchLocation = event.rawX to event.rawY
                    dragged = false
                }
                MotionEvent.ACTION_MOVE -> if (!dragged) touchLocation?.let { (x, y) ->
                    val dx = event.rawX - x
                    val dy = event.rawY - y
                    if (dx * dx + dy * dy > slop * slop) {
                        // A move can stay inside the message without the ScrollView intercepting it.
                        dragged = true
                        view.cancelLongPress()
                        suppressLinkRelease()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touchLocation = null
                    dragged = false
                }
            }
            false // Leave timing, event dispatch and scrolling to Android.
        }
        view.setOnLongClickListener {
            if (dragged || body().isBlank() || !showMessageCopy(view, touchLocation, body)) return@setOnLongClickListener false
            suppressLinkRelease()
            true
        }
    }
    private fun showMessageCopy(anchor: View, touchLocation: Pair<Float, Float>?, body: () -> String): Boolean {
        val visible = Rect()
        if (!anchor.isAttachedToWindow || !anchor.getLocalVisibleRect(visible)) return false
        val (x, y) = touchLocation?.let { it.first.toInt() to it.second.toInt() } ?: IntArray(2).let {
            // Accessibility long click has no pointer; use the visible portion of the message.
            anchor.getLocationOnScreen(it)
            (it[0] + visible.centerX()) to (it[1] + visible.centerY())
        }

        // Keep the whole action inside the usable app window, including with the IME
        // or a long message that extends well outside the transcript viewport.
        val location = IntArray(2).also { root.getLocationOnScreen(it) }
        val window = Rect().also { root.getWindowVisibleDisplayFrame(it) }
        val gap = style.dp(4)
        if (!window.intersect(
                location[0] + appliedSafeInsets.left + gap,
                location[1] + appliedSafeInsets.top + gap,
                location[0] + root.width - appliedSafeInsets.right - gap,
                location[1] + root.height - appliedSafeInsets.bottom - gap,
            ) ||
            window.width() < style.dp(56) || window.height() < style.dp(56)) return false

        val list = style.column("ai/chat/message-copy-menu").apply {
            setPadding(gap, gap, gap, gap)
            background = style.shape(style.surface, outline = true, radius = 16)
        }
        val copy = style.button(Button(context)).apply {
            text = context.getString(R.string.ai_message_copy)
            tag = "ai/chat/message-copy"
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        list.addView(copy, LinearLayout.LayoutParams(-1, -2))
        val width = minOf(style.dp(132), window.width())
        list.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val height = list.measuredHeight
        if (height > window.height()) return false
        val left = (x - width / 2).coerceIn(window.left, window.right - width)
        val above = y - gap - height
        val top = (if (above >= window.top) above else y + gap).coerceIn(window.top, window.bottom - height)
        dismissOptions()
        val popup = PopupWindow(list, width, height, true).apply {
            isOutsideTouchable = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
            elevation = style.dp(8).toFloat()
            setBackgroundDrawable(style.shape(Color.TRANSPARENT))
        }
        copy.setOnClickListener {
            if (options === popup && popup.isShowing && anchor.isAttachedToWindow && anchor.isShown) {
                val text = body()
                dismissOptions()
                copyMessage(text)
            }
        }
        trackOptions(popup, anchor)
        // Anchor to the shell so showing the menu never scrolls the message into view.
        popup.showAsDropDown(root, left - location[0], top - location[1] - root.height, Gravity.LEFT)
        return popup.isShowing
    }
    private fun copyMessage(text: String) {
        if (text.isBlank()) return
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                context.getString(R.string.ai_title), text))
            // Android 13+ supplies its own copy confirmation.
            if (Build.VERSION.SDK_INT < 33) android.widget.Toast.makeText(
                context, R.string.ai_message_copied, android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: RuntimeException) {
            android.widget.Toast.makeText(context, R.string.ai_message_copy_failed,
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    private fun bubble(text: String, user: Boolean, images: List<AiAttachment> = emptyList()) {
        val row = object : LinearLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = View.MeasureSpec.getSize(widthMeasureSpec)
                val content = getChildAt(0) as LinearLayout
                (content.getChildAt(0) as TextView).maxWidth = minOf(style.dp(520), (width * .78f).toInt())
                content.minimumWidth = 0
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            tag = if (user) "ai/chat/user" else "ai/chat/assistant"
            gravity = if (user) Gravity.END else Gravity.START
        }
        val dark = context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val fill = when {
            user && style.studio && dark -> 0xFF262830.toInt()
            user -> style.primary
            else -> style.surface
        }
        val userTextColor = if (style.studio && !dark) style.onPrimary else Color.WHITE
        val message = style.text(text, TaskProductVisualStyle.body).apply {
            setTextColor(if (user) userTextColor else style.ink)
            visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            if (!user) {
                val document = AiMarkdown.parse(text)
                setText(AiMarkdownSpans.style(document, style.accent, style.selected, onOpenLink))
                if (onOpenLink != null && document.marks.any { it.kind == AiMarkdown.Kind.LINK })
                    movementMethod = MessageLinkMovement()
            }
            contentDescription = context.getString(if (user) R.string.ai_user else R.string.ai_assistant) + ": " + this.text
            setHorizontallyScrolling(false)
            bindMessageCopy(this) { this.text.toString() }
        }
        val content = object : LinearLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = View.MeasureSpec.getSize(widthMeasureSpec)
                val limit = minOf(style.dp(520), (available * .78f).toInt()).coerceAtLeast(1)
                super.onMeasure(View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST), heightMeasureSpec)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(fill, outline = style.studio && (!user || dark), radius = 18)
            keepOwnBackdropTreatment()
            setPadding(assistantTextInset, style.dp(9), assistantTextInset, style.dp(9))
        }
        // Padding belongs to this message, not the surrounding transcript or cards.
        if (text.isNotBlank() && images.isEmpty()) bindMessageCopy(content) { message.text.toString() }
        content.addView(message, LinearLayout.LayoutParams(-2, -2))
        if (images.isNotEmpty()) {
            val strip = style.row("ai/chat/message-images")
            images.forEach { item -> strip.addView(imagePreview(item, false), LinearLayout.LayoutParams(style.dp(240), style.dp(180)).apply {
                if (strip.childCount > 0) marginStart = style.dp(8)
            }) }
            content.addView(object : HorizontalScrollView(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val available = View.MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
                    // A single image fits even a narrow bubble; only multiple images scroll.
                    for (index in 0 until strip.childCount)
                        strip.getChildAt(index).layoutParams.width = minOf(style.dp(240), available)
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }.apply {
                isHorizontalScrollBarEnabled = false
                addView(strip, FrameLayout.LayoutParams(-2, -2))
            }, LinearLayout.LayoutParams(-2, style.dp(180)).apply { if (text.isNotBlank()) topMargin = style.dp(8) })
        }
        row.addView(content, LinearLayout.LayoutParams(-2, -2))
        style.add(transcript, row, 10)
    }
    private var responseProgress = false
    private var streamExpanded = false
    private var streamSnapshot = AiStreamPreview.Snapshot()
    private var completedAnswerPosition = -1
    private val streamHost by lazy {
        style.column("ai/chat/stream-preview").apply {
            setPadding(assistantTextInset, 0, assistantTextInset, 0)
            pageBackgrounds?.let { store ->
                root.observeActiveWallpaper(store, ::setThinkingWallpaperActive)
            }
        }
    }

    fun setThinkingWallpaperActive(photo: Boolean) {
        if (headerWallpaperActive != photo) {
            headerWallpaperActive = photo
            headerOverlay.background?.invalidateSelf()
        }
        // Use stronger ink over photos instead of adding a panel behind thinking text.
        val ink = if (photo) style.ink else style.muted
        thinkingToggle.setTextColor(ink)
        thinkingBody.setTextColor(ink)
    }

    private val thinkingBody by lazy {
        style.text("", TaskProductVisualStyle.auxiliary, "ai/chat/thinking-text", true).apply {
            // Untrusted provider text: no Markdown, URL spans, movement method or actions.
            setTextIsSelectable(true)
            maxWidth = style.dp(520)
            setPaddingRelative(style.dp(10), style.dp(2), 0, style.dp(2))
        }
    }
    private val thinkingDetails by lazy {
        style.row().apply {
            keepOwnBackdropTreatment()
            addView(View(context).apply {
                tag = "ai/chat/thinking-rule"
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setBackgroundColor(wallpaperTint(style.muted, 128))
            }, LinearLayout.LayoutParams(style.dp(1).coerceAtLeast(1), -1))
            addView(thinkingBody, LinearLayout.LayoutParams(-2, -2))
        }
    }
    private val thinkingToggle by lazy {
        style.text("", TaskProductVisualStyle.auxiliary, "ai/chat/thinking-toggle", true).apply {
            // TextView's single-line mode replaces minHeight with a line count.
            minimumHeight = style.dp(48)
            minimumWidth = style.dp(48)
            keepOwnBackdropTreatment()
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnFocusChangeListener { _, focused ->
                paint.isUnderlineText = focused
                invalidate()
            }
            setOnClickListener {
                if (streamSnapshot.hasVisibleReasoning) {
                    streamExpanded = !streamExpanded
                    updateStreamPreview(streamSnapshot)
                }
            }
        }
    }
    private val partialAnswer by lazy {
        style.text("", TaskProductVisualStyle.body, "ai/chat/partial-answer").apply {
            // Copy only the current answer, never the appended status labels.
            bindMessageCopy(this) { streamSnapshot.content }
        }
    }
    fun resetStreamPreview() {
        responseProgress = false
        streamExpanded = false
        updateStreamPreview(AiStreamPreview.Snapshot())
    }
    fun updateStreamPreview(snapshot: AiStreamPreview.Snapshot) {
        streamSnapshot = snapshot
        if (thinkingToggle.parent == null) {
            streamHost.addView(thinkingToggle, LinearLayout.LayoutParams(-2, -2))
            streamHost.addView(thinkingDetails, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(8) })
            style.add(streamHost, partialAnswer)
        }
        val thinkingLabel = snapshot.progressLabel(responseProgress)
        bindThinkingRow(thinkingLabel, snapshot.hasVisibleReasoning, snapshot.phase == AiStreamPreview.Phase.WAITING)
        val thinkingText = snapshot.reasoning.takeIf { snapshot.hasVisibleReasoning && streamExpanded }.orEmpty()
        if (thinkingBody.text.toString() != thinkingText) thinkingBody.text = thinkingText
        thinkingDetails.visibility = if (thinkingText.isNotEmpty()) View.VISIBLE else View.GONE
        val interrupted = snapshot.phase == AiStreamPreview.Phase.INTERRUPTED
        val showContent = (busy || interrupted) && snapshot.content.isNotBlank()
        val answerText = if (showContent) snapshot.content +
            (if (snapshot.contentTruncated) "\n\n" + context.getString(R.string.ai_stream_preview_truncated) else "") +
            (if (interrupted) "\n\n" + context.getString(R.string.ai_stream_incomplete) else "") else ""
        if (partialAnswer.text.toString() != answerText) partialAnswer.text = answerText
        partialAnswer.visibility = if (showContent) View.VISIBLE else View.GONE
        if (!showContent && messageCopyAnchor === partialAnswer) dismissMessageCopy()
        streamHost.visibility = if (thinkingLabel != null || showContent) View.VISIBLE else View.GONE
        if (snapshot.phase == AiStreamPreview.Phase.COMPLETE && thinkingLabel != null &&
            completedAnswerPosition >= 0 && transcript.indexOfChild(streamHost) > completedAnswerPosition) {
            val layout = streamHost.layoutParams
            transcript.removeView(streamHost)
            transcript.addView(streamHost, completedAnswerPosition, layout)
        }
    }
    private fun bindThinkingRow(label: Int?, hasThinking: Boolean, waiting: Boolean) {
        val title = label?.let(context::getString).orEmpty()
        val animate = label != null && waiting && !hasThinking
        thinkingToggle.visibility = if (label == null) View.GONE else View.VISIBLE
        thinkingToggle.isClickable = hasThinking
        thinkingToggle.isFocusable = hasThinking
        // Decorative dots must not be read as changing progress or cancel a focused disclosure.
        thinkingToggle.accessibilityLiveRegion = if (animate) View.ACCESSIBILITY_LIVE_REGION_NONE else View.ACCESSIBILITY_LIVE_REGION_POLITE
        val action = if (hasThinking) context.getString(if (streamExpanded)
            R.string.ai_stream_thinking_hide else R.string.ai_stream_thinking_show) else null
        val description = if (action == null) title else "$title · $action"
        if (thinkingToggle.contentDescription?.toString() != description) thinkingToggle.contentDescription = description
        if (animate) {
            if (waitingStatus == title) return
            stopWaitingDots()
            waitingStatus = title
            waitingDotsFrame = 0
            thinkingToggle.text = AiWaitingDots.frame(title, 0)
            thinkingToggle.postDelayed(waitingDots, 500L)
        } else {
            stopWaitingDots()
            val text = if (hasThinking) "$title  ${if (streamExpanded) "▾" else "▸"}" else title
            if (thinkingToggle.text.toString() != text) {
                thinkingToggle.text = if (hasThinking) SpannableString(text).apply {
                    setSpan(RelativeSizeSpan(.7f), length - 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else text
            }
        }
    }
    private fun imagePreview(item: AiAttachment, draft: Boolean): FrameLayout {
        val frame = FrameLayout(context).apply {
            tag = if (draft) "ai/chat/draft-image" else "ai/chat/message-image"
            background = style.shape(style.surface, outline = true, radius = 12)
            clipToOutline = true
        }
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = context.getString(R.string.ai_image_preview_description)
        }
        val placeholder = style.text(context.getString(R.string.ai_image_preview_loading), TaskProductVisualStyle.auxiliary, secondary = true).apply {
            gravity = Gravity.CENTER
            setPadding(style.dp(4), 0, style.dp(4), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        frame.addView(image, FrameLayout.LayoutParams(-1, -1))
        frame.addView(placeholder, FrameLayout.LayoutParams(-1, -1))
        if (imagePreviews == null) placeholder.setText(R.string.ai_image_preview_unavailable)
        imagePreviews?.bind(item, image, placeholder)
        return frame
    }
    private fun renderDraftImages(items: List<AiAttachment>, enabled: Boolean) {
        draftImages.removeAllViews()
        items.filter { it.kind == AiAttachmentKind.IMAGE }.forEach { item ->
            val tile = style.row("ai/chat/draft-image-tile")
            tile.addView(imagePreview(item, true), LinearLayout.LayoutParams(style.dp(72), style.dp(72)))
            tile.addView(style.button(Button(context), outline = false).apply {
                text = "×"
                contentDescription = context.getString(R.string.ai_attachment_remove, item.name)
                isEnabled = enabled && onRemoveAttachment != null
                setPadding(0, 0, 0, 0)
                setOnClickListener { onRemoveAttachment?.invoke(item) }
            }, LinearLayout.LayoutParams(style.dp(48), style.dp(72)))
            draftImages.addView(tile, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
        }
        draftImageScroll.visibility = if (draftImages.childCount == 0) View.GONE else View.VISIBLE
    }
    private data class CardActions(val open: Boolean, val review: Boolean, val library: Boolean)
    private data class ActionCardUiState(val reviewable: Boolean, val committed: Boolean, val undone: Boolean, val canUndo: Boolean)
    private data class ContentRender(
        val lines: List<AiChatLine>,
        val busy: Boolean,
        val pendingDraft: String?,
        val pendingAttachments: List<AiAttachment>,
        val attachments: List<AiAttachment>,
        val draftImagesEnabled: Boolean,
        val ownerEpoch: String?,
        val previewSession: String?,
        val cardActions: List<CardActions>,
        val actionCardStates: List<ActionCardUiState>,
        val unfinished: AiUnfinishedTurn?,
    )

    private var renderedContent: ContentRender? = null

    private fun renderContent(state: ContentRender) {
        val (lines, busy, draft, pendingAttachments, attachments, draftImagesEnabled, ownerEpoch, previewSession) = state
        val cardActions = state.cardActions.iterator()
        val actionStates = state.actionCardStates.iterator()
        // Synthetic offline shells pass no owner, so they never open storage or create a loader.
        if (ownerEpoch != null && imagePreviews == null) imagePreviews = AiImagePreviews(context, root)
        val unfinished = state.unfinished
        imagePreviews?.begin(ownerEpoch, previewSession, lines.flatMap { it.attachments } + attachments + unfinished?.attachments.orEmpty())
        transcript.removeAllViews()
        completedAnswerPosition = -1
        if (lines.isEmpty() && !busy && unfinished == null) style.add(transcript, style.text(context.getString(R.string.ai_empty), TaskProductVisualStyle.body, secondary = true).apply {
            tag = "ai/chat/welcome"
            protectRoundedBackdropContent(style.surface, style.dp(16))
            gravity = Gravity.CENTER; setPadding(style.dp(12), style.dp(32), style.dp(12), style.dp(16))
        })
        lines.forEachIndexed { index, line ->
            if (!busy && !line.user && index == lines.lastIndex) completedAnswerPosition = transcript.childCount
            bubble(AiImagePreviewPolicy.visibleText(line.text, line.attachments), line.user,
                line.attachments.filter { it.kind == AiAttachmentKind.IMAGE })
            if (!line.user) line.curveCards.forEach { card ->
                val actions = cardActions.next()
                val cardView = AiCurveCardView(context, card, style,
                    context.resources.configuration.locales[0].language != "zh",
                    onOpen = onOpenCurve?.let { callback -> { callback(card) } },
                    onReview = if (actions.review) onReviewCurve?.let { callback -> { callback(card) } } else null,
                    referenceAvailable = actions.open,
                    onViewCurve = onViewCurve?.let { callback -> { callback(card) } },
                    libraryReferenceAvailable = actions.library)
                val cardHost = object : FrameLayout(context) {
                    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                        val available = View.MeasureSpec.getSize(widthMeasureSpec)
                        getChildAt(0).layoutParams.width = if (card.kind == AiCurveCard.Kind.RECOMMENDATION)
                            AiCurveCardLayoutPolicy.recommendationWidth(available, style.dp(400))
                        else AiCurveCardLayoutPolicy.cardWidth(available, style.dp(520))
                        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    }
                }
                cardHost.addView(cardView, FrameLayout.LayoutParams(-2, -2, Gravity.START))
                style.add(transcript, cardHost, 8)
            }
            if (!line.user) line.actionCards.forEach { card ->
                val actionState = actionStates.next()
                val cardView = AiActionCardView(
                    context = context,
                    card = card,
                    style = style,
                    english = context.resources.configuration.locales[0].language != "zh",
                    resolveCurveName = resolveActionCurveName,
                    onReview = if (actionState.reviewable && !actionState.committed && !actionState.undone) {
                        onReviewAction?.let { callback -> { picked -> callback(card, picked) } }
                    } else null,
                    onUndo = if (actionState.committed && !actionState.undone && actionState.canUndo) {
                        onUndoAction?.let { callback -> { callback(card) } }
                    } else null,
                    committed = actionState.committed,
                    undone = actionState.undone,
                    canUndo = actionState.canUndo,
                )
                val cardHost = object : FrameLayout(context) {
                    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                        val available = View.MeasureSpec.getSize(widthMeasureSpec)
                        getChildAt(0).layoutParams.width = AiCurveCardLayoutPolicy.cardWidth(available, style.dp(520))
                        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    }
                }
                cardHost.addView(cardView, FrameLayout.LayoutParams(-2, -2, Gravity.START))
                style.add(transcript, cardHost, 8)
            }
        }
        if (busy) bubble(AiImagePreviewPolicy.visibleText(requireNotNull(draft), pendingAttachments), true,
            pendingAttachments.filter { it.kind == AiAttachmentKind.IMAGE })
        if (unfinished != null) bubble(AiImagePreviewPolicy.visibleText(unfinished.question, unfinished.attachments), true,
            unfinished.attachments.filter { it.kind == AiAttachmentKind.IMAGE })
        style.add(transcript, streamHost, 8)
        style.add(transcript, status, 12)
        renderDraftImages(if (busy) emptyList() else attachments, draftImagesEnabled)
    }

    private var currentDraftCapacity = AiChatPolicy.INPUT_CHARS
    fun setDraftCapacity(capacity: Int) {
        if (capacity == currentDraftCapacity) return
        currentDraftCapacity = capacity
        input.filters = arrayOf(InputFilter.LengthFilter(capacity))
    }

    fun render(lines: List<AiChatLine>, draft: String, busy: Boolean, statusText: String, attachments: List<AiAttachment> = emptyList(), attachmentBusy: Boolean = false, modelId: String = AiModelPolicy.FLASH, ownerEpoch: String? = null, previewSession: String? = null, allowDraftWhileBusy: Boolean = false, draftCapacity: Int = AiChatPolicy.INPUT_CHARS, pendingAttachments: List<AiAttachment> = attachments, showResponseProgress: Boolean = false, unfinished: AiUnfinishedTurn? = null, otherDraftAvailable: Boolean = false) {
        currentModelId = AiModelPolicy.known(modelId).id
        this.busy = busy
        responseProgress = busy && showResponseProgress
        val cardActions = lines.filterNot { it.user }.flatMap { line ->
            line.curveCards.map { CardActions(curveAvailable(it), !busy && curveReviewable(it), curveLibraryAvailable(it)) }
        }
        val actionStates = lines.filterNot { it.user }.flatMap { line ->
            line.actionCards.map { card ->
                ActionCardUiState(
                    reviewable = !busy && actionReviewable(card),
                    committed = actionCommitted(card),
                    undone = actionUndone(card),
                    canUndo = !busy && actionCanUndo(card),
                )
            }
        }
        // A status refresh must not detach the view that owns an in-flight long press.
        // Snapshot the mutable host lists; actual content, ownership or card action changes still rebuild.
        val content = ContentRender(lines.toList(), busy, draft.takeIf { busy }, pendingAttachments.takeIf { busy }.orEmpty().toList(), attachments.toList(),
            !busy && !attachmentBusy, ownerEpoch, previewSession, cardActions, actionStates, unfinished)
        if (content != renderedContent) {
            dismissMessageCopy()
            renderContent(content)
            renderedContent = content
        }
        val files = attachments.filter { it.kind != AiAttachmentKind.IMAGE }
        draftFiles.removeAllViews()
        files.forEach { item ->
            val row = style.row("ai/chat/draft-file")
            row.gravity = Gravity.CENTER_VERTICAL
            row.addView(style.text(item.name, TaskProductVisualStyle.auxiliary), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(style.button(Button(context)).apply {
                text = "×"
                contentDescription = context.getString(R.string.ai_attachment_remove, item.name)
                isEnabled = !busy && !attachmentBusy && onRemoveAttachment != null
                setPadding(0, 0, 0, 0)
                setOnClickListener { onRemoveAttachment?.invoke(item) }
            }, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
            draftFiles.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        draftFiles.visibility = if (files.isEmpty()) View.GONE else View.VISIBLE
        swapDraftButton?.visibility = if (otherDraftAvailable && !busy) View.VISIBLE else View.GONE
        swapDraftButton?.isEnabled = !attachmentBusy
        updatePromptTemplatesVisibility()
        promptTemplateButtons.forEach { it.isEnabled = !busy && !attachmentBusy }
        attachmentButton?.isEnabled = !busy && !attachmentBusy
        if (status.text.toString() != statusText) status.text = statusText
        status.visibility = if (statusText.isBlank()) View.GONE else View.VISIBLE
        updateStreamPreview(streamSnapshot)
        setDraftCapacity(draftCapacity)
        input.isEnabled = (!busy || allowDraftWhileBusy) && !attachmentBusy
        send.isEnabled = !attachmentBusy
        send.contentDescription = context.getString(if (busy) R.string.ai_stop else R.string.ai_send)
        send.invalidate()
    }
}

private class ChatActionIcon(private val stop: Boolean, private val size: Int, iconColor: Int = Color.WHITE) : Drawable() {
    private val arrow = Path().apply {
        moveTo(10f, 17f); lineTo(10f, 3f)
        moveTo(4f, 9f); lineTo(10f, 3f); lineTo(16f, 9f)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor; style = Paint.Style.STROKE; strokeWidth = 2.2f
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size
    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 20f, bounds.height() / 20f)
        if (stop) {
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(5f, 5f, 15f, 15f, 2f, 2f, paint)
        } else {
            paint.style = Paint.Style.STROKE
            canvas.drawPath(arrow, paint)
        }
        canvas.restore()
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

private class ChatPlusIcon(color: Int, private val size: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; strokeWidth = size / 11f; strokeCap = Paint.Cap.ROUND
    }
    override fun draw(canvas: Canvas) {
        val x = bounds.exactCenterX(); val y = bounds.exactCenterY(); val half = size * .36f
        canvas.drawLine(x - half, y, x + half, y, paint)
        canvas.drawLine(x, y - half, x, y + half, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
