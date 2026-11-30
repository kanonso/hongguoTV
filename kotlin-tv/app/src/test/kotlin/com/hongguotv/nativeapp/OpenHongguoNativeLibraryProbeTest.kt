package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenHongguoNativeLibraryProbeTest {
    @Test
    fun successfulLinkerLoadMarksRuntimeAvailableWithoutExtractedFileCheck() {
        assertNull(probeOpenHongguoNativeLibrary { /* linker load succeeded */ })
    }

    @Test
    fun linkerFailureIsPreservedForDiagnostics() {
        val failure = UnsatisfiedLinkError("wrong ELF class")
        assertEquals(failure, probeOpenHongguoNativeLibrary { throw failure })
    }
}
