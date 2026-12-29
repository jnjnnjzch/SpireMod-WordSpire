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
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

final class WordAudioDecoder {
    private static final int MAX_FILE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_PCM_BYTES = 16 * 1024 * 1024;

    private WordAudioDecoder() {
    }

    static AudioInputStream decode(File file, BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        long fileSize = Files.size(file.toPath());
        if (fileSize < 4 || fileSize > MAX_FILE_BYTES) {
            throw new IOException("Audio file is empty or exceeds 32 MiB");
        }
        byte[] encoded = Files.readAllBytes(file.toPath());
        int start = audioOffset(encoded);
        if (start >= encoded.length - 4) {
            throw new IOException("Audio file has no encoded frames");
        }

        PcmData pcm = new PcmData();
        if (isAdts(encoded, start)) {
            decodeAac(encoded, start, cancelled, pcm);
        } else {
            decodeMp3(encoded, start, cancelled, pcm);
        }
        checkCancelled(cancelled);
        return pcm.openStream();
    }

    static boolean isAac(File file) throws IOException {
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] header = new byte[10];
            int count = 0;
            while (count < header.length) {
                int read = input.read(header, count, header.length - count);
                if (read < 0) break;
                count += read;
            }
            if (count == header.length && header[0] == 'I' && header[1] == 'D' && header[2] == '3') {
                int size = 0;
                for (int i = 6; i < 10; i++) {
                    int value = header[i] & 0xff;
                    if (value > 127) return false;
                    size = (size << 7) | value;
                }
                long skip = size + ((header[3] == 4 && (header[5] & 0x10) != 0) ? 10L : 0L);
                while (skip > 0) {
                    long skipped = input.skip(skip);
                    if (skipped == 0) return false;
                    skip -= skipped;
                }
            } else {
                input.getChannel().position(0);
            }
            int first = input.read();
            int second = input.read();
            return first == 0xff && second >= 0 && (second & 0xf6) == 0xf0;
        }
    }

    private static int audioOffset(byte[] bytes) throws IOException {
        if (bytes.length < 10 || bytes[0] != 'I' || bytes[1] != 'D' || bytes[2] != '3') return 0;
        int size = 0;
        for (int i = 6; i < 10; i++) {
            int value = bytes[i] & 0xff;
            if (value > 127) throw new IOException("Invalid ID3 tag size");
            size = (size << 7) | value;
        }
        long offset = 10L + size + ((bytes[3] == 4 && (bytes[5] & 0x10) != 0) ? 10 : 0);
        if (offset > bytes.length - 4L) throw new IOException("Truncated ID3 tag");
        return (int) offset;
    }

    private static boolean isAdts(byte[] bytes, int start) {
        return start + 2 <= bytes.length && (bytes[start] & 0xff) == 0xff
                && ((bytes[start + 1] & 0xf6) == 0xf0);
    }

    private static void decodeMp3(byte[] bytes, int start, BooleanSupplier cancelled, PcmData pcm)
            throws IOException {
        Bitstream stream = new Bitstream(new ByteArrayInputStream(bytes, start, bytes.length - start));
        try {
            MP3Decoder decoder = new MP3Decoder();
            OutputBuffer output = null;
            while (true) {
                checkCancelled(cancelled);
                Header frame = stream.readFrame();
                if (frame == null) break;
                int channels = frame.mode() == Header.SINGLE_CHANNEL ? 1 : 2;
                pcm.setFormat(frame.getSampleRate(), channels);
                if (output == null) {
                    output = new OutputBuffer(channels, false);
                    decoder.setOutputBuffer(output);
                }
                decoder.decodeFrame(frame, stream);
                pcm.append(output.getBuffer(), output.reset());
                stream.closeFrame();
            }
        } catch (JavaLayerException | RuntimeException e) {
            throw new IOException("Unable to decode MP3 audio", e);
        } finally {
            try {
                stream.close();
            } catch (JavaLayerException ignored) {
                // The decoded output is already complete or the decode error is reported above.
            }
        }
    }

    private static void decodeAac(byte[] bytes, int start, BooleanSupplier cancelled, PcmData pcm)
            throws IOException {
        SampleBuffer samples = new SampleBuffer();
        samples.setBigEndian(false);
        Receiver receiver = (channels, length, rate) -> {
            if (channels.size() == 2 && channels.get(0).equals(channels.get(1))) {
                channels = channels.subList(0, 1);
            }
            samples.accept(channels, length, rate);
        };
        Decoder decoder = null;
        int initialConfig = -1;
        int position = start;
        while (position < bytes.length) {
            checkCancelled(cancelled);
            if (bytes.length - position < 7) throw new IOException("Truncated ADTS header");
            int b1 = bytes[position + 1] & 0xff;
            int b2 = bytes[position + 2] & 0xff;
            int b3 = bytes[position + 3] & 0xff;
            int b4 = bytes[position + 4] & 0xff;
            int b5 = bytes[position + 5] & 0xff;
            int b6 = bytes[position + 6] & 0xff;
            boolean hasCrc = (b1 & 1) == 0;
            int frameLength = ((b3 & 3) << 11) | (b4 << 3) | (b5 >>> 5);
            int headerLength = hasCrc ? 9 : 7;
            int frequencyIndex = (b2 >>> 2) & 15;
            if (!isAdts(bytes, position) || frequencyIndex > 12 || (b6 & 3) != 0
                    || frameLength <= headerLength || frameLength > bytes.length - position) {
                throw new IOException("Invalid or truncated ADTS frame");
            }
            int profile = (b2 >>> 6) + 1;
            int channelConfig = ((b2 & 1) << 2) | (b3 >>> 6);
            int config = (profile << 11) | (frequencyIndex << 7) | (channelConfig << 3);
            if (decoder == null) {
                initialConfig = config;
                decoder = Decoder.create(
                        new byte[]{(byte) (config >>> 8), (byte) config});
            } else if (config != initialConfig) {
                throw new IOException("AAC stream format changed between frames");
            }
            int payloadStart = position + headerLength;
            int payloadLength = frameLength - headerLength;
            byte[] payload = new byte[payloadLength];
            System.arraycopy(bytes, payloadStart, payload, 0, payloadLength);
            samples.setData(samples.getData(), 0, 0, 0, 0);
            try {
                decoder.decodeFrame(payload, receiver);
            } catch (RuntimeException e) {
                throw new IOException("Unable to decode AAC frame", e);
            }
            if (samples.getSampleRate() == 0 || samples.getData().length == 0) {
                throw new IOException("AAC decoder returned an empty frame");
            }
            pcm.setFormat(samples.getSampleRate(), samples.getChannels());
            pcm.append(samples.getData(), samples.getData().length);
            position += frameLength;
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new CancellationException("Audio decoding cancelled");
        }
    }

    private static final class PcmData {
        private final ByteArrayOutputStream data = new ByteArrayOutputStream();
        private int sampleRate;
        private int channels;

        private void setFormat(int rate, int channelCount) throws IOException {
            if (rate <= 0 || channelCount <= 0 || channelCount > 2) {
                throw new IOException("Unsupported decoded audio format");
            }
            if (sampleRate != 0 && (sampleRate != rate || channels != channelCount)) {
                throw new IOException("Audio format changed during decoding");
            }
            sampleRate = rate;
            channels = channelCount;
        }

        private void append(byte[] pcm, int length) throws IOException {
            if (length > MAX_PCM_BYTES - data.size()) throw new IOException("Decoded audio is too large");
            data.write(pcm, 0, length);
        }

        private AudioInputStream openStream() throws IOException {
            int frameSize = channels * 2;
            byte[] pcm = data.toByteArray();
            if (sampleRate == 0 || pcm.length == 0 || pcm.length % frameSize != 0) {
                throw new IOException("Audio decoder returned incomplete PCM frames");
            }
            AudioFormat format = new AudioFormat(sampleRate, 16, channels, true, false);
            return new AudioInputStream(new ByteArrayInputStream(pcm), format, pcm.length / frameSize);
        }
    }
}
