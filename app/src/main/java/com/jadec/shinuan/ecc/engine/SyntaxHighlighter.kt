package com.jadec.shinuan.ecc.engine

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.jadec.shinuan.ecc.ui.theme.JaDecColors

object SyntaxHighlighter {

    private val JAVA_KEYWORDS = setOf(
        "package", "import", "public", "private", "protected", "class", "interface", "enum",
        "extends", "implements", "static", "final", "abstract", "synchronized", "volatile",
        "transient", "native", "void", "return", "if", "else", "for", "while", "do", "switch",
        "case", "default", "break", "continue", "try", "catch", "finally", "throw", "throws",
        "new", "this", "super", "instanceof", "null", "true", "false", "boolean", "byte",
        "short", "char", "int", "long", "float", "double"
    )

    private val DART_KEYWORDS = setOf(
        "library", "import", "export", "part", "class", "mixin", "enum", "extends", "with",
        "implements", "abstract", "static", "final", "const", "var", "late", "void", "return",
        "if", "else", "for", "while", "do", "switch", "case", "default", "break", "continue",
        "try", "catch", "on", "finally", "throw", "rethrow", "new", "this", "super", "is", "as",
        "null", "true", "false", "async", "await", "yield", "required", "factory", "get", "set",
        "dynamic", "String", "int", "double", "bool", "List", "Map", "Set", "Future", "Stream",
        "Widget", "BuildContext", "StatelessWidget", "StatefulWidget", "State"
    )

    private val CODE_TOKEN_REGEX = Regex(
        """(//.*|/\*.*\*/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|@[A-Za-z_][A-Za-z0-9_]*|\b\d+(?:\.\d+)?[lLfFdD]?\b|\b[A-Za-z_][A-Za-z0-9_]*\b)"""
    )

    private val SMALI_DIRECTIVE_REGEX = Regex("""^\s*\.[a-z0-9_\-]+""")
    private val SMALI_COMMENT_REGEX = Regex("""#.*$""")
    private val SMALI_REGISTER_REGEX = Regex("""\b[vp]\d+\b""")
    private val SMALI_STRING_REGEX = Regex(""""(?:\\.|[^"\\])*"""")
    private val SMALI_TYPE_REGEX = Regex("""L[A-Za-z0-9_/$]+;""")

    private val XML_TAG_REGEX = Regex("""(</?[A-Za-z0-9_:\-.]+|/?>)""")
    private val XML_ATTR_REGEX = Regex("""\b[A-Za-z0-9_:\-]+(?==)""")
    private val XML_STRING_REGEX = Regex(""""[^"]*"""")
    private val XML_COMMENT_REGEX = Regex("""<!--.*?-->""")

    fun highlightLine(line: String, format: DecompileFormat): AnnotatedString {
        return when (format) {
            DecompileFormat.JAVA -> highlightBraceLanguageLine(line, JAVA_KEYWORDS)
            DecompileFormat.DART -> highlightBraceLanguageLine(line, DART_KEYWORDS)
            DecompileFormat.SMALI, DecompileFormat.SNAPSHOT -> highlightSmaliOrSnapshotLine(line)
            DecompileFormat.XML -> highlightXmlLine(line)
        }
    }

    private fun highlightBraceLanguageLine(line: String, keywords: Set<String>): AnnotatedString = buildAnnotatedString {
        append(line)
        val trimmed = line.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) {
            addStyle(SpanStyle(color = JaDecColors.TextMuted), 0, line.length)
            return@buildAnnotatedString
        }

        for (match in CODE_TOKEN_REGEX.findAll(line)) {
            val token = match.value
            val start = match.range.first
            val end = match.range.last + 1
            val style = when {
                token.startsWith("//") || token.startsWith("/*") ->
                    SpanStyle(color = JaDecColors.TextMuted)
                token.startsWith("\"") || token.startsWith("'") ->
                    SpanStyle(color = JaDecColors.AmberSyntax)
                token.startsWith("@") ->
                    SpanStyle(color = JaDecColors.PurpleSyntax)
                token.first().isDigit() ->
                    SpanStyle(color = JaDecColors.EmeraldSecondary)
                token in keywords ->
                    SpanStyle(color = JaDecColors.CyanPrimary, fontWeight = FontWeight.SemiBold)
                token.first().isUpperCase() ->
                    SpanStyle(color = JaDecColors.BlueTypeSyntax)
                else -> null
            }
            if (style != null) addStyle(style, start, end)
        }
    }

    private fun highlightSmaliOrSnapshotLine(line: String): AnnotatedString = buildAnnotatedString {
        append(line)
        SMALI_DIRECTIVE_REGEX.find(line)?.let {
            addStyle(
                SpanStyle(color = JaDecColors.CyanPrimary, fontWeight = FontWeight.SemiBold),
                it.range.first,
                it.range.last + 1
            )
        }
        for (m in SMALI_REGISTER_REGEX.findAll(line)) {
            addStyle(SpanStyle(color = JaDecColors.PurpleSyntax), m.range.first, m.range.last + 1)
        }
        for (m in SMALI_TYPE_REGEX.findAll(line)) {
            addStyle(SpanStyle(color = JaDecColors.EmeraldSecondary), m.range.first, m.range.last + 1)
        }
        for (m in SMALI_STRING_REGEX.findAll(line)) {
            addStyle(SpanStyle(color = JaDecColors.AmberSyntax), m.range.first, m.range.last + 1)
        }
        SMALI_COMMENT_REGEX.find(line)?.let {
            addStyle(SpanStyle(color = JaDecColors.TextMuted), it.range.first, it.range.last + 1)
        }
    }

    private fun highlightXmlLine(line: String): AnnotatedString = buildAnnotatedString {
        append(line)
        for (m in XML_TAG_REGEX.findAll(line)) {
            addStyle(
                SpanStyle(color = JaDecColors.CyanPrimary, fontWeight = FontWeight.SemiBold),
                m.range.first,
                m.range.last + 1
            )
        }
        for (m in XML_ATTR_REGEX.findAll(line)) {
            addStyle(SpanStyle(color = JaDecColors.EmeraldSecondary), m.range.first, m.range.last + 1)
        }
        for (m in XML_STRING_REGEX.findAll(line)) {
            addStyle(SpanStyle(color = JaDecColors.AmberSyntax), m.range.first, m.range.last + 1)
        }
        for (m in XML_COMMENT_REGEX.findAll(line)) {
            addStyle(SpanStyle(color = JaDecColors.TextMuted), m.range.first, m.range.last + 1)
        }
    }

    fun highlightSearchMatch(
        base: AnnotatedString,
        line: String,
        query: String
    ): AnnotatedString {
        if (query.isBlank()) return base
        val builder = AnnotatedString.Builder(base)
        var startIndex = 0
        while (true) {
            val found = line.indexOf(query, startIndex = startIndex, ignoreCase = true)
            if (found < 0) break
            builder.addStyle(
                SpanStyle(
                    background = Color(0x66F59E0B),
                    color = JaDecColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                ),
                found,
                found + query.length
            )
            startIndex = found + query.length
        }
        return builder.toAnnotatedString()
    }
}
