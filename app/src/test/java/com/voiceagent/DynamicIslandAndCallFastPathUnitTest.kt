package com.voiceagent

import com.voiceagent.autonomous.AutonomousTaskEngine
import com.voiceagent.autonomous.AutonomousTaskHelpers
import com.voiceagent.config.asStrOrNull
import com.voiceagent.orchestrator.ConversationPhase
import com.voiceagent.orchestrator.LocalFastPathMatcher
import com.voiceagent.orchestrator.TurnStateMachine
import com.voiceagent.tools.DeviceIntentTool
import com.voiceagent.ui.CutoutGeometryResolver
import com.voiceagent.ui.CutoutRect
import com.voiceagent.ui.CutoutType
import com.voiceagent.ui.FloatingOverlayLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicIslandAndCallFastPathUnitTest {

    @Test
    fun cutoutGeometryResolver_classifiesAllAndroidDisplayCutoutsAndLandscape() {
        val centerHole = CutoutGeometryResolver.resolveFromMetrics(
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 3f,
            isLandscape = false,
            statusBarTopPx = 108,
            topCutoutRects = listOf(CutoutRect(495, 24, 585, 102)),
            safeInsetTopPx = 108
        )
        assertEquals(CutoutType.CENTER_PUNCH_HOLE, centerHole.type)
        assertFalse(centerHole.shouldHide)
        assertTrue(centerHole.centerGapWidthDp >= 32)
        assertTrue(centerHole.expandedTopYPx >= 108)

        val leftHole = CutoutGeometryResolver.resolveFromMetrics(
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 3f,
            isLandscape = false,
            statusBarTopPx = 108,
            topCutoutRects = listOf(CutoutRect(36, 24, 120, 102)),
            safeInsetTopPx = 108
        )
        assertEquals(CutoutType.LEFT_CUTOUT, leftHole.type)
        assertFalse(leftHole.shouldHide)
        assertEquals(0, leftHole.centerGapWidthDp)
        assertTrue(leftHole.expandedTopYPx >= 108)

        val rightHole = CutoutGeometryResolver.resolveFromMetrics(
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 3f,
            isLandscape = false,
            statusBarTopPx = 108,
            topCutoutRects = listOf(CutoutRect(960, 24, 1044, 102)),
            safeInsetTopPx = 108
        )
        assertEquals(CutoutType.RIGHT_CUTOUT, rightHole.type)
        assertFalse(rightHole.shouldHide)
        assertEquals(0, rightHole.centerGapWidthDp)

        val wideNotch = CutoutGeometryResolver.resolveFromMetrics(
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 3f,
            isLandscape = false,
            statusBarTopPx = 110,
            topCutoutRects = listOf(CutoutRect(280, 0, 800, 110)),
            safeInsetTopPx = 110
        )
        assertEquals(CutoutType.WIDE_NOTCH, wideNotch.type)
        assertFalse(wideNotch.shouldHide)
        assertTrue(wideNotch.bubbleTopYPx >= 110)

        val noCutout = CutoutGeometryResolver.resolveFromMetrics(
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 3f,
            isLandscape = false,
            statusBarTopPx = 84,
            topCutoutRects = emptyList(),
            safeInsetTopPx = 0
        )
        assertEquals(CutoutType.NO_CUTOUT, noCutout.type)
        assertFalse(noCutout.shouldHide)
        assertEquals(0, noCutout.centerGapWidthDp)

        val landscape = CutoutGeometryResolver.resolveFromMetrics(
            screenWidthPx = 2400,
            screenHeightPx = 1080,
            density = 3f,
            isLandscape = true,
            statusBarTopPx = 72,
            topCutoutRects = listOf(CutoutRect(0, 495, 96, 585)),
            safeInsetTopPx = 0
        )
        assertEquals(CutoutType.LANDSCAPE_OR_FULLSCREEN, landscape.type)
        assertTrue(landscape.shouldHide)

        val wideLeftDual = CutoutGeometryResolver.resolveFromMetrics(
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 3f,
            isLandscape = false,
            statusBarTopPx = 108,
            topCutoutRects = listOf(CutoutRect(140, 24, 410, 102)),
            safeInsetTopPx = 108
        )
        assertEquals(CutoutType.LEFT_CUTOUT, wideLeftDual.type)
        assertTrue(wideLeftDual.horizontalOffsetPx > 0)
    }

    @Test
    fun deviceIntentTool_fuzzyContactMatcher_resolvesPhoneticVariantsWithoutFalsePositives() {
        assertTrue(DeviceIntentTool.isFuzzyContactMatch("babhi", "Bhabhi"))
        assertTrue(DeviceIntentTool.isFuzzyContactMatch("babhi", "Bhabhi Jio"))
        assertTrue(DeviceIntentTool.isFuzzyContactMatch("bhabi", "Bhabhi"))
        assertTrue(DeviceIntentTool.isFuzzyContactMatch("bhaya", "Bhaiya"))
        assertTrue(DeviceIntentTool.isFuzzyContactMatch("mammi", "Mami"))

        assertFalse(DeviceIntentTool.isFuzzyContactMatch("ram", "Shyam"))
        assertFalse(DeviceIntentTool.isFuzzyContactMatch("priya", "Priyanka"))
        assertFalse(DeviceIntentTool.isFuzzyContactMatch("mom", "Dad"))
    }

    @Test
    fun localFastPathMatcher_matchesEnglishAndHindiCallCommandsWithoutFalsePositives() {
        val callToBabhi = LocalFastPathMatcher.match("Hey Sarah, call to babhi")
        assertNotNull(callToBabhi)
        assertEquals("device_intent", callToBabhi?.toolName)
        assertEquals("place_call", callToBabhi?.action)
        assertEquals("babhi", callToBabhi?.extraArgs?.get("target").asStrOrNull())

        val callMom = LocalFastPathMatcher.match("call Mom")
        assertEquals("place_call", callMom?.action)
        assertEquals("mom", callMom?.extraArgs?.get("target").asStrOrNull())

        val phoneDad = LocalFastPathMatcher.match("phone dad")
        assertEquals("place_call", phoneDad?.action)
        assertEquals("dad", phoneDad?.extraArgs?.get("target").asStrOrNull())

        val hindiCall = LocalFastPathMatcher.match("babhi ko call karo")
        assertEquals("place_call", hindiCall?.action)
        assertEquals("babhi", hindiCall?.extraArgs?.get("target").asStrOrNull())

        val hindiPhoneLagao = LocalFastPathMatcher.match("Priya Sharma ko phone lagao")
        assertEquals("place_call", hindiPhoneLagao?.action)
        assertEquals("priya sharma", hindiPhoneLagao?.extraArgs?.get("target").asStrOrNull())

        // False positives must fall back to LLM (null)
        assertNull(LocalFastPathMatcher.match("call me back"))
        assertNull(LocalFastPathMatcher.match("call me Ishmael"))
        assertNull(LocalFastPathMatcher.match("call mom on whatsapp"))
        assertNull(LocalFastPathMatcher.match("video call babhi"))
        assertNull(LocalFastPathMatcher.match("call my boss and tell him I am late"))
        assertNull(LocalFastPathMatcher.match("call police"))
    }

    @Test
    fun turnStateMachine_postTurnAndAudioLoopPhaseResetsAvoidStuckListening() {
        assertEquals(
            ConversationPhase.STOPPED,
            TurnStateMachine.resolvePostTurnPhase(running = false, micMuted = false, callPaused = false)
        )
        assertEquals(
            ConversationPhase.IDLE_STANDBY,
            TurnStateMachine.resolvePostTurnPhase(running = true, micMuted = true, callPaused = false)
        )
        assertEquals(
            ConversationPhase.IDLE_STANDBY,
            TurnStateMachine.resolvePostTurnPhase(running = true, micMuted = false, callPaused = true)
        )
        assertEquals(
            ConversationPhase.IDLE_STANDBY,
            TurnStateMachine.resolvePostTurnPhase(running = true, micMuted = false, callPaused = false, placedCall = true)
        )
        assertEquals(
            ConversationPhase.LISTENING,
            TurnStateMachine.resolvePostTurnPhase(running = true, micMuted = false, callPaused = false, placedCall = false)
        )

        assertTrue(TurnStateMachine.shouldForceIdleInAudioLoop(ConversationPhase.LISTENING, callActive = true, micMuted = false))
        assertTrue(TurnStateMachine.shouldForceIdleInAudioLoop(ConversationPhase.SPEAKING, callActive = true, micMuted = false))
        assertFalse(TurnStateMachine.shouldForceIdleInAudioLoop(ConversationPhase.IDLE_STANDBY, callActive = true, micMuted = false))

        assertTrue(TurnStateMachine.shouldForceIdleInAudioLoop(ConversationPhase.LISTENING, callActive = false, micMuted = true))
        assertFalse(TurnStateMachine.shouldForceIdleInAudioLoop(ConversationPhase.THINKING, callActive = false, micMuted = true))
        assertFalse(TurnStateMachine.shouldForceIdleInAudioLoop(ConversationPhase.SPEAKING_REPLY, callActive = false, micMuted = true))
    }

    @Test
    fun floatingOverlayLogic_hidesOnCallAndLandscapeAndRespectsPostTurnCooldown() {
        assertFalse(
            FloatingOverlayLogic.shouldShowOverlay(
                enabled = true,
                hasPermission = true,
                appInForeground = false,
                temporarilyDismissed = false,
                autoHideWhenIdle = false,
                phase = ConversationPhase.THINKING,
                activeAutonomousCount = 0,
                hasPendingConfirmation = false,
                callPaused = true
            )
        )
        assertFalse(
            FloatingOverlayLogic.shouldShowOverlay(
                enabled = true,
                hasPermission = true,
                appInForeground = false,
                temporarilyDismissed = false,
                autoHideWhenIdle = false,
                phase = ConversationPhase.THINKING,
                activeAutonomousCount = 0,
                hasPendingConfirmation = false,
                landscapeOrFullscreen = true
            )
        )
        assertTrue(
            FloatingOverlayLogic.shouldShowOverlay(
                enabled = true,
                hasPermission = true,
                appInForeground = false,
                temporarilyDismissed = false,
                autoHideWhenIdle = true,
                phase = ConversationPhase.IDLE_STANDBY,
                activeAutonomousCount = 0,
                hasPendingConfirmation = false,
                withinPostTurnGrace = true
            )
        )
        assertFalse(
            FloatingOverlayLogic.shouldShowOverlay(
                enabled = true,
                hasPermission = true,
                appInForeground = false,
                temporarilyDismissed = false,
                autoHideWhenIdle = true,
                phase = ConversationPhase.IDLE_STANDBY,
                activeAutonomousCount = 0,
                hasPendingConfirmation = false,
                withinPostTurnGrace = false
            )
        )
    }

    @Test
    fun autonomousTaskEngine_includesAutonomousTaskToolForOneShotStopTasks() {
        val oneShotTools = AutonomousTaskEngine.toolsForTask(AutonomousTaskHelpers.MODE_ONE_SHOT)
        assertTrue("autonomous_task" in oneShotTools)

        val intervalTools = AutonomousTaskEngine.toolsForTask(AutonomousTaskHelpers.MODE_INTERVAL_WATCH)
        assertFalse("autonomous_task" in intervalTools)
    }
}
