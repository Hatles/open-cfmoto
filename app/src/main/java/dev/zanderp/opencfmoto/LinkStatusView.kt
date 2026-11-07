// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * Collapsible link-status block of the main status card.
 *
 * Collapsed (default): one compact row — overall dot, "Links 5/6 up", one tiny dot per link and a
 * chevron. Tapping the row expands a compact list (dot · label — state · detail). The expanded
 * state survives re-renders and app restarts (SharedPreferences).
 */
class LinkStatusView(private val container: LinearLayout) {
    private val ctx: Context = container.context
    private val density = ctx.resources.displayMetrics.density
    private var expanded = loadExpanded()
    private var last: List<LinkStatus> = emptyList()

    private val summaryDot = View(ctx)
    private val summaryText = TextView(ctx)
    private val miniDots = LinearLayout(ctx)
    private val chevron = TextView(ctx)
    private val summaryRow = LinearLayout(ctx)
    private val list = LinearLayout(ctx)

    init {
        container.orientation = LinearLayout.VERTICAL
        container.removeAllViews()

        summaryRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(32)
            isClickable = true
            isFocusable = true
            background = selectableBackground()
            setOnClickListener { toggle() }
        }
        summaryRow.addView(summaryDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) })
        summaryText.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(color(R.color.text_primary))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        summaryRow.addView(summaryText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        miniDots.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        summaryRow.addView(miniDots, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
        chevron.apply {
            text = "▾"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(color(R.color.text_secondary))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        summaryRow.addView(chevron, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        container.addView(summaryRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        list.orientation = LinearLayout.VERTICAL
        container.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
    }

    fun render(links: List<LinkStatus>) {
        last = links
        container.visibility = if (links.isEmpty()) View.GONE else View.VISIBLE
        if (links.isEmpty()) return

        val up = links.count { it.state == LinkState.UP }
        val overall = overallState(links)
        summaryDot.background = dot(stateColor(overall))
        summaryText.text = ctx.getString(R.string.link_summary, up, links.size)

        miniDots.removeAllViews()
        for (link in links) {
            miniDots.addView(View(ctx).apply { background = dot(stateColor(link.state)) },
                LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginStart = dp(4) })
        }

        val states = links.joinToString(", ") { "${label(it)} ${stateLabel(it.state)}" }
        val action = ctx.getString(if (expanded) R.string.link_action_collapse else R.string.link_action_expand)
        summaryRow.contentDescription = ctx.getString(R.string.link_summary_cd, up, links.size, states, action)
        chevron.rotation = if (expanded) 180f else 0f
        miniDots.visibility = if (expanded) View.INVISIBLE else View.VISIBLE

        list.removeAllViews()
        list.visibility = if (expanded) View.VISIBLE else View.GONE
        if (expanded) links.forEach { list.addView(item(it)) }
    }

    private fun toggle() {
        expanded = !expanded
        saveExpanded(expanded)
        (container.parent as? ViewGroup)?.let {
            TransitionManager.beginDelayedTransition(it, AutoTransition().setDuration(180))
        }
        render(last)
    }

    private fun item(link: LinkStatus): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(26)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            isClickable = true
            isFocusable = true
            background = selectableBackground()
        }
        row.addView(View(ctx).apply { background = dot(stateColor(link.state)) },
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
        val head = TextView(ctx).apply {
            text = ctx.getString(R.string.link_item, label(link), stateLabel(link.state))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(color(R.color.text_primary))
            maxLines = 1
        }
        row.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (link.detail.isNotBlank()) {
            row.addView(TextView(ctx).apply {
                text = " · ${link.detail}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(color(R.color.text_secondary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val extra = if (link.detail.isNotBlank()) " — ${link.detail}" else ""
        row.contentDescription = "${label(link)}, ${stateLabel(link.state)}$extra"
        row.setOnClickListener {
            val secs = ((System.currentTimeMillis() - link.since) / 1000).coerceAtLeast(0)
            Toast.makeText(
                ctx,
                ctx.getString(R.string.link_detail_toast, label(link), stateLabel(link.state), secs.toString(), extra),
                Toast.LENGTH_SHORT,
            ).show()
        }
        return row
    }

    private fun label(link: LinkStatus) = ctx.getString(link.kind.labelRes)

    private fun stateLabel(state: LinkState): String = ctx.getString(
        when (state) {
            LinkState.UP -> R.string.link_state_up
            LinkState.CONNECTING -> R.string.link_state_connecting
            LinkState.ERROR -> R.string.link_state_error
            LinkState.DOWN -> R.string.link_state_down
        },
    )

    private fun stateColor(state: LinkState) = color(
        when (state) {
            LinkState.UP -> R.color.status_live
            LinkState.CONNECTING -> R.color.status_busy
            LinkState.ERROR -> R.color.status_error
            LinkState.DOWN -> R.color.status_idle
        },
    )

    private fun color(res: Int) = ContextCompat.getColor(ctx, res)

    private fun dot(c: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(c)
    }

    private fun selectableBackground() = TypedValue().let { tv ->
        ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        ContextCompat.getDrawable(ctx, tv.resourceId)
    }

    private fun dp(v: Int) = (v * density + 0.5f).toInt()

    private fun loadExpanded(): Boolean = try {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_EXPANDED, false)
    } catch (_: Exception) {
        false
    }

    private fun saveExpanded(v: Boolean) {
        try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_EXPANDED, v).apply()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val PREFS = "link_status_ui"
        private const val KEY_EXPANDED = "expanded"

        /** Worst relevant state: any ERROR → ERROR; all UP → UP; all DOWN → DOWN; otherwise CONNECTING. */
        fun overallState(links: List<LinkStatus>): LinkState = when {
            links.any { it.state == LinkState.ERROR } -> LinkState.ERROR
            links.all { it.state == LinkState.UP } -> LinkState.UP
            links.all { it.state == LinkState.DOWN } -> LinkState.DOWN
            else -> LinkState.CONNECTING
        }
    }
}
