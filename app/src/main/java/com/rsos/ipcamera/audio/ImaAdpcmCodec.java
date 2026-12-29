package com.rsos.ipcamera.audio;

import java.util.ArrayList;
import java.util.List;

/**
 * Self-contained framed IMA-ADPCM (4-bit) mono audio codec.
 *
 * Each packet carries its own header (magic, sample rate, sample count,
 * initial 16-bit predictor, and step index) so every packet decodes
 * independently even if intermediate packets are dropped over the internet.
 *
 * Bandwidth:
 *  - 16 kHz mono: ~65 kbps (~8 KB/s), 4x smaller than PCM16
 *  -  8 kHz mono: ~33 kbps (~4 KB/s), 8x smaller than 16 kHz PCM16
 *
 * Packet layout (little-endian, 10-byte header):
 *  [0..1]  magic: 'A' (0x41), 'D' (0x44)
 *  [2..3]  uint16 sampleRate
 *  [4..5]  uint16 sampleCount (including initial predictor sample)
 *  [6..7]  int16  predictor (sample[0])
 *  [8]     uint8  stepIndex (0..88)
 *  [9]     uint8  flags (0)
 *  [10..]  packed 4-bit ADPCM nibbles (low nibble first) for samples 1..sampleCount-1
 */
public final class ImaAdpcmCodec {
    public static final int HEADER_SIZE = 10;
    public static final byte MAGIC_0 = 0x41; // 'A'
    public static final byte MAGIC_1 = 0x44; // 'D'

    private static final int[] INDEX_TABLE = new int[]{
            -1, -1, -1, -1, 2, 4, 6, 8,
            -1, -1, -1, -1, 2, 4, 6, 8
    };

    private static final int[] STEP_TABLE = new int[]{
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
            19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
            50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
            130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
            337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
            876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
            2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
            5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
            15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    };

    private ImaAdpcmCodec() {}

    public static final class EncodedPacket {
        public final byte[] data;
        public final int nextStepIndex;

        EncodedPacket(byte[] data, int nextStepIndex) {
            this.data = data;
            this.nextStepIndex = nextStepIndex;
        }
    }

    public static final class DecodedPacket {
        public final byte[] pcm16LittleEndian;
        public final int sampleRate;
        public final int sampleCount;

        DecodedPacket(byte[] pcm16LittleEndian, int sampleRate, int sampleCount) {
            this.pcm16LittleEndian = pcm16LittleEndian;
            this.sampleRate = sampleRate;
            this.sampleCount = sampleCount;
        }
    }

    /**
     * Downsamples little-endian PCM16 mono audio by an integer factor of 2 using a 2-sample box filter.
     */
    public static byte[] downsampleHalf(byte[] pcm16Le, int lengthBytes) {
        int inputSamples = (lengthBytes & ~1) / 2;
        int outputSamples = inputSamples / 2;
        byte[] out = new byte[outputSamples * 2];
        for (int i = 0; i < outputSamples; i++) {
            int s0 = readInt16Le(pcm16Le, i * 4);
            int s1 = readInt16Le(pcm16Le, i * 4 + 2);
            int avg = (s0 + s1) >> 1;
            writeInt16Le(out, i * 2, avg);
        }
        return out;
    }

    public static EncodedPacket encodePacket(byte[] pcm16Le, int lengthBytes, int sampleRate, int initialStepIndex) {
        int sampleCount = (lengthBytes & ~1) / 2;
        if (sampleCount <= 0) {
            return new EncodedPacket(new byte[0], clampIndex(initialStepIndex));
        }

        int predictor = readInt16Le(pcm16Le, 0);
        int stepIndex = clampIndex(initialStepIndex);
        int nibbleCount = sampleCount - 1;
        int payloadLen = (nibbleCount + 1) / 2;
        byte[] packet = new byte[HEADER_SIZE + payloadLen];

        packet[0] = MAGIC_0;
        packet[1] = MAGIC_1;
        writeUint16Le(packet, 2, sampleRate);
        writeUint16Le(packet, 4, sampleCount);
        writeInt16Le(packet, 6, predictor);
        packet[8] = (byte) (stepIndex & 0xFF);
        packet[9] = 0;

        for (int i = 1; i < sampleCount; i++) {
            int sample = readInt16Le(pcm16Le, i * 2);
            int step = STEP_TABLE[stepIndex];
            int diff = sample - predictor;
            int nibble = 0;
            if (diff < 0) {
                nibble = 8;
                diff = -diff;
            }
            int delta = step >> 3;
            if (diff >= step) {
                nibble |= 4;
                diff -= step;
                delta += step;
            }
            int halfStep = step >> 1;
            if (diff >= halfStep) {
                nibble |= 2;
                diff -= halfStep;
                delta += halfStep;
            }
            int quarterStep = step >> 2;
            if (diff >= quarterStep) {
                nibble |= 1;
                delta += quarterStep;
            }

            if ((nibble & 8) != 0) {
                predictor -= delta;
            } else {
                predictor += delta;
            }
            predictor = clampSample(predictor);
            stepIndex = clampIndex(stepIndex + INDEX_TABLE[nibble]);

            int nibIdx = i - 1;
            int byteIdx = HEADER_SIZE + (nibIdx >> 1);
            if ((nibIdx & 1) == 0) {
                packet[byteIdx] = (byte) (nibble & 0x0F);
            } else {
                packet[byteIdx] = (byte) ((packet[byteIdx] & 0x0F) | ((nibble & 0x0F) << 4));
            }
        }

        return new EncodedPacket(packet, stepIndex);
    }

    public static DecodedPacket decodePacket(byte[] packet) {
        if (packet == null) {
            return null;
        }
        return decodePacket(packet, 0, packet.length);
    }

    public static DecodedPacket decodePacket(byte[] packet, int offset, int length) {
        if (packet == null || offset < 0 || length < HEADER_SIZE || offset + length > packet.length) {
            return null;
        }
        if (packet[offset] != MAGIC_0 || packet[offset + 1] != MAGIC_1) {
            return null;
        }
        int sampleRate = readUint16Le(packet, offset + 2);
        int sampleCount = readUint16Le(packet, offset + 4);
        int predictor = readInt16Le(packet, offset + 6);
        int stepIndex = clampIndex(packet[offset + 8] & 0xFF);
        if (sampleRate < 8000 || sampleRate > 48000 || sampleCount <= 0 || sampleCount > 16384) {
            return null;
        }
        int expectedPayload = (sampleCount - 1 + 1) / 2;
        if (length < HEADER_SIZE + expectedPayload) {
            return null;
        }

        byte[] pcm = new byte[sampleCount * 2];
        writeInt16Le(pcm, 0, predictor);

        for (int i = 1; i < sampleCount; i++) {
            int nibIdx = i - 1;
            int packed = packet[offset + HEADER_SIZE + (nibIdx >> 1)] & 0xFF;
            int nibble = (nibIdx & 1) == 0 ? (packed & 0x0F) : ((packed >> 4) & 0x0F);

            int step = STEP_TABLE[stepIndex];
            int delta = step >> 3;
            if ((nibble & 4) != 0) delta += step;
            if ((nibble & 2) != 0) delta += (step >> 1);
            if ((nibble & 1) != 0) delta += (step >> 2);

            if ((nibble & 8) != 0) {
                predictor -= delta;
            } else {
                predictor += delta;
            }
            predictor = clampSample(predictor);
            stepIndex = clampIndex(stepIndex + INDEX_TABLE[nibble]);
            writeInt16Le(pcm, i * 2, predictor);
        }

        return new DecodedPacket(pcm, sampleRate, sampleCount);
    }

    /**
     * Decodes one or more concatenated self-contained IMA-ADPCM packets from a single buffer.
     * Returns null if the buffer is empty, truncated, or contains invalid headers.
     */
    public static List<DecodedPacket> decodePackets(byte[] batch) {
        if (batch == null || batch.length < HEADER_SIZE) {
            return null;
        }
        List<DecodedPacket> decodedList = new ArrayList<>();
        int offset = 0;
        while (offset < batch.length) {
            if (batch.length - offset < HEADER_SIZE) {
                return null;
            }
            if (batch[offset] != MAGIC_0 || batch[offset + 1] != MAGIC_1) {
                return null;
            }
            int sampleCount = readUint16Le(batch, offset + 4);
            if (sampleCount <= 0 || sampleCount > 16384) {
                return null;
            }
            int packetLen = HEADER_SIZE + ((sampleCount - 1 + 1) / 2);
            if (offset + packetLen > batch.length) {
                return null;
            }
            DecodedPacket pkt = decodePacket(batch, offset, packetLen);
            if (pkt == null) {
                return null;
            }
            decodedList.add(pkt);
            offset += packetLen;
        }
        return decodedList.isEmpty() ? null : decodedList;
    }

    private static int clampSample(int value) {
        if (value > 32767) return 32767;
        if (value < -32768) return -32768;
        return value;
    }

    private static int clampIndex(int idx) {
        if (idx < 0) return 0;
        if (idx > 88) return 88;
        return idx;
    }

    private static int readInt16Le(byte[] buf, int offset) {
        return (short) ((buf[offset] & 0xFF) | ((buf[offset + 1] & 0xFF) << 8));
    }

    private static int readUint16Le(byte[] buf, int offset) {
        return ((buf[offset] & 0xFF) | ((buf[offset + 1] & 0xFF) << 8));
    }

    private static void writeInt16Le(byte[] buf, int offset, int value) {
        buf[offset] = (byte) (value & 0xFF);
        buf[offset + 1] = (byte) ((value >> 8) & 0xFF);
    }

    private static void writeUint16Le(byte[] buf, int offset, int value) {
        buf[offset] = (byte) (value & 0xFF);
        buf[offset + 1] = (byte) ((value >> 8) & 0xFF);
    }
}
