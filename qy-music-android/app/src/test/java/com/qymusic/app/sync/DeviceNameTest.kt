package com.qymusic.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceNameTest {
  @Test
  fun normalizesWhitespaceAndControls() {
    assertEquals("客厅 平板", normalizeDeviceName("  客厅 \n 平板  "))
  }

  @Test
  fun rejectsBlankAndLongNames() {
    assertNull(normalizeDeviceName(" \n\t "))
    assertNull(normalizeDeviceName("我".repeat(41)))
  }
}
