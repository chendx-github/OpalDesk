package io.github.lengsukq.opalcast.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.*
import io.github.lengsukq.opalcast.R
import io.github.lengsukq.opalcast.net.BackgroundDevicePool

class RemoteTransfersActivity : Activity() {
    private lateinit var list: ListView
    private var rows = emptyList<RemoteTransferOverview.Row>()
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() { render(); handler.postDelayed(this,1000) }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pal=OpalCastTheme.resolve(this)
        val root=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(16,16,16,16)
            setBackgroundColor(pal.bgCanvas)
        }
        root.addView(TextView(this).apply {
            text=getString(R.string.remote_files_all_tasks); textSize=22f;setTextColor(pal.inkPrimary)
        })
        root.addView(TextView(this).apply {
            text=getString(R.string.remote_files_all_hint);setTextColor(pal.inkSecondary)
        })
        list=ListView(this)
        root.addView(list,LinearLayout.LayoutParams(-1,0,1f))
        list.setOnItemClickListener { _,_,pos,_ ->
            val row=rows.getOrNull(pos) ?: return@setOnItemClickListener
            if(row.state=="completed" || row.state=="active") return@setOnItemClickListener
            val online=BackgroundDevicePool.fileTarget(row.fingerprint)
            val host=online?.host ?: row.host
            val port=online?.port ?: row.port
            if(host.isBlank() || port !in 1..65535) {
                Toast.makeText(this,R.string.remote_files_offline,Toast.LENGTH_SHORT).show()
                return@setOnItemClickListener
            }
            startActivity(Intent(this,RemoteFilesActivity::class.java).apply {
                putExtra("host",host);putExtra("port",port)
                putExtra("name",online?.name ?: row.device);putExtra("fingerprint",row.fingerprint)
                putExtra("jobId",row.id)
                data=Uri.parse("opalcast-files://device/${row.fingerprint}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
            })
        }
        setContentView(root)
    }
    override fun onStart() { super.onStart();handler.post(refresh) }
    override fun onStop() { handler.removeCallbacks(refresh);super.onStop() }
    private fun render() {
        val latest=RemoteTransferOverview.rows(this)
        if(rows==latest && list.adapter!=null) return
        val top=list.firstVisiblePosition
        val y=list.getChildAt(0)?.top ?: 0
        rows=latest
        list.adapter=ArrayAdapter(this,android.R.layout.simple_list_item_1,rows.map { row ->
            val state=when(row.state) {
                "active" -> R.string.remote_files_working
                "ready" -> R.string.remote_files_task_ready
                "completed" -> R.string.remote_files_task_completed
                "failed" -> R.string.remote_files_failed
                "interrupted" -> R.string.remote_files_task_interrupted
                else -> R.string.remote_files_task_queued
            }
            val direction=if(row.kind=="upload") "↑" else "↓"
            val progress=if(row.progress.total>0) " · ${row.progress.bytes}/${row.progress.total}" else ""
            "$direction ${row.name}\n${row.device} · ${getString(state)}$progress"
        })
        if(rows.isNotEmpty()) list.setSelectionFromTop(top.coerceAtMost(rows.lastIndex),y)
    }
}
