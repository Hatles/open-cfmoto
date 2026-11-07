// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

/**
 * Everything the dash told us about the bike (identity, counters, speed, live state) plus the
 * per-link status. Only rows with data are shown.
 *
 * [BikeTelemetryBus] has a single listener: this screen takes it in [onResume] and drops it in
 * [onPause]; MainActivity re-takes it in its own onResume.
 */
class BikeInfoActivity : AppCompatActivity() {

    private lateinit var sections: LinearLayout
    private lateinit var empty: TextView
    private lateinit var updated: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val density by lazy { resources.displayMetrics.density }

    private val tick = object : Runnable {
        override fun run() {
            render(BikeTelemetryBus.current)
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_bike_info)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.bike_info_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        sections = findViewById(R.id.bike_info_sections)
        empty = findViewById(R.id.bike_info_empty)
        updated = findViewById(R.id.bike_info_updated)
        findViewById<MaterialButton>(R.id.btn_bike_info_done).setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        BikeTelemetryBus.listener = { t -> runOnUiThread { render(t) } }
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        BikeTelemetryBus.listener = null
        super.onPause()
    }

    private fun render(t: BikeTelemetry) {
        if (isFinishing || isDestroyed) return
        sections.removeAllViews()
        empty.visibility = if (t.isEmpty) View.VISIBLE else View.GONE

        if (!t.isEmpty) {
            findViewById<TextView>(R.id.bike_info_header).text = BikeInfoCardView.titleOf(this, t)

            section(R.string.bike_info_section_identity, listOfNotNull(
                t.model?.let { row(R.string.bike_info_model, it) },
                t.firmware?.let { fw ->
                    row(R.string.bike_info_firmware, fw + (t.firmwareDate?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""))
                },
                t.serial?.let { row(R.string.bike_info_serial, it) },
            ))
            section(R.string.bike_info_section_counters, listOfNotNull(
                t.odometerKm?.let { row(R.string.bike_info_odometer, km(it)) },
                t.tripKm?.let { row(R.string.bike_info_trip, km(it)) },
                t.rangeKm?.let { row(R.string.bike_info_range, km(it)) },
                t.fuelLevel?.let { row(R.string.bike_info_fuel, it.toString()) },
                t.tirePressure?.let { row(R.string.bike_info_tire_pressure, if (it == 0) "—" else it.toString()) },
            ))
            section(R.string.bike_info_section_speed, listOfNotNull(
                t.speedKmh?.let { row(R.string.bike_info_speed_current, kmh(it)) },
                t.maxSpeedKmh?.let { row(R.string.bike_info_speed_max, kmh(it)) },
                t.avgSpeedKmh?.let { row(R.string.bike_info_speed_avg, kmh(it)) },
            ))
            section(R.string.bike_info_section_state, listOfNotNull(
                t.turnSignal?.let { ts ->
                    val state = getString(if (ts.on) R.string.bike_info_on else R.string.bike_info_off)
                    val value = if (ts.on) "${signalLabel(this, ts.side)} · $state" else state
                    row(R.string.bike_info_turn_signal, getString(R.string.bike_info_turn_signal_value, value, ts.code),
                        if (ts.on) R.color.status_busy else null)
                },
            ))
        } else {
            findViewById<TextView>(R.id.bike_info_header).setText(R.string.bike_info_title)
        }

        section(R.string.bike_info_section_links, LinkStatusBus.snapshot().map { linkRow(it) })

        if (!t.isEmpty && t.updatedAt > 0L) {
            val secs = ((System.currentTimeMillis() - t.updatedAt) / 1000).coerceAtLeast(0)
            updated.text = getString(R.string.bike_info_updated_ago, secs)
            updated.visibility = View.VISIBLE
        } else {
            updated.visibility = View.GONE
        }
    }

    private fun km(v: Int) = getString(R.string.bike_info_km, v)
    private fun kmh(v: Int) = getString(R.string.bike_info_kmh, v)

    private fun section(@StringRes title: Int, rows: List<View>) {
        if (rows.isEmpty()) return
        sections.addView(TextView(this).apply {
            setText(title)
            isAllCaps = true
            letterSpacing = 0.06f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(color(R.color.text_secondary))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16); bottomMargin = dp(6); marginStart = dp(4)
        })
        val card = MaterialCardView(this, null, com.google.android.material.R.attr.materialCardViewElevatedStyle).apply {
            radius = dp(18).toFloat()
            setCardBackgroundColor(color(R.color.surface))
            setContentPadding(dp(14), dp(8), dp(14), dp(8))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rows.forEachIndexed { i, r ->
            if (i > 0) col.addView(View(this).apply { setBackgroundColor(color(R.color.outline)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            col.addView(r)
        }
        card.addView(col)
        sections.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun row(@StringRes label: Int, value: String, valueColor: Int? = null): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(36)
        }
        row.addView(TextView(this).apply {
            setText(label)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(color(R.color.text_secondary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(color(valueColor ?: R.color.text_primary))
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.END
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        row.contentDescription = "${getString(label)}: $value"
        return row
    }

    private fun linkRow(link: LinkStatus): View {
        val label = getString(link.kind.labelRes)
        val state = getString(
            when (link.state) {
                LinkState.UP -> R.string.link_state_up
                LinkState.CONNECTING -> R.string.link_state_connecting
                LinkState.ERROR -> R.string.link_state_error
                LinkState.DOWN -> R.string.link_state_down
            },
        )
        val dotColor = color(
            when (link.state) {
                LinkState.UP -> R.color.status_live
                LinkState.CONNECTING -> R.color.status_busy
                LinkState.ERROR -> R.color.status_error
                LinkState.DOWN -> R.color.status_idle
            },
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(36)
        }
        row.addView(View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(dotColor) }
        }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(10) })
        row.addView(TextView(this).apply {
            text = getString(R.string.link_item, label, state)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(color(R.color.text_primary))
            maxLines = 1
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (link.detail.isNotBlank()) {
            row.addView(TextView(this).apply {
                text = link.detail
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(color(R.color.text_secondary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        }
        row.contentDescription = "$label, $state" + if (link.detail.isNotBlank()) " — ${link.detail}" else ""
        return row
    }

    private fun color(res: Int) = ContextCompat.getColor(this, res)

    private fun dp(v: Int) = (v * density + 0.5f).toInt()

    companion object {
        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, BikeInfoActivity::class.java))
        }
    }
}
