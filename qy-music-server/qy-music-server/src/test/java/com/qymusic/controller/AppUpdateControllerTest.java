package com.qymusic.controller;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppUpdateControllerTest {

    @Test
    void explicitAndroidHeaderUsesAndroidManifest() {
        assertTrue(AppUpdateController.isAndroidClient("android", null));
    }

    @Test
    void explicitDesktopHeaderUsesDesktopManifest() {
        assertFalse(AppUpdateController.isAndroidClient("desktop", "okhttp/4.12.0"));
    }

    @Test
    void legacyAndroidOkHttpUsesAndroidManifest() {
        assertTrue(AppUpdateController.isAndroidClient(null, "okhttp/4.12.0"));
    }

    @Test
    void desktopUserAgentUsesDesktopManifest() {
        assertFalse(AppUpdateController.isAndroidClient(null, "reqwest/0.12"));
    }
}
