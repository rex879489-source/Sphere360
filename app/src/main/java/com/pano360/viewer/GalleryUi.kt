package com.pano360.viewer

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** One edge-to-edge 2:1 thumbnail with a small file name written over its bottom. */
class ThumbCell(ctx: Context) : FrameLayout(ctx) {
    val image = ImageView(ctx)
    val label = TextView(ctx)

    init {
        setBackgroundColor(Color.BLACK)
        setPadding(0, 0, 1, 1) // hairline separators
        image.scaleType = ImageView.ScaleType.CENTER_CROP
        image.setBackgroundColor(0xFF16161A.toInt())
        addView(image, FrameLayout.LayoutParams(MATCH, MATCH))

        val scrim = View(ctx)
        scrim.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x00000000, 0xB8000000.toInt())
        )
        addView(scrim, FrameLayout.LayoutParams(MATCH, ctx.dp(30f), Gravity.BOTTOM))

        label.setTextColor(Color.WHITE)
        label.textSize = 10f
        label.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        label.letterSpacing = 0.02f
        label.setSingleLine(true)
        label.ellipsize = TextUtils.TruncateAt.MIDDLE
        label.setShadowLayer(3f, 0f, 1f, Color.BLACK)
        label.setPadding(ctx.dp(7f), 0, ctx.dp(7f), ctx.dp(5f))
        addView(label, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(w / 2, MeasureSpec.EXACTLY)
        )
    }
}

class GalleryAdapter(
    private val onClick: (PanoItem) -> Unit,
    private val targetWidth: () -> Int
) : RecyclerView.Adapter<GalleryAdapter.VH>() {

    class VH(val cell: ThumbCell) : RecyclerView.ViewHolder(cell)

    private var data: List<PanoItem> = emptyList()

    init {
        setHasStableIds(true)
    }

    fun submit(list: List<PanoItem>) {
        data = list
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = data.size

    override fun getItemId(position: Int): Long = data[position].path.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val cell = ThumbCell(parent.context)
        cell.layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
        return VH(cell)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = data[position]
        holder.cell.label.text = item.name
        holder.cell.setOnClickListener { onClick(item) }
        Thumbs.load(holder.cell.image, item.path, item.mtime, targetWidth().coerceAtLeast(256))
    }
}
