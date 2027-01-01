package com.chrisnewman.videophotorip

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView

/* The look of the app: colours and the few controls it is made of. */

object Palette {
    val canvas = Color.parseColor("#07080B")
    val surface = Color.parseColor("#14161D")
    val raised = Color.parseColor("#232734")
    val line = Color.parseColor("#2F3444")
    val text = Color.parseColor("#F3F5FA")
    val muted = Color.parseColor("#A6ADBF")
    val disabled = Color.parseColor("#6C7385")
    val accent = Color.parseColor("#7C9BFF")
    val brand = intArrayOf(Color.parseColor("#6A5CFF"), Color.parseColor("#3B7BFF"))  // as in the icon
    val gold = Color.parseColor("#FFC93C")
}

fun Context.dp(v: Int) = Math.round(v * resources.displayMetrics.density)

fun shape(color: Int, radius: Float) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
}

private val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

private fun ripple(content: Drawable?, mask: Drawable) =
    RippleDrawable(ColorStateList.valueOf(Color.argb(60, 255, 255, 255)), content, mask)

/** Dims a whole control while it can't be used. */
fun View.enable(on: Boolean) {
    isEnabled = on
    alpha = if (on) 1f else 0.4f
}

fun Context.textLabel(size: Float = 14f, color: Int = Palette.muted, bold: Boolean = false) = TextView(this).apply {
    textSize = size
    setTextColor(color)
    if (bold) typeface = medium
}

/** A wide button with an icon and a word. [primary] is for the one main action of a page. */
fun Context.pillButton(text: String, icon: Int, primary: Boolean, action: () -> Unit) = LinearLayout(this).apply {
    val radius = dp(28).toFloat()
    val fill = if (primary) GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, Palette.brand).apply { cornerRadius = radius }
               else shape(Palette.raised, radius)
    background = ripple(fill, shape(Color.WHITE, radius))
    gravity = Gravity.CENTER
    minimumHeight = dp(56)
    setPadding(dp(20), 0, dp(24), 0)
    addView(ImageView(context).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
    }, LinearLayout.LayoutParams(dp(24), dp(24)))
    addView(textLabel(16f, Color.WHITE, bold = true).apply {
        this.text = text
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(10), 0, 0, 0)
    })
    contentDescription = text
    accessibilityDelegate = asButton
    isFocusable = true
    setOnClickListener {
        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        action()
    }
}

fun LinearLayout.setPillText(text: String) {
    (getChildAt(1) as TextView).text = text
    contentDescription = text
}

private val asButton = object : View.AccessibilityDelegate() {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.className = "android.widget.Button"
    }
}

/** A round icon button. */
fun Context.iconButton(icon: Int, name: String, size: Int = 48, fill: Int? = null, tint: Int = Palette.text,
                       action: () -> Unit) = ImageButton(this).apply {
    val round = dp(size).toFloat()
    background = ripple(fill?.let { shape(it, round) }, shape(Color.WHITE, round))
    setImageResource(icon)
    imageTintList = ColorStateList.valueOf(tint)
    scaleType = ImageView.ScaleType.CENTER
    contentDescription = name
    tooltipText = name
    minimumWidth = dp(size)
    minimumHeight = dp(size)
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    setOnClickListener {
        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        action()
    }
}

/** A titled row of choices, of which one is always selected. */
class Choices(context: Context, title: String, private val names: List<String>, initial: Int,
              private val changed: () -> Unit) : LinearLayout(context) {
    private val options = ArrayList<RadioButton>()
    var selected = initial
        private set

    init {
        gravity = Gravity.CENTER_VERTICAL
        addView(context.textLabel(14f, Palette.text, bold = true).apply { text = title },
            LayoutParams(context.dp(60), WRAP_CONTENT))
        val track = LinearLayout(context).apply {
            background = shape(Palette.raised, context.dp(22).toFloat())
            setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
        }
        for ((i, name) in names.withIndex()) {
            val option = RadioButton(context).apply {
                text = name
                contentDescription = "$title: $name"
                buttonDrawable = null
                gravity = Gravity.CENTER
                typeface = medium
                textSize = 14f
                maxLines = 1
                minimumHeight = context.dp(40)
                setPadding(context.dp(4), 0, context.dp(4), 0)
                setOnClickListener {
                    if (selected != i) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        select(i)
                        changed()
                    }
                }
            }
            options += option
            track.addView(option, LayoutParams(0, WRAP_CONTENT, 1f))
        }
        addView(track, LayoutParams(0, WRAP_CONTENT, 1f))
        select(initial)
    }

    /** Select without calling back. */
    fun select(index: Int) {
        selected = index
        for ((i, option) in options.withIndex()) {
            val on = i == index
            val round = context.dp(18).toFloat()
            option.isChecked = on
            option.background = ripple(if (on) shape(Palette.brand[1], round) else null, shape(Color.WHITE, round))
            option.setTextColor(if (on) Color.WHITE else Palette.muted)
        }
    }
}

/** A row in which the views keep their own size, unless given a weight. */
fun Context.row(vararg views: Pair<View, Float>) = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL
    for ((v, weight) in views) {
        val own = v.layoutParams
        addView(v, LinearLayout.LayoutParams(if (weight > 0) 0 else own?.width ?: WRAP_CONTENT, own?.height ?: WRAP_CONTENT, weight))
    }
}

fun LinearLayout.stack(view: View, top: Int = 0) =
    addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(top) })
