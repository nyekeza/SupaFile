package com.supafile.app.ui

import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.supafile.app.R
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.ViewMode
import kotlin.math.roundToInt

/**
 * Albums: the Images category grouped by folder, adapting seamlessly to every
 * View Mode (List, Compact, Detailed, Grid), grid columns, item scale, text scale,
 * and file size visibility.
 */
class AlbumAdapter(
    private val onClick: (Album) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    data class Album(
        val folderPath: String,
        val name: String,
        val count: Int,
        val bytes: Long,
        val lastModified: Long,
        val coverPath: String
    )

    companion object {
        const val VIEW_TYPE_ALBUM_LIST = 10
        const val VIEW_TYPE_ALBUM_GRID = 11
    }

    private var items: List<Album> = emptyList()

    var viewMode: ViewMode = ViewMode.LIST
    var gridColumns: Int = 3
    var itemScalePercent: Int = 100
    var textScale: Int = 1
    var showSizes: Boolean = true

    fun submit(list: List<Album>) {
        items = list
        notifyDataSetChanged()
    }

    fun clearImmediate() {
        if (items.isEmpty()) return
        items = emptyList()
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int =
        if (viewMode == ViewMode.GRID) VIEW_TYPE_ALBUM_GRID else VIEW_TYPE_ALBUM_LIST

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_ALBUM_GRID) {
            GridVH(inflater.inflate(R.layout.item_album, parent, false))
        } else {
            ListVH(inflater.inflate(R.layout.item_file, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val album = items[position]
        val dm = holder.itemView.resources.displayMetrics
        val density = dm.density
        val iconScale = itemScalePercent.coerceIn(70, 150) / 100f
        val fontScale = when (textScale) {
            0 -> 0.86f
            2 -> 1.18f
            else -> 1f
        }
        val countWord = if (album.count == 1) "1 photo" else "${album.count} photos"
        val metaText = if (showSizes) "$countWord · ${FileUtils.formatSize(album.bytes)}" else countWord

        if (holder is GridVH) {
            val cols = gridColumns.coerceIn(2, 5)
            val baseCoverDp = when (cols) {
                2 -> 144f
                3 -> 104f
                4 -> 80f
                else -> 64f
            }
            val coverHeightPx = (baseCoverDp * iconScale * density).roundToInt()
                .coerceIn((52 * density).roundToInt(), (240 * density).roundToInt())
            holder.cover.layoutParams?.let { lp ->
                if (lp.height != coverHeightPx) {
                    lp.height = coverHeightPx
                    holder.cover.layoutParams = lp
                }
            }

            holder.name.setTextSize(TypedValue.COMPLEX_UNIT_SP, (if (cols >= 4) 13f else 14.5f) * fontScale)
            holder.meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, (if (cols >= 4) 11f else 12f) * fontScale)
            holder.name.text = album.name
            holder.meta.text = metaText

            val coverExt = FileItem.extensionOf(album.coverPath.substringAfterLast('/'))
            val coverCat = FileUtils.categoryOfExtension(coverExt)
            val coverDecodePx = (dm.widthPixels / cols).coerceIn(240, 720)
            if (album.coverPath.isNotEmpty() && coverCat != Category.AUDIO) {
                holder.cover.setPadding(0, 0, 0, 0)
                holder.cover.scaleType = ImageView.ScaleType.CENTER_CROP
                if (coverCat == Category.VIDEOS) {
                    ThumbLoader.loadVideo(holder.cover, album.coverPath, coverDecodePx)
                } else {
                    ThumbLoader.load(holder.cover, album.coverPath, coverDecodePx)
                }
            } else {
                ThumbLoader.release(holder.cover)
                val pad = (28 * density).toInt()
                holder.cover.setPadding(pad, pad, pad, pad)
                holder.cover.scaleType = ImageView.ScaleType.CENTER_INSIDE
                holder.cover.setImageResource(
                    when (coverCat) {
                        Category.VIDEOS -> R.drawable.ic_dir_video
                        Category.AUDIO -> R.drawable.ic_dir_audio
                        else -> R.drawable.ic_image
                    }
                )
            }
            holder.itemView.setOnClickListener { onClick(album) }
        } else if (holder is ListVH) {
            val baseBoxDp = 48f
            val boxPx = (baseBoxDp * iconScale * density).roundToInt()
                .coerceIn((28 * density).roundToInt(), (84 * density).roundToInt())
            holder.badgeContainer.layoutParams?.let { lp ->
                if (lp.width != boxPx || lp.height != boxPx) {
                    lp.width = boxPx
                    lp.height = boxPx
                    holder.badgeContainer.layoutParams = lp
                }
            }

            val hPad = (8 * density).toInt()
            val vPad = (8 * density).toInt()
            holder.itemView.setBackgroundResource(R.drawable.bg_row)
            holder.itemView.setPadding(hPad, vPad, hPad, vPad)

            holder.name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * fontScale)
            holder.meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * fontScale)
            holder.name.text = album.name
            holder.meta.text = metaText
            holder.meta.visibility = View.VISIBLE

            holder.textBadge.visibility = View.GONE
            holder.folderLockBadge?.visibility = View.GONE
            holder.checkSelect?.visibility = View.GONE
            holder.iconChevron?.visibility = View.VISIBLE

            val coverExt = FileItem.extensionOf(album.coverPath.substringAfterLast('/'))
            val coverCat = FileUtils.categoryOfExtension(coverExt)
            val fallbackIconRes = when (coverCat) {
                Category.VIDEOS -> R.drawable.ic_dir_video
                Category.AUDIO -> R.drawable.ic_dir_audio
                else -> R.drawable.ic_dir_images
            }
            val thumbDecodePx = (boxPx * 1.4f).roundToInt().coerceIn(160, 480)
            holder.imageIcon?.apply {
                visibility = View.VISIBLE
                setImageResource(fallbackIconRes)
            }
            if (album.coverPath.isNotEmpty() && holder.imageThumb != null) {
                when (coverCat) {
                    Category.VIDEOS -> ThumbLoader.loadVideo(holder.imageThumb, album.coverPath, thumbDecodePx, holder.imageIcon)
                    Category.AUDIO -> ThumbLoader.loadOverlay(holder.imageThumb, album.coverPath, thumbDecodePx, ThumbLoader.Kind.AUDIO_ART)
                    else -> ThumbLoader.load(holder.imageThumb, album.coverPath, thumbDecodePx, holder.imageIcon)
                }
            } else {
                holder.imageThumb?.let {
                    it.visibility = View.GONE
                    ThumbLoader.release(it)
                }
            }
            holder.itemView.setOnClickListener { onClick(album) }
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isEmpty()) super.onBindViewHolder(holder, position, payloads)
    }

    override fun getItemCount(): Int = items.size

    class GridVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val cover: ImageView = itemView.findViewById(R.id.image_album_cover)
        val name: TextView = itemView.findViewById(R.id.text_album_name)
        val meta: TextView = itemView.findViewById(R.id.text_album_meta)
    }

    class ListVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val badgeContainer: View = itemView.findViewById(R.id.badge_container)
        val textBadge: TextView = itemView.findViewById(R.id.text_badge)
        val imageIcon: ImageView? = itemView.findViewById(R.id.image_icon)
        val imageThumb: ImageView? = itemView.findViewById(R.id.image_thumb)
        val folderLockBadge: View? = itemView.findViewById(R.id.folder_lock_badge)
        val name: TextView = itemView.findViewById(R.id.text_name)
        val meta: TextView = itemView.findViewById(R.id.text_meta)
        val iconChevron: View? = itemView.findViewById(R.id.icon_chevron)
        val checkSelect: View? = itemView.findViewById(R.id.check_select)
    }
}

