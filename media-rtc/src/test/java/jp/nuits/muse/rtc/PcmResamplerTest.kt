package jp.nuits.muse.rtc

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class PcmResamplerTest {
    private fun pcm(vararg samples: Int) = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        .apply { samples.forEach { putShort(it.toShort()) } }.array()

    @Test fun impulseMatchesVoiceAudioAcrossOddBoundaries() {
        // voice_audio.Pcm48To24.feed, one 32000 sample followed by 63 zeros.
        val expected = pcm(-1, 4, -5, -4, 33, -88, 171, -278, 394, -496, 553, -520, 329, 169,
            -1535, 13222, 5757, -2744, 1711, -1087, 646, -327, 108, 26, -92, 108, -92, 64, -35, 13, -3, 0)
        val converter = Pcm48To24Downsampler()
        assertArrayEquals(byteArrayOf(), converter.feed(pcm(32000)))
        assertArrayEquals(expected, converter.feed(ByteArray(42)) + converter.feed(ByteArray(84)))
        assertThrows(IllegalArgumentException::class.java) { converter.feed(byteArrayOf(0)) }
    }

    @Test fun speechPassesWhileUltrasonicInputDoesNotFoldBack() {
        fun peak(hz: Int): Int {
            val wave = pcm(*IntArray(960) { (16000 * sin(2 * PI * hz * it / 48000)).toInt() })
            val output = ByteBuffer.wrap(Pcm48To24Downsampler().feed(wave)).order(ByteOrder.LITTLE_ENDIAN)
            return (32 until 480).maxOf { kotlin.math.abs(output.getShort(it * 2).toInt()) }
        }
        assertTrue(peak(1000) > 15500)
        assertTrue(peak(18000) < 20)
    }
}
