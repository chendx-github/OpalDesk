package io.github.lengsukq.opaldesk.prefs

/** Portable layout only: excludes profile credentials, device bindings, and transient window IDs. */
internal object StageTemplateCodec {
    const val MAX_BYTES = 64 * 1024
    private const val KIND = "opaldesk-stage"
    fun encode(snapshot: SavedStageWorkspace): String? {
        val clean = StageWorkspaceCodec.sanitize(snapshot)
        if (clean.groups.isEmpty()) return null
        val result = buildString {
            append("{\"kind\":\"").append(KIND).append("\",\"version\":1,\"workspace\":")
            StageWorkspaceCodec.append(this, clean.copy(enabled = true))
            append('}')
        }
        return result.takeIf { it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES }
    }

    fun decode(data: ByteArray): SavedStageWorkspace? {
        if (data.isEmpty() || data.size > MAX_BYTES) return null
        val json = data.toString(Charsets.UTF_8).trim()
        // Bound nesting before calling the recursive profile parser.
        var depth = 0
        var quoted = false
        var escaped = false
        for (c in json) {
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{', '[' -> { if (++depth > 16) return null }
                '}', ']' -> { if (--depth < 0) return null }
            }
        }
        if (quoted || depth != 0 || !json.startsWith('{') || !json.endsWith('}')) return null
        return runCatching {
            val root = ProfileConfigCodec.MiniJson.parseObject(json) ?: return null
            if (root["kind"] != KIND || (root["version"] as? Number)?.toDouble() != 1.0) return null
            StageWorkspaceCodec.parse(root["workspace"] as? Map<*, *>)?.takeIf { it.groups.isNotEmpty() }?.copy(enabled = true)
        }.getOrNull()
    }
}
