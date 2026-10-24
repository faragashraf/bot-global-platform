package com.enpo.connect.app.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EnpoArtworkSamplingTests {
    @Test
    fun actualArtworkDimensionsStayWithinOneMiBAtTheMinimalSample() {
        val cases = listOf(
            ArtworkCase(width = 852, height = 1846, bytesPerPixel = 2, expectedSample = 2),
            ArtworkCase(width = 1520, height = 440, bytesPerPixel = 4, expectedSample = 2),
            ArtworkCase(width = 1520, height = 440, bytesPerPixel = 4, expectedSample = 2),
            ArtworkCase(width = 1431, height = 1099, bytesPerPixel = 4, expectedSample = 4),
            ArtworkCase(width = 1355, height = 1161, bytesPerPixel = 4, expectedSample = 4),
        )

        cases.forEach { case ->
            val sample = enpoArtworkSampleSize(
                width = case.width,
                height = case.height,
                bytesPerPixel = case.bytesPerPixel,
                budgetBytes = OneMiB,
            )
            assertEquals(case.expectedSample, sample)
            assertFits(case, sample, OneMiB)
            assertDoesNotFit(case, sample / 2, OneMiB)
        }
    }

    @Test
    fun alphaBudgetRequiresMoreSamplingThanOpaqueBudgetForTheSplashDimensions() {
        assertEquals(2, enpoArtworkSampleSize(852, 1846, bytesPerPixel = 2, OneMiB))
        assertEquals(4, enpoArtworkSampleSize(852, 1846, bytesPerPixel = 4, OneMiB))
    }

    @Test
    fun oddDimensionsUseCeilingAndHonorTheExactBudgetBoundary() {
        assertEquals(2, enpoArtworkSampleSize(5, 5, bytesPerPixel = 4, budgetBytes = 36))
        assertEquals(4, enpoArtworkSampleSize(5, 5, bytesPerPixel = 4, budgetBytes = 35))
    }

    @Test
    fun sampleOneIsKeptWhenTheFullDecodeExactlyFits() {
        assertEquals(1, enpoArtworkSampleSize(16, 16, bytesPerPixel = 4, budgetBytes = 1024))
    }

    @Test
    fun hugeInputsUseLongArithmeticAndStillReturnTheMinimalPowerOfTwo() {
        val sample = enpoArtworkSampleSize(
            width = Int.MAX_VALUE,
            height = Int.MAX_VALUE,
            bytesPerPixel = Int.MAX_VALUE,
            budgetBytes = Long.MAX_VALUE,
        )

        assertEquals(32_768, sample)
        assertTrue(sample > 0 && sample and (sample - 1) == 0)
    }

    @Test
    fun invalidOrUnrepresentableInputsFailInsteadOfOverflowing() {
        assertFailsWith<IllegalArgumentException> {
            enpoArtworkSampleSize(0, 1, bytesPerPixel = 4, budgetBytes = 4)
        }
        assertFailsWith<IllegalArgumentException> {
            enpoArtworkSampleSize(1, -1, bytesPerPixel = 4, budgetBytes = 4)
        }
        assertFailsWith<IllegalArgumentException> {
            enpoArtworkSampleSize(1, 1, bytesPerPixel = 0, budgetBytes = 4)
        }
        assertFailsWith<IllegalArgumentException> {
            enpoArtworkSampleSize(1, 1, bytesPerPixel = 4, budgetBytes = 3)
        }
        assertFailsWith<IllegalArgumentException> {
            enpoArtworkSampleSize(Int.MAX_VALUE, Int.MAX_VALUE, bytesPerPixel = 1, budgetBytes = 1)
        }
    }

    private fun assertFits(case: ArtworkCase, sample: Int, budgetBytes: Long) {
        assertTrue(decodedBytes(case, sample) <= budgetBytes)
    }

    private fun assertDoesNotFit(case: ArtworkCase, sample: Int, budgetBytes: Long) {
        assertTrue(sample > 0)
        assertTrue(decodedBytes(case, sample) > budgetBytes)
    }

    private fun decodedBytes(case: ArtworkCase, sample: Int): Long {
        val width = (case.width.toLong() + sample - 1L) / sample
        val height = (case.height.toLong() + sample - 1L) / sample
        return width * height * case.bytesPerPixel
    }

    private data class ArtworkCase(
        val width: Int,
        val height: Int,
        val bytesPerPixel: Int,
        val expectedSample: Int,
    )

    private companion object {
        const val OneMiB = 1L * 1024L * 1024L
    }
}
