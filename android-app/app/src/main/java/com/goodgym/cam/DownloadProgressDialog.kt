package com.goodgym.cam

import android.app.Activity
import android.app.AlertDialog
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.Locale

/** 下载进度弹窗：AlertDialog + ProgressBar，替代已废弃的 ProgressDialog。 */
class DownloadProgressDialog(private val activity: Activity) {

    private val message = TextView(activity).apply {
        text = "准备中…"
        textSize = 13f
    }

    private val bar = ProgressBar(
        activity, null, android.R.attr.progressBarStyleHorizontal
    ).apply {
        max = 100
    }

    private val dialog: AlertDialog

    init {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
            addView(message)
            addView(
                bar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12) }
            )
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("正在下载更新")
            .setView(content)
            .setCancelable(true)
            .create()
        dialog.setCanceledOnTouchOutside(true)
    }

    fun setOnCancelListener(listener: () -> Unit) {
        dialog.setOnCancelListener { listener() }
    }

    fun show() {
        dialog.show()
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }

    fun update(percent: Int, speedBps: Long) {
        if (percent >= 0) bar.progress = percent
        val speedMb = speedBps / 1024.0 / 1024.0
        message.text = String.format(Locale.US, "%.1f MB/s", speedMb) +
            if (percent >= 0) " · $percent%" else ""
    }

    private fun dp(value: Int) =
        (value * activity.resources.displayMetrics.density).toInt()
}
