package org.zotero.android.screens.reader.readaloud

import com.google.gson.Gson
import com.google.gson.JsonObject
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.zotero.android.screens.reader.web.ReaderWebViewHandler
import timber.log.Timber
import javax.inject.Inject
import kotlin.coroutines.resume

data class ReadAloudSegment(
    val text: String,
    /** 0-based PDF page the segment starts on; null for EPUB / snapshots. */
    val pageIndex: Int?,
)

data class ReadAloudDocument(
    val segments: List<ReadAloudSegment>,
    /** Segment at the top of what the reader currently shows. */
    val visibleIndex: Int,
)

/**
 * Bridge to the Read Aloud support built into the bundled Zotero reader.
 *
 * The reader turns the document's structured text into sentence segments (dropping
 * citation markers, joining hyphenated words and paragraphs split across columns) and
 * can spotlight the active segment and keep it scrolled into view. Speech itself is
 * produced natively, since Android WebView has no speech synthesis.
 *
 * Results of async JS are exchanged through `window.__zoteroReadAloud` and polled,
 * which avoids exposing a JavascriptInterface to the documents loaded in the WebView.
 */
@ViewModelScoped
class ReadAloudWebBridge @Inject constructor(
    private val readerWebViewHandler: ReaderWebViewHandler,
    private val gson: Gson,
) {

    /** Returns "null" if the web view doesn't answer (e.g. destroyed or hidden). */
    private suspend fun evaluate(javascript: String): String {
        return withTimeoutOrNull(EVALUATE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                readerWebViewHandler.evaluateJavascript(javascript) { result ->
                    if (cont.isActive) cont.resume(result)
                }
            }
        } ?: "null"
    }

    /** Whether the reader page has created its document view, so it can take the SDT pack. */
    suspend fun isReaderReady(): Boolean = evaluate("!!window._view;") == "true"

    private suspend fun install() {
        evaluate(INSTALL_SCRIPT)
    }

    /** Builds sentence segments for the loaded document. The SDT pack must be set first. */
    suspend fun loadSegments(timeoutMs: Long = 120_000L): ReadAloudDocument {
        install()
        evaluate("window.__zoteroReadAloud.prepare();")
        val startedAt = System.currentTimeMillis()
        while (true) {
            val raw = evaluate("window.__zoteroReadAloud.result();")
            val json = decodeJsString(raw)
            if (json != null) {
                val result = gson.fromJson(json, JsonObject::class.java)
                when (result["status"]?.asString) {
                    "ready" -> return parseDocument(result)
                    "empty" -> throw ReadAloudException(ReadAloudError.noText)
                    "error" -> {
                        Timber.e("ReadAloudWebBridge: ${result["error"]?.asString}")
                        throw ReadAloudException(ReadAloudError.unavailable)
                    }
                }
            }
            if (System.currentTimeMillis() - startedAt > timeoutMs) {
                throw ReadAloudException(ReadAloudError.unavailable)
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    private fun parseDocument(result: JsonObject): ReadAloudDocument {
        val segments = result.getAsJsonArray("segments").map { element ->
            val obj = element.asJsonObject
            ReadAloudSegment(
                text = obj["t"]?.asString.orEmpty(),
                pageIndex = obj["p"]?.takeIf { !it.isJsonNull }?.asInt,
            )
        }
        val visibleIndex = result["start"]?.asInt ?: 0
        return ReadAloudDocument(segments = segments, visibleIndex = visibleIndex.coerceIn(0, (segments.size - 1).coerceAtLeast(0)))
    }

    /** Spotlights segment [index] in the document and scrolls to it if needed. */
    suspend fun showActive(index: Int, paused: Boolean) {
        evaluate("window.__zoteroReadAloud && window.__zoteroReadAloud.push($index, $paused, true);")
    }

    /** Removes the spotlight. */
    suspend fun clear() {
        evaluate("window.__zoteroReadAloud && window.__zoteroReadAloud.push(-1, true, false);")
    }

    /**
     * Index of a paragraph the user tapped "read from here" on, or null.
     * Also logs errors the reader raised while highlighting since the last call.
     */
    suspend fun takeJumpRequest(): Int? {
        val json = decodeJsString(evaluate("window.__zoteroReadAloud ? window.__zoteroReadAloud.poll() : null;"))
            ?: return null
        val result = gson.fromJson(json, JsonObject::class.java)
        result["error"]?.takeIf { !it.isJsonNull }?.let { Timber.e("ReadAloudWebBridge: reader error: ${it.asString}") }
        return result["jump"]?.asInt?.takeIf { it >= 0 }
    }

    private fun decodeJsString(raw: String?): String? {
        if (raw == null || raw == "null" || raw.isBlank()) return null
        return try {
            gson.fromJson(raw, String::class.java)
        } catch (e: Exception) {
            Timber.e(e, "ReadAloudWebBridge: unexpected result")
            null
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 150L
        const val EVALUATE_TIMEOUT_MS = 10_000L

        val INSTALL_SCRIPT = """
            (function () {
              if (window.__zoteroReadAloud) { return 'ok'; }
              var zra = { status: 'idle', error: null, segments: null, start: 0, jump: null, lastError: null };

              function report(e) {
                zra.lastError = String(e && e.stack || e);
              }
              window.__zoteroReadAloud = zra;

              function compareRefs(a, b) {
                var n = Math.min(a.length, b.length);
                for (var i = 0; i < n; i++) {
                  if (a[i] !== b[i]) { return a[i] < b[i] ? -1 : 1; }
                }
                return a.length - b.length;
              }

              function indexForPosition(position) {
                var segments = zra.segments;
                if (!segments || !position || !position.start) { return -1; }
                for (var i = 0; i < segments.length; i++) {
                  if (segments[i].position === position) { return i; }
                }
                for (var j = 0; j < segments.length; j++) {
                  if (compareRefs(segments[j].position.end, position.start) >= 0) { return j; }
                }
                return -1;
              }

              function views() {
                var root = window._view;
                if (!root) { return []; }
                return [root._view, root._sdtView].filter(function (v) {
                  return v && typeof v.setReadAloudState === 'function';
                });
              }

              function hook(view) {
                if (!view._options || view.__zoteroReadAloudHooked) { return; }
                var original = view._options.onSetReadAloudState;
                view._options.onSetReadAloudState = function (delta) {
                  try {
                    if (delta && delta.targetPosition) {
                      var index = indexForPosition(delta.targetPosition);
                      if (index >= 0) { zra.jump = index; }
                    }
                  } catch (e) { report(e); }
                  if (typeof original === 'function') {
                    try { original(delta); } catch (e) { report(e); }
                  }
                };
                view.__zoteroReadAloudHooked = true;
              }

              zra.prepare = function () {
                zra.status = 'loading';
                zra.error = null;
                (async function () {
                  try {
                    var root = window._view;
                    var segments = zra.segments;
                    if (!segments) {
                      segments = await root.getReadAloudSegments('sentence');
                      if (!segments || !segments.length) { zra.status = 'empty'; return; }
                      for (var i = 0; i < segments.length; i++) {
                        try { segments[i].sourcePosition = await root.sdtAnchorToPosition(segments[i].position); }
                        catch (e) { segments[i].sourcePosition = null; }
                      }
                      zra.segments = segments;
                    }
                    zra.start = 0;
                    try {
                      var block = await root.getVisibleBlockIndex();
                      if (Number.isInteger(block)) {
                        var index = indexForPosition({ start: [block], end: [block] });
                        if (index >= 0) { zra.start = index; }
                      }
                    } catch (e) {}
                    zra.status = 'ready';
                  } catch (e) {
                    zra.status = 'error';
                    zra.error = String(e && e.stack || e);
                  }
                })();
              };

              zra.result = function () {
                if (zra.status === 'loading' || zra.status === 'idle') { return null; }
                if (zra.status !== 'ready') { return JSON.stringify({ status: zra.status, error: zra.error }); }
                return JSON.stringify({
                  status: 'ready',
                  start: zra.start,
                  segments: zra.segments.map(function (s) {
                    var page = s.sourcePosition && typeof s.sourcePosition.pageIndex === 'number'
                      ? s.sourcePosition.pageIndex : null;
                    return { t: s.text, p: page };
                  })
                });
              };

              zra.push = function (index, paused, active) {
                var segments = zra.segments;
                if (!segments) { return; }
                var state = {
                  popupOpen: active,
                  active: active,
                  paused: paused,
                  segmentGranularity: 'sentence',
                  highlightGranularity: 'sentence',
                  segments: segments,
                  activeSegment: index >= 0 ? segments[index] || null : null,
                  activeWordSourcePosition: null,
                  lang: null,
                  lastSkipGranularity: null,
                  annotationPopup: null
                };
                views().forEach(function (view) {
                  try {
                    hook(view);
                    Promise.resolve(view.setReadAloudState(state)).catch(report);
                  } catch (e) { report(e); }
                });
              };

              zra.poll = function () {
                var result = JSON.stringify({ jump: zra.jump === null ? -1 : zra.jump, error: zra.lastError });
                zra.jump = null;
                zra.lastError = null;
                return result;
              };
              return 'ok';
            })();
        """.trimIndent()
    }
}

enum class ReadAloudError {
    unavailable,
    noText,
    noVoice,
}

class ReadAloudException(val error: ReadAloudError) : Exception(error.name)
