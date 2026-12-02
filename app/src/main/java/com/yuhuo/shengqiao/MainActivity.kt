package com.yuhuo.shengqiao

import android.Manifest
import android.app.Activity
import android.app.DatePickerDialog
import java.time.LocalDate
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.*
import com.yuhuo.shengqiao.bridge.BridgeClient
import com.yuhuo.shengqiao.bridge.AdbPairingService
import com.yuhuo.shengqiao.data.*
import com.yuhuo.shengqiao.sync.DashScopeTranscriber
import com.yuhuo.shengqiao.sync.NetworkRetry
import com.yuhuo.shengqiao.sync.Operation
import com.yuhuo.shengqiao.sync.RemoteDelete
import com.yuhuo.shengqiao.sync.RemoteSyncIndex
import com.yuhuo.shengqiao.sync.RemoteTranscriber
import com.yuhuo.shengqiao.sync.SpeakerModelStore
import com.yuhuo.shengqiao.sync.SyncService
import com.yuhuo.shengqiao.sync.TransferGate
import com.yuhuo.shengqiao.sync.WebDav
import com.yuhuo.shengqiao.sync.AutoSync
import com.yuhuo.shengqiao.ui.Appearance
import com.yuhuo.shengqiao.ui.RecordingPlayer
import com.yuhuo.shengqiao.ui.CollapsiblePanel
import com.yuhuo.shengqiao.ui.PanelListView
import com.yuhuo.shengqiao.update.ReleaseClient
import com.yuhuo.shengqiao.update.Release
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MainActivity : Activity() {
    private val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val blue get() = if (dark) Color.rgb(110, 170, 255) else Color.rgb(18, 105, 235)
    private val ink get() = if (dark) Color.rgb(231, 235, 243) else Color.rgb(28, 38, 53)
    private val muted get() = if (dark) Color.rgb(158, 169, 187) else Color.rgb(111, 124, 142)
    private val background get() = if (dark) Color.rgb(18, 21, 28) else Color.rgb(245, 247, 251)
    private val surface get() = if (dark) Color.rgb(29, 34, 44) else Color.WHITE
    private val softBlue get() = if (dark) Color.rgb(35, 49, 70) else Color.rgb(232, 240, 255)
    private val primaryFill get() = if (dark) Color.rgb(30, 91, 182) else blue
    private val danger get() = if (dark) Color.rgb(255, 142, 138) else Color.rgb(194, 63, 61)
    private val successColor get() = if (dark) Color.rgb(102, 216, 174) else Color.rgb(20, 130, 101)
    private val border get() = if (dark) Color.rgb(48, 56, 70) else Color.rgb(226, 232, 240)
    private val dividerColor get() = if (dark) Color.rgb(42, 49, 62) else Color.rgb(236, 240, 246)
    private val fieldFill get() = if (dark) Color.rgb(22, 26, 35) else Color.rgb(243, 246, 250)
    private val softDanger get() = if (dark) Color.rgb(66, 36, 40) else Color.rgb(253, 236, 236)
    private val softSuccess get() = if (dark) Color.rgb(23, 56, 47) else Color.rgb(230, 246, 240)
    private lateinit var store: Store
    private lateinit var settings: Settings
    private lateinit var shell: LinearLayout
    private lateinit var status: TextView
    private lateinit var summary: TextView
    private lateinit var coverage: TextView
    private lateinit var note: TextView
    private lateinit var scan: ActionButton
    private lateinit var sync: ActionButton
    private lateinit var authorize: ActionButton
    private lateinit var cleanupUnavailable: ActionButton
    private lateinit var list: ListView
    private lateinit var chips: LinearLayout
    private val worker = Executors.newSingleThreadExecutor()
    private val uiWorker = Executors.newFixedThreadPool(2)
    private val updateWorker = Executors.newSingleThreadExecutor()
    private var updateBusy = false
    private val updateGeneration = AtomicLong()
    @Volatile private var activeUpdateClient: ReleaseClient? = null
    private var activeUpdateRelease: Release? = null
    private var activeUpdateStatus: TextView? = null
    private var activeUpdateProxy: Boolean? = null
    private var pendingUpdateInstall = false
    private var homeRoot: LinearLayout? = null
    private var displayStates = emptyMap<String, String>()
    private var refreshInFlight = false
    private var refreshPending = false
    private var pendingConfigReload = false
    private var configEpoch = 0
    private var listDirty = true
    private var page = "home"
    private var filter = "全部"
    private var search = ""
    private var records = emptyList<Recording>()
    private var visible = emptyList<Recording>()
    private var marks = emptyMap<String, SyncMark>()
    private var transcriptLengths = emptyMap<String, Int>()
    private var summaryIds = emptySet<String>()
    private var transcriptSources = emptyMap<String, String>()
    private var lastSyncOverrideId = ""
    private var cacheScan: String? = null
    private var shownCompletion = ""
    private var config = DavConfig()
    private var transcriptionConfig = TranscriptionConfig()
    private var activeTest: WebDav? = null
    @Volatile private var activeTranscribeTestAbort: (() -> Unit)? = null
    @Volatile private var activeModelStore: SpeakerModelStore? = null
    private var deleteInFlight = false
    @Volatile private var activeDeleteAbort: (() -> Unit)? = null
    private var audioPlayer: RecordingPlayer? = null
    private var appearancePopup: PopupWindow? = null
    private var dropdownPopup: PopupWindow? = null
    private var restoredPosition: Pair<Int, Int>? = null
    private var homePanel: CollapsiblePanel? = null
    private var restoreCollapsed = false
    private var pendingAction: Pair<String, String?>? = null
    private var detailId: String? = null
    private var detailState: TextView? = null
    private var detailError: TextView? = null
    private var detailSync: TextView? = null
    private var detailTranscribe: TextView? = null
    private var detailTranscribeStatus: TextView? = null
    private var detailTranscriptHash = ""
    private var detailTranscriptSource = ""
    private var transcribeInterruptedNotice = false
    private var detailReadPending = false
    private var detailRefreshPending = false
    private data class RetainedList(val config: DavConfig, val transcriptionConfig: TranscriptionConfig,
        val records: List<Recording>, val marks: Map<String, SyncMark>,
        val states: Map<String, String>, val lengths: Map<String, Int>, val summaries: Set<String>,
        val sources: Map<String, String>, val stamp: String?)
    override fun onRetainNonConfigurationInstance(): Any =
        RetainedList(config, transcriptionConfig, records, marks, displayStates, transcriptLengths, summaryIds, transcriptSources, cacheScan)
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (page) {
                "home" -> refresh()
                "detail" -> refreshDetail()
                "settings-access" -> accessSettingsPage()
            }
            if (pendingAction != null && BridgeClient.ready()) resumePending()
        }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        search = state?.getString("search").orEmpty()
        filter = state?.getString("filter") ?: "全部"
        pendingUpdateInstall = state?.getBoolean("pendingUpdateInstall") ?: false
        restoreCollapsed = state?.getBoolean("homeCollapsed") ?: false
        if (state != null) restoredPosition = state.getInt("listPosition") to state.getInt("listOffset")
        store = Store(this); settings = Settings(this)
        shownCompletion = settings.getInfo("lastCompletion")
        val retained = lastNonConfigurationInstance as? RetainedList
        if (retained != null) {
            config = retained.config; transcriptionConfig = retained.transcriptionConfig
            records = retained.records; marks = retained.marks
            displayStates = retained.states; transcriptLengths = retained.lengths
            summaryIds = retained.summaries; transcriptSources = retained.sources; cacheScan = retained.stamp
        } else {
            config = runCatching { settings.load() }.getOrElse {
                toast("已保存的凭据无法解密，请重新配置 WebDAV"); DavConfig()
            }
            transcriptionConfig = runCatching { settings.loadTranscription() }.getOrElse {
                TranscriptionConfig()
            }
        }
        if (!Operation.transcribe.busy && settings.getInfo("transcribeInProgress") == "true") {
            transcribeInterruptedNotice = true
            settings.info("transcribeInProgress", "false")
        }
        registerReceiver(receiver, IntentFilter("com.yuhuo.shengqiao.CHANGED"), RECEIVER_NOT_EXPORTED)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
            navigateBack()
        }
        home()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("search", search); outState.putString("filter", filter)
        outState.putBoolean("pendingUpdateInstall", pendingUpdateInstall)
        outState.putBoolean("homeCollapsed", homePanel?.canExpand == true)
        if (::list.isInitialized) {
            outState.putInt("listPosition", list.firstVisiblePosition)
            outState.putInt("listOffset", list.getChildAt(0)?.top ?: 0)
        }
    }
    override fun onStop() { audioPlayer?.pause(); super.onStop() }

    override fun onResume() {
        super.onResume()
        if (::settings.isInitialized) { if (page == "home") refresh(reloadConfig = true); resumePending() }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun text(value: String, size: Float = 14f, color: Int = ink, bold: Boolean = false) = TextView(this).apply {
        this.text = value; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setLineSpacing(dp(3).toFloat(), 1f)
    }
    private fun rounded(color: Int, radius: Int = 14, border: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat(); border?.let { setStroke(dp(1), it) }
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun LinearLayout.add(view: View, width: Int = ViewGroup.LayoutParams.MATCH_PARENT,
                                 height: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f, top: Int = 0) {
        addView(view, LinearLayout.LayoutParams(width, height, weight).apply { topMargin = dp(top) })
    }
    private inner class ActionButton(context: Context) : Button(context) {
        private var leadingIcon: android.graphics.drawable.Drawable? = null
        private var iconSizePx = dp(15)
        private val iconGapPx = dp(6)
        private var appliedKey = ""

        init {
            isAllCaps = false
            textSize = 14f
            gravity = Gravity.CENTER
            includeFontPadding = false
            minimumWidth = 0; minWidth = 0
            minimumHeight = 0; minHeight = dp(40)
            stateListAnimator = null
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(12), 0, dp(12), 0)
        }

        fun style(
            label: String,
            iconRes: Int?,
            textColor: Int,
            fill: android.graphics.drawable.Drawable,
            radiusDp: Int = 13,
            iconSizeDp: Int = 15,
            rippleLight: Boolean = false
        ) {
            val key = "$label|$iconRes|$textColor|$radiusDp|$iconSizeDp|$rippleLight|$dark"
            if (key == appliedKey) return
            appliedKey = key
            updateText(label)
            setTextColor(textColor)
            iconSizePx = dp(iconSizeDp)
            leadingIcon = iconRes?.let {
                getDrawable(it)?.mutate()?.apply {
                    setTint(textColor)
                    setBounds(0, 0, iconSizePx, iconSizePx)
                }
            }
            val rippleColor = android.content.res.ColorStateList.valueOf(
                if (rippleLight) Color.argb(46, 255, 255, 255)
                else if (dark) Color.argb(38, 255, 255, 255)
                else Color.argb(24, 18, 105, 235)
            )
            background = android.graphics.drawable.RippleDrawable(rippleColor, fill, rounded(Color.WHITE, radiusDp))
            invalidate()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val icon = leadingIcon
            if (icon == null) {
                super.onDraw(canvas)
                return
            }
            val textWidth = paint.measureText(text.toString())
            val totalWidth = iconSizePx + iconGapPx + textWidth
            val startX = ((width - totalWidth) / 2f).coerceAtLeast(paddingLeft.toFloat())
            val iconTop = (height - iconSizePx) / 2f
            canvas.save()
            canvas.translate(startX, iconTop)
            icon.draw(canvas)
            canvas.restore()
            canvas.save()
            canvas.translate((iconSizePx + iconGapPx) / 2f, 0f)
            super.onDraw(canvas)
            canvas.restore()
        }
    }

    private fun primaryGradient(radiusDp: Int = 13) = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        if (dark) intArrayOf(Color.rgb(42, 108, 212), Color.rgb(27, 83, 173))
        else intArrayOf(Color.rgb(37, 122, 248), Color.rgb(16, 98, 224))
    ).apply { cornerRadius = dp(radiusDp).toFloat() }

    private fun styleHomePrimary(btn: ActionButton, label: String, iconRes: Int) =
        btn.style(label, iconRes, Color.WHITE, primaryGradient(13), radiusDp = 13, rippleLight = true)

    private fun styleHomeSecondary(btn: ActionButton, label: String, iconRes: Int) =
        btn.style(label, iconRes, blue, rounded(softBlue, 13, if (dark) Color.rgb(52, 74, 108) else Color.rgb(206, 222, 252)), radiusDp = 13)

    private fun styleHomeDanger(btn: ActionButton, label: String, iconRes: Int) =
        btn.style(label, iconRes, danger, rounded(softDanger, 13, if (dark) Color.rgb(108, 56, 62) else Color.rgb(245, 206, 206)), radiusDp = 13)

    private fun button(label: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 14f; minHeight = dp(44); minimumWidth = 0
        stateListAnimator = null
        setPadding(dp(12), 0, dp(12), 0)
        setTextColor(if (primary) Color.WHITE else blue)
        background = rounded(if (primary) primaryFill else softBlue, 12)
        setOnClickListener { action() }
    }
    private fun tintedIcon(res: Int, color: Int, sizeDp: Int): android.graphics.drawable.Drawable? =
        getDrawable(res)?.mutate()?.apply {
            setTint(color)
            val px = dp(sizeDp)
            setBounds(0, 0, px, px)
        }
    private fun stylePill(
        view: TextView,
        label: String,
        iconRes: Int?,
        textColor: Int,
        fillColor: Int,
        strokeColor: Int? = null,
        radiusDp: Int = 16,
        iconSizeDp: Int = 14
    ) {
        view.updateText(label)
        view.setTextColor(textColor)
        val drawable = iconRes?.let { tintedIcon(it, textColor, iconSizeDp) }
        view.setCompoundDrawablesRelative(drawable, null, null, null)
        view.compoundDrawablePadding = if (drawable != null) dp(5) else 0
        val rippleColor = android.content.res.ColorStateList.valueOf(
            if (dark) Color.argb(38, 255, 255, 255) else Color.argb(24, 18, 105, 235)
        )
        view.background = android.graphics.drawable.RippleDrawable(
            rippleColor, rounded(fillColor, radiusDp, strokeColor), rounded(Color.WHITE, radiusDp)
        )
    }
    private fun pill(
        label: String,
        iconRes: Int?,
        textColor: Int,
        fillColor: Int,
        strokeColor: Int? = null,
        radiusDp: Int = 16,
        horizontalPadDp: Int = 11,
        action: () -> Unit
    ) = TextView(this).apply {
        textSize = 12f
        gravity = Gravity.CENTER
        includeFontPadding = false
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setSingleLine(true)
        setPadding(dp(horizontalPadDp), 0, dp(horizontalPadDp), 0)
        isClickable = true; isFocusable = true
        stylePill(this, label, iconRes, textColor, fillColor, strokeColor, radiusDp)
        setOnClickListener { action() }
    }
    private fun hairline(horizontalInsetDp: Int = 16) = View(this).apply {
        setBackgroundColor(dividerColor)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            marginStart = dp(horizontalInsetDp); marginEnd = dp(horizontalInsetDp)
        }
    }
    private data class DropdownOption<T>(val value: T, val title: String, val subtitle: String = "", val tag: String = "")
    private fun <T> showDropdownMenu(
        anchor: View,
        options: List<DropdownOption<T>>,
        selected: T,
        onSelect: (T) -> Unit
    ) {
        dropdownPopup?.dismiss()
        val menu = column().apply { setPadding(dp(6), dp(6), dp(6), dp(6)) }
        val width = anchor.width.coerceAtLeast(dp(240))
        val popup = PopupWindow(menu, width, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(rounded(surface, 16, border))
            elevation = dp(12).toFloat()
            isOutsideTouchable = true
        }
        options.forEachIndexed { idx, opt ->
            val chosen = opt.value == selected
            val item = row().apply {
                if (opt.tag.isNotEmpty()) tag = opt.tag
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(Color.argb(25, 110, 170, 255)),
                    rounded(if (chosen) softBlue else Color.TRANSPARENT, 10),
                    rounded(Color.WHITE, 10)
                )
                isClickable = true; isFocusable = true
                setOnClickListener {
                    popup.dismiss()
                    onSelect(opt.value)
                }
            }
            val labels = column()
            labels.add(text(opt.title, 14f, if (chosen) blue else ink, bold = chosen).apply { includeFontPadding = false })
            if (opt.subtitle.isNotBlank()) {
                labels.add(text(opt.subtitle, 11f, muted).apply { includeFontPadding = false }, top = 3)
            }
            item.add(labels, 0, weight = 1f)
            item.add(ImageView(this).apply {
                setImageResource(R.drawable.ic_check)
                imageTintList = android.content.res.ColorStateList.valueOf(blue)
                visibility = if (chosen) View.VISIBLE else View.INVISIBLE
            }, dp(18), dp(18))
            menu.add(item, top = if (idx == 0) 0 else 2)
        }
        dropdownPopup = popup
        popup.setOnDismissListener { if (dropdownPopup === popup) dropdownPopup = null }
        popup.showAsDropDown(anchor, 0, dp(4))
    }
    private fun icon(resource: Int, label: String, action: () -> Unit) = ImageButton(this).apply {
        contentDescription = label; setImageResource(resource)
        imageTintList = android.content.res.ColorStateList.valueOf(ink)
        setPadding(dp(10), dp(10), dp(10), dp(10)); scaleType = ImageView.ScaleType.FIT_CENTER
        val ripple = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
        setBackgroundResource(ripple.resourceId); setOnClickListener { action() }
    }
    private fun appearanceMenu() {
        val anchor = shell.findViewWithTag<View>("appearance") ?: return
        appearancePopup?.dismiss()
        val menu = column().apply { setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val popup = PopupWindow(menu, dp(216), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(rounded(surface, 16, if (dark) Color.rgb(52, 61, 76) else Color.rgb(227, 233, 241)))
            elevation = dp(12).toFloat(); isOutsideTouchable = true
        }
        menu.add(text("外观模式", 12f, muted).apply { setPadding(dp(12), dp(6), 0, dp(8)) })
        val selected = Appearance.selected(this)
        val symbols = intArrayOf(R.drawable.ic_appearance, R.drawable.ic_moon, R.drawable.ic_sun)
        Appearance.labels.forEachIndexed { index, label ->
            val chosen = index == selected
            val color = if (chosen) blue else ink
            val option = row().apply {
                tag = "appearance-option-$index"
                setPadding(dp(12), 0, dp(12), 0)
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(android.graphics.Color.argb(25, 110, 170, 255)),
                    rounded(if (chosen) softBlue else Color.TRANSPARENT, 10), rounded(Color.WHITE, 10))
                isFocusable = true
                contentDescription = label + if (chosen) "，已选中" else ""
                setOnClickListener {
                    popup.dismiss(); Appearance.select(this@MainActivity, index)
                    anchor.contentDescription = "外观模式：$label"
                }
            }
            option.add(ImageView(this).apply { setImageResource(symbols[index]); imageTintList = android.content.res.ColorStateList.valueOf(color) }, dp(22), dp(22))
            option.add(text(label, 14f, color).apply { setPadding(dp(12), 0, 0, 0) }, 0, weight = 1f)
            option.add(ImageView(this).apply {
                setImageResource(R.drawable.ic_check); imageTintList = android.content.res.ColorStateList.valueOf(blue)
                visibility = if (chosen) View.VISIBLE else View.INVISIBLE
            }, dp(20), dp(20))
            menu.add(option, height = dp(46), top = 2)
        }
        appearancePopup = popup
        popup.setOnDismissListener { if (appearancePopup === popup) appearancePopup = null }
        popup.showAsDropDown(anchor, 0, dp(6), Gravity.END)
    }
    private fun panelToggle(panel: CollapsiblePanel) = icon(R.drawable.ic_expand, "收起面板") { panel.toggle() }.apply {
        tag = "panel-toggle"; rotation = if (panel.startCollapsed) 0f else 180f
        contentDescription = if (panel.startCollapsed) "展开面板" else "收起面板"
        panel.onExpansionChanged = { expanded -> rotation = if (expanded) 180f else 0f; contentDescription = if (expanded) "收起面板" else "展开面板" }
    }
    private fun base(title: String, subtitle: String = "", back: Boolean = false,
                     togglePanel: CollapsiblePanel? = null, extraAction: View? = null): LinearLayout {
        dropdownPopup?.dismiss(); dropdownPopup = null
        shell = column().apply { setBackgroundColor(this@MainActivity.background); clipToPadding = !back }
        shell.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left + dp(18), bars.top + dp(if (back) 2 else 10), bars.right + dp(18), bars.bottom + dp(10)); insets
        }
        if (back) {
            val toolbar = FrameLayout(this).apply { tag = "secondary-toolbar" }
            val titleInset = if (extraAction != null && togglePanel != null) dp(92) else dp(48)
            toolbar.addView(text(title, 19f).apply {
                gravity = Gravity.CENTER
                includeFontPadding = false
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                marginStart = titleInset; marginEnd = titleInset
            })
            toolbar.addView(ImageButton(this).apply {
                tag = "toolbar-back"; contentDescription = "返回"
                setImageResource(R.drawable.ic_back_chevron)
                imageTintList = android.content.res.ColorStateList.valueOf(ink)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                scaleType = ImageView.ScaleType.FIT_CENTER
                val ripple = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
                setBackgroundResource(ripple.resourceId)
                elevation = 0f
                setOnClickListener { navigateBack() }
            }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL))
            extraAction?.let {
                toolbar.addView(it, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                    marginEnd = if (togglePanel != null) dp(48) else dp(4)
                })
            }
            togglePanel?.let { toolbar.addView(panelToggle(it), FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL)) }
            shell.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                marginStart = -dp(18); marginEnd = -dp(18)
            })
            setContentView(shell)
            return shell
        }
        val heading = row()
        heading.add(ImageView(this).apply { setImageResource(R.mipmap.ic_launcher); clipToOutline = true;
            background = rounded(Color.TRANSPARENT, 10) }, dp(42), dp(42))
        val titles = column().apply { setPadding(dp(12), 0, 0, 0) }
        titles.add(text(title, 22f, bold = true)); titles.add(text(subtitle, 10f, muted))
        heading.add(titles, 0, weight = 1f)
        togglePanel?.let { heading.add(panelToggle(it), dp(44), dp(44)) }
        heading.add(icon(R.drawable.ic_appearance, "外观模式：${Appearance.labels[Appearance.selected(this)]}") { appearanceMenu() }
            .apply { tag = "appearance" }, dp(44), dp(44))
        heading.add(icon(R.drawable.ic_settings, "设置") { settingsPage() }.apply { tag = "settings" }, dp(44), dp(44))
        shell.add(heading, top = 0)
        setContentView(shell)
        return shell
    }

    private fun home() {
        audioPlayer?.release(); audioPlayer = null
        detailId = null; detailState = null; detailError = null; detailSync = null
        detailTranscribe = null; detailTranscribeStatus = null
        page = "home"
        homeRoot?.let {
            shell = it
            setContentView(it)
            renderHomeStatus()
            if (listDirty) filterList()
            refresh()
            return
        }
        val panel = CollapsiblePanel(this).apply { tag = "home-panel"; startCollapsed = restoreCollapsed }
        homePanel = panel
        base("小米声桥", "录音与文字，一起抵达。", togglePanel = panel)
        val card = column().apply {
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(surface, 16, border)
        }
        val topStatusRow = row()
        status = text("", 11.5f, muted).apply { includeFontPadding = false; setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END }
        topStatusRow.add(status, 0, weight = 1f)
        topStatusRow.add(text("任务日志 ›", 11.5f, blue).apply {
            includeFontPadding = false
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(10), dp(4), 0, dp(4))
            setOnClickListener { showTaskLog() }
        }, ViewGroup.LayoutParams.WRAP_CONTENT)
        summary = text("", 20f, bold = true).apply { includeFontPadding = false }
        coverage = text("", 12f, muted).apply { tag = "sync-coverage"; includeFontPadding = false }
        note = text("", 12f, muted)
        card.add(topStatusRow); card.add(summary, top = 8); card.add(coverage, top = 4); card.add(note, top = 4)
        authorize = ActionButton(this).apply {
            styleHomeSecondary(this, "连接读取服务", R.drawable.ic_sync)
            setOnClickListener { connectRecorder() }
        }
        card.add(authorize, height = dp(40), top = 12)
        val actions = row()
        scan = ActionButton(this).apply {
            styleHomeSecondary(this, "刷新录音", R.drawable.ic_refresh)
            setOnClickListener { if (Operation.scan.busy) stop("scan") else start("scan") }
        }
        sync = ActionButton(this).apply {
            styleHomePrimary(this, "一键同步", R.drawable.ic_sync)
            setOnClickListener { if (Operation.sync.busy) stop("sync") else start("sync") }
        }
        actions.add(scan, 0, dp(42), 1f)
        actions.add(Space(this), dp(10), 1)
        actions.add(sync, 0, dp(42), 1.15f)
        card.add(actions, top = 14)
        cleanupUnavailable = ActionButton(this).apply {
            tag = "cleanup-unavailable"
            textSize = 13f
            styleHomeDanger(this, "清理已失效记录", R.drawable.ic_delete)
            setOnClickListener { confirmCleanupUnavailable() }
            visibility = View.GONE
        }
        card.add(cleanupUnavailable, height = dp(38), top = 10)
        panel.addView(column().apply { setPadding(0, dp(12), 0, 0); add(card) })
        shell.add(panel)
        val input = EditText(this).apply {
            hint = "搜索录音名称"; textSize = 14f; setSingleLine(true)
            setPadding(dp(14), 0, dp(14), 0); background = rounded(surface, 12, border)
            setText(search)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { search = s.toString(); filterList() }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        shell.add(input, height = dp(44), top = 12)
        chips = row()
        renderChips()
        shell.add(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) }, top = 8)
        list = PanelListView(this).apply {
            this.panel = panel
            divider = null; selector = ColorDrawable(Color.TRANSPARENT); setPadding(0, dp(8), 0, 0)
            clipToPadding = false
            adapter = recordingAdapter
            setOnItemClickListener { _, _, position, _ -> openDetail(visible[position]) }
            setOnItemLongClickListener { _, _, position, _ -> confirmDelete(visible[position]); true }
        }
        val empty = text("点击“刷新录音”，读取手机里的录音与已有转写。", 14f, muted).apply {
            gravity = Gravity.CENTER; setPadding(dp(25), dp(28), dp(25), dp(28))
        }
        shell.add(empty); list.emptyView = empty
        shell.add(list, height = 0, weight = 1f)
        homeRoot = shell
        if (records.isNotEmpty()) filterList()
        refresh()
    }

    private data class RecordingRow(val root: LinearLayout, val title: TextView, val date: TextView,
                                    val state: TextView, val flags: TextView)

    private val recordingAdapter = object : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val r = visible[position]
            val holder = convertView?.tag as? RecordingRow ?: run {
                val wrap = column().apply { setPadding(0, 0, 0, dp(7)) }
                val card = column().apply { background = rounded(surface, 12); setPadding(dp(13), dp(11), dp(13), dp(11)) }
                val title = text("", 15f, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
                val date = text("", 11f, muted)
                val state = text("", 11f)
                val flags = text("", 11f, muted)
                card.add(title)
                val bottom = row()
                bottom.add(date, 0, weight = 1f)
                bottom.add(state, ViewGroup.LayoutParams.WRAP_CONTENT)
                card.add(bottom, top = 5); card.add(flags, top = 3); wrap.add(card)
                RecordingRow(wrap, title, date, state, flags).also { wrap.tag = it }
            }
            val transcribing = Operation.transcribe.running && Operation.transcribeId == r.id
            val transcribeQueued = !transcribing && r.id in Operation.transcribeQueuedIds
            val status = when {
                transcribing -> "远程转写中"
                transcribeQueued -> "等待转写"
                Operation.sync.running && Operation.currentId == r.id -> "同步中"
                r.id in Operation.queuedIds -> if (r.id in Operation.manualIds) "优先排队" else "等待同步"
                else -> displayStates[r.id] ?: "读取中"
            }
            holder.title.text = r.title
            holder.date.text = "${date(r.created)}  ·  ${MetadataParser.formatTime(r.duration)}"
            holder.state.text = status
            holder.state.setTextColor(when {
                status == "已同步" -> successColor
                status == "同步失败" -> danger
                else -> blue
            })
            val chars = transcriptLength(r)
            val srcShort = TranscriptSource.shortLabel(transcriptSource(r))
            val flags = when {
                chars == 0 -> "缺少转写"
                srcShort.isNotEmpty() -> "$srcShort · 转写 $chars 字符"
                else -> "转写 $chars 字符"
            }
            holder.flags.text = "$flags${if (hasSummary(r)) "  ·  有摘要" else ""}  ·  ${bytes(r.size)}"
            // ListView delays item-click dispatch for its pressed-state animation. A child
            // click runs on release and is still cancelled when ListView intercepts a drag.
            // Rebind every time: a recycled card must open its current recording.
            holder.root.setOnClickListener { openDetail(r) }
            holder.root.setOnLongClickListener { confirmDelete(r); true }
            return holder.root
        }
    }

    private fun transcriptLength(r: Recording): Int =
        if (r.transcript.isNotBlank()) r.transcript.length else transcriptLengths[r.id] ?: 0

    private fun transcriptSource(r: Recording): String =
        r.transcriptSource.ifBlank { transcriptSources[r.id].orEmpty() }

    private fun hasSummary(r: Recording): Boolean = r.summary.isNotBlank() || r.id in summaryIds

    private fun openDetail(r: Recording) {
        val needsFull = (r.transcript.isEmpty() && transcriptLength(r) > 0) ||
            (r.summary.isEmpty() && hasSummary(r)) || r.metadata.isEmpty()
        val full = if (needsFull) runCatching { store.recording(r.id) }.getOrNull() ?: r else r
        detail(full)
    }

    private fun refresh(reloadConfig: Boolean = false) {
        if (page != "home" || !::status.isInitialized) return
        renderHomeStatus()
        pendingConfigReload = pendingConfigReload || reloadConfig
        if (refreshInFlight) { refreshPending = true; return }
        refreshInFlight = true
        val loadConfig = pendingConfigReload; pendingConfigReload = false
        val epoch = configEpoch
        val priorConfig = config; val priorTranscribeConfig = transcriptionConfig
        val priorRecords = records; val priorMarks = marks
        val priorStates = displayStates; val priorLengths = transcriptLengths
        val priorSummaries = summaryIds; val priorSources = transcriptSources; val priorStamp = cacheScan
        val priorOverrideId = lastSyncOverrideId
        uiWorker.execute {
            try {
                val loadedConfig = if (loadConfig) runCatching { settings.load() }.getOrDefault(priorConfig) else priorConfig
                val loadedTranscribeConfig = if (loadConfig) runCatching { settings.loadTranscription() }.getOrDefault(priorTranscribeConfig) else priorTranscribeConfig
                val stamp = settings.getInfo("lastScan") + ":" + settings.getInfo("lastTranscriptUpdate")
                val loadedMarks = store.marks(loadedConfig.destination)
                val currentOverrideId = if (Operation.sync.busy && Operation.currentWasSynced) Operation.currentId else ""
                val needsReload = priorStamp != stamp || loadedMarks != priorMarks ||
                    loadedConfig != priorConfig ||
                    (priorRecords.isNotEmpty() && priorStates.isEmpty()) ||
                    priorOverrideId != currentOverrideId
                val snapshot = if (needsReload) {
                    store.loadHomeSnapshot(loadedConfig.destination, loadedConfig.obsidianDestination) { r, mark, _ ->
                        syncDisplayState(r, mark, loadedConfig)
                    }
                } else {
                    HomeSnapshot(priorRecords, loadedMarks, priorStates, priorLengths, priorSummaries, priorSources)
                }
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    refreshInFlight = false
                    if (epoch == configEpoch) {
                        listDirty = listDirty || snapshot.records !== records || snapshot.marks != marks ||
                            snapshot.states != displayStates || snapshot.transcriptLengths != transcriptLengths ||
                            snapshot.summaryIds != summaryIds || snapshot.transcriptSources != transcriptSources
                        config = loadedConfig; transcriptionConfig = loadedTranscribeConfig
                        records = snapshot.records; marks = snapshot.marks
                        displayStates = snapshot.states; transcriptLengths = snapshot.transcriptLengths
                        summaryIds = snapshot.summaryIds; transcriptSources = snapshot.transcriptSources
                        lastSyncOverrideId = currentOverrideId; cacheScan = stamp
                        if (page == "home") {
                            renderHomeStatus()
                            if (listDirty) filterList()
                        }
                    } else refreshPending = true
                    if (refreshPending) { refreshPending = false; refresh() }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    refreshInFlight = false
                    if (!isDestroyed && page == "home") note.text = "本地列表读取失败，请重试刷新"
                }
            }
        }
    }

    private fun TextView.updateText(value: String) { if (text.toString() != value) text = value }

    private fun syncDisplayState(r: Recording, mark: SyncMark, config: DavConfig): String {
        config.rules.rejection(r)?.let { return it }
        val state = store.state(r, mark, config.obsidianDestination, config.textOnly)
        return if (Operation.sync.busy && Operation.currentId == r.id && Operation.currentWasSynced &&
            state != "已同步" && state != "同步失败" && r.available && r.skipReason.isEmpty()) "已同步" else state
    }

    private fun renderHomeStatus() {
        val ready = BridgeClient.ready()
        status.updateText("${if (ready) "● 读取服务已就绪" else "○ 需要连接读取服务"}    ·    ${if (config.configured) "WebDAV 已配置" else "未配置 WebDAV"}")
        val completed = displayStates.values.count { it == "已同步" }
        summary.updateText(if (cacheScan == null) "正在读取本地录音…" else "${records.size} 条录音   ${completed} 条已同步")
        val missing = records.count { transcriptLength(it) == 0 }
        coverage.updateText(if (missing > 0) "$missing 条缺少转写 · 转写生成后可补同步" else "全部录音均有转写")
        coverage.visibility = if (cacheScan == null || records.isEmpty()) View.GONE else View.VISIBLE
        if (::list.isInitialized) (list.emptyView as? TextView)?.updateText(when {
            cacheScan == null -> "正在读取本地录音…"
            records.isEmpty() -> "点击“刷新录音”，读取手机里的录音与已有转写。"
            else -> "没有符合条件的录音"
        })
        val last = when {
            Operation.running || Operation.starting -> Operation.message + if (Operation.byteTotal > 0) "  ${bytes(Operation.bytes)}/${bytes(Operation.byteTotal)}" else ""
            Operation.message.isNotBlank() -> Operation.message
            transcribeInterruptedNotice -> "上次后台转写因进程退出中断，原有记录未改动，可在详情页重新发起"
            settings.getInfo("operationInProgress") == "true" -> "上次同步被中断，重新同步会核对已完成文件"
            else -> settings.getInfo("lastOperation").ifBlank { "保留原始录音习惯，自动配对已有转写。" }
        }
        note.updateText(last)
        val busy = Operation.running || Operation.starting
        note.setTextColor(if (!busy && settings.getInfo("lastOperationFailed") == "true") danger else muted)
        authorize.visibility = if (ready) View.GONE else View.VISIBLE
        scan.isEnabled = true
        if (Operation.scan.busy) styleHomeDanger(scan, "停止刷新", R.drawable.ic_stop)
        else styleHomeSecondary(scan, "刷新录音", R.drawable.ic_refresh)
        if (Operation.sync.busy) styleHomeDanger(sync, "停止同步", R.drawable.ic_stop)
        else styleHomePrimary(sync, "一键同步", R.drawable.ic_sync)
        val unavailable = records.count { !it.available }
        cleanupUnavailable.visibility = if (cacheScan != null && unavailable > 0) View.VISIBLE else View.GONE
        if (unavailable > 0) styleHomeDanger(cleanupUnavailable, "清理已失效（$unavailable 条）", R.drawable.ic_delete)
        val completion = settings.getInfo("lastCompletion")
        if (!busy && completion.isNotEmpty() && shownCompletion != completion) {
            shownCompletion = completion
            if (settings.getInfo("lastOperationFailed") == "true") {
                val failureTitle = when (settings.getInfo("lastOperationAction")) {
                    "scan" -> "刷新失败"
                    "transcribe" -> "远程转写失败"
                    else -> "同步未完成"
                }
                AlertDialog.Builder(this).setTitle(failureTitle)
                    .setMessage(settings.getInfo("lastOperation"))
                    .setPositiveButton("知道了", null).setNeutralButton("查看任务日志") { _, _ -> showTaskLog() }.show()
            }
        }
    }

    private fun renderChips() {
        chips.removeAllViews()
        for (label in listOf("全部", "待同步", "已同步", "失败")) {
            val chip = text(label, 12f, if (filter == label) Color.WHITE else muted).apply {
                gravity = Gravity.CENTER; setPadding(dp(13), dp(7), dp(13), dp(7))
                background = rounded(if (filter == label) primaryFill else Color.TRANSPARENT, 20)
                setOnClickListener { filter = label; renderChips(); filterList() }
            }
            chips.add(chip, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun filterList() {
        visible = records.filter { r ->
            val state = displayStates[r.id] ?: "读取中"
            r.title.contains(search, ignoreCase = true) && when (filter) {
                "已同步" -> state == "已同步"
                "失败" -> state == "同步失败"
                "待同步" -> state != "已同步" && state != "同步失败"
                else -> true
            }
        }
        listDirty = false
        if (::list.isInitialized) recordingAdapter.notifyDataSetChanged()
        restoredPosition?.let { (position, offset) ->
            if (visible.isNotEmpty()) { list.setSelectionFromTop(position, offset); restoredPosition = null }
        }
    }

    private fun detail(r: Recording) {
        audioPlayer?.release(); audioPlayer = null
        page = "detail"
        detailId = r.id
        detailTranscriptHash = r.transcriptHash
        detailTranscriptSource = r.transcriptSource
        val panel = CollapsiblePanel(this).apply { tag = "detail-panel" }
        val deleteAction = icon(R.drawable.ic_delete, "删除此条记录") { confirmDelete(r) }.apply {
            tag = "delete-recording"
            imageTintList = android.content.res.ColorStateList.valueOf(muted)
        }
        base("录音详情", back = true, togglePanel = panel, extraAction = deleteAction)
        val header = column().apply { tag = "detail-header" }

        // Row 1: spacious recording title + compact icon-aware sync pill
        val titleRow = row()
        titleRow.add(text(r.title, 18f, bold = true).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, 0, dp(10), 0)
        }, 0, weight = 1f)
        val syncPill = pill("同步", R.drawable.ic_sync, Color.WHITE, primaryFill) { start("sync", r.id) }.apply {
            tag = "sync-recording"; contentDescription = "同步此条录音"
            detailSync = this
        }
        titleRow.add(syncPill, ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
        header.add(titleRow, top = 4)

        // Row 2: crisp status indicator + optional remote API source badge
        val mark = marks[r.id] ?: SyncMark()
        val statusRow = row()
        val initState = (displayStates[r.id] ?: if (r.available) "未同步" else "源音频不可用") +
            if (r.transcript.isBlank()) " · 缺少转写" else ""
        statusRow.add(text(initState, 12f, blue).apply {
            detailState = this; maxLines = 2; includeFontPadding = false
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, 0, weight = 1f)
        val remoteTag = TranscriptSource.shortLabel(r.transcriptSource)
        if (remoteTag.isNotEmpty()) {
            statusRow.add(text(remoteTag, 10f, blue).apply {
                gravity = Gravity.CENTER; includeFontPadding = false
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = rounded(softBlue, 8)
            }, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        header.add(statusRow, top = 4)

        // Row 3: recording metadata line
        header.add(text("${date(r.created)}  ·  ${MetadataParser.formatTime(r.duration)}  ·  ${bytes(r.size)}", 11f, muted).apply {
            setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END; includeFontPadding = false
        }, top = 3)
        header.add(text(mark.error, 11.5f, danger).apply {
            maxLines = 2; visibility = if (mark.error.isBlank()) View.GONE else View.VISIBLE; detailError = this
        }, top = 4)
        if (r.skipReason.isNotEmpty()) header.add(text(r.skipReason, 11.5f, muted).apply { maxLines = 2 }, top = 4)

        // Row 4: compact single-row audio player capsule
        val playerCard = row().apply {
            setPadding(dp(8), dp(6), dp(12), dp(6))
            background = rounded(surface, 14, border)
        }
        val play = ImageButton(this).apply {
            tag = "audio-play"; contentDescription = "播放"
            setImageResource(R.drawable.ic_play)
            imageTintList = android.content.res.ColorStateList.valueOf(blue)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(softBlue, 18)
            isEnabled = r.available && r.skipReason.isEmpty()
            alpha = if (isEnabled) 1f else 0.4f
            setOnClickListener { audioPlayer?.toggle() }
        }
        val stop = icon(R.drawable.ic_stop, "停止") { audioPlayer?.stop() }.apply {
            tag = "audio-stop"; isEnabled = false
            imageTintList = android.content.res.ColorStateList.valueOf(muted)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            alpha = 0.35f
        }
        val seek = SeekBar(this).apply {
            tag = "audio-seek"; isEnabled = false
            setPadding(dp(6), 0, dp(6), 0)
        }
        val elapsed = text("00:00 / ${MetadataParser.formatTime(r.duration)}", 11f, muted).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            tag = "audio-time"; setSingleLine(true); includeFontPadding = false
        }
        playerCard.add(play, dp(34), dp(34))
        playerCard.add(Space(this), dp(4), 1)
        playerCard.add(stop, dp(30), dp(30))
        playerCard.add(seek, 0, dp(28), 1f)
        playerCard.add(elapsed, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        header.add(playerCard, top = 8)

        var dragging = false
        fun clock(position: Int, total: Int) = "${MetadataParser.formatTime(position / 1000L)} / ${MetadataParser.formatTime(total / 1000L)}"
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) { if (fromUser) elapsed.text = clock(progress, bar.max) }
            override fun onStopTrackingTouch(bar: SeekBar) { dragging = false; audioPlayer?.seekTo(bar.progress) }
        })
        audioPlayer = RecordingPlayer(this, { BridgeClient.get().openAudio(r.path) }, { state ->
            play.setImageResource(if (state.playing) R.drawable.ic_pause else R.drawable.ic_play)
            play.contentDescription = if (state.playing) "暂停" else "播放"
            play.isEnabled = !state.loading && r.available && r.skipReason.isEmpty()
            play.alpha = if (play.isEnabled) 1f else 0.4f
            stop.isEnabled = state.ready || state.loading; stop.alpha = if (stop.isEnabled) 1f else 0.35f
            seek.isEnabled = state.ready
            if (!dragging) {
                seek.max = state.duration; seek.progress = state.position
                elapsed.text = if (state.loading) "读取中…" else if (state.ready) clock(state.position, state.duration)
                    else "00:00 / ${MetadataParser.formatTime(r.duration)}"
            }
        }, ::toast)
        panel.addView(header)
        shell.add(panel)

        val blocks = DetailPreview.blocks(r)
        val content = PanelListView(this).apply {
            this.panel = panel
            expandOnlyAtTop = false
            tag = "detail-content"
            divider = null; selector = ColorDrawable(Color.TRANSPARENT)
            clipToPadding = false; setPadding(0, dp(6), 0, dp(16))
        }
        if (mark.time > 0) {
            content.addHeaderView(text("最近同步：${date(mark.time, true)}", 11f, muted).apply {
                setPadding(0, dp(2), 0, dp(2)); includeFontPadding = false
            }, null, false)
        }
        // Harmonized transcript section bar: equal-height 32dp icon pills
        val section = row().apply { setPadding(0, dp(6), 0, dp(10)) }
        section.add(text("转写正文", 16f, bold = true).apply { includeFontPadding = false }, 0, weight = 1f)
        val transcribePill = pill(
            if (r.transcript.isNotBlank()) "重新转写" else "远程转写",
            R.drawable.ic_transcribe,
            blue,
            softBlue
        ) { triggerRemoteTranscribe(r) }.apply {
            tag = "remote-transcribe"; contentDescription = "调用远程 API 转写此条录音"
            detailTranscribe = this
        }
        section.add(transcribePill, ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
        if (r.transcript.isNotBlank()) {
            section.add(Space(this), dp(8), 1)
            val copyPill = pill("复制全文", R.drawable.ic_copy, ink, surface, border) {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText(r.title, r.transcript))
                toast("已复制全文")
            }.apply { contentDescription = "复制完整转写" }
            section.add(copyPill, ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
        }
        content.addHeaderView(section, null, false)
        val transcribeStatusView = text("", 12f, muted).apply {
            tag = "remote-transcribe-status"
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
            detailTranscribeStatus = this
        }
        val statusWrap = column().apply {
            setPadding(0, 0, 0, dp(8))
            visibility = View.GONE
            add(transcribeStatusView)
        }
        content.addHeaderView(statusWrap, null, false)
        content.adapter = object : BaseAdapter() {
            override fun getCount() = blocks.size
            override fun getItem(position: Int) = blocks[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun areAllItemsEnabled() = false
            override fun isEnabled(position: Int) = blocks[position].role == PreviewRole.TRANSCRIPT || blocks[position].role == PreviewRole.SUMMARY
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val block = blocks[position]
                val view = convertView as? TextView ?: text("").apply {
                    includeFontPadding = false
                    breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
                    hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                }
                val body = block.role == PreviewRole.TRANSCRIPT || block.role == PreviewRole.SUMMARY
                view.setTextIsSelectable(body)
                view.textSize = when (block.role) { PreviewRole.HEADING -> 16f; PreviewRole.NOTE -> 12f; else -> 14f }
                view.setTextColor(if (block.role == PreviewRole.NOTE) muted else ink)
                view.setTypeface(null, if (block.role == PreviewRole.HEADING) Typeface.BOLD else Typeface.NORMAL)
                view.setPadding(0, if (block.role == PreviewRole.HEADING) dp(18) else 0, 0, if (block.role == PreviewRole.HEADING) dp(10) else 0)
                view.text = block.text
                return view
            }
        }
        shell.add(content, height = 0, weight = 1f, top = 6)
        refreshDetail()
    }

    private fun triggerRemoteTranscribe(r: Recording) {
        if (Operation.transcribe.busy && Operation.transcribeId == r.id) {
            stop("transcribe")
            return
        }
        if (r.id in Operation.transcribeQueuedIds) {
            toast("该录音已在后台转写队列中")
            return
        }
        transcriptionConfig = runCatching { settings.loadTranscription() }.getOrDefault(transcriptionConfig)
        if (!transcriptionConfig.configured) {
            toast("请先配置远程转写 API")
            transcribeSettingsPage()
            return
        }
        if (!r.available || r.skipReason.isNotEmpty()) {
            toast(r.skipReason.ifEmpty { "源音频暂不可用，无法发起远程转写" })
            return
        }
        val willChunk = transcriptionConfig.provider != TranscriptionProvider.DASHSCOPE &&
            (r.duration > transcriptionConfig.provider.maxDurationSeconds || r.size > transcriptionConfig.provider.maxBytes)
        if (r.transcript.isNotBlank()) {
            val detailMsg = buildString {
                append("将使用 ${transcriptionConfig.provider.shortName}（${transcriptionConfig.effectiveModel}）在后台重新转写此录音，")
                append("完成后覆盖本软件内的现有转写，并标记为远程 API 来源（后续手机自带转写不会再覆盖）。")
                if (config.configured) append("\n\n转写完成后将自动反写更新远程 WebDAV / Obsidian，不修改手机系统录音机中的原始记录。")
                else append("\n\n仅保存在当前软件内，不修改手机系统录音机中的原始记录。")
                if (willChunk && transcriptionConfig.provider == TranscriptionProvider.MINIMAX) {
                    append("\n\n提示：此录音超过 7.5 分钟，将自动无损重叠分段，并使用离线声纹模型（CAM++）全局对齐说话人编号。")
                } else if (willChunk) {
                    append("\n\n提示：此录音较长，将自动无损分段上传转写。")
                }
            }
            AlertDialog.Builder(this)
                .setTitle("重新远程转写？")
                .setMessage(detailMsg)
                .setNegativeButton("取消", null)
                .setPositiveButton("开始转写") { _, _ -> start("transcribe", r.id) }
                .show()
        } else {
            if (willChunk && transcriptionConfig.provider == TranscriptionProvider.MINIMAX) {
                toast("已开始后台远程转写（超长录音将自动分段并进行声纹对齐）")
            } else if (willChunk) {
                toast("已开始后台远程转写（录音较长，将自动分段上传）")
            }
            start("transcribe", r.id)
        }
    }

    private fun renderDetailTask(r: Recording, mark: SyncMark) {
        val active = Operation.sync.running && Operation.currentId == r.id
        val queued = r.id in Operation.queuedIds
        val state = syncDisplayState(r, mark, config)
        val failed = Operation.results[r.id]?.failed == true
        val buttonLabel = when {
            active -> "同步中"
            queued -> "排队中"
            failed || state == "同步失败" -> "重试"
            state == "已同步" -> "已同步"
            state == "待更新" -> "更新"
            else -> "同步"
        }
        detailSync?.let { pillView ->
            when {
                buttonLabel == "已同步" -> stylePill(pillView, buttonLabel, R.drawable.ic_check, successColor, softSuccess)
                buttonLabel == "重试" -> stylePill(pillView, buttonLabel, R.drawable.ic_sync, danger, softDanger)
                active || queued -> stylePill(pillView, buttonLabel, R.drawable.ic_sync, blue, softBlue)
                else -> stylePill(pillView, buttonLabel, R.drawable.ic_sync, Color.WHITE, primaryFill)
            }
            pillView.contentDescription = if (buttonLabel == "已同步") "此条录音已同步，再次点击可核对" else "同步此条录音"
        }
        detailState?.apply {
            updateText(when {
                active -> Operation.sync.message + if (Operation.byteTotal > 0) "  ${bytes(Operation.bytes)}/${bytes(Operation.byteTotal)}" else ""
                queued -> "已加入优先同步，等待当前单条完成"
                failed -> "同步失败 · 可点击重试（${Operation.results[r.id]?.message.orEmpty()}）"
                else -> state + if (r.transcript.isBlank()) " · 缺少转写" else ""
            })
            setTextColor(when {
                active || queued -> blue
                failed || state == "同步失败" -> danger
                state == "已同步" -> successColor
                else -> blue
            })
        }
        detailError?.apply { updateText(mark.error); visibility = if (mark.error.isBlank()) View.GONE else View.VISIBLE }

        val transcribing = Operation.transcribe.busy && Operation.transcribeId == r.id
        val transcribeQueued = !transcribing && r.id in Operation.transcribeQueuedIds
        val transcribeResult = Operation.transcribeResults[r.id]
        detailTranscribe?.let { pillView ->
            val label = when {
                transcribing -> "停止转写"
                transcribeQueued -> "排队中"
                r.transcript.isNotBlank() || transcriptLength(r) > 0 -> "重新转写"
                else -> "远程转写"
            }
            if (transcribing) stylePill(pillView, label, R.drawable.ic_stop, danger, softDanger)
            else stylePill(pillView, label, R.drawable.ic_transcribe, blue, softBlue)
        }
        detailTranscribeStatus?.apply {
            val msg = when {
                transcribing -> Operation.transcribe.message +
                    if (Operation.transcribe.byteTotal > 0) "  ${bytes(Operation.transcribe.bytes)}/${bytes(Operation.transcribe.byteTotal)}" else ""
                transcribeQueued -> "已加入后台转写队列，等待前一条完成…"
                transcribeResult != null -> transcribeResult.message
                else -> ""
            }
            updateText(msg)
            val (fg, bg) = when {
                transcribing || transcribeQueued -> blue to softBlue
                transcribeResult?.failed == true -> danger to softDanger
                else -> successColor to softSuccess
            }
            setTextColor(fg)
            background = rounded(bg, 10)
            val vis = if (msg.isBlank()) View.GONE else View.VISIBLE
            visibility = vis
            (parent as? View)?.visibility = vis
        }
    }
    private fun refreshDetail() {
        val id = detailId ?: return
        records.firstOrNull { it.id == id }?.let { renderDetailTask(it, marks[id] ?: SyncMark()) }
        if (detailReadPending) { detailRefreshPending = true; return }
        detailReadPending = true
        detailRefreshPending = false
        val destination = config.destination
        uiWorker.execute {
            val pair = runCatching { store.recording(id)?.let { it to store.mark(destination, it.id) } }.getOrNull()
            runOnUiThread {
                detailReadPending = false
                if (!isDestroyed && page == "detail" && detailId == id && pair != null) {
                    marks = marks + (id to pair.second)
                    val fresh = pair.first
                    val state = syncDisplayState(fresh, pair.second, config)
                    if (displayStates[id] != state) {
                        displayStates = displayStates + (id to state)
                        listDirty = true
                    }
                    if (fresh.transcriptHash != detailTranscriptHash || fresh.transcriptSource != detailTranscriptSource) {
                        if (fresh.transcript.isNotBlank()) transcriptLengths = transcriptLengths + (id to fresh.transcript.length)
                        if (fresh.transcriptSource.isNotEmpty()) transcriptSources = transcriptSources + (id to fresh.transcriptSource)
                        listDirty = true
                        detail(fresh)
                        return@runOnUiThread
                    }
                    renderDetailTask(fresh, pair.second)
                }
                if (detailRefreshPending) { detailRefreshPending = false; refreshDetail() }
            }
        }
    }

    private fun navigateBack() {
        when {
            page.startsWith("settings-") -> settingsPage()
            page != "home" -> home()
            else -> finish()
        }
    }

    private fun settingsPage() {
        page = "settings"
        base("设置", back = true)
        val content = column()
        fun entry(title: String, summary: String, id: String, action: () -> Unit) {
            val item = row().apply {
                tag = "settings-$id"
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = rounded(surface, 12)
                isClickable = true; isFocusable = true
                setOnClickListener { action() }
            }
            val labels = column()
            labels.add(text(title, 15f, bold = true))
            labels.add(text(summary, 12f, muted), top = 4)
            item.add(labels, width = 0, weight = 1f)
            item.add(text("›", 22f, muted).apply { gravity = Gravity.CENTER }, width = dp(28))
            content.add(item, top = 10)
        }
        entry("同步服务器", if (config.configured) "已配置 WebDAV · 管理目录与连接" else "尚未配置 WebDAV", "server") { serverSettingsPage() }
        entry(
            "远程转写",
            if (transcriptionConfig.configured) "已配置 ${transcriptionConfig.provider.shortName} · ${transcriptionConfig.effectiveModel}"
            else "未配置 · 支持 MiniMax / 阿里云百炼 / 硅基流动 / Groq",
            "transcribe"
        ) { transcribeSettingsPage() }
        entry("自动同步", if (AutoSync.enabled(this)) "已开启 · 管理同步与网络条件" else "已关闭 · 管理同步与网络条件", "auto") { autoSettingsPage() }
        entry("读取授权", if (BridgeClient.ready()) "读取服务已就绪" else "需要连接无线调试", "access") { accessSettingsPage() }
        content.add(text("声桥 ${BuildConfig.VERSION_NAME}", 11f, muted).apply { gravity = Gravity.CENTER }, top = 24)
        shell.add(ScrollView(this).apply { addView(content) }, height = 0, weight = 1f, top = 8)
    }

    private fun transcribeSettingsPage() {
        page = "settings-transcribe"
        base("远程转写", back = true)
        transcriptionConfig = runCatching { settings.loadTranscription() }.getOrDefault(transcriptionConfig)
        val form = column().apply { setPadding(0, 0, 0, dp(20)) }
        var selectedProvider = transcriptionConfig.provider
        val draftKeys = mutableMapOf(selectedProvider to transcriptionConfig.apiKey)
        val draftModels = mutableMapOf(selectedProvider to transcriptionConfig.effectiveModel)
        var draftCustomEndpoint = if (selectedProvider == TranscriptionProvider.CUSTOM) transcriptionConfig.effectiveEndpoint else ""
        var draftAllowHttp = transcriptionConfig.allowHttp

        var endpointField: EditText? = null
        var modelField: EditText? = null
        var apiKeyField: EditText? = null
        var httpSwitch: Switch? = null

        fun captureDrafts() {
            apiKeyField?.let { draftKeys[selectedProvider] = it.text.toString().trim() }
            if (selectedProvider == TranscriptionProvider.CUSTOM) {
                endpointField?.let { draftCustomEndpoint = it.text.toString().trim() }
                modelField?.let { draftModels[selectedProvider] = it.text.toString().trim() }
                httpSwitch?.let { draftAllowHttp = it.isChecked }
            }
        }

        fun buildCandidate(): TranscriptionConfig {
            captureDrafts()
            val p = selectedProvider
            val endpoint = if (p == TranscriptionProvider.CUSTOM) draftCustomEndpoint else p.defaultEndpoint
            val model = when {
                p == TranscriptionProvider.CUSTOM -> draftModels[p].orEmpty().trim()
                p.models.size == 1 -> p.models.first()
                else -> draftModels[p]?.takeIf { it in p.models } ?: p.models.first()
            }
            val key = draftKeys[p].orEmpty().trim()
            return TranscriptionConfig(p.id, endpoint, key, model, p == TranscriptionProvider.CUSTOM && draftAllowHttp)
        }

        fun providerSubtitle(p: TranscriptionProvider) = when (p) {
            TranscriptionProvider.MINIMAX -> "国内直连 · 说话人区分 · 超长自动声纹对齐"
            TranscriptionProvider.DASHSCOPE -> "整段最长 2 小时 · 无需 OSS · 全局说话人分离"
            TranscriptionProvider.SILICONFLOW -> "免费模型 · 国内直连"
            TranscriptionProvider.GROQ -> "免费每日 8 小时 · 需外网"
            TranscriptionProvider.CUSTOM -> "兼容 OpenAI /v1/audio/transcriptions"
        }

        fun modelSubtitle(m: String) = when (m) {
            "paraformer-v2" -> "推荐 · 中文会议与说话人分离稳定"
            "qwen3-asr-flash-filetrans" -> "通义千问长音频大模型 · 多语种方言强"
            "FunAudioLLM/SenseVoiceSmall" -> "免费 · 速度快，综合准确度高"
            "TeleAI/TeleSpeechASR" -> "免费 · 中文口语表现突出"
            "whisper-large-v3-turbo" -> "速度快 · 推荐日常使用"
            "whisper-large-v3" -> "高精度 · 多语种复杂音频"
            else -> ""
        }

        fun cardInput(parent: LinearLayout, label: String, badge: String, value: String, hint: String,
                      secret: Boolean = false, fieldTag: String = ""): EditText {
            val wrap = column().apply { setPadding(dp(16), dp(12), dp(16), dp(12)) }
            val labelRow = row()
            labelRow.add(text(label, 13f, ink, bold = true).apply { includeFontPadding = false }, 0, weight = 1f)
            if (badge.isNotBlank()) {
                labelRow.add(text(badge, 11f, muted).apply { includeFontPadding = false }, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            wrap.add(labelRow)
            val edit = EditText(this).apply {
                setText(value); this.hint = hint; textSize = 14f; setSingleLine(true)
                if (fieldTag.isNotEmpty()) tag = fieldTag
                inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
                setPadding(dp(12), 0, dp(12), 0)
                background = rounded(fieldFill, 10, border)
                if (secret) {
                    val field = this
                    var visible = false
                    val toggle = ImageButton(this@MainActivity).apply {
                        contentDescription = "显示 API Key"
                        setImageResource(R.drawable.ic_visibility)
                        imageTintList = android.content.res.ColorStateList.valueOf(muted)
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        val ripple = android.util.TypedValue()
                        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
                        setBackgroundResource(ripple.resourceId)
                    }
                    toggle.setOnClickListener {
                        val start = field.selectionStart; val end = field.selectionEnd
                        visible = !visible
                        field.transformationMethod = if (visible) null else android.text.method.PasswordTransformationMethod.getInstance()
                        toggle.setImageResource(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility)
                        toggle.contentDescription = if (visible) "隐藏 API Key" else "显示 API Key"
                        if (start >= 0 && end >= 0) field.setSelection(start, end)
                    }
                    field.background = ColorDrawable(Color.TRANSPARENT)
                    field.setPaddingRelative(dp(12), 0, dp(52), 0)
                    val box = FrameLayout(this@MainActivity).apply {
                        background = rounded(fieldFill, 10, border)
                        addView(field, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        addView(toggle, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL))
                    }
                    wrap.add(box, height = dp(44), top = 8)
                } else {
                    wrap.add(this, height = dp(44), top = 8)
                }
            }
            parent.add(wrap)
            return edit
        }

        // Section 1: Grouped API Configuration Card
        form.add(text("服务与密钥", 12f, muted).apply { setPadding(dp(4), 0, 0, 0) }, top = 10)
        val configCard = column().apply { background = rounded(surface, 16, border) }

        val providerValue = text("", 14f, blue).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val providerRow = row().apply {
            tag = "transcribe-provider-picker"
            minimumHeight = dp(54)
            setPadding(dp(16), dp(12), dp(12), dp(12))
            isClickable = true; isFocusable = true
            val ripple = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            setBackgroundResource(ripple.resourceId)
        }
        providerRow.add(text("转写服务商", 14f, ink, bold = true).apply { includeFontPadding = false }, 0, weight = 1f)
        providerRow.add(providerValue, ViewGroup.LayoutParams.WRAP_CONTENT)
        providerRow.add(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_down)
            imageTintList = android.content.res.ColorStateList.valueOf(muted)
            setPadding(dp(4), 0, 0, 0)
        }, dp(22), dp(18))
        configCard.add(providerRow)

        val dynamicFields = column()
        configCard.add(dynamicFields)
        configCard.addView(hairline())
        val providerFooter = text("", 11.5f, muted).apply {
            setPadding(dp(16), dp(10), dp(16), dp(12))
        }
        configCard.add(providerFooter)
        form.add(configCard, top = 6)

        val result = text("", 12.5f, blue).apply {
            tag = "transcribe-test-report"
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        fun showTestReport(message: String, fg: Int, bg: Int) {
            result.text = message
            result.setTextColor(fg)
            result.background = rounded(bg, 12)
            result.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        }

        lateinit var renderDynamic: () -> Unit
        fun refreshProviderHeader() {
            providerValue.text = selectedProvider.label
            providerFooter.text = selectedProvider.description
        }

        providerRow.setOnClickListener { anchor ->
            val options = TranscriptionProvider.entries.map {
                DropdownOption(it, it.label, providerSubtitle(it), "transcribe-provider-${it.id}")
            }
            showDropdownMenu(anchor, options, selectedProvider) { chosen ->
                if (chosen == selectedProvider) return@showDropdownMenu
                captureDrafts()
                selectedProvider = chosen
                showTestReport("", blue, softBlue)
                refreshProviderHeader()
                renderDynamic()
            }
        }

        renderDynamic = {
            dynamicFields.removeAllViews()
            endpointField = null; modelField = null; apiKeyField = null; httpSwitch = null
            val p = selectedProvider
            if (p == TranscriptionProvider.CUSTOM) {
                dynamicFields.addView(hairline())
                endpointField = cardInput(dynamicFields, "API 地址", "HTTPS", draftCustomEndpoint,
                    "https://your-host/v1/audio/transcriptions", fieldTag = "transcribe-endpoint")
                dynamicFields.addView(hairline())
                modelField = cardInput(dynamicFields, "语音转写模型", "", draftModels[p].orEmpty(),
                    "例如 whisper-1 / glm-asr-nano", fieldTag = "transcribe-model-input")
                dynamicFields.addView(hairline())
                val switchRow = row().apply { setPadding(dp(16), dp(6), dp(16), dp(6)); minimumHeight = dp(48) }
                switchRow.add(text("允许 HTTP（仅限内网自建服务）", 13.5f, ink).apply { includeFontPadding = false }, 0, weight = 1f)
                httpSwitch = Switch(this).apply { isChecked = draftAllowHttp }
                switchRow.add(httpSwitch!!, ViewGroup.LayoutParams.WRAP_CONTENT)
                dynamicFields.add(switchRow)
                dynamicFields.addView(hairline())
                apiKeyField = cardInput(dynamicFields, "API Key", "可选 · Keystore 加密", draftKeys[p].orEmpty(),
                    "本地无鉴权服务可留空", secret = true, fieldTag = "transcribe-api-key")
            } else {
                if (p.models.size > 1) {
                    dynamicFields.addView(hairline())
                    val curModel = draftModels[p]?.takeIf { it in p.models } ?: p.models.first()
                    draftModels[p] = curModel
                    val modelValue = text(curModel, 13f, ink).apply {
                        setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                        includeFontPadding = false
                    }
                    val modelRow = row().apply {
                        tag = "transcribe-model-picker"
                        minimumHeight = dp(50)
                        setPadding(dp(16), dp(10), dp(12), dp(10))
                        isClickable = true; isFocusable = true
                        val ripple = android.util.TypedValue()
                        theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                        setBackgroundResource(ripple.resourceId)
                    }
                    modelRow.add(text("语音模型", 14f, ink, bold = true).apply { includeFontPadding = false; setPadding(0, 0, dp(12), 0) }, ViewGroup.LayoutParams.WRAP_CONTENT)
                    modelRow.add(modelValue.apply { gravity = Gravity.END }, 0, weight = 1f)
                    modelRow.add(ImageView(this).apply {
                        setImageResource(R.drawable.ic_chevron_down)
                        imageTintList = android.content.res.ColorStateList.valueOf(muted)
                        setPadding(dp(4), 0, 0, 0)
                    }, dp(22), dp(18))
                    modelRow.setOnClickListener { anchor ->
                        val options = p.models.mapIndexed { idx, m ->
                            DropdownOption(m, m, modelSubtitle(m), "transcribe-model-$idx")
                        }
                        showDropdownMenu(anchor, options, draftModels[p] ?: p.models.first()) { picked ->
                            draftModels[p] = picked
                            modelValue.text = picked
                        }
                    }
                    dynamicFields.add(modelRow)
                }
                dynamicFields.addView(hairline())
                val keyBadge = if (p.models.size == 1) "默认模型 ${p.models.first()} · 加密存储" else "Keystore 加密存储"
                apiKeyField = cardInput(dynamicFields, "API Key", keyBadge, draftKeys[p].orEmpty(),
                    "输入 ${p.shortName} API Key", secret = true, fieldTag = "transcribe-api-key")
            }
        }

        refreshProviderHeader()
        renderDynamic()

        // Horizontal dual action bar: Test + Save
        var testing = false
        lateinit var testButton: Button
        lateinit var saveButton: Button
        testButton = button("测试配置") {
            if (Operation.transcribe.busy) { toast("请等待当前后台转写结束"); return@button }
            if (testing) return@button
            val value = buildCandidate()
            val dashClient: DashScopeTranscriber?
            val stdClient: RemoteTranscriber?
            try {
                if (value.provider == TranscriptionProvider.DASHSCOPE) {
                    dashClient = DashScopeTranscriber(value)
                    stdClient = null
                } else {
                    dashClient = null
                    stdClient = RemoteTranscriber(value)
                }
            } catch (e: Exception) {
                showTestReport(e.message ?: "配置无效", danger, softDanger); return@button
            }
            testing = true; testButton.isEnabled = false; saveButton.isEnabled = false
            showTestReport(
                if (dashClient != null) "正在校验阿里云百炼 API Key 与模型权限…" else "正在发送 0.5 秒静音样本校验接口与密钥…",
                blue, softBlue
            )
            worker.execute {
                val error = runCatching {
                    activeTranscribeTestAbort = { dashClient?.abort(); stdClient?.abort() }
                    if (dashClient != null) dashClient.testConnection() else stdClient!!.testConnection(cacheDir)
                }.exceptionOrNull()
                activeTranscribeTestAbort = null
                runOnUiThread {
                    testing = false; testButton.isEnabled = true; saveButton.isEnabled = true
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    if (error == null) {
                        showTestReport("测试通过：${value.provider.shortName}（${value.effectiveModel}）可正常调用", successColor, softSuccess)
                    } else {
                        showTestReport("测试失败：${error.message ?: error.javaClass.simpleName}", danger, softDanger)
                    }
                }
            }
        }.apply { tag = "test-transcribe" }

        saveButton = button("保存配置", true) {
            if (Operation.transcribe.busy) { toast("请等待当前后台转写结束"); return@button }
            try {
                val value = buildCandidate()
                if (value.provider == TranscriptionProvider.DASHSCOPE) DashScopeTranscriber(value) else RemoteTranscriber(value)
                settings.saveTranscription(value)
                transcriptionConfig = value
                toast("远程转写配置已保存")
                settingsPage()
            } catch (e: Exception) {
                showTestReport(e.message ?: "配置无效", danger, softDanger)
            }
        }.apply { tag = "save-transcribe" }

        val actionBar = row()
        actionBar.add(testButton, 0, dp(44), 1f)
        actionBar.add(Space(this), dp(10), 1)
        actionBar.add(saveButton, 0, dp(44), 1.35f)
        form.add(actionBar, top = 14)
        form.add(result, top = 10)

        // Section 2: Compact offline CAM++ speaker alignment card
        form.add(text("长录音说话人对齐", 12f, muted).apply { setPadding(dp(4), 0, 0, 0) }, top = 20)
        val modelStore = SpeakerModelStore(this)
        val modelCard = row().apply {
            setPadding(dp(16), dp(12), dp(14), dp(12))
            background = rounded(surface, 16, border)
        }
        val modelInfo = column()
        modelInfo.add(text("离线声纹模型（CAM++）", 14f, ink, bold = true).apply { includeFontPadding = false })
        val modelStatus = text("", 11.5f, muted).apply { tag = "speaker-model-status"; includeFontPadding = false }
        modelInfo.add(modelStatus, top = 4)
        modelCard.add(modelInfo, 0, weight = 1f)
        modelCard.add(Space(this), dp(10), 1)
        var modelBusy = false
        lateinit var modelAction: TextView
        fun renderModelStatus() {
            val ready = modelStore.isReady()
            modelStatus.setTextColor(if (ready) successColor else muted)
            modelStatus.text = if (ready) "● 已就绪 · 27.0 MB（MiniMax 分段自动对齐）"
            else "未下载 · 27.0 MB（MiniMax 超 7.5 分钟自动对齐）"
            if (ready) stylePill(modelAction, "删除", null, danger, softDanger)
            else stylePill(modelAction, "下载", null, blue, softBlue)
        }
        modelAction = pill("下载", null, blue, softBlue, horizontalPadDp = 12) {
            if (modelBusy) { toast("正在处理声纹模型"); return@pill }
            if (Operation.transcribe.busy) { toast("请等待当前后台转写结束"); return@pill }
            if (modelStore.isReady()) {
                modelStore.delete()
                toast("已删除本地声纹模型")
                renderModelStatus()
                return@pill
            }
            modelBusy = true
            modelAction.isEnabled = false
            modelAction.alpha = 0.5f
            modelStatus.setTextColor(blue)
            modelStatus.text = "正在下载 3D-Speaker CAM++…"
            val useProxy = settings.getInfo("updateProxy", "true") == "true"
            val storeInstance = SpeakerModelStore(this)
            activeModelStore = storeInstance
            worker.execute {
                val error = runCatching {
                    storeInstance.ensureReady(useProxy) { done, total ->
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        runOnUiThread {
                            if (!isDestroyed && page == "settings-transcribe" && modelBusy) {
                                modelStatus.text = "下载中 $pct%（${bytes(done)} / ${bytes(total)}）"
                            }
                        }
                    }
                }.exceptionOrNull()
                if (activeModelStore === storeInstance) activeModelStore = null
                runOnUiThread {
                    modelBusy = false
                    if (isDestroyed || isFinishing || page != "settings-transcribe") return@runOnUiThread
                    modelAction.isEnabled = true
                    modelAction.alpha = 1f
                    if (error == null) {
                        toast("离线声纹模型已就绪")
                        renderModelStatus()
                    } else {
                        modelStatus.setTextColor(danger)
                        modelStatus.text = "下载失败：${error.message ?: error.javaClass.simpleName}"
                    }
                }
            }
        }.apply { tag = "speaker-model-action" }
        renderModelStatus()
        modelCard.add(modelAction, ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
        form.add(modelCard, top = 6)

        if (transcriptionConfig.configured) {
            form.add(text("清除当前转写配置", 13f, danger).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(12), dp(12), dp(8))
                setOnClickListener {
                    if (Operation.transcribe.busy) { toast("请等待当前后台转写结束"); return@setOnClickListener }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("清除远程转写配置？")
                        .setMessage("将删除本机保存的 API Key 与服务商设置，不影响已转写的文本记录。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("清除") { _, _ ->
                            val empty = TranscriptionConfig()
                            settings.saveTranscription(empty)
                            transcriptionConfig = empty
                            toast("已清除远程转写配置")
                            settingsPage()
                        }.show()
                }
            }, top = 12)
        }

        form.add(text("凭据由 Android Keystore 加密存储 · 远程转写仅更新本软件与同步目录，不修改手机录音机原始记录。", 11f, muted).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
        }, top = 12)
        shell.add(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(form) }, height = 0, weight = 1f, top = 4)
    }

    private fun serverSettingsPage() {
        page = "settings-server"
        base("同步服务器", back = true)
        val form = column()
        val trace = com.yuhuo.shengqiao.data.WebDavTrace(this)
        fun input(label: String, value: String, hint: String, secret: Boolean = false): EditText {
            form.add(text(label, 13f, bold = true), top = 16)
            return EditText(this).apply {
                setText(value); this.hint = hint; textSize = 14f; setSingleLine(true)
                inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
                setPadding(dp(12), 0, dp(12), 0); background = rounded(surface, 10)
                importantForAutofill = if (secret) View.IMPORTANT_FOR_AUTOFILL_YES else View.IMPORTANT_FOR_AUTOFILL_AUTO
                if (secret) {
                    val field = this
                    field.tag = "webdav-password"
                    var visible = false
                    val toggle = ImageButton(this@MainActivity).apply {
                        tag = "password-visibility"
                        contentDescription = "显示密码"
                        setImageResource(R.drawable.ic_visibility)
                        imageTintList = android.content.res.ColorStateList.valueOf(muted)
                        setPadding(dp(12), dp(12), dp(12), dp(12))
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        val ripple = android.util.TypedValue()
                        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
                        setBackgroundResource(ripple.resourceId)
                    }
                    toggle.setOnClickListener {
                        val start = field.selectionStart; val end = field.selectionEnd
                        visible = !visible
                        field.transformationMethod = if (visible) null else android.text.method.PasswordTransformationMethod.getInstance()
                        toggle.setImageResource(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility)
                        toggle.contentDescription = if (visible) "隐藏密码" else "显示密码"
                        if (start >= 0 && end >= 0) field.setSelection(start, end)
                    }
                    field.background = ColorDrawable(Color.TRANSPARENT)
                    field.setPaddingRelative(dp(12), 0, dp(60), 0)
                    val passwordBox = FrameLayout(this@MainActivity).apply {
                        background = rounded(surface, 10)
                        addView(field, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        addView(toggle, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL))
                    }
                    form.add(passwordBox, height = dp(48), top = 7)
                } else form.add(this, height = dp(48), top = 7)
            }
        }
        val url = input("WebDAV 地址", config.url, "https://nas.example.com/dav/")
        val user = input("账号", config.user, "WebDAV 用户名，可留空匿名访问")
        val password = input("密码 / 应用专用密码", config.password, "仅加密保存在本机", true)
        val textOnly = CheckBox(this).apply {
            text = "仅同步文本（每通一份 Markdown，含总结和转写）"
            isChecked = config.textOnly
        }
        form.add(textOnly, top = 12)
        val folder = input("主同步目录", config.folder, "/shengqiao")
        val obsidianFolder = input("Obsidian 转写目录", config.obsidianFolder, "/obsidian/小米录音")
        form.add(text("两个目录均相对于上面的 WebDAV 根目录，自动创建。Markdown 按录音创建月份归档，例如：\n/obsidian/小米录音/202610/10.13客满沟通会.md", 12f, muted), top = 8)
        val http = CheckBox(this).apply { text = "允许 HTTP（未加密，适用于可信内网）"; isChecked = config.allowHttp }
        form.add(http, top = 10)
        form.add(text("仅文本模式将总结和转写保存到 Obsidian 转写目录。关闭后，主同步目录还会接收音频与转写文件。", 12f, muted), top = 8)
        val result = text("", 13f, blue).apply { tag = "connection-report"; setTextIsSelectable(true) }
        fun candidate(): DavConfig = DavConfig(url.text.toString().trim(), user.text.toString(), password.text.toString(),
            folder.text.toString().trim().ifBlank { "/shengqiao" }, http.isChecked, config.wifiOnly,
            obsidianFolder.text.toString().trim().ifBlank { "/obsidian/小米录音" }, textOnly.isChecked)
        var selectedDate = config.rules.start.ifEmpty { LocalDate.now().toString() }
        lateinit var dateButton: Button
        dateButton = button("同步起始日期（含当天）  $selectedDate") {
            val day = LocalDate.parse(selectedDate)
            DatePickerDialog(this, { _, y, m, d ->
                selectedDate = LocalDate.of(y, m + 1, d).toString()
                dateButton.text = "同步起始日期（含当天）  $selectedDate"
            }, day.year, day.monthValue - 1, day.dayOfMonth).show()
        }
        form.add(dateButton, top = 12)
        val exclude = input("排除 · 标题关键词", config.rules.keywords.excluded, "多个词用逗号分隔")
        val include = input("包含 · 标题关键词", config.rules.keywords.titles, "例如：项目组，供应商")
        val summaryWords = input("包含 · 总结关键词", config.rules.keywords.summaries, "例如：报价，合同")
        form.add(text("排除优先。两项包含条件中任一关键词命中即可；都留空时接受所有符合日期的录音。", 12f, muted))
        fun selection(): SyncRules = config.rules.edited(selectedDate, KeywordRules(
            exclude.text.toString(), include.text.toString(), summaryWords.text.toString()), System.currentTimeMillis())
        form.add(button("预览筛选结果") {
            val rules = selection()
            val rows = records.filter { it.available }.mapNotNull { header ->
                val r = store.recording(header.id) ?: return@mapNotNull null
                val reason = rules.rejection(r) ?: if (textOnly.isChecked && !r.hasText) "等待系统生成文本" else null
                r.title + "  ·  " + (reason ?: "会同步：" + (rules.keywords.inclusion(r) ?: "符合日期和排除规则"))
            }
            if (rows.isEmpty()) toast("请先刷新录音列表，再预览")
            else AlertDialog.Builder(this).setTitle("预览 · 共 ${rows.size} 条")
                .setItems(rows.toTypedArray(), null).setPositiveButton("关闭", null).show()
        }, top = 8)
        var testing = false
        lateinit var testButton: Button
        lateinit var saveButton: Button
        testButton = button("测试连接") {
            if (Operation.sync.busy) { toast("请等待当前同步结束"); return@button }
            if (testing) return@button
            val value = candidate()
            try { WebDav(value); WebDav(value.obsidianConfig) } catch (e: Exception) { result.text = e.message; return@button }
            testing = true; testButton.isEnabled = false; saveButton.isEnabled = false
            trace.reset()
            trace.append("开始检测；账号${if (value.user.isBlank()) "未填写（匿名）" else "已填写"}；密码${if (value.password.isEmpty()) "未填写" else "已填写"}")
            trace.append("仅记录方法、路径和状态，不记录密码、认证请求头或响应正文")
            result.text = "检测中：准备主目录与 Obsidian 目录…"
            worker.execute {
                var stage = "主同步目录"
                val reports = linkedMapOf<String, String>()
                if (!value.textOnly) reports["主同步目录"] = "待检测"
                reports["Obsidian 转写目录"] = "待检测"
                fun show(title: String) {
                    val snapshot = "$title\n\n" + reports.entries.joinToString("\n\n") { "${it.key}\n${it.value}" }
                    runOnUiThread { result.text = snapshot }
                }
                try {
                    if (!value.textOnly) {
                        trace.append("目标：主同步目录")
                        WebDav(value, diagnostic = trace::append).also { activeTest = it }.testConnection {
                            reports["主同步目录"] = it; show("检测中：主同步目录")
                        }
                    }
                    stage = "Obsidian 转写目录"
                    trace.append("目标：Obsidian 转写目录")
                    WebDav(value.obsidianConfig, diagnostic = trace::append).also { activeTest = it }.testConnection {
                        reports["Obsidian 转写目录"] = it; show("检测中：Obsidian 转写目录")
                    }
                    show(if (value.textOnly) "连接成功：文本目录各阶段均通过" else "连接成功：两个目录各阶段均通过")
                } catch (e: Exception) {
                    if (reports["Obsidian 转写目录"] == "待检测") reports["Obsidian 转写目录"] = "未执行（主目录检测未通过）"
                    show("连接失败：$stage")
                } finally {
                    activeTest = null
                    runOnUiThread { testing = false; testButton.isEnabled = true; saveButton.isEnabled = true }
                }
            }
        }
        form.add(testButton, top = 16)
        form.add(result, top = 8)
        form.add(button("查看诊断日志") {
            val log = text(trace.read(), 12f).apply { setTextIsSelectable(true); setPadding(dp(14), dp(12), dp(14), dp(12)) }
            AlertDialog.Builder(this).setTitle("最近一次连接检测日志")
                .setView(ScrollView(this).apply { addView(log) }).setPositiveButton("关闭", null).show()
        }, top = 8)
        saveButton = button("保存配置", true) {
            if (Operation.sync.busy) { toast("请等待当前同步结束"); return@button }
            try {
                val value = candidate().copy(rules = selection())
                WebDav(value); WebDav(value.obsidianConfig)
                fun saveSelection() {
                    AutoSync.cancelForManual(); settings.save(value); configEpoch++; config = value; cacheScan = null
                    toast("配置已保存"); settingsPage()
                }
                if (config.rules.start.isNotEmpty() && selectedDate < config.rules.start) {
                    val extra = records.count { header ->
                        val r = store.recording(header.id)
                        r != null && r.available && config.rules.rejection(r) != null &&
                            value.rules.rejection(r) == null && (!value.textOnly || r.hasText)
                    }
                    AlertDialog.Builder(this).setTitle("扩大同步日期范围？")
                        .setMessage("按目前已刷新的清单，将新增 $extra 条符合条件的录音。确认后生效。")
                        .setNegativeButton("取消", null).setPositiveButton("确认保存") { _, _ -> saveSelection() }.show()
                } else saveSelection()
            } catch (e: Exception) { result.text = e.message }
        }
        form.add(saveButton, top = 12)
        form.add(text("凭据使用 Android Keystore 加密保存在本机。", 11f, muted), top = 18)
        shell.add(ScrollView(this).apply { addView(form) }, height = 0, weight = 1f, top = 8)
    }

    private fun autoSettingsPage() {
        page = "settings-auto"
        base("自动同步", back = true)
        val form = column()
        form.add(Switch(this).apply {
            tag = "auto-sync-enabled"; text = "每小时自动检查并同步"; textSize = 14f
            isChecked = AutoSync.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                if (checked && !config.configured) { toast("请先保存 WebDAV 配置"); isChecked = false }
                else runCatching { AutoSync.setEnabled(this@MainActivity, checked) }.onFailure { toast(it.message ?: "自动同步设置失败") }
            }
        }, height = dp(48), top = 8)
        form.add(Switch(this).apply {
            tag = "sync-wifi-only"; text = "手动同步仅使用 Wi-Fi"; textSize = 14f
            isChecked = config.wifiOnly
            setOnCheckedChangeListener { switch, checked ->
                if (Operation.sync.busy) {
                    toast("请等待当前同步结束")
                    switch.setOnCheckedChangeListener(null); switch.isChecked = config.wifiOnly
                    autoSettingsPage()
                } else {
                    runCatching {
                        val updated = config.copy(wifiOnly = checked)
                        AutoSync.cancelForManual(); settings.save(updated); config = updated; configEpoch++
                    }.onFailure {
                        toast(it.message ?: "网络设置保存失败")
                        switch.setOnCheckedChangeListener(null); switch.isChecked = config.wifiOnly
                        autoSettingsPage()
                    }
                }
            }
        }, height = dp(48), top = 8)
        form.add(text("关闭后，手动同步也可以使用移动网络。自动同步始终需要非按流量计费的 Wi-Fi。", 12f, muted), top = 6)
        form.add(text("不常驻后台。系统约每小时调度，非按流量计费的 Wi-Fi 且电量充足时检查，有增量才上传。省电策略可能延后执行；读取服务不可用时跳过，手动操作优先。", 12f, muted), top = 6)
        val autoTime = settings.getInfo("autoLastRun").toLongOrNull()
        form.add(text(if (autoTime == null) "尚无自动检查记录" else "最近检查：${date(autoTime, true)}\n${settings.getInfo("autoLastResult")}", 12f, muted), top = 6)
        shell.add(ScrollView(this).apply { addView(form) }, height = 0, weight = 1f, top = 8)
    }

    private fun updateSettingsPage() {
        page = "settings-update"
        base("应用更新", back = true)
        val form = column()
        form.add(text("当前版本 ${BuildConfig.VERSION_NAME}", 14f, bold = true), top = 10)
        val proxy = Switch(this).apply {
            tag = "update-proxy"
            text = "使用国内 GitHub 代理"; textSize = 14f
            isChecked = settings.getInfo("updateProxy", "true") == "true"
            setOnCheckedChangeListener { _, checked ->
                settings.info("updateProxy", checked.toString())
                val release = activeUpdateRelease
                val status = activeUpdateStatus
                if (updateBusy && release != null && status != null && activeUpdateProxy != checked)
                    restartUpdateDownload(release, checked, status)
            }
        }
        form.add(proxy, height = dp(48), top = 8)
        form.add(text("手动检查新版本；启用代理后，检查和下载会依次尝试多个第三方代理。", 12f, muted), top = 6)
        val updateStatus = text("", 12f, muted)
        val updateButton = button("检查更新") {
            if (updateBusy) { toast("正在处理更新"); return@button }
            updateBusy = true
            val useProxy = proxy.isChecked
            updateStatus.text = "正在检查新版本…"
            updateWorker.execute {
                val result = runCatching { ReleaseClient().latest(useProxy) }
                runOnUiThread {
                    updateBusy = false
                    if (isFinishing || isDestroyed || page != "settings-update") return@runOnUiThread
                    result.onSuccess { release ->
                        if (!ReleaseClient.newer(release.version, BuildConfig.VERSION_NAME)) {
                            updateStatus.text = "当前已是最新版本（${BuildConfig.VERSION_NAME}）"
                        } else {
                            updateStatus.text = "发现新版本 ${release.version}"
                            AlertDialog.Builder(this).setTitle("发现新版本 ${release.version}")
                                .setMessage("当前版本 ${BuildConfig.VERSION_NAME}。点击更新后下载，并通过系统安装界面确认。")
                                .setNegativeButton("稍后", null)
                                .setPositiveButton("更新") { _, _ ->
                                    downloadUpdate(release, proxy.isChecked, updateStatus)
                                }.show()
                        }
                    }.onFailure { updateStatus.text = "检查更新失败：${it.message ?: "请稍后重试"}" }
                }
            }
        }.apply { tag = "check-update" }
        form.add(updateButton, top = 10)
        form.add(updateStatus, top = 6)
        shell.add(ScrollView(this).apply { addView(form) }, height = 0, weight = 1f, top = 8)
    }

    private fun accessSettingsPage() {
        page = "settings-access"
        base("读取授权", back = true)
        val form = column()
        form.add(text(if (BridgeClient.ready()) "读取服务已就绪" else "需要连接无线调试", 14f, bold = true), top = 10)
        form.add(text("每次手机开机后启动一次读取服务；服务运行期间可反复打开声桥，无需反复连接调试。可通过无线调试或电脑 USB 启动。", 12f, muted), top = 8)
        form.add(button("连接读取服务") { connectRecorder() }, top = 10)
        form.add(button("首次配对") { beginAdbPairing() }, top = 8)
        form.add(button("通过电脑 USB 启动") { showUsbStart() }, top = 8)
        form.add(text("声桥 ${BuildConfig.VERSION_NAME}  ·  仅同步到你配置的服务器\n凭据使用 Android Keystore 加密；不删除手机上的原始录音。", 11f, muted), top = 24)
        shell.add(ScrollView(this).apply { addView(form) }, height = 0, weight = 1f, top = 8)
    }

    private fun updateFile() = File(cacheDir, "updates/update.apk")

    private fun downloadUpdate(release: Release, useProxy: Boolean, status: TextView) {
        if (updateBusy) return
        updateBusy = true
        val generation = updateGeneration.incrementAndGet()
        activeUpdateRelease = release; activeUpdateStatus = status; activeUpdateProxy = useProxy
        status.text = "正在下载更新…"
        enqueueUpdateDownload(release, useProxy, status, generation)
    }

    private fun restartUpdateDownload(release: Release, useProxy: Boolean, status: TextView) {
        val generation = updateGeneration.incrementAndGet()
        activeUpdateClient?.cancel()
        activeUpdateProxy = useProxy
        status.text = "代理已切换，正在取消旧下载并重新开始…"
        enqueueUpdateDownload(release, useProxy, status, generation)
    }

    private fun enqueueUpdateDownload(release: Release, useProxy: Boolean, status: TextView, generation: Long) {
        updateWorker.execute {
            val result = runCatching {
                if (generation != updateGeneration.get()) throw java.io.InterruptedIOException("更新下载已取消")
                val file = updateFile()
                check(file.parentFile?.mkdirs() == true || file.parentFile?.isDirectory == true) { "无法创建下载目录" }
                val client = ReleaseClient()
                activeUpdateClient = client
                try {
                    if (generation != updateGeneration.get()) client.cancel()
                    client.download(release, useProxy, file) { done, total ->
                        val percent = (done * 100 / total).toInt()
                        runOnUiThread {
                            if (generation == updateGeneration.get() && !isDestroyed && page == "settings-update")
                                status.text = "正在下载更新：$percent%"
                        }
                    }
                    validateUpdate(file, release.version)
                } finally {
                    if (activeUpdateClient === client) activeUpdateClient = null
                }
            }
            runOnUiThread {
                if (generation != updateGeneration.get()) return@runOnUiThread
                updateBusy = false
                activeUpdateClient = null
                activeUpdateRelease = null; activeUpdateStatus = null; activeUpdateProxy = null
                if (isDestroyed || isFinishing) return@runOnUiThread
                result.onSuccess {
                    status.text = "下载并校验完成"
                    installUpdate()
                }.onFailure {
                    updateFile().delete()
                    status.text = "更新失败：${it.message ?: "请重新检查更新"}"
                }
            }
        }
    }

    private fun validateUpdate(file: File, expectedVersion: String? = null) {
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archive = packageManager.getPackageArchiveInfo(file.absolutePath, flags) ?: error("下载的文件不是有效的安装包")
        val installed = packageManager.getPackageInfo(packageName, flags)
        check(archive.packageName == packageName && archive.longVersionCode > installed.longVersionCode &&
            (expectedVersion == null || archive.versionName == expectedVersion)) { "安装包的应用或版本不匹配" }
        val installedSigners = installed.signingInfo?.apkContentsSigners?.map { it.toByteArray().toList() }?.toSet()
        val archiveSigners = archive.signingInfo?.apkContentsSigners?.map { it.toByteArray().toList() }?.toSet()
        check(!installedSigners.isNullOrEmpty() && installedSigners == archiveSigners) { "安装包签名与当前应用不一致" }
    }

    private fun installUpdate() {
        try {
            validateUpdate(updateFile())
            if (!packageManager.canRequestPackageInstalls()) {
                pendingUpdateInstall = true
                startActivityForResult(Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")), 102)
                return
            }
            pendingUpdateInstall = false
            val uri = FileProvider.getUriForFile(this, "$packageName.updates", updateFile())
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) { pendingUpdateInstall = false; toast("无法安装更新：${e.message}") }
    }

    @Deprecated("Android install permission settings return a result through the activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 102 && pendingUpdateInstall) {
            if (packageManager.canRequestPackageInstalls()) installUpdate()
            else { pendingUpdateInstall = false; toast("未允许安装应用，请授权后重新更新") }
        }
    }

    private fun connectRecorder() {
        if (BridgeClient.ready()) { toast("读取服务已连接"); resumePending(); return }
        toast("正在连接手机的无线调试服务")
        uiWorker.execute {
            val result = runCatching { BridgeClient.connect() }
            runOnUiThread {
                if (result.isSuccess) {
                    toast("读取服务已连接")
                    if (page == "home") refresh() else if (page == "settings-access") accessSettingsPage()
                    resumePending()
                } else {
                    AlertDialog.Builder(this).setTitle("连接失败")
                        .setMessage("请确认已开启无线调试且手机已连接 Wi-Fi。首次使用请先配对。\n\n${result.exceptionOrNull()?.message.orEmpty()}")
                        .setPositiveButton("首次配对") { _, _ -> beginAdbPairing() }
                        .setNegativeButton("稍后", null).show()
                }
            }
        }
    }

    private fun beginAdbPairing() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            toast("请允许通知后再次点击首次配对")
            return
        }
        AlertDialog.Builder(this).setTitle("首次配对")
            .setMessage("进入开发者选项后，打开「无线调试」→「使用配对码配对设备」。保持配对窗口打开，下拉并展开声桥配对通知，点击「输入配对码」，填入系统显示的六位数字。\n\n若通知没有展开箭头或输入按钮，请在系统「通知与状态栏」中将通知显示样式改为「Android」，配对完成后可自行改回。也可以使用「通过电脑 USB 启动」。\n\n配对成功后返回声桥，点击「连接读取服务」。")
            .setPositiveButton("打开开发者选项") { _, _ ->
                AdbPairingService.start(this)
                startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            }.setNegativeButton("取消", null).show()
    }
    private fun showUsbStart() {
        val command = BridgeClient.usbCommand()
        val content = text("手机连接电脑并允许 USB 调试，在电脑终端执行下面的命令。成功启动后可断开 USB；手机重启后需要再执行一次。\n\n$command", 13f)
        content.setTextIsSelectable(true)
        content.setPadding(dp(20), dp(10), dp(20), dp(10))
        AlertDialog.Builder(this).setTitle("通过 USB 启动读取服务")
            .setView(content)
            .setPositiveButton("复制命令") { _, _ ->
                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("声桥启动命令", command))
                toast("启动命令已复制")
            }.setNegativeButton("关闭", null).show()
    }
    private fun confirmDelete(r: Recording) {
        if (deleteInFlight) { toast("正在删除，请稍候"); return }
        if (Operation.scan.busy || Operation.sync.busy || Operation.transcribe.busy) { toast("请等待当前刷新、转写或同步结束后再删除"); return }
        val message = if (config.configured) {
            "将从声桥列表删除「${r.title}」，并一并删除远程 WebDAV / Obsidian 上已同步的对应文件。\n\n" +
                "不会删除手机录音机里的原始音频和转写记录；后续刷新时，除非该录音在手机中被重命名或转写/内容发生变化，否则不会再重新出现。"
        } else {
            "将从声桥列表删除「${r.title}」。\n\n" +
                "不会删除手机录音机里的原始音频和转写记录；后续刷新时，除非该录音在手机中被重命名或转写/内容发生变化，否则不会再重新出现。"
        }
        AlertDialog.Builder(this).setTitle("删除这条记录？")
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认删除") { _, _ -> performDelete(r) }
            .show()
    }

    private fun performDelete(r: Recording) {
        if (deleteInFlight) return
        if (Operation.scan.busy || Operation.sync.busy || Operation.transcribe.busy) { toast("请等待当前刷新、转写或同步结束后再删除"); return }
        deleteInFlight = true
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("正在删除")
            .setMessage(if (config.configured) "正在删除远程同步文件与本地记录…" else "正在删除本地记录…")
            .setCancelable(false)
            .show()
        val cancelled = AtomicBoolean(false)
        worker.execute {
            var deletedRemote = false
            val error = runCatching {
                val full = store.recording(r.id) ?: r
                val currentConfig = runCatching { settings.load() }.getOrDefault(config)
                if (currentConfig.configured) {
                    val network = getSystemService(ConnectivityManager::class.java)
                    val capabilities = network.getNetworkCapabilities(network.activeNetwork)
                    check(capabilities != null) { "网络未连接，未删除远程和本地记录" }
                    check(!currentConfig.wifiOnly || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        "已启用仅 Wi-Fi 同步，请连接 Wi-Fi 后重试删除"
                    }
                    val mark = store.mark(currentConfig.destination, full.id)
                    TransferGate.manual {
                        NetworkRetry.run(cancelled) {
                            val mainDav = WebDav(currentConfig, cancelled)
                            val obsidianDav = WebDav(currentConfig.obsidianConfig, cancelled)
                            activeDeleteAbort = { cancelled.set(true); mainDav.abort(); obsidianDav.abort() }
                            RemoteDelete.deleteRecording(full, mark, mainDav, obsidianDav, currentConfig.obsidianDestination)
                        }
                    }
                    deletedRemote = true
                }
                store.markDeleted(full)
                Operation.results = Operation.results - full.id
                Operation.transcribeResults = Operation.transcribeResults - full.id
                sendBroadcast(Intent("com.yuhuo.shengqiao.CHANGED").setPackage(packageName))
            }.exceptionOrNull()
            activeDeleteAbort = null
            runOnUiThread {
                deleteInFlight = false
                runCatching { progressDialog.dismiss() }
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (error == null) {
                    if (page == "detail" && detailId == r.id) {
                        audioPlayer?.release(); audioPlayer = null
                    }
                    cacheScan = null; listDirty = true
                    toast(if (deletedRemote) "已删除记录并清理远程文件" else "已删除记录")
                    if (page == "detail" && detailId == r.id) home() else refresh()
                } else {
                    AlertDialog.Builder(this).setTitle("删除失败")
                        .setMessage("远程或本地清理未完成，原有记录已保留。\n\n${error.message ?: error.javaClass.simpleName}")
                        .setPositiveButton("知道了", null).show()
                }
            }
        }
    }

    private fun confirmCleanupUnavailable() {
        if (deleteInFlight) { toast("正在清理，请稍候"); return }
        if (Operation.scan.busy || Operation.sync.busy || Operation.transcribe.busy) { toast("请等待当前刷新、转写或同步结束后再清理"); return }
        val targets = records.filter { !it.available }
        if (targets.isEmpty()) { toast("当前没有已失效记录"); return }
        val body = column().apply { setPadding(dp(22), dp(10), dp(22), dp(4)) }
        body.add(text(
            "共有 ${targets.size} 条记录的手机源文件已不存在，清理后将从声桥列表移除。\n\n" +
                "不会影响手机中其他录音；后续若从手机回收站恢复原录音，除非改名或转写/内容发生变化，否则不会再重新出现。",
            13f, ink
        ))
        var remoteCheckbox: CheckBox? = null
        if (config.configured) {
            remoteCheckbox = CheckBox(this).apply {
                text = "同时删除远程 WebDAV / Obsidian 上已同步的文件"
                textSize = 13f
                isChecked = true
            }
            body.add(remoteCheckbox, top = 12)
        }
        AlertDialog.Builder(this)
            .setTitle("清理 ${targets.size} 条已失效记录？")
            .setView(body)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认清理") { _, _ ->
                performBatchDelete(targets.map { it.id }, remoteCheckbox?.isChecked == true)
            }.show()
    }

    private fun performBatchDelete(ids: List<String>, deleteRemote: Boolean) {
        if (deleteInFlight || ids.isEmpty()) return
        if (Operation.scan.busy || Operation.sync.busy || Operation.transcribe.busy) { toast("请等待当前刷新、转写或同步结束后再清理"); return }
        deleteInFlight = true
        val cancelled = AtomicBoolean(false)
        val progressMessage = text("正在准备清理 ${ids.size} 条已失效记录…", 13f, ink).apply {
            setPadding(dp(22), dp(12), dp(22), dp(6))
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("正在清理已失效记录")
            .setView(progressMessage)
            .setCancelable(false)
            .setNegativeButton("停止") { _, _ ->
                cancelled.set(true)
                activeDeleteAbort?.invoke()
            }
            .show()
        worker.execute {
            var succeeded = 0
            var failed = 0
            var firstError = ""
            var indexWarning = ""
            var precheckError: String? = null
            try {
                val currentConfig = runCatching { settings.load() }.getOrDefault(config)
                val doRemote = deleteRemote && currentConfig.configured
                if (doRemote) {
                    val network = getSystemService(ConnectivityManager::class.java)
                    val capabilities = network.getNetworkCapabilities(network.activeNetwork)
                    check(capabilities != null) { "网络未连接，未执行远程和本地清理" }
                    check(!currentConfig.wifiOnly || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        "已启用仅 Wi-Fi 同步，请连接 Wi-Fi 后重试清理"
                    }
                }
                val remoteIndex = RemoteSyncIndex(deferWrites = true)
                val runBlock: () -> Unit = {
                    ids.forEachIndexed { index, id ->
                        if (cancelled.get()) return@forEachIndexed
                        runOnUiThread {
                            if (!isDestroyed && !isFinishing) {
                                progressMessage.text = "正在清理第 ${index + 1} / ${ids.size} 条…"
                            }
                        }
                        val itemError = runCatching {
                            val full = store.recording(id) ?: return@runCatching
                            if (doRemote) {
                                val mark = store.mark(currentConfig.destination, full.id)
                                NetworkRetry.run(cancelled) {
                                    val mainDav = WebDav(currentConfig, cancelled)
                                    val obsidianDav = WebDav(currentConfig.obsidianConfig, cancelled)
                                    activeDeleteAbort = { cancelled.set(true); mainDav.abort(); obsidianDav.abort() }
                                    RemoteDelete.deleteRecording(
                                        full, mark, mainDav, obsidianDav,
                                        currentConfig.obsidianDestination, remoteIndex
                                    )
                                }
                            }
                            store.markDeleted(full)
                            Operation.results = Operation.results - full.id
                            Operation.transcribeResults = Operation.transcribeResults - full.id
                        }.exceptionOrNull()
                        if (itemError == null) {
                            succeeded++
                        } else if (!cancelled.get()) {
                            failed++
                            if (firstError.isEmpty()) firstError = itemError.message ?: itemError.javaClass.simpleName
                        }
                    }
                    if (doRemote && remoteIndex.hasPendingChanges()) {
                        runCatching {
                            val flushCancel = AtomicBoolean(false)
                            val flushDav = WebDav(currentConfig, flushCancel)
                            remoteIndex.flush(flushDav)
                        }.onFailure {
                            indexWarning = "远程索引缓存未更新，下次同步会自动核对"
                        }
                    }
                }
                if (doRemote) TransferGate.manual(runBlock) else runBlock()
                if (succeeded > 0) sendBroadcast(Intent("com.yuhuo.shengqiao.CHANGED").setPackage(packageName))
            } catch (e: Exception) {
                precheckError = e.message ?: e.javaClass.simpleName
            }
            activeDeleteAbort = null
            runOnUiThread {
                deleteInFlight = false
                runCatching { progressDialog.dismiss() }
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (succeeded > 0) { cacheScan = null; listDirty = true; refresh() }
                when {
                    precheckError != null -> AlertDialog.Builder(this).setTitle("清理未开始")
                        .setMessage(precheckError)
                        .setPositiveButton("知道了", null).show()
                    failed > 0 -> AlertDialog.Builder(this).setTitle("批量清理部分完成")
                        .setMessage("已清理 $succeeded 条，失败 $failed 条（失败条目已保留）。" +
                            (if (indexWarning.isNotEmpty()) "\n$indexWarning" else "") +
                            "\n\n失败原因：$firstError")
                        .setPositiveButton("知道了", null).show()
                    cancelled.get() -> toast("已停止清理 · 已完成 $succeeded 条")
                    else -> toast("已清理 $succeeded 条已失效记录" +
                        (if (deleteRemote && config.configured) "并删除远程文件" else "") +
                        if (indexWarning.isNotEmpty()) "（$indexWarning）" else "")
                }
            }
        }
    }

    private fun start(action: String, id: String? = null, confirmed: Boolean = false) {
        if (action == "scan" && Operation.scan.busy) { toast("正在刷新录音"); return }
        if (action == "sync" && id == null && Operation.sync.busy) { toast("批量同步正在进行；可以在详情优先同步单条"); return }
        if (!BridgeClient.ready()) { pendingAction = action to id; connectRecorder(); return }
        if (action == "sync" && !config.configured) { serverSettingsPage(); toast("请先配置 WebDAV"); return }
        if (action == "sync" && id != null && !confirmed) {
            val r = store.recording(id)
            if (r != null) {
                val blocked = config.rules.rejection(r, manual = true)
                if (blocked != null) { toast(blocked); return }
                config.rules.rejection(r)?.let { reason ->
                    AlertDialog.Builder(this).setTitle("单独补传此条录音？")
                        .setMessage("${r.title} · $reason")
                        .setNegativeButton("取消", null).setPositiveButton("补传此条") { _, _ -> start(action, id, true) }.show()
                    return
                }
            }
        }
        if (action == "transcribe") {
            transcriptionConfig = runCatching { settings.loadTranscription() }.getOrDefault(transcriptionConfig)
            if (!transcriptionConfig.configured) { transcribeSettingsPage(); toast("请先配置远程转写 API"); return }
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        Operation.prepare(action, id)
        runCatching { startForegroundService(Intent(this, SyncService::class.java).setAction(action).apply { id?.let { putExtra("id", it) } }) }
            .onFailure {
                when (action) {
                    "scan" -> Operation.scan = Operation.scan.copy(starting = false)
                    "transcribe" -> {
                        Operation.transcribe = Operation.transcribe.copy(starting = false)
                        if (id != null) Operation.transcribeQueuedIds = Operation.transcribeQueuedIds - id
                        if (!Operation.transcribe.running) settings.info("transcribeInProgress", "false")
                    }
                    else -> {
                        Operation.sync = Operation.sync.copy(starting = false)
                        if (id != null) { Operation.queuedIds = Operation.queuedIds - id; Operation.manualIds = Operation.manualIds - id }
                    }
                }
                toast("启动失败：${it.message}")
            }
        if (id == null) home() else refreshDetail()
    }
    private fun showTaskLog() {
        val log = text(com.yuhuo.shengqiao.data.WebDavTrace(this, "task-diagnostic.log").read(), 12f).apply {
            setTextIsSelectable(true); setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        AlertDialog.Builder(this).setTitle("最近一次刷新 / 转写 / 同步日志")
            .setView(ScrollView(this).apply { addView(log) }).setPositiveButton("关闭", null).show()
    }
    private fun stop(action: String) { startService(Intent(this, SyncService::class.java).setAction("stop-$action")) }
    private fun resumePending() {
        val pending = pendingAction ?: return
        if (BridgeClient.ready()) {
            pendingAction = null
            start(pending.first, pending.second)
        }
    }
    private fun toast(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    private fun date(value: Long, time: Boolean = false): String {
        if (value <= 0) return "时间未知"
        val ms = if (value < 10_000_000_000L) value * 1000 else value
        return SimpleDateFormat(if (time) "yyyy/MM/dd HH:mm" else "yyyy/MM/dd", Locale.CHINA).format(Date(ms))
    }
    private fun bytes(value: Long): String = if (value >= 1024 * 1024) "%.1f MB".format(value / 1048576.0) else "%.0f KB".format(value / 1024.0)
    override fun onDestroy() {
        appearancePopup?.dismiss(); appearancePopup = null
        dropdownPopup?.dismiss(); dropdownPopup = null
        audioPlayer?.release(); audioPlayer = null
        updateGeneration.incrementAndGet(); activeUpdateClient?.cancel()
        unregisterReceiver(receiver)
        activeDeleteAbort?.invoke(); activeTest?.abort(); activeTranscribeTestAbort?.invoke(); activeModelStore?.abort()
        worker.shutdown(); uiWorker.shutdownNow(); updateWorker.shutdownNow(); store.close(); super.onDestroy()
    }
}
