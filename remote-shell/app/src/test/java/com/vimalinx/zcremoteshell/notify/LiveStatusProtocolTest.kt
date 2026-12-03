package com.vimalinx.zcremoteshell.notify

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class LiveStatusProtocolTest {
    @Test
    fun buildsDidiStyleTwoZoneHyperOsParamV2WithoutRightSideIcon() {
        val snap = LiveStatusSnapshot(
            state = AgentLiveState.RUNNING,
            deviceLabel = "Workstation",
            taskTitle = "重构认证模块并运行测试",
            detailText = "Workstation",
            runningCount = 2,
            pendingCount = 0,
            sinceMs = 1_700_000_000_000L,
        )
        assertEquals("2项运行", snap.islandWord)
        assertNull(snap.promotedChipText) // RUNNING + sinceMs lets chronometer render in chip

        val jsonStr = XiaomiFocusProtocol.buildParamJson(snap, protocolVersion = 3)
        assertTrue(jsonStr.toByteArray(StandardCharsets.UTF_8).size <= XiaomiFocusProtocol.PARAM_MAX_BYTES)

        val root = JSONObject(jsonStr)
        val paramV2 = root.getJSONObject("param_v2")
        assertEquals(1, paramV2.getInt("protocol"))
        assertEquals("zcode_live_running", paramV2.getString("business"))
        assertEquals(true, paramV2.getBoolean("updatable"))
        assertEquals(false, paramV2.getBoolean("enableFloat"))
        assertEquals(false, paramV2.getBoolean("showSmallIcon"))
        assertEquals("2项运行", paramV2.getString("aodTitle"))
        // Right-side "Z" icon MUST NOT be attached on expanded Focus card
        assertFalse(paramV2.has("picInfo"))

        assertEquals(
            XiaomiFocusProtocol.PIC_ICON,
            paramV2.getJSONObject("param_island")
                .getJSONObject("smallIslandArea")
                .getJSONObject("picInfo")
                .getString("pic"),
        )
        val baseInfo = paramV2.getJSONObject("baseInfo")
        assertEquals(1, baseInfo.getInt("type"))
        assertEquals(true, baseInfo.getBoolean("showDivider"))
        assertEquals("重构认证模块并运行测试", baseInfo.getString("title"))
        assertEquals("Workstation", baseInfo.getString("content"))

        val hintInfo = paramV2.getJSONObject("hintInfo")
        assertEquals(1, hintInfo.getInt("type"))
        assertEquals("2 个任务同步中", hintInfo.getString("title"))
        val actionInfo = hintInfo.getJSONObject("actionInfo")
        assertEquals(XiaomiFocusProtocol.ACTION_PRIMARY, actionInfo.getString("action"))
        assertEquals("查看会话", actionInfo.getString("actionTitle"))
    }

    @Test
    fun buildsValidHyperOs1ProtocolV1TemplateBaseScene() {
        val snap = LiveStatusSnapshot(
            state = AgentLiveState.RUNNING,
            deviceLabel = "Workstation",
            taskTitle = "重构认证模块并运行测试",
            detailText = "Workstation",
            runningCount = 1,
            pendingCount = 0,
            sinceMs = 1_700_000_000_000L,
        )
        val jsonStr = XiaomiFocusProtocol.buildParamJson(snap, protocolVersion = 1)
        assertTrue(jsonStr.toByteArray(StandardCharsets.UTF_8).size <= XiaomiFocusProtocol.PARAM_MAX_BYTES)

        val root = JSONObject(jsonStr)
        assertEquals(1, root.getInt("protocol"))
        assertEquals(XiaomiFocusProtocol.SCENE_TEMPLATE_BASE, root.getString("scene"))
        assertEquals("重构认证模块并运行测试", root.getString("title"))
        assertEquals("Workstation", root.getString("content"))
        assertEquals("执行中", root.getString("desc1"))
        assertEquals("执行中 · 重构认证模块并运行测试", root.getString("ticker"))
        assertEquals(true, root.getBoolean("updatable"))
        assertEquals(false, root.getBoolean("enableFloat"))
    }

    @Test
    fun waitingApprovalEnablesFloatAndHighlightsActionPill() {
        val snap = LiveStatusSnapshot(
            state = AgentLiveState.WAITING_APPROVAL,
            deviceLabel = "Workstation",
            taskTitle = "命令执行权限确认",
            detailText = "Workstation",
            runningCount = 1,
            pendingCount = 1,
            sinceMs = 1_700_000_000_000L,
        )
        assertEquals("待确认", snap.islandWord)
        assertEquals("去确认", snap.primaryActionLabel)
        assertNotNull(snap.promotedChipText)

        val paramV2 = JSONObject(XiaomiFocusProtocol.buildParamJson(snap)).getJSONObject("param_v2")
        assertEquals(true, paramV2.getBoolean("enableFloat"))
        assertEquals("zcode_live_waiting", paramV2.getString("business"))
        val actionInfo = paramV2.getJSONObject("hintInfo").getJSONObject("actionInfo")
        assertEquals("去确认", actionInfo.getString("actionTitle"))
        assertEquals("#D97706", actionInfo.getString("actionBgColor"))
    }

    @Test
    fun truncatesOversizedUtf8PayloadUnder3072Bytes() {
        val huge = "中".repeat(2000)
        val snap = LiveStatusSnapshot(
            state = AgentLiveState.RUNNING,
            deviceLabel = "PC",
            taskTitle = huge,
            detailText = huge,
            runningCount = 1,
        )
        val jsonV1 = XiaomiFocusProtocol.buildParamJson(snap, protocolVersion = 1)
        assertTrue(jsonV1.toByteArray(StandardCharsets.UTF_8).size <= XiaomiFocusProtocol.PARAM_MAX_BYTES)
        val jsonV2 = XiaomiFocusProtocol.buildParamJson(snap, protocolVersion = 2)
        assertTrue(jsonV2.toByteArray(StandardCharsets.UTF_8).size <= XiaomiFocusProtocol.PARAM_MAX_BYTES)
    }

    @Test
    fun avoidsDuplicateIslandWordPrefixInTicker() {
        val snap = LiveStatusSnapshot(
            state = AgentLiveState.RUNNING,
            deviceLabel = "Workstation",
            taskTitle = "执行中 · 测试任务",
            detailText = "Workstation",
            runningCount = 1,
        )
        val paramV2 = JSONObject(XiaomiFocusProtocol.buildParamJson(snap)).getJSONObject("param_v2")
        assertEquals("执行中 · 测试任务", paramV2.getString("ticker"))
    }

    @Test
    fun detectsMajorCustomRomFamiliesAndConciseCapabilitySummary() {
        assertEquals(OemLiveAdapter.RomFamily.HYPEROS, OemLiveAdapter.detectRomFamily("Xiaomi", "REDMI", "OS4.0"))
        assertEquals(OemLiveAdapter.RomFamily.COLOROS, OemLiveAdapter.detectRomFamily("OnePlus", "OnePlus", "CPH"))
        assertEquals(OemLiveAdapter.RomFamily.ORIGINOS, OemLiveAdapter.detectRomFamily("vivo", "iQOO", "PD"))
        assertEquals(OemLiveAdapter.RomFamily.FLYME, OemLiveAdapter.detectRomFamily("meizu", "meizu", "Flyme 11"))
        assertEquals(OemLiveAdapter.RomFamily.MAGICOS, OemLiveAdapter.detectRomFamily("HONOR", "HONOR", "MagicOS"))
        assertEquals(OemLiveAdapter.RomFamily.ONEUI, OemLiveAdapter.detectRomFamily("samsung", "samsung", "UP1A"))
        assertEquals(OemLiveAdapter.RomFamily.AOSP, OemLiveAdapter.detectRomFamily("Google", "google", "BP2A"))

        val info = LiveCapabilityInfo(
            isXiaomiDevice = true,
            hyperOsProtocol = 3,
            hyperOsCanShowFocus = true,
            android16LiveSupported = true,
            android16LiveAllowed = true,
            notificationsEnabled = true,
            romFamily = OemLiveAdapter.RomFamily.HYPEROS,
        )
        val summary = info.summaryText(forceHyperOsExtras = true)
        assertEquals(1, summary.lines().size)
        assertEquals("HyperOS 超级岛 · 已授权", summary)

        // Ensure idle default detail contains no verbose filler
        val idle = LiveStatusSnapshot(AgentLiveState.IDLE, "Workstation", "", "")
        assertEquals("Workstation", idle.sanitizedTitle)
        assertEquals("已连接", idle.sanitizedDetail)
    }
}
