package com.supafile.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.card.MaterialCardView
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.VaultManager
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.BiometricAuth
import com.supafile.app.util.ExternalOpen
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Full-screen swipeable image viewer backed by [ViewPager2].
 * Preserves the exact album, category, or folder order from which the photo was opened.
 */
class ImageViewer : AppCompatActivity() {

    private lateinit var pager: ViewPager2
    private lateinit var title: TextView
    private lateinit var adapter: PhotoAdapter
    private val photos = mutableListOf<FileItem>()
    private var vaultMode: Boolean = false
    private var vaultTempPath: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val prefs = AppPrefs(this)
        ThemeHelper.applyTheme(this, prefs)
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = Color.BLACK
            window.navigationBarColor = Color.BLACK
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            resources.configuration.isScreenWideColorGamut
        ) {
            window.colorMode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
        }
        vaultMode = intent.getBooleanExtra(EXTRA_VAULT_MODE, false)
        if (vaultMode) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        setContentView(R.layout.activity_image_viewer)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        val vaultDisplayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)
        val sessionId = intent.getLongExtra(EXTRA_SIBLING_TOKEN, 0L)
        val passedSiblings = if (sessionId != 0L) sessionSiblings.remove(sessionId) else null

        val targetFile = if (path.isNotEmpty()) File(path) else null
        if (targetFile == null || (!targetFile.exists() && targetFile.parentFile == null)) {
            finish()
            return
        }

        if (vaultMode) {
            vaultTempPath = path
            if (targetFile.exists() && !targetFile.isDirectory) {
                val base = FileItem.fromFile(targetFile)
                photos.add(if (!vaultDisplayName.isNullOrBlank()) base.copy(name = vaultDisplayName) else base)
            }
        } else if (!passedSiblings.isNullOrEmpty()) {
            photos.addAll(passedSiblings.filter { File(it.path).isFile })
            if (photos.none { it.path == path } && targetFile.isFile) {
                photos.add(0, FileItem.fromFile(targetFile))
            }
        } else {
            val isTrashedTarget = FileOps.isPendingOrTrashedName(targetFile.name) ||
                targetFile.parentFile?.let { FileOps.isTrashDirName(it.name) } == true
            if (isTrashedTarget) {
                if (targetFile.exists() && !targetFile.isDirectory) {
                    val cleanName = FileOps.parseNativeTrashName(targetFile.name)?.second ?: targetFile.name
                    photos.add(FileItem.fromFile(targetFile).copy(name = cleanName))
                }
            } else {
                photos.addAll(
                    ViewerChrome.listFolderSiblings(
                        targetFile = targetFile,
                        prefs = prefs,
                        category = Category.IMAGES
                    )
                )
            }
        }

        if (photos.isEmpty()) {
            finish()
            return
        }
        val startIndex = photos.indexOfFirst { it.path == path }.coerceAtLeast(0)

        val root = findViewById<View>(R.id.viewer_root)
        val body = findViewById<FrameLayout>(R.id.viewer_body)

        val chrome = ViewerChrome.attach(this, root as ViewGroup, "")
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = ExternalOpen.closeViewer(this@ImageViewer)
        })
        title = chrome.title

        val card = chrome.view as MaterialCardView
        val normalSurface = card.cardBackgroundColor
        val normalElevation = card.cardElevation
        val normalStroke = card.strokeWidth
        val normalTitle = title.textColors
        val bars = WindowCompat.getInsetsController(window, root)
        val normalStatusAppearance = bars.isAppearanceLightStatusBars

        // Soft top scrim shown only when zoomed in so toolbar icons stay legible over bright photos.
        val scrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xE6000000.toInt(), 0xA6000000.toInt(), Color.TRANSPARENT)
            )
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        root.addView(
            scrim,
            root.indexOfChild(card),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP)
        )
        card.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val wanted = v.height + v.height / 2
            if (scrim.layoutParams.height != wanted) {
                scrim.layoutParams = scrim.layoutParams.apply { height = wanted }
            }
        }

        var immersed = false
        fun syncScrimVisibility() {
            scrim.visibility = if (immersed && !chrome.isScrollHidden) View.VISIBLE else View.GONE
        }
        chrome.onScrollHiddenChanged = { hidden ->
            syncScrimVisibility()
            if (hidden) {
                bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                bars.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        fun updateChrome(zoomed: Boolean) {
            if (immersed == zoomed) return
            immersed = zoomed
            card.setCardBackgroundColor(
                if (zoomed) ColorStateList.valueOf(Color.TRANSPARENT) else normalSurface
            )
            card.cardElevation = if (zoomed) 0f else normalElevation
            card.strokeWidth = if (zoomed) 0 else normalStroke
            syncScrimVisibility()
            title.setTextColor(if (zoomed) ColorStateList.valueOf(Color.WHITE) else normalTitle)
            bars.isAppearanceLightStatusBars = !zoomed && normalStatusAppearance
        }

        adapter = PhotoAdapter(
            items = photos,
            onZoom = { zoomed -> updateChrome(zoomed) },
            onTap = { chrome.setScrollHidden(!chrome.isScrollHidden, animate = true) }
        )

        pager = ViewPager2(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            orientation = ViewPager2.ORIENTATION_HORIZONTAL
            offscreenPageLimit = 1
            this.adapter = this@ImageViewer.adapter
            (getChildAt(0) as? RecyclerView)?.itemAnimator = null
        }
        body.addView(pager)
        pager.setCurrentItem(startIndex, false)
        paintTitle(startIndex)

        var previousPage = startIndex
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrollStateChanged(state: Int) {
                if (state == ViewPager2.SCROLL_STATE_DRAGGING && !chrome.isScrollHidden) {
                    chrome.setScrollHidden(hidden = true, animate = true)
                }
            }

            override fun onPageSelected(position: Int) {
                if (previousPage != position) {
                    holderAt(previousPage)?.let { ZoomTouch.reset(it.page) }
                    previousPage = position
                }
                updateChrome(currentHolder()?.let { ZoomTouch.isZoomed(it.page) } == true)
                paintTitle(position)
            }
        })

        val trashItem = photos.getOrNull(startIndex)?.takeIf { !vaultMode && TrashViewerActions.contains(this, it) }
        if (trashItem != null) {
            TrashViewerActions.attach(chrome, this, trashItem)
        } else {
            chrome.action(R.drawable.ic_rotate, getString(R.string.action_rotate)) {
                val holder = currentHolder() ?: return@action
                adapter.rotate(holder)
            }
            chrome.shareAction(vaultMode) { photos.getOrNull(currentIndex()) }
            chrome.action(R.drawable.ic_more, getString(R.string.action_more)) {
                val idx = currentIndex()
                val current = photos.getOrNull(idx) ?: return@action
                ViewerChrome.showDocumentMoreMenu(
                    activity = this,
                    item = current,
                    vaultMode = vaultMode,
                    onDeleted = {
                        val removeIdx = photos.indexOfFirst { it.path == current.path }
                        if (removeIdx >= 0) {
                            photos.removeAt(removeIdx)
                            adapter.notifyItemRemoved(removeIdx)
                        }
                        if (photos.isEmpty()) {
                            finish()
                        } else {
                            val nextIdx = currentIndex().coerceIn(0, photos.lastIndex)
                            paintTitle(nextIdx)
                        }
                    }
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (vaultMode && !isChangingConfigurations && !isFinishing) {
            VaultManager.launchingInternalVaultViewer = false
            BiometricAuth.invalidateSession()
            finish()
        }
    }

    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && ::adapter.isInitialized) {
            adapter.clearCache()
        }
    }

    override fun onDestroy() {
        if (::adapter.isInitialized) adapter.dispose()
        if (isFinishing) {
            pendingPredecode.set(null)
            if (vaultMode) {
                VaultManager.wipeSingleTempFile(vaultTempPath)
            }
        }
        super.onDestroy()
    }

    private fun holderAt(position: Int): PhotoAdapter.Holder? {
        val rv = pager.getChildAt(0) as? RecyclerView ?: return null
        return rv.findViewHolderForAdapterPosition(position) as? PhotoAdapter.Holder
    }

    private fun currentHolder(): PhotoAdapter.Holder? = holderAt(currentIndex())

    private fun currentIndex(): Int =
        if (photos.isEmpty()) 0 else pager.currentItem.coerceIn(0, photos.lastIndex)

    private fun paintTitle(at: Int) {
        val name = photos.getOrNull(at)?.name ?: return
        title.text = getString(R.string.image_of_count, at + 1, photos.size) + " · " + name
    }

    private class PhotoAdapter(
        private val items: MutableList<FileItem>,
        private val onZoom: (Boolean) -> Unit,
        private val onTap: () -> Unit
    ) : RecyclerView.Adapter<PhotoAdapter.Holder>() {

        private val rotations = HashMap<String, Int>()
        private val disposed = AtomicBoolean(false)
        // Bound by actual bitmap bytes instead of retaining four full-resolution pages.
        private val pageCache = object : LruCache<String, Bitmap>(
            ((Runtime.getRuntime().maxMemory() / 1024L / 12L).toInt()).coerceIn(4 * 1024, 24 * 1024)
        ) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                (value.allocationByteCount / 1024).coerceAtLeast(1)
        }

        class Holder(val page: FrameLayout, val image: ImageView) : RecyclerView.ViewHolder(page)

        fun clearCache() {
            pageCache.evictAll()
        }

        fun dispose() {
            disposed.set(true)
            clearCache()
        }

        override fun onViewRecycled(holder: Holder) {
            holder.image.tag = null
            (holder.image.drawable as? AnimatedImageDrawable)?.stop()
            holder.image.setImageDrawable(null)
            super.onViewRecycled(holder)
        }

        /** Rotates the displayed photo in-place without triggering a pager re-layout. */
        fun rotate(holder: Holder): Boolean {
            val position = holder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) return false
            val item = items.getOrNull(position) ?: return false
            ZoomTouch.reset(holder.page)
            rotations[item.path] = ((rotations[item.path] ?: 0) + 90) % 360
            render(holder, position)
            return true
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val image = ImageView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val page = ZoomTouch.wrap(image, onZoom, onTap).apply {
                setBackgroundColor(Color.BLACK)
            }
            return Holder(page, image)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            (holder.image.drawable as? AnimatedImageDrawable)?.stop()
            ZoomTouch.reset(holder.page)
            val item = items.getOrNull(position)
            if (item == null) {
                holder.image.tag = null
                holder.image.setImageDrawable(null)
                return
            }
            val rotation = rotations[item.path] ?: 0
            val tag = "${item.path}#$rotation"
            holder.image.tag = tag

            // Never stretch ThumbLoader's small lossy-WebP sRGB thumbnail full-screen
            // (which stripped wide-gamut Display-P3 colors and looked washed out on open).
            if (rotation == 0) {
                val ready = consumePredecoded(item.path, 55L)
                if (ready != null) {
                    if (ready is BitmapDrawable && ready.bitmap != null) {
                        pageCache.put(tag, ready.bitmap)
                    }
                    holder.image.setImageDrawable(ready)
                    if (ready is AnimatedImageDrawable) ready.start()
                    return
                }
            }
            val cached = pageCache.get(tag)
            if (cached != null && !cached.isRecycled) {
                holder.image.setImageBitmap(cached)
                return
            }
            holder.image.setImageDrawable(null)
            render(holder, position)
        }

        override fun getItemCount(): Int = items.size

        private fun render(holder: Holder, position: Int) {
            val item = items.getOrNull(position) ?: return
            val rotation = rotations[item.path] ?: 0
            val tag = "${item.path}#$rotation"
            holder.image.tag = tag
            val dm = holder.image.context.resources.displayMetrics
            val target = maxOf(dm.widthPixels, dm.heightPixels).coerceAtMost(2560)
            AppExecutors.io {
                if (disposed.get() || holder.image.tag != tag) return@io
                if (rotation == 0) {
                    val drawable = decodeFullDrawableAutoExif(item.path, target)
                    if (drawable != null) {
                        if (disposed.get()) return@io
                        if (drawable is BitmapDrawable && drawable.bitmap != null) {
                            pageCache.put(tag, drawable.bitmap)
                        }
                        holder.image.post {
                            if (!disposed.get() && holder.image.tag == tag) {
                                (holder.image.drawable as? AnimatedImageDrawable)?.stop()
                                holder.image.setImageDrawable(drawable)
                                if (drawable is AnimatedImageDrawable) drawable.start()
                            }
                        }
                        return@io
                    }
                }
                val bitmap = decode(item.path, target, rotation)
                if (disposed.get()) return@io
                if (bitmap != null) {
                    pageCache.put(tag, bitmap)
                }
                holder.image.post {
                    if (!disposed.get() && holder.image.tag == tag && bitmap != null) {
                        (holder.image.drawable as? AnimatedImageDrawable)?.stop()
                        holder.image.setImageBitmap(bitmap)
                    }
                }
            }
        }

        private fun decode(path: String, targetWidth: Int, rotation: Int): Bitmap? {
            try {
                val source = ImageDecoder.createSource(File(path))
                val base = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    val longest = maxOf(w, h)
                    if (longest > targetWidth && w > 0 && h > 0) {
                        val scale = targetWidth.toFloat() / longest.toFloat()
                        decoder.setTargetSize(
                            (w * scale).toInt().coerceAtLeast(1),
                            (h * scale).toInt().coerceAtLeast(1)
                        )
                    }
                }
                if (rotation == 0) return base
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                return try {
                    Bitmap.createBitmap(base, 0, 0, base.width, base.height, matrix, true)
                        .also { if (it !== base) base.recycle() }
                } catch (e: Throwable) {
                    base.recycle()
                    throw e
                }
            } catch (_: Throwable) {
                // Fall back to stepped BitmapFactory sampling.
            }
            return try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= targetWidth) sample *= 2
                var attempt = sample
                while (attempt <= 16) {
                    val opts = BitmapFactory.Options().apply { inSampleSize = attempt }
                    val bitmap = try {
                        BitmapFactory.decodeFile(path, opts)
                    } catch (_: OutOfMemoryError) {
                        null
                    }
                    if (bitmap == null) {
                        attempt *= 2
                        continue
                    }
                    if (rotation == 0) return bitmap
                    val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                    val turned = try {
                        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                    } catch (_: OutOfMemoryError) {
                        null
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                    if (turned != null) {
                        if (turned !== bitmap) bitmap.recycle()
                        return turned
                    }
                    bitmap.recycle()
                    attempt *= 2
                }
                null
            } catch (_: Throwable) {
                null
            }
        }
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_VAULT_MODE = "vault_mode"
        private const val EXTRA_DISPLAY_NAME = "vault_display_name"
        private const val EXTRA_SIBLING_TOKEN = "sibling_token"

        private val nextToken = AtomicLong(1L)
        private val sessionSiblings = ConcurrentHashMap<Long, List<FileItem>>()

        private class PredecodeJob(val path: String) {
            val latch = CountDownLatch(1)
            @Volatile var drawable: Drawable? = null
        }

        private val pendingPredecode = AtomicReference<PredecodeJob?>(null)

        internal fun decodeFullDrawableAutoExif(path: String, maxSide: Int): Drawable? = try {
            val source = ImageDecoder.createSource(File(path))
            ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val longest = maxOf(w, h)
                if (longest > maxSide && w > 0 && h > 0) {
                    val scale = maxSide.toFloat() / longest.toFloat()
                    decoder.setTargetSize(
                        (w * scale).toInt().coerceAtLeast(1),
                        (h * scale).toInt().coerceAtLeast(1)
                    )
                }
            }
        } catch (_: Throwable) {
            null
        }

        private fun startPredecode(context: Context, path: String) {
            if (path.isEmpty()) return
            val dm = context.resources.displayMetrics
            val maxSide = maxOf(dm.widthPixels, dm.heightPixels).coerceAtMost(2560)
            val job = PredecodeJob(path)
            pendingPredecode.set(job)
            AppExecutors.nav {
                try {
                    job.drawable = decodeFullDrawableAutoExif(path, maxSide)
                } finally {
                    job.latch.countDown()
                }
            }
        }

        private fun consumePredecoded(path: String, waitMs: Long): Drawable? {
            val job = pendingPredecode.get() ?: return null
            if (job.path != path) return null
            runCatching { job.latch.await(waitMs, TimeUnit.MILLISECONDS) }
            if (job.latch.count > 0L) return null
            pendingPredecode.compareAndSet(job, null)
            return job.drawable
        }

        fun open(
            context: Context,
            item: FileItem,
            externalSession: Boolean = false,
            siblings: List<FileItem>? = null
        ) {
            startPredecode(context, item.path)
            val intent = Intent(context, ImageViewer::class.java)
                .putExtra(EXTRA_PATH, item.path)
                .putExtra(ExternalOpen.EXTRA_EXTERNAL_SESSION, externalSession)
            if (!siblings.isNullOrEmpty()) {
                // Prune any stale unconsumed tokens before registering the new album/list order.
                if (sessionSiblings.size > 8) sessionSiblings.clear()
                val token = nextToken.getAndIncrement()
                sessionSiblings[token] = siblings
                intent.putExtra(EXTRA_SIBLING_TOKEN, token)
            }
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            if (context is Activity && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                context.overridePendingTransition(0, 0)
            }
        }

        fun openFromVault(context: Context, tempFile: File, displayName: String) {
            VaultManager.launchingInternalVaultViewer = true
            startPredecode(context, tempFile.absolutePath)
            val intent = Intent(context, ImageViewer::class.java)
                .putExtra(EXTRA_PATH, tempFile.absolutePath)
                .putExtra(EXTRA_VAULT_MODE, true)
                .putExtra(EXTRA_DISPLAY_NAME, displayName)
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            if (context is Activity && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                context.overridePendingTransition(0, 0)
            }
        }
    }
}

