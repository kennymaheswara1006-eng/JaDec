package com.jadec.shinuan.ecc.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class ParsedResourceTable(
    val idToRef: Map<Int, String>,
    val strings: LinkedHashMap<String, String>,
    val colors: LinkedHashMap<String, String>,
    val bools: LinkedHashMap<String, Boolean>,
    val integers: LinkedHashMap<String, Int>,
    val ids: LinkedHashSet<String>,
    val appIconCandidates: List<String>
) {
    fun buildStringsXml(): String = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<resources>")
        for ((name, value) in strings) {
            append("    <string name=\"").append(escapeAttr(name)).append("\">")
            append(escapeText(value))
            appendLine("</string>")
        }
        appendLine("</resources>")
    }

    fun buildColorsXml(): String = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<resources>")
        for ((name, hex) in colors) {
            append("    <color name=\"").append(escapeAttr(name)).append("\">")
            append(hex)
            appendLine("</color>")
        }
        appendLine("</resources>")
    }

    fun buildBoolsXml(): String = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<resources>")
        for ((name, value) in bools) {
            append("    <bool name=\"").append(escapeAttr(name)).append("\">")
            append(value)
            appendLine("</bool>")
        }
        appendLine("</resources>")
    }

    fun buildIntegersXml(): String = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<resources>")
        for ((name, value) in integers) {
            append("    <integer name=\"").append(escapeAttr(name)).append("\">")
            append(value)
            appendLine("</integer>")
        }
        appendLine("</resources>")
    }

    fun buildIdsXml(): String = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<resources>")
        for (name in ids) {
            append("    <item name=\"").append(escapeAttr(name)).appendLine("\" type=\"id\"/>")
        }
        appendLine("</resources>")
    }

    private fun escapeAttr(s: String): String =
        s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")

    private fun escapeText(s: String): String =
        s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("'", "\\'")
            .replace("\"", "\\\"")
}

/**
 * Fast zero-DOM `resources.arsc` parser supporting classic AAPT and modern AAPT2
 * (FLAG_SPARSE, FLAG_OFFSET16, FLAG_COMPACT). Extracts `@type/name` reference mappings
 * and `res/values/` XML datasets in tens of milliseconds without loading full object trees.
 */
object FastArscDecoder {

    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_TABLE_TYPE = 0x0002
    private const val RES_TABLE_PACKAGE_TYPE = 0x0200
    private const val RES_TABLE_TYPE_TYPE = 0x0201

    private const val FLAG_UTF8 = 1 shl 8
    private const val FLAG_COMPLEX = 0x0001
    private const val FLAG_COMPACT = 0x0008
    private const val TYPE_FLAG_SPARSE = 0x01
    private const val TYPE_FLAG_OFFSET16 = 0x02

    private const val VAL_TYPE_STRING = 0x03
    private const val VAL_TYPE_INT_DEC = 0x10
    private const val VAL_TYPE_INT_HEX = 0x11
    private const val VAL_TYPE_INT_BOOLEAN = 0x12
    private const val VAL_TYPE_COLOR_FIRST = 0x1C
    private const val VAL_TYPE_COLOR_LAST = 0x1F

    fun parse(arscBytes: ByteArray): ParsedResourceTable? {
        if (arscBytes.size < 12) return null
        return runCatching {
            val bb = ByteBuffer.wrap(arscBytes).order(ByteOrder.LITTLE_ENDIAN)
            val rootType = bb.getShort(0).toInt() and 0xFFFF
            if (rootType != RES_TABLE_TYPE) return@runCatching null

            val rootHeaderSize = bb.getShort(2).toInt() and 0xFFFF
            val totalSize = bb.getInt(4).coerceIn(12, arscBytes.size)

            var globalStrings: List<String> = emptyList()
            val idToRef = HashMap<Int, String>(4096)
            val strings = LinkedHashMap<String, String>(512)
            val colors = LinkedHashMap<String, String>(128)
            val bools = LinkedHashMap<String, Boolean>(64)
            val integers = LinkedHashMap<String, Int>(64)
            val ids = LinkedHashSet<String>(256)
            val iconCandidates = LinkedHashSet<String>()

            var pos = rootHeaderSize
            while (pos + 8 <= totalSize) {
                val chunkType = bb.getShort(pos).toInt() and 0xFFFF
                val chunkHeaderSize = bb.getShort(pos + 2).toInt() and 0xFFFF
                val chunkSize = bb.getInt(pos + 4)
                if (chunkSize < 8 || pos + chunkSize > totalSize) break

                when (chunkType) {
                    RES_STRING_POOL_TYPE -> {
                        if (globalStrings.isEmpty()) {
                            globalStrings = parseStringPool(bb, pos, pos + chunkSize)
                        }
                    }
                    RES_TABLE_PACKAGE_TYPE -> {
                        parsePackageChunk(
                            bb = bb,
                            pkgStart = pos,
                            pkgHeaderSize = chunkHeaderSize,
                            pkgEnd = pos + chunkSize,
                            globalStrings = globalStrings,
                            idToRef = idToRef,
                            strings = strings,
                            colors = colors,
                            bools = bools,
                            integers = integers,
                            ids = ids,
                            iconCandidates = iconCandidates
                        )
                    }
                }
                pos += chunkSize
            }

            ParsedResourceTable(
                idToRef = idToRef,
                strings = strings,
                colors = colors,
                bools = bools,
                integers = integers,
                ids = ids,
                appIconCandidates = iconCandidates.toList()
            )
        }.getOrNull()
    }

    private fun parsePackageChunk(
        bb: ByteBuffer,
        pkgStart: Int,
        pkgHeaderSize: Int,
        pkgEnd: Int,
        globalStrings: List<String>,
        idToRef: MutableMap<Int, String>,
        strings: MutableMap<String, String>,
        colors: MutableMap<String, String>,
        bools: MutableMap<String, Boolean>,
        integers: MutableMap<String, Int>,
        ids: MutableSet<String>,
        iconCandidates: MutableSet<String>
    ) {
        if (pkgStart + 284 > pkgEnd) return
        val pkgId = bb.getInt(pkgStart + 8) and 0xFF
        val typeStringsRel = bb.getInt(pkgStart + 268)
        val keyStringsRel = bb.getInt(pkgStart + 276)

        val typeStrings = if (typeStringsRel > 0 && pkgStart + typeStringsRel + 8 <= pkgEnd) {
            val tStart = pkgStart + typeStringsRel
            val tSize = bb.getInt(tStart + 4)
            parseStringPool(bb, tStart, (tStart + tSize).coerceAtMost(pkgEnd))
        } else emptyList()

        val keyStrings = if (keyStringsRel > 0 && pkgStart + keyStringsRel + 8 <= pkgEnd) {
            val kStart = pkgStart + keyStringsRel
            val kSize = bb.getInt(kStart + 4)
            parseStringPool(bb, kStart, (kStart + kSize).coerceAtMost(pkgEnd))
        } else emptyList()

        var pos = pkgStart + pkgHeaderSize
        while (pos + 8 <= pkgEnd) {
            val chunkType = bb.getShort(pos).toInt() and 0xFFFF
            val chunkHeaderSize = bb.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = bb.getInt(pos + 4)
            if (chunkSize < 8 || pos + chunkSize > pkgEnd) break

            if (chunkType == RES_TABLE_TYPE_TYPE && pos + 24 <= pos + chunkSize) {
                val typeId = bb.get(pos + 8).toInt() and 0xFF
                val flags = bb.get(pos + 9).toInt() and 0xFF
                val entryCount = bb.getInt(pos + 12).coerceIn(0, 200_000)
                val entriesStart = bb.getInt(pos + 16)
                val locale = if (pos + 32 <= pos + chunkHeaderSize) bb.getInt(pos + 28) else 0
                val isDefaultLocale = (locale == 0)
                val typeName = typeStrings.getOrNull(typeId - 1) ?: "res$typeId"

                val offsetsBase = pos + chunkHeaderSize
                val entriesBase = pos + entriesStart
                val chunkEnd = pos + chunkSize

                val isSparse = (flags and TYPE_FLAG_SPARSE) != 0
                val isOffset16 = (flags and TYPE_FLAG_OFFSET16) != 0

                for (i in 0 until entryCount) {
                    val entryIndex: Int
                    val relOff: Int
                    if (isSparse) {
                        val p = offsetsBase + i * 4
                        if (p + 4 > chunkEnd) break
                        entryIndex = bb.getShort(p).toInt() and 0xFFFF
                        val rawOff = bb.getShort(p + 2).toInt() and 0xFFFF
                        if (rawOff == 0xFFFF) continue
                        relOff = rawOff * 4
                    } else if (isOffset16) {
                        val p = offsetsBase + i * 2
                        if (p + 2 > chunkEnd) break
                        entryIndex = i
                        val rawOff = bb.getShort(p).toInt() and 0xFFFF
                        if (rawOff == 0xFFFF) continue
                        relOff = rawOff * 4
                    } else {
                        val p = offsetsBase + i * 4
                        if (p + 4 > chunkEnd) break
                        entryIndex = i
                        relOff = bb.getInt(p)
                        if (relOff == -1) continue
                    }

                    val entryPos = entriesBase + relOff
                    if (entryPos + 8 > chunkEnd) continue

                    val resId = (pkgId shl 24) or (typeId shl 16) or (entryIndex and 0xFFFF)
                    val firstWord = bb.getShort(entryPos).toInt() and 0xFFFF
                    val entryFlags = bb.getShort(entryPos + 2).toInt() and 0xFFFF
                    val isCompact = (entryFlags and FLAG_COMPACT) != 0

                    val keyIdx: Int
                    val valType: Int
                    val valData: Int
                    val hasSimpleVal: Boolean

                    if (isCompact) {
                        keyIdx = firstWord
                        valType = (entryFlags ushr 8) and 0xFF
                        valData = bb.getInt(entryPos + 4)
                        hasSimpleVal = (entryFlags and FLAG_COMPLEX) == 0
                    } else {
                        keyIdx = bb.getInt(entryPos + 4)
                        val isComplex = (entryFlags and FLAG_COMPLEX) != 0
                        if (!isComplex && entryPos + firstWord + 8 <= chunkEnd) {
                            valType = bb.get(entryPos + firstWord + 3).toInt() and 0xFF
                            valData = bb.getInt(entryPos + firstWord + 4)
                            hasSimpleVal = true
                        } else {
                            valType = 0
                            valData = 0
                            hasSimpleVal = false
                        }
                    }

                    val keyName = sanitizeResName(keyStrings.getOrNull(keyIdx) ?: "res_${Integer.toHexString(resId)}")
                    idToRef.putIfAbsent(resId, "@$typeName/$keyName")

                    if (typeName == "id" && ids.size < 4000) {
                        ids.add(keyName)
                    }

                    if (!hasSimpleVal) continue

                    when (typeName) {
                        "string" -> if (valType == VAL_TYPE_STRING && strings.size < 5000) {
                            val strVal = globalStrings.getOrNull(valData)
                            if (strVal != null && (isDefaultLocale || !strings.containsKey(keyName))) {
                                strings[keyName] = strVal
                            }
                        }
                        "color" -> if (valType in VAL_TYPE_COLOR_FIRST..VAL_TYPE_COLOR_LAST && colors.size < 2000) {
                            if (isDefaultLocale || !colors.containsKey(keyName)) {
                                colors[keyName] = String.format("#%08X", valData)
                            }
                        }
                        "bool" -> if (valType == VAL_TYPE_INT_BOOLEAN && bools.size < 1000) {
                            if (isDefaultLocale || !bools.containsKey(keyName)) {
                                bools[keyName] = (valData != 0)
                            }
                        }
                        "integer" -> if ((valType == VAL_TYPE_INT_DEC || valType == VAL_TYPE_INT_HEX) && integers.size < 1000) {
                            if (isDefaultLocale || !integers.containsKey(keyName)) {
                                integers[keyName] = valData
                            }
                        }
                        "mipmap", "drawable" -> if (valType == VAL_TYPE_STRING) {
                            val path = globalStrings.getOrNull(valData)
                            if (path != null && (keyName.contains("ic_launcher") || keyName.contains("app_icon"))) {
                                iconCandidates.add(path)
                            }
                        }
                    }
                }
            }

            pos += chunkSize
        }
    }

    private fun parseStringPool(bb: ByteBuffer, pos: Int, limit: Int): List<String> {
        if (pos + 28 > limit) return emptyList()
        val type = bb.getShort(pos).toInt() and 0xFFFF
        if (type != RES_STRING_POOL_TYPE) return emptyList()
        val stringCount = bb.getInt(pos + 8).coerceIn(0, 250_000)
        val flags = bb.getInt(pos + 16)
        val stringsStart = bb.getInt(pos + 20)
        val isUtf8 = (flags and FLAG_UTF8) != 0
        val offsetsBase = pos + 28
        val dataBase = pos + stringsStart
        val out = ArrayList<String>(stringCount)
        for (i in 0 until stringCount) {
            if (offsetsBase + i * 4 + 4 > limit) break
            val strOffset = dataBase + bb.getInt(offsetsBase + i * 4)
            if (strOffset < dataBase || strOffset >= limit) {
                out.add("")
                continue
            }
            out.add(readPoolString(bb, strOffset, limit, isUtf8))
        }
        return out
    }

    private fun readPoolString(bb: ByteBuffer, offset: Int, limit: Int, isUtf8: Boolean): String {
        return if (isUtf8) {
            var p = offset
            if (p >= limit) return ""
            val b0 = bb.get(p++).toInt() and 0xFF
            if ((b0 and 0x80) != 0 && p < limit) p++
            if (p >= limit) return ""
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

    private fun sanitizeResName(raw: String): String {
        return raw.replace('.', '_').replace('-', '_')
            .ifBlank { "unnamed" }
    }
}
