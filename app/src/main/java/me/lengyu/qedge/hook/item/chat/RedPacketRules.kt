package me.lengyu.qedge.hook.item.chat

internal object RedPacketRules {
    const val MAX_DELAY_MS = 60_000
    const val MAX_AGE_SECONDS = 120L
    enum class Kind { NORMAL, EXCLUSIVE, UNSUPPORTED }

    fun ids(raw: String): Set<String> = raw.split(Regex("[\\s,，;；、]+"))
        .map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun validIds(raw: String): Boolean = ids(raw).all { it.matches(Regex("[1-9][0-9]{4,19}")) }
    fun delay(raw: String): Int? = raw.toIntOrNull()?.takeIf { it in 0..MAX_DELAY_MS }

    fun kind(labels: Collection<String>): Kind {
        val text = labels.joinToString("\n")
        if (listOf("口令", "语音", "接龙", "画图", "一笔画", "拼图", "答题", "成语", "视频红包", "游戏红包")
                .any(text::contains)) return Kind.UNSUPPORTED
        if (text.contains("专属红包") || text.contains("專屬紅包")) return Kind.EXCLUSIVE
        return if (labels.any { it.trim() in setOf("QQ红包", "QQ 红包", "普通红包", "拼手气红包") })
            Kind.NORMAL else Kind.UNSUPPORTED
    }

    fun apiKind(messageType: Int): Kind = when (messageType) {
        2, 3 -> Kind.NORMAL
        7, 8, 11, 12 -> Kind.EXCLUSIVE
        else -> Kind.UNSUPPORTED
    }

    fun excludedExclusive(messageType: Int, channel: Int): Boolean =
        apiKind(messageType) == Kind.EXCLUSIVE || channel == 1024

    fun openLabel(label: String): Boolean = label.trim() in setOf(
        "开", "開", "拆", "拆开", "拆開", "拆红包", "拆紅包", "领取", "領取", "领取红包", "領取紅包", "打开红包", "打開紅包"
    )

    fun receivingPage(labels: Collection<String>, wallet: Boolean): Boolean =
        wallet || labels.any(::openLabel) && labels.any { it.contains("红包") || it.contains("紅包") }

    fun allowed(
        kind: Kind, normal: Boolean,
        chatType: Int, peer: String, sender: String,
        blockedGroups: Set<String>, blockedSenders: Set<String>
    ): Boolean = chatType in 1..2 && peer.isNotBlank() && sender.isNotBlank() &&
        sender !in blockedSenders && !(chatType == 2 && peer in blockedGroups) &&
        when (kind) {
            Kind.NORMAL -> normal
            Kind.EXCLUSIVE -> false
            Kind.UNSUPPORTED -> false
        }

    fun readyAt(receivedAt: Long, delayMs: Int): Long = receivedAt + delayMs.coerceIn(0, MAX_DELAY_MS)

    fun mayJump(foreground: Boolean, autoJump: Boolean, backgroundJump: Boolean, locked: Boolean): Boolean =
        !locked && if (foreground) autoJump else backgroundJump

    fun qqChatType(chatType: Int): Int? = when (chatType) {
        1 -> 0
        2 -> 1
        else -> null
    }

    fun fresh(messageSeconds: Long, sinceSeconds: Long, nowSeconds: Long): Boolean =
        messageSeconds >= sinceSeconds && messageSeconds in (nowSeconds - MAX_AGE_SECONDS)..(nowSeconds + 5)

    fun confirmed(amount: Long, recipients: Collection<Long>?, self: Long): Boolean =
        self > 0 && amount > 0 && recipients?.contains(self) == true
}

internal class RedPacketLedger(private val capacity: Int = 1024) {
    private val entries = LinkedHashMap<String, Long>()
    fun add(key: String, now: Long): Boolean {
        entries.entries.removeAll { now - it.value > (RedPacketRules.MAX_AGE_SECONDS + 10) * 1000 }
        if (entries.containsKey(key) || entries.size >= capacity) return false
        entries[key] = now
        return true
    }
    fun contains(key: String): Boolean = entries.containsKey(key)
}
