package dev.questshelf.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

/**
 * What a Rookie (VRP) public mirror needs to answer, and how a release name becomes an address.
 *
 * Three measured facts about the live mirror shape this class (see `docs/research/vrp-catalog.md` and
 * `docs/plan-vrp-catalog.md` section 14): it refuses a request unless **both** a current `X-API-Key`
 * and an allowed `User-Agent` are present (`rclone/v1.70` passes; `okhttp/4.12.0` and the Dalvik
 * default get a Cloudflare 403); it refuses them unless the connection negotiates **HTTP/2** — the same
 * refused request is answered as soon as `h2` is offered in ALPN, so an HTTP/1.1 client sees only a
 * block page however correct its headers are; and it keeps every release in a folder named by a hash
 * of the release name rather than by the name itself.
 *
 * Both the key and the address go stale in the real world — the operator rotates the key and the
 * mirror host has already moved once — so they arrive as arguments. The defaults here are only what
 * worked on the day they were measured, and are meant to be overridable from Settings.
 *
 * The key and the password are secrets: keep them out of messages, notices and logs, the way rule 9
 * of `AGENTS.md` requires of the ADB key. Nothing in this class puts either one in a returned string.
 */
class VrpMirror(
    /** The address as saved: kept as written so a bad one can be shown back to the user. */
    val baseUrl: String,
    private val apiKey: String,
    private val userAgent: String,
) {

    /** Parsed [baseUrl], or null when the saved address is not usable as an http(s) address. */
    val address: HttpUrl? = baseUrl.trim().toHttpUrlOrNull()

    /** True when [address] parsed, so a caller can ask for URLs at all. */
    val isUsable: Boolean get() = address != null

    /**
     * Headers for a request to [url]: the key and the User-Agent, and only for the mirror's own host.
     *
     * The key must not travel to any other server. Downloads and picture addresses can point
     * somewhere else (the user's own server, a CDN on a different name), and a leaked key is a
     * complaint from the mirror operator. Hosts are compared without case; the port is not part of
     * the comparison, because a mirror reached on another port is still that mirror.
     *
     * A blank key or User-Agent is left out rather than sent empty: an empty header is as much a
     * refusal as a missing one, and the caller's "the mirror answered 403" is then the truth.
     */
    fun headersFor(url: String): Map<String, String> {
        val mirror = address ?: return emptyMap()
        val target = url.toHttpUrlOrNull() ?: return emptyMap()
        if (!target.host.equals(mirror.host, ignoreCase = true)) return emptyMap()
        val headers = LinkedHashMap<String, String>(2)
        if (apiKey.isNotBlank()) headers["X-API-Key"] = apiKey
        if (userAgent.isNotBlank()) headers["User-Agent"] = userAgent
        return headers
    }

    /**
     * The folder name a release lives in: `md5(releaseName + "\n")`, hex, lower case. The newline is
     * part of what is hashed — Rookie's own client includes it, and a hash of the bare name finds
     * nothing [measured against the live mirror].
     *
     * Hashed as UTF-8, of the name with its surrounding space removed: the list is machine-written and
     * carries no padding, so a stray space from a hand-edited copy is not part of the name.
     *
     * Every release name in the list the day this was written is plain ASCII, so the UTF-8 choice is
     * invisible today; if the list ever gains an accented name and its download 404s while the entry
     * looks right, this line is the first suspect.
     */
    fun folderHash(releaseName: String): String {
        val digest = MessageDigest.getInstance("MD5")
            .digest((releaseName.trim() + "\n").toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * The address of volume [index] (1-based) of the release named [releaseName], or null when this
     * mirror has no usable address, the name is blank, or [index] is outside 1..999 (three digits is
     * the format the mirror uses, and 999 volumes is far past any release seen).
     *
     * The caller probes these addresses one volume at a time and stops at the first answer that is
     * not found: the list carries no volume count (its columns are named in `docs/research/
     * vrp-catalog.md`), so the count can only be learned by asking.
     */
    fun volumeUrl(releaseName: String, index: Int): String? {
        val base = address ?: return null
        val name = releaseName.trim()
        if (name.isEmpty() || index < 1 || index > MAX_VOLUMES) return null
        val hash = folderHash(name)
        return base.newBuilder()
            .addPathSegment(hash)
            .addPathSegment("$hash.7z.${index.toString().padStart(3, '0')}")
            .build()
            .toString()
    }

    companion object {

        /** Volumes past this are refused by [volumeUrl]; no release observed comes close. */
        const val MAX_VOLUMES = 999

        /** The mirror address measured live when this was written. Only a default: it is a setting. */
        const val DEFAULT_BASE_URL = "https://go.srcdl1.xyz/"

        /**
         * The key that worked when this was written, recovered from the released Windows client
         * (`scripts/find-rsl-key.ps1`). A secret, and it rotates.
         */
        const val DEFAULT_API_KEY = "6ca62a7d57d5eff818789f441eac3af033877be9eed862865aea6d2afb6f2091"

        /** What the mirror accepts today. OkHttp's own default is refused [measured]. */
        const val DEFAULT_USER_AGENT = "rclone/v1.70"

        /**
         * The archive password in the form a person reads and types, so a setting can hold it:
         * [passwordFromConfig] of the value the mirror's own published configuration carries.
         * A secret — keep it out of messages, notices and logs, as with [DEFAULT_API_KEY].
         */
        val DEFAULT_PASSWORD: String = passwordFromConfig("Z0w1OVZmZ1B4b0hS").orEmpty()

        /**
         * The archive password from the mirror's own published config, which stores it base64-encoded
         * (the live file is 85 bytes and holds only `baseUri` and `password`). Returns the decoded
         * password, or null when [rawConfigValue] is blank or is not base64 that decodes to usable
         * text.
         *
         * Deliberately *not* a guess between "decoded" and "as typed": a value that is already a plain
         * password can itself be valid base64, so decoding is done only here, only for a value read
         * out of the config, and never for something the user typed. Never call this twice on the
         * same value.
         */
        fun passwordFromConfig(rawConfigValue: String): String? {
            val raw = rawConfigValue.trim()
            if (raw.isEmpty()) return null
            val bytes = runCatching { java.util.Base64.getDecoder().decode(raw) }.getOrNull() ?: return null
            // Checked as bytes, before any decoding to text: reading control bytes as UTF-8 turns them
            // into replacement characters, which look like a password and are not one.
            if (bytes.isEmpty()) return null
            if (!bytes.all { it.toInt() in 0x20..0x7e }) return null
            return String(bytes, Charsets.UTF_8).takeIf { it.isNotBlank() }
        }
    }
}
