package com.mangatranslator.pipeline

import kotlin.math.max
import kotlin.math.min

/**
 * Pure post-processing for detector output: NMS and pairing text boxes with
 * their bubbles. Kept Android-free so it is JVM-tested; [BubbleDetector] is
 * only the ONNX Runtime shell around this.
 */
object DetectorLogic {

    /** Per-class non-maximum suppression. */
    fun nms(dets: List<Detection>, iouThr: Float = 0.5f): List<Detection> {
        val out = ArrayList<Detection>()
        for (cls in dets.map { it.cls }.distinct()) {
            val sub = dets.filter { it.cls == cls }.sortedByDescending { it.score }
            val kept = ArrayList<Detection>()
            for (d in sub) {
                if (kept.none { it.box.iou(d.box) > iouThr }) kept.add(d)
            }
            out.addAll(kept)
        }
        return out
    }

    /**
     * Pair each text region with the bubble that contains it.
     *
     * The same writing is often detected twice (once as text_bubble, once as
     * text_free); duplicates are removed first, keeping the higher score —
     * otherwise the translation gets placed twice. A bubble is claimed by at
     * most one text region. Text with no containing bubble stays a free
     * region (SFX / narration on artwork).
     *
     * Result is sorted in reading order (top-to-bottom, then left-to-right)
     * so marker numbers follow the page.
     */
    fun pairRegions(dets: List<Detection>): List<Region> {
        val bubbles = dets.filter { it.cls == DetClass.BUBBLE }
        val texts = dets
            .filter { it.cls == DetClass.TEXT_BUBBLE || it.cls == DetClass.TEXT_FREE }
            .sortedByDescending { it.score }

        val deduped = ArrayList<Detection>()
        for (d in texts) {
            if (deduped.none { it.box.iou(d.box) > 0.6f }) deduped.add(d)
        }

        val usedBubbles = HashSet<Int>()
        val regions = deduped.map { t ->
            var best = -1
            var bestCover = 0f
            bubbles.forEachIndexed { i, b ->
                val cover = t.box.coveredBy(b.box)
                if (cover > bestCover) {
                    bestCover = cover
                    best = i
                }
            }
            val bubbleBox = if (best >= 0 && bestCover > 0.5f && best !in usedBubbles) {
                usedBubbles.add(best)
                bubbles[best].box
            } else null
            Region(t.box, bubbleBox, t.cls, t.score)
        }
        return readingOrder(regions)
    }

    /**
     * Reading order: group into rows by vertical overlap, sort each row
     * left-to-right. (Right-to-left manga column order is a display concern;
     * marker numbering only needs a stable, page-following order.)
     */
    fun readingOrder(regions: List<Region>): List<Region> {
        if (regions.size <= 1) return regions
        val sorted = regions.sortedBy { it.textBox.cy }
        val rows = ArrayList<MutableList<Region>>()
        for (r in sorted) {
            val row = rows.lastOrNull()
            val anchor = row?.firstOrNull()
            val sameRow = anchor != null &&
                min(r.textBox.y2, anchor.textBox.y2) - max(r.textBox.y1, anchor.textBox.y1) >
                0.5f * min(r.textBox.h, anchor.textBox.h)
            if (sameRow && row != null) row.add(r) else rows.add(mutableListOf(r))
        }
        return rows.flatMap { row -> row.sortedBy { it.textBox.cx } }
    }
}
