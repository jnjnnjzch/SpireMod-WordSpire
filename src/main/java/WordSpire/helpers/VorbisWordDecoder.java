package WordSpire.helpers;

import com.jcraft.jogg.Buffer;
import com.jcraft.jogg.Packet;
import com.jcraft.jogg.Page;
import com.jcraft.jogg.StreamState;
import com.jcraft.jogg.SyncState;
import com.jcraft.jorbis.Block;
import com.jcraft.jorbis.Comment;
import com.jcraft.jorbis.DspState;
import com.jcraft.jorbis.Info;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.BooleanSupplier;

import WordSpire.helpers.WordAudioDecoder.PcmData;
import static WordSpire.helpers.WordAudioDecoder.BUFFER_BYTES;
import static WordSpire.helpers.WordAudioDecoder.checkCancelled;

/** Read Vorbis packets directly, avoiding the game's 2 MB direct buffer per OggInputStream. */
final class VorbisWordDecoder {
    private VorbisWordDecoder() {
    }

    static void decode(InputStream input, BooleanSupplier cancelled, PcmData pcm)
            throws IOException {
        SyncState sync = new SyncState();
        Page page = new Page();
        sync.init();
        while (readOggPage(sync, page, input, cancelled)) {
            if (page.bos() == 0) {
                throw new IOException("Missing Ogg beginning-of-stream page");
            }
            decodeVorbisLink(sync, page, input, cancelled, pcm);
        }
    }

    private static boolean readOggPage(SyncState sync, Page page, InputStream input, BooleanSupplier cancelled)
            throws IOException {
        while (true) {
            checkCancelled(cancelled);
            int found = sync.pageout(page);
            if (found == 1) {
                return true;
            }
            if (found < 0) {
                throw new IOException("Invalid Ogg page");
            }
            int offset = sync.buffer(BUFFER_BYTES);
            int length = input.read(sync.data, offset, BUFFER_BYTES);
            if (length < 0) {
                if (sync.getDataOffset() != sync.getBufferOffset()) {
                    throw new EOFException("Truncated Ogg page");
                }
                return false;
            }
            sync.wrote(length);
        }
    }

    private static void decodeVorbisLink(SyncState sync, Page page, InputStream input,
            BooleanSupplier cancelled, PcmData pcm) throws IOException {
        StreamState stream = new StreamState();
        Info info = new Info();
        Comment comment = new Comment();
        DspState dsp = new DspState();
        Block block = new Block(dsp);
        Packet packet = new Packet();
        float[][][] samples = new float[1][][];
        byte[] output = new byte[BUFFER_BYTES];
        int[] channelOffsets = null;
        int headers = 0;
        int serial = page.serialno();
        stream.init(serial);
        stream.reset();
        info.init();
        comment.init();
        do {
            if (page.serialno() != serial || stream.pagein(page) != 0) {
                throw new IOException("Invalid or multiplexed Ogg stream");
            }
            int result;
            while ((result = stream.packetout(packet)) != 0) {
                checkCancelled(cancelled);
                if (result < 0) {
                    throw new IOException("Missing Ogg packet");
                }
                if (headers < 3) {
                    if (headers == 1) {
                        validateVorbisComment(packet);
                    } else if (headers == 2) {
                        validateVorbisCodebooks(packet, cancelled);
                    }
                    if (info.synthesis_headerin(comment, packet) != 0) {
                        throw new IOException("Invalid Vorbis header");
                    }
                    if (++headers == 3) {
                        pcm.setFormat(info.rate, info.channels);
                        if (dsp.synthesis_init(info) != 0) {
                            throw new IOException("Invalid Vorbis setup");
                        }
                        block.init(dsp);
                        channelOffsets = new int[info.channels];
                    }
                    continue;
                }
                if (block.synthesis(packet) != 0 || dsp.synthesis_blockin(block) != 0) {
                    throw new IOException("Invalid Vorbis packet");
                }
                int frames;
                while ((frames = dsp.synthesis_pcmout(samples, channelOffsets)) > 0) {
                    checkCancelled(cancelled);
                    frames = Math.min(frames, output.length / (info.channels * 2));
                    int length = 0;
                    for (int frame = 0; frame < frames; frame++) {
                        for (int channel = 0; channel < info.channels; channel++) {
                            int sample = (int) (samples[0][channel][channelOffsets[channel] + frame] * 32768);
                            sample = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, sample));
                            output[length++] = (byte) sample;
                            output[length++] = (byte) (sample >> 8);
                        }
                    }
                    pcm.append(output, length);
                    dsp.synthesis_read(frames);
                }
            }
            if (page.eos() != 0) {
                if (headers != 3) {
                    throw new IOException("Incomplete Vorbis headers");
                }
                return;
            }
        } while (readOggPage(sync, page, input, cancelled));
        throw new EOFException("Missing Ogg end-of-stream page");
    }

    private static void validateVorbisComment(Packet packet) throws IOException {
        // JOrbis allocates from the lengths in this packet, including comments we never use.
        if (packet.bytes < 16 || packet.bytes > 1024 * 1024) {
            throw new IOException("Invalid Vorbis comment size");
        }
        ByteBuffer fields = ByteBuffer.wrap(packet.packet_base, packet.packet + 7, packet.bytes - 7)
                .order(ByteOrder.LITTLE_ENDIAN);
        skipVorbisString(fields);
        int count = fields.getInt();
        if (count < 0 || count > (fields.remaining() - 1) / 4) {
            throw new IOException("Invalid Vorbis comment count");
        }
        for (int i = 0; i < count; i++) {
            skipVorbisString(fields);
        }
    }

    private static void skipVorbisString(ByteBuffer fields) throws IOException {
        int length = fields.getInt();
        if (length < 0 || length >= fields.remaining()) {
            throw new IOException("Invalid Vorbis comment field");
        }
        fields.position(fields.position() + length);
    }

    private static void validateVorbisCodebooks(Packet packet, BooleanSupplier cancelled) throws IOException {
        if (packet.bytes < 8 || packet.bytes > 1024 * 1024) {
            throw new IOException("Invalid Vorbis setup size");
        }
        Buffer fields = new Buffer();
        fields.readinit(packet.packet_base, packet.packet + 7, packet.bytes - 7);
        int bitLength = (packet.bytes - 7) * 8;
        int books = fields.read(8) + 1;
        long totalValues = 0;
        for (int book = 0; book < books; book++) {
            checkCancelled(cancelled);
            if (fields.read(24) != 0x564342) {
                throw new IOException("Invalid Vorbis codebook");
            }
            int dimensions = fields.read(16);
            int entries = fields.read(24);
            totalValues += (long) dimensions * entries + entries;
            if (dimensions <= 0 || entries <= 0 || totalValues > 1024 * 1024) {
                throw new IOException("Invalid or oversized Vorbis codebook");
            }
            if (fields.read(1) == 1) {
                int codeLength = fields.read(5) + 1;
                int remaining = entries;
                while (remaining > 0) {
                    int run = fields.read(Buffer.ilog(remaining));
                    if (run < 0 || run > remaining || codeLength++ > 32) {
                        throw new IOException("Invalid Vorbis code lengths");
                    }
                    remaining -= run;
                }
            } else if (fields.read(1) == 1) {
                for (int entry = 0; entry < entries; entry++) {
                    int present = fields.read(1);
                    if (present < 0 || (present == 1 && fields.read(5) < 0)) {
                        throw new IOException("Invalid Vorbis code lengths");
                    }
                }
            } else {
                fields.adv(entries * 5);
            }
            int lookupType = fields.read(4);
            if (lookupType == 0) {
                continue;
            }
            if (lookupType < 0 || lookupType > 2) {
                throw new IOException("Invalid Vorbis lookup type");
            }
            fields.adv(64);
            int valueBits = fields.read(4) + 1;
            fields.adv(1);
            int lookupValues = entries * dimensions;
            if (lookupType == 1) {
                lookupValues = (int) Math.floor(Math.pow(entries, 1.0 / dimensions));
                // Older JOrbis multiplies these powers in signed int arithmetic.
                if (Math.pow(lookupValues + 1, dimensions) > Integer.MAX_VALUE) {
                    throw new IOException("Oversized Vorbis lookup");
                }
                if (Math.pow(lookupValues + 1, dimensions) <= entries) {
                    lookupValues++;
                }
            }
            if (valueBits == 0 || fields.bits() + lookupValues * valueBits > bitLength) {
                throw new IOException("Truncated Vorbis lookup");
            }
            fields.adv(lookupValues * valueBits);
        }
    }
}
