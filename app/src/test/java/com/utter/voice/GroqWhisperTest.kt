package com.utter.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GroqWhisperTest {

    @Test fun wavHeaderIsValid() {
        val pcm = shortArrayOf(0, 1000, -1000, 32767, -32768)
        val wav = GroqWhisper.wav(pcm, 16000)
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(44 + pcm.size * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(36 + pcm.size * 2, b.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertEquals(1, b.getShort(22).toInt())        // mono
        assertEquals(16000, b.getInt(24))              // sample rate
        assertEquals(16, b.getShort(34).toInt())       // bits
        assertEquals("data", String(wav, 36, 4))
        assertEquals(pcm.size * 2, b.getInt(40))
        assertEquals(-32768, b.getShort(44 + 8).toInt())
    }

    @Test fun multipartBodyHasFieldsAndFile() {
        val body = GroqWhisper.multipart("XYZ", mapOf("model" to "whisper-large-v3-turbo", "language" to "ro"),
            "file", "audio.wav", "audio/wav", byteArrayOf(1, 2, 3))
        val text = String(body, Charsets.ISO_8859_1)
        assertTrue(text.startsWith("--XYZ\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-large-v3-turbo\r\n"))
        assertTrue(text.contains("name=\"language\"\r\n\r\nro\r\n"))
        assertTrue(text.contains("name=\"file\"; filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\n\u0001\u0002\u0003\r\n"))
        assertTrue(text.endsWith("--XYZ--\r\n"))
    }

    @Test fun parsesResponse() {
        assertEquals("Bună, ce faci?", GroqWhisper.parseText("""{"text":" Bună, ce faci? ","x_groq":{"id":"1"}}"""))
        assertEquals("", GroqWhisper.parseText("""{}"""))
    }
}
