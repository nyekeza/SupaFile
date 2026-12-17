package com.supafile.app.ui

import android.view.View
import android.view.ViewStub
import android.widget.ImageView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.FileTaskService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Extracted coordinator for [MainActivity]'s non-blocking task progress banner,
 * paired with [FileTaskService] so long Copy / Move / Extract / Compress jobs
 * keep running in a Foreground `Service` with a live system notification & Cancel action.
 */
class TaskProgressController(private val activity: MainActivity) {

    private var activeSession: FileTaskService.TaskSession? = null

    inner class Handle internal constructor(
        internal val session: FileTaskService.TaskSession,
        val cancelled: AtomicBoolean = session.cancelled
    ) {
        private val appCtx = activity.applicationContext
        private var lastUiUpdateMs = 0L

        fun update(percent: Int?, detail: String? = null, force: Boolean = false) {
            FileTaskService.updateProgress(appCtx, session, percent, detail, force)
            val now = System.currentTimeMillis()
            if (!force && now - lastUiUpdateMs < 90L) return
            lastUiUpdateMs = now
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || activeSession !== session) {
                    return@runOnUiThread
                }
                updateBanner(percent, detail)
            }
        }

        fun finish() {
            FileTaskService.finishSession(appCtx, session)
            activity.runOnUiThread {
                if (activeSession === session) {
                    val next = FileTaskService.currentActiveSession()
                    if (next != null) {
                        bindSessionToBanner(next)
                    } else {
                        activeSession = null
                        activity.findViewById<View>(R.id.task_progress_card)?.visibility = View.GONE
                    }
                }
            }
        }
    }

    fun start(
        title: String,
        iconRes: Int = R.drawable.ic_archive,
        initialDetail: String = "",
        cancellable: Boolean = true,
        indeterminate: Boolean = true
    ): Handle {
        val cancelFlag = AtomicBoolean(false)
        val session = FileTaskService.registerAndStart(
            context = activity,
            title = title,
            iconRes = iconRes,
            initialDetail = initialDetail,
            cancellable = cancellable,
            indeterminate = indeterminate,
            cancelled = cancelFlag
        )
        val handle = Handle(session, cancelFlag)
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) {
                bindSessionToBanner(session)
            }
        }
        return handle
    }

    /** Re-attaches the in-app progress banner on Activity recreation / resume if a task is running. */
    fun syncWithActiveService() {
        val live = FileTaskService.currentActiveSession()
        if (live != null) {
            bindSessionToBanner(live)
        } else if (activeSession != null) {
            activeSession = null
            activity.findViewById<View>(R.id.task_progress_card)?.visibility = View.GONE
        }
    }

    private fun bindSessionToBanner(session: FileTaskService.TaskSession) {
        activeSession = session
        val card = activity.findViewById<View>(R.id.task_progress_card)
            ?: activity.findViewById<ViewStub>(R.id.stub_task_progress)?.inflate()
            ?: return
        val icon = activity.findViewById<ImageView>(R.id.task_progress_icon)
        val titleView = activity.findViewById<TextView>(R.id.text_task_title)
        val pctView = activity.findViewById<TextView>(R.id.text_task_percent)
        val detailView = activity.findViewById<TextView>(R.id.text_task_detail)
        val cancelBtn = activity.findViewById<MaterialButton>(R.id.btn_task_cancel)
        val bar = activity.findViewById<LinearProgressIndicator>(R.id.task_progress_bar)

        icon?.setImageResource(session.iconRes)
        titleView?.text = session.title
        val curDetail = session.detail
        if (curDetail.isNotEmpty()) {
            detailView?.visibility = View.VISIBLE
            detailView?.text = curDetail
        } else {
            detailView?.visibility = View.GONE
        }

        fun renderCancelledState() {
            if (activeSession !== session || activity.isFinishing || activity.isDestroyed) return
            cancelBtn?.isEnabled = false
            detailView?.visibility = View.VISIBLE
            detailView?.text = activity.getString(R.string.task_cancelling)
        }

        session.onCancelledUi = ::renderCancelledState

        if (session.cancellable) {
            cancelBtn?.visibility = View.VISIBLE
            cancelBtn?.text = activity.getString(R.string.task_cancel)
            if (session.cancelled.get()) {
                renderCancelledState()
            } else {
                cancelBtn?.isEnabled = true
                cancelBtn?.setOnClickListener {
                    if (session.cancelled.compareAndSet(false, true)) {
                        renderCancelledState()
                        FileTaskService.updateProgress(
                            context = activity.applicationContext,
                            session = session,
                            percent = session.percent,
                            detail = activity.getString(R.string.task_cancelling),
                            force = true
                        )
                    }
                }
            }
        } else {
            cancelBtn?.visibility = View.GONE
        }

        val pct = session.percent
        if (bar != null) {
            bar.visibility = View.INVISIBLE
            if (session.indeterminate || pct == null) {
                bar.isIndeterminate = true
                pctView?.text = ""
            } else {
                val clamped = pct.coerceIn(0, 100)
                bar.isIndeterminate = false
                bar.progress = clamped
                pctView?.text = "$clamped%"
            }
            bar.visibility = View.VISIBLE
        }
        card.visibility = View.VISIBLE
    }

    private fun updateBanner(percent: Int?, detail: String?) {
        val pctView = activity.findViewById<TextView>(R.id.text_task_percent)
        val detailView = activity.findViewById<TextView>(R.id.text_task_detail)
        val bar = activity.findViewById<LinearProgressIndicator>(R.id.task_progress_bar)
        if (detail != null) {
            if (detail.isNotEmpty()) {
                detailView?.visibility = View.VISIBLE
                detailView?.text = detail
            } else {
                detailView?.visibility = View.GONE
            }
        }
        if (bar != null) {
            if (percent == null) {
                if (!bar.isIndeterminate) {
                    bar.visibility = View.INVISIBLE
                    bar.isIndeterminate = true
                    bar.visibility = View.VISIBLE
                }
                pctView?.text = ""
            } else {
                val clamped = percent.coerceIn(0, 100)
                if (bar.isIndeterminate) {
                    bar.visibility = View.INVISIBLE
                    bar.isIndeterminate = false
                    bar.visibility = View.VISIBLE
                }
                bar.setProgressCompat(clamped, true)
                pctView?.text = "$clamped%"
            }
        }
    }
}

