// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * Compact "My bike" card on the main screen: title (model · firmware) + chevron, then one row with
 * up to three key counters (range, odometer, trip) and an amber turn-signal pill. Hidden when the
 * dash has told us nothing yet. Tapping the card opens [BikeInfoActivity].
 */
class BikeInfoCardView(private val card: View, private val container: LinearLayout) {
    private val ctx: Context = container.context
    private val density = ctx.resources.displayMetrics.density

    private val title = TextView(ctx)
    private val values = LinearLayout(ctx)

    init {
        container.orientation = LinearLayout.VERTICAL
        container.removeAllViews()
        container.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        title.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(color(R.color.text_primary))
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        head.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(TextView(ctx).apply {
            text = "›"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(color(R.color.text_secondary))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        container.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        values.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        container.addView(values, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
    }

    fun render(t: BikeTelemetry) {
        card.visibility = if (t.isEmpty) View.GONE else View.VISIBLE
        if (t.isEmpty) return

        title.text = titleOf(ctx, t)

        values.removeAllViews()
        val cd = mutableListOf(title.text.toString())
        fun add(@androidx.annotation.StringRes label: Int, km: Int?) {
            if (km == null) return
            val v = ctx.getString(R.string.bike_info_km, km)
            values.addView(stat(ctx.getString(label), v),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            cd += "${ctx.getString(label)} $v"
        }
        add(R.string.bike_info_range, t.rangeKm)
        add(R.string.bike_info_odometer, t.odometerKm)
        add(R.string.bike_info_trip, t.tripKm)
        if (t.turnSignal?.on == true) {
            values.addView(pill(signalLabel(ctx, t.turnSignal!!.side)),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
            cd += ctx.getString(R.string.bike_info_turn_signal_on_cd)
        }
        values.visibility = if (values.childCount == 0) View.GONE else View.VISIBLE
        cd += ctx.getString(R.string.bike_info_open_cd)
        card.contentDescription = cd.joinToString(", ")
    }

    private fun stat(label: String, value: String) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(ctx).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(color(R.color.text_secondary))
            maxLines = 1
        })
        addView(TextView(ctx).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(color(R.color.text_primary))
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
        })
    }

    private fun pill(text: String) = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(color(R.color.bg))
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(8), dp(3), dp(8), dp(3))
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(color(R.color.status_busy))
        }
    }

    private fun color(res: Int) = ContextCompat.getColor(ctx, res)

    private fun dp(v: Int) = (v * density + 0.5f).toInt()

    companion object {
        /** "800CGD · v10.0.1", or the model / firmware alone, else "My bike". */
        fun titleOf(ctx: Context, t: BikeTelemetry): String {
            val fw = t.firmware?.takeIf { it.isNotBlank() }?.let { if (it.startsWith("v", true)) it else "v$it" }
            val parts = listOfNotNull(t.model?.takeIf { it.isNotBlank() }, fw)
            return if (parts.isEmpty()) ctx.getString(R.string.bike_info_title) else parts.joinToString(" · ")
        }
    }
}

/** Short pill / row label for a turn signal: "◀ Left", "Right ▶", "⚠ Hazard" or plain "Turn signal". */
fun signalLabel(ctx: android.content.Context, side: SignalSide): String = when (side) {
    SignalSide.LEFT -> ctx.getString(R.string.bike_info_signal_left)
    SignalSide.RIGHT -> ctx.getString(R.string.bike_info_signal_right)
    SignalSide.HAZARD -> ctx.getString(R.string.bike_info_signal_hazard)
    SignalSide.UNKNOWN -> ctx.getString(R.string.bike_info_turn_signal)
}
