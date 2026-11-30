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

/** Decodes encrypted chapter payloads by executing the page's own decoder script in QuickJS. */
object ManhwaChapterDecoder {
    fun decodePages(document: Document, imageExtractor: (Element) -> String?): List<Page> {
        val scriptText = document.select("script")
            .mapNotNull { it.data().takeIf(String::isNotBlank) }
            .firstOrNull { it.contains("insertAdjacentHTML") && it.contains("querySelectorAll") }
            ?: return emptyList()

        val root = document.selectFirst(".reading-content") ?: document
        val rawNodes = JsonArray(
            root.allElements.mapNotNull { el ->
                val dataAttrs = el.attributes()
                    .filter { it.key.startsWith("data-") }
                    .associate { it.key to JsonPrimitive(it.value) }
                if (dataAttrs.isEmpty()) return@mapNotNull null
                JsonObject(
                    mapOf(
                        "tag" to JsonPrimitive(el.tagName().uppercase()),
                        "cls" to JsonPrimitive(el.className()),
                        "attrs" to JsonObject(dataAttrs),
                    ),
                )
            },
        )
        if (rawNodes.isEmpty()) return emptyList()

        val jsProgram = buildString {
            append(
                """
                if (typeof atob !== "function") {
                    var atob = function(input) {
                        var chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=";
                        var str = String(input).replace(/=+$/, "");
                        var output = "";
                        for (var bc = 0, bs = 0, buffer, i = 0; (buffer = str.charAt(i++)); ~buffer && (bs = bc % 4 ? bs * 64 + buffer : buffer, bc++ % 4) ? output += String.fromCharCode(255 & bs >> (-2 * bc & 6)) : 0) {
                            buffer = chars.indexOf(buffer);
                        }
                        return output;
                    };
                }
                var __results = [];
                var __raw =
                """.trimIndent(),
            )
            append(rawNodes.toString())
            append(
                """
                ;
                var __nodes = __raw.map(function(item) {
                    var grandParent = { nodeType: 1, removeChild: function() {}, previousSibling: null };
                    return {
                        nodeType: 1,
                        tagName: item.tag,
                        className: item.cls,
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
                        insertAdjacentHTML: function(pos, html) {
                            __results.push(html);
                        }
                    };
                });
                var document = {
                    currentScript: null,
                    head: {},
                    createElement: function(tag) {
                        return { tagName: String(tag).toUpperCase(), firstChild: null, appendChild: function() {} };
                    },
                    getElementsByTagName: function() { return []; },
                    querySelectorAll: function(sel) {
                        var m = /^\[([^\]]+)\]$/.exec(sel);
                        if (m) {
                            var attr = m[1];
                            return __nodes.filter(function(n) { return n.getAttribute(attr) !== null; });
                        }
                        return __nodes;
                    }
                };
                """.trimIndent(),
            )
            append("\n")
            append(scriptText)
            append("\nJSON.stringify(__results);")
        }

        val resultJson = runCatching {
            QuickJs.create().use { quickJs ->
                quickJs.evaluate(jsProgram) as? String
            }
        }.getOrNull() ?: return emptyList()

        val fragments = runCatching {
            Json.parseToJsonElement(resultJson).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
        }.getOrNull() ?: return emptyList()

        val pageUrls = fragments.mapNotNull { htmlFragment ->
            val fragmentDoc = Jsoup.parseBodyFragment(htmlFragment, document.location())
            val img = fragmentDoc.selectFirst("img") ?: return@mapNotNull null
            imageExtractor(img)?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("data:image/svg") }
        }

        return pageUrls.mapIndexed { index, url -> Page(index, document.location(), url) }
    }
}
