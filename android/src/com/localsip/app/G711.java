package com.localsip.app;

/** G.711 mu-law (PCMU) and A-law (PCMA) codec, pure Java. */
final class G711 {
    private G711() {}

    private static final int BIAS = 0x84;
    private static final int CLIP = 32635;

    static byte encodeMuLaw(short pcm) {
        int sign = (pcm >> 8) & 0x80;
        int sample = pcm;
        if (sign != 0) sample = -sample;
        if (sample > CLIP) sample = CLIP;
        sample += BIAS;
        int exponent = 7;
        for (int mask = 0x4000; (sample & mask) == 0 && exponent > 0; mask >>= 1) {
            exponent--;
        }
        int mantissa = (sample >> (exponent + 3)) & 0x0F;
        return (byte) (~(sign | (exponent << 4) | mantissa) & 0xFF);
    }

    static short decodeMuLaw(byte code) {
        int u = ~code & 0xFF;
        int sign = u & 0x80;
        int exponent = (u >> 4) & 0x07;
        int mantissa = u & 0x0F;
        int sample = ((mantissa << 3) + BIAS) << exponent;
        sample -= BIAS;
        return (short) (sign != 0 ? -sample : sample);
    }

    static short decodeALaw(byte code) {
        int a = (code ^ 0x55) & 0xFF;
        int sign = a & 0x80;
        int exponent = (a >> 4) & 0x07;
        int mantissa = a & 0x0F;
        int sample;
        if (exponent == 0) {
            sample = (mantissa << 4) + 8;
        } else {
            sample = ((mantissa << 4) + 0x108) << (exponent - 1);
        }
        return (short) (sign != 0 ? sample : -sample);
    }
}
