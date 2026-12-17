package com.supafile.app.ui

import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.RemoteClient
import com.supafile.app.engine.Repo
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.FileIcons
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.util.UUID

/**
 * Remote & NAS browser fragment for WebDAV / WebDAVS (Nextcloud, ownCloud, Synology)
 * and FTP / FTPS servers — backed by Material 3 XML layouts and [AppExecutors.TaskScope].
 */
class RemoteFragment : Fragment() {

    private lateinit var pathLabel: TextView
    private lateinit var btnAddOrAction: MaterialButton
    private lateinit var recycler: RecyclerView
    private lateinit var emptyBox: View
    private lateinit var spinner: CircularProgressIndicator

    private var activeProfile: RemoteClient.MountProfile? = null
    private var currentRemotePath: String = "/"
    private val taskScope = AppExecutors.TaskScope()

    fun cancelPendingWork() {
        taskScope.cancelAll()
    }

    fun stepBack(): Boolean {
        val prof = activeProfile ?: return false
        if (currentRemotePath != "/") {
            val parent = currentRemotePath.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }
            openRemoteDirectory(prof, parent)
            return true
        }
        activeProfile = null
        showServersHome()
        return true
    }

    fun refresh() {
        val prof = activeProfile
        if (prof == null) showServersHome() else openRemoteDirectory(prof, currentRemotePath)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val root = inflater.inflate(R.layout.fragment_remote, container, false)
        pathLabel = root.findViewById(R.id.remote_path_label)
        btnAddOrAction = root.findViewById(R.id.btn_remote_action)
        recycler = root.findViewById(R.id.remote_recycler)
        emptyBox = root.findViewById(R.id.remote_empty_box)
        spinner = root.findViewById(R.id.remote_spinner)

        recycler.layoutManager = LinearLayoutManager(root.context)
        BottomChromeAutoHide.attach(this, recycler)
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        showServersHome()
    }

    override fun onDestroyView() {
        taskScope.cancelAll()
        super.onDestroyView()
    }

    private fun showServersHome() {
        if (!isAdded || view == null) return
        taskScope.cancelAll()
        val ctx = requireContext()
        val profiles = RemoteClient.listProfiles(ctx.applicationContext)
        (activity as? MainActivity)?.setScreenTitle(getString(R.string.nav_remote))
        pathLabel.text = getString(R.string.remote_saved_servers, profiles.size)
        btnAddOrAction.text = getString(R.string.remote_add_server)
        btnAddOrAction.setOnClickListener { showAddServerDialog(null) }
        spinner.visibility = View.GONE
        emptyBox.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE
        recycler.adapter = ProfilesAdapter(
            items = profiles,
            onOpen = { openRemoteDirectory(it, "/") },
            onMore = { showProfileActions(it) }
        )
    }

    private fun openRemoteDirectory(profile: RemoteClient.MountProfile, remotePath: String) {
        val act = activity as? MainActivity ?: return
        activeProfile = profile
        currentRemotePath = RemoteClient.normalizeRemotePath(remotePath)
        act.setScreenTitle(profile.title)
        pathLabel.text = "${profile.protocol.name} · $currentRemotePath"
        btnAddOrAction.text = getString(R.string.action_more)
        btnAddOrAction.setOnClickListener { showRemoteDirActions(profile) }
        emptyBox.visibility = View.GONE
        spinner.visibility = View.VISIBLE

        taskScope.launchIo(
            cancelPrevious = true,
            work = { RemoteClient.listDirectory(profile, currentRemotePath) },
            onUiResult = { res ->
                if (!isAdded || view == null) return@launchIo
                spinner.visibility = View.GONE
                res.onSuccess { list ->
                    recycler.adapter = EntriesAdapter(
                        items = list,
                        onTap = { entry ->
                            if (entry.isDirectory) {
                                openRemoteDirectory(profile, entry.remotePath)
                            } else {
                                streamAndOpenRemoteFile(profile, entry)
                            }
                        },
                        onMore = { entry -> showEntryActions(profile, entry) }
                    )
                }.onFailure { err ->
                    Notify.show(act, err.message ?: getString(R.string.remote_connect_failed), error = true)
                    if (currentRemotePath == "/") {
                        activeProfile = null
                        showServersHome()
                    }
                }
            }
        )
    }

    private fun showRemoteDirActions(profile: RemoteClient.MountProfile) {
        val act = activity as? MainActivity ?: return
        val entries = buildList {
            if (currentRemotePath != "/") {
                add(SheetMenu.Entry(getString(R.string.action_up), R.drawable.ic_up) {
                    stepBack()
                })
            }
            add(SheetMenu.Entry(getString(R.string.action_new_folder), R.drawable.ic_folder_new) {
                promptNewRemoteFolder(profile)
            })
            if (FileOps.clipboard.isNotEmpty()) {
                add(
                    SheetMenu.Entry(
                        getString(R.string.remote_upload_clipboard, FileOps.clipboard.size),
                        R.drawable.ic_paste
                    ) {
                        uploadClipboardToRemote(profile)
                    }
                )
            }
            add(SheetMenu.Entry(getString(R.string.remote_disconnect), R.drawable.ic_close) {
                activeProfile = null
                showServersHome()
            })
        }
        SheetMenu.show(act, "${profile.title} ($currentRemotePath)", entries)
    }

    private fun promptNewRemoteFolder(profile: RemoteClient.MountProfile) {
        val act = activity as? MainActivity ?: return
        DialogCard.input(
            context = act,
            title = getString(R.string.action_new_folder),
            hint = getString(R.string.hint_folder_name),
            action = "Create"
        ) { raw ->
            val clean = FileOps.sanitizeName(raw)
            if (clean.isNotEmpty()) {
                taskScope.launchIo(
                    work = { RemoteClient.createFolder(profile, currentRemotePath, clean) },
                    onUiResult = { r ->
                        if (!isAdded) return@launchIo
                        if (r.isSuccess) openRemoteDirectory(profile, currentRemotePath)
                        else Notify.show(act, r.exceptionOrNull()?.message ?: "Failed", error = true)
                    }
                )
            }
        }
    }

    private fun uploadClipboardToRemote(profile: RemoteClient.MountProfile) {
        val act = activity as? MainActivity ?: return
        val files = FileOps.clipboard.map { File(it.path) }.filter { it.isFile }
        if (files.isEmpty()) return
        val targetDir = currentRemotePath
        val task = act.startTask(
            title = getString(R.string.remote_uploading),
            iconRes = R.drawable.ic_cloud,
            indeterminate = false
        )
        AppExecutors.io {
            var uploaded = 0
            files.forEachIndexed { i, f ->
                if (task.cancelled.get()) return@forEachIndexed
                runCatching {
                    RemoteClient.uploadFile(profile, f, targetDir) { sent ->
                        val pct = if (f.length() > 0L) ((sent * 100L) / f.length()).toInt() else 50
                        task.update(pct, "${i + 1}/${files.size} · ${f.name}")
                    }
                    uploaded++
                }
            }
            task.finish()
            act.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                Notify.show(act, getString(R.string.remote_uploaded_count, uploaded), iconRes = R.drawable.ic_check)
                openRemoteDirectory(profile, targetDir)
            }
        }
    }

    private fun streamAndOpenRemoteFile(
        profile: RemoteClient.MountProfile,
        entry: RemoteClient.RemoteEntry
    ) {
        val act = activity as? MainActivity ?: return
        val cacheFolder = File(act.cacheDir, "remote_preview").apply { mkdirs() }
        val dest = File(cacheFolder, FileOps.sanitizeName(entry.name).ifEmpty { "remote_file" })
        val task = act.startTask(
            title = entry.name,
            iconRes = R.drawable.ic_download,
            indeterminate = entry.size <= 0L
        )
        AppExecutors.io {
            val res = runCatching {
                RemoteClient.downloadToFile(profile, entry.remotePath, dest) { got ->
                    if (entry.size > 0L) {
                        task.update(((got * 100L) / entry.size).toInt().coerceIn(0, 100), FileUtils.formatSize(got))
                    }
                }
            }
            task.finish()
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                res.onSuccess {
                    val item = FileItem.fromFile(dest)
                    if (!QuickView.openOrExternal(act, item)) {
                        Notify.show(act, getString(R.string.msg_no_app_can_open_this_file), error = true)
                    }
                }.onFailure { err ->
                    Notify.show(act, err.message ?: getString(R.string.remote_connect_failed), error = true)
                }
            }
        }
    }

    private fun showEntryActions(profile: RemoteClient.MountProfile, entry: RemoteClient.RemoteEntry) {
        val act = activity as? MainActivity ?: return
        val menu = buildList {
            if (!entry.isDirectory) {
                add(SheetMenu.Entry(getString(R.string.action_open), R.drawable.ic_open) {
                    streamAndOpenRemoteFile(profile, entry)
                })
                add(SheetMenu.Entry(getString(R.string.action_save_to_downloads), R.drawable.ic_download) {
                    val outDir = File(FileUtils.internalRoot(), "Download").apply { mkdirs() }
                    val dest = FileUtils.uniqueFile(File(outDir, FileOps.sanitizeName(entry.name).ifEmpty { "download" }))
                    val task = act.startTask(entry.name, R.drawable.ic_download, indeterminate = entry.size <= 0L)
                    val appCtx = act.applicationContext
                    AppExecutors.io {
                        val r = runCatching {
                            RemoteClient.downloadToFile(profile, entry.remotePath, dest) { got ->
                                if (entry.size > 0L) task.update(((got * 100L) / entry.size).toInt(), null)
                            }
                            Repo.indexDirectory(appCtx, outDir)
                        }
                        task.finish()
                        act.runOnUiThread {
                            if (r.isSuccess) {
                                Notify.show(
                                    context = act,
                                    message = getString(R.string.msg_saved_to_downloads, dest.name),
                                    actionLabel = getString(R.string.action_open),
                                    iconRes = R.drawable.ic_check
                                ) {
                                    act.openPathInBrowser(dest.absolutePath)
                                }
                            } else {
                                Notify.show(act, r.exceptionOrNull()?.message ?: "Download failed", error = true)
                            }
                        }
                    }
                })
            } else {
                add(SheetMenu.Entry(getString(R.string.action_open), R.drawable.ic_open) {
                    openRemoteDirectory(profile, entry.remotePath)
                })
            }
            add(SheetMenu.Entry(getString(R.string.action_delete), R.drawable.ic_delete) {
                DialogCard.confirm(
                    context = act,
                    title = getString(R.string.viewer_delete_sure, entry.name),
                    body = entry.remotePath,
                    action = getString(R.string.action_delete),
                    danger = true
                ) {
                    taskScope.launchIo(
                        work = { RemoteClient.deleteRemote(profile, entry) },
                        onUiResult = { r ->
                            if (!isAdded) return@launchIo
                            if (r.isSuccess) openRemoteDirectory(profile, currentRemotePath)
                            else Notify.show(act, r.exceptionOrNull()?.message ?: "Delete failed", error = true)
                        }
                    )
                }
            })
        }
        SheetMenu.show(act, entry.name, menu)
    }

    private fun showProfileActions(profile: RemoteClient.MountProfile) {
        val act = activity as? MainActivity ?: return
        SheetMenu.show(
            act,
            profile.title,
            listOf(
                SheetMenu.Entry(getString(R.string.action_open), R.drawable.ic_open) {
                    openRemoteDirectory(profile, "/")
                },
                SheetMenu.Entry(getString(R.string.action_edit_text), R.drawable.ic_edit) {
                    showAddServerDialog(profile)
                },
                SheetMenu.Entry(getString(R.string.action_delete), R.drawable.ic_delete) {
                    RemoteClient.deleteProfile(act.applicationContext, profile.id)
                    showServersHome()
                }
            )
        )
    }

    private fun showAddServerDialog(existing: RemoteClient.MountProfile?) {
        val act = activity as? MainActivity ?: return
        val panel = LayoutInflater.from(act).inflate(R.layout.dialog_remote_server, null)
        val dialog = DialogCard.custom(act, panel, keyboardCard = true) ?: return

        val chipGroup = panel.findViewById<ChipGroup>(R.id.chip_group_remote_proto)
        val chipWebdav = panel.findViewById<Chip>(R.id.chip_remote_webdav)
        val chipFtp = panel.findViewById<Chip>(R.id.chip_remote_ftp)
        val titleField = panel.findViewById<TextInputEditText>(R.id.edit_remote_title)
        val hostField = panel.findViewById<TextInputEditText>(R.id.edit_remote_host)
        val portField = panel.findViewById<TextInputEditText>(R.id.edit_remote_port)
        val pathField = panel.findViewById<TextInputEditText>(R.id.edit_remote_path)
        val userField = panel.findViewById<TextInputEditText>(R.id.edit_remote_user)
        val passField = panel.findViewById<TextInputEditText>(R.id.edit_remote_pass)
        val switchSecure = panel.findViewById<MaterialSwitch>(R.id.switch_remote_secure)
        val btnCancel = panel.findViewById<MaterialButton>(R.id.btn_remote_cancel)
        val btnSave = panel.findViewById<MaterialButton>(R.id.btn_remote_save)

        chipGroup.check(if (existing?.protocol == RemoteClient.Protocol.FTP) chipFtp.id else chipWebdav.id)
        titleField.setText(existing?.title.orEmpty())
        hostField.setText(existing?.host.orEmpty())
        portField.setText((existing?.port ?: 443).toString())
        pathField.setText(existing?.basePath ?: "/")
        userField.setText(existing?.username.orEmpty())
        passField.setText(existing?.password.orEmpty())
        switchSecure.isChecked = existing?.secure ?: true

        chipGroup.setOnCheckedStateChangeListener { _, ids ->
            val isFtp = ids.firstOrNull() == chipFtp.id
            if (existing == null) {
                portField.setText(if (isFtp) "21" else if (switchSecure.isChecked) "443" else "80")
            }
        }

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            val host = hostField.text?.toString()?.trim().orEmpty()
            if (host.isEmpty()) return@setOnClickListener
            val proto = if (chipGroup.checkedChipId == chipFtp.id) {
                RemoteClient.Protocol.FTP
            } else {
                RemoteClient.Protocol.WEBDAV
            }
            val defaultPort = if (proto == RemoteClient.Protocol.FTP) 21 else if (switchSecure.isChecked) 443 else 80
            val prof = RemoteClient.MountProfile(
                id = existing?.id ?: UUID.randomUUID().toString(),
                title = titleField.text?.toString()?.trim().orEmpty().ifEmpty { host },
                protocol = proto,
                host = host,
                port = portField.text?.toString()?.toIntOrNull() ?: defaultPort,
                basePath = pathField.text?.toString()?.trim().orEmpty().ifEmpty { "/" },
                username = userField.text?.toString()?.trim().orEmpty(),
                password = passField.text?.toString().orEmpty(),
                secure = switchSecure.isChecked
            )
            RemoteClient.saveProfile(act.applicationContext, prof)
            dialog.dismiss()
            openRemoteDirectory(prof, "/")
        }
    }

    private class RowVH(root: View) : RecyclerView.ViewHolder(root) {
        val icon: ImageView = root.findViewById(R.id.remote_row_icon)
        val title: TextView = root.findViewById(R.id.remote_row_title)
        val sub: TextView = root.findViewById(R.id.remote_row_sub)
        val more: ImageView = root.findViewById(R.id.remote_row_more)
    }

    private class ProfilesAdapter(
        private val items: List<RemoteClient.MountProfile>,
        private val onOpen: (RemoteClient.MountProfile) -> Unit,
        private val onMore: (RemoteClient.MountProfile) -> Unit
    ) : RecyclerView.Adapter<RowVH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_remote_row, parent, false)
            return RowVH(view).also { vh ->
                vh.icon.setImageResource(R.drawable.ic_cloud)
                vh.icon.setColorFilter(ThemeHelper.resolveColor(parent.context, "colorPrimary"))
                vh.title.setTypeface(vh.title.typeface, Typeface.BOLD)
            }
        }

        override fun onBindViewHolder(holder: RowVH, position: Int) {
            val p = items[position]
            holder.title.text = p.title
            holder.sub.text = "${p.protocol.name} · ${p.host}:${p.port}"
            holder.itemView.setOnClickListener { onOpen(p) }
            holder.more.setOnClickListener { onMore(p) }
        }

        override fun getItemCount(): Int = items.size
    }

    private class EntriesAdapter(
        private val items: List<RemoteClient.RemoteEntry>,
        private val onTap: (RemoteClient.RemoteEntry) -> Unit,
        private val onMore: (RemoteClient.RemoteEntry) -> Unit
    ) : RecyclerView.Adapter<RowVH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_remote_row, parent, false)
            return RowVH(view)
        }

        override fun onBindViewHolder(holder: RowVH, position: Int) {
            val e = items[position]
            val fake = FileItem(
                path = e.remotePath,
                name = e.name,
                isDirectory = e.isDirectory,
                size = e.size,
                lastModified = e.lastModified,
                extension = FileItem.extensionOf(e.name)
            )
            holder.icon.clearColorFilter()
            holder.icon.setImageResource(FileIcons.iconFor(fake))
            holder.title.text = e.name
            holder.sub.text = if (e.isDirectory) "Folder" else FileUtils.formatSize(e.size)
            holder.itemView.setOnClickListener { onTap(e) }
            holder.more.setOnClickListener { onMore(e) }
        }

        override fun getItemCount(): Int = items.size
    }
}

