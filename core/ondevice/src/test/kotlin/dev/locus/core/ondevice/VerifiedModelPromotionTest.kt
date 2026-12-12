package dev.locus.core.ondevice

import java.io.File
import java.nio.file.Files
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VerifiedModelPromotionTest {
    @Test
    fun verifiedPartialIsPromotedBeforeMarkerIsWritten() {
        val root = Files.createTempDirectory("locus-model-promotion").toFile()
        try {
            val part = File(root, "model.part").apply { writeText("verified bytes") }
            val destination = File(root, "models/model.bin")
            destination.parentFile!!.mkdirs()
            val marker = File(root, "models/model.verified")

            promoteVerifiedModel(part, destination, marker, "abc123")

            assertFalse(part.exists())
            assertEquals("verified bytes", destination.readText())
            assertEquals("abc123", marker.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedRenameDoesNotWriteVerifiedMarker() {
        val root = Files.createTempDirectory("locus-model-promotion-failure").toFile()
        try {
            val part = File(root, "model.part").apply { writeText("verified bytes") }
            val destination = File(root, "missing-parent/model.bin")
            val marker = File(root, "missing-parent/model.verified")

            assertFailsWith<java.io.IOException> {
                promoteVerifiedModel(part, destination, marker, "abc123")
            }

            assertTrue(part.exists())
            assertFalse(destination.exists())
            assertFalse(marker.exists())
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun startupDoesNotTrustMarkerForAnotherCatalogChecksum() {
        val root = Files.createTempDirectory("locus-model-marker").toFile()
        try {
            val file = File(root, "model.bin").apply { writeBytes(ByteArray(16)) }
            val marker = File(root, "model.verified").apply { writeText("old-checksum") }

            assertFalse(hasVerifiedModelFile(file, marker, 16, "expected-checksum"))
            marker.writeText("expected-checksum")
            assertTrue(hasVerifiedModelFile(file, marker, 16, "expected-checksum"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun startupRejectsWrongSizedFileEvenWhenMarkerMatches() {
        val root = Files.createTempDirectory("locus-model-size").toFile()
        try {
            val file = File(root, "model.bin").apply { writeBytes(ByteArray(15)) }
            val marker = File(root, "model.verified").apply { writeText("expected-checksum") }

            assertFalse(hasVerifiedModelFile(file, marker, 16, "expected-checksum"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun startupRejectsMissingOrUnreadableMarker() {
        val root = Files.createTempDirectory("locus-model-missing-marker").toFile()
        try {
            val file = File(root, "model.bin").apply { writeBytes(ByteArray(16)) }
            val marker = File(root, "model.verified")

            assertFalse(hasVerifiedModelFile(file, marker, 16, "expected-checksum"))
        } finally {
            root.deleteRecursively()
        }
    }
}
