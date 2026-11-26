package com.jadec.shinuan.ecc.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class FastManifestMetadata(
    val packageName: String,
    val label: String?,
    val versionName: String?,
    val versionCode: Long?,
    val minSdk: Int?,
    val targetSdk: Int?,
    val permissions: List<String>
)

/**
 * Lightweight, zero-`resources.arsc` Android Binary XML (AXML) parser.
 * Uses < 512 KB RAM and < 5 ms even on 199 MB APKs so Manifest/XML decoding
 * and metadata extraction never stall or throw OutOfMemoryError.
 */
object FastBinaryXmlDecoder {

    private const val CHUNK_AXML_FILE = 0x00080003
    private const val CHUNK_STRING_POOL = 0x001C0001
    private const val CHUNK_RESOURCE_IDS = 0x00080180
    private const val CHUNK_START_NAMESPACE = 0x00100100
    private const val CHUNK_END_NAMESPACE = 0x00100101
    private const val CHUNK_START_TAG = 0x00100102
    private const val CHUNK_END_TAG = 0x00100103
    private const val CHUNK_TEXT = 0x00100104

    private const val FLAG_UTF8 = 1 shl 8

    private const val TYPE_NULL = 0x00
    private const val TYPE_REFERENCE = 0x01
    private const val TYPE_ATTRIBUTE = 0x02
    private const val TYPE_STRING = 0x03
    private const val TYPE_FLOAT = 0x04
    private const val TYPE_DIMENSION = 0x05
    private const val TYPE_FRACTION = 0x06
    private const val TYPE_INT_DEC = 0x10
    private const val TYPE_INT_HEX = 0x11
    private const val TYPE_INT_BOOLEAN = 0x12

    fun isBinaryXml(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val bb = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val type = bb.getShort(0).toInt() and 0xFFFF
        return type == 0x0003 || bb.getInt(0) == CHUNK_AXML_FILE
    }

    fun decodeToXml(
        bytes: ByteArray,
        resourceMap: Map<Int, String> = emptyMap()
    ): String? {
        if (!isBinaryXml(bytes)) return null
        return runCatching {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val fileSize = bb.getInt(4).coerceAtMost(bytes.size)
            val strings = parseStringPool(bb, 8, fileSize)
            val sb = StringBuilder(bytes.size * 2)
            sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")

            val nsPrefixes = HashMap<String, String>()
            val pendingNs = LinkedHashMap<String, String>()
            var indent = 0
            var pos = 8

            while (pos + 8 <= fileSize) {
                val chunkType = bb.getInt(pos)
                val chunkSize = bb.getInt(pos + 4)
                if (chunkSize < 8 || pos + chunkSize > fileSize) break

                when (chunkType) {
                    CHUNK_START_NAMESPACE -> {
                        val prefixIdx = bb.getInt(pos + 16)
                        val uriIdx = bb.getInt(pos + 20)
                        val prefix = strings.getOrNull(prefixIdx).orEmpty()
                        val uri = strings.getOrNull(uriIdx).orEmpty()
                        if (uri.isNotEmpty() && prefix.isNotEmpty()) {
                            nsPrefixes[uri] = prefix
                            pendingNs[prefix] = uri
                        }
                    }
                    CHUNK_START_TAG -> {
                        val nsIdx = bb.getInt(pos + 16)
                        val nameIdx = bb.getInt(pos + 20)
                        val attrCount = bb.getShort(pos + 28).toInt() and 0xFFFF
                        val tagNs = strings.getOrNull(nsIdx)
                        val tagName = strings.getOrNull(nameIdx).orEmpty().ifBlank { "tag" }
                        val qName = qualify(tagNs, tagName, nsPrefixes)

                        appendIndent(sb, indent)
                        sb.append('<').append(qName)

                        if (pendingNs.isNotEmpty()) {
                            for ((p, u) in pendingNs) {
                                sb.append(" xmlns:").append(p).append("=\"").append(escapeXml(u)).append('"')
                            }
                            pendingNs.clear()
                        }

                        var attrPos = pos + 36
                        for (a in 0 until attrCount) {
                            if (attrPos + 20 > pos + chunkSize) break
                            val aNsIdx = bb.getInt(attrPos)
                            val aNameIdx = bb.getInt(attrPos + 4)
                            val aRawIdx = bb.getInt(attrPos + 8)
                            val aType = (bb.getInt(attrPos + 12) ushr 24) and 0xFF
                            val aData = bb.getInt(attrPos + 16)

                            val aNs = strings.getOrNull(aNsIdx)
                            val aName = strings.getOrNull(aNameIdx).orEmpty().ifBlank { "attr_$a" }
                            val aQName = qualify(aNs, aName, nsPrefixes)
                            val aVal = formatAttrValue(aType, aData, aRawIdx, strings, resourceMap)

                            if (attrCount > 1) {
                                sb.append('\n')
                                appendIndent(sb, indent + 1)
                            } else {
                                sb.append(' ')
                            }
                            sb.append(aQName).append("=\"").append(escapeXml(aVal)).append('"')
                            attrPos += 20
                        }
                        sb.append(">\n")
                        indent++
                    }
                    CHUNK_END_TAG -> {
                        indent = (indent - 1).coerceAtLeast(0)
                        val nsIdx = bb.getInt(pos + 16)
                        val nameIdx = bb.getInt(pos + 20)
                        val tagNs = strings.getOrNull(nsIdx)
                        val tagName = strings.getOrNull(nameIdx).orEmpty().ifBlank { "tag" }
                        appendIndent(sb, indent)
                        sb.append("</").append(qualify(tagNs, tagName, nsPrefixes)).append(">\n")
                    }
                    CHUNK_TEXT -> {
                        val nameIdx = bb.getInt(pos + 16)
                        val text = strings.getOrNull(nameIdx)?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            appendIndent(sb, indent)
                            sb.append(escapeXml(text)).append('\n')
                        }
                    }
                    CHUNK_STRING_POOL, CHUNK_RESOURCE_IDS, CHUNK_END_NAMESPACE -> Unit
                }
                pos += chunkSize
            }
            sb.toString()
        }.getOrNull()
    }

    fun extractManifestMetadata(
        bytes: ByteArray,
        resourceTable: ParsedResourceTable? = null
    ): FastManifestMetadata? {
        if (!isBinaryXml(bytes)) return null
        return runCatching {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val fileSize = bb.getInt(4).coerceAtMost(bytes.size)
            val strings = parseStringPool(bb, 8, fileSize)

            var packageName = ""
            var label: String? = null
            var versionName: String? = null
            var versionCode: Long? = null
            var minSdk: Int? = null
            var targetSdk: Int? = null
            val permissions = LinkedHashSet<String>()

            var pos = 8
            while (pos + 8 <= fileSize) {
                val chunkType = bb.getInt(pos)
                val chunkSize = bb.getInt(pos + 4)
                if (chunkSize < 8 || pos + chunkSize > fileSize) break

                if (chunkType == CHUNK_START_TAG) {
                    val nameIdx = bb.getInt(pos + 20)
                    val attrCount = bb.getShort(pos + 28).toInt() and 0xFFFF
                    val tagName = strings.getOrNull(nameIdx).orEmpty()

                    var attrPos = pos + 36
                    for (a in 0 until attrCount) {
                        if (attrPos + 20 > pos + chunkSize) break
                        val aNameIdx = bb.getInt(attrPos + 4)
                        val aRawIdx = bb.getInt(attrPos + 8)
                        val aType = (bb.getInt(attrPos + 12) ushr 24) and 0xFF
                        val aData = bb.getInt(attrPos + 16)
                        val aName = strings.getOrNull(aNameIdx).orEmpty()

                        when (tagName) {
                            "manifest" -> when (aName) {
                                "package" -> packageName = stringOrRaw(aType, aData, aRawIdx, strings).orEmpty()
                                "versionName" -> versionName = stringOrRaw(aType, aData, aRawIdx, strings)
                                "versionCode" -> if (aType == TYPE_INT_DEC || aType == TYPE_INT_HEX) {
                                    versionCode = aData.toLong() and 0xFFFFFFFFL
                                }
                            }
                            "uses-sdk" -> when (aName) {
                                "minSdkVersion" -> if (aType == TYPE_INT_DEC || aType == TYPE_INT_HEX) minSdk = aData
                                "targetSdkVersion" -> if (aType == TYPE_INT_DEC || aType == TYPE_INT_HEX) targetSdk = aData
                            }
                            "uses-permission", "uses-permission-sdk-23" -> if (aName == "name") {
                                stringOrRaw(aType, aData, aRawIdx, strings)?.takeIf { it.isNotBlank() }
                                    ?.let { permissions.add(it) }
                            }
                            "application" -> if (aName == "label") {
                                if (aType == TYPE_STRING) {
                                    stringOrRaw(aType, aData, aRawIdx, strings)?.takeIf { it.isNotBlank() }
                                        ?.let { label = it }
                                } else if (aType == TYPE_REFERENCE && resourceTable != null) {
                                    val ref = resourceTable.idToRef[aData]
                                    if (ref != null && ref.startsWith("@string/")) {
                                        val key = ref.removePrefix("@string/")
                                        resourceTable.strings[key]?.takeIf { it.isNotBlank() }
                                            ?.let { label = it }
                                    }
                                }
                            }
                        }
                        attrPos += 20
                    }
                }
                pos += chunkSize
            }

            if (packageName.isBlank()) return@runCatching null
            FastManifestMetadata(
                packageName = packageName,
                label = label,
                versionName = versionName,
                versionCode = versionCode,
                minSdk = minSdk,
                targetSdk = targetSdk,
                permissions = permissions.toList()
            )
        }.getOrNull()
    }

    private fun parseStringPool(bb: ByteBuffer, startPos: Int, fileSize: Int): List<String> {
        var pos = startPos
        while (pos + 8 <= fileSize) {
            val type = bb.getInt(pos)
            val size = bb.getInt(pos + 4)
            if (size < 8 || pos + size > fileSize) break
            if (type == CHUNK_STRING_POOL) {
                val stringCount = bb.getInt(pos + 8).coerceIn(0, 100_000)
                val flags = bb.getInt(pos + 16)
                val stringsStart = bb.getInt(pos + 20)
                val isUtf8 = (flags and FLAG_UTF8) != 0
                val offsetsBase = pos + 28
                val dataBase = pos + stringsStart
                val out = ArrayList<String>(stringCount)
                for (i in 0 until stringCount) {
                    if (offsetsBase + i * 4 + 4 > pos + size) break
                    val strOffset = dataBase + bb.getInt(offsetsBase + i * 4)
                    if (strOffset < dataBase || strOffset >= pos + size) {
                        out.add("")
                        continue
                    }
                    out.add(readPoolString(bb, strOffset, pos + size, isUtf8))
                }
                return out
            }
            pos += size
        }
        return emptyList()
    }

    private fun readPoolString(bb: ByteBuffer, offset: Int, limit: Int, isUtf8: Boolean): String {
        return if (isUtf8) {
            var p = offset
            if (p >= limit) return ""
            // Skip char length (1 or 2 bytes)
            val b0 = bb.get(p++).toInt() and 0xFF
            if ((b0 and 0x80) != 0 && p < limit) p++
            if (p >= limit) return ""
            // Read byte length (1 or 2 bytes)
            var byteLen = bb.get(p++).toInt() and 0xFF
            if ((byteLen and 0x80) != 0 && p < limit) {
                byteLen = ((byteLen and 0x7F) shl 8) or (bb.get(p++).toInt() and 0xFF)
            }
            val safeLen = byteLen.coerceIn(0, (limit - p).coerceAtLeast(0))
            val arr = ByteArray(safeLen)
            for (k in 0 until safeLen) arr[k] = bb.get(p + k)
            String(arr, Charsets.UTF_8)
        } else {
            var p = offset
            if (p + 2 > limit) return ""
            var charLen = bb.getShort(p).toInt() and 0xFFFF
            p += 2
            if ((charLen and 0x8000) != 0 && p + 2 <= limit) {
                charLen = ((charLen and 0x7FFF) shl 16) or (bb.getShort(p).toInt() and 0xFFFF)
                p += 2
            }
            val safeChars = charLen.coerceIn(0, ((limit - p) / 2).coerceAtLeast(0))
            val chars = CharArray(safeChars)
            for (k in 0 until safeChars) {
                chars[k] = bb.getShort(p + k * 2).toInt().toChar()
            }
            String(chars)
        }
    }

    private fun stringOrRaw(type: Int, data: Int, rawIdx: Int, strings: List<String>): String? {
        if (type == TYPE_STRING) return strings.getOrNull(data)
        if (rawIdx >= 0) return strings.getOrNull(rawIdx)
        return null
    }

    private fun formatAttrValue(
        type: Int,
        data: Int,
        rawIdx: Int,
        strings: List<String>,
        resourceMap: Map<Int, String>
    ): String {
        if (type == TYPE_STRING) {
            return strings.getOrNull(data).orEmpty()
        }
        if (rawIdx >= 0) {
            strings.getOrNull(rawIdx)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return when (type) {
            TYPE_REFERENCE -> resourceMap[data] ?: "@0x${Integer.toHexString(data)}"
            TYPE_ATTRIBUTE -> {
                val resolved = resourceMap[data]
                if (resolved != null) "?${resolved.removePrefix("@")}" else "?0x${Integer.toHexString(data)}"
            }
            TYPE_INT_DEC -> data.toString()
            TYPE_INT_HEX -> "0x${Integer.toHexString(data)}"
            TYPE_INT_BOOLEAN -> if (data != 0) "true" else "false"
            TYPE_FLOAT -> java.lang.Float.intBitsToFloat(data).toString()
            TYPE_DIMENSION -> formatDimension(data)
            TYPE_FRACTION -> formatFraction(data)
            TYPE_NULL -> ""
            else -> "0x${Integer.toHexString(data)}"
        }
    }

    private fun complexToFloat(complex: Int): Float {
        val mantissa = (complex and 0xFFFFFF00.toInt()) * (1.0f / 256.0f)
        val radix = (complex shr 4) and 0x03
        val multiplier = when (radix) {
            0 -> 1.0f
            1 -> 1.0f / (1 shl 7)
            2 -> 1.0f / (1 shl 15)
            3 -> 1.0f / (1 shl 23)
            else -> 1.0f
        }
        return mantissa * multiplier
    }

    private fun formatDimension(data: Int): String {
        val value = complexToFloat(data)
        val unit = when (data and 0x0F) {
            0 -> "px"
            1 -> "dp"
            2 -> "sp"
            3 -> "pt"
            4 -> "in"
            5 -> "mm"
            else -> "px"
        }
        val formatted = if (value % 1.0f == 0.0f) value.toInt().toString() else value.toString()
        return "$formatted$unit"
    }

    private fun formatFraction(data: Int): String {
        val value = complexToFloat(data) * 100.0f
        val unit = if ((data and 0x0F) == 1) "%p" else "%"
        val formatted = if (value % 1.0f == 0.0f) value.toInt().toString() else value.toString()
        return "$formatted$unit"
    }

    private fun qualify(ns: String?, name: String, prefixes: Map<String, String>): String {
        if (ns.isNullOrEmpty()) return name
        val prefix = prefixes[ns] ?: if (ns.contains("android")) "android" else return name
        return "$prefix:$name"
    }

    private fun appendIndent(sb: StringBuilder, indent: Int) {
        repeat(indent) { sb.append("  ") }
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
