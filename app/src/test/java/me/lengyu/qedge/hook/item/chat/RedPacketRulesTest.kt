package me.lengyu.qedge.hook.item.chat

import org.junit.Assert.*
import org.junit.Test

class RedPacketRulesTest {
    @Test fun apiMessageTypesUseHostUiClassification() {
        listOf(2, 3).forEach { assertEquals(RedPacketRules.Kind.NORMAL, RedPacketRules.apiKind(it)) }
        listOf(7, 8, 11, 12).forEach { assertEquals(RedPacketRules.Kind.EXCLUSIVE, RedPacketRules.apiKind(it)) }
    }
    @Test fun apiDoesNotConfuseRequestsChannelsWithMessageTypes() {
        listOf(0, 1, 6, 9, 10, 13, 15, 16, 20, 1024, 65536).forEach {
            assertEquals(RedPacketRules.Kind.UNSUPPORTED, RedPacketRules.apiKind(it))
        }
    }
    @Test fun zeroDelayHasNoArtificialQueueWait() {
        assertEquals(1000L, RedPacketRules.readyAt(1000L, 0))
    }
    @Test fun delayStartsAtReceiptNotAtUiBinding() {
        val deadline = RedPacketRules.readyAt(1000L, 500)
        assertEquals(1500L, deadline)
        assertTrue(1600L >= deadline)
    }
    @Test fun negativeAndOversizedDelaysAreClamped() {
        assertEquals(1000L, RedPacketRules.readyAt(1000L, -1))
        assertEquals(61000L, RedPacketRules.readyAt(1000L, Int.MAX_VALUE))
    }
    @Test fun longUptimeDoesNotOverflowIntDelayArithmetic() {
        assertEquals(5_000_060_000L, RedPacketRules.readyAt(5_000_000_000L, 60000))
    }
    @Test fun foregroundJumpRequiresOwnSwitch() {
        assertFalse(RedPacketRules.mayJump(true, false, false, false))
        assertFalse(RedPacketRules.mayJump(true, false, true, false))
        assertTrue(RedPacketRules.mayJump(true, true, false, false))
    }
    @Test fun backgroundJumpRequiresOwnSwitch() {
        assertFalse(RedPacketRules.mayJump(false, true, false, false))
        assertTrue(RedPacketRules.mayJump(false, false, true, false))
        assertTrue(RedPacketRules.mayJump(false, true, true, false))
    }
    @Test fun lockedDeviceNeverJumps() {
        assertFalse(RedPacketRules.mayJump(true, true, true, true))
        assertFalse(RedPacketRules.mayJump(false, true, true, true))
    }
    @Test fun qqConversationTypeConversion() {
        assertEquals(0, RedPacketRules.qqChatType(1))
        assertEquals(1, RedPacketRules.qqChatType(2))
        listOf(0, 3, 100).forEach { assertNull(RedPacketRules.qqChatType(it)) }
    }
    @Test fun delayedMessagesRetainOriginalTimeBoundary() {
        assertTrue(RedPacketRules.fresh(1000, 1000, 1060))
        assertFalse(RedPacketRules.fresh(1000, 1000, 1121))
        assertFalse(RedPacketRules.fresh(999, 1000, 1060))
    }
    @Test fun openButtonLabels() {
        listOf("开", "開", "拆", "拆开", "拆紅包", "领取", "領取紅包", "打开红包").forEach {
            assertTrue(it, RedPacketRules.openLabel(it))
        }
    }
    @Test fun unrelatedLabelsAreNotOpenButtons() {
        listOf("查看领取详情", "立即支付", "打开钱包", "已领取", "领取记录", "关闭", "").forEach {
            assertFalse(it, RedPacketRules.openLabel(it))
        }
    }
    @Test fun ordinaryDialogNeedsRedPacketContext() {
        assertFalse(RedPacketRules.receivingPage(listOf("领取", "每日积分"), false))
        assertFalse(RedPacketRules.receivingPage(listOf("QQ红包", "关闭"), false))
        assertTrue(RedPacketRules.receivingPage(listOf("QQ红包", "开"), false))
        assertTrue(RedPacketRules.receivingPage(listOf("專屬紅包", "拆"), false))
    }
    @Test fun recognizedWalletPageCanHaveAnImageButton() {
        assertTrue(RedPacketRules.receivingPage(emptyList(), true))
    }
    @Test fun listSeparatorsAndDeduplication() {
        assertEquals(setOf("12345", "23456", "34567", "45678"),
            RedPacketRules.ids("12345，23456\n34567;45678 12345、23456；34567"))
    }
    @Test fun emptyLists() {
        assertTrue(RedPacketRules.ids(" \n，;").isEmpty())
        assertTrue(RedPacketRules.validIds(""))
    }
    @Test fun invalidLists() {
        listOf("群12345", "1234", "012345", "12345.0", "12345 OR 1", "999999999999999999999").forEach {
            assertFalse(it, RedPacketRules.validIds(it))
        }
    }
    @Test fun validLists() { assertTrue(RedPacketRules.validIds("12345\n12345678901234567890")) }
    @Test fun delayBounds() {
        assertEquals(0, RedPacketRules.delay("0"))
        assertEquals(60000, RedPacketRules.delay("60000"))
        listOf("-1", "60001", "1.5", "100000000000000", "abc", "").forEach { assertNull(RedPacketRules.delay(it)) }
    }
    @Test fun normalKinds() {
        listOf("QQ红包", "QQ 红包", "普通红包", "拼手气红包").forEach {
            assertEquals(RedPacketRules.Kind.NORMAL, RedPacketRules.kind(listOf(it)))
        }
    }
    @Test fun exclusivePrecedesNormal() {
        assertEquals(RedPacketRules.Kind.EXCLUSIVE, RedPacketRules.kind(listOf("QQ红包", "专属红包")))
    }
    @Test fun tasksAreExcluded() {
        listOf("口令红包", "语音红包", "接龙红包", "画图红包", "一笔画红包", "拼图红包", "答题红包", "成语红包", "视频红包", "游戏红包").forEach {
            assertEquals(it, RedPacketRules.Kind.UNSUPPORTED, RedPacketRules.kind(listOf("QQ红包", it)))
        }
    }
    @Test fun unknownIsNotNormal() { assertEquals(RedPacketRules.Kind.UNSUPPORTED, RedPacketRules.kind(listOf("未知类型"))) }
    private fun allowed(kind: RedPacketRules.Kind = RedPacketRules.Kind.NORMAL, normal: Boolean = true,
                        type: Int = 2, groups: Set<String> = emptySet(),
                        users: Set<String> = emptySet()) =
        RedPacketRules.allowed(kind, normal, type, "12345", "23456", groups, users)
    @Test fun normalToggle() { assertTrue(allowed()); assertFalse(allowed(normal = false)) }
    @Test fun exclusivePacketsAreAlwaysRejected() {
        assertFalse(allowed(kind = RedPacketRules.Kind.EXCLUSIVE, normal = true))
        assertFalse(allowed(kind = RedPacketRules.Kind.EXCLUSIVE, normal = false))
    }
    @Test fun exclusiveMessageTypesAndChannelAreExcluded() {
        listOf(7, 8, 11, 12).forEach { assertTrue(RedPacketRules.excludedExclusive(it, 1)) }
        listOf(2, 3).forEach {
            assertFalse(RedPacketRules.excludedExclusive(it, 1))
            assertTrue(RedPacketRules.excludedExclusive(it, 1024))
        }
    }
    @Test fun normalAndLuckyBothUseNormalPolicy() {
        listOf(2, 3).forEach {
            assertTrue(allowed(kind = RedPacketRules.apiKind(it)))
            assertFalse(allowed(kind = RedPacketRules.apiKind(it), normal = false))
        }
    }
    @Test fun traditionalExclusiveLabelIsAlsoExcluded() {
        assertFalse(allowed(kind = RedPacketRules.kind(listOf("QQ红包", "專屬紅包"))))
    }
    @Test fun unsupportedType() {
        assertFalse(allowed(kind = RedPacketRules.Kind.UNSUPPORTED))
        listOf(0, 3, 100).forEach { assertFalse(allowed(type = it)) }
    }
    @Test fun groupBlacklist() {
        assertFalse(allowed(groups = setOf("12345")))
        assertTrue(allowed(type = 1, groups = setOf("12345")))
        assertTrue(allowed(groups = setOf("123456")))
    }
    @Test fun senderBlacklistInBothChats() {
        assertFalse(allowed(users = setOf("23456")))
        assertFalse(allowed(type = 1, users = setOf("23456")))
        assertTrue(allowed(users = setOf("234567")))
    }
    @Test fun rejectUnknownIds() {
        assertFalse(RedPacketRules.allowed(RedPacketRules.Kind.NORMAL, true, 2, "", "23456", emptySet(), emptySet()))
        assertFalse(RedPacketRules.allowed(RedPacketRules.Kind.NORMAL, true, 2, "12345", "", emptySet(), emptySet()))
    }
    @Test fun oldMessagesExcluded() {
        assertFalse(RedPacketRules.fresh(99, 100, 110))
        assertFalse(RedPacketRules.fresh(100, 100, 221))
        assertFalse(RedPacketRules.fresh(117, 100, 110))
        assertTrue(RedPacketRules.fresh(110, 100, 110))
    }
    @Test fun successNeedsOwnRecipientAndAmount() {
        assertTrue(RedPacketRules.confirmed(1, listOf(12345L), 12345))
        assertFalse(RedPacketRules.confirmed(1, listOf(23456L), 12345))
        assertFalse(RedPacketRules.confirmed(0, listOf(12345L), 12345))
        assertFalse(RedPacketRules.confirmed(1, null, 12345))
        assertFalse(RedPacketRules.confirmed(1, listOf(0L), 0))
    }
    @Test fun duplicateAttemptsRejected() {
        val ledger = RedPacketLedger()
        assertTrue(ledger.add("account:bill", 0))
        assertFalse(ledger.add("account:bill", 100))
        assertTrue(ledger.add("another:bill", 100))
    }
    @Test fun ledgerIsBoundedWithoutReopeningRecentPackets() {
        val ledger = RedPacketLedger(1)
        assertTrue(ledger.add("first", 0))
        assertFalse(ledger.add("second", 100))
        assertFalse(ledger.add("first", 100))
        assertTrue(ledger.add("second", 131000))
        assertFalse(ledger.contains("first"))
    }
}
