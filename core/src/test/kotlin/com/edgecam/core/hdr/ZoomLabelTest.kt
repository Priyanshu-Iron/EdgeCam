package com.edgecam.core.hdr

import kotlin.test.Test
import kotlin.test.assertEquals

class ZoomLabelTest {
    @Test
    fun ultraWide() = assertEquals("0.7x", ZoomLabel.label(2.31f, 5.233f, 5.56f, 8.224f))

    @Test
    fun reference() = assertEquals("1x", ZoomLabel.label(5.56f, 8.224f, 5.56f, 8.224f))

    @Test
    fun nearIntegerSnaps() = assertEquals("2x", ZoomLabel.label(2.04f, 1f, 1f, 1f))

    @Test
    fun otherwiseOneDecimal() = assertEquals("2.5x", ZoomLabel.label(2.5f, 1f, 1f, 1f))
}
