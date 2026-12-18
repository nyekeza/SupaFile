package com.supafile.app.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.supafile.app.model.FileItem
import com.supafile.app.util.ThemeHelper
import com.supafile.app.util.AppPrefs
import java.io.File

/** Details-only viewer for trashed files without a built-in preview. */
class TrashDetailsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this, AppPrefs(this))
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra("path") ?: run { finish(); return }
        val file = File(path)
        if (!file.isFile) { finish(); return }
        val base = FileItem.fromFile(file)
        val item = base.copy(name = com.supafile.app.engine.FileOps.parseNativeTrashName(file.name)?.second ?: base.name)
        if (!TrashViewerActions.contains(this, item)) { finish(); return }
        val root = FrameLayout(this)
        val body = TextView(this).apply {
            text = QuickView.describe(this@TrashDetailsActivity, item, 0L)
            textSize = 16f
            val d = resources.displayMetrics.density
            setPadding((20*d).toInt(), (96*d).toInt(), (20*d).toInt(), (20*d).toInt())
        }
        root.addView(body)
        setContentView(root)
        val chrome = ViewerChrome.attach(this, root, item.name)
        TrashViewerActions.attach(chrome, this, item)
    }

    companion object {
        fun open(activity: Activity, item: FileItem) {
            activity.startActivity(Intent(activity, TrashDetailsActivity::class.java).putExtra("path", item.path))
        }
    }
}
