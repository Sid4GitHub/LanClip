package com.lanclip.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lanclip.app.ui.ConnectionStatus
import com.lanclip.app.ui.LanClipScreen
import com.lanclip.app.ui.LanClipUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LanClipScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private var refreshes = 0

    private fun show(state: LanClipUiState) = compose.setContent {
        MaterialTheme {
            LanClipScreen(
                uiState = state,
                hasCameraPermission = false,
                permissionDenied = false,
                onOpenCamera = {},
                onOpenQrScan = {},
                onCloseCamera = {},
                onCameraInteraction = {},
                onToggleFlash = {},
                onCapture = {},
                onToggleCropCamera = {},
                onToggleCropGallery = {},
                onToggleHideFromScreenshots = {},
                onConfirmCrop = {},
                onCancelCrop = {},
                onQrDecoded = {},
                onQrInvalid = {},
                onRefreshStatus = { refreshes++ },
                onUnpair = {},
            )
        }
    }

    @Test
    fun anUnverifiedPcIsNotShownAsUnpaired() {
        show(LanClipUiState(status = ConnectionStatus.SessionExpired("PC")))
        compose.onNodeWithText("An answer came back", substring = true).assertIsDisplayed()
    }

    @Test
    fun refreshAsksForTheStatusAgain() {
        show(LanClipUiState(status = ConnectionStatus.Unreachable("PC", "Timeout")))
        compose.onNodeWithContentDescription("Refresh connection").performClick()
        assertEquals(1, refreshes)
    }

    @Test
    fun anUnreachablePcOffersReconnectInsteadOfANewPairing() {
        show(LanClipUiState(status = ConnectionStatus.Unreachable("PC", "Timeout")))
        compose.onNodeWithText("Scan Pairing QR").assertDoesNotExist()
        compose.onNodeWithText("Reconnect").performClick()
        assertEquals(1, refreshes)
    }

    @Test
    fun anUnpairedPhoneOffersTheScanner() {
        show(LanClipUiState(status = ConnectionStatus.Unpaired))
        compose.onNodeWithText("Scan Pairing QR").assertIsDisplayed()
        compose.onNodeWithText("Reconnect").assertDoesNotExist()
    }
}
