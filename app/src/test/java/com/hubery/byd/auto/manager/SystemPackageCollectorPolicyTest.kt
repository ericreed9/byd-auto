package com.hubery.byd.auto.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.hubery.byd.auto.manager.SystemPackageCollectorPolicy.Kind

class SystemPackageCollectorPolicyTest {

    private val policy = SystemPackageCollectorPolicy

    @Test
    fun `parses package path lines and ignores invalid entries`() {
        val output = listOf(
            "package:/system/priv-app/DiCarServer/DiCarServer.apk=com.byd.car.server",
            "package:/system/app/CarSetting/CarSetting.apk=com.dilink.carsetting",
            "package:/data/app/com.example/base.apk=com.example",
            "package:/system/framework/framework-res.apk=android",
            "garbage line",
            "package:/system/priv-app/DiCarServer/DiCarServer.apk=com.byd.car.server"
        ).joinToString("\n")

        val entries = policy.parsePackageList(output)
        assertEquals(4, entries.size)
        assertEquals("com.byd.car.server", entries[0].packageName)
        assertEquals("DiCarServer.apk", entries[0].fileName)
        assertEquals("CarSetting.apk", entries[1].fileName)
        assertTrue(entries.all { it.kind == SystemPackageCollectorPolicy.Kind.APK })
    }

    @Test
    fun `parses find output by kind with extension checks and dedup`() {
        val soOutput = listOf(
            "/vendor/lib64/hw/auto.default.so",
            "/vendor/lib64/libbydauto.so",
            "/system/lib64/libfoo.so",
            "/system/lib64/not_a_lib.so.txt",
            "warning: something",
            "/vendor/lib64/libbydauto.so"
        ).joinToString("\n")
        val soEntries = policy.parseFileList(soOutput, SystemPackageCollectorPolicy.Kind.SO)
        assertEquals(3, soEntries.size)
        assertEquals("/vendor/lib64/hw/auto.default.so", soEntries[0].path)

        val jarOutput = "/system/framework/bydservice.jar\n/system/framework/services.jar\n"
        val jarEntries = policy.parseFileList(jarOutput, SystemPackageCollectorPolicy.Kind.JAR)
        assertEquals(2, jarEntries.size)

        val xmlOutput = "/system/etc/permissions/byd.xml\n/vendor/etc/audio_policy_configuration.xml\n"
        val xmlEntries = policy.parseFileList(xmlOutput, SystemPackageCollectorPolicy.Kind.XML)
        assertEquals(2, xmlEntries.size)

        val propOutput = "/system/build.prop\n/vendor/not-build.prop\n/odm/build.prop\n"
        val propEntries = policy.parseFileList(propOutput, SystemPackageCollectorPolicy.Kind.PROP)
        assertEquals(2, propEntries.size)
        assertTrue(propEntries.all { it.kind == SystemPackageCollectorPolicy.Kind.PROP })
    }

    @Test
    fun `filters by byd package path keywords and key config files`() {
        fun apk(pkg: String, path: String) =
            SystemPackageCollectorPolicy.Entry(SystemPackageCollectorPolicy.Kind.APK, path, pkg)
        fun file(kind: SystemPackageCollectorPolicy.Kind, path: String) =
            SystemPackageCollectorPolicy.Entry(kind, path)

        assertTrue(policy.isBydRelated(apk("com.byd.car.server", "/system/priv-app/DiCarServer/DiCarServer.apk")))
        assertTrue(policy.isBydRelated(apk("com.example.carservice", "/system/app/CarSetting/CarSetting.apk")))
        assertTrue(policy.isBydRelated(apk("com.dilink.launcher", "/system/app/Launcher/Launcher.apk")))
        assertFalse(policy.isBydRelated(apk("com.tencent.qqmusic", "/system/app/QQMusic/QQMusic.apk")))

        assertTrue(policy.isBydRelated(file(Kind.SO, "/vendor/lib64/libbydauto.so")))
        assertTrue(policy.isBydRelated(file(Kind.SO, "/vendor/lib64/hw/auto.default.so")))
        assertTrue(policy.isBydRelated(file(Kind.SO, "/system/lib64/android.hardware.automotive.vehicle@V1.0-java.so")))
        assertFalse(policy.isBydRelated(file(Kind.SO, "/system/lib64/libcamera2ndk.so")))

        assertTrue(policy.isBydRelated(file(Kind.JAR, "/system/framework/bydservice.jar")))
        assertTrue(policy.isBydRelated(file(Kind.JAR, "/system/framework/framework.jar")))
        assertTrue(policy.isBydRelated(file(Kind.JAR, "/system/framework/services.jar")))
        assertFalse(policy.isBydRelated(file(Kind.JAR, "/system/framework/mms-common.jar")))

        assertTrue(policy.isBydRelated(file(Kind.XML, "/system/etc/permissions/privapp-permissions-platform.xml")))
        assertTrue(policy.isBydRelated(file(Kind.XML, "/system/etc/sysconfig/framework-sysconfig.xml")))
        assertTrue(policy.isBydRelated(file(Kind.XML, "/vendor/etc/automotive/vehicle_config.xml")))
        assertFalse(policy.isBydRelated(file(Kind.XML, "/system/etc/audio_effects.xml")))

        assertFalse(policy.isBydRelated(file(Kind.PROP, "/system/build.prop")))
    }

    @Test
    fun `parses available bytes from df output defensively`() {
        val output = listOf(
            "Filesystem     1K-blocks     Used Available Use% Mounted on",
            "/dev/fuse      116122880 47896512  68226368  42% /storage/emulated"
        ).joinToString("\n")
        assertEquals(68226368L * 1024L, policy.parseAvailableBytes(output))

        assertEquals(null, policy.parseAvailableBytes(""))
        assertEquals(null, policy.parseAvailableBytes("garbage output"))
        assertEquals(0L, policy.parseAvailableBytes("/dev/fuse 100 100 0 100% /storage/emulated"))
    }

    @Test
    fun `unique file names preserve extension avoid collisions and sanitize characters`() {
        val used = mutableSetOf<String>()
        val a = SystemPackageCollectorPolicy.Entry(Kind.APK, "/system/app/App One/App One.apk", "com.byd.a")
        val b = SystemPackageCollectorPolicy.Entry(Kind.APK, "/vendor/app/App One/App One.apk", "com.byd.a")
        val c = SystemPackageCollectorPolicy.Entry(Kind.APK, "/product/app/App One/App One.apk", "com.byd.b")

        assertEquals("App_One.apk", policy.uniqueFileName(a, used))
        assertEquals("App_One_com.byd.a.apk", policy.uniqueFileName(b, used))
        assertTrue(policy.uniqueFileName(c, used).startsWith("App_One_com.byd.b"))
        assertEquals(3, used.size)

        val propSystem = SystemPackageCollectorPolicy.Entry(Kind.PROP, "/system/build.prop")
        val propVendor = SystemPackageCollectorPolicy.Entry(Kind.PROP, "/vendor/build.prop")
        assertEquals("build.prop", policy.uniqueFileName(propSystem, used))
        assertEquals("build_vendor.prop", policy.uniqueFileName(propVendor, used))

        val soA = SystemPackageCollectorPolicy.Entry(Kind.SO, "/system/lib64/libfoo.so")
        val soB = SystemPackageCollectorPolicy.Entry(Kind.SO, "/vendor/lib64/libfoo.so")
        assertEquals("libfoo.so", policy.uniqueFileName(soA, used))
        assertEquals("libfoo_vendor.so", policy.uniqueFileName(soB, used))
    }
}
