package com.jjrpf.grovemobile.app

import android.Manifest
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Regression tests for the chat attach sheet and launching file/camera intents on [AppActivity].
 * [AppActivity] is a FragmentActivity (for BiometricPrompt); with older androidx.fragment (<1.3),
 * ActivityResultRegistry request codes (>16 bits) threw IllegalArgumentException when launching
 * the file picker or permission prompt (GH-21).
 */
@RunWith(RobolectricTestRunner::class)
class AttachUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun appActivityLaunchesFilePickerWithoutRequestCodeCrash() {
        val activity = Robolectric.buildActivity(AppActivity::class.java).create().get()
        val launcher = activity.activityResultRegistry.register(
            "test-pick",
            ActivityResultContracts.GetMultipleContents(),
        ) {}
        launcher.launch("*/*")

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull(started)
        assertEquals(Intent.ACTION_GET_CONTENT, started!!.action)
        assertEquals("*/*", started.type)
        assertTrue(started.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
    }

    @Test fun appActivityLaunchesCameraPermissionWithoutRequestCodeCrash() {
        val activity = Robolectric.buildActivity(AppActivity::class.java).create().get()
        val launcher = activity.activityResultRegistry.register(
            "test-camera-perm",
            ActivityResultContracts.RequestPermission(),
        ) {}
        launcher.launch(Manifest.permission.CAMERA)

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull(started)
    }

    @Test fun attachSheetOpensAndDispatchesActions() {
        var tookPhoto = false
        var choseFiles = false
        compose.setContent {
            GroveTheme {
                AttachSheet(
                    onTakePhoto = { tookPhoto = true },
                    onChooseFiles = { choseFiles = true },
                    onClose = {},
                )
            }
        }
        compose.onNodeWithText("Attach").assertExists()
        compose.onNodeWithText("Take a photo").assertExists()
        compose.onNodeWithText("Choose photos or files").assertExists()

        // ModalBottomSheet renders in a separate Dialog window, so trigger OnClick directly under Robolectric.
        compose.onNodeWithText("Choose photos or files").performSemanticsAction(SemanticsActions.OnClick)
        assertTrue(choseFiles)

        compose.onNodeWithText("Take a photo").performSemanticsAction(SemanticsActions.OnClick)
        assertTrue(tookPhoto)
    }
}
