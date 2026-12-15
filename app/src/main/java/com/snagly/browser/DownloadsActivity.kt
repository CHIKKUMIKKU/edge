package com.snagly.browser

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch

class DownloadsActivity : AppCompatActivity() {
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111827"))
            fitsSystemWindows = true
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 16, 24, 16)
        }
        bar.addView(TextView(this).apply {
            text = "Downloads"; textSize = 20f; setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        bar.addView(Button(this).apply {
            text = "Clear finished"
            setOnClickListener { DownloadCenter.clearFinished() }
        })
        root.addView(bar)
        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DownloadsActivity)
            adapter = this@DownloadsActivity.adapter
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(rv)
        setContentView(root)
        lifecycleScope.launch {
            DownloadCenter.jobs.collect { adapter.submit(it.reversed()) }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        private var data: List<DlJob> = emptyList()
        fun submit(l: List<DlJob>) { data = l; notifyDataSetChanged() }

        inner class VH(val box: LinearLayout, val title: TextView, val sub: TextView, val bar: ProgressBar,
                       val a1: Button, val a2: Button) : RecyclerView.ViewHolder(box)

        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val c = p.context
            val box = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 20, 32, 20)
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val title = TextView(c).apply { setTextColor(Color.WHITE); textSize = 15f; maxLines = 2 }
            val sub = TextView(c).apply { setTextColor(Color.parseColor("#9CA3AF")); textSize = 12f }
            val bar = ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
            val row = LinearLayout(c).apply { gravity = Gravity.END }
            val a1 = Button(c); val a2 = Button(c)
            row.addView(a1); row.addView(a2)
            box.addView(title); box.addView(sub); box.addView(bar); box.addView(row)
            return VH(box, title, sub, bar, a1, a2)
        }

        override fun getItemCount() = data.size

        override fun onBindViewHolder(h: VH, i: Int) {
            val j = data[i]
            h.title.text = j.title.ifBlank { j.pageUrl }
            val stateText = when (j.state) {
                St.RESOLVING -> "Detecting resolutions…"
                St.QUEUED -> "Waiting…"
                St.DOWNLOADING -> "Downloading ${(j.progress * 100).toInt()}%"
                St.MERGING -> j.message
                St.DONE -> "Done"
                St.FAILED -> "Failed: ${j.message}"
                St.CANCELED -> "Canceled"
            }
            h.sub.text = listOf(j.label, stateText).filter { it.isNotEmpty() }.joinToString(" · ")
            h.bar.visibility = if (j.active) View.VISIBLE else View.GONE
            h.bar.isIndeterminate = j.state == St.RESOLVING || j.state == St.QUEUED || j.state == St.MERGING
            h.bar.progress = (j.progress * 1000).toInt()
            h.a2.text = "Remove"; h.a2.setOnClickListener { DownloadCenter.remove(j.id) }
            when {
                j.active -> { h.a1.text = "Cancel"; h.a1.setOnClickListener { DownloadCenter.cancel(j.id) } }
                j.state == St.DONE -> { h.a1.text = "Open"; h.a1.setOnClickListener { open(j) } }
                else -> { h.a1.text = "Retry"; h.a1.setOnClickListener { DownloadCenter.retry(j.id) } }
            }
        }
    }

    private fun open(j: DlJob) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(j.resultUri), "video/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            Toast.makeText(this, "No video player found", Toast.LENGTH_SHORT).show()
        }
    }
}
