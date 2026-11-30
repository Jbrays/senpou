package keiyoushi.network

import eu.kanade.tachiyomi.source.model.Page
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.ByteString.Companion.decodeBase64
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.security.MessageDigest

/** Decodes encrypted chapter payloads (`<b class="..." data-*="...">`) used by Manhwa-Latino and Manhwa-ES. */
object ManhwaChapterDecoder {
    private val attrArrayRegex = Regex(
        """\[\s*["']([^"']+)["']\s*,\s*["']([^"']+)["']\s*,\s*["']([^"']+)["']\s*,\s*["']([^"']+)["']\s*]""",
    )
    private val concatOrderRegex = Regex(
        """getAttribute\(\s*\w+\[(\d+)]\s*\)\s*\|\|\s*["']["']\s*\)\s*\+\s*\(\s*\w+\[\w+]\.getAttribute\(\s*\w+\[(\d+)]\s*""",
    )
    private val keyMatrixRegex = Regex(
        """=\s*(\[\s*\[\s*\d+(?:\s*,\s*\d+)*\s*](?:\s*,\s*\[\s*\d+(?:\s*,\s*\d+)*\s*])*\s*])\s*[;,]""",
    )
    private val keyJoinRegex = Regex("""\w+\(\s*\w+\[(\d+)]\s*\)""")
    private val sepDeclRegex = Regex("""(?:var\s+|,)\s*\w+\s*=\s*((?:["'][^"']*["']\s*\+\s*)*["'][^"']*["'])\s*[;,]""")
    private val stringLiteralRegex = Regex("""["']([^"']*)["']""")

    fun decodePages(document: Document, imageExtractor: (Element) -> String?): List<Page> {
        val scriptText = document.select("script")
            .mapNotNull { it.data().takeIf(String::isNotBlank) }
            .firstOrNull { it.contains("insertAdjacentHTML") && it.contains("querySelectorAll") }
            ?: return emptyList()

        val attrArray = attrArrayRegex.findAll(scriptText)
            .map { listOf(it.groupValues[1], it.groupValues[2], it.groupValues[3], it.groupValues[4]) }
            .firstOrNull { items -> items.count { it.startsWith("data-") } >= 2 }
            ?: return emptyList()

        val orderMatch = concatOrderRegex.find(scriptText)
        val dataAttrs = attrArray.filter { it.startsWith("data-") }
        val firstAttr = orderMatch?.groupValues?.get(1)?.toIntOrNull()?.let(attrArray::getOrNull)
            ?: dataAttrs.getOrNull(1)
            ?: return emptyList()
        val secondAttr = orderMatch?.groupValues?.get(2)?.toIntOrNull()?.let(attrArray::getOrNull)
            ?: dataAttrs.getOrNull(0)
            ?: return emptyList()

        val matrixMatch = keyMatrixRegex.find(scriptText) ?: return emptyList()
        val keyParts = parseIntMatrix(matrixMatch.groupValues[1]).map { codes ->
            codes.map { it.toChar() }.joinToString("")
        }

        val afterMatrix = scriptText.substring(matrixMatch.range.last + 1)
        val beforeReturn = afterMatrix.substringBefore("return function")
        val joinIndices = keyJoinRegex.findAll(beforeReturn).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
        if (joinIndices.isEmpty()) return emptyList()
        val key = joinIndices.mapNotNull { keyParts.getOrNull(it) }.joinToString("")

        val sepMatch = sepDeclRegex.findAll(beforeReturn).lastOrNull() ?: return emptyList()
        val separator = stringLiteralRegex.findAll(sepMatch.groupValues[1]).joinToString("") { it.groupValues[1] }

        val elements = document.select("[$firstAttr]")
        if (elements.isEmpty()) return emptyList()

        val pageUrls = mutableListOf<String>()
        for (element in elements) {
            val payload = element.attr(firstAttr) + element.attr(secondAttr)
            if (payload.isBlank()) continue

            val jsonText = decryptPayload(payload, separator, key) ?: continue
            val obj = runCatching { Json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: continue
            val isDecoy = obj["d"]?.jsonPrimitive?.intOrNull ?: 0
            if (isDecoy != 0) continue

            val htmlFragment = obj["t"]?.jsonPrimitive?.contentOrNull ?: continue
            val fragmentDoc = Jsoup.parseBodyFragment(htmlFragment, document.location())
            val img = fragmentDoc.selectFirst("img") ?: continue
            val url = imageExtractor(img)?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("data:image/svg") }
                ?: continue
            pageUrls.add(url)
        }

        return pageUrls.mapIndexed { index, url -> Page(index, document.location(), url) }
    }

    private fun parseIntMatrix(raw: String): List<List<Int>> {
        val inner = raw.trim().removePrefix("[").removeSuffix("]")
        return Regex("""\[([^\]]*)]""").findAll(inner).map { match ->
            match.groupValues[1].split(",").mapNotNull { it.trim().toIntOrNull() }
        }.toList()
    }

    private fun decryptPayload(encoded: String, separator: String, key: String): String? {
        val normalized = encoded.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        val rawBytes = padded.decodeBase64()?.toByteArray() ?: return null

        val digest = MessageDigest.getInstance("SHA-256")
        val keystream = ByteArray(rawBytes.size)
        var offset = 0
        var counter = 0
        while (offset < rawBytes.size) {
            val block = digest.digest("$counter$separator$key".toByteArray(Charsets.ISO_8859_1))
            val copyLen = minOf(block.size, rawBytes.size - offset)
            System.arraycopy(block, 0, keystream, offset, copyLen)
            offset += copyLen
            counter++
        }

        val out = ByteArray(rawBytes.size)
        for (i in rawBytes.indices) {
            out[i] = (rawBytes[i].toInt() xor keystream[i].toInt()).toByte()
        }
        return String(out, Charsets.UTF_8)
    }
}
