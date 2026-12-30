package com.hubery.byd.auto.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleDebugCatalogTest {

    @Test
    fun catalogCoversAllSdkControlCommands() {
        val commands = VehicleDebugCatalog.commands
        assertEquals(16, commands.size)
        assertEquals(commands.size, commands.map { it.id }.toSet().size)

        val counts = commands.groupingBy { it.group }.eachCount()
        assertEquals(13, counts[DebugGroup.AC])
        assertEquals(3, counts[DebugGroup.BODYWORK])
        assertEquals(null, counts[DebugGroup.DOOR_LOCK])
        assertEquals(null, counts[DebugGroup.SETTING])
    }

    @Test
    fun everyParameterHasValidDefault() {
        VehicleDebugCatalog.commands.forEach { command ->
            val defaults = VehicleDebugCatalog.defaultParams(command.params)
            assertEquals(command.params.size, defaults.size)
            command.params.forEachIndexed { index, param ->
                val value = defaults[index]
                when (param) {
                    is DebugParam.Choice -> {
                        assertTrue("${command.id} choice is empty", param.options.isNotEmpty())
                        assertTrue(param.defaultIndex in param.options.indices)
                        assertTrue(param.options.any { it.value == value })
                    }
                    is DebugParam.Number -> {
                        assertTrue("${command.id} range invalid", param.minValue <= param.maxValue)
                        assertTrue("${command.id} default out of range", value in param.minValue..param.maxValue)
                    }
                }
                val text = VehicleDebugCatalog.describeParams(command, defaults)
                assertTrue("${command.id} params should be described", text.isNotBlank())
            }
            if (command.params.isEmpty()) {
                assertEquals("", VehicleDebugCatalog.describeParams(command, defaults))
            }
        }
    }

    @Test
    fun commandsWithReadbackHaveVerifyAndBodyCommandsDoNot() {
        val body = VehicleDebugCatalog.commands.filter { it.group == DebugGroup.BODYWORK }
        assertTrue(body.all { it.verify == null })
        val verifiable = VehicleDebugCatalog.commands.filter { it.verify != null }
        assertEquals(13, verifiable.size)
    }
}
