package com.myreader.feature.pdf

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.zip.Inflater
import kotlin.math.min

data class PdfOutlineNode(
    val title: String,
    val pageIndex: Int,
    val depth: Int
)

data class PdfSearchHit(
    val pageIndex: Int,
    val snippet: String
)

object PdfSpreadLogic {
    fun stepForNext(currentPage: Int, totalPages: Int, coverAlone: Boolean): Int {
        if (totalPages <= 1) return 1
        if (coverAlone && currentPage == 0) return 1
        return if (currentPage + 1 < totalPages) 2 else 1
    }

    fun prevPage(currentPage: Int, coverAlone: Boolean): Int {
        if (currentPage <= 0) return 0
        if (coverAlone && currentPage == 1) return 0
        return (currentPage - 2).coerceAtLeast(if (coverAlone) 1 else 0)
    }

    fun hasSecondPage(currentPage: Int, totalPages: Int, coverAlone: Boolean): Boolean {
        if (coverAlone && currentPage == 0) return false
        return currentPage + 1 < totalPages
    }
}

/**
 * Pure-Kotlin PDF structure & text engine:
 * - Outlines (/Outlines -> multi-level TOC)
 * - Page text extraction (FlateDecode + ToUnicode CMap + BT..ET/Tj/TJ) & full-text search
 * - Encryption detection & Standard Security Handler (RC4-40/128) decryption
 */
object PdfStructureEngine {

    private val STD_PADDING = byteArrayOf(
        0x28, 0xBF.toByte(), 0x4E, 0x5E, 0x4E, 0x75, 0x8A.toByte(), 0x41,
        0x64, 0x00, 0x4E, 0x56, 0xFF.toByte(), 0xFA.toByte(), 0x01, 0x08,
        0x2E, 0x2E, 0x00, 0xB6.toByte(), 0xD0.toByte(), 0x68, 0x3E, 0x80.toByte(),
        0x2F, 0x0C, 0xA9.toByte(), 0xFE.toByte(), 0x64, 0x53, 0x69, 0x7A
    )

    private val OBJ_REGEX = Regex("""(?s)(?:^|[\r\n])\s*(\d+)\s+(\d+)\s+obj\b(.*?)endobj""")
    private val TRAILER_ENCRYPT_REGEX = Regex("""/Encrypt\s+(\d+)\s+(\d+)\s+R""")
    private val TRAILER_ID_REGEX = Regex("""/ID\s*\[\s*<([0-9A-Fa-f]+)>""")
    private val CATALOG_REGEX = Regex("""/Type\s*/Catalog\b""")

    fun isEncryptedPdf(bytes: ByteArray): Boolean {
        val tailStart = (bytes.size - 16384).coerceAtLeast(0)
        val tail = String(bytes, tailStart, bytes.size - tailStart, Charsets.ISO_8859_1)
        if (TRAILER_ENCRYPT_REGEX.containsMatchIn(tail)) return true
        val head = String(bytes, 0, min(bytes.size, 32768), Charsets.ISO_8859_1)
        return TRAILER_ENCRYPT_REGEX.containsMatchIn(head)
    }

    /**
     * Decrypt Standard Security Handler RC4 (R=2/3/4) PDF to an unencrypted copy for native PdfRenderer.
     * Returns false when password is incorrect or cipher is unsupported (e.g. AESV3).
     */
    fun decryptStandardPdf(bytes: ByteArray, password: String, outputFile: File): Boolean {
        val objects = parseObjects(bytes)
        val text = String(bytes, Charsets.ISO_8859_1)
        val encRef = TRAILER_ENCRYPT_REGEX.findAll(text).lastOrNull()?.let {
            it.groupValues[1].toIntOrNull() to it.groupValues[2].toIntOrNull()
        } ?: return false
        val encBody = objects[encRef.first] ?: return false
        if (encBody.contains("/AESV3") || encBody.contains("/AESV2")) return false

        val v = Regex("""/V\s+(\d+)""").find(encBody)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val r = Regex("""/R\s+(\d+)""").find(encBody)?.groupValues?.get(1)?.toIntOrNull() ?: 2
        if (r > 4 || v > 4) return false

        val lengthBits = Regex("""/Length\s+(\d+)""").find(encBody)?.groupValues?.get(1)?.toIntOrNull() ?: 40
        val keyLen = if (r == 2) 5 else (lengthBits / 8).coerceIn(5, 16)
        val pInt = Regex("""/P\s+(-?\d+)""").find(encBody)?.groupValues?.get(1)?.toLongOrNull()?.toInt() ?: -4
        val oBytes = extractPdfStringBytes(encBody, "O") ?: return false
        val uBytes = extractPdfStringBytes(encBody, "U") ?: return false
        val idHex = TRAILER_ID_REGEX.findAll(text).lastOrNull()?.groupValues?.get(1).orEmpty()
        val idBytes = hexToBytes(idHex)

        val fileKey = deriveUserKey(password.toByteArray(Charsets.ISO_8859_1), oBytes, pInt, idBytes, r, keyLen)
        val ok = verifyUserKey(fileKey, uBytes, idBytes, r)
        if (!ok) return false

        // Rebuild plain PDF objects with decrypted streams & strings and fresh xref
        val sb = ByteArrayOutputStream(bytes.size)
        sb.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
        val offsets = linkedMapOf<Int, Int>()
        val catalogObjNum = objects.entries.firstOrNull { CATALOG_REGEX.containsMatchIn(it.value) }?.key
            ?: Regex("""/Root\s+(\d+)\s+\d+\s+R""").findAll(text).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
            ?: 1

        for ((objNum, rawBody) in objects.toSortedMap()) {
            if (objNum == encRef.first) continue
            offsets[objNum] = sb.size()
            val objKey = computeObjectKey(fileKey, objNum, 0)
            val decryptedObj = decryptObjectContent(rawBody, objKey)
            sb.write("$objNum 0 obj\n".toByteArray(Charsets.US_ASCII))
            sb.write(decryptedObj)
            sb.write("\nendobj\n".toByteArray(Charsets.US_ASCII))
        }

        val xrefStart = sb.size()
        val maxObj = offsets.keys.maxOrNull() ?: 0
        sb.write("xref\n0 ${maxObj + 1}\n".toByteArray(Charsets.US_ASCII))
        sb.write("0000000000 65535 f \n".toByteArray(Charsets.US_ASCII))
        for (i in 1..maxObj) {
            val off = offsets[i]
            if (off != null) {
                sb.write(String.format("%010d 00000 n \n", off).toByteArray(Charsets.US_ASCII))
            } else {
                sb.write("0000000000 65535 f \n".toByteArray(Charsets.US_ASCII))
            }
        }
        sb.write("trailer\n<< /Size ${maxObj + 1} /Root $catalogObjNum 0 R >>\nstartxref\n$xrefStart\n%%EOF\n".toByteArray(Charsets.US_ASCII))
        outputFile.writeBytes(sb.toByteArray())
        return true
    }

    fun extractOutlines(bytes: ByteArray): List<PdfOutlineNode> {
        val objects = parseObjects(bytes)
        if (objects.isEmpty()) return emptyList()
        val pageIndexByObj = buildPageObjectMap(objects)
        val catalog = objects.values.firstOrNull { CATALOG_REGEX.containsMatchIn(it) } ?: return emptyList()
        val outlinesRef = Regex("""/Outlines\s+(\d+)\s+\d+\s+R""").find(catalog)?.groupValues?.get(1)?.toIntOrNull()
            ?: return emptyList()
        val rootBody = objects[outlinesRef] ?: return emptyList()
        val firstRef = Regex("""/First\s+(\d+)\s+\d+\s+R""").find(rootBody)?.groupValues?.get(1)?.toIntOrNull()
            ?: return emptyList()

        val result = mutableListOf<PdfOutlineNode>()
        val visited = HashSet<Int>()

        fun walk(objId: Int?, depth: Int) {
            var cur = objId
            while (cur != null && visited.add(cur) && result.size < 400) {
                val body = objects[cur] ?: break
                val title = extractPdfTitle(body)
                val destPage = resolveOutlineDestPage(body, objects, pageIndexByObj)
                if (title.isNotBlank() && destPage >= 0) {
                    result.add(PdfOutlineNode(title = title, pageIndex = destPage, depth = depth))
                }
                val childFirst = Regex("""/First\s+(\d+)\s+\d+\s+R""").find(body)?.groupValues?.get(1)?.toIntOrNull()
                if (childFirst != null && depth < 6) {
                    walk(childFirst, depth + 1)
                }
                cur = Regex("""/Next\s+(\d+)\s+\d+\s+R""").find(body)?.groupValues?.get(1)?.toIntOrNull()
            }
        }
        walk(firstRef, 0)
        return result
    }

    fun extractPageTexts(bytes: ByteArray): List<String> {
        val objects = parseObjects(bytes)
        if (objects.isEmpty()) return emptyList()
        val orderedPages = orderedPageObjects(objects)
        return orderedPages.map { pageObjId ->
            val pageBody = objects[pageObjId].orEmpty()
            val cmaps = collectFontCMaps(pageBody, objects)
            val contentIds = extractContentStreamRefs(pageBody)
            buildString {
                for (cid in contentIds) {
                    val streamObj = objects[cid] ?: continue
                    val rawStream = extractStreamBytes(streamObj) ?: continue
                    val decoded = if (streamObj.contains("/FlateDecode")) inflateQuiet(rawStream) else rawStream
                    if (decoded.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(extractTextOperators(decoded, cmaps))
                    }
                }
            }.trim()
        }
    }

    fun searchPages(pageTexts: List<String>, query: String, maxHits: Int = 80): List<PdfSearchHit> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        val hits = mutableListOf<PdfSearchHit>()
        for ((idx, text) in pageTexts.withIndex()) {
            if (text.isEmpty()) continue
            val pos = text.indexOf(needle, ignoreCase = true)
            if (pos >= 0) {
                val start = (pos - 24).coerceAtLeast(0)
                val end = (pos + needle.length + 48).coerceAtMost(text.length)
                val snippet = text.substring(start, end).replace('\n', ' ').trim()
                hits.add(PdfSearchHit(pageIndex = idx, snippet = snippet))
                if (hits.size >= maxHits) break
            }
        }
        return hits
    }

    private fun parseObjects(bytes: ByteArray): Map<Int, String> {
        val raw = String(bytes, Charsets.ISO_8859_1)
        val map = LinkedHashMap<Int, String>()
        for (match in OBJ_REGEX.findAll(raw)) {
            val id = match.groupValues[1].toIntOrNull() ?: continue
            map[id] = match.groupValues[3]
        }
        return map
    }

    private fun orderedPageObjects(objects: Map<Int, String>): List<Int> {
        val catalog = objects.values.firstOrNull { CATALOG_REGEX.containsMatchIn(it) } ?: return emptyList()
        val rootPages = Regex("""/Pages\s+(\d+)\s+\d+\s+R""").find(catalog)?.groupValues?.get(1)?.toIntOrNull()
            ?: return emptyList()
        val result = mutableListOf<Int>()
        val visited = HashSet<Int>()

        fun walkPages(nodeId: Int) {
            if (!visited.add(nodeId) || result.size > 20000) return
            val body = objects[nodeId] ?: return
            val kidsMatch = Regex("""(?s)/Kids\s*\[(.*?)\]""").find(body)
            if (kidsMatch != null && !body.contains("/Type /Page\n") && !body.contains("/Type/Page") && !Regex("""/Type\s*/Page(?![a-zA-Z])""").containsMatchIn(body)) {
                for (ref in Regex("""(\d+)\s+\d+\s+R""").findAll(kidsMatch.groupValues[1])) {
                    val childId = ref.groupValues[1].toIntOrNull() ?: continue
                    walkPages(childId)
                }
            } else if (kidsMatch != null && Regex("""/Type\s*/Pages\b""").containsMatchIn(body)) {
                for (ref in Regex("""(\d+)\s+\d+\s+R""").findAll(kidsMatch.groupValues[1])) {
                    val childId = ref.groupValues[1].toIntOrNull() ?: continue
                    walkPages(childId)
                }
            } else {
                result.add(nodeId)
            }
        }
        walkPages(rootPages)
        return result
    }

    private fun buildPageObjectMap(objects: Map<Int, String>): Map<Int, Int> {
        val map = HashMap<Int, Int>()
        orderedPageObjects(objects).forEachIndexed { idx, objId -> map[objId] = idx }
        return map
    }

    private fun resolveOutlineDestPage(
        body: String,
        objects: Map<Int, String>,
        pageIndexByObj: Map<Int, Int>
    ): Int {
        val directRef = Regex("""/Dest\s*\[\s*(\d+)\s+\d+\s+R""").find(body)?.groupValues?.get(1)?.toIntOrNull()
        if (directRef != null) return pageIndexByObj[directRef] ?: -1

        val actionRef = Regex("""/A\s+(\d+)\s+\d+\s+R""").find(body)?.groupValues?.get(1)?.toIntOrNull()
        val actionBody = actionRef?.let { objects[it] } ?: body
        val dRef = Regex("""/D\s*\[\s*(\d+)\s+\d+\s+R""").find(actionBody)?.groupValues?.get(1)?.toIntOrNull()
        if (dRef != null) return pageIndexByObj[dRef] ?: -1
        return -1
    }

    private fun extractPdfTitle(body: String): String {
        val literal = Regex("""/Title\s*\(([^)\\]*(?:\\.[^)\\]*)*)\)""").find(body)?.groupValues?.get(1)
        if (literal != null) {
            val raw = unescapePdfLiteral(literal)
            return decodePdfStringBytes(raw)
        }
        val hex = Regex("""/Title\s*<([0-9A-Fa-f\s]+)>""").find(body)?.groupValues?.get(1)
        if (hex != null) {
            return decodePdfStringBytes(hexToBytes(hex))
        }
        return ""
    }

    private fun extractContentStreamRefs(pageBody: String): List<Int> {
        val single = Regex("""/Contents\s+(\d+)\s+\d+\s+R""").find(pageBody)?.groupValues?.get(1)?.toIntOrNull()
        if (single != null) return listOf(single)
        val arr = Regex("""(?s)/Contents\s*\[(.*?)\]""").find(pageBody)?.groupValues?.get(1) ?: return emptyList()
        return Regex("""(\d+)\s+\d+\s+R""").findAll(arr).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
    }

    private fun collectFontCMaps(pageBody: String, objects: Map<Int, String>): Map<String, Map<Int, String>> {
        val fontMaps = HashMap<String, Map<Int, String>>()
        val fontDictRef = Regex("""/Font\s+(\d+)\s+\d+\s+R""").find(pageBody)?.groupValues?.get(1)?.toIntOrNull()
        val fontSection = fontDictRef?.let { objects[it] }
            ?: Regex("""(?s)/Font\s*<<(.*?)>>""").find(pageBody)?.groupValues?.get(1)
            ?: return fontMaps
        for (m in Regex("""/([A-Za-z0-9_+.\-]+)\s+(\d+)\s+\d+\s+R""").findAll(fontSection)) {
            val fontName = m.groupValues[1]
            val fontObj = objects[m.groupValues[2].toIntOrNull()] ?: continue
            val toUniRef = Regex("""/ToUnicode\s+(\d+)\s+\d+\s+R""").find(fontObj)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val uniObj = objects[toUniRef] ?: continue
            val raw = extractStreamBytes(uniObj) ?: continue
            val cmapBytes = if (uniObj.contains("/FlateDecode")) inflateQuiet(raw) else raw
            val cmap = parseToUnicodeCMap(String(cmapBytes, Charsets.ISO_8859_1))
            if (cmap.isNotEmpty()) fontMaps[fontName] = cmap
        }
        return fontMaps
    }

    private fun parseToUnicodeCMap(cmapText: String): Map<Int, String> {
        val map = HashMap<Int, String>()
        for (sec in Regex("""(?s)beginbfchar(.*?)endbfchar""").findAll(cmapText)) {
            for (pair in Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""").findAll(sec.groupValues[1])) {
                val src = pair.groupValues[1].toIntOrNull(16) ?: continue
                val dst = String(hexToBytes(pair.groupValues[2]), Charsets.UTF_16BE)
                map[src] = dst
            }
        }
        for (sec in Regex("""(?s)beginbfrange(.*?)endbfrange""").findAll(cmapText)) {
            for (line in Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""").findAll(sec.groupValues[1])) {
                val start = line.groupValues[1].toIntOrNull(16) ?: continue
                val end = line.groupValues[2].toIntOrNull(16) ?: continue
                val targetStart = line.groupValues[3].toIntOrNull(16) ?: continue
                val span = (end - start).coerceIn(0, 512)
                for (i in 0..span) {
                    map[start + i] = String(Character.toChars(targetStart + i))
                }
            }
        }
        return map
    }

    private fun extractTextOperators(stream: ByteArray, cmaps: Map<String, Map<Int, String>>): String {
        val text = String(stream, Charsets.ISO_8859_1)
        val out = StringBuilder()
        var currentFont: String? = null
        val tfRegex = Regex("""/([A-Za-z0-9_+.\-]+)\s+[\d.]+\s+Tf""")
        val opRegex = Regex("""(?s)/([A-Za-z0-9_+.\-]+)\s+[\d.]+\s+Tf|(\((?:\\.|[^\\()])*\)|<[0-9A-Fa-f\s]+>)\s*(?:Tj|'|")|\[((?:[^\[\]]|\((?:\\.|[^\\()])*\))*)\]\s*TJ|\bT\*|\bTd\b|\bTD\b""")

        for (m in opRegex.findAll(text)) {
            val whole = m.value
            val fontName = m.groupValues[1]
            if (fontName.isNotEmpty() && tfRegex.matches(whole)) {
                currentFont = fontName
                continue
            }
            if (whole == "T*" || whole == "Td" || whole == "TD") {
                if (out.isNotEmpty() && !out.endsWith('\n') && !out.endsWith(' ')) out.append(' ')
                continue
            }
            val singleToken = m.groupValues[2]
            if (singleToken.isNotEmpty()) {
                out.append(decodeOperand(singleToken, currentFont?.let { cmaps[it] }))
                continue
            }
            val arrayBody = m.groupValues[3]
            if (arrayBody.isNotEmpty()) {
                for (tok in Regex("""\((?:\\.|[^\\()])*\)|<[0-9A-Fa-f\s]+>|-?\d+(?:\.\d+)?""").findAll(arrayBody)) {
                    val v = tok.value
                    if (v.startsWith("(") || v.startsWith("<")) {
                        out.append(decodeOperand(v, currentFont?.let { cmaps[it] }))
                    } else {
                        val kern = v.toDoubleOrNull() ?: 0.0
                        if (kern < -180 && out.isNotEmpty() && !out.endsWith(' ')) out.append(' ')
                    }
                }
                if (out.isNotEmpty() && !out.endsWith('\n')) out.append('\n')
            }
        }
        return out.toString().replace(Regex("""[ \t]{2,}"""), " ").trim()
    }

    private fun decodeOperand(token: String, cmap: Map<Int, String>?): String {
        val rawBytes = if (token.startsWith("(") && token.endsWith(")")) {
            unescapePdfLiteral(token.substring(1, token.length - 1))
        } else if (token.startsWith("<") && token.endsWith(">")) {
            hexToBytes(token.substring(1, token.length - 1))
        } else {
            return ""
        }
        if (cmap != null && cmap.isNotEmpty()) {
            // Try 2-byte big-endian codes first when even length matches keys > 255
            val twoByte = rawBytes.size >= 2 && rawBytes.size % 2 == 0 && (
                cmap.keys.any { it > 0xFF } ||
                    (cmap.containsKey(((rawBytes[0].toInt() and 0xFF) shl 8) or (rawBytes[1].toInt() and 0xFF)))
                )
            val sb = StringBuilder()
            if (twoByte) {
                var i = 0
                while (i + 1 < rawBytes.size) {
                    val code = ((rawBytes[i].toInt() and 0xFF) shl 8) or (rawBytes[i + 1].toInt() and 0xFF)
                    sb.append(cmap[code] ?: "")
                    i += 2
                }
                if (sb.isNotEmpty()) return sb.toString()
            }
            for (b in rawBytes) {
                val code = b.toInt() and 0xFF
                sb.append(cmap[code] ?: (code.toChar().toString()))
            }
            return sb.toString()
        }
        return decodePdfStringBytes(rawBytes)
    }

    private fun extractStreamBytes(objBody: String): ByteArray? {
        val idx = objBody.indexOf("stream")
        if (idx < 0) return null
        var start = idx + 6
        if (start < objBody.length && objBody[start] == '\r') start++
        if (start < objBody.length && objBody[start] == '\n') start++
        val end = objBody.lastIndexOf("endstream")
        if (end <= start) return null
        var actualEnd = end
        while (actualEnd > start && (objBody[actualEnd - 1] == '\n' || objBody[actualEnd - 1] == '\r')) {
            actualEnd--
        }
        return objBody.substring(start, actualEnd).toByteArray(Charsets.ISO_8859_1)
    }

    private fun inflateQuiet(data: ByteArray): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(data.size * 2)
            val buf = ByteArray(8192)
            while (!inflater.finished() && out.size() < 16 * 1024 * 1024) {
                val n = inflater.inflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } catch (_: Exception) {
            ByteArray(0)
        } finally {
            inflater.end()
        }
    }

    private fun unescapePdfLiteral(raw: String): ByteArray {
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                val next = raw[++i]
                when (next) {
                    'n' -> out.write('\n'.code)
                    'r' -> out.write('\r'.code)
                    't' -> out.write('\t'.code)
                    'b' -> out.write('\b'.code)
                    'f' -> out.write(0x0C)
                    '(', ')', '\\' -> out.write(next.code)
                    in '0'..'7' -> {
                        var oct = next.code - '0'.code
                        repeat(2) {
                            if (i + 1 < raw.length && raw[i + 1] in '0'..'7') {
                                oct = oct * 8 + (raw[++i].code - '0'.code)
                            }
                        }
                        out.write(oct and 0xFF)
                    }
                    '\r' -> if (i + 1 < raw.length && raw[i + 1] == '\n') i++
                    '\n' -> {}
                    else -> out.write(next.code and 0xFF)
                }
            } else {
                out.write(c.code and 0xFF)
            }
            i++
        }
        return out.toByteArray()
    }

    private fun decodePdfStringBytes(raw: ByteArray): String {
        if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16BE)
        }
        if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16LE)
        }
        return String(raw, Charsets.UTF_8).let { utf ->
            if (utf.contains('\uFFFD')) String(raw, Charset.forName("GBK")) else utf
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(Regex("""\s+"""), "")
        val padded = if (clean.length % 2 == 1) "${clean}0" else clean
        return ByteArray(padded.length / 2) { i ->
            padded.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
        }
    }

    private fun extractPdfStringBytes(body: String, key: String): ByteArray? {
        val lit = Regex("""/$key\s*\(([^)\\]*(?:\\.[^)\\]*)*)\)""").find(body)?.groupValues?.get(1)
        if (lit != null) return unescapePdfLiteral(lit)
        val hex = Regex("""/$key\s*<([0-9A-Fa-f\s]+)>""").find(body)?.groupValues?.get(1)
        if (hex != null) return hexToBytes(hex)
        return null
    }

    private fun deriveUserKey(
        password: ByteArray,
        oEntry: ByteArray,
        pInt: Int,
        idBytes: ByteArray,
        revision: Int,
        keyLen: Int
    ): ByteArray {
        val padded = ByteArray(32)
        val copyLen = min(password.size, 32)
        System.arraycopy(password, 0, padded, 0, copyLen)
        if (copyLen < 32) System.arraycopy(STD_PADDING, 0, padded, copyLen, 32 - copyLen)

        val md5 = MessageDigest.getInstance("MD5")
        md5.update(padded)
        md5.update(oEntry.copyOf(32))
        md5.update(
            byteArrayOf(
                (pInt and 0xFF).toByte(),
                ((pInt ushr 8) and 0xFF).toByte(),
                ((pInt ushr 16) and 0xFF).toByte(),
                ((pInt ushr 24) and 0xFF).toByte()
            )
        )
        md5.update(idBytes)
        var digest = md5.digest()
        if (revision >= 3) {
            repeat(50) {
                md5.reset()
                md5.update(digest, 0, keyLen)
                digest = md5.digest()
            }
        }
        return digest.copyOf(keyLen)
    }

    private fun verifyUserKey(fileKey: ByteArray, uEntry: ByteArray, idBytes: ByteArray, revision: Int): Boolean {
        return if (revision == 2) {
            val check = rc4(fileKey, STD_PADDING)
            check.contentEquals(uEntry.copyOf(32))
        } else {
            val md5 = MessageDigest.getInstance("MD5")
            md5.update(STD_PADDING)
            md5.update(idBytes)
            var enc = rc4(fileKey, md5.digest())
            for (i in 1..19) {
                val k = ByteArray(fileKey.size) { idx -> (fileKey[idx].toInt() xor i).toByte() }
                enc = rc4(k, enc)
            }
            uEntry.size >= 16 && enc.copyOf(16).contentEquals(uEntry.copyOf(16))
        }
    }

    private fun computeObjectKey(fileKey: ByteArray, objNum: Int, genNum: Int): ByteArray {
        val md5 = MessageDigest.getInstance("MD5")
        md5.update(fileKey)
        md5.update(
            byteArrayOf(
                (objNum and 0xFF).toByte(),
                ((objNum ushr 8) and 0xFF).toByte(),
                ((objNum ushr 16) and 0xFF).toByte(),
                (genNum and 0xFF).toByte(),
                ((genNum ushr 8) and 0xFF).toByte()
            )
        )
        val outLen = min(fileKey.size + 5, 16)
        return md5.digest().copyOf(outLen)
    }

    private fun decryptObjectContent(rawBody: String, objKey: ByteArray): ByteArray {
        val streamIdx = rawBody.indexOf("stream")
        if (streamIdx < 0) {
            return decryptDictStrings(rawBody, objKey).toByteArray(Charsets.ISO_8859_1)
        }
        val dictPart = decryptDictStrings(rawBody.substring(0, streamIdx), objKey)
        val streamBytes = extractStreamBytes(rawBody) ?: return rawBody.toByteArray(Charsets.ISO_8859_1)
        val plainStream = rc4(objKey, streamBytes)
        val out = ByteArrayOutputStream(dictPart.length + plainStream.size + 32)
        out.write(dictPart.toByteArray(Charsets.ISO_8859_1))
        out.write("stream\n".toByteArray(Charsets.US_ASCII))
        out.write(plainStream)
        out.write("\nendstream".toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    private fun decryptDictStrings(dict: String, objKey: ByteArray): String {
        val litRegex = Regex("""\(([^)\\]*(?:\\.[^)\\]*)*)\)""")
        val step1 = litRegex.replace(dict) { m ->
            val plain = rc4(objKey, unescapePdfLiteral(m.groupValues[1]))
            "<" + plain.joinToString("") { "%02X".format(it) } + ">"
        }
        return step1
    }

    private fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        val out = ByteArray(data.size)
        var a = 0
        var b = 0
        for (k in data.indices) {
            a = (a + 1) and 0xFF
            b = (b + s[a]) and 0xFF
            val tmp = s[a]; s[a] = s[b]; s[b] = tmp
            out[k] = (data[k].toInt() xor s[(s[a] + s[b]) and 0xFF]).toByte()
        }
        return out
    }
}
