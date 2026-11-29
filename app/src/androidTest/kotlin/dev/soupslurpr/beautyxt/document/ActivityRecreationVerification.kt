/* Verifies document ownership, input and transient state across Android lifecycles. */
package dev.soupslurpr.beautyxt.document

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.util.Log
import android.view.KeyEvent
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import androidx.activity.compose.setContent
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.LifecycleOwner
import dev.soupslurpr.beautyxt.HomeActivity
import dev.soupslurpr.beautyxt.LegacyCleanup
import dev.soupslurpr.beautyxt.R
import dev.soupslurpr.beautyxt.createSharedDocumentSessionIntent
import dev.soupslurpr.beautyxt.document.DocumentFormat
import dev.soupslurpr.beautyxt.markdown.client.IsolatedMarkdownRenderer
import dev.soupslurpr.beautyxt.markdown.client.MarkdownRenderException
import dev.soupslurpr.beautyxt.markdown.client.MarkdownRenderFailure
import dev.soupslurpr.beautyxt.markdown.client.MarkdownRenderer
import dev.soupslurpr.beautyxt.transfer.client.IsolatedTransferProcessor
import dev.soupslurpr.beautyxt.ui.LegacyCleanupGate
import dev.soupslurpr.beautyxt.ui.designsystem.BeauTyXTTheme
import dev.soupslurpr.beautyxt.ui.editor.DocumentEditor
import dev.soupslurpr.beautyxt.ui.editor.EditorDocumentSource
import dev.soupslurpr.beautyxt.ui.editor.EditorDocumentState
import dev.soupslurpr.beautyxt.ui.editor.EditorDocumentStatus
import dev.soupslurpr.beautyxt.ui.editor.EditorPresentation
import dev.soupslurpr.beautyxt.ui.editor.EditorSession
import dev.soupslurpr.beautyxt.ui.editor.NfcTagLabelDialog
import dev.soupslurpr.beautyxt.ui.editor.NfcWriteStatus
import dev.soupslurpr.beautyxt.ui.editor.QrImageSaveStatus
import dev.soupslurpr.beautyxt.ui.editor.QrShareDialog
import dev.soupslurpr.beautyxt.ui.editor.QrShareStatus
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking

private const val TEST_ACTIVITY_TIMEOUT_MILLIS = 15_000L
private const val TEST_ACCESSIBILITY_QUIET_MILLIS = 100L
private const val TEST_ACCESSIBILITY_POLL_MILLIS = 20L
private const val TEST_ACCESSIBILITY_SCROLL_MILLIS = 350L
private const val TEST_RECOVERY_LAYOUT_SETTLE_MILLIS = 500L
private const val TEST_MINIMUM_TOUCH_TARGET_DP = 48
private const val TEST_NEW_DOCUMENT_LABEL = "New document"
private const val TEST_OPEN_DOCUMENT_LABEL = "Open file"
private const val TEST_SCAN_QR_LABEL = "Scan QR code"
private const val TEST_SCANNER_TITLE = "Scan BeauTyXT code"
private const val TEST_CAMERA_PERMISSION_LABEL = "Allow camera"
private const val TEST_EDIT_FIELD_CLASS_NAME = "android.widget.EditText"
private const val TEST_SELECTION_START = 9
private const val TEST_SELECTION_END = 23
private const val TEST_RETAINED_DRAFT =
    "rotation-draft-0123456789abcdef-9876543210-fedcba"
private const val TEST_RAPID_BACK_DRAFT = "rapid-back-draft"
private const val TEST_RAPID_BACK_REPETITIONS = 16
private const val TEST_BACK_CONTENT_DESCRIPTION = "Back"
private const val TEST_UNSAVED_CHANGES_TITLE = "Unsaved changes"
private const val TEST_RECEIVED_CLOSE_TITLE = "Close without saving?"
private const val TEST_KEEP_EDITING_LABEL = "Keep editing"
private const val TEST_BACKGROUND_AUTOSAVE_NAME = "beautyxt-background-autosave.txt"
private const val TEST_BACKGROUND_AUTOSAVE_INITIAL_TEXT = "before"
private const val TEST_BACKGROUND_AUTOSAVE_EDITED_TEXT = "after background checkpoint"
private const val TEST_STAGING_PACKAGE_NAME = "dev.soupslurpr.beautyxt.staging"
private const val TEST_TOOLBAR_DRAFT = "# Toolbar check\n\nKeep the original source."
private const val TEST_HISTORY_WORD = "Composing"
private const val TEST_SHARED_UNICODE_TEXT = "😀"
private const val TEST_READING_ENTRY = "# Reading entry\n\nRead without a source detour."
private const val TEST_EDIT_RECOVERY_ORIGINAL = "Before recovery"

// End the fixture outside a word so the installed IME cannot resume composition.
private const val TEST_EDIT_RECOVERY_REPLACEMENT = "After recovery\n"

private const val TEST_NFC_LABEL = "A01"
private const val TEST_STAGING_MAIN_ACTIVITY_NAME = "dev.soupslurpr.beautyxt.MainActivity"
private const val TEST_STAGING_HOME_ACTIVITY_NAME = "dev.soupslurpr.beautyxt.HomeActivity"
private const val TEST_STAGING_BACKGROUND_AUTOSAVE_NAME =
    "beautyxt-staging-background-autosave.txt"
private const val TEST_STAGING_LARGE_BACKGROUND_AUTOSAVE_NAME =
    "beautyxt-staging-large-background-autosave.txt"
private const val TEST_STAGING_LARGE_TEXT_REPETITIONS = 4_096
private val TEST_STAGING_LARGE_BACKGROUND_AUTOSAVE_TEXT =
    "0123456789abcdef".repeat(TEST_STAGING_LARGE_TEXT_REPETITIONS)
private const val TEST_RECREATION_SOURCE_NAME = "beautyxt-recreation-source.txt"
private const val TEST_RECREATION_SOURCE_TEXT = "source identity remains in memory"
private const val TEST_MEDIA_PENDING = 1
private const val TEST_MEDIA_PUBLISHED = 0

/** Verifies responsive startup, hidden document actions, and an explicit cleanup retry. */
internal fun Instrumentation.verifyLegacyCleanupPresentation(capturePreviews: Boolean = false) {
    val release = CountDownLatch(1)
    val attempts = AtomicInteger()
    val closeRequested = AtomicBoolean()
    val cleanup = LegacyCleanup {
        if (attempts.incrementAndGet() == 1) {
            check(release.await(TEST_ACTIVITY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                "startup presentation test was not released"
            }
            throw IOException("synthetic cleanup failure")
        }
    }
    cleanup.start()
    val activity = startActivitySync(
        Intent(targetContext, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    ) as HomeActivity
    try {
        runOnMainSync {
            activity.setContent {
                BeauTyXTTheme {
                    LegacyCleanupGate(cleanup, onClose = { closeRequested.set(true) }) {
                        Text("Document access is ready")
                    }
                }
            }
        }
        waitForAccessibilityNode("pending legacy cleanup") { node ->
            node.text?.toString() == "Preparing BeauTyXT"
        }
        check(
            uiAutomation.rootInActiveWindow?.findNode { node ->
                node.text?.toString() == "Document access is ready"
            } == null
        ) { "document UI appeared while legacy cleanup was pending" }
        requireActionableText("Close").performRequiredClick()
        check(closeRequested.get()) { "startup cleanup blocked the Close action" }
        if (capturePreviews) {
            captureStartupPreview("pending")
        }
        release.countDown()
        waitForAccessibilityNode("failed legacy cleanup") { node ->
            node.text?.toString() == "Couldn't prepare BeauTyXT"
        }
        check(
            uiAutomation.rootInActiveWindow?.findNode { node ->
                node.text?.toString() == "Document access is ready"
            } == null
        ) { "document UI appeared after legacy cleanup failed" }
        if (capturePreviews) {
            captureStartupPreview("failed")
        }
        requireActionableText("Retry").performRequiredClick()
        waitForAccessibilityNode("successful cleanup retry") { node ->
            node.text?.toString() == "Document access is ready"
        }
        check(attempts.get() == 2) { "cleanup retry did not run exactly once" }
    } finally {
        release.countDown()
        runOnMainSync(activity::finish)
        waitForAccessibilityIdle()
    }
}

/** Captures synthetic startup UI for local inspection during the opt-in visual phase. */
private fun Instrumentation.captureStartupPreview(state: String) {
    val bitmap = checkNotNull(uiAutomation.takeScreenshot()) { "startup screenshot unavailable" }
    try {
        File(targetContext.cacheDir, "startup-$state.webp").outputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, output)) {
                "startup screenshot could not be encoded"
            }
        }
    } finally {
        bitmap.recycle()
    }
}

/** Verifies in-app license navigation, scroll insets, and Home's retained back stack. */
internal fun Instrumentation.verifyNoticeScrollInsets() {
    val activity = startActivitySync(
        Intent(targetContext, HomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    )
    try {
        requireActionableText("About").performRequiredClick()
        requireActionableText("Open-source licenses").performRequiredClick()
        waitForAccessibilityNode("loaded license text") { node ->
            node.text?.startsWith("BeauTyXT third-party notices") == true
        }
        waitForAccessibilityIdle()
        repeat(2) {
            uiAutomation.clearCache()
            val body = waitForAccessibilityNode("ready license scroll viewport") { node ->
                node.isVisibleToUser && node.isScrollable && node.actionList.any { action ->
                    action.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
            }
            val back = waitForAccessibilityNode("license navigation") { node ->
                node.contentDescription?.toString() == "Back"
            }
            val bodyBounds = Rect().also(body::getBoundsInScreen)
            val backBounds = Rect().also(back::getBoundsInScreen)
            check(bodyBounds.top >= backBounds.bottom) {
                "license scroll viewport overlaps its navigation controls"
            }
            check(body.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                "license text did not expose an accessible scroll action"
            }
            waitForAccessibilityIdle()
        }
        requireActionableContentDescription("Back").performRequiredClick()
        waitForAccessibilityIdle()
        waitForAccessibilityNode("About after licenses") { node ->
            node.text?.toString() == "About BeauTyXT"
        }
        check(!activity.isFinishing && activity.hasWindowFocus()) {
            "informational navigation left HomeActivity"
        }
        requireActionableContentDescription("Back").performRequiredClick()
        requireActionableText(TEST_NEW_DOCUMENT_LABEL)
        check(!activity.isFinishing) { "returning Home finished its activity" }
    } finally {
        runOnMainSync(activity::finish)
        waitForAccessibilityIdle()
    }
}

/** Verifies shared Unicode counts and rejects new unsupported offers without closing text. */
internal fun Instrumentation.verifyIncomingReviewInteractions() {
    val activity = startActivitySync(
        createSharedDocumentSessionIntent(
            targetContext,
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, TEST_SHARED_UNICODE_TEXT)
            }
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    try {
        waitForAccessibilityNode("shared Unicode count") { node ->
            node.text?.toString() == "1 Unicode character"
        }
        requireActionableText("Open").performRequiredClick()
        waitForEditorText(TEST_SHARED_UNICODE_TEXT)
        runOnMainSync {
            callActivityOnNewIntent(
                activity,
                Intent(Intent.ACTION_SEND).apply { type = "image/png" }
            )
        }
        waitForAccessibilityNode("unsupported incoming offer") { node ->
            node.text?.toString() == "Can't open this content"
        }
        check(
            uiAutomation.rootInActiveWindow?.findNode { node ->
                node.text?.toString() == "Close current"
            } == null
        ) { "unsupported incoming content offered to close the current document" }
        requireActionableText("Dismiss").performRequiredClick()
        waitForEditorText(TEST_SHARED_UNICODE_TEXT)
        requireActiveActivity(activity, "unsupported incoming content closed the current document")

        val replacementText = "Incoming content survives the unsaved-document handoff.\r\n" +
            "CRLF and bare CR share the canonical LF editor form.\rA third line."
        val openedText = replacementText.replace("\r\n", "\n").replace('\r', '\n')
        runOnMainSync {
            callActivityOnNewIntent(
                activity,
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, replacementText)
                }
            )
        }
        requireActionableText("Close current").performRequiredClick()
        waitForAccessibilityNode("unsaved document before incoming content") { node ->
            node.text?.toString() == TEST_RECEIVED_CLOSE_TITLE
        }
        requireActionableText("Keep reading").performRequiredClick()
        requireActiveActivity(activity, "cancelling discard closed the incoming session")
        requireActionableText("Close current").performRequiredClick()
        requireActionableText("Close without saving").performRequiredClick()
        waitForAccessibilityNode("incoming review after discarding the previous document") { node ->
            node.text?.toString() == "Review shared text"
        }
        waitForAccessibilityNode("canonical Android shared text before confirmation") { node ->
            node.text?.toString() == openedText
        }
        requireActionableText("Open").performRequiredClick()
        waitForEditorText(openedText)
        requireActiveActivity(activity, "discarding the old document lost incoming content")

        val editedText = "$openedText Now edited."
        check(
            waitForEditField().performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        editedText
                    )
                }
            )
        ) { "could not edit the received document" }
        waitForEditorText(editedText)
        requireActionableContentDescription(TEST_BACK_CONTENT_DESCRIPTION).performRequiredClick()
        waitForAccessibilityNode("edited received-content confirmation") { node ->
            node.text?.toString() == TEST_UNSAVED_CHANGES_TITLE
        }
        requireActionableText(TEST_KEEP_EDITING_LABEL).performRequiredClick()
        waitForEditorText(editedText)
        requireActiveActivity(activity, "keeping edits closed the received document")
    } finally {
        runOnMainSync(activity::finishAndRemoveTask)
        waitForAccessibilityIdle()
    }
}

/** Verifies history actions remain usable through the Android composing-text protocol. */
internal fun Instrumentation.verifyComposingHistoryInteractions() {
    var currentActivity: Activity? = null
    var imeVisibilityProbe: ImeVisibilityProbe? = null
    try {
        currentActivity = startActivitySync(
            Intent(targetContext, HomeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
        )
        waitForAccessibilityIdle()
        requireActionableText(TEST_NEW_DOCUMENT_LABEL).performRequiredClick()
        val activity = checkNotNull(currentActivity)
        currentActivity = activity
        waitForImeVisibility(activity, visible = true)

        editThroughInputConnection(activity) { connection ->
            connection.setComposingText(TEST_HISTORY_WORD, 1)
        }
        waitForEditorText(TEST_HISTORY_WORD)
        runOnMainSync {
            imeVisibilityProbe = ImeVisibilityProbe(activity.window.decorView)
        }
        requireActionableContentDescription("Undo").performRequiredClick()
        waitForEditorText("")
        requireActionableContentDescription("Redo").performRequiredClick()
        waitForEditorText(TEST_HISTORY_WORD)
        waitForImeVisibility(activity, visible = true)

        // An installed IME can asynchronously resume composition on the restored word at the caret;
        // finish any IME-resumed span before sending raw InputConnection edits that expect append.
        editThroughInputConnection(activity) { connection ->
            connection.finishComposingText()
            connection.commitText(" ", 1)
        }
        waitForEditorText("$TEST_HISTORY_WORD ")
        requireActionableContentDescription("Undo").performRequiredClick()
        waitForEditorText(TEST_HISTORY_WORD)
        requireActionableContentDescription("Redo")
        editThroughInputConnection(activity) { connection ->
            connection.setComposingRegion(0, TEST_HISTORY_WORD.length)
        }
        requireActionableContentDescription("Redo").performRequiredClick()
        waitForEditorText("$TEST_HISTORY_WORD ")
        waitForImeVisibility(activity, visible = true)

        requireActionableContentDescription("Undo").performRequiredClick()
        waitForEditorText(TEST_HISTORY_WORD)
        var branchConnection: InputConnection? = null
        editThroughInputConnection(activity) { connection ->
            branchConnection = connection
            traceComposingHistoryInput("before branch", connection)
            connection.finishComposingText()
            connection.setComposingText(" branch", 1).also { accepted ->
                Log.i("BeauTyXTInputVerification", "setComposingText branch accepted=$accepted")
                traceComposingHistoryInput("after branch command", connection)
            }
        }
        try {
            waitForEditorText("$TEST_HISTORY_WORD branch")
        } finally {
            runOnMainSync {
                branchConnection?.let { traceComposingHistoryInput("after branch observation", it) }
            }
        }
        // Await the toolbar's semantics update as well as the editor's text update.
        waitForAccessibilityNode("disabled redo after new typing") { node ->
            node.contentDescription?.toString() == "Redo" &&
                node.enabledClickableAncestor() == null
        }
        requireActionableContentDescription("Undo").performRequiredClick()
        waitForEditorText(TEST_HISTORY_WORD)
        requireActionableContentDescription("Redo").performRequiredClick()
        waitForEditorText("$TEST_HISTORY_WORD branch")
        waitForImeVisibility(activity, visible = true)
        injectHistoryShortcut(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
        waitForEditorText(TEST_HISTORY_WORD)
        injectHistoryShortcut(
            KeyEvent.KEYCODE_Z,
            KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON
        )
        waitForEditorText("$TEST_HISTORY_WORD branch")
        injectHistoryShortcut(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
        waitForEditorText(TEST_HISTORY_WORD)
        injectHistoryShortcut(KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON)
        waitForEditorText("$TEST_HISTORY_WORD branch")
        waitForImeVisibility(activity, visible = true)
        runOnMainSync { imeVisibilityProbe?.close() }
        checkNotNull(imeVisibilityProbe).requireStableVisibility()

        injectBackKey()
        waitForImeVisibility(activity, visible = false)
        runOnMainSync {
            imeVisibilityProbe =
                ImeVisibilityProbe(
                    root = activity.window.decorView,
                    expectedVisible = false
                )
        }
        requireActionableContentDescription("Undo").performRequiredClick()
        waitForEditorText(TEST_HISTORY_WORD)
        requireActionableContentDescription("Redo").performRequiredClick()
        waitForEditorText("$TEST_HISTORY_WORD branch")
        waitForAccessibilityIdle()
        runOnMainSync { imeVisibilityProbe.close() }
        checkNotNull(imeVisibilityProbe).requireStableVisibility()
    } finally {
        runOnMainSync { imeVisibilityProbe?.close() }
        currentActivity?.let { activity ->
            runOnMainSync(activity::finishAndRemoveTask)
            waitForAccessibilityIdle()
        }
    }
}

/** Records only this synthetic fixture's bounded input state at its unresolved history boundary. */
private fun traceComposingHistoryInput(label: String, connection: InputConnection) {
    try {
        val extracted = connection.getExtractedText(ExtractedTextRequest().apply {
            hintMaxChars = 256
            hintMaxLines = 4
            flags = InputConnection.GET_TEXT_WITH_STYLES
        }, 0)
        val text = extracted?.text
        val composition = (text as? Spanned)?.let {
            SpannableString(it.subSequence(0, minOf(it.length, 256)))
        }?.let {
            "${BaseInputConnection.getComposingSpanStart(it)}..${BaseInputConnection.getComposingSpanEnd(it)}"
        } ?: "not exposed by InputConnection"
        val boundedText = text?.take(256)?.toString()?.replace("\n", "\\n")?.replace("\r", "\\r")
        Log.i("BeauTyXTInputVerification", "$label text=$boundedText " +
            "selection=${extracted?.selectionStart}..${extracted?.selectionEnd} " +
            "composition=$composition startOffset=${extracted?.startOffset} " +
            "selected=${connection.getSelectedText(0)?.take(256)}")
    } catch (failure: Exception) {
        Log.i("BeauTyXTInputVerification", "$label diagnostic unavailable: ${failure.javaClass.simpleName}")
    }
}

/** Verifies initial reading closes safely while an explicitly opened preview returns to source. */
internal fun Instrumentation.verifyInitialReadingBack() {
    val activity = startActivitySync(
        createSharedDocumentSessionIntent(
            targetContext,
            Intent(Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(Intent.EXTRA_TEXT, TEST_READING_ENTRY)
            }
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    try {
        requireActionableText("Open").performRequiredClick()
        waitForAccessibilityNode("initial reading heading") { node ->
            node.text?.toString() == "Reading entry" && !node.isEditable
        }
        waitForImeVisibility(activity, visible = false)
        injectBackKey()
        waitForAccessibilityNode("unsaved reading confirmation") { node ->
            node.text?.toString() == TEST_RECEIVED_CLOSE_TITLE
        }
        requireActionableText("Keep reading").performRequiredClick()
        waitForAccessibilityNode("retained initial reading") { node ->
            node.text?.toString() == "Reading entry" && !node.isEditable
        }
        waitForImeVisibility(activity, visible = false)

        requireActionableContentDescription("Show source text").performRequiredClick()
        waitForEditorText(TEST_READING_ENTRY)
        requireActionableContentDescription("Preview Markdown").performRequiredClick()
        waitForAccessibilityNode("explicitly opened preview") { node ->
            node.text?.toString() == "Reading entry" && !node.isEditable
        }
        waitForImeVisibility(activity, visible = false)
        injectBackKey()
        waitForEditorText(TEST_READING_ENTRY)
        check(!activity.isFinishing) { "nested preview Back closed the document" }
    } finally {
        runOnMainSync(activity::finishAndRemoveTask)
        waitForAccessibilityIdle()
    }
}

/** Verifies whole-document drafts expose retry and unverified-result recovery. */
internal fun Instrumentation.verifyShortDocumentEditRecovery(capturePreviews: Boolean = false) {
    for (unverifiedResult in listOf(false, true)) {
        val nativeDocument = RustDocument.createEmpty()
        val initialMetrics = nativeDocument.replace(
            0L,
            Utf16Range(0L, 0L),
            TEST_EDIT_RECOVERY_ORIGINAL
        )
        val failNextEdit = AtomicBoolean(true)
        val document = object : EditorDocument by nativeDocument {
            override fun replace(
                expectedRevision: Long,
                range: Utf16Range,
                replacement: String
            ): DocumentMetrics {
                val fail = failNextEdit.getAndSet(false)
                if (fail && !unverifiedResult) throw IOException("synthetic edit failure")
                val metrics = nativeDocument.replace(expectedRevision, range, replacement)
                return if (fail) {
                    metrics.copy(byteLength = metrics.byteLength + 1L)
                } else {
                    metrics
                }
            }
        }
        val session = EditorSession(
            "Recovery.txt",
            EditorDocumentState(document, initialRevision = initialMetrics.revision)
        )
        val activity = startActivitySync(
            Intent(targetContext, HomeActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            )
        ) as HomeActivity
        try {
            runOnMainSync {
                activity.setContent {
                    BeauTyXTTheme {
                        DocumentEditor(session, activity::finish, closesDocumentTask = false)
                    }
                }
            }
            waitForEditorText(TEST_EDIT_RECOVERY_ORIGINAL)
            requireActiveActivity(activity, "edit recovery fixture was recreated during startup")
            waitForEditField().performRequiredClick()
            waitForImeVisibility(activity, visible = true)
            editThroughInputConnection(activity) { connection ->
                connection.setSelection(0, TEST_EDIT_RECOVERY_ORIGINAL.length) &&
                    connection.commitText(TEST_EDIT_RECOVERY_REPLACEMENT, 1)
            }
            waitForAccessibilityNode("retained edit failure") { node ->
                node.text?.toString() == if (unverifiedResult) {
                    "The edit was applied, but its result could not be verified. Reload it."
                } else {
                    "Could not apply this edit"
                }
            }
            check(
                session.activeDraft?.textFieldState?.text.toString() ==
                    TEST_EDIT_RECOVERY_REPLACEMENT
            ) { "edit failure discarded the visible draft" }
            val recoveryAction = requireRecoveryActionAboveIme(
                activity,
                if (unverifiedResult) "Reload document" else "Retry changes"
            )
            if (capturePreviews) captureStartupPreview("edit-recovery-$unverifiedResult")
            recoveryAction.performRequiredClick()
            // Reload returns to source blocks, whose labels omit line endings.
            val expectedVisibleText = if (unverifiedResult) {
                TEST_EDIT_RECOVERY_REPLACEMENT.removeSuffix("\n")
            } else {
                TEST_EDIT_RECOVERY_REPLACEMENT
            }
            waitForAccessibilityNode("recovered document text") { node ->
                node.text?.toString() == expectedVisibleText &&
                    (!unverifiedResult || !node.isEditable) &&
                    session.state.status == EditorDocumentStatus.Ready &&
                    session.state.editorMessage == null
            }
            val revision = checkNotNull(session.state.metrics).revision
            val committed = nativeDocument.editWindow(
                revision,
                Utf16Range(0L, 0L),
                EditWindowLimits(TEST_EDIT_RECOVERY_REPLACEMENT.length)
            )
            check(committed.text == TEST_EDIT_RECOVERY_REPLACEMENT) {
                "edit recovery did not retain the committed native text"
            }
        } catch (failure: Throwable) {
            runCatching {
                recordActivityFixtureFailure("edit-recovery-$unverifiedResult", activity, session)
            }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        } finally {
            runOnMainSync {
                activity.finish()
                session.close()
            }
            waitForAccessibilityIdle()
        }
    }
}

/** Waits for recovery controls to settle entirely above the software keyboard. */
private fun Instrumentation.requireRecoveryActionAboveIme(
    activity: Activity,
    text: String
): AccessibilityNodeInfo {
    val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
    val bounds = Rect()
    val previousBounds = Rect()
    var previousContentBottom = 0
    var settledSince = SystemClock.uptimeMillis()
    var minimumTouchHeight = 0
    runOnMainSync {
        minimumTouchHeight =
            (TEST_MINIMUM_TOUCH_TARGET_DP * activity.resources.displayMetrics.density).toInt()
    }
    while (SystemClock.uptimeMillis() < deadline) {
        val action = uiAutomation.rootInActiveWindow
            ?.findNode { node -> node.text?.toString() == text }
            ?.enabledClickableAncestor()
        val now = SystemClock.uptimeMillis()
        if (action != null) {
            action.getBoundsInScreen(bounds)
            var contentBottom = 0
            runOnMainSync {
                val decor = activity.window.decorView
                val bottomInsets = decor.rootWindowInsets.getInsets(
                    WindowInsets.Type.ime() or WindowInsets.Type.navigationBars()
                )
                contentBottom = decor.height - bottomInsets.bottom
            }
            val fullyVisible = bounds.bottom <= contentBottom &&
                bounds.height() >= minimumTouchHeight && !bounds.isEmpty
            if (
                !fullyVisible || bounds != previousBounds ||
                contentBottom != previousContentBottom
            ) {
                settledSince = now
                previousBounds.set(bounds)
                previousContentBottom = contentBottom
            } else if (now - settledSince >= TEST_RECOVERY_LAYOUT_SETTLE_MILLIS) {
                return action
            }
        } else {
            settledSince = now
        }
        SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
    }
    error(
        "recovery action '$text' is obscured by the keyboard; " +
            "bounds=$bounds, content bottom=$previousContentBottom"
    )
}

/** Verifies empty and failed preview recovery preserves read-only source presentation. */
internal fun Instrumentation.verifyMarkdownRecoveryPresentation(capturePreviews: Boolean = false) {
    for (viewOnly in listOf(true, false)) {
        val failNextRender = AtomicBoolean(true)
        val renderer = IsolatedMarkdownRenderer(targetContext)
        val session = EditorSession(
            title = "Empty document.md",
            state = EditorDocumentState(RustDocument.createEmpty()),
            documentSource = if (viewOnly) PreviewRecoveryReadOnlySource() else null,
            initialPresentation = EditorPresentation.MarkdownPreview,
            markdownRenderer = MarkdownRenderer { snapshot, expectedBytes ->
                if (failNextRender.getAndSet(false)) {
                    throw MarkdownRenderException(MarkdownRenderFailure.ServiceUnavailable)
                }
                renderer.render(snapshot, expectedBytes)
            }
        )
        val activity = startActivitySync(
            Intent(targetContext, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as HomeActivity
        try {
            runOnMainSync {
                activity.setContent {
                    BeauTyXTTheme {
                        DocumentEditor(
                            session,
                            onClose = activity::finish,
                            closesDocumentTask = false
                        )
                    }
                }
            }
            waitForAccessibilityNode("failed preview") { node ->
                node.text?.toString() == "Preview unavailable"
            }
            revealScrollableAction(if (viewOnly) "View source" else "Edit")
            if (capturePreviews) captureStartupPreview("preview-failed-$viewOnly")
            revealScrollableAction("Retry").performRequiredClick()
            waitForAccessibilityNode("empty preview") { node ->
                node.text?.toString() == "Nothing to preview"
            }
            revealScrollableAction(if (viewOnly) "View source" else "Edit document")
            if (capturePreviews) captureStartupPreview("preview-empty-$viewOnly")
            revealScrollableAction(if (viewOnly) "View source" else "Edit document")
                .performRequiredClick()
            waitForAccessibilityNode("source presentation") { node ->
                node.contentDescription?.toString() == "Preview Markdown"
            }
            if (!viewOnly) waitForEditField()
            runOnMainSync {
                check(session.presentation == EditorPresentation.Text) {
                    "preview recovery did not open source presentation"
                }
                check(session.isViewOnly == viewOnly) {
                    "preview recovery changed source editability"
                }
                check((session.activeDraft == null) == viewOnly) {
                    "preview recovery opened the wrong source mode"
                }
            }
        } finally {
            runOnMainSync {
                activity.finish()
                session.close()
            }
            waitForAccessibilityIdle()
        }
    }
}

/** Scrolls constrained content until its requested action is fully exposed. */
internal fun Instrumentation.revealScrollableAction(text: String): AccessibilityNodeInfo =
    revealScrollableNode("action '$text'") { root ->
        root.findNode { node -> node.text?.toString() == text }?.enabledClickableAncestor()
    }

/** Finds a visible field or a fully exposed action within its own scroll ancestors. */
internal fun Instrumentation.revealScrollableNode(
    description: String,
    allowPartialVisibility: Boolean = false,
    find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?
): AccessibilityNodeInfo {
    val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
    var matchedTarget = false
    var lastObservation = "no hierarchy observed"
    var lastMatchedObservation: String? = null
    var lastLoggedObservation: String? = null
    var previousShowRequest: String? = null
    var initialSearchAction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
    while (SystemClock.uptimeMillis() < deadline) {
        // Real scrolling can finish before cached accessibility bounds catch up.
        // Read the current hierarchy instead of repeatedly scrolling past the target.
        uiAutomation.clearCache()
        val observedRoot = uiAutomation.rootInActiveWindow
        val root = observedRoot?.takeIf {
            it.packageName?.toString() == targetContext.packageName
        }
        val action = root?.let(find)
        if (action != null) {
            matchedTarget = true
            val bounds = Rect().also(action::getBoundsInScreen)
            val owners = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
            var parent = action.parent
            while (parent != null && parent.windowId == action.windowId) {
                if (parent.isScrollable && parent.isVisibleToUser) {
                    owners += parent to Rect().also(parent::getBoundsInScreen)
                }
                parent = parent.parent
            }
            val windowBounds = Rect().also(root::getBoundsInScreen)
            val viewports = owners.map { it.second } + windowBounds
            fun exposed(viewport: Rect) = !viewport.isEmpty &&
                if (allowPartialVisibility) Rect.intersects(viewport, bounds)
                else viewport.contains(bounds)
            if (action.isVisibleToUser && !bounds.isEmpty && viewports.all(::exposed)) {
                return action
            }
            // A raw downward drag can dismiss a modal sheet at its scroll limit.
            // Ask the target or its actual clipping owner to scroll instead.
            val geometry = "package=${root.packageName}; window=${action.windowId}; action=$bounds; " +
                "visible=${action.isVisibleToUser}; windowBounds=$windowBounds; " +
                "owners=${owners.map { (node, viewport) ->
                    "${node.className}/${node.viewIdResourceName}:$viewport:" +
                        node.actionList.map { it.id }
                }}"
            val showAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id
            val showOffered = action.actionList.any { it.id == showAction }
            val owner = owners.firstOrNull { !exposed(it.second) }
            val scrollAction = owner?.let { (_, viewport) ->
                if (bounds.bottom > viewport.bottom) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            val movement = when {
                // Compose handles this public request even when it does not
                // advertise it. A page-sized scroll can overshoot a short action.
                previousShowRequest != geometry -> {
                    previousShowRequest = geometry
                    "showAdvertised=$showOffered; show=${action.performAction(showAction)}"
                }
                owner != null && owner.first.actionList.any { it.id == scrollAction } -> {
                    val inputViewport = Rect(owner.second)
                    for (viewport in viewports) {
                        if (!inputViewport.intersect(viewport)) {
                            inputViewport.setEmpty()
                            break
                        }
                    }
                    if (inputViewport.isEmpty) "no exposed owner input viewport"
                    else "ownerWheel=$scrollAction:" + wheelScrollableViewport(
                        inputViewport, owner.second, bounds, action.windowId
                    )
                }
                else -> "no owner scroll offered"
            }
            lastObservation = "$geometry; $movement"
            lastMatchedObservation = lastObservation
        } else {
            lastObservation = "package=${observedRoot?.packageName}; " +
                "window=${observedRoot?.windowId}; action=absent; matchedBefore=$matchedTarget"
            // Before lazy content exposes the target, use only an offered scroll
            // action in the fixture's package. A gesture in a transient sheet can
            // hit system navigation or dismiss the sheet before its content exists.
            // After target loss, never redirect scrolling into another surface.
            val scroll = if (matchedTarget) null else root?.findNode { node ->
                node.isScrollable && node.isVisibleToUser && node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
                        it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
            }
            scroll?.let { node ->
                val viewport = Rect().also(node::getBoundsInScreen)
                if (!viewport.isEmpty) {
                    if (node.actionList.none { it.id == initialSearchAction }) {
                        initialSearchAction = if (
                            initialSearchAction == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        ) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                        else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    }
                    lastObservation += "; initialSearchViewport=$viewport; " +
                        "scroll=$initialSearchAction:${node.performAction(initialSearchAction)}"
                }
            }
        }
        if (lastObservation != lastLoggedObservation) {
            Log.i("BeauTyXTScrollVerification", "$description: $lastObservation")
            lastLoggedObservation = lastObservation
        }
        SystemClock.sleep(TEST_ACCESSIBILITY_SCROLL_MILLIS)
        waitForAccessibilityIdle()
    }
    captureStartupPreview("recovery-unreachable")
    error(
        "scrollable $description is not fully reachable; " +
            "current=$lastObservation; lastMatched=$lastMatchedObservation"
    )
}

/** Uses a small wheel step after page-sized semantic scrolling would overshoot. */
private fun Instrumentation.wheelScrollableViewport(
    inputViewport: Rect,
    ownerViewport: Rect,
    actionBounds: Rect,
    windowId: Int
): String {
    val current = uiAutomation.rootInActiveWindow
    if (current?.windowId != windowId ||
        current.packageName?.toString() != targetContext.packageName
    ) return "skipped changed window"
    val forward = actionBounds.bottom > ownerViewport.bottom
    val overhang = if (forward) actionBounds.bottom - ownerViewport.bottom
        else ownerViewport.top - actionBounds.top
    val pixels = (overhang + 4f * targetContext.resources.displayMetrics.density)
        .coerceIn(1f, maxOf(1f, ownerViewport.height() * 0.25f))
    val factor = ViewConfiguration.get(targetContext).scaledVerticalScrollFactor
    check(factor.isFinite() && factor > 0f) { "invalid vertical wheel scroll factor" }
    val axis = pixels / factor * if (forward) -1f else 1f
    val now = SystemClock.uptimeMillis()
    val event = MotionEvent.obtain(
        now, now, MotionEvent.ACTION_SCROLL, 1,
        arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }),
        arrayOf(MotionEvent.PointerCoords().apply {
            x = inputViewport.exactCenterX()
            y = inputViewport.exactCenterY()
            setAxisValue(MotionEvent.AXIS_VSCROLL, axis)
        }),
        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
    )
    try {
        check(uiAutomation.injectInputEvent(event, true)) { "owner wheel input was rejected" }
    } finally {
        event.recycle()
    }
    return "pixels=$pixels; axis=$axis"
}

/** Verifies label input and suggestions remain reachable without NFC hardware. */
internal fun Instrumentation.verifyNfcLabelDialog(capturePreview: Boolean = false) {
    val submitted = AtomicReference<String?>()
    val activity = startActivitySync(
        Intent(targetContext, HomeActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        )
    ) as HomeActivity
    try {
        runOnMainSync {
            activity.setContent {
                BeauTyXTTheme {
                    NfcTagLabelDialog(
                        status = NfcWriteStatus.Configuring(1L),
                        onConfirm = { generation, label ->
                            check(generation == 1L) { "NFC label generation changed" }
                            submitted.set(label)
                            true
                        },
                        onDismiss = activity::finish
                    )
                }
            }
        }
        val field = revealScrollableNode("label field", allowPartialVisibility = true) { root ->
            root.findNode { node ->
                node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME && node.isEditable
            }
        }
        field.performRequiredClick()
        check(
            field.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        TEST_NFC_LABEL
                    )
                }
            )
        ) { "NFC label input was not editable" }
        waitForEditorText(TEST_NFC_LABEL)
        SystemClock.sleep(TEST_RECOVERY_LAYOUT_SETTLE_MILLIS)
        if (capturePreview) captureStartupPreview("nfc-label-initial")
        revealScrollableAction("Suggest")
        requireRecoveryActionAboveIme(activity, "Suggest")
        if (capturePreview) captureStartupPreview("nfc-label")
        revealScrollableAction("Continue")
        requireRecoveryActionAboveIme(activity, "Continue").performRequiredClick()
        check(submitted.get() == TEST_NFC_LABEL) { "NFC label confirmation changed the input" }
    } finally {
        runOnMainSync(activity::finishAndRemoveTask)
        waitForAccessibilityIdle()
    }
}

/** Requires a complete scan target and reachable export controls, also in short windows. */
internal fun Instrumentation.verifyQrShareDialog(capturePreview: Boolean = false) {
    val status = RustDocument.createEmpty().use { document ->
        val metrics = document.replace(0L, Utf16Range(0L, 0L), "Coastal morning")
        document.captureSnapshot(metrics.revision).use { snapshot ->
            val grid = runBlocking {
                IsolatedTransferProcessor(targetContext).encodeQr(
                    snapshot,
                    metrics.serializedByteLength,
                    DocumentFormat.PlainText
                )
            }
            QrShareStatus.Ready(
                1L,
                grid,
                metrics.serializedByteLength,
                DocumentFormat.PlainText
            )
        }
    }
    val saveStatus = mutableStateOf<QrImageSaveStatus>(QrImageSaveStatus.Idle)
    val imageFormat = mutableStateOf(dev.soupslurpr.beautyxt.ui.editor.QrImageFormat.WebP)
    val saves = AtomicInteger()
    val dismissals = AtomicInteger()
    val dismissed = CountDownLatch(1)
    val activity = startActivitySync(
        Intent(targetContext, HomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    ) as HomeActivity
    try {
        runOnMainSync {
            activity.setContent {
                BeauTyXTTheme {
                    QrShareDialog(
                        status = status,
                        imageFormat = imageFormat.value,
                        onFormatChange = { imageFormat.value = it },
                        imageSaveStatus = saveStatus.value,
                        onSaveImage = {
                            saves.incrementAndGet()
                            saveStatus.value = QrImageSaveStatus.Saving
                        },
                        onDismiss = {
                            dismissals.incrementAndGet()
                            dismissed.countDown()
                        }
                    )
                }
            }
        }
        val qr = revealScrollableNode("complete QR scan target") { root ->
            root.findNode {
                it.contentDescription?.toString() == "QR code containing this document"
            }
        }
        val bounds = Rect().also(qr::getBoundsInScreen)
        check(kotlin.math.abs(bounds.width() - bounds.height()) <= 1) {
            "QR scan target is clipped: $bounds"
        }
        if (capturePreview) {
            SystemClock.sleep(TEST_RECOVERY_LAYOUT_SETTLE_MILLIS)
            captureStartupPreview("qr-complete")
        }
        revealScrollableAction("PNG").performRequiredClick()
        waitForAccessibilityIdle()
        check(imageFormat.value == dev.soupslurpr.beautyxt.ui.editor.QrImageFormat.Png)
        revealScrollableAction("WebP").performRequiredClick()
        waitForAccessibilityIdle()
        check(imageFormat.value == dev.soupslurpr.beautyxt.ui.editor.QrImageFormat.WebP)
        revealScrollableAction("Save image").performRequiredClick()
        waitForAccessibilityNode("active QR image save") { it.text?.toString() == "Saving image…" }
        // The global action queues Back asynchronously; it could arrive after the test ends Saving.
        injectBackKey()
        waitForAccessibilityIdle()
        check(saves.get() == 1 && dismissals.get() == 0) {
            "QR export lost exclusive dialog ownership"
        }
        runOnMainSync { saveStatus.value = QrImageSaveStatus.Succeeded }
        revealScrollableAction("Save another")
        revealScrollableAction("Done")
        if (capturePreview) {
            SystemClock.sleep(TEST_RECOVERY_LAYOUT_SETTLE_MILLIS)
            captureStartupPreview("qr-actions")
        }
        requireActionableText("Done").performRequiredClick()
        check(dismissed.await(TEST_ACTIVITY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
            "QR dialog did not dispatch its Done action"
        }
        waitForAccessibilityIdle()
        check(dismissals.get() == 1) {
            "QR dialog did not finish exactly once: ${dismissals.get()} callbacks"
        }
    } finally {
        runOnMainSync(activity::finishAndRemoveTask)
        waitForAccessibilityIdle()
    }
}

/** Supplies a read-only source capability without opening external data. */
private class PreviewRecoveryReadOnlySource : EditorDocumentSource {
    override fun matchesSourceUri(encodedUri: String): Boolean = false

    override fun encodedShareUri(): String? = null

    override fun close() = Unit
}

/** Verifies reachable toolbar actions preserve draft content and unsaved-work protection. */
internal fun Instrumentation.verifyEditorToolbarInteractions() {
    var currentActivity: Activity? = null
    try {
        currentActivity = startActivitySync(
            Intent(targetContext, HomeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
        )
        waitForAccessibilityIdle()
        requireActionableText(TEST_NEW_DOCUMENT_LABEL).performRequiredClick()
        val activity = checkNotNull(currentActivity)
        currentActivity = activity
        val editField = waitForEditField()
        editField.performRequiredClick()
        check(
            editField.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        TEST_TOOLBAR_DRAFT
                    )
                }
            )
        ) { "could not enter the toolbar draft" }
        waitForImeVisibility(activity, visible = true)
        // IME visibility changes before the toolbar finishes changing its layout.
        waitForAccessibilityIdle()
        uiAutomation.clearCache()
        waitForAccessibilityNode("enabled toolbar Undo") { node ->
            node.contentDescription?.toString() == "Undo" && node.isEnabled
        }
        requireActionableContentDescription("Undo").performRequiredClick()
        waitForAccessibilityNode("undone toolbar draft") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text.isNullOrEmpty()
        }
        requireActionableContentDescription("Redo").performRequiredClick()
        waitForAccessibilityNode("redone toolbar draft") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_TOOLBAR_DRAFT
        }
        requireActionableContentDescription("Preview Markdown").performRequiredClick()
        waitForImeVisibility(activity, visible = false)
        waitForAccessibilityNode("rendered toolbar heading") { node ->
            node.text?.toString() == "Toolbar check" && !node.isEditable
        }
        val previewRoot = checkNotNull(uiAutomation.rootInActiveWindow)
        check(
            previewRoot.findNode { node ->
                val description = node.contentDescription?.toString()
                description == "Undo" || description == "Redo"
            } == null
        ) { "reading toolbar contains inactive editing actions" }
        requireActionableText("Edit")
        requireActionableContentDescription("Document contents").performRequiredClick()
        requireActionableText("Toolbar check").performRequiredClick()
        waitForImeVisibility(activity, visible = false)
        requireActionableContentDescription("Save document").performRequiredClick()
        requireActionableText("Markdown (.md)")
        injectBackKey()
        waitForAccessibilityIdle()
        requireActionableContentDescription("Show source text").performRequiredClick()
        waitForAccessibilityNode("source restored by toolbar") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_TOOLBAR_DRAFT
        }
        requireActionableContentDescription("Preview Markdown").performRequiredClick()
        val paragraph = waitForAccessibilityNode("paragraph edit-source action") { node ->
            node.text?.toString() == "Keep the original source." &&
                node.actionList.any { action -> action.label?.toString() == "Edit source text" }
        }
        val editSource = paragraph.actionList.single { action ->
            action.label?.toString() == "Edit source text"
        }
        check(paragraph.performAction(editSource.id)) {
            "paragraph rejected its edit-source action"
        }
        waitForAccessibilityNode("paragraph source target") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_TOOLBAR_DRAFT &&
                node.textSelectionStart == TEST_TOOLBAR_DRAFT.indexOf("Keep")
        }
        requireActionableContentDescription("Save document").performRequiredClick()
        requireActionableText("Markdown (.md)")
        injectBackKey()
        waitForAccessibilityIdle()
        requireActionableContentDescription(TEST_BACK_CONTENT_DESCRIPTION).performRequiredClick()
        waitForAccessibilityNode("toolbar draft unsaved-work confirmation") { node ->
            node.text?.toString() == TEST_UNSAVED_CHANGES_TITLE
        }
        requireActionableText(TEST_KEEP_EDITING_LABEL).performRequiredClick()
        waitForAccessibilityNode("retained toolbar draft") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_TOOLBAR_DRAFT
        }
        requireActiveActivity(activity, "toolbar actions closed the unsaved document")
        requireActionableContentDescription("Send and export").performRequiredClick()
        requireActionableText("PDF").performRequiredClick()
        requireActionableText("Preview and page settings").performRequiredClick()
        requireActionableText("Page settings").performRequiredClick()
        waitForAccessibilityNode("source print explanation") { node ->
            node.text?.toString() == "Prints the text as written, including any Markdown syntax."
        }
        requireActionableText("Formatted PDF").performRequiredClick()
        waitForAccessibilityNode("formatted print explanation") { node ->
            node.text?.toString() == activity.getString(R.string.print_formatted_description)
        }
        requireActionableText("Source-text PDF").performRequiredClick()
        waitForAccessibilityNode("restored source print explanation") { node ->
            node.text?.toString() == "Prints the text as written, including any Markdown syntax."
        }
        requireActionableText("Done").performRequiredClick()
        check(requireActionableText("Save a copy").isVisibleToUser) {
            "PDF action is not visible before scrolling the preview"
        }
        val printOptions = uiAutomation.rootInActiveWindow?.findNode { node ->
            node.isScrollable && node.actionList.any { action ->
                action.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            }
        }
        printOptions?.let { options ->
            check(options.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                "print setup rejected its advertised scroll action"
            }
        }
        waitForAccessibilityIdle()
        check(requireActionableText("Save a copy").isVisibleToUser) {
            "PDF action scrolled away with the preview"
        }
        injectBackKey()
        requireActiveActivity(activity, "cancelling print setup closed the document")
    } finally {
        currentActivity?.let { activity ->
            runOnMainSync(activity::finishAndRemoveTask)
            waitForAccessibilityIdle()
        }
    }
}

/** Verifies rapid Back events cannot bypass a new document's unsaved-work guard. */
internal fun Instrumentation.verifyRapidBackGuardsUnsavedDraft() {
    var currentActivity: Activity? = null
    try {
        val homeActivity =
            startActivitySync(
                Intent(targetContext, HomeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
            )
        currentActivity = homeActivity
        waitForAccessibilityIdle()

        requireActionableText(TEST_NEW_DOCUMENT_LABEL).performRequiredClick()
        val activity = checkNotNull(currentActivity)
        currentActivity = activity
        waitForAccessibilityNode("rapid-back editor title") { node ->
            node.text?.toString() == TEST_NEW_DOCUMENT_LABEL
        }
        waitForActivityWindowFocus(activity)
        val editField = waitForEditField()
        check(editField.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "could not focus the rapid-back editor"
        }
        val setTextArguments =
            Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    TEST_RAPID_BACK_DRAFT
                )
            }
        check(
            editField.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                setTextArguments
            )
        ) {
            "could not enter the rapid-back draft"
        }
        waitForAccessibilityNode("entered rapid-back draft") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_RAPID_BACK_DRAFT
        }
        waitForImeVisibility(activity = activity, visible = true)

        injectBackKey()
        waitForImeVisibility(activity = activity, visible = false)
        requireActiveActivity(activity, "first Back event closed the document")
        waitForAccessibilityNode("draft retained after IME Back") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_RAPID_BACK_DRAFT
        }

        repeat(TEST_RAPID_BACK_REPETITIONS) { attemptIndex ->
            // Await dialog dismissal before starting the next independent Back sequence.
            waitForActivityWindowFocus(activity)
            check(waitForEditField().performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                "could not reopen the rapid-back editor IME on attempt $attemptIndex"
            }
            waitForImeVisibility(activity = activity, visible = true)
            injectBackKey()
            injectBackKey()
            waitForImeVisibility(activity = activity, visible = false)
            waitForAccessibilityIdle()
            requireActiveActivity(
                activity,
                "rapid Back attempt $attemptIndex closed the unsaved document"
            )
            awaitRapidBackConfirmation(activity, attemptIndex)
            waitForAccessibilityNode("unsaved-work confirmation $attemptIndex") { node ->
                node.text?.toString() == TEST_UNSAVED_CHANGES_TITLE
            }
            requireActionableText(TEST_KEEP_EDITING_LABEL).performRequiredClick()
            waitForAccessibilityIdle()
            waitForAccessibilityNode("draft retained after rapid Back $attemptIndex") { node ->
                node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                    node.text?.toString() == TEST_RAPID_BACK_DRAFT
            }
        }
        requireActiveActivity(activity, "keeping the rapid-back draft closed the document")
    } catch (failure: Throwable) {
        currentActivity?.let { activity ->
            runCatching {
                recordActivityFixtureFailure("rapid-back", activity)
            }.exceptionOrNull()?.let(failure::addSuppressed)
        }
        throw failure
    } finally {
        val activityToFinish = currentActivity
        if (activityToFinish != null) {
            runOnMainSync(activityToFinish::finishAndRemoveTask)
            waitForAccessibilityIdle()
        }
    }
}

/** Observes either Back outcome without waiting exclusively behind an arriving dialog. */
private fun Instrumentation.awaitRapidBackConfirmation(activity: Activity, attemptIndex: Int) {
    val started = SystemClock.uptimeMillis()
    val deadline = started + TEST_ACTIVITY_TIMEOUT_MILLIS
    var fallbackAttempted = false
    var fallbackAccepted = false
    var lastObservation = "no active root observed"
    while (SystemClock.uptimeMillis() < deadline) {
        requireActiveActivity(activity, "rapid Back attempt $attemptIndex closed the document")
        uiAutomation.clearCache()
        val root = uiAutomation.rootInActiveWindow
        val confirmation = root?.findNode { node ->
            node.text?.toString() == TEST_UNSAVED_CHANGES_TITLE
        }
        val retainedDraft = root?.findNode { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.isEditable && node.text?.toString() == TEST_RAPID_BACK_DRAFT
        }
        lastObservation =
            "window=${root?.windowId}, package=${root?.packageName}, " +
                "confirmation=${confirmation != null}, exactDraft=${retainedDraft != null}"
        if (confirmation != null) {
            Log.i(
                "BeauTyXTRapidBack",
                "attempt=$attemptIndex, elapsed=${SystemClock.uptimeMillis() - started}, " +
                    "fallbackAttempted=$fallbackAttempted, fallbackAccepted=$fallbackAccepted; " +
                    lastObservation
            )
            return
        }
        if (!fallbackAttempted && retainedDraft != null) {
            val back = root.findNode { node ->
                node.contentDescription?.toString() == TEST_BACK_CONTENT_DESCRIPTION
            }?.enabledClickableAncestor()
            if (back != null) {
                // Keep all observations in this fresh root and dispatch at most once.
                fallbackAttempted = true
                fallbackAccepted = back.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Log.i(
                    "BeauTyXTRapidBack",
                    "attempt=$attemptIndex, fallbackAttempted=true, " +
                        "fallbackAccepted=$fallbackAccepted; $lastObservation"
                )
            }
        }
        SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
    }
    error(
        "rapid Back confirmation $attemptIndex timed out; " +
            "fallbackAttempted=$fallbackAttempted, fallbackAccepted=$fallbackAccepted; " +
            lastObservation
    )
}

/** Retains synthetic fixture state before cleanup can replace its Activity and window. */
private fun Instrumentation.recordActivityFixtureFailure(
    name: String,
    activity: Activity,
    session: EditorSession? = null
) {
    val details = StringBuilder()
    runOnMainSync {
        details.appendLine(
            "activity=${System.identityHashCode(activity)}, finishing=${activity.isFinishing}, " +
                "destroyed=${activity.isDestroyed}, changing=${activity.isChangingConfigurations}, " +
                "focus=${activity.hasWindowFocus()}, orientation=" +
                activity.resources.configuration.orientation
        )
        details.appendLine("configuration=${activity.resources.configuration}")
        details.appendLine("textEditor=${activity.window.decorView.findTextEditorView() != null}")
        session?.let {
            details.appendLine(
                "status=${it.state.status}, revision=${it.state.metrics?.revision}, " +
                    "message=${it.state.editorMessage}"
            )
            details.appendLine("draft=${it.activeDraft?.textFieldState?.text?.take(200)}")
        }
    }
    uiAutomation.clearCache()
    var count = 0
    uiAutomation.rootInActiveWindow?.findNode { node ->
        if (count++ >= 128) return@findNode true
        details.appendLine(
            "window=${node.windowId}, package=${node.packageName}, class=${node.className}, " +
                "visible=${node.isVisibleToUser}, editable=${node.isEditable}, " +
                "focused=${node.isFocused}, text=${node.text?.take(160)}, " +
                "description=${node.contentDescription?.take(160)}"
        )
        false
    }
    File(targetContext.cacheDir, "activity-fixture-$name.txt").writeText(details.toString())
    Log.i("BeauTyXTActivityFixture", "captured $name before cleanup")
}

/** Verifies pausing a real editor checkpoints its latest draft into its provider source. */
internal fun Instrumentation.verifyBackgroundSourceCheckpoint() {
    val application = targetContext.applicationContext as Application
    val resolver = application.contentResolver
    val lifecycle = PauseLifecycleCallbacks()
    application.registerActivityLifecycleCallbacks(lifecycle)
    val document =
        checkNotNull(
            resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, TEST_BACKGROUND_AUTOSAVE_NAME)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.IS_PENDING, TEST_MEDIA_PENDING)
                }
            )
        ) {
            "could not create the background-autosave test document"
        }
    var currentActivity: Activity? = null
    var primaryFailure: Throwable? = null
    try {
        checkNotNull(resolver.openOutputStream(document, "wt")).use { output ->
            output.write(TEST_BACKGROUND_AUTOSAVE_INITIAL_TEXT.toByteArray(Charsets.UTF_8))
        }
        check(
            resolver.update(
                document,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, TEST_MEDIA_PUBLISHED)
                },
                null,
                null
            ) == 1
        ) {
            "could not publish the background-autosave test document"
        }

        val homeActivity =
            startActivitySync(
                Intent(targetContext, HomeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
            )
        currentActivity = homeActivity
        waitForAccessibilityIdle()

        selectHomeSource(document)
        val activity = homeActivity
        currentActivity = activity
        lifecycle.track(activity)
        waitForAccessibilityNode("background-autosave editor title") { node ->
            node.text?.toString() == TEST_BACKGROUND_AUTOSAVE_NAME
        }
        val editField = waitForEditField()
        check(editField.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "could not focus the background-autosave editor"
        }
        waitForImeVisibility(activity = activity, visible = true)
        val setTextArguments =
            Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    TEST_BACKGROUND_AUTOSAVE_EDITED_TEXT
                )
            }
        check(
            editField.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                setTextArguments
            )
        ) {
            "could not enter the background-autosave draft"
        }
        check(uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
            "could not background the source-backed editor"
        }
        lifecycle.awaitPause()
        resolver.awaitDocumentText(
            document = document,
            expectedText = TEST_BACKGROUND_AUTOSAVE_EDITED_TEXT
        )
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        val activityToFinish = currentActivity
        if (activityToFinish != null) {
            try {
                runOnMainSync(activityToFinish::finishAndRemoveTask)
                waitForAccessibilityIdle()
                // Retirement finishes any in-flight source save asynchronously.
                // Keep its fixture alive until the document really releases it.
                awaitImportedDocumentRetirement()
            } catch (cleanupFailure: Throwable) {
                if (primaryFailure == null) {
                    primaryFailure = cleanupFailure
                    throw cleanupFailure
                }
                primaryFailure.addSuppressed(cleanupFailure)
            }
        }
        application.unregisterActivityLifecycleCallbacks(lifecycle)
        try {
            resolver.deleteTestMediaDocument(document)
        } catch (cleanupFailure: Throwable) {
            if (primaryFailure == null) {
                throw cleanupFailure
            }
            primaryFailure.addSuppressed(cleanupFailure)
        }
    }
}

/** Verifies the separately installed minified staging app checkpoints with its IME open. */
internal fun Instrumentation.verifyStagingBackgroundSourceCheckpoint() {
    verifyExternalStagingBackgroundSourceCheckpoint(
        displayName = TEST_STAGING_BACKGROUND_AUTOSAVE_NAME,
        sourceText = TEST_BACKGROUND_AUTOSAVE_INITIAL_TEXT,
        requireBoundedEditWindow = false
    )
}

/** Verifies minified staging checkpoints one bounded large-file edit with its IME open. */
internal fun Instrumentation.verifyStagingLargeBackgroundSourceCheckpoint() {
    verifyExternalStagingBackgroundSourceCheckpoint(
        displayName = TEST_STAGING_LARGE_BACKGROUND_AUTOSAVE_NAME,
        sourceText = TEST_STAGING_LARGE_BACKGROUND_AUTOSAVE_TEXT,
        requireBoundedEditWindow = true
    )
}

/** Exercises one external staging source through its complete provider-backed UI path. */
private fun Instrumentation.verifyExternalStagingBackgroundSourceCheckpoint(
    displayName: String,
    sourceText: String,
    requireBoundedEditWindow: Boolean
) {
    require(displayName.isNotBlank()) { "staging autosave display name must not be blank" }
    require(sourceText.isNotEmpty()) { "staging autosave source text must not be empty" }
    val application = targetContext.applicationContext as Application
    val resolver = application.contentResolver
    val document =
        checkNotNull(
            resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        displayName
                    )
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.IS_PENDING, TEST_MEDIA_PENDING)
                }
            )
        ) {
            "could not create the staging background-autosave test document"
        }
    val sourceFlags =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    var primaryFailure: Throwable? = null
    try {
        checkNotNull(resolver.openOutputStream(document, "wt")).use { output ->
            output.write(sourceText.toByteArray(Charsets.UTF_8))
        }
        check(
            resolver.update(
                document,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, TEST_MEDIA_PUBLISHED)
                },
                null,
                null
            ) == 1
        ) {
            "could not publish the staging background-autosave test document"
        }
        application.grantUriPermission(TEST_STAGING_PACKAGE_NAME, document, sourceFlags)
        application.startActivity(
            Intent(Intent.ACTION_EDIT)
                .setClassName(
                    TEST_STAGING_PACKAGE_NAME,
                    TEST_STAGING_MAIN_ACTIVITY_NAME
                ).setDataAndType(document, "text/plain")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .addFlags(sourceFlags)
        )
        waitForAccessibilityNode("staging background-autosave editor title") { node ->
            node.text?.toString() == displayName
        }
        val editField = waitForEditField()
        val editWindowText = editField.text?.toString().orEmpty()
        val expectedText =
            if (requireBoundedEditWindow) {
                check(editWindowText.isNotEmpty() && editWindowText.length < sourceText.length) {
                    "large staging source did not expose one bounded edit window"
                }
                check(sourceText.startsWith(editWindowText)) {
                    "large staging edit window did not match the source prefix"
                }
                TEST_BACKGROUND_AUTOSAVE_EDITED_TEXT + sourceText.substring(editWindowText.length)
            } else {
                check(editWindowText == sourceText) {
                    "small staging source did not expose its complete edit window"
                }
                TEST_BACKGROUND_AUTOSAVE_EDITED_TEXT
            }
        val editorBottomBeforeIme = editField.bottomInScreen()
        check(editField.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "could not focus the staging background-autosave editor"
        }
        waitForImeResize(editorBottomBeforeIme)
        val setTextArguments =
            Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    TEST_BACKGROUND_AUTOSAVE_EDITED_TEXT
                )
            }
        check(
            editField.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                setTextArguments
            )
        ) {
            "could not enter the staging background-autosave draft"
        }
        check(uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
            "could not background the staging source-backed editor"
        }
        resolver.awaitDocumentText(
            document = document,
            expectedText = expectedText
        )
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        try {
            uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            try {
                resolver.deleteTestMediaDocument(document)
            } finally {
                application.revokeUriPermission(document, sourceFlags)
            }
        } catch (cleanupFailure: Throwable) {
            if (primaryFailure == null) {
                throw cleanupFailure
            }
            primaryFailure.addSuppressed(cleanupFailure)
        }
    }
}

/** Verifies that one unsaved draft survives Activity recreation only in memory. */
internal fun Instrumentation.verifyEditorActivityRecreation() {
    val application = targetContext.applicationContext as Application
    val lifecycle = RecreationLifecycleCallbacks()
    application.registerActivityLifecycleCallbacks(lifecycle)
    var currentActivity: Activity? = null
    try {
        val homeActivity =
            startActivitySync(
                Intent(targetContext, HomeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
            )
        currentActivity = homeActivity
        waitForAccessibilityIdle()

        requireActionableText(TEST_OPEN_DOCUMENT_LABEL)
        requireActionableText(TEST_NEW_DOCUMENT_LABEL).performRequiredClick()
        val activity = checkNotNull(currentActivity)
        currentActivity = activity
        lifecycle.track(activity)
        waitForAccessibilityNode("new-document editor title") { node ->
            node.text?.toString() == TEST_NEW_DOCUMENT_LABEL
        }
        val editField = waitForEditField()
        editField.performRequiredClick()
        waitForAccessibilityNode("focused new-document input") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME && node.isFocused
        }
        waitForImeVisibility(activity, visible = true)
        waitForAccessibilityIdle()
        uiAutomation.clearCache()
        val setTextArguments =
            Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    TEST_RETAINED_DRAFT
                )
            }
        check(
            waitForEditField().performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                setTextArguments
            )
        ) {
            "could not enter the recreation-test draft"
        }
        val retainedEditField = waitForAccessibilityNode("entered recreation-test draft") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_RETAINED_DRAFT
        }
        check(retainedEditField.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
            "could not focus the recreation-test draft"
        }
        val selectionArguments =
            Bundle().apply {
                putInt(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,
                    TEST_SELECTION_START
                )
                putInt(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                    TEST_SELECTION_END
                )
            }
        check(
            retainedEditField.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                selectionArguments
            )
        ) {
            "could not select the recreation-test draft"
        }
        waitForAccessibilityNode("focused recreation-test selection") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.isFocused &&
                node.textSelectionStart == TEST_SELECTION_START &&
                node.textSelectionEnd == TEST_SELECTION_END
        }

        val initialOrientation = activity.resources.configuration.orientation
        val requestedOrientation = initialOrientation.oppositeRequestedOrientation()
        lifecycle.beginRecreation(initialOrientation)
        runOnMainSync {
            activity.requestedOrientation = requestedOrientation
        }
        currentActivity = lifecycle.awaitRecreatedActivity()
        waitForAccessibilityIdle()

        waitForAccessibilityNode("recreated retained draft") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_RETAINED_DRAFT
        }
        waitForAccessibilityNode("recreated retained selection") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_RETAINED_DRAFT &&
                node.textSelectionStart == TEST_SELECTION_START &&
                node.textSelectionEnd == TEST_SELECTION_END
        }
        waitForAccessibilityNode("recreated focused draft") { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
                node.text?.toString() == TEST_RETAINED_DRAFT &&
                node.isFocused
        }
        requireDraftAbsentFromSavedState(lifecycle.requireSavedStateBytes())
    } finally {
        val activityToFinish = currentActivity
        if (activityToFinish != null) {
            runOnMainSync(activityToFinish::finishAndRemoveTask)
            waitForAccessibilityIdle()
        }
        application.unregisterActivityLifecycleCallbacks(lifecycle)
    }
}

/** Verifies a scanner neither unbinds nor disposes another activity's camera use cases. */
internal fun Instrumentation.verifyScannerCameraOwnership() {
    check(
        targetContext.checkSelfPermission(android.Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    ) { "Grant CAMERA to the debug app before running scanner camera ownership" }
    val cameraProvider = ProcessCameraProvider.getInstance(targetContext)
        .get(TEST_ACTIVITY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
    val retainedPreview = Preview.Builder().build()
    val home = startActivitySync(
        Intent(targetContext, HomeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
    )
    var scanner: Activity? = null
    try {
        runOnMainSync {
            cameraProvider.bindToLifecycle(
                home as LifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                retainedPreview
            )
        }
        scanner = startActivitySync(
            Intent(targetContext, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        )
        requireActionableText(TEST_SCAN_QR_LABEL).performRequiredClick()
        waitForAccessibilityNode("camera binding completed") { node ->
            node.findNode { child -> child.text?.toString() == TEST_SCANNER_TITLE } != null &&
                node.findNode { child ->
                    child.className?.toString() == "android.widget.ProgressBar"
                } == null
        }
        val previewBound = AtomicBoolean()
        runOnMainSync { previewBound.set(cameraProvider.isBound(retainedPreview)) }
        check(previewBound.get()) {
            "scanner entry unbound another activity's camera use case"
        }
        runOnMainSync(scanner::finish)
        requireActionableText(TEST_NEW_DOCUMENT_LABEL)
        runOnMainSync { previewBound.set(cameraProvider.isBound(retainedPreview)) }
        check(previewBound.get()) {
            "scanner disposal unbound another activity's camera use case"
        }
    } finally {
        runOnMainSync {
            cameraProvider.unbind(retainedPreview)
            scanner?.finish()
            home.finishAndRemoveTask()
        }
        waitForAccessibilityIdle()
    }
}

/** Verifies a scanner remains open across configuration recreation with its live session. */
internal fun Instrumentation.verifyScannerActivityRecreation() {
    val application = targetContext.applicationContext as Application
    val lifecycle = RecreationLifecycleCallbacks()
    application.registerActivityLifecycleCallbacks(lifecycle)
    var currentActivity: Activity? = null
    try {
        currentActivity = startActivitySync(
            Intent(targetContext, HomeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
        )
        requireActionableText(TEST_SCAN_QR_LABEL).performRequiredClick()
        val activity = checkNotNull(currentActivity)
        currentActivity = activity
        lifecycle.track(activity)
        waitForScanner()
        val initialOrientation = activity.resources.configuration.orientation
        lifecycle.beginRecreation(initialOrientation)
        runOnMainSync {
            activity.requestedOrientation = initialOrientation.oppositeRequestedOrientation()
        }
        currentActivity = lifecycle.awaitRecreatedActivity()
        waitForScanner()
    } finally {
        currentActivity?.let { activity ->
            runOnMainSync(activity::finishAndRemoveTask)
        }
        application.unregisterActivityLifecycleCallbacks(lifecycle)
    }
}

/** Verifies an ended staging session cannot resurrect a saved scanner after process death. */
internal fun Instrumentation.verifyStagingScannerProcessDeath() {
    val launcherIntent = Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)
        .setClassName(TEST_STAGING_PACKAGE_NAME, TEST_STAGING_HOME_ACTIVITY_NAME)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    try {
        // Create a launcher task without reusing an earlier ADB-created root intent.
        targetContext.startActivity(
            Intent(launcherIntent).addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        )
        requireActionableText(TEST_SCAN_QR_LABEL).performRequiredClick()
        waitForScanner()
        check(readLifecycleShellOutput("pidof $TEST_STAGING_PACKAGE_NAME").isNotBlank()) {
            "staging process was not running before the scanner checkpoint"
        }
        check(uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
            "could not background the staging scanner"
        }
        waitForAccessibilityIdle()
        val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
        do {
            readLifecycleShellOutput("am kill $TEST_STAGING_PACKAGE_NAME")
            if (readLifecycleShellOutput("pidof $TEST_STAGING_PACKAGE_NAME").isBlank()) break
            SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
        } while (SystemClock.uptimeMillis() < deadline)
        check(readLifecycleShellOutput("pidof $TEST_STAGING_PACKAGE_NAME").isBlank()) {
            "background staging process did not stop"
        }
        targetContext.startActivity(launcherIntent)
        waitForAccessibilityNode("ended staging scanner session") { node ->
            node.text?.toString() == "Session ended"
        }
        check(uiAutomation.rootInActiveWindow?.findNode(::isScannerNode) == null) {
            "scanner covered process-restart recovery"
        }
        requireActionableText("Return home").performRequiredClick()
        requireActionableText(TEST_NEW_DOCUMENT_LABEL)
        check(uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) {
            "could not close the staging scanner test task"
        }
        waitForAccessibilityIdle()
    } finally {
        uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }
}

/** Returns shell output for fixed lifecycle commands against the opt-in staging fixture. */
private fun Instrumentation.readLifecycleShellOutput(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(
        uiAutomation.executeShellCommand(command)
    ).use { input ->
        input.bufferedReader().use { reader -> reader.readText().trim() }
    }

/** Waits for either the scanner or its camera-permission explanation. */
private fun Instrumentation.waitForScanner() {
    waitForAccessibilityNode("QR scanner", ::isScannerNode)
}

/** Identifies a scanner title or its camera-permission action. */
private fun isScannerNode(node: AccessibilityNodeInfo): Boolean =
    node.text?.toString() == TEST_SCANNER_TITLE ||
        node.text?.toString() == TEST_CAMERA_PERMISSION_LABEL

/** Verifies source identity survives rotation without entering Activity saved state. */
internal fun Instrumentation.verifySourceIdentityRecreationPrivacy() {
    val application = targetContext.applicationContext as Application
    val resolver = application.contentResolver
    val lifecycle = RecreationLifecycleCallbacks()
    application.registerActivityLifecycleCallbacks(lifecycle)
    val document =
        checkNotNull(
            resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, TEST_RECREATION_SOURCE_NAME)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.IS_PENDING, TEST_MEDIA_PENDING)
                }
            )
        ) {
            "could not create the source-identity recreation document"
        }
    var currentActivity: Activity? = null
    var primaryFailure: Throwable? = null
    try {
        checkNotNull(resolver.openOutputStream(document, "wt")).use { output ->
            output.write(TEST_RECREATION_SOURCE_TEXT.toByteArray(Charsets.UTF_8))
        }
        check(
            resolver.update(
                document,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, TEST_MEDIA_PUBLISHED)
                },
                null,
                null
            ) == 1
        ) {
            "could not publish the source-identity recreation document"
        }

        val homeActivity =
            startActivitySync(
                Intent(targetContext, HomeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
            )
        currentActivity = homeActivity
        waitForAccessibilityIdle()

        selectHomeSource(document)
        val activity = homeActivity
        currentActivity = activity
        lifecycle.track(activity)
        waitForAccessibilityNode("source-identity editor title") { node ->
            node.text?.toString() == TEST_RECREATION_SOURCE_NAME
        }

        val initialOrientation = activity.resources.configuration.orientation
        lifecycle.beginRecreation(initialOrientation)
        runOnMainSync {
            activity.requestedOrientation = initialOrientation.oppositeRequestedOrientation()
        }
        currentActivity = lifecycle.awaitRecreatedActivity()
        waitForAccessibilityIdle()
        waitForAccessibilityNode("recreated source-identity editor title") { node ->
            node.text?.toString() == TEST_RECREATION_SOURCE_NAME
        }
        requireSourceIdentityAbsentFromSavedState(
            savedStateBytes = lifecycle.requireSavedStateBytes(),
            sourceUri = document
        )
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        val activityToFinish = currentActivity
        if (activityToFinish != null) {
            try {
                runOnMainSync(activityToFinish::finishAndRemoveTask)
                waitForAccessibilityIdle()
            } catch (cleanupFailure: Throwable) {
                if (primaryFailure == null) {
                    primaryFailure = cleanupFailure
                    throw cleanupFailure
                }
                primaryFailure.addSuppressed(cleanupFailure)
            }
        }
        application.unregisterActivityLifecycleCallbacks(lifecycle)
        try {
            check(resolver.delete(document, null, null) == 1) {
                "could not delete the source-identity recreation document"
            }
        } catch (cleanupFailure: Throwable) {
            if (primaryFailure == null) {
                throw cleanupFailure
            }
            primaryFailure.addSuppressed(cleanupFailure)
        }
    }
}

/** Tracks the exact Activity instance and saved state involved in recreation. */
private class RecreationLifecycleCallbacks : Application.ActivityLifecycleCallbacks {
    private val trackedActivity = AtomicReference<Activity?>()
    private val recreatedActivity = AtomicReference<Activity?>()
    private val savedStateBytes = AtomicReference<ByteArray?>()
    private val recreationStarted = AtomicBoolean(false)
    private val recreationCompleted = CountDownLatch(1)
    private var initialOrientation = Configuration.ORIENTATION_UNDEFINED

    /** Selects the initial Activity whose recreation is under test. */
    fun track(activity: Activity) {
        check(trackedActivity.compareAndSet(null, activity)) {
            "recreation test already tracks an Activity"
        }
    }

    /** Allows the next distinct resumed Activity to satisfy recreation. */
    fun beginRecreation(initialOrientation: Int) {
        require(
            initialOrientation == Configuration.ORIENTATION_PORTRAIT ||
                initialOrientation == Configuration.ORIENTATION_LANDSCAPE
        ) {
            "initial Activity orientation was undefined"
        }
        check(recreationStarted.compareAndSet(false, true)) {
            "Activity recreation already started"
        }
        this.initialOrientation = initialOrientation
    }

    /** Waits for the replacement Activity created by recreation. */
    fun awaitRecreatedActivity(): Activity {
        check(
            recreationCompleted.await(
                TEST_ACTIVITY_TIMEOUT_MILLIS,
                TimeUnit.MILLISECONDS
            )
        ) {
            "replacement Activity did not resume"
        }
        return checkNotNull(recreatedActivity.get()) {
            "replacement Activity was not captured"
        }
    }

    /** Returns the serialized state emitted by the original Activity. */
    fun requireSavedStateBytes(): ByteArray = checkNotNull(savedStateBytes.get()) {
        "original Activity did not emit saved instance state"
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) {
        if (
            recreationStarted.get() &&
            activity !== trackedActivity.get() &&
            activity is HomeActivity &&
            activity.resources.configuration.orientation != initialOrientation &&
            recreatedActivity.compareAndSet(null, activity)
        ) {
            recreationCompleted.countDown()
        }
    }

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
        if (activity === trackedActivity.get()) {
            savedStateBytes.compareAndSet(null, outState.marshall())
        }
    }

    override fun onActivityDestroyed(activity: Activity) = Unit
}

/** Tracks the exact pause that must trigger one background source checkpoint. */
private class PauseLifecycleCallbacks : Application.ActivityLifecycleCallbacks {
    private val trackedActivity = AtomicReference<Activity?>()
    private val pauseCompleted = CountDownLatch(1)

    /** Selects the Activity whose pause must be observed. */
    fun track(activity: Activity) {
        check(trackedActivity.compareAndSet(null, activity)) {
            "background-autosave test already tracks an Activity"
        }
    }

    /** Waits for the selected Activity to leave the foreground. */
    fun awaitPause() {
        check(
            pauseCompleted.await(
                TEST_ACTIVITY_TIMEOUT_MILLIS,
                TimeUnit.MILLISECONDS
            )
        ) {
            "source-backed editor did not pause"
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) {
        if (activity === trackedActivity.get()) {
            pauseCompleted.countDown()
        }
    }

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}

/** Returns the complete serialized form of one Activity state bundle. */
private fun Bundle.marshall(): ByteArray {
    val parcel = Parcel.obtain()
    return try {
        writeToParcel(parcel, 0)
        parcel.marshall()
    } finally {
        parcel.recycle()
    }
}

/** Returns an Activity request guaranteed to oppose this resolved orientation. */
private fun Int.oppositeRequestedOrientation(): Int = when (this) {
    Configuration.ORIENTATION_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    Configuration.ORIENTATION_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    else -> error("cannot rotate an Activity with undefined orientation")
}

/** Fails if the unsaved draft was serialized into Activity saved state. */
private fun requireDraftAbsentFromSavedState(savedStateBytes: ByteArray) {
    requireTextAbsentFromSavedState(
        savedStateBytes = savedStateBytes,
        text = TEST_RETAINED_DRAFT,
        description = "unsaved document text"
    )
}

/** Fails if one selected source URI was serialized into Activity saved state. */
private fun requireSourceIdentityAbsentFromSavedState(savedStateBytes: ByteArray, sourceUri: Uri) {
    requireTextAbsentFromSavedState(
        savedStateBytes = savedStateBytes,
        text = sourceUri.toString(),
        description = "selected source URI"
    )
}

/** Fails if one private text value appears in common saved-state encodings. */
private fun requireTextAbsentFromSavedState(
    savedStateBytes: ByteArray,
    text: String,
    description: String
) {
    require(text.isNotEmpty()) { "private saved-state test text must not be empty" }
    require(description.isNotBlank()) { "private saved-state description must not be blank" }
    val encodedValues =
        listOf(
            text.toByteArray(StandardCharsets.UTF_8),
            text.toByteArray(StandardCharsets.UTF_16LE),
            text.toByteArray(StandardCharsets.UTF_16BE)
        )
    check(encodedValues.none(savedStateBytes::containsSubsequence)) {
        "$description was serialized into Activity saved state"
    }
}

/** Returns whether this byte array contains one exact contiguous sequence. */
private fun ByteArray.containsSubsequence(sequence: ByteArray): Boolean {
    require(sequence.isNotEmpty()) { "test byte sequence must not be empty" }
    if (sequence.size > size) {
        return false
    }
    val lastStart = size - sequence.size
    for (start in 0..lastStart) {
        var offset = 0
        while (offset < sequence.size && this[start + offset] == sequence[offset]) {
            offset += 1
        }
        if (offset == sequence.size) {
            return true
        }
    }
    return false
}

/** Deletes one test MediaStore document and waits for asynchronous row cleanup. */
private fun ContentResolver.deleteTestMediaDocument(document: Uri) {
    require(
        document.scheme == ContentResolver.SCHEME_CONTENT &&
            document.authority == MediaStore.AUTHORITY &&
            document.lastPathSegment?.toLongOrNull()?.let { id -> id >= 0L } == true
    ) {
        "test cleanup requires one MediaStore item URI"
    }
    delete(document, null, null)
    val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
    while (SystemClock.uptimeMillis() < deadline) {
        val absent =
            checkNotNull(
                query(document, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ) {
                "test document cleanup returned no verification cursor"
            }.use { cursor -> !cursor.moveToFirst() }
        if (absent) return
        SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
    }
    error("test document remains visible after deletion")
}

/** Waits until one provider document contains the exact expected text. */
private fun ContentResolver.awaitDocumentText(document: Uri, expectedText: String) {
    require(expectedText.isNotEmpty()) { "expected document text must not be empty" }
    val expectedBytes = expectedText.toByteArray(Charsets.UTF_8)
    val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
    var observedBytes = ByteArray(0)
    while (SystemClock.uptimeMillis() < deadline) {
        observedBytes =
            checkNotNull(openInputStream(document)) {
                "background-autosave provider returned no input stream"
            }.use { input ->
                input.readBytes()
            }
        if (observedBytes.contentEquals(expectedBytes)) {
            return
        }
        SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
    }
    error(
        "background checkpoint did not save the expected text; " +
            "observed ${observedBytes.size} bytes"
    )
}

/** Waits until the accessibility tree stops changing. */
internal fun Instrumentation.waitForAccessibilityIdle() {
    uiAutomation.waitForIdle(
        TEST_ACCESSIBILITY_QUIET_MILLIS,
        TEST_ACTIVITY_TIMEOUT_MILLIS
    )
}

/** Attempts every fixture cleanup while retaining the original failure and secondary errors. */
internal fun runFixtureCleanup(primaryFailure: Throwable?, vararg actions: () -> Unit) {
    var failure = primaryFailure
    for (action in actions) {
        try {
            action()
        } catch (cleanupFailure: Throwable) {
            val first = failure
            if (first == null) {
                failure = cleanupFailure
            } else if (first !== cleanupFailure) {
                first.addSuppressed(cleanupFailure)
            }
        }
    }
    if (primaryFailure == null) failure?.let { throw it }
}

/** Keeps saved rotation policy distinct from the current sensor-selected display rotation. */
internal data class FixtureRotationState(
    val userRotation: Int,
    val automatic: Boolean,
    val displayRotation: Int,
    val orientation: Int
)

/** Captures rotation before a fixture takes ownership of the display. */
internal fun Instrumentation.captureFixtureRotation(): FixtureRotationState {
    val resolver = targetContext.contentResolver
    val display = checkNotNull(
        targetContext.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    )
    return FixtureRotationState(
        userRotation = Settings.System.getInt(resolver, Settings.System.USER_ROTATION, 0),
        automatic = Settings.System.getInt(
            resolver, Settings.System.ACCELEROMETER_ROTATION, 1
        ) != 0,
        displayRotation = display.rotation,
        orientation = targetContext.resources.configuration.orientation
    )
}

/** Awaits final restored policy and display state before another fixture can launch. */
internal fun Instrumentation.restoreFixtureRotation(expected: FixtureRotationState) {
    val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
    var observed: FixtureRotationState? = null
    var observedPolicy: String? = null
    val frozenPolicy = "lock ${expected.userRotation}"
    val restoredPolicy = if (expected.automatic) "free" else frozenPolicy
    fun readPolicy(): String {
        val reply = readLifecycleShellOutput("wm user-rotation -d 0")
        check(Regex("free|lock [0-3]").matches(reply)) {
            "unexpected WindowManager user-rotation reply"
        }
        observedPolicy = reply
        return reply
    }
    fun restored(): Boolean {
        observed = captureFixtureRotation()
        return readPolicy() == restoredPolicy && observed == expected
    }
    try {
        check(uiAutomation.setRotation(expected.userRotation))
        // Wait for WindowManager's cached user angle before unfreeze can reuse it.
        // The command's mode label comes from settings; lock mode also reads the
        // cached angle. An app may keep a different display orientation meanwhile.
        while (readPolicy() != frozenPolicy) {
            check(SystemClock.uptimeMillis() < deadline) {
                "saved user angle did not reach WindowManager: expected=$frozenPolicy, observed=$observedPolicy"
            }
            SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
        }
        Log.i("BeauTyXTRotationFixture", "saved user angle acknowledged: $observedPolicy")
        if (expected.automatic) check(uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE))
        while (SystemClock.uptimeMillis() < deadline) {
            if (restored()) {
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= TEST_ACCESSIBILITY_QUIET_MILLIS) break
                uiAutomation.waitForIdle(TEST_ACCESSIBILITY_QUIET_MILLIS, remaining)
                val mainIdle = CountDownLatch(1)
                waitForIdle { mainIdle.countDown() }
                check(
                    mainIdle.await(
                        (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0L),
                        TimeUnit.MILLISECONDS
                    )
                ) { "Main did not become idle before rotation restoration deadline" }
                // A queued sensor/configuration change may have arrived during the quiet wait.
                if (restored()) return
            }
            SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
        }
        error("rotation did not settle after restoration: expected=$expected, observed=$observed")
    } finally {
        Log.i(
            "BeauTyXTRotationFixture",
            "restoration expected=$expected, observed=$observed, policy=$observedPolicy"
        )
    }
}

/** Injects one complete Back key without waiting for Compose to become idle. */
private fun Instrumentation.injectBackKey() {
    val downTime = SystemClock.uptimeMillis()
    check(
        uiAutomation.injectInputEvent(
            KeyEvent(
                downTime,
                downTime,
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_BACK,
                0
            ),
            true
        )
    ) {
        "could not inject Back key down"
    }
    check(
        uiAutomation.injectInputEvent(
            KeyEvent(
                downTime,
                SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_BACK,
                0
            ),
            true
        )
    ) {
        "could not inject Back key up"
    }
}

/** Injects one complete hardware-keyboard history shortcut into the focused test editor. */
private fun Instrumentation.injectHistoryShortcut(keyCode: Int, modifiers: Int) {
    require(keyCode == KeyEvent.KEYCODE_Z || keyCode == KeyEvent.KEYCODE_Y) {
        "test history shortcut must be Z or Y"
    }
    val downTime = SystemClock.uptimeMillis()
    for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
        check(
            uiAutomation.injectInputEvent(
                KeyEvent(downTime, SystemClock.uptimeMillis(), action, keyCode, 0, modifiers),
                true
            )
        ) { "could not inject test history shortcut" }
    }
}

/** Waits until the editor window can receive input after an Activity or dialog transition. */
internal fun Instrumentation.waitForActivityWindowFocus(activity: Activity) {
    val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
    val focused = AtomicBoolean()
    while (SystemClock.uptimeMillis() < deadline) {
        runOnMainSync { focused.set(activity.hasWindowFocus()) }
        if (focused.get()) return
        SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
    }
    error("editor window did not regain input focus")
}

/** Waits until the selected Activity reports the expected IME visibility. */
internal fun Instrumentation.waitForImeVisibility(activity: Activity, visible: Boolean) {
    val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
    val observedVisibility = AtomicBoolean()
    while (SystemClock.uptimeMillis() < deadline) {
        runOnMainSync {
            observedVisibility.set(
                activity.window.decorView.rootWindowInsets
                    ?.isVisible(WindowInsets.Type.ime()) == true
            )
        }
        if (observedVisibility.get() == visible) {
            return
        }
        SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
    }
    val caller = Throwable().stackTrace.firstOrNull { it.methodName != "waitForImeVisibility" }
    error("expected IME to become ${if (visible) "visible" else "hidden"} at $caller")
}

/** Waits until the external editor viewport shrinks for its visible IME. */
private fun Instrumentation.waitForImeResize(editorBottomBeforeIme: Int) {
    require(editorBottomBeforeIme > 0) { "editor bottom before IME must be positive" }
    val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
    var currentBottom: Int? = null
    while (SystemClock.uptimeMillis() < deadline) {
        uiAutomation.clearCache()
        val field = uiAutomation.rootInActiveWindow?.findNode { node ->
            node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME && node.isEditable
        }
        currentBottom = field?.bottomInScreen()
        if (currentBottom != null && currentBottom < editorBottomBeforeIme) return
        SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
    }
    error("external editor did not resize for its IME: before=$editorBottomBeforeIme, current=$currentBottom")
}

/** Returns one accessibility node's lower screen edge. */
private fun AccessibilityNodeInfo.bottomInScreen(): Int {
    val bounds = Rect()
    getBoundsInScreen(bounds)
    return bounds.bottom
}

/** Fails when one document Activity has begun or completed an unexpected close. */
private fun requireActiveActivity(activity: Activity, message: String) {
    require(message.isNotBlank()) { "activity failure message must not be blank" }
    check(!activity.isFinishing && !activity.isDestroyed) { message }
}

/** Returns a fresh click target for exact text after pending UI changes settle. */
internal fun Instrumentation.requireActionableText(text: String): AccessibilityNodeInfo {
    waitForAccessibilityIdle()
    uiAutomation.clearCache()
    val textNode = waitForAccessibilityNode("actionable text '$text'") { node ->
        node.text?.toString() == text && node.enabledClickableAncestor() != null
    }
    return checkNotNull(textNode.enabledClickableAncestor()) {
        "accessibility text '$text' lost its enabled clickable ancestor"
    }
}

/** Returns a fresh click target for an exact description after pending UI changes settle. */
internal fun Instrumentation.requireActionableContentDescription(
    description: String
): AccessibilityNodeInfo {
    require(description.isNotBlank()) { "actionable description must not be blank" }
    waitForAccessibilityIdle()
    uiAutomation.clearCache()
    val descriptionNode =
        waitForAccessibilityNode("actionable description '$description'") { node ->
            node.contentDescription?.toString() == description &&
                node.enabledClickableAncestor() != null
        }
    return checkNotNull(descriptionNode.enabledClickableAncestor()) {
        "accessibility description '$description' lost its enabled clickable ancestor"
    }
}

/** Returns a currently visible, enabled click target for this node. */
internal fun AccessibilityNodeInfo.enabledClickableAncestor(): AccessibilityNodeInfo? {
    var actionableNode: AccessibilityNodeInfo? = this
    while (actionableNode != null && !actionableNode.isClickable) {
        actionableNode = actionableNode.parent
    }
    return actionableNode?.takeIf { node -> node.isEnabled && node.isVisibleToUser }
}

/** Returns the caller of an assertion helper for useful test failure reports. */
private fun assertionCaller(): StackTraceElement? = Throwable().stackTrace.firstOrNull { frame ->
    frame.methodName != "assertionCaller" && frame.methodName != "performRequiredClick"
}

/** Performs one required accessibility click. */
internal fun AccessibilityNodeInfo.performRequiredClick() {
    check(performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
        "accessibility node '${text ?: contentDescription}' rejected a click at ${assertionCaller()}"
    }
}

/** Sends one IME command through the current editor's Android input connection. */
private fun Instrumentation.editThroughInputConnection(
    activity: Activity,
    edit: (InputConnection) -> Boolean
) {
    runOnMainSync {
        val editor = checkNotNull(activity.window.decorView.findTextEditorView()) {
            "no active Android text-editor view"
        }
        val connection = checkNotNull(editor.onCreateInputConnection(EditorInfo())) {
            "active editor did not expose an input connection"
        }
        check(edit(connection)) { "input connection rejected the test edit" }
    }
    waitForAccessibilityIdle()
}

/** Finds the active Android view which owns the Compose input connection. */
internal fun View.findTextEditorView(): View? {
    if (onCheckIsTextEditor()) {
        return this
    }
    if (this is ViewGroup) {
        for (childIndex in 0 until childCount) {
            getChildAt(childIndex).findTextEditorView()?.let { editor -> return editor }
        }
    }
    return null
}

/** Waits for the exact visible source text after an input or history command. */
internal fun Instrumentation.waitForEditorText(text: String) {
    waitForAccessibilityNode("source text after an input or history command") { node ->
        node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME &&
            node.text?.toString().orEmpty() == text
    }
}

/** Waits for the active Compose text field. */
internal fun Instrumentation.waitForEditField(): AccessibilityNodeInfo =
    waitForAccessibilityNode("editable text field") { node ->
        node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME && node.isEditable
    }

/** Polls the active accessibility tree for one matching node. */
internal fun Instrumentation.waitForAccessibilityNode(
    description: String,
    predicate: (AccessibilityNodeInfo) -> Boolean
): AccessibilityNodeInfo {
    require(description.isNotBlank()) { "accessibility node description must not be blank" }
    val deadline = SystemClock.uptimeMillis() + TEST_ACTIVITY_TIMEOUT_MILLIS
    while (SystemClock.uptimeMillis() < deadline) {
        uiAutomation.clearCache()
        val root = uiAutomation.rootInActiveWindow
        if (root != null) {
            val match = root.findNode(predicate)
            if (match != null) {
                return match
            }
        }
        SystemClock.sleep(TEST_ACCESSIBILITY_POLL_MILLIS)
    }
    val editField = uiAutomation.rootInActiveWindow?.findNode { node ->
        node.className?.toString() == TEST_EDIT_FIELD_CLASS_NAME && node.isEditable
    }
    val editFieldState =
        editField?.let { node ->
            "; edit field length=${node.text?.length ?: 0}, focused=${node.isFocused}, " +
                "selection=${node.textSelectionStart}..${node.textSelectionEnd}"
        }.orEmpty()
    error(
        "accessibility node '$description' did not appear before the timeout$editFieldState"
    )
}

/** Searches one accessibility subtree without recursion. */
internal fun AccessibilityNodeInfo.findNode(
    predicate: (AccessibilityNodeInfo) -> Boolean
): AccessibilityNodeInfo? {
    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.add(this)
    while (pending.isNotEmpty()) {
        val node = pending.removeFirst()
        if (predicate(node)) {
            return node
        }
        repeat(node.childCount) { childIndex ->
            node.getChild(childIndex)?.let(pending::addLast)
        }
    }
    return null
}
