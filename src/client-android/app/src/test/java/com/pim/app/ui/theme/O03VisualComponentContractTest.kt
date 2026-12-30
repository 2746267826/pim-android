package com.pim.app.ui.theme

import androidx.compose.ui.unit.dp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O03 visual component contract / O03 视觉组件契约.
 *
 * Source-level lock for the wiring the acceptance test reads back at runtime:
 * shared button touch target, merged semantics, polite live regions, phase-aware
 * recording labels and disabled bindings. Value assertions keep the 48.dp
 * accessibility floor from silently shrinking.
 */
class O03VisualComponentContractTest {
    @Test
    fun pimButtonKeepsMaterial3ButtonAndTouchTargetWiring() {
        val button = component("PimButton.kt").readText()
        assertContains(button, "androidx.compose.material3.Button")
        assertContains(button, "enabled = enabled")
        assertContains(
            button,
            "defaultMinSize(minHeight = PimTheme.dimensions.minimumTouchTarget)",
        )
        assertContains(button, "shape = MaterialTheme.shapes.small")
    }

    @Test
    fun dimensionsLockAccessibilityFloorAndSharedSpacing() {
        assertEquals(48.dp, PimDefaultDimensions.minimumTouchTarget)
        assertEquals(18.dp, PimDefaultDimensions.iconSize)
        assertEquals(1.dp, PimDefaultDimensions.borderWidth)
        assertEquals(4.dp, PimDefaultDimensions.floatingElevation)
        assertEquals(16.dp, PimDefaultDimensions.sectionPadding)
        assertEquals(10.dp, PimDefaultDimensions.sectionGap)
        assertEquals(32.dp, PimDefaultDimensions.recordingWaveWidth)
        assertEquals(20.dp, PimDefaultDimensions.recordingWaveHeight)

        val tokens = theme("PimThemeTokens.kt").readText()
        assertContains(tokens, "val minimumTouchTarget: Dp = 48.dp")
    }

    @Test
    fun factChipSectionAndFloatingSurfaceKeepSharedSemanticsWiring() {
        val chip = component("PimFactChip.kt").readText()
        assertContains(chip, "semantics(mergeDescendants = true)")
        assertContains(chip, "Text(label")
        assertContains(chip, "Text(value")

        val section = component("PimSection.kt").readText()
        assertContains(section, "style = MaterialTheme.typography.titleMedium")
        assertContains(section, "Modifier.padding(dimensions.sectionPadding)")
        assertContains(section, "spacedBy(dimensions.sectionGap)")

        val floating = component("PimFloatingSurface.kt").readText()
        assertContains(floating, "BorderStroke(PimTheme.dimensions.borderWidth")
        assertContains(floating, "shadowElevation = PimTheme.dimensions.floatingElevation")
        assertContains(floating, "color = MaterialTheme.colorScheme.surface")
    }

    @Test
    fun statusBannerKeepsPoliteLiveRegionAndDecorativeIcon() {
        val banner = component("PimStatusBanner.kt").readText()
        assertContains(banner, "enum class PimStatusTone { Info, Success, Warning, Error }")
        assertContains(banner, "semantics(mergeDescendants = true)")
        assertContains(banner, "liveRegion = LiveRegionMode.Polite")
        assertContains(banner, "Icon(icon, contentDescription = null")
        listOf("PimStatusTone.Info", "PimStatusTone.Success", "PimStatusTone.Warning", "PimStatusTone.Error")
            .forEach { tone -> assertContains(banner, tone) }
    }

    @Test
    fun recordingPillAndEntryKeepPhaseAwareSemanticsAndDisabledWiring() {
        val pill = component("PimRecordingPill.kt").readText()
        listOf(
            "\"recording-pause-resume\"",
            "\"recording-collapse\"",
            "\"recording-pill-collapsed\"",
            "\"note-start-recording\"",
            "\"note-continue-interrupted-recording\"",
            "\"暂停录音\"",
            "\"继续录音\"",
            "\"收起录音控件\"",
            "\"继续本次录音\"",
            "\"开始新录音\"",
            "\"实际音频输入波形\"",
            "\"录音已暂停\"",
            "Role.Button",
            "展开录音控件：",
        ).forEach { needle -> assertContains(pill, needle) }

        assertEquals(3, pill.split("enabled = canRecord").size - 1)
        assertEquals(1, pill.split("enabled = canStartNew").size - 1)
    }

    @Test
    fun legacyClaimDialogKeepsConfirmReachabilityWiring() {
        val dialog = component("LegacyOutboxClaimDialog.kt").readText()
        assertContains(dialog, "AlertDialog")
        assertContains(dialog, "\"legacy-outbox-claim-dialog\"")
        assertContains(dialog, "\"legacy-outbox-claim-confirm\"")
        assertContains(dialog, "确认发送历史手机使用记录")
        assertContains(dialog, "确认发送给此身份")
    }

    @Test
    fun confirmedVisualDependenciesAreVersionAlignedAndUsed() {
        val build = repoFile("src/client-android/app/build.gradle.kts").readText()
        val calendarBuild = repoFile("src/client-android/features/calendar/build.gradle.kts").readText()
        assertContains(build, "androidx.compose:compose-bom:2024.09.03")
        assertContains(calendarBuild, "androidx.compose:compose-bom:2024.09.03")
        assertContains(build, "kotlinCompilerExtensionVersion = \"1.5.15\"")
        assertContains(calendarBuild, "kotlinCompilerExtensionVersion = \"1.5.15\"")
        assertContains(build, "androidx.compose.animation:animation")
        assertContains(build, "androidx.compose.material3.adaptive:adaptive")
        assertContains(build, "androidx.compose.material3.adaptive:adaptive-layout")
        assertContains(build, "io.coil-kt:coil-compose:2.6.0")
        val lowered = build.lowercase()
        assertFalse("O06 has no confirmed Lottie state UI yet", lowered.contains("lottie"))

        val workspace = mainFile("java/com/pim/app/notes/NativeNotesScreen.kt").readText()
        assertContains(workspace, "AnimatedVisibility")
        assertContains(workspace, "rememberPimMotionSettings()")
        assertContains(workspace, "motion.enabled")

        val adaptive = mainFile("java/com/pim/app/notes/NoteWorkspaceAdaptive.kt").readText()
        assertContains(adaptive, "currentWindowAdaptiveInfo()")
        assertContains(adaptive, "calculatePaneScaffoldDirective(windowInfo)")
        assertContains(adaptive, "windowPosture.isTabletop")
        assertContains(adaptive, "directive.excludedBounds")
        assertContains(workspace, "Modifier.width(hingePlacement.left).fillMaxHeight()")
        assertContains(workspace, "Spacer(Modifier.width(hingeGap))")

        val bodyPhoto = mainFile("java/com/pim/app/notes/NoteDocumentBlocks.kt").readText()
        assertContains(bodyPhoto, "AsyncImage(")
        assertContains(bodyPhoto, "onState = { state ->")
        assertContains(bodyPhoto, "imageFailed = true")
        assertContains(bodyPhoto, "resolveRemoteUrl")
        assertContains(bodyPhoto, "collectAsState()")
        assertContains(bodyPhoto, "sessionGeneration, serverBinding)")
        assertContains(bodyPhoto, "val currentMotion by rememberUpdatedState(motion)")
        assertContains(
            bodyPhoto,
            "key(localFile?.path, remoteFileId, identity, sessionGeneration, serverBinding)",
        )
        assertContains(bodyPhoto, "catch (cancelled: CancellationException)")
        assertContains(bodyPhoto, "retryGeneration++")
        assertContains(bodyPhoto, "Text(\"重试\")")
        val photoLoader = repoFile("src/client-android/app/src/main/java/com/pim/app/files/PimBodyPhotoLoader.kt").readText()
        assertContains(photoLoader, "interface PimBodyPhotoSource")
        assertContains(photoLoader, "memoryCacheKey(identity.cacheKey())")
        assertContains(photoLoader, "diskCacheKey(identity.cacheKey())")
        assertContains(photoLoader, "NOTE_BODY_DISPLAY_PURPOSE")
        assertContains(photoLoader, "session.ownerId ?: session.sessionIdentity ?: UNBOUND_ACCOUNT")
        val activity = mainFile("java/com/pim/app/notes/NativeNotesActivity.kt").readText()
        assertContains(activity, "bodyPhotoLoader = bodyPhotoLoader")
    }

    private fun assertContains(text: String, needle: String) {
        assertTrue("missing contract wiring: $needle", text.contains(needle))
    }

    private fun component(name: String): File =
        mainFile("java/com/pim/app/ui/components/$name")

    private fun theme(name: String): File =
        mainFile("java/com/pim/app/ui/theme/$name")

    private fun mainFile(path: String): File = repoFile("src/client-android/app/src/main/$path")

    private fun repoFile(path: String): File {
        var current: File? = File("").canonicalFile
        while (current != null) {
            val candidate = current.resolve(path)
            if (candidate.isFile) return candidate
            current = current.parentFile
        }
        error("Missing $path")
    }
}
