package com.lightningstudio.watchrss.phone.rollout

import org.json.JSONObject

internal fun interface WeChatMembershipLinks {
    /** Re-read immediately before dispatch, after the optional login handoff. */
    fun activeMembershipLink(): WeChatMembershipLink?
    suspend fun prepareMembershipLink() = Unit
}

/** Only the base link is configurable. Never accept query, fragment, credentials or redirects here. */
internal class WeChatMembershipLink private constructor(val url: String, private val expiresAt: Long) {
    fun usableAt(now: Long) = now < expiresAt - 60_000L

    companion object {
        const val FIELD = "wechatMembershipLink"
        private val allowed = Regex("""https://wxmpurl\.cn/[A-Za-z0-9]{6,64}""")

        // First rollout only, verified by query_urllink. Never revive after remote control is seen.
        val transition = WeChatMembershipLink("https://wxmpurl.cn/t4gO0PlGuHn", 1_799_914_706_000L)

        fun parse(value: JSONObject?): WeChatMembershipLink? {
            if (value == null || value.length() != 2) return null
            val url = value.opt("url") as? String ?: return null
            if (!allowed.matches(url)) return null
            val expiresAt = value.opt("expiresAt") as? Long ?: return null
            if (expiresAt !in 1_000_000_000_000L..9_999_999_999_999L) return null
            return WeChatMembershipLink(url, expiresAt)
        }
    }
}
