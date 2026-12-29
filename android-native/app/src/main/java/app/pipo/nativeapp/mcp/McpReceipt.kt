package app.pipo.nativeapp.mcp

import app.pipo.nativeapp.data.agent.runtime.ToolObservation
import org.json.JSONArray
import org.json.JSONObject

internal object McpReceipt {
    fun external(receipt: JSONObject): JSONObject = ExternalCopy().copyReceipt(receipt)

    private class ExternalCopy {
        private var nodesLeft = 24_000
        private var charsLeft = 1_000_000
        private var truncated = false

        fun copyReceipt(receipt: JSONObject): JSONObject = copyObject(receipt, 0).apply {
            if (truncated) put("receipt_truncated", true)
        }

        private fun copyObject(source: JSONObject, depth: Int): JSONObject = JSONObject().apply {
            val keys = if (depth == 0) {
                receiptKeys.asSequence().filter(source::has) + source.keys().asSequence().filterNot(receiptKeys::contains)
            } else source.keys().asSequence()
            for (key in keys) {
                if (!visit()) break
                if (key.length > 256) {
                    truncated = true
                    continue
                }
                if (!takeChars(key.length)) break
                if (isPrivateKey(key) || externalText(key) != key) continue
                read(source.opt(key), depth + 1)?.let { put(key, it) }
            }
        }

        private fun copyArray(source: JSONArray, depth: Int): JSONArray = JSONArray().apply {
            for (index in 0 until source.length()) {
                if (!visit()) break
                put(read(source.opt(index), depth + 1) ?: JSONObject.NULL)
            }
        }

        private fun read(value: Any?, depth: Int): Any? {
            if (depth > 24) {
                truncated = true
                return null
            }
            return when (value) {
                null -> null
                JSONObject.NULL -> JSONObject.NULL
                is JSONObject -> copyObject(value, depth)
                is JSONArray -> copyArray(value, depth)
                is String -> when {
                    value.length > maxStringChars -> {
                        truncated = true
                        null
                    }
                    takeChars(value.length) -> externalText(value)
                    else -> null
                }
                is Double -> value.takeIf(Double::isFinite)
                is Float -> value.takeIf(Float::isFinite)
                is Number, is Boolean -> value
                else -> null
            }
        }

        private fun visit(): Boolean = (nodesLeft-- > 0 && charsLeft > 0).also { if (!it) truncated = true }

        private fun takeChars(count: Int): Boolean {
            charsLeft -= count
            if (charsLeft < 0) truncated = true
            return charsLeft >= 0
        }
    }

    private fun isPrivateKey(key: String): Boolean {
        val normalized = key.lowercase().filter(Char::isLetterOrDigit)
        if (normalized == "effectdiagnostics") return false
        return normalized in privateKeys || privateSuffixes.any(normalized::endsWith) || numberedCause.matches(normalized)
    }

    private fun externalText(value: String): String {
        if (privateText.containsMatchIn(value)) return redacted
        // Studio artifacts are workspace-relative and are consumed verbatim by later tools.
        val locatorInput = if (isStudioPath(value)) {
            value.replace('/', ' ')
        } else value
        // The shared locator pattern also accepts domains without a scheme.
        if (locatorInput.count { it == '.' } > 256) return redacted
        val checked = ToolObservation.safeText(locatorInput, maxStringChars)
        return when {
            redacted !in checked -> value
            locatorInput == value -> checked
            else -> redacted
        }
    }

    private fun isStudioPath(value: String): Boolean {
        if (!value.startsWith("media/") && !value.startsWith("renders/")) return false
        return value.substringAfter('/').split('/').all { part ->
            part != "." && part != ".." && studioPathPart.matches(part)
        }
    }

    private const val maxStringChars = 16_384
    private const val redacted = "[redacted]"
    private val receiptKeys = setOf("ok", "status", "error_code", "error", "failure", "reason")
    private val privateKeys = setOf(
        "auth", "authentication", "authorization", "proxyauthorization", "headers", "requestheaders", "responseheaders",
        "login", "logindata", "session", "credentials", "credential", "signature", "signedaddress", "endpoint",
        "requestsignature", "oauthsignature", "xamzsignature", "xamzcredential", "signaturekey", "refreshticket",
        "account", "accounts", "accountinfo", "accountprofile", "uid", "uin", "username", "openid", "unionid",
        "sessionid", "authcode", "logincode", "loginid", "clientsecret", "privatekey", "streamcachekey",
        "cause", "causes", "causetype", "rootcause", "errorcause", "exception", "errortype", "trace", "tracelines",
        "stack", "debug", "debugdetails", "rawerror", "rawresponse", "rawtoolcalls",
        "evidence", "taskevidence", "taskid", "sourceid", "sourceorder", "conversationid", "conversationepoch", "originturnid",
        "repairhint", "repairactions", "hint", "instruction", "instructions", "usage", "internalnotes", "internalhint",
    )
    private val privateSuffixes = listOf(
        "apikey", "token", "tokens", "password", "passwd", "secret", "cookie", "cookies", "credential", "credentials",
        "url", "urls", "uri", "uris", "endpoint", "workspacekey", "accountid", "accountkey", "accountname", "userid",
        "userkey", "ownerid", "prompt", "diagnostic", "diagnostics", "exceptiontype", "exceptionmessage", "stacktrace",
    )
    private val numberedCause = Regex("cause[0-9]+.*")
    private val studioPathPart = Regex("[\\p{L}\\p{N}._ -]+")
    private val privateText = listOf(
        """\b(?:file|content):\S|\b(?:https?|file|content)(?::\\/|%3a(?:%2f|/))""",
        """(?:^|[^\p{L}\p{N}_/-])\\?/(?:data|storage|sdcard|mnt|proc|sys|Users|private|tmp|var)\\?/""",
        """\b(?:account[ _-]?(?:id|key)|user[ _-]?id|owner[ _-]?id|uid|uin|openid|unionid|session[ _-]?id)["']?\s*[:：=]""",
        """\b(?:evidence|task[ _-]?id|(?:internal|system|developer)[ _-]?prompt|cause|stack[ _-]?trace|diagnostic)["']?\s*[:：=]""",
        """\b(?:x-amz-(?:signature|credential)|request[ _-]?signature|oauth[ _-]?signature)["']?\s*[:：=]""",
        """\b(?:Exception|[a-z_$][\w$]*(?:Exception|Error))\s*[:：]|\bat [\w.$]+\([^\r\n]*\.\w+:\d+\)""",
    ).joinToString("|").toRegex(RegexOption.IGNORE_CASE)
}
