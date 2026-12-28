package WordSpire.helpers;

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

import WordSpire.helpers.WordAudioDecoder.PcmData;
import static WordSpire.helpers.WordAudioDecoder.BUFFER_BYTES;
import static WordSpire.helpers.WordAudioDecoder.MAX_PCM_BYTES;
import static WordSpire.helpers.WordAudioDecoder.checkCancelled;

/** Integer PCM, including WAVE_FORMAT_EXTENSIBLE files that Java 8 may reject. */
final class WaveWordDecoder {
    private static final int WAVE = 0x57415645;
    private static final int WAVE_FORMAT = 0x666d7420;
    private static final int WAVE_DATA = 0x64617461;
    private static final byte[] WAVE_PCM_SUBFORMAT = {
        1, 0, 0, 0, 0, 0, 0x10, 0, (byte) 0x80, 0, 0, (byte) 0xaa, 0, 0x38, (byte) 0x9b, 0x71
    };

    private WaveWordDecoder() {
    }

    static void decode(RandomAccessFile source, long end, BooleanSupplier cancelled, PcmData pcm)
            throws IOException {
        long start = source.getFilePointer();
        source.readInt();
        long riffEnd = start + 8 + readUnsignedIntLE(source);
        if (riffEnd > end || riffEnd < start + 12 || source.readInt() != WAVE) {
            throw new IOException("Invalid RIFF WAVE header");
        }
        int frameSize = 0;
        int sampleBytes = 0;
        while (source.getFilePointer() + 8 <= riffEnd) {
            checkCancelled(cancelled);
            int chunk = source.readInt();
            long size = readUnsignedIntLE(source);
            long next = source.getFilePointer() + size + (size & 1);
            if (next > riffEnd) {
                throw new EOFException("Truncated WAV chunk");
            }
            if (chunk == WAVE_FORMAT) {
                if (size < 16 || frameSize != 0) {
                    throw new IOException("Invalid WAV format chunk");
                }
                int encoding = readUnsignedShortLE(source);
                int channels = readUnsignedShortLE(source);
                long rate = readUnsignedIntLE(source);
                long byteRate = readUnsignedIntLE(source);
                frameSize = readUnsignedShortLE(source);
                int bits = readUnsignedShortLE(source);
                if (encoding == 0xfffe && size >= 40) {
                    int extensionSize = readUnsignedShortLE(source);
                    int validBits = readUnsignedShortLE(source);
                    source.readInt(); // Channel mask.
                    byte[] subformat = new byte[16];
                    source.readFully(subformat);
                    if (extensionSize >= 22 && extensionSize <= size - 18 && validBits > 0 && validBits <= bits
                            && Arrays.equals(subformat, WAVE_PCM_SUBFORMAT)) {
                        encoding = 1;
                    }
                }
                sampleBytes = bits / 8;
                if (encoding != 1 || bits % 8 != 0 || sampleBytes < 1 || sampleBytes > 4
                        || frameSize != sampleBytes * channels || byteRate != rate * frameSize
                        || rate > Integer.MAX_VALUE) {
                    throw new IOException("Invalid or unsupported PCM WAV format");
                }
                pcm.setFormat((int) rate, channels);
            } else if (chunk == WAVE_DATA) {
                if (frameSize == 0 || size == 0 || size % frameSize != 0) {
                    throw new IOException("Invalid PCM WAV data size");
                }
                if (size / sampleBytes * 2 > MAX_PCM_BYTES) {
                    throw new IOException("Decoded word audio exceeds 16 MiB");
                }
                copyWaveSamples(source, (int) size, sampleBytes, cancelled, pcm);
                return;
            }
            source.seek(next);
        }
        throw new IOException("Missing PCM WAV data");
    }

    private static void copyWaveSamples(RandomAccessFile source, int remaining, int sampleBytes,
            BooleanSupplier cancelled, PcmData pcm) throws IOException {
        int bufferSize = BUFFER_BYTES / sampleBytes * sampleBytes;
        byte[] input = new byte[bufferSize];
        byte[] output = new byte[bufferSize / sampleBytes * 2];
        while (remaining > 0) {
            checkCancelled(cancelled);
            int length = Math.min(remaining, bufferSize);
            source.readFully(input, 0, length);
            if (sampleBytes == 2) {
                pcm.append(input, length);
            } else {
                int offset = 0;
                for (int i = 0; i < length; i += sampleBytes) {
                    if (sampleBytes == 1) {
                        output[offset++] = 0;
                        output[offset++] = (byte) (input[i] ^ 0x80);
                    } else {
                        output[offset++] = input[i + sampleBytes - 2];
                        output[offset++] = input[i + sampleBytes - 1];
                    }
                }
                pcm.append(output, offset);
            }
            remaining -= length;
        }
    }

    private static int readUnsignedShortLE(RandomAccessFile source) throws IOException {
        return Short.reverseBytes(source.readShort()) & 0xffff;
    }

    private static long readUnsignedIntLE(RandomAccessFile source) throws IOException {
        return Integer.toUnsignedLong(Integer.reverseBytes(source.readInt()));
    }
}
