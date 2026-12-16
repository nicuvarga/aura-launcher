package tv.aura.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Meniu din sticla (in locul dialogurilor de sistem), dupa liquidglass.dev:
 * un panou transparent care refracta ce e in spate (<lg-panel>: refractie 24, bezel 0,3,
 * franja 0,1, reflexie 0,5, alb 14%) si butoane-pastila de sticla (<lg-button>) care cresc
 * la focus si se turtesc la apasare, apoi revin cu un resort.
 */
class GlassMenuView(
    ctx: Context,
    private val dp: (Int) -> Int,
    private val backdrop: GlassBackdrop
) : FrameLayout(ctx) {

    private val density = ctx.resources.displayMetrics.density
    private val panel = LinearLayout(ctx)
    private val title = TextView(ctx)
    private val list = LinearLayout(ctx)
    private val glassViews = ArrayList<View>()
    private var restoreFocus: View? = null
    private val ease = PathInterpolator(0.23f, 1f, 0.32f, 1f)

    val isOpen: Boolean get() = visibility == VISIBLE

    /** Apelat la inchidere, inainte ca focusul sa revina unde era. */
    var onClosed: (() -> Unit)? = null

    init {
        visibility = GONE
        isClickable = true // nu lasa clicurile sa treaca la ce e dedesubt
        // o umbrire usoara a ecranului, ca meniul sa fie lizibil
        setBackgroundColor(Color.argb(70, 0, 0, 0))

        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(dp(22), dp(18), dp(22), dp(18))
        panel.clipChildren = false
        panel.clipToPadding = false
        panel.background = GlassTileDrawable(
            dp(28).toFloat(), density, panel, backdrop
        ) { _ ->
            GlassOpticsParams(
                refraction = 24f, bezel = 0.3f, chroma = 0.1f, specular = 0.5f, specularWidth = 2f,
                tint = Color.argb(14, 255, 255, 255)
            )
        }
        glassViews.add(panel)

        title.textSize = 15f
        title.setTextColor(Color.argb(220, 255, 255, 255))
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.setPadding(dp(8), 0, dp(8), dp(12))
        panel.addView(title)

        list.orientation = LinearLayout.VERTICAL
        list.clipChildren = false
        list.clipToPadding = false
        val scroll = ScrollView(ctx)
        scroll.clipChildren = false
        scroll.clipToPadding = false
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(list)
        panel.addView(scroll)

        addView(panel, LayoutParams(dp(380), LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    /** Redesenat de fiecare data cand se reface copia fundalului. */
    fun refresh() {
        if (!isOpen) return
        for (v in glassViews) v.invalidate()
    }

    fun show(heading: String, items: List<String>, onPick: (Int) -> Unit) {
        restoreFocus = rootView.findFocus()
        title.text = heading
        list.removeAllViews()
        glassViews.retainAll(listOf(panel))
        items.forEachIndexed { i, label -> list.addView(button(label) { close(); onPick(i) }) }

        visibility = VISIBLE
        alpha = 0f
        panel.scaleX = 0.92f
        panel.scaleY = 0.92f
        animate().alpha(1f).setDuration(200).start()
        panel.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(OvershootInterpolator(1.4f))
            .setUpdateListener { refresh() }.start()
        list.getChildAt(0)?.requestFocus()
    }

    fun close() {
        if (!isOpen) return
        animate().alpha(0f).setDuration(160).withEndAction { visibility = GONE }.start()
        panel.animate().scaleX(0.95f).scaleY(0.95f).setDuration(160).setInterpolator(ease)
            .setUpdateListener { refresh() }.start()
        onClosed?.invoke()
        restoreFocus?.requestFocus()
        restoreFocus = null
    }

    private fun button(label: String, onClick: () -> Unit): View {
        val b = TextView(context)
        b.text = label
        b.textSize = 16f
        b.setTextColor(Color.WHITE)
        b.gravity = Gravity.CENTER_VERTICAL
        b.setPadding(dp(20), 0, dp(20), 0)
        b.isFocusable = true
        b.setShadowLayer(4f, 0f, 1f, Color.argb(120, 0, 0, 0))
        val glass = GlassTileDrawable(dp(22).toFloat(), density, b, backdrop) { f ->
                        // butonul sta peste panoul de sticla: fara refractie (copia fundalului nu contine panoul,
            // iar marginea arata altceva decat e in spate -> clipire la focus). Capsula limpede,
            // muchie stralucitoare si luciu sus, ca butoanele liquid glass.
            GlassOpticsParams(
                refraction = 0f, bezel = 0.9f, chroma = 0f, specular = 0.75f + 0.25f * f,
                specularWidth = 1.6f + 0.8f * f, tint = Color.argb((4 + 26 * f).roundToInt(), 255, 255, 255),
                gloss = 0.14f + 0.10f * f, refract = false
            )
        }
        b.background = glass
        glassViews.add(b)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
        lp.topMargin = dp(5)
        lp.bottomMargin = dp(5)
        b.layoutParams = lp

        b.setOnFocusChangeListener { _, has ->
            val a = android.animation.ValueAnimator.ofFloat(glass.focus, if (has) 1f else 0f)
            a.duration = 200
            a.interpolator = ease
            a.addUpdateListener { glass.focus = it.animatedValue as Float }
            a.start()
            b.animate().scaleX(if (has) 1.04f else 1f).scaleY(if (has) 1.04f else 1f)
                .setDuration(220).setInterpolator(if (has) PathInterpolator(0.25f, 1.25f, 0.4f, 1f) else ease).start()
        }
        b.setOnKeyListener { _, keyCode, event ->
            val ok = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
            if (ok && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                // apasare: pastila se lateste si se turteste
                b.animate().scaleX(1.08f).scaleY(0.92f).setDuration(100).setInterpolator(ease).start()
            } else if (ok && event.action == KeyEvent.ACTION_UP) {
                b.animate().scaleX(1.04f).scaleY(1.04f).setDuration(300).setInterpolator(OvershootInterpolator(2.2f)).start()
            }
            false
        }
        b.setOnClickListener { onClick() }
        return b
    }
}
