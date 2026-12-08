package com.phone.adb;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SystemDialogGuardTest {

    @Test
    void android9InstallerIsPermissionDialog() {
        assertTrue(SystemDialogGuard.isPermissionDialogPackage("com.android.packageinstaller"));
    }

    @Test
    void android10PermissionControllerIsDialog() {
        assertTrue(SystemDialogGuard.isPermissionDialogPackage("com.android.permissioncontroller"));
    }

    @Test
    void douyinIsNotPermissionDialog() {
        assertFalse(SystemDialogGuard.isPermissionDialogPackage("com.ss.android.ugc.aweme"));
    }

    @Test
    void nullPackageIsNotDialog() {
        assertFalse(SystemDialogGuard.isPermissionDialogPackage(null));
    }
}
