package com.mangatranslator.pipeline

/**
 * Bridge to a chatbot website running in a WebView: put the marked prompt
 * into the site's input, click Send exactly once, and read the reply back.
 *
 * Safety rules this file exists to enforce:
 *  1. **Verify before send** — after writing into the input, the text is
 *     read back and compared. If it did not land (wrong element, framework
 *     swallowed it), Send is never clicked.
 *  2. **Never double-send** — each request carries a token; the page-side
 *     guard remembers the last token it clicked for and refuses a second
 *     click with the same token. The token is recorded *before* the click,
 *     so even a click that throws cannot be retried into a duplicate.
 *  3. **Completion is structural, not length-based** — a reply is complete
 *     when the last expected marker is present, the text has stopped
 *     changing, and the site is no longer streaming. There is no minimum
 *     character count: "[001] হ্যাঁ" completes like any long reply.
 *
 * The JS is generated here as strings for `WebView.evaluateJavascript`;
 * each script returns a JSON string. Selectors are configurable per site
 * ([SiteSelectors]) because every chatbot site has different DOM.
 *
 * Ownership (gate 1): this object is the single owner of chatbot page JS,
 * the generic selector defaults below, and the completion state machine.
 * The reader's ChatbotDriver only runs these scripts in its WebView and
 * polls; per-site selector *data* lives in the reader's ChatbotProfile and
 * reaches here as a [SiteSelectors] value. Do not add a second copy of
 * this JS or of the generic selectors in the reader layer.
 *
 * Pure Kotlin (JS generation + completion state machine), JVM-tested.
 */
object ChatbotBridge {

    /**
     * Selectors for one chatbot site, tried in list order (first selector
     * with a visible match wins). The defaults are the generic fallback set
     * — the only copy; custom/unknown sites use them as-is.
     */
    data class SiteSelectors(
        val input: List<String> = listOf(
            "textarea",
            "[contenteditable='true']",
            "div[role='textbox']",
        ),
        val sendButton: List<String> = listOf(
            "button[data-testid='send-button']",
            "button[aria-label*='Send' i]",
            "button[type='submit']",
        ),
        /** Last assistant message element(s). */
        val assistantMessage: List<String> = listOf(
            "[data-message-author-role='assistant']",
            ".assistant-message",
            "[class*='assistant']",
        ),
        /** Visible while generating: stop button / streaming indicator. */
        val streaming: List<String> = listOf(
            "button[data-testid='stop-button']",
            "button[aria-label*='Stop' i]",
            "[aria-busy='true']",
            ".result-streaming",
        ),
    )

    private fun jsString(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '<' -> sb.append("\\u003c")
                else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }

    private fun jsArray(items: List<String>): String =
        items.joinToString(",", "[", "]") { jsString(it) }

    private fun helpers(sel: SiteSelectors): String = """
        var MT_INPUT=${jsArray(sel.input)},MT_SEND=${jsArray(sel.sendButton)},
            MT_ASST=${jsArray(sel.assistantMessage)},MT_STREAM=${jsArray(sel.streaming)};
        function mtVisible(el){if(!el)return false;var r=el.getBoundingClientRect();
          var st=getComputedStyle(el);return r.width>0&&r.height>0&&st.visibility!=='hidden'&&st.display!=='none';}
        function mtFirst(sels){for(var i=0;i<sels.length;i++){var els=document.querySelectorAll(sels[i]);
          for(var j=els.length-1;j>=0;j--){if(mtVisible(els[j]))return els[j];}}return null;}
        function mtLastCount(sels){for(var i=0;i<sels.length;i++){var els=document.querySelectorAll(sels[i]);
          var found=null,count=0;
          for(var j=els.length-1;j>=0;j--){if(mtVisible(els[j])){count++;if(!found)found=els[j];}}
          if(found)return {el:found,count:count};}return {el:null,count:0};}
        function mtInputText(el){if(!el)return '';
          return (el.tagName==='TEXTAREA'||el.tagName==='INPUT')?el.value:(el.innerText||el.textContent||'');}
        function mtNorm(s){return (s||'').replace(/\s+/g,' ').trim();}
        function mtStreaming(){return mtFirst(MT_STREAM)!==null;}
    """.trimIndent()

    /**
     * Is a visible chat input present? JSON: {"ok":bool,"stage":"ok"|
     * "input-not-found"}. Used to wait for the site to load / log in before
     * a request is attempted.
     */
    fun jsHasInput(sel: SiteSelectors = SiteSelectors()): String = """
        (function(){${helpers(sel)}
        var el=mtFirst(MT_INPUT);
        return JSON.stringify({ok:el!==null,stage:el?'ok':'input-not-found'});
        })()
    """.trimIndent()

    /**
     * Write [text] into the chat input and verify by reading it back.
     * Returns JSON: {"ok":bool,"stage":"input-not-found"|"verify-failed"|"ok",
     * "length":n}. Only click Send when ok=true.
     */
    fun jsSetInput(text: String, sel: SiteSelectors = SiteSelectors()): String = """
        (function(){${helpers(sel)}
        var el=mtFirst(MT_INPUT);
        if(!el)return JSON.stringify({ok:false,stage:'input-not-found',length:0});
        var text=${jsString(text)};
        el.focus();
        if(el.tagName==='TEXTAREA'||el.tagName==='INPUT'){
          var proto=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
          var setter=Object.getOwnPropertyDescriptor(proto,'value').set;
          setter.call(el,text);
          el.dispatchEvent(new Event('input',{bubbles:true}));
          el.dispatchEvent(new Event('change',{bubbles:true}));
        }else{
          var range=document.createRange();range.selectNodeContents(el);
          var s=getSelection();s.removeAllRanges();s.addRange(range);
          var done=false;
          try{done=document.execCommand('insertText',false,text);}catch(e){done=false;}
          if(!done){el.textContent=text;}
          el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:text}));
        }
        var back=mtNorm(mtInputText(el));
        var want=mtNorm(text);
        var ok=back===want||(want.length>0&&back.indexOf(want.substring(0,Math.min(40,want.length)))>=0
          &&back.indexOf(want.substring(Math.max(0,want.length-40)))>=0);
        return JSON.stringify({ok:ok,stage:ok?'ok':'verify-failed',length:back.length});
        })()
    """.trimIndent()

    /**
     * Click Send once for [token]. A second call with the same token is
     * refused page-side ({"ok":false,"stage":"already-sent"}) — this is the
     * double-send guard; retrying after an uncertain result must use
     * [jsVerifySent], never a blind second click.
     */
    fun jsClickSend(token: String, sel: SiteSelectors = SiteSelectors()): String = """
        (function(){${helpers(sel)}
        var token=${jsString(token)};
        if(window.__mtSentToken===token)
          return JSON.stringify({ok:false,stage:'already-sent'});
        var btn=mtFirst(MT_SEND);
        if(!btn)return JSON.stringify({ok:false,stage:'send-not-found'});
        if(btn.disabled||btn.getAttribute('aria-disabled')==='true')
          return JSON.stringify({ok:false,stage:'send-disabled'});
        window.__mtSentToken=token;
        btn.click();
        return JSON.stringify({ok:true,stage:'clicked'});
        })()
    """.trimIndent()

    /**
     * Press Enter in the chat input. Fallback for when [jsClickSend]
     * reported send-not-found/send-disabled (most chat UIs send on Enter).
     * Never use it after an uncertain click result — that could double-send;
     * check [jsVerifySent] instead. JSON: {"ok":bool,"stage":"enter-sent"|
     * "input-not-found"}.
     */
    fun jsPressEnter(sel: SiteSelectors = SiteSelectors()): String = """
        (function(){${helpers(sel)}
        var el=mtFirst(MT_INPUT);
        if(!el)return JSON.stringify({ok:false,stage:'input-not-found'});
        el.focus();
        var types=['keydown','keypress','keyup'];
        for(var i=0;i<types.length;i++){
          el.dispatchEvent(new KeyboardEvent(types[i],{
            key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true}));
        }
        return JSON.stringify({ok:true,stage:'enter-sent'});
        })()
    """.trimIndent()

    /**
     * After clicking, confirm the message actually went: input cleared, or
     * the site is streaming. JSON: {"sent":bool,"inputLength":n,"streaming":bool}
     */
    fun jsVerifySent(sel: SiteSelectors = SiteSelectors()): String = """
        (function(){${helpers(sel)}
        var el=mtFirst(MT_INPUT);
        var len=mtNorm(mtInputText(el)).length;
        var streaming=mtStreaming();
        return JSON.stringify({sent:(len===0||streaming),inputLength:len,streaming:streaming});
        })()
    """.trimIndent()

    /**
     * Poll the reply state. JSON: {"text":lastAssistantText,"streaming":bool,
     * "hasLastMarker":bool,"length":n,"count":n}. Only the last assistant
     * message is read — never the whole page, so the echoed prompt cannot be
     * mistaken for the reply. [PollResult.count] is how many visible
     * assistant messages the matching selector found, so a caller can tell a
     * new reply from the previous one even when their texts are identical.
     */
    fun jsPoll(expectedLastMarker: Int, sel: SiteSelectors = SiteSelectors()): String {
        val marker = MarkerCodec.marker(expectedLastMarker)
        return """
        (function(){${helpers(sel)}
        var a=mtLastCount(MT_ASST);
        var el=a.el;
        var text=el?(el.innerText||el.textContent||''):'';
        return JSON.stringify({text:text,streaming:mtStreaming(),
          hasLastMarker:text.indexOf(${jsString(marker)})>=0||text.indexOf('['+$expectedLastMarker+']')>=0,
          length:text.length,count:a.count});
        })()
        """.trimIndent()
    }

    data class PollResult(
        val text: String,
        val streaming: Boolean,
        val hasLastMarker: Boolean,
        /** Visible assistant messages found; 0 when the field is absent. */
        val count: Int = 0,
    )

    /** Parse [jsPoll] output (the JSON string evaluateJavascript hands back). */
    fun parsePoll(json: String): PollResult {
        val s = unwrapJsonString(json)
        return PollResult(
            text = jsonStringField(s, "text") ?: "",
            streaming = jsonBoolField(s, "streaming") ?: false,
            hasLastMarker = jsonBoolField(s, "hasLastMarker") ?: false,
            count = jsonIntField(s, "count") ?: 0,
        )
    }

    /** Parse the small {"ok":...,"stage":...} results. */
    fun parseOk(json: String): Pair<Boolean, String> {
        val s = unwrapJsonString(json)
        return (jsonBoolField(s, "ok") ?: false) to (jsonStringField(s, "stage") ?: "")
    }

    fun parseSent(json: String): Boolean =
        jsonBoolField(unwrapJsonString(json), "sent") ?: false

    /**
     * evaluateJavascript wraps a returned string in quotes with escapes;
     * unwrap one level when present.
     */
    internal fun unwrapJsonString(json: String): String {
        val t = json.trim()
        if (t.length >= 2 && t.first() == '"' && t.last() == '"') {
            return unescapeJson(t.substring(1, t.length - 1))
        }
        return t
    }

    internal fun jsonStringField(json: String, field: String): String? {
        val key = "\"$field\""
        var i = json.indexOf(key)
        if (i < 0) return null
        i = json.indexOf(':', i + key.length)
        if (i < 0) return null
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '"') return null
        val sb = StringBuilder()
        i++
        while (i < json.length) {
            val ch = json[i]
            if (ch == '\\' && i + 1 < json.length) {
                sb.append(json[i])
                sb.append(json[i + 1])
                i += 2
            } else if (ch == '"') {
                return unescapeJson(sb.toString())
            } else {
                sb.append(ch)
                i++
            }
        }
        return unescapeJson(sb.toString())
    }

    internal fun jsonBoolField(json: String, field: String): Boolean? {
        val key = "\"$field\""
        var i = json.indexOf(key)
        if (i < 0) return null
        i = json.indexOf(':', i + key.length)
        if (i < 0) return null
        val rest = json.substring(i + 1).trimStart()
        return when {
            rest.startsWith("true") -> true
            rest.startsWith("false") -> false
            else -> null
        }
    }

    internal fun jsonIntField(json: String, field: String): Int? {
        // Searched from the end: numeric fields are emitted after the reply
        // text, whose content could itself contain a `"count":` lookalike.
        val key = "\"$field\""
        var i = json.lastIndexOf(key)
        if (i < 0) return null
        i = json.indexOf(':', i + key.length)
        if (i < 0) return null
        val rest = json.substring(i + 1).trimStart()
        val digits = rest.takeWhile { it.isDigit() || it == '-' }
        return digits.toIntOrNull()
    }

    internal fun unescapeJson(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> {
                        sb.append('\n')
                        i += 2
                    }
                    'r' -> {
                        sb.append('\r')
                        i += 2
                    }
                    't' -> {
                        sb.append('\t')
                        i += 2
                    }
                    'b' -> {
                        sb.append('\b')
                        i += 2
                    }
                    'f' -> {
                        sb.append('\u000C')
                        i += 2
                    }
                    'u' -> {
                        val hex = s.substring(i + 2, minOf(i + 6, s.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null && hex.length == 4) {
                            sb.append(code.toChar())
                            i += 6
                        } else {
                            sb.append(n)
                            i += 2
                        }
                    }
                    else -> {
                        sb.append(n)
                        i += 2
                    }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    /**
     * Completion state machine fed by [jsPoll] results.
     *
     * Complete when ALL of these hold:
     *  - the last expected marker is present in the reply (for a single
     *    bubble, any non-empty reply counts — a 2-character answer with or
     *    without its marker is complete, never held back by length);
     *  - the site is not streaming;
     *  - the text has been unchanged for at least [stableMs] across polls.
     *
     * Any text change or streaming poll resets the stability clock.
     */
    class CompletionTracker(
        val expectedMarkers: Int,
        val stableMs: Long = 1500L,
    ) {
        private var lastText: String? = null
        private var stableSinceMs: Long = -1L
        private var pollsAtSameText: Int = 0

        var isComplete: Boolean = false
            private set

        fun reset() {
            lastText = null
            stableSinceMs = -1L
            pollsAtSameText = 0
            isComplete = false
        }

        /** Feed one poll; returns true once the reply is complete. */
        fun onPoll(poll: PollResult, nowMs: Long): Boolean {
            if (isComplete) return true
            val text = poll.text.trim()
            val markerOk = poll.hasLastMarker ||
                MarkerCodec.lastMarker(text) >= expectedMarkers ||
                (expectedMarkers <= 1 && text.isNotEmpty())
            if (!markerOk || poll.streaming || text.isEmpty()) {
                lastText = text
                stableSinceMs = -1L
                pollsAtSameText = 0
                return false
            }
            if (text != lastText) {
                lastText = text
                stableSinceMs = nowMs
                pollsAtSameText = 1
                return false
            }
            pollsAtSameText++
            if (stableSinceMs < 0L) stableSinceMs = nowMs
            if (pollsAtSameText >= 2 && nowMs - stableSinceMs >= stableMs) {
                isComplete = true
            }
            return isComplete
        }
    }
}
