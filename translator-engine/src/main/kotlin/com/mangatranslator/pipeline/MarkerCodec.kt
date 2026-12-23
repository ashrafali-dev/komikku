package com.mangatranslator.pipeline

/**
 * Builds and parses the numbered markers that tie a chatbot reply back to
 * bubbles: `[001]`, `[002]`, ...
 *
 * The one rule: **marker number N is bubble index N-1**, always. Every bubble
 * gets a marker when the prompt is built — even a bubble whose OCR text is
 * empty — because dropping one would shift every later number and put
 * translations on the wrong bubbles.
 *
 * There is deliberately **no minimum reply length**. A two-character answer
 * ("[001] হ্যাঁ", "[001] ok") is a complete, placeable translation. Earlier
 * pipelines that demanded e.g. 50 characters before accepting a reply lost
 * exactly these short lines; nothing here does that.
 *
 * Pure Kotlin, JVM-tested.
 */
object MarkerCodec {

    private const val WIDTH = 3

    /**
     * A marker in a reply. Models are not perfectly consistent, so this also
     * accepts `[1]`, `[P1_L1]` / `[P1-1]` style prefixes and full-width
     * brackets `【001】`.
     */
    private val MARK = Regex("""[\[【](?:P\d+[_-]L?)?(\d{1,6})[\]】]""")

    fun marker(no: Int): String = "[" + no.toString().padStart(WIDTH, '0') + "]"

    /** Collapse every line break to one space and trim. Never leaves a blank line. */
    fun oneLine(text: String): String =
        text.replace(Regex("""[\r\n\u2028\u2029]+"""), " ")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()

    /**
     * Prompt body: one marker per bubble, in bubble order.
     *
     * @param title optional chapter title sent as its own `[001]` above the
     *   bubbles; when present, bubble markers start at `[002]` and the same
     *   [titleOffset] must be passed to [align].
     */
    fun build(texts: List<String>, title: String = ""): String {
        val sb = StringBuilder()
        var no = 1
        if (title.isNotBlank()) {
            sb.append(marker(no++)).append(' ').append(oneLine(title)).append('\n')
        }
        for (t in texts) {
            sb.append(marker(no++)).append(' ').append(oneLine(t)).append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** Full prompt: the user's editable instruction, then the marked lines. */
    fun buildPrompt(instruction: String, texts: List<String>, title: String = ""): String {
        val body = build(texts, title)
        return if (instruction.isBlank()) body else instruction.trimEnd() + "\n\n" + body
    }

    fun titleOffset(title: String): Int = if (title.isNotBlank()) 1 else 0

    /** How many markers [build] emits for these inputs. */
    fun expectedMarkers(texts: List<String>, title: String = ""): Int =
        texts.size + titleOffset(title)

    fun hasMarkers(text: String): Boolean = MARK.containsMatchIn(text)

    /** Every marker number in the reply, in order, duplicates preserved. */
    fun numbers(text: String): List<Int> =
        MARK.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()

    /** Highest marker number present, or 0 when the reply has none. */
    fun lastMarker(text: String): Int = numbers(text).maxOrNull() ?: 0

    /**
     * Map a marked reply onto bubble indices.
     *
     * Per-marker, never all-or-nothing: a duplicated, out-of-range or empty
     * marker is skipped on its own (reported via [onSkip]) while every other
     * marker is still placed. Explicit marker numbers are never remapped to a
     * "nearby" bubble — a wrong guess paints a translation on the wrong
     * bubble, which is worse than leaving it empty for a retry.
     *
     * @return list of length [bubbleCount]; null at i = nothing to place.
     */
    fun align(
        reply: String,
        bubbleCount: Int,
        titleOffset: Int = 0,
        onSkip: (no: Int, reason: String) -> Unit = { _, _ -> },
    ): List<String?> {
        val out = MutableList<String?>(bubbleCount) { null }
        if (bubbleCount <= 0) return out
        val matches = MARK.findAll(reply).toList()
        if (matches.isEmpty()) return out

        val firstBubbleNo = 1 + titleOffset
        val lastBubbleNo = bubbleCount + titleOffset
        val seen = HashSet<Int>()

        for ((k, m) in matches.withIndex()) {
            val no = m.groupValues[1].toIntOrNull()
            if (no == null) {
                onSkip(-1, "garbled marker '${m.value}'")
                continue
            }
            if (!seen.add(no)) {
                onSkip(no, "duplicate marker")
                continue
            }
            val end = if (k + 1 < matches.size) matches[k + 1].range.first else reply.length
            val body = cleanBody(reply.substring(m.range.last + 1, end))
            if (body.isEmpty()) {
                onSkip(no, "empty body")
                continue
            }
            if (no < firstBubbleNo || no > lastBubbleNo) {
                onSkip(no, "out of range $firstBubbleNo..$lastBubbleNo")
                continue
            }
            out[no - firstBubbleNo] = body
        }
        return out
    }

    /**
     * Alignment entry point that also handles marker-less replies:
     *  - one bubble and any non-empty reply (even 2 characters) -> that bubble;
     *  - paragraph count exactly matching the bubble count (or bubbles + title)
     *    -> positional mapping;
     *  - anything else -> nothing placed, so a partial/guessed answer can
     *    never shift lines onto the wrong bubbles.
     */
    fun alignReply(
        reply: String,
        bubbleCount: Int,
        titleOffset: Int = 0,
        onSkip: (no: Int, reason: String) -> Unit = { _, _ -> },
    ): List<String?> {
        if (hasMarkers(reply)) return align(reply, bubbleCount, titleOffset, onSkip)
        val out = MutableList<String?>(bubbleCount) { null }
        if (bubbleCount <= 0) return out
        val paras = reply.split(Regex("""\n\s*\n"""))
            .map { cleanBody(it) }
            .filter { it.isNotEmpty() }
        if (paras.isEmpty()) return out
        if (bubbleCount == 1 && titleOffset == 0) {
            // Single short line, no marker: it can only belong to the one
            // bubble. Length is not a condition — 2 characters is enough.
            out[0] = oneLine(reply).let { cleanBody(it) }
            return out
        }
        val body = if (titleOffset > 0 && paras.size == bubbleCount + 1) paras.drop(1) else paras
        if (body.size != bubbleCount) {
            onSkip(-1, "no markers and ${paras.size} paragraphs != $bubbleCount bubbles")
            return out
        }
        for (i in body.indices) out[i] = body[i]
        return out
    }

    /**
     * Clean one marker body: one line, markdown emphasis the model wrapped
     * around it removed, and a lone tilde (older prompts used "~" for a
     * skipped line) treated as empty so it is never painted.
     */
    fun cleanBody(raw: String): String {
        var s = oneLine(raw)
        s = s.trim().trim('*', '#', ' ', ':', '：').trim()
        if (s.matches(Regex("""[~～]+"""))) return ""
        return s
    }

    fun hasPlacement(placed: List<String?>): Boolean = placed.any { !it.isNullOrBlank() }

    /** Bubble indices still without text, for a targeted follow-up request. */
    fun missing(placed: List<String?>): List<Int> =
        placed.indices.filter { placed[it].isNullOrBlank() }
}
