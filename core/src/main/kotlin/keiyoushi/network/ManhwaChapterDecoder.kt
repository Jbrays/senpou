package keiyoushi.network

import app.cash.quickjs.QuickJs
import eu.kanade.tachiyomi.source.model.Page
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException

/** Decodes encrypted chapter payloads by executing the page's own decoder script in QuickJS. */
object ManhwaChapterDecoder {
    fun hasDecoderScript(document: Document): Boolean = findDecoderScript(document) != null

    fun decodePages(document: Document, imageExtractor: (Element) -> String?): List<Page> {
        val scriptText = findDecoderScript(document) ?: return emptyList()

        val root = document.selectFirst(".reading-content") ?: document
        val rawNodes = JsonArray(
            root.allElements.mapNotNull { el ->
                val attrs = el.attributes().associate { it.key to JsonPrimitive(it.value) }
                if (attrs.keys.none { it.startsWith("data-") }) return@mapNotNull null
                JsonObject(
                    mapOf(
                        "tag" to JsonPrimitive(el.tagName().uppercase()),
                        "cls" to JsonPrimitive(el.className()),
                        "attrs" to JsonObject(attrs),
                    ),
                )
            },
        )
        if (rawNodes.isEmpty()) {
            throw IOException("Decoder script found, but no encrypted nodes inside .reading-content")
        }

        val shimJs = buildString {
            append(
                """
                globalThis.atob = function(input) {
                    var chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=";
                    var str = String(input).replace(/=+$/, "");
                    var output = "";
                    for (var bc = 0, bs = 0, buffer, i = 0; (buffer = str.charAt(i++)); ~buffer && (bs = bc % 4 ? bs * 64 + buffer : buffer, bc++ % 4) ? output += String.fromCharCode(255 & bs >> (-2 * bc & 6)) : 0) {
                        buffer = chars.indexOf(buffer);
                    }
                    return output;
                };
                globalThis.__results = [];
                globalThis.__raw =
                """.trimIndent(),
            )
            append(rawNodes.toString())
            append(
                """
                ;
                globalThis.__nodes = globalThis.__raw.map(function(item) {
                    var grandParent = { nodeType: 1, removeChild: function() {}, previousSibling: null };
                    var classes = item.cls ? item.cls.trim().split(/\s+/) : [];
                    return {
                        nodeType: 1,
                        tagName: item.tag,
                        className: item.cls,
                        classList: { contains: function(c) { return classes.indexOf(c) !== -1; } },
                        _attrs: item.attrs,
                        previousSibling: null,
                        parentNode: {
                            nodeType: 1,
                            tagName: "DIV",
                            firstChild: null,
                            className: "",
                            parentNode: grandParent,
                            classList: { contains: function() { return true; } },
                            replaceChild: function() {},
                            removeChild: function() {}
                        },
                        getAttribute: function(name) {
                            return Object.prototype.hasOwnProperty.call(this._attrs, name) ? this._attrs[name] : null;
                        },
                        hasAttribute: function(name) {
                            return Object.prototype.hasOwnProperty.call(this._attrs, name);
                        },
                        insertAdjacentHTML: function(pos, html) {
                            globalThis.__results.push(html);
                        }
                    };
                });
                globalThis.document = {
                    currentScript: null,
                    head: {},
                    createElement: function(tag) {
                        return { tagName: String(tag).toUpperCase(), firstChild: null, appendChild: function() {} };
                    },
                    getElementsByTagName: function() { return []; },
                    querySelectorAll: function(sel) {
                        var s = String(sel).trim();
                        var mAttr = /^\[([^\]=]+)\]$/.exec(s);
                        if (mAttr) {
                            var attr = mAttr[1];
                            return globalThis.__nodes.filter(function(n) { return n.getAttribute(attr) !== null; });
                        }
                        var mTagCls = /^([a-zA-Z0-9_-]*)\.([a-zA-Z0-9_-]+)$/.exec(s);
                        if (mTagCls) {
                            var tag = mTagCls[1].toUpperCase();
                            var cls = mTagCls[2];
                            return globalThis.__nodes.filter(function(n) {
                                return (!tag || n.tagName === tag) && n.classList.contains(cls);
                            });
                        }
                        return globalThis.__nodes;
                    }
                };
                """.trimIndent(),
            )
        }

        val resultJson = try {
            QuickJs.create().use { quickJs ->
                quickJs.evaluate(shimJs)
                quickJs.evaluate(scriptText)
                quickJs.evaluate("JSON.stringify(globalThis.__results)") as? String
            }
        } catch (t: Throwable) {
            throw IOException("QuickJS error: ${t.javaClass.simpleName}: ${t.message}", t)
        } ?: throw IOException("QuickJS returned null result")

        val fragments = Json.parseToJsonElement(resultJson).jsonArray
            .mapNotNull { it.jsonPrimitive.contentOrNull }

        val pageUrls = fragments.mapNotNull { htmlFragment ->
            val fragmentDoc = Jsoup.parseBodyFragment(htmlFragment, document.location())
            val img = fragmentDoc.selectFirst("img") ?: return@mapNotNull null
            extractImageUrl(img, imageExtractor)
        }

        if (pageUrls.isEmpty()) {
            throw IOException("Decoder produced 0 pages (fragments=${fragments.size}, nodes=${rawNodes.size})")
        }

        return pageUrls.mapIndexed { index, url -> Page(index, document.location(), url) }
    }

    private fun findDecoderScript(document: Document): String? = document.select("script")
        .mapNotNull { it.data().takeIf(String::isNotBlank) }
        .firstOrNull { it.contains("insertAdjacentHTML") && it.contains("querySelectorAll") }

    private fun extractImageUrl(img: Element, imageExtractor: (Element) -> String?): String? {
        val raw = listOf("data-lzl-src", "data-src", "data-lazy-src", "src")
            .firstNotNullOfOrNull { attr -> img.attr(attr).trim().takeIf(String::isNotBlank) }
            ?: imageExtractor(img)?.trim()
            ?: return null
        if (raw.startsWith("data:image/svg")) return null
        return when {
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            raw.startsWith("//") -> "https:$raw"
            else -> imageExtractor(img)?.trim()?.takeIf(String::isNotBlank) ?: raw
        }
    }
}
