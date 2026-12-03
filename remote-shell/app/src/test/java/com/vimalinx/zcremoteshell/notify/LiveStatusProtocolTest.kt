package com.vimalinx.zcremoteshell.notify

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class LiveStatusProtocolTest {
    @Test
    fun buildsValidHyperOsParamV2SchemaAndRespectsByteCap() {
        val snap = LiveStatusSnapshot(
            state = AgentLiveState.RUNNING,
            deviceLabel = "Workstation",
            taskTitle = "重构认证模块并运行测试",
            detailText = "正在执行 ./gradlew testDebugUnitTest",
            runningCount = 2,
            pendingCount = 0,
            sinceMs = 1_700_000_000_000L,
        )
        assertEquals("2项运行", snap.islandWord)
        assertNull(snap.promotedChipText) // RUNNING + sinceMs lets chronometer render in chip

        val jsonStr = XiaomiFocusProtocol.buildParamJson(snap, protocolVersion = 2)
        assertTrue(jsonStr.toByteArray(StandardCharsets.UTF_8).size <= XiaomiFocusProtocol.PARAM_MAX_BYTES)

        val root = JSONObject(jsonStr)
        val paramV2 = root.getJSONObject("param_v2")
        assertEquals(1, paramV2.getInt("protocol"))
        assertEquals("zcode_live_running", paramV2.getString("business"))
        assertEquals(true, paramV2.getBoolean("updatable"))
        assertEquals(false, paramV2.getBoolean("enableFloat"))
        assertEquals("2项运行", paramV2.getString("aodTitle"))
        assertEquals(
            XiaomiFocusProtocol.PIC_ICON,
            paramV2.getJSONObject("param_island")
                .getJSONObject("smallIslandArea")
                .getJSONObject("picInfo")
                .getString("pic"),
        )
        assertEquals(2, paramV2.getJSONObject("baseInfo").getInt("type"))
        assertEquals("重构认证模块并运行测试", paramV2.getJSONObject("baseInfo").getString("title"))
        assertEquals("2项运行", paramV2.getJSONObject("hintInfo").getString("title"))
        assertEquals(XiaomiFocusProtocol.PIC_ICON, paramV2.getJSONObject("picInfo").getString("pic"))
    }

    @Test
    fun buildsValidHyperOs1ProtocolV1TemplateBaseScene() {
        val snap = LiveStatusSnapshot(
            state = AgentLiveState.RUNNING,
            deviceLabel = "Workstation",
            taskTitle = "重构认证模块并运行测试",
            detailText = "Agent 正在执行任务 · 点击查看",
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
        assertEquals("Agent 正在执行任务 · 点击查看", root.getString("content"))
        assertEquals("执行中", root.getString("desc1"))
        assertEquals("执行中 · 重构认证模块并运行测试", root.getString("ticker"))
        assertEquals(true, root.getBoolean("updatable"))
        assertEquals(false, root.getBoolean("enableFloat"))
    }

    @Test
    fun waitingApprovalEnablesFloatAndSetsShortChip() {
        val snap = LiveStatusSnapshot(
            state = AgentLiveState.WAITING_APPROVAL,
            deviceLabel = "Workstation",
            taskTitle = "命令执行权限确认",
            detailText = "请求执行 git push",
            runningCount = 1,
            pendingCount = 1,
            sinceMs = 1_700_000_000_000L,
        )
        assertEquals("待确认", snap.islandWord)
        assertNotNull(snap.promotedChipText)

        val paramV2 = JSONObject(XiaomiFocusProtocol.buildParamJson(snap)).getJSONObject("param_v2")
        assertEquals(true, paramV2.getBoolean("enableFloat"))
        assertEquals("zcode_live_waiting", paramV2.getString("business"))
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
            taskTitle = "执行中 · 实时焦点通知预览",
            detailText = "代码分析与构建验证中 · 8秒恢复",
            runningCount = 1,
        )
        val paramV2 = JSONObject(XiaomiFocusProtocol.buildParamJson(snap)).getJSONObject("param_v2")
        assertEquals("执行中 · 实时焦点通知预览", paramV2.getString("ticker"))
    }

    @Test
    fun rendersConciseSingleLineCapabilitySummaryOnHyperOs4() {
        val info = LiveCapabilityInfo(
            isXiaomiDevice = true,
            hyperOsProtocol = 3,
            hyperOsCanShowFocus = false,
            android16LiveSupported = true,
            android16LiveAllowed = true,
            notificationsEnabled = true,
        )
        val summary = info.summaryText(forceHyperOsExtras = true)
        assertEquals(1, summary.lines().size)
        assertTrue(summary.contains("超级岛"))
        assertTrue(summary.contains("已授权"))
    }
}
