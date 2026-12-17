package com.amitmerchant.nightclockalwayson

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatRadioButton
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var clockText: TextView
    private lateinit var dateText: TextView
    private lateinit var clockWrapper: ViewGroup
    private lateinit var iconContainer: View
    private lateinit var rootLayout: ViewGroup
    private lateinit var infoIcon: ImageView
    private lateinit var settingsIcon: ImageView
    private lateinit var orientationListener: OrientationEventListener

    private val mainHandler = Handler(Looper.getMainLooper())
    private val clockPrefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    private val calendar: Calendar = Calendar.getInstance()
    private val fontMetricsBuffer = Paint.FontMetrics()
    private val clockMeasurePaint = Paint()
    private val dateMeasurePaint = Paint()

    private var timeFormat: SimpleDateFormat? = null
    private var monthYearFormat: SimpleDateFormat? = null
    private var cachedUse24Hour: Boolean = false
    private var cachedShowDate: Boolean = true
    private var cachedFontSizePref: String = FONT_SIZE_SMALL
    private var lastFormattedDayKey: Int = -1
    private var isReceiverRegistered: Boolean = false
    private var hasRotatedToLandscape: Boolean = false

    // Memoized layout inputs to skip redundant font-size binary searches
    private var lastSizedWidth: Int = -1
    private var lastSizedHeight: Int = -1
    private var lastSizedFontPref: String? = null
    private var lastSizedShowDate: Boolean? = null
    private var lastSized24Hour: Boolean? = null

    companion object {
        const val PREFS_NAME = "clock_settings"
        const val KEY_CLOCK_COLOR = "clock_color"
        const val KEY_SHOW_DATE = "show_date"
        const val KEY_FONT_SIZE = "font_size"
        const val KEY_24_HOUR_FORMAT = "use24HourFormat"
        const val FONT_SIZE_SMALL = "small"
        const val FONT_SIZE_MEDIUM = "medium"
        const val FONT_SIZE_LARGE = "large"
        private const val IDLE_TIMEOUT_MS = 5_000L
        private const val DRIFT_INTERVAL_MS = 5 * 60 * 1_000L
        private const val STATE_ROTATED_TO_LANDSCAPE = "state_rotated_to_landscape"
    }

    private val timeTickReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_TIMEZONE_CHANGED -> {
                    calendar.timeZone = TimeZone.getDefault()
                    timeFormat = null
                    monthYearFormat = null
                    lastFormattedDayKey = -1
                }
                Intent.ACTION_TIME_CHANGED -> {
                    lastFormattedDayKey = -1
                }
            }
            refreshClockDisplay()
        }
    }

    private val driftRunnable = object : Runnable {
        override fun run() {
            applyPixelDrift()
            mainHandler.postDelayed(this, DRIFT_INTERVAL_MS)
        }
    }

    private val idleRunnable = Runnable {
        if (::infoIcon.isInitialized && ::settingsIcon.isInitialized) {
            infoIcon.animate().cancel()
            infoIcon.animate()
                .alpha(0f)
                .setDuration(500)
                .withEndAction { infoIcon.visibility = View.GONE }
                .start()

            settingsIcon.animate().cancel()
            settingsIcon.animate()
                .alpha(0f)
                .setDuration(500)
                .withEndAction { settingsIcon.visibility = View.GONE }
                .start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        hasRotatedToLandscape = savedInstanceState?.getBoolean(STATE_ROTATED_TO_LANDSCAPE, false) ?: false

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        // Eliminate redundant window background overdraw since rootLayout paints #000000
        window.setBackgroundDrawable(null)
        configureImmersiveMode()

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return

                // Keep landscape as the default orientation on launch; only switch to portrait
                // after the user has actively rotated through a landscape orientation.
                if (orientation in 60..140) {
                    hasRotatedToLandscape = true
                    if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                    }
                } else if (orientation in 220..300) {
                    hasRotatedToLandscape = true
                    if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
                } else if (hasRotatedToLandscape && (orientation in 310..360 || orientation in 0..50)) {
                    if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    }
                }
            }
        }

        infoIcon = findViewById(R.id.infoIcon)
        infoIcon.setOnClickListener { showInfoDialog() }

        settingsIcon = findViewById(R.id.settingsIcon)
        settingsIcon.setOnClickListener { showSettingsDialog() }

        clockText = findViewById(R.id.clockText)
        dateText = findViewById(R.id.dateText)
        clockWrapper = findViewById(R.id.clockWrapper)
        iconContainer = findViewById(R.id.iconContainer)
        rootLayout = findViewById(R.id.rootLayout)

        rootLayout.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val widthChanged = (right - left) != (oldRight - oldLeft)
            val heightChanged = (bottom - top) != (oldBottom - oldTop)
            if (widthChanged || heightChanged) {
                updateFontSizes()
            }
        }

        applyClockSettings()
    }

    override fun onStart() {
        super.onStart()
        registerTimeTickReceiver()
        lastFormattedDayKey = -1
        refreshClockDisplay()
        mainHandler.removeCallbacks(driftRunnable)
        mainHandler.postDelayed(driftRunnable, DRIFT_INTERVAL_MS)
        resetIdleTimer()
    }

    override fun onResume() {
        super.onResume()
        configureImmersiveMode()
        if (::orientationListener.isInitialized && orientationListener.canDetectOrientation()) {
            orientationListener.enable()
        }
    }

    override fun onPause() {
        if (::orientationListener.isInitialized) {
            orientationListener.disable()
        }
        super.onPause()
    }

    override fun onStop() {
        unregisterTimeTickReceiver()
        mainHandler.removeCallbacks(driftRunnable)
        mainHandler.removeCallbacks(idleRunnable)
        if (::infoIcon.isInitialized) infoIcon.animate().cancel()
        if (::settingsIcon.isInitialized) settingsIcon.animate().cancel()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ROTATED_TO_LANDSCAPE, hasRotatedToLandscape)
    }

    @Suppress("DEPRECATION")
    private fun configureImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN
            )
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    private fun registerTimeTickReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(timeTickReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(timeTickReceiver, filter)
        }
        isReceiverRegistered = true
    }

    private fun unregisterTimeTickReceiver() {
        if (!isReceiverRegistered) return
        try {
            unregisterReceiver(timeTickReceiver)
        } catch (_: IllegalArgumentException) {
            // Receiver already unregistered
        }
        isReceiverRegistered = false
    }

    private fun applyPixelDrift() {
        // Use GPU translation instead of MarginLayoutParams to avoid full view re-layout
        val driftX = (-5..5).random().toFloat()
        val driftY = (-5..5).random().toFloat()
        clockText.translationX = driftX
        clockText.translationY = driftY
        dateText.translationX = (-5..5).random().toFloat()
        dateText.translationY = (-5..5).random().toFloat()
    }

    private fun refreshClockDisplay() {
        calendar.timeInMillis = System.currentTimeMillis()
        val currentTime = getTimeFormatter().format(calendar.time)
        if (!TextUtils.equals(clockText.text, currentTime)) {
            clockText.text = currentTime
        }

        if (cachedShowDate) {
            val dayKey = calendar.get(Calendar.YEAR) * 1000 + calendar.get(Calendar.DAY_OF_YEAR)
            if (dayKey != lastFormattedDayKey) {
                lastFormattedDayKey = dayKey
                val formattedDate = getFormattedDate(calendar)
                if (!TextUtils.equals(dateText.text, formattedDate)) {
                    dateText.text = formattedDate
                }
            }
        }
    }

    private fun getTimeFormatter(): SimpleDateFormat {
        val existing = timeFormat
        if (existing != null) return existing
        return SimpleDateFormat(
            if (cachedUse24Hour) "HH:mm" else "hh:mm a",
            Locale.getDefault()
        ).also { timeFormat = it }
    }

    private fun getMonthYearFormatter(): SimpleDateFormat {
        val existing = monthYearFormat
        if (existing != null) return existing
        return SimpleDateFormat("MMM, yyyy", Locale.getDefault()).also { monthYearFormat = it }
    }

    private fun getFormattedDate(cal: Calendar): String {
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val suffix = when {
            day in 11..13 -> "th"
            day % 10 == 1 -> "st"
            day % 10 == 2 -> "nd"
            day % 10 == 3 -> "rd"
            else -> "th"
        }
        return "$day$suffix ${getMonthYearFormatter().format(cal.time)}"
    }

    private fun showInfoDialog() {
        val titleView = TextView(this).apply {
            text = "Night Clock (Always On)"
            setPadding(50, 40, 50, 20)
            textSize = 20f
            setTextColor(Color.BLACK)
            setTypeface(null, Typeface.BOLD)
        }

        val dialog = AlertDialog.Builder(this, R.style.AlertDialogTheme)
            .setCustomTitle(titleView)
            .setMessage(
                Html.fromHtml(
                    """
                <font color='#000000'>
                A minimal, distraction-free clock for your bedside.<br><br>
                ✨ Developed by <b><a href='https://amitmerchant.com'>Amit Merchant</a></b><br><br>
                ☕ <a href='https://buymeacoffee.com/amitmerchant'>Buy Me a Coffee</a><br><br>
                ⭐️ <a href='https://play.google.com/store/apps/details?id=com.amitmerchant.nightclockalwayson'>Rate this app</a><br><br>
                👨‍💻 <a href='https://github.com/amitmerchant1990/night-clock'>Source Code</a><br><br>
                </font>
                """.trimIndent(),
                    Html.FROM_HTML_MODE_LEGACY
                )
            )
            .setPositiveButton("Close", null)
            .create()

        dialog.show()

        dialog.findViewById<TextView>(android.R.id.message)?.let { messageView ->
            messageView.movementMethod = LinkMovementMethod.getInstance()
            messageView.setTextColor(Color.BLACK)
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(Color.BLACK)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (::infoIcon.isInitialized && ::settingsIcon.isInitialized) {
            if (infoIcon.visibility != View.VISIBLE || settingsIcon.visibility != View.VISIBLE) {
                infoIcon.animate().cancel()
                infoIcon.alpha = 0f
                infoIcon.visibility = View.VISIBLE
                infoIcon.animate().alpha(1f).setDuration(300).start()

                settingsIcon.animate().cancel()
                settingsIcon.alpha = 0f
                settingsIcon.visibility = View.VISIBLE
                settingsIcon.animate().alpha(1f).setDuration(300).start()
            }
            resetIdleTimer()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun resetIdleTimer() {
        mainHandler.removeCallbacks(idleRunnable)
        mainHandler.postDelayed(idleRunnable, IDLE_TIMEOUT_MS)
    }

    private fun showSettingsDialog() {
        val currentColor = clockPrefs.getInt(KEY_CLOCK_COLOR, Color.GREEN)
        val currentFontSize = clockPrefs.getString(KEY_FONT_SIZE, FONT_SIZE_SMALL) ?: FONT_SIZE_SMALL
        val showDate = clockPrefs.getBoolean(KEY_SHOW_DATE, true)

        val dialogView = layoutInflater.inflate(R.layout.dialog_settings, null)

        val radioGroup = dialogView.findViewById<RadioGroup>(R.id.colorOptions)
        val fontSizeLabel = dialogView.findViewById<TextView>(R.id.fontSizeLabel)
        val fontSizeRadioGroup = dialogView.findViewById<RadioGroup>(R.id.fontSizeOptions)
        val showDateCheckbox = dialogView.findViewById<CheckBox>(R.id.showDateCheckbox)
        val use24HourFormatCheckbox = dialogView.findViewById<CheckBox>(R.id.use24HourFormatCheckbox)
        use24HourFormatCheckbox.isChecked = clockPrefs.getBoolean(KEY_24_HOUR_FORMAT, false)

        when (currentColor) {
            Color.GREEN -> radioGroup.check(R.id.radioGreen)
            Color.MAGENTA -> radioGroup.check(R.id.radioPink)
            Color.YELLOW -> radioGroup.check(R.id.radioYellow)
            Color.WHITE -> radioGroup.check(R.id.radioWhite)
        }

        when (currentFontSize) {
            FONT_SIZE_MEDIUM -> fontSizeRadioGroup.check(R.id.radioSizeMedium)
            FONT_SIZE_LARGE -> fontSizeRadioGroup.check(R.id.radioSizeLarge)
            else -> fontSizeRadioGroup.check(R.id.radioSizeSmall)
        }

        showDateCheckbox.isChecked = showDate

        val titleView = TextView(this).apply {
            text = "Settings"
            setPadding(50, 40, 50, 20)
            textSize = 20f
            setTextColor(Color.BLACK)
            setTypeface(null, Typeface.BOLD)
        }

        val dialog = AlertDialog.Builder(this, R.style.AlertDialogTheme)
            .setCustomTitle(titleView)
            .setView(dialogView)
            .setPositiveButton("Save") { _, _ ->
                val selectedColor = when (radioGroup.checkedRadioButtonId) {
                    R.id.radioGreen -> Color.GREEN
                    R.id.radioPink -> Color.MAGENTA
                    R.id.radioYellow -> Color.YELLOW
                    R.id.radioWhite -> Color.WHITE
                    else -> Color.GREEN
                }

                val selectedFontSize = when (fontSizeRadioGroup.checkedRadioButtonId) {
                    R.id.radioSizeMedium -> FONT_SIZE_MEDIUM
                    R.id.radioSizeLarge -> FONT_SIZE_LARGE
                    else -> FONT_SIZE_SMALL
                }

                clockPrefs.edit()
                    .putInt(KEY_CLOCK_COLOR, selectedColor)
                    .putString(KEY_FONT_SIZE, selectedFontSize)
                    .putBoolean(KEY_SHOW_DATE, showDateCheckbox.isChecked)
                    .putBoolean(KEY_24_HOUR_FORMAT, use24HourFormatCheckbox.isChecked)
                    .apply()

                applyClockSettings()
            }
            .setNegativeButton("Cancel", null)
            .create()

        dialog.show()

        val colorStateList = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked)
            ),
            intArrayOf(Color.BLACK, Color.BLACK)
        )

        val alertTitleId = resources.getIdentifier("alertTitle", "id", "android")
        dialog.findViewById<TextView>(alertTitleId)?.setTextColor(Color.BLACK)
        fontSizeLabel.setTextColor(Color.BLACK)

        styleRadioGroup(radioGroup, colorStateList)
        styleRadioGroup(fontSizeRadioGroup, colorStateList)

        showDateCheckbox.setTextColor(Color.BLACK)
        use24HourFormatCheckbox.setTextColor(Color.BLACK)

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(Color.BLACK)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.BLACK)

        if (showDateCheckbox is AppCompatCheckBox) {
            showDateCheckbox.buttonTintList = colorStateList
            use24HourFormatCheckbox.buttonTintList = colorStateList
        }
    }

    private fun styleRadioGroup(group: RadioGroup, tintList: ColorStateList) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is RadioButton) {
                child.setTextColor(Color.BLACK)
            }
            if (child is AppCompatRadioButton) {
                child.buttonTintList = tintList
            }
        }
    }

    private fun applyClockSettings() {
        val selectedColor = clockPrefs.getInt(KEY_CLOCK_COLOR, Color.GREEN)
        val new24Hour = clockPrefs.getBoolean(KEY_24_HOUR_FORMAT, false)
        if (new24Hour != cachedUse24Hour) {
            cachedUse24Hour = new24Hour
            timeFormat = null
        }
        cachedShowDate = clockPrefs.getBoolean(KEY_SHOW_DATE, true)
        cachedFontSizePref = clockPrefs.getString(KEY_FONT_SIZE, FONT_SIZE_SMALL) ?: FONT_SIZE_SMALL

        clockText.setTextColor(selectedColor)
        dateText.setTextColor(selectedColor)
        infoIcon.setColorFilter(selectedColor)
        settingsIcon.setColorFilter(selectedColor)

        val targetVisibility = if (cachedShowDate) View.VISIBLE else View.GONE
        if (dateText.visibility != targetVisibility) {
            dateText.visibility = targetVisibility
        }
        if (cachedShowDate) {
            lastFormattedDayKey = -1
        }

        refreshClockDisplay()
        updateFontSizes()
    }

    private fun updateFontSizes() {
        val rootWidth = rootLayout.width
        val rootHeight = rootLayout.height
        if (rootWidth <= 0 || rootHeight <= 0) {
            rootLayout.post { updateFontSizes() }
            return
        }

        if (rootWidth == lastSizedWidth &&
            rootHeight == lastSizedHeight &&
            cachedFontSizePref == lastSizedFontPref &&
            cachedShowDate == lastSizedShowDate &&
            cachedUse24Hour == lastSized24Hour
        ) {
            return
        }

        lastSizedWidth = rootWidth
        lastSizedHeight = rootHeight
        lastSizedFontPref = cachedFontSizePref
        lastSizedShowDate = cachedShowDate
        lastSized24Hour = cachedUse24Hour

        val metrics = resources.displayMetrics
        val density = metrics.density
        val isLandscape = rootWidth > rootHeight

        // Scale the baseline "small" size slightly for very narrow mobile screens or large tablets
        val shortestSideDp = minOf(rootWidth, rootHeight) / density
        val screenScale = (shortestSideDp / 400f).coerceIn(0.82f, 1.55f)
        val baseSmallClockSp = (if (isLandscape) 100f else 64f) * screenScale
        val desiredSmallClockPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, baseSmallClockSp, metrics)

        val driftBufferPx = 12f
        val availableWidth = (rootWidth - clockWrapper.paddingLeft - clockWrapper.paddingRight - driftBufferPx) * 0.94f
        val topIconsReservePx = if (iconContainer.height > 0) {
            iconContainer.height + (32f * density)
        } else {
            72f * density
        }
        val availableHeight = minOf(
            rootHeight - clockWrapper.paddingTop - clockWrapper.paddingBottom - driftBufferPx - topIconsReservePx,
            rootHeight * 0.72f
        ).coerceAtLeast(rootHeight * 0.45f)

        val minClockPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 24f, metrics)
        val dateSpacingPx = 8f * density

        clockMeasurePaint.set(clockText.paint)
        dateMeasurePaint.set(dateText.paint)
        val sampleClock = if (cachedUse24Hour) "88:88" else "88:88 PM"
        val currentClock = clockText.text?.toString().orEmpty()

        var low = minClockPx
        var high = availableHeight.coerceAtLeast(minClockPx)
        repeat(16) {
            val mid = (low + high) * 0.5f
            clockMeasurePaint.textSize = mid
            val measuredWidth = maxOf(
                clockMeasurePaint.measureText(sampleClock),
                if (currentClock.isNotEmpty()) clockMeasurePaint.measureText(currentClock) else 0f
            )
            clockMeasurePaint.getFontMetrics(fontMetricsBuffer)
            val clockLineHeight = fontMetricsBuffer.descent - fontMetricsBuffer.ascent

            val dateHeight = if (cachedShowDate) {
                dateMeasurePaint.textSize = mid * 0.40f
                dateMeasurePaint.getFontMetrics(fontMetricsBuffer)
                (fontMetricsBuffer.descent - fontMetricsBuffer.ascent) + dateSpacingPx
            } else {
                0f
            }

            if (measuredWidth <= availableWidth && (clockLineHeight + dateHeight) <= availableHeight) {
                low = mid
            } else {
                high = mid
            }
        }

        val maxFitClockPx = low
        val smallClockPx = minOf(desiredSmallClockPx, maxFitClockPx * 0.78f).coerceAtLeast(minClockPx)
        val largeClockPx = maxOf(smallClockPx, maxFitClockPx)
        val mediumClockPx = smallClockPx + (largeClockPx - smallClockPx) * 0.5f

        val targetClockPx = when (cachedFontSizePref) {
            FONT_SIZE_MEDIUM -> mediumClockPx
            FONT_SIZE_LARGE -> largeClockPx
            else -> smallClockPx
        }

        var targetDatePx = targetClockPx * 0.40f
        if (cachedShowDate) {
            val sampleDate = "28th Sept, 2026"
            val currentDate = dateText.text?.toString().orEmpty()
            dateMeasurePaint.textSize = targetDatePx
            val dateWidth = maxOf(
                dateMeasurePaint.measureText(sampleDate),
                if (currentDate.isNotEmpty()) dateMeasurePaint.measureText(currentDate) else 0f
            )
            if (dateWidth > availableWidth && dateWidth > 0f) {
                targetDatePx *= (availableWidth / dateWidth)
            }
        }

        if (abs(clockText.textSize - targetClockPx) > 0.5f) {
            clockText.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetClockPx)
        }
        if (abs(dateText.textSize - targetDatePx) > 0.5f) {
            dateText.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetDatePx)
        }
    }
}