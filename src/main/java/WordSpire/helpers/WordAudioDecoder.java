package WordSpire.helpers;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.JavaLayerException;
import javazoom.jl.decoder.MP3Decoder;
import javazoom.jl.decoder.OutputBuffer;
import net.sourceforge.jaad.SampleBuffer;
import net.sourceforge.jaad.aac.Decoder;
import net.sourceforge.jaad.aac.Receiver;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

final class WordAudioDecoder {
    private static final int MAX_FILE_BYTES = 32 * 1024 * 1024;
    static final int MAX_PCM_BYTES = 16 * 1024 * 1024;
    static final int BUFFER_BYTES = 8192;
    private static final int RIFF = 0x52494646;
    private static final int OGG = 0x4f676753;

    private WordAudioDecoder() {
    }

    static AudioInputStream decode(File file, BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        try (RandomAccessFile source = new RandomAccessFile(file, "r")) {
            long end = source.length();
            if (end < 4 || end > MAX_FILE_BYTES) {
                throw new IOException("Word audio is empty, too short, or larger than 32 MiB");
            }

            int signature = source.readInt();
            while (signature >>> 8 == 0x494433) { // ID3v2 can precede MP3 or ADTS.
                checkCancelled(cancelled);
                int version = signature & 0xff;
                int revision = source.readUnsignedByte();
                int flags = source.readUnsignedByte();
                int tagSize = 0;
                for (int i = 0; i < 4; i++) {
                    int sizeByte = source.readUnsignedByte();
                    if (sizeByte > 127) {
                        throw new IOException("Invalid ID3 size");
                    }
                    tagSize = (tagSize << 7) | sizeByte;
                }
                long next = source.getFilePointer() + tagSize;
                if (version == 4 && (flags & 0x10) != 0) {
                    next += 10;
                }
                if (version < 2 || version > 4 || revision == 255 || next > end - 4) {
                    throw new IOException("Invalid or empty ID3-tagged audio");
                }
                source.seek(next);
                signature = source.readInt();
            }

            long start = source.getFilePointer() - 4;
            source.seek(start);
            PcmData pcm = new PcmData();
            if (signature == RIFF) {
                WaveWordDecoder.decode(source, end, cancelled, pcm);
            } else if (signature == OGG) {
                VorbisWordDecoder.decode(audioInput(source, end - start, cancelled), cancelled, pcm);
            } else if (isAdts(signature >>> 16)) {
                decodeAdts(audioInput(source, end - start, cancelled), cancelled, pcm);
            } else if (isMp3(signature)) {
                // Exclude ID3v1 from the MPEG frame stream so JLayer sees a clean end.
                if (end - start >= 128) {
                    source.seek(end - 128);
                    if (source.readInt() >>> 8 == 0x544147) {
                        end -= 128;
                    }
                    source.seek(start);
                }
                // A trailing NUL or newline makes JLayer discard the last *complete* frame.
                // Only trim it on retry: that same byte may also be part of a valid frame.
                if (decodeMp3(audioInput(source, end - start, cancelled), cancelled, pcm) != end - start) {
                    source.seek(end - 1);
                    int last = source.readUnsignedByte();
                    source.seek(start);
                    pcm = new PcmData();
                    long trimmed = end - start - 1;
                    if ((last != 0 && last != '\n' && last != '\r')
                            || decodeMp3(audioInput(source, trimmed, cancelled), cancelled, pcm) != trimmed) {
                        throw new IOException("Truncated or invalid MP3 frame stream");
                    }
                }
            } else {
                throw new IOException("Unsupported word audio format");
            }
            checkCancelled(cancelled);
            return pcm.openStream();
        } catch (CancellationException e) {
            throw e;
        } catch (EOFException e) {
            if (e.getMessage() != null) {
                throw e;
            }
            throw new IOException("Truncated word audio", e);
        } catch (JavaLayerException | RuntimeException e) {
            throw new IOException("Invalid word audio", e);
        }
    }

    private static boolean isMp3(int header) {
        int bitrate = (header >>> 12) & 15;
        return (header & 0xffe60000) == 0xffe20000
                && ((header >>> 19) & 3) != 1 && ((header >>> 10) & 3) != 3
                && bitrate > 0 && bitrate < 15;
    }

    private static long decodeMp3(InputStream input, BooleanSupplier cancelled, PcmData pcm)
            throws IOException, JavaLayerException {
        Bitstream bits = new Bitstream(input);
        try {
            MP3Decoder decoder = new MP3Decoder();
            OutputBuffer output = null;
            long frameBytes = 0;
            while (true) {
                checkCancelled(cancelled);
                Header frame = bits.readFrame();
                if (frame == null) {
                    break;
                }
                if (!isMp3(frame.getSyncHeader()) || frame.framesize <= 0) {
                    throw new IOException("Invalid MP3 frame");
                }
                frameBytes += frame.framesize + 4L;
                int channels = frame.mode() == Header.SINGLE_CHANNEL ? 1 : 2;
                pcm.setFormat(frame.getSampleRate(), channels);
                if (output == null) {
                    output = new OutputBuffer(channels, false);
                    decoder.setOutputBuffer(output);
                }
                decoder.decodeFrame(frame, bits);
                pcm.append(output.getBuffer(), output.reset());
                bits.closeFrame();
            }
            return frameBytes;
        } finally {
            bits.close();
        }
    }

    private static boolean isAdts(int header) {
        return (header & 0xfff6) == 0xfff0;
    }

    private static void decodeAdts(InputStream input, BooleanSupplier cancelled, PcmData pcm)
            throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(input));
        byte[] header = new byte[7];
        Decoder decoder = null;
        int initialConfig = -1;
        SampleBuffer samples = new SampleBuffer();
        samples.setBigEndian(false);
        Receiver receiver = (channels, length, rate) -> {
            // JAAD duplicates ordinary mono for its parametric stereo decoder.
            if (channels.size() == 2 && channels.get(0) == channels.get(1)) {
                channels = channels.subList(0, 1);
            }
            samples.accept(channels, length, rate);
        };
        while (true) {
            checkCancelled(cancelled);
            int first = in.read();
            if (first == -1) {
                break;
            }
            header[0] = (byte) first;
            in.readFully(header, 1, header.length - 1);
            int frequencyIndex = (header[2] >>> 2) & 15;
            int frameLength = ((header[3] & 3) << 11) | ((header[4] & 255) << 3)
                    | ((header[5] & 255) >>> 5);
            boolean hasCrc = (header[1] & 1) == 0;
            int payloadLength = frameLength - header.length - (hasCrc ? 2 : 0);
            if (!isAdts((first << 8) | (header[1] & 255)) || frequencyIndex > 12
                    || (header[6] & 3) != 0 || payloadLength <= 0) {
                throw new IOException("Invalid or unsupported ADTS frame");
            }
            int profile = ((header[2] >>> 6) & 3) + 1;
            int channelConfig = ((header[2] & 1) << 2) | ((header[3] >>> 6) & 3);
            int config = (profile << 11) | (frequencyIndex << 7) | (channelConfig << 3);
            if (decoder == null) {
                initialConfig = config;
                decoder = Decoder.create(new byte[] {(byte) (config >>> 8), (byte) config});
            } else if (config != initialConfig) {
                throw new IOException("ADTS configuration changed");
            }
            if (hasCrc) {
                in.readUnsignedShort();
            }
            byte[] frame = new byte[payloadLength];
            in.readFully(frame);
            // JAAD can swallow a truncated AAC payload without calling the sample receiver.
            samples.setData(samples.getData(), 0, 0, 0, 0);
            decoder.decodeFrame(frame, receiver);
            if (samples.getSampleRate() == 0 || samples.getData().length == 0) {
                throw new IOException("Empty or invalid AAC frame");
            }
            pcm.setFormat(samples.getSampleRate(), samples.getChannels());
            pcm.append(samples.getData(), samples.getData().length);
        }
    }

    private static InputStream audioInput(RandomAccessFile source, long length, BooleanSupplier cancelled) {
        return new InputStream() {
            private long remaining = length;

            @Override
            public int read() throws IOException {
                checkCancelled(cancelled);
                if (remaining == 0) {
                    return -1;
                }
                remaining--;
                return source.readUnsignedByte();
            }

            @Override
            public int read(byte[] bytes, int offset, int count) throws IOException {
                checkCancelled(cancelled);
                if (count == 0) {
                    return 0;
                }
                if (remaining == 0) {
                    return -1;
                }
                int size = (int) Math.min(remaining, count);
                source.readFully(bytes, offset, size);
                remaining -= size;
                return size;
            }
        };
    }

    static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new CancellationException("Word audio decoding cancelled");
        }
    }

    static final class PcmData {
        private byte[] data = new byte[BUFFER_BYTES];
        private int size;
        private int rate;
        private int channels;

        void setFormat(int newRate, int newChannels) throws IOException {
            if (newRate <= 0 || newRate > 384000 || newChannels <= 0 || newChannels > 32) {
                throw new IOException("Invalid or unsupported word audio sample rate or channel count");
            }
            if (rate != 0 && (rate != newRate || channels != newChannels)) {
                throw new IOException("Word audio format changed while decoding");
            }
            rate = newRate;
            channels = newChannels;
        }

        void append(byte[] samples, int length) throws IOException {
            if (length > MAX_PCM_BYTES - size) {
                throw new IOException("Decoded word audio exceeds 16 MiB");
            }
            int required = size + length;
            if (required > data.length) {
                data = Arrays.copyOf(data, Math.min(MAX_PCM_BYTES, Math.max(required, data.length * 2)));
            }
            System.arraycopy(samples, 0, data, size, length);
            size = required;
        }

        private AudioInputStream openStream() throws IOException {
            if (size == 0 || rate == 0 || size % (channels * 2) != 0) {
                throw new IOException("Empty or incomplete decoded word audio");
            }
            AudioFormat format = new AudioFormat(rate, 16, channels, true, false);
            return new AudioInputStream(new ByteArrayInputStream(data, 0, size), format, size / format.getFrameSize());
        }
    }
}
